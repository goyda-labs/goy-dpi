using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.ServiceProcess;
using System.Text;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace GoyDPI
{
    internal static class WarpApps
    {
        internal const string DriverService = "ZapretWidgetSplitVm";
        internal const string Executable = "ZapretWarpApps";
        internal const int MaxApps = 32;
        private const string DriverHash = "10CF25BBCFE51FD663A1FEC88A98E9B858F3A579589BB2EC496B66E4FDD1B201";
        internal const string DriverSource = "https://github.com/mullvad/win-split-tunnel/tree/v1.3.0.0";
        private static string DriverPath { get { return Path.Combine(Environment.SystemDirectory, "drivers", DriverService + ".sys"); } }
        internal static bool CanUseDriver
        {
            get
            {
                return DriverPresent || Assembly.GetExecutingAssembly().GetManifestResourceInfo("GoyDPI.WarpApps.sys") != null;
            }
        }

        internal static bool DriverPresent { get { return File.Exists(DriverPath); } }

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern uint QueryDosDevice(string device, StringBuilder target, int capacity);

        internal static bool SplitDevicePresent()
        {
            var target = new StringBuilder(4096);
            return QueryDosDevice("MULLVADSPLITTUNNEL", target, target.Capacity) != 0;
        }

        private static bool WidgetDriverRunning()
        {
            using (var service = new ServiceController(DriverService))
            {
                try { return service.Status == ServiceControllerStatus.Running; }
                catch (InvalidOperationException ex)
                {
                    var error = ex.InnerException as System.ComponentModel.Win32Exception;
                    if (error != null && error.NativeErrorCode == 1060) return false;
                    throw;
                }
            }
        }

        internal static bool AmneziaDriverActive()
        {
            using (var service = new ServiceController("AmneziaVPNSplitTunnel"))
            {
                try { return service.Status != ServiceControllerStatus.Stopped; }
                catch (InvalidOperationException) { return false; }
            }
        }

        internal static bool AmneziaTunnelActive()
        {
            using (var service = new ServiceController("AmneziaWGTunnel$AmneziaVPN"))
            {
                try { return service.Status != ServiceControllerStatus.Stopped; }
                catch (InvalidOperationException ex)
                {
                    var error = ex.InnerException as System.ComponentModel.Win32Exception;
                    if (error != null && error.NativeErrorCode == 1060) return false;
                    throw;
                }
            }
        }

        internal const int AmneziaStopErrorBase = 100000;
        private const string AmneziaManager = "AmneziaVPN-service";

        internal static ServiceControllerStatus? AmneziaManagerStatus()
        {
            using (var manager = new ServiceController(AmneziaManager))
            {
                try { return manager.Status; }
                catch (InvalidOperationException ex)
                {
                    var error = ex.InnerException as System.ComponentModel.Win32Exception;
                    if (error != null && error.NativeErrorCode == 1060) return null;
                    throw;
                }
            }
        }

        internal static int RestoreAmnezia()
        {
            if (WarpTunnel.Status().HasValue) return 26;
            var status = AmneziaManagerStatus();
            if (!status.HasValue) return 27;
            if (status.Value == ServiceControllerStatus.Running) return 0;
            int driver = StopAmneziaService(DriverService, 3, false);
            if (driver != 0) return driver;
            using (var manager = new ServiceController(AmneziaManager))
            {
                try
                {
                    if (manager.Status == ServiceControllerStatus.StopPending)
                        manager.WaitForStatus(ServiceControllerStatus.Stopped, TimeSpan.FromSeconds(8));
                    if (manager.Status == ServiceControllerStatus.Stopped) manager.Start();
                    manager.WaitForStatus(ServiceControllerStatus.Running, TimeSpan.FromSeconds(12));
                    return 0;
                }
                catch (System.ServiceProcess.TimeoutException) { return AmneziaStopErrorBase * 4 + 1460; }
                catch (InvalidOperationException ex)
                {
                    var error = ex.InnerException as System.ComponentModel.Win32Exception;
                    if (error != null && error.NativeErrorCode == 1056)
                    {
                        manager.Refresh();
                        if (manager.Status == ServiceControllerStatus.Running) return 0;
                    }
                    return AmneziaStopErrorBase * 4 + (error == null ? 0 : error.NativeErrorCode);
                }
            }
        }

        internal static int PrepareWarpDriver(bool disconnect)
        {
            if (WarpTunnel.Status().HasValue) return 26;
            if (AmneziaTunnelActive())
            {
                if (!disconnect) return 21;
                int tunnel = StopAmneziaService("AmneziaWGTunnel$AmneziaVPN", 1, true);
                if (tunnel != 0) return tunnel;
            }
            if (AmneziaTunnelActive()) return 21;
            bool wasRunning = AmneziaManagerStatus() == ServiceControllerStatus.Running;
            int result = StopAmneziaService(AmneziaManager, 2, false);
            if (result == 0)
                result = AmneziaTunnelActive() ? 21 : StopAmneziaService("AmneziaVPNSplitTunnel", 3, false);
            if (result == 0) result = ClaimWarpDriver();
            if (result != 0 && wasRunning && AmneziaManagerStatus() == ServiceControllerStatus.Stopped)
                RestoreAmnezia();
            return result;
        }

        private static int ClaimWarpDriver()
        {
            if (AmneziaDriverActive() || AmneziaManagerStatus() == ServiceControllerStatus.Running) return 28;
            if (!WidgetDriverRunning() && SplitDevicePresent()) return 29;
            try
            {
                StartDriver(true);
                return VerifyWarpDriver();
            }
            catch (Exception ex)
            {
                var error = ex.GetBaseException() as System.ComponentModel.Win32Exception;
                if (AmneziaDriverActive()) return 28;
                if (error != null && (error.NativeErrorCode == 183 || error.NativeErrorCode == 80)) return 29;
                if (error != null && (error.NativeErrorCode == 577 || error.NativeErrorCode == 1275)) return 18;
                return error == null ? 30 : AmneziaStopErrorBase * 5 + error.NativeErrorCode;
            }
        }

        internal static int VerifyWarpDriver()
        {
            if (AmneziaDriverActive()) return 28;
            return WidgetDriverRunning() && SplitDevicePresent() ? 0 : 30;
        }

        private static int StopAmneziaService(string name, int step, bool isTunnel)
        {
            using (var service = new ServiceController(name))
            {
                try
                {
                    if (service.Status == ServiceControllerStatus.Stopped) return 0;
                    if (service.Status != ServiceControllerStatus.StopPending)
                    {
                        if (!service.CanStop) return AmneziaStopErrorBase * step + 1061;
                        var dependents = service.DependentServices;
                        try
                        {
                            if (dependents.Any(item => item.Status != ServiceControllerStatus.Stopped))
                                return AmneziaStopErrorBase * step + 1051;
                        }
                        finally { foreach (var dependent in dependents) dependent.Dispose(); }
                        if (!isTunnel && AmneziaTunnelActive()) return 21;
                        service.Stop();
                    }
                    service.WaitForStatus(ServiceControllerStatus.Stopped, TimeSpan.FromSeconds(15));
                    return 0;
                }
                catch (System.ServiceProcess.TimeoutException) { return AmneziaStopErrorBase * step + 1460; }
                catch (InvalidOperationException ex)
                {
                    var error = ex.InnerException as System.ComponentModel.Win32Exception;
                    if (error != null && error.NativeErrorCode == 1060) return 0;
                    if (error != null && (error.NativeErrorCode == 109 || error.NativeErrorCode == 1062) &&
                        ConfirmServiceStopped(service)) return 0;
                    return AmneziaStopErrorBase * step + (error == null ? 0 : error.NativeErrorCode);
                }
            }
        }

        private static bool ConfirmServiceStopped(ServiceController service)
        {
            try
            {
                service.Refresh();
                service.WaitForStatus(ServiceControllerStatus.Stopped, TimeSpan.FromSeconds(4));
                return true;
            }
            catch (System.ServiceProcess.TimeoutException) { return false; }
            catch (InvalidOperationException ex)
            {
                var error = ex.InnerException as System.ComponentModel.Win32Exception;
                return error != null && error.NativeErrorCode == 1060;
            }
        }

        internal static string[] Decode(string value)
        {
            if (string.IsNullOrEmpty(value)) return new string[0];
            return Encoding.UTF8.GetString(Convert.FromBase64String(value)).Split('\n');
        }

        internal static string Encode(string[] paths)
        {
            return paths.Length == 0 ? "" : Convert.ToBase64String(Encoding.UTF8.GetBytes(string.Join("\n", paths)));
        }

        internal static System.Windows.Media.Imaging.BitmapSource ReadAppIcon(string path)
        {
            if (!IsApp(path)) return null;
            try
            {
                using (var icon = System.Drawing.Icon.ExtractAssociatedIcon(path))
                {
                    if (icon == null) return null;
                    var bitmap = System.Windows.Interop.Imaging.CreateBitmapSourceFromHIcon(icon.Handle, Int32Rect.Empty,
                        System.Windows.Media.Imaging.BitmapSizeOptions.FromWidthAndHeight(20, 20));
                    bitmap.Freeze();
                    return bitmap;
                }
            }
            catch (ArgumentException) { return null; }
            catch (IOException) { return null; }
            catch (UnauthorizedAccessException) { return null; }
            catch (ExternalException) { return null; }
        }

        internal static bool IsApp(string path)
        {
            return path.Length >= 7 && path.Length < 260 && char.IsLetter(path[0]) &&
                path[1] == ':' && path[2] == '\\' && path.EndsWith(".exe", StringComparison.OrdinalIgnoreCase) &&
                path.IndexOfAny(new[] { '"', '\r', '\n' }) < 0 && File.Exists(path);
        }

        internal static void StartDriver(bool install)
        {
            if (install && !DriverPresent)
                using (var resource = Assembly.GetExecutingAssembly().GetManifestResourceStream("GoyDPI.WarpApps.sys"))
                    SplitVmSetup.Install(resource);
            using (var file = File.OpenRead(DriverPath))
            using (var hash = SHA256.Create())
            {
                if (file.Length != 98400 ||
                    BitConverter.ToString(hash.ComputeHash(file)).Replace("-", "") != DriverHash)
                    throw new InvalidDataException();
            }
            using (var service = new ServiceController(DriverService))
            {
                if (service.Status == ServiceControllerStatus.Stopped) service.Start();
                service.WaitForStatus(ServiceControllerStatus.Running, TimeSpan.FromSeconds(5));
            }
        }

        internal static string AdapterAddress(bool tunnel)
        {
            if (!tunnel) return GetInternetSource();
            var addresses = NetworkInterface.GetAllNetworkInterfaces()
                .Where(n => n.OperationalStatus == OperationalStatus.Up &&
                    n.Name.Equals(WarpTunnel.Name, StringComparison.OrdinalIgnoreCase))
                .SelectMany(n => n.GetIPProperties().UnicastAddresses)
                .Where(u => u.Address.AddressFamily == AddressFamily.InterNetwork)
                .Select(u => u.Address.ToString()).Distinct().ToArray();
            return addresses.Length == 1 ? addresses[0] : null;
        }

        private static string GetInternetSource()
        {
            const string destination = "1.1.1.1";
            var adapter = Net.BestInterface(destination);
            if (adapter == null || adapter.OperationalStatus != OperationalStatus.Up || Net.IsVpn(adapter) ||
                adapter.NetworkInterfaceType == NetworkInterfaceType.Loopback) return null;
            try
            {
                using (var socket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp))
                {
                    // UDP connect selects the interface and local address without sending a datagram.
                    socket.Connect(IPAddress.Parse(destination), 443);
                    var source = ((IPEndPoint)socket.LocalEndPoint).Address;
                    return adapter.GetIPProperties().UnicastAddresses.Any(item => item.Address.Equals(source))
                        ? source.ToString() : null;
                }
            }
            catch (SocketException) { return null; }
            catch (NetworkInformationException) { return null; }
        }

        internal static bool Start(string directory, string physical, string[] paths, bool inverse)
        {
            string tunnel = null;
            for (int i = 0; i < 20 && tunnel == null; ++i)
            {
                tunnel = AdapterAddress(true);
                if (tunnel == null) System.Threading.Thread.Sleep(250);
            }
            if (tunnel == null || tunnel == physical) return false;
            string controller = Path.Combine(directory, Executable + "-" + Guid.NewGuid().ToString("N") + ".exe");
            try
            {
                // Replace only files previously extracted by this helper.
                foreach (string old in Directory.GetFiles(directory, Executable + "-*.exe"))
                    try { File.Delete(old); } catch (IOException) { } catch (UnauthorizedAccessException) { }
                using (var resource = Assembly.GetExecutingAssembly().GetManifestResourceStream("GoyDPI.WarpApps.exe"))
                using (var file = new FileStream(controller, FileMode.CreateNew, FileAccess.Write))
                    resource.CopyTo(file);
                var options = new ProcessStartInfo(controller, (inverse ? "--watch-inverse " : "--watch-warp ") + tunnel + " " + physical + " " +
                    string.Join(" ", paths.Select(path => "\"" + path + "\"")))
                {
                    WorkingDirectory = directory, UseShellExecute = false,
                    CreateNoWindow = true, RedirectStandardOutput = true
                };
                using (var worker = Process.Start(options))
                {
                    var ready = worker.StandardOutput.ReadLineAsync();
                    return ready.Wait(6000) && ready.Result == "Rule applied." && !worker.HasExited;
                }
            }
            catch { return false; }
        }
    }

    public sealed partial class WidgetController
    {
        private bool WarpAppsOnly { get { return settings.Get("warpAppsMode") == "only" && !settings.GetBool("warpAppsOff"); } }

        private CheckBox WarpSwitch(string label, bool enabled)
        {
            return new CheckBox { Style = (Style)win.FindResource("Switch"), Content = label, IsChecked = enabled,
                Margin = new Thickness(0, 0, 0, 10) };
        }

        private string[] ReadWarpApps()
        {
            try { return WarpApps.Decode(settings.Get("warpApps")); }
            catch (FormatException) { return new string[0]; }
        }

        private static async void ShowAppIcon(System.Threading.Tasks.Task<System.Windows.Media.Imaging.BitmapSource> icon,
            Image image, TextBlock fallback)
        {
            var bitmap = await icon;
            if (bitmap == null) return;
            image.Source = bitmap;
            fallback.Visibility = Visibility.Collapsed;
        }

        private void EditWarpApps()
        {
            if (shotPath == null && (warpBusy || WarpTunnel.Status().HasValue)) return;
            var dialog = WidgetModal("Маршруты приложений", 460);
            var paths = ReadWarpApps().ToList();
            bool inverse = settings.Get("warpAppsMode") == "only";
            var panel = ModalBody(dialog);
            var enabled = WarpSwitch("Правила по приложениям", !settings.GetBool("warpAppsOff"));
            panel.Children.Add(enabled);
            var style = (Style)win.FindResource("Btn");
            var modes = new System.Windows.Controls.Primitives.UniformGrid { Rows = 1, Margin = new Thickness(0, 0, 0, 10) };
            var bypass = new Button { Content = "Выбранные напрямую", Style = style, Margin = new Thickness(0, 0, 3, 0) };
            var only = new Button { Content = "Только выбранные через WARP", Style = style, Padding = new Thickness(4, 7, 4, 7),
                Margin = new Thickness(3, 0, 0, 0) };
            modes.Children.Add(bypass);
            modes.Children.Add(only);
            panel.Children.Add(modes);
            var description = new TextBlock { Foreground = Muted, TextTrimming = TextTrimming.CharacterEllipsis,
                Margin = new Thickness(0, 0, 0, 10) };
            panel.Children.Add(description);
            Action repaintMode = () =>
            {
                bypass.Background = inverse ? B("#373942") : Blue;
                bypass.Foreground = inverse ? Text : B("#101820");
                only.Background = inverse ? Blue : B("#373942");
                only.Foreground = inverse ? B("#101820") : Text;
                description.Text = inverse
                    ? "Только список · IPv4 · системный DNS"
                    : "Список подключается напрямую · IPv4";
            };
            bypass.Click += (s, e) => { inverse = false; repaintMode(); };
            only.Click += (s, e) => { inverse = true; repaintMode(); };
            repaintMode();
            var source = new TextBlock { Foreground = Muted, Margin = new Thickness(0, 0, 0, 10) };
            var link = new System.Windows.Documents.Hyperlink(new System.Windows.Documents.Run("Исходный код драйвера Mullvad 1.3.0.0 (MPL-2.0)"))
            { NavigateUri = new Uri(WarpApps.DriverSource), Foreground = B("#4CC2FF") };
            link.RequestNavigate += (s, e) =>
            {
                e.Handled = true;
                try { Process.Start(new ProcessStartInfo(WarpApps.DriverSource) { UseShellExecute = true }); }
                catch { Toast("Не удалось открыть ссылку"); }
            };
            source.Inlines.Add(link);
            panel.Children.Add(source);
            var list = new StackPanel();
            panel.Children.Add(new ScrollViewer { Content = list, MaxHeight = 220, VerticalScrollBarVisibility = ScrollBarVisibility.Auto });
            var hint = new TextBlock { Foreground = Muted, Margin = new Thickness(0, 6, 0, 0) };
            panel.Children.Add(hint);
            var add = new Button { Content = "Добавить .exe", Style = style, Margin = new Thickness(0, 12, 0, 0), HorizontalAlignment = HorizontalAlignment.Left };
            panel.Children.Add(add);
            var appIcons = new System.Collections.Generic.Dictionary<string, System.Threading.Tasks.Task<System.Windows.Media.Imaging.BitmapSource>>(
                StringComparer.OrdinalIgnoreCase);
            Action redraw = null;
            redraw = () =>
            {
                list.Children.Clear();
                foreach (string path in paths)
                {
                    var row = new DockPanel { Margin = new Thickness(0, 0, 0, 4), Background = B("#171A22") };
                    var remove = new Button { Content = "Удалить", Style = style };
                    remove.Click += (s, e) => { paths.Remove(path); redraw(); };
                    DockPanel.SetDock(remove, Dock.Right);
                    row.Children.Add(remove);
                    var thumb = new Grid { Width = 22, Margin = new Thickness(8, 0, 0, 0) };
                    var fallback = new TextBlock { Text = "EXE", Foreground = Muted, FontSize = 8,
                        HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
                    var image = new Image { Width = 20, Height = 20 };
                    thumb.Children.Add(fallback);
                    thumb.Children.Add(image);
                    DockPanel.SetDock(thumb, Dock.Left);
                    row.Children.Add(thumb);
                    System.Threading.Tasks.Task<System.Windows.Media.Imaging.BitmapSource> icon;
                    if (!appIcons.TryGetValue(path, out icon))
                    {
                        icon = System.Threading.Tasks.Task.Run(() => WarpApps.ReadAppIcon(path));
                        appIcons[path] = icon;
                    }
                    ShowAppIcon(icon, image, fallback);
                    row.Children.Add(new TextBlock { Text = Path.GetFileName(path), ToolTip = path,
                        TextTrimming = TextTrimming.CharacterEllipsis, VerticalAlignment = VerticalAlignment.Center,
                        Margin = new Thickness(10, 0, 8, 0) });
                    list.Children.Add(row);
                }
                hint.Text = paths.Count == 0 ? "Список пуст" : "Приложений · " + paths.Count;
                add.IsEnabled = paths.Count < WarpApps.MaxApps;
            };
            add.Click += (s, e) =>
            {
                var picker = new Microsoft.Win32.OpenFileDialog
                {
                    Filter = "Приложения Windows (*.exe)|*.exe", CheckFileExists = true, Multiselect = true
                };
                if (picker.ShowDialog(dialog) != true) return;
                foreach (string path in picker.FileNames.Where(WarpApps.IsApp))
                    if (paths.Count < WarpApps.MaxApps && !paths.Contains(path, StringComparer.OrdinalIgnoreCase)) paths.Add(path);
                redraw();
            };
            var actions = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(0, 16, 0, 0) };
            var cancel = new Button { Content = "Отмена", Style = style, IsCancel = true };
            var save = new Button { Content = "Сохранить", Style = (Style)win.FindResource("PrimaryBtn"), IsDefault = true, Margin = new Thickness(8, 0, 0, 0) };
            save.Click += (s, e) => dialog.DialogResult = true;
            actions.Children.Add(cancel);
            actions.Children.Add(save);
            panel.Children.Add(actions);
            redraw();
            if (!ShowWidgetModal(dialog, panel)) return;
            settings.Set("warpApps", WarpApps.Encode(paths.ToArray()));
            settings.Set("warpAppsMode", inverse ? "only" : "");
            settings.SetBool("warpAppsOff", enabled.IsChecked != true);
            RefreshWarp();
        }
    }
}
