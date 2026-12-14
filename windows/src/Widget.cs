using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Interop;
using System.Windows.Markup;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using Microsoft.Win32;
using IO = System.IO;
using WF = System.Windows.Forms;
using Shape = System.Windows.Shapes;

namespace GoyDPI
{
    public static class Program
    {
        private const string InstanceName = "ZapretWidget.SingleInstance";
        private const string ShowEventName = "ZapretWidget.ShowWindow";

        [STAThread]
        public static int Main(string[] args)
        {
            if (Array.IndexOf(args, "--remove-startup-tasks") >= 0) return AppDistribution.RemoveStartupTasks();
            if (ServicePointManager.SecurityProtocol != 0)
                ServicePointManager.SecurityProtocol |= SecurityProtocolType.Tls12;
            if (Array.IndexOf(args, "--warp-watch") >= 0 || Array.IndexOf(args, "--warp-start") >= 0 || Array.IndexOf(args, "--warp-stop") >= 0 || Array.IndexOf(args, "--warp-probe") >= 0 || Array.IndexOf(args, "--warp-stop-amnezia-driver") >= 0 || Array.IndexOf(args, "--warp-restore-amnezia") >= 0)
                return WarpTunnel.RunHelper(args);
            if (Array.IndexOf(args, "--install-runtime") >= 0 || Array.IndexOf(args, "--update-runtime") >= 0
                || Array.IndexOf(args, "--run-strategy") >= 0 || Array.IndexOf(args, "--auto-pick") >= 0
                || Array.IndexOf(args, "--save-lists") >= 0 || Array.IndexOf(args, "--auto-config-dpi") >= 0)
                return Bundle.RunHelper(args);

            string shot = Arg(args, "--shot");
            if (shot != null) return RunApp(args, shot, null);

            string requestedProfile = Arg(args, "--network-profile");
            if (requestedProfile != null)
            {
                int parentId;
                if (!int.TryParse(Arg(args, "--wait-exit"), out parentId)) return 2;
                try
                {
                    using (var parent = Process.GetProcessById(parentId))
                        if (!parent.WaitForExit(10000)) return 2;
                }
                catch (ArgumentException) { }
            }
            bool created;
            using (var mutex = new Mutex(true, InstanceName, out created))
            using (var show = new EventWaitHandle(false, EventResetMode.AutoReset, ShowEventName))
            {
                if (!created) { show.Set(); return 0; }
                if (requestedProfile != null)
                {
                    try { WindowsNetworkProfiles.Activate(requestedProfile); }
                    catch (Exception ex) { MessageBox.Show(ex.Message, "Профили GoyDPI"); }
                }
                return RunApp(args, null, show);
            }
        }

        public static string Arg(string[] args, string name)
        {
            int i = Array.IndexOf(args, name);
            return i >= 0 && i + 1 < args.Length ? args[i + 1] : null;
        }

        private static int RunApp(string[] args, string shot, EventWaitHandle show)
        {
            // Network checks block worker threads while they wait, so the pool must not start too small.
            ThreadPool.SetMinThreads(64, 64);
            var app = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
            // Async work started before app.Run() must resume on the UI thread.
            SynchronizationContext.SetSynchronizationContext(new DispatcherSynchronizationContext(app.Dispatcher));
            var widget = new WidgetController(args, shot);
            if (show != null)
            {
                var t = new Thread(() =>
                {
                    while (true)
                    {
                        show.WaitOne();
                        app.Dispatcher.BeginInvoke(new Action(widget.ShowWindow));
                    }
                }) { IsBackground = true };
                t.Start();
            }
            widget.Start();
            return app.Run();
        }
    }

    internal static class Dwm
    {
        [DllImport("dwmapi.dll")] private static extern int DwmSetWindowAttribute(IntPtr h, int attr, ref int value, int size);

        // Dark frame and rounded corners on Windows 11. Windows 10 ignores these attributes.
        public static void Apply(Window w)
        {
            try
            {
                IntPtr h = new WindowInteropHelper(w).Handle;
                int dark = 1, round = 2;
                DwmSetWindowAttribute(h, 20, ref dark, 4);
                DwmSetWindowAttribute(h, 33, ref round, 4);
            }
            catch { }
        }
    }

    public sealed partial class WidgetController
    {
        private const int GraphPoints = 180;
        private const int FullWidth = 420, FullHeight = 690, CompactWidth = 360, CompactHeight = 126;
        private const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";

        private static readonly Brush Green = B("#3DDC97"), Amber = B("#F5B84B"), Red = B("#FF6B6B"), Grey = B("#7C818C"),
            Blue = B("#4CC2FF"), Muted = B("#A3A8B3"), Text = B("#F3F4F6"), CardBg = B("#14FFFFFF"), Line = B("#1CFFFFFF"),
            BlueFill = B("#2A4CC2FF"), GreenFill = B("#183DDC97"), ButtonBg = B("#1FFFFFFF"), DarkText = B("#06202E");

        private readonly string[] args;
        private readonly string shotPath;
        private readonly AppSettings settings = new AppSettings();
        private readonly Window win;
        private readonly DispatcherTimer timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        private readonly DispatcherTimer toastTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(9) };
        private WF.NotifyIcon tray;
        private WF.ToolStripMenuItem trayPower;

        private string root;
        private List<StrategyInfo> strategies = new List<StrategyInfo>();
        private bool UseZapret2 { get { return settings.Get("dpiEngine") == "zapret2"; } }
        private string StrategySetting { get { return UseZapret2 ? "strategyZapret2" : "strategy"; } }
        private int ProbeTimeoutMs { get { return Net.ProbeTimeout(settings.Get("probeTimeout")); } }
        private string renderedStrategyKey = "";
        private ProcessState proc = new ProcessState();
        private NetworkInterface nic;
        private bool routeVpn, procBusy, pingBusy, probing, compact, loaded, exiting, installing, picking, launching;
        private bool updatingRuntime;
        private bool NetworkChangeInProgress
        {
            get { return installing || picking || launching || listsSaving || warpBusy || updatingRuntime || autoConfiguring; }
        }

        private bool CanChangeNetwork()
        {
            if (!NetworkChangeInProgress) return true;
            Toast("Дождитесь завершения текущей сетевой операции");
            return false;
        }
        private string pickText = "";
        private string pickCancelFile;
        private string pickStrategy;
        private string connKey;
        private int probeEpoch, changeRetries;
        private DateTime? probeDue;
        private bool lastVpn, lastRunning;
        private string lastStrategy = "";
        private long trafficTotal, pingTotal;
        private double trafficScale = 1024, pingScale = 20;
        private readonly List<ChartMarker> markers = new List<ChartMarker>();

        private sealed class ChartMarker
        {
            public long TrafficIndex, PingIndex;
            public string Label;
            public Brush Color;
        }
        private long tick, lastRx = -1, lastTx = -1, lastCpu = -1;
        private string lastNicId = "";
        private DateTime lastCpuAt;
        private double cpuPercent;
        private UpdateInfo update;

        private readonly List<double> rxSeries = new List<double>(), txSeries = new List<double>(), pingSeries = new List<double>();
        private readonly List<long> pingWindow = new List<long>();
        private readonly List<ProbeTarget> targets = new List<ProbeTarget>
        {
            new ProbeTarget { Group = "Discord", Name = "Discord", Host = "discord.com" },
            new ProbeTarget { Group = "Discord", Name = "Discord Gateway", Host = "gateway.discord.gg", TlsOnly = true },
            new ProbeTarget { Group = "Discord", Name = "Discord CDN", Host = "cdn.discordapp.com", Path = "/embed/avatars/0.png" },
            new ProbeTarget { Group = "YouTube", Name = "YouTube", Host = "www.youtube.com" },
            new ProbeTarget { Group = "YouTube", Name = "Превью YouTube", Host = "i.ytimg.com", Path = "/vi/aqz-KE-bpKQ/default.jpg" },
            new ProbeTarget { Group = "YouTube", Name = "Видеосерверы", Host = "redirector.googlevideo.com", TlsOnly = true },
            new ProbeTarget { Group = "Telegram Web", Name = "Telegram Web", Host = "web.telegram.org" },
            new ProbeTarget { Group = "Telegram Web", Name = "Telegram t.me", Host = "t.me" },
            new ProbeTarget { Group = "ChatGPT", Name = "ChatGPT", Host = "chatgpt.com" },
            new ProbeTarget { Group = "Gemini", Name = "Gemini", Host = "gemini.google.com" }
        };

        private readonly Dictionary<string, Tuple<Shape.Ellipse, TextBlock>> healthRows = new Dictionary<string, Tuple<Shape.Ellipse, TextBlock>>();
        private readonly ProbeTarget telegramDesktop = new ProbeTarget { Group = "Прокси Telegram", Name = "Прокси Telegram", Host = "MTProto" };
        private readonly Dictionary<ProbeTarget, ProbeRow> probeRows = new Dictionary<ProbeTarget, ProbeRow>();
        private readonly Dictionary<string, TextBlock> info = new Dictionary<string, TextBlock>();

        private sealed class ProbeRow { public Shape.Ellipse Dot; public TextBlock Value; public Canvas Spark; public Border Card; }

        public WidgetController(string[] args, string shotPath)
        {
            this.args = args;
            this.shotPath = shotPath;
            settings.ReadOnly = shotPath != null;
            using (IO.Stream s = Assembly.GetExecutingAssembly().GetManifestResourceStream("GoyDPI.Main.xaml"))
                win = (Window)XamlReader.Load(s);
            var assembly = Assembly.GetExecutingAssembly();
            using (var icon = System.Drawing.Icon.ExtractAssociatedIcon(assembly.Location))
            {
                if (icon != null)
                    win.Icon = Imaging.CreateBitmapSourceFromHIcon(icon.Handle, Int32Rect.Empty, BitmapSizeOptions.FromEmptyOptions());
            }
            G<TextBlock>("TitleVersion").Text = assembly.GetName().Version.ToString(3);
        }

        private T G<T>(string name) where T : class { return (T)win.FindName(name); }
        private static Brush B(string hex)
        {
            var b = (SolidColorBrush)new BrushConverter().ConvertFromString(hex);
            b.Freeze();
            return b;
        }

        public void Start()
        {
            BuildStaticRows();
            WireEvents();
            RefreshNetworkProfileLabel();
            InitLists();
            InitTelegram();
            InitWarp();

            proc = Zapret.ReadProcess();
            SetRoot(Bundle.Find(), false);
            RefreshRoute();
            ApplyStatus();

            G<CheckBox>("ChkOnTop").IsChecked = settings.GetBool("onTop");
            G<CheckBox>("ChkAutoProbe").IsChecked = settings.GetBool("autoProbe");
            G<CheckBox>("ChkTrayStart").IsChecked = settings.GetBool("startInTray");
            ResetUpdateView();
            var engine = G<ComboBox>("DpiEngine");
            engine.SelectedIndex = UseZapret2 ? 1 : 0;
            engine.SelectionChanged += (s, e) =>
            {
                if (engine.SelectedIndex < 0 || (engine.SelectedIndex == 1) == UseZapret2) return;
                if (!CanChangeNetwork())
                {
                    engine.SelectedIndex = UseZapret2 ? 1 : 0;
                    return;
                }
                settings.Set("dpiEngine", engine.SelectedIndex == 1 ? "zapret2" : "zapret1");
                ResetUpdateView();
                SetRoot(root, false);
                ApplyStatus();
                if (proc.Running) Toast("Движок изменится при запуске выбранной стратегии");
            };
            var timeout = G<ComboBox>("ProbeTimeout");
            int[] seconds = { 2, 3, 5, 7, 10 };
            foreach (int value in seconds) timeout.Items.Add(value + " с");
            timeout.SelectedIndex = Array.IndexOf(seconds, ProbeTimeoutMs / 1000);
            timeout.SelectionChanged += (s, e) =>
            {
                if (timeout.SelectedIndex >= 0) settings.Set("probeTimeout", seconds[timeout.SelectedIndex].ToString());
            };
            var startWithWindows = G<CheckBox>("ChkAutostart");
            startWithWindows.IsEnabled = AppDistribution.IsInstalled();
            startWithWindows.IsChecked = startWithWindows.IsEnabled && IsAutostart();
            win.Topmost = settings.GetBool("onTop");
            UpdatePinVisual();
            if (shotPath != null) { StartShot(); return; }
            PlaceWindow();
            loaded = true;
            BuildTray();
            if (startWithWindows.IsChecked == true && HasLegacyAutostart()) SetAutostart(true);

            win.SourceInitialized += (s, e) => Dwm.Apply(win);
            bool toTray = Array.IndexOf(args, "--tray") >= 0 && settings.GetBool("startInTray");
            if (!toTray) win.Show();

            timer.Tick += (s, e) => OnTick();
            timer.Start();
            NetworkChange.NetworkAddressChanged += (s, e) => win.Dispatcher.BeginInvoke(new Action(() =>
            {
                RefreshRoute();
                probeDue = DateTime.UtcNow.AddSeconds(3);
            }));
            var ignored = RunProbes();
            var appUpdateCheck = CheckApplicationUpdate(false);
            StartHalo();
        }

        // ---------- Screenshot mode: renders a page to PNG without changing anything ----------
        private void StartShot()
        {
            string page = Program.Arg(args, "--page") ?? "overview";
            int delay;
            if (!int.TryParse(Program.Arg(args, "--delay") ?? "9", out delay)) delay = 9;
            win.ShowActivated = false;
            win.ShowInTaskbar = false;
            win.Left = -4000;
            win.Top = 0;
            G<Border>("Root").Background = B("#FF17181E");
            var nav = new Dictionary<string, string> { { "overview", "NavOverview" }, { "strategies", "NavStrategies" }, { "lists", "NavLists" }, { "tests", "NavTests" }, { "network", "NavNetwork" }, { "more", "NavMore" } };
            if (nav.ContainsKey(page)) G<RadioButton>(nav[page]).IsChecked = true;
            string segment = Program.Arg(args, "--shot-list");
            if (segment != null) G<RadioButton>("Seg" + segment).IsChecked = true;
            if (page == "more" && Array.IndexOf(args, "--shot-expanded") >= 0)
                G<Expander>("WarpTools").IsExpanded = true;
            if (Array.IndexOf(args, "--compact") >= 0) SetCompact(true);
            win.Show();
            bool captureApps = Array.IndexOf(args, "--shot-apps") >= 0;
            string captureModal = Program.Arg(args, "--shot-modal");
            if (captureApps || captureModal != null || Program.Arg(args, "--shot-routes") != null)
            {
                if (captureApps) EditWarpApps();
                else if (captureModal == "warp") ChooseWarpEndpoint();
                else if (captureModal == "dns") ShowDnsBenchmark();
                else if (captureModal == "telegram") ChooseTgRelay();
                else if (captureModal == "share") ShareSettings();
                else if (captureModal == "generator") ChooseWarpGenerator();
                else if (captureModal == "generation") ChooseWarpGenerationVariant();
                else if (captureModal == "region") ChooseWarpGenerationRegion();
                else if (captureModal == "template") ChooseTemplateEndpoint("engage.cloudflareclient.com:2408");
                else if (captureModal == "amnezia") ChooseAmneziaInstallSource();
                else if (captureModal == "strategy-picker") ToggleAutoPick();
                else if (captureModal == "warp-picker") { var capture = AutoPickWarp(); }
                else if (captureModal == "auto-config") ShowAutoConfigure();
                else if (captureModal == "network-profiles") ShowNetworkProfiles();
                else if (captureModal == "exit") ConfirmExit();
                else if (captureModal == "tachyon")
                    ChooseTachyonSets(LoadTachyonCatalog(2000).Where(CanUseTachyonWithZapret).ToArray(),
                        new HashSet<string>(), win, "Наборы правил Zapret", false);
                else if (captureModal == "confirm") ConfirmWarp("Новый профиль WARP", "Создать",
                    "Профиль выдаёт warp-workers.warp-api.cfd.", "Сервис получает доступ к закрытому ключу профиля.");
                else EditWarpRoutes();
                Application.Current.Shutdown();
                return;
            }
            timer.Tick += (s, e) => OnTick();
            timer.Start();
            var ignored = RunProbes();
            string shotToast = Program.Arg(args, "--shot-toast");
            if (shotToast != null) Toast(shotToast);
            if (Array.IndexOf(args, "--find-tg") >= 0) { var findRun = FindPublicProxies(); }
            if (Array.IndexOf(args, "--simulate-change") >= 0)
            {
                var change = new DispatcherTimer { Interval = TimeSpan.FromSeconds(3) };
                change.Tick += (s, e) => { change.Stop(); OnConnectionChanged("проверка"); };
                change.Start();
            }

            var done = new DispatcherTimer { Interval = TimeSpan.FromSeconds(delay) };
            done.Tick += (s, e) =>
            {
                done.Stop();
                FrameworkElement el = G<Border>("Root");
                win.UpdateLayout();
                if (Array.IndexOf(args, "--shot-full-page") >= 0)
                {
                    var scroll = G<ScrollViewer>("Page" + char.ToUpperInvariant(page[0]) + page.Substring(1));
                    win.MaxHeight = double.PositiveInfinity;
                    win.Height += Math.Max(0, scroll.ExtentHeight - scroll.ViewportHeight);
                    win.UpdateLayout();
                }
                var rtb = new RenderTargetBitmap((int)el.ActualWidth, (int)el.ActualHeight, 96, 96, PixelFormats.Pbgra32);
                rtb.Render(el);
                var enc = new PngBitmapEncoder();
                enc.Frames.Add(BitmapFrame.Create(rtb));
                using (IO.FileStream f = IO.File.Create(shotPath)) enc.Save(f);
                Application.Current.Shutdown();
            };
            done.Start();
        }

        // ---------- Construction ----------
        private void BuildStaticRows()
        {
            StackPanel health = G<StackPanel>("HealthList");
            foreach (string g in targets.Concat(new[] { telegramDesktop }).Select(t => t.Group).Distinct())
            {
                var row = new Grid { Margin = new Thickness(0, 3, 0, 3) };
                if (g == telegramDesktop.Group) row.Visibility = Visibility.Collapsed;
                var dot = new Shape.Ellipse { Width = 8, Height = 8, Fill = Grey, HorizontalAlignment = HorizontalAlignment.Left };
                var name = new TextBlock { Text = g, Margin = new Thickness(16, 0, 0, 0) };
                var value = new TextBlock { Text = "ожидание", Foreground = Muted, HorizontalAlignment = HorizontalAlignment.Right, FontSize = 12 };
                row.Children.Add(dot); row.Children.Add(name); row.Children.Add(value);
                health.Children.Add(row);
                healthRows[g] = Tuple.Create(dot, value);
            }

            StackPanel list = G<StackPanel>("ProbeList");
            foreach (ProbeTarget t in targets.Concat(new[] { telegramDesktop }))
            {
                var card = new Border { Background = CardBg, BorderBrush = Line, BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(8), Padding = new Thickness(12, 8, 12, 8), Margin = new Thickness(0, 0, 0, 5) };
                var grid = new Grid();
                grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(14) });
                grid.ColumnDefinitions.Add(new ColumnDefinition());
                grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(66) });
                grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                var dot = new Shape.Ellipse { Width = 8, Height = 8, Fill = Grey, HorizontalAlignment = HorizontalAlignment.Left, VerticalAlignment = VerticalAlignment.Center };
                var names = new StackPanel();
                names.Children.Add(new TextBlock { Text = t.Name, FontSize = 12.5, TextTrimming = TextTrimming.CharacterEllipsis });
                names.Children.Add(new TextBlock { Text = t.Host, FontSize = 10.5, Foreground = Muted, TextTrimming = TextTrimming.CharacterEllipsis });
                var spark = new Canvas { Width = 58, Height = 24, VerticalAlignment = VerticalAlignment.Center, ClipToBounds = true };
                var value = new TextBlock { Text = "—", FontSize = 11.5, TextAlignment = TextAlignment.Right, TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center };
                Grid.SetColumn(names, 1); Grid.SetColumn(spark, 2); Grid.SetColumn(value, 3);
                grid.Children.Add(dot); grid.Children.Add(names); grid.Children.Add(spark); grid.Children.Add(value);
                card.Child = grid;
                list.Children.Add(card);
                if (t == telegramDesktop) card.Visibility = Visibility.Collapsed;
                probeRows[t] = new ProbeRow { Dot = dot, Value = value, Spark = spark, Card = card };
            }

            StackPanel net = G<StackPanel>("NetInfo");
            foreach (string k in new[] { "Маршрут", "Адаптер", "Скорость линка", "Шлюз", "DNS", "TCP-соединения", "Принято всего", "Отправлено всего", "Ошибки и отбросы" }) AddInfo(net, k);
            StackPanel p = G<StackPanel>("ProcInfo");
            foreach (string k in new[] { "Состояние", "Стратегия", "PID", "Время работы", "Процессор", "Память" }) AddInfo(p, k);
        }

        private void AddInfo(Panel parent, string label)
        {
            var g = new Grid { Margin = new Thickness(0, 2, 0, 2) };
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.Children.Add(new TextBlock { Text = label, Foreground = Muted, FontSize = 12, TextWrapping = TextWrapping.Wrap });
            var v = new TextBlock { Text = "—", FontSize = 12, Margin = new Thickness(8, 0, 0, 0),
                TextAlignment = TextAlignment.Right, TextWrapping = TextWrapping.Wrap };
            Grid.SetColumn(v, 1);
            g.Children.Add(v);
            parent.Children.Add(g);
            info[label] = v;
        }

        private void WireEvents()
        {
            var pages = new Dictionary<string, string> { { "NavOverview", "PageOverview" }, { "NavStrategies", "PageStrategies" }, { "NavLists", "PageLists" }, { "NavTests", "PageTests" }, { "NavNetwork", "PageNetwork" }, { "NavMore", "PageMore" } };
            foreach (KeyValuePair<string, string> pair in pages)
            {
                string target = pair.Value;
                bool isStrategies = target == "PageStrategies";
                G<RadioButton>(pair.Key).Checked += (s, e) =>
                {
                    foreach (string page in pages.Values) G<UIElement>(page).Visibility = page == target ? Visibility.Visible : Visibility.Collapsed;
                    if (isStrategies) ReloadStrategies();
                };
            }

            G<Button>("BtnClose").Click += (s, e) => ConfirmExit();
            G<Button>("BtnHide").Click += (s, e) => win.Hide();
            G<Button>("BtnPin").Click += (s, e) => { var c = G<CheckBox>("ChkOnTop"); c.IsChecked = c.IsChecked != true; };
            G<Button>("BtnCompact").Click += (s, e) => SetCompact(!compact);
            G<Button>("BtnPower").Click += (s, e) => TogglePower();
            G<Button>("BtnQuickTest").Click += async (s, e) => await RunProbes();
            G<Button>("BtnRunProbes").Click += async (s, e) => await RunProbes();
            G<Button>("BtnExplainRoute").Click += (s, e) => ShowRouteExplanation();
            G<Button>("BtnRunSuite").Click += (s, e) => ToggleAutoPick();
            G<Button>("BtnZapretPickReport").Click += (s, e) => ExportZapretReport();
            G<Button>("BtnWarpPickReport").Click += (s, e) =>
            {
                if (!warpBusy && !autoConfiguring) ExportReport(ReadWarpPickReport(), "warp");
            };
            UpdateReportButtons();
            G<Button>("BtnAutoConfigure").Click += (s, e) => ShowAutoConfigure();
            G<Button>("BtnNetworkProfiles").Click += (s, e) => ShowNetworkProfiles();
            G<TextBox>("PingTargetInput").Text = settings.Get("pingTarget", DefaultPingTarget);
            G<Button>("BtnPingTarget").Click += async (s, e) => await ApplyPingTarget();
            G<TextBox>("PingTargetInput").KeyDown += async (s, e) =>
            {
                if (e.Key == System.Windows.Input.Key.Enter && G<Button>("BtnPingTarget").IsEnabled)
                    await ApplyPingTarget();
            };
            UpdatePingTargetLabel();
            G<Button>("BtnCheckUpdate").Click += async (s, e) => await CheckUpdate();
            G<Button>("BtnGitHubDiagnostics").Click += async (s, e) => await CheckGitHubEndpoints();
            G<Button>("BtnInstallUpdate").Click += async (s, e) => await InstallUpdate();
            G<Button>("BtnInstallApp").Click += async (s, e) => await InstallApplicationUpdate(false);
            G<Button>("BtnUpdateApp").Click += async (s, e) => await CheckApplicationUpdate(true);
            var autoAppUpdate = G<CheckBox>("ChkAutoAppUpdate");
            autoAppUpdate.IsEnabled = AppDistribution.IsInstalled();
            autoAppUpdate.IsChecked = autoAppUpdate.IsEnabled && settings.GetBool("autoAppUpdate");
            autoAppUpdate.ToolTip = autoAppUpdate.IsEnabled ? null : "Доступно после установки через Setup.exe";
            ToolTipService.SetShowOnDisabled(autoAppUpdate, true);
            autoAppUpdate.Checked += (s, e) => settings.SetBool("autoAppUpdate", true);
            autoAppUpdate.Unchecked += (s, e) => settings.SetBool("autoAppUpdate", false);
            G<TextBlock>("AppUpdateStatus").Text = "Версия " + Assembly.GetExecutingAssembly().GetName().Version.ToString(3) +
                (autoAppUpdate.IsEnabled ? "" : " · портативный запуск");

            CheckBox top = G<CheckBox>("ChkOnTop");
            RoutedEventHandler topChanged = (s, e) =>
            {
                if (!loaded) return;
                win.Topmost = top.IsChecked == true;
                settings.SetBool("onTop", win.Topmost);
                UpdatePinVisual();
            };
            top.Checked += topChanged; top.Unchecked += topChanged;

            CheckBox auto = G<CheckBox>("ChkAutoProbe");
            RoutedEventHandler autoChanged = (s, e) => { if (loaded) settings.SetBool("autoProbe", auto.IsChecked == true); };
            auto.Checked += autoChanged; auto.Unchecked += autoChanged;

            CheckBox tr = G<CheckBox>("ChkTrayStart");
            RoutedEventHandler trChanged = (s, e) =>
            {
                if (!loaded) return;
                settings.SetBool("startInTray", tr.IsChecked == true);
                if (IsAutostart()) SetAutostart(true);
            };
            tr.Checked += trChanged; tr.Unchecked += trChanged;

            CheckBox boot = G<CheckBox>("ChkAutostart");
            RoutedEventHandler bootChanged = (s, e) => { if (loaded) SetAutostart(boot.IsChecked == true); };
            boot.Checked += bootChanged; boot.Unchecked += bootChanged;

            win.LocationChanged += (s, e) =>
            {
                if (!loaded || !win.IsVisible || win.WindowState != WindowState.Normal) return;
                settings.Set("left", ((int)win.Left).ToString());
                settings.Set("top", ((int)win.Top).ToString());
            };
            win.Closing += (s, e) => { if (shotPath == null && !exiting) { e.Cancel = true; win.Hide(); } };
            toastTimer.Tick += (s, e) => DismissToast();
            G<Button>("BtnDismissToast").Click += (s, e) => DismissToast();
        }

        private void PlaceWindow()
        {
            Rect area = SystemParameters.WorkArea;
            double left, top;
            bool hasSaved = double.TryParse(settings.Get("left"), out left) & double.TryParse(settings.Get("top"), out top);
            bool visible = hasSaved
                && left + 80 > SystemParameters.VirtualScreenLeft
                && left < SystemParameters.VirtualScreenLeft + SystemParameters.VirtualScreenWidth - 80
                && top >= SystemParameters.VirtualScreenTop
                && top < SystemParameters.VirtualScreenTop + SystemParameters.VirtualScreenHeight - 80;
            win.Left = visible ? left : area.Right - FullWidth - 12;
            win.Top = visible ? top : Math.Max(area.Top + 12, area.Bottom - FullHeight - 12);
        }

        private void BuildTray()
        {
            tray = new WF.NotifyIcon { Text = "GoyDPI", Visible = true };
            try { tray.Icon = System.Drawing.Icon.ExtractAssociatedIcon(Assembly.GetExecutingAssembly().Location); }
            catch { tray.Icon = System.Drawing.SystemIcons.Application; }
            var menu = new WF.ContextMenuStrip();
            menu.Items.Add("Открыть", null, (s, e) => ShowWindow());
            trayPower = new WF.ToolStripMenuItem("Запустить", null, (s, e) => TogglePower());
            menu.Items.Add(trayPower);
            menu.Items.Add("Профили сети…", null, (s, e) => { ShowWindow(); ShowNetworkProfiles(); });
            menu.Items.Add("Проверить задержку", null, async (s, e) => { ShowWindow(); G<RadioButton>("NavTests").IsChecked = true; await RunProbes(); });
            menu.Items.Add(new WF.ToolStripSeparator());
            menu.Items.Add("Закрыть виджет", null, (s, e) => Exit());
            tray.ContextMenuStrip = menu;
            tray.MouseClick += (s, e) => { if (e.Button == WF.MouseButtons.Left) { if (win.IsVisible) win.Hide(); else ShowWindow(); } };
        }

        private void RefreshNetworkProfileLabel()
        {
            G<Button>("BtnNetworkProfiles").Content = "Профиль · " +
                WindowsNetworkProfiles.All().First(profile => profile.Key == WindowsNetworkProfiles.ActiveId).Value;
        }

        private void ShowNetworkProfiles()
        {
            var dialog = WidgetModal("Профили сети", 390);
            var panel = ModalBody(dialog, "Смена профиля доступна после отключения подключения.");
            var profiles = new ComboBox { DisplayMemberPath = "Value", Margin = new Thickness(0, 0, 0, 8) };
            Action reload = () =>
            {
                profiles.ItemsSource = WindowsNetworkProfiles.All();
                profiles.SelectedItem = WindowsNetworkProfiles.All().First(p => p.Key == WindowsNetworkProfiles.ActiveId);
            };
            reload();
            panel.Children.Add(profiles);
            panel.Children.Add(new TextBlock { Text = "Название профиля", Foreground = Muted, Margin = new Thickness(0, 0, 0, 3) });
            var name = new TextBox { Style = (Style)win.FindResource("Input"), MaxLength = 60,
                ToolTip = "Название нового профиля или выбранного профиля" };
            var message = new TextBlock { Foreground = Amber, TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 6, 0, 0) };
            panel.Children.Add(name);
            panel.Children.Add(message);
            var actions = new WrapPanel { Margin = new Thickness(0, 8, 0, 0) };
            var change = new Button { Content = "Выбрать", Style = (Style)win.FindResource("PrimaryBtn") };
            var create = new Button { Content = "Создать", Style = (Style)win.FindResource("Btn"), Margin = new Thickness(6, 0, 0, 0) };
            var rename = new Button { Content = "Переименовать", Style = (Style)win.FindResource("Btn"), Margin = new Thickness(6, 0, 0, 0) };
            actions.Children.Add(change);
            actions.Children.Add(create);
            actions.Children.Add(rename);
            panel.Children.Add(actions);
            Action<bool> save = isNew =>
            {
                string text = name.Text.Trim();
                if (text.Length == 0) { message.Text = "Введите название профиля."; return; }
                var selection = profiles.SelectedItem as KeyValuePair<string, string>?;
                string id = isNew ? "custom-" + Guid.NewGuid().ToString("N") : selection.GetValueOrDefault().Key;
                if (id == null) return;
                if (WindowsNetworkProfiles.All().Any(p => p.Key != id && p.Value.Equals(text, StringComparison.OrdinalIgnoreCase)))
                { message.Text = "Такое название уже есть."; return; }
                try
                {
                    WindowsNetworkProfiles.SaveName(id, text);
                    reload();
                    profiles.SelectedItem = WindowsNetworkProfiles.All().First(p => p.Key == id);
                    RefreshNetworkProfileLabel();
                    message.Text = "";
                }
                catch (Exception ex) { message.Text = ex.Message; }
            };
            create.Click += (s, e) => save(true);
            rename.Click += (s, e) => save(false);
            change.Click += (s, e) =>
            {
                if (!(profiles.SelectedItem is KeyValuePair<string, string>)) return;
                string id = ((KeyValuePair<string, string>)profiles.SelectedItem).Key;
                if (id == WindowsNetworkProfiles.ActiveId) { dialog.Close(); return; }
                var running = Zapret.ReadProcess();
                if (NetworkChangeInProgress || appUpdateBusy || listsDirty || running.Running || running.IsService ||
                    WarpTunnel.Status().HasValue || tgBridge != null)
                { message.Text = "Отключите Zapret, WARP и прокси, завершите проверки и сохраните списки."; return; }
                if (shotPath != null) return;
                try
                {
                    Bundle.LockBase(WindowsNetworkProfiles.RuntimeRoot);
                    Process.Start(new ProcessStartInfo(Assembly.GetExecutingAssembly().Location,
                        "--network-profile " + id + " --wait-exit " + Process.GetCurrentProcess().Id) { UseShellExecute = false });
                    dialog.Close();
                    Exit();
                }
                catch (Exception ex) { message.Text = ex.Message; }
            };
            ShowWidgetModal(dialog, panel);
        }

        public void ShowWindow()
        {
            if (!win.IsVisible) win.Show();
            win.WindowState = WindowState.Normal;
            win.Activate();
        }

        private void Exit()
        {
            if (autoConfiguring) { Toast("Сначала завершите или отмените настройку"); return; }
            exiting = true;
            serviceDns.Stop();
            StopTgBridge();
            timer.Stop();
            if (tray != null) { tray.Visible = false; tray.Dispose(); }
            Application.Current.Shutdown();
        }

        private void ConfirmExit()
        {
            if (ConfirmWarp("Закрыть виджет?", "Закрыть", "Проверки и локальный прокси остановятся.",
                "Запущенные службы продолжат работу.")) Exit();
        }

        // ---------- Periodic work ----------
        private void OnTick()
        {
            tick++;
            if (shotPath == null && tick % 30 == 0 && G<CheckBox>("ChkAutoAppUpdate").IsChecked == true &&
                !appUpdateBusy && !NetworkChangeInProgress)
            {
                if (availableAppUpdate != null && availableAppUpdate.FeedTag == null &&
                    DateTime.UtcNow >= retryAppInstall && !WarpTunnel.Status().HasValue && tgBridge == null)
                {
                    var installation = InstallApplicationUpdate(true);
                }
                else if ((availableAppUpdate == null || availableAppUpdate.FeedTag != null) &&
                    DateTime.UtcNow >= nextAppUpdateCheck)
                {
                    var check = CheckApplicationUpdate(false);
                }
            }
            if (tick % 5 == 0 && G<UIElement>("PageMore").Visibility == Visibility.Visible) RefreshWarp();
            if (tick % 2 == 1) RefreshRoute();
            if (probeDue.HasValue && DateTime.UtcNow >= probeDue.Value && !probing && !NetworkChangeInProgress && !tgFinding)
            {
                probeDue = null;
                var dueRun = RunProbes();
            }
            UpdateTraffic();
            if (tick % 2 == 0) RefreshProcessAsync();
            if (tick % 2 == 1) { var ping = RefreshPingAsync(); }
            if (tick % 5 == 0) UpdateNetInfo();
            if (tick % 30 == 0 && G<CheckBox>("ChkAutoProbe").IsChecked == true) { var ignored = RunProbes(); }
            if (tick % 60 == 0 && G<UIElement>("PageStrategies").Visibility == Visibility.Visible) ReloadStrategies();
        }

        private const string DefaultPingTarget = "1.1.1.1";
        private string NetworkRouteTarget
        {
            get
            {
                IPAddress address;
                return IPAddress.TryParse(settings.Get("pingTargetAddress"), out address) &&
                    address.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork
                    ? address.ToString() : DefaultPingTarget;
            }
        }

        private void UpdatePingTargetLabel()
        {
            string target = settings.Get("pingTarget", DefaultPingTarget);
            G<TextBlock>("PingHeading").Text = "Пинг до " + target;
            G<TextBlock>("PingHeading").ToolTip = NetworkRouteTarget;
        }

        private async Task ApplyPingTarget()
        {
            var button = G<Button>("BtnPingTarget");
            var status = G<TextBlock>("PingTargetStatus");
            string target = G<TextBox>("PingTargetInput").Text.Trim();
            button.IsEnabled = false;
            try
            {
                IPAddress address;
                if (!IPAddress.TryParse(target, out address))
                {
                    if (Uri.CheckHostName(target) != UriHostNameType.Dns) throw new FormatException();
                    var lookup = Dns.GetHostAddressesAsync(target);
                    if (await Task.WhenAny(lookup, Task.Delay(ProbeTimeoutMs)) != lookup) throw new TimeoutException();
                    address = (await lookup).FirstOrDefault(ip => ip.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork);
                }
                if (address == null || address.AddressFamily != System.Net.Sockets.AddressFamily.InterNetwork ||
                    address.Equals(IPAddress.Any) || address.Equals(IPAddress.Broadcast) || address.GetAddressBytes()[0] >= 224)
                    throw new FormatException();
                settings.Set("pingTarget", target);
                settings.Set("pingTargetAddress", address.ToString());
                pingWindow.Clear();
                pingSeries.Clear();
                pingTotal = 0;
                pingScale = 20;
                foreach (var marker in markers) marker.PingIndex = int.MinValue;
                UpdatePingTargetLabel();
                status.Text = target == address.ToString() ? "" : "IPv4 · " + address;
                RefreshRoute();
                UpdatePingMetrics(-1);
                await RefreshPingAsync();
            }
            catch { status.Text = "Укажите IPv4-адрес или имя хоста с IPv4-записью."; }
            finally { button.IsEnabled = true; }
        }

        private bool ExportReport(string report, string kind, Window owner = null)
        {
            if (string.IsNullOrWhiteSpace(report)) { Toast("Отчёт ещё не готов"); return false; }
            var save = new Microsoft.Win32.SaveFileDialog
            {
                FileName = "GoyDPI-" + kind + "-" + DateTime.Now.ToString("yyyyMMdd-HHmmss") + ".txt",
                DefaultExt = ".txt", AddExtension = true, Filter = "Текстовый отчёт (*.txt)|*.txt",
                OverwritePrompt = true
            };
            if (save.ShowDialog(owner ?? win) != true) return false;
            try
            {
                IO.File.WriteAllText(save.FileName, report, System.Text.Encoding.UTF8);
                return true;
            }
            catch (IO.IOException) { Toast("Не удалось сохранить отчёт"); }
            catch (UnauthorizedAccessException) { Toast("Нет доступа к файлу"); }
            return false;
        }

        private void UpdateReportButtons()
        {
            G<Button>("BtnWarpPickReport").IsEnabled = !warpBusy && !autoConfiguring &&
                !string.IsNullOrWhiteSpace(ReadWarpPickReport());
            G<Button>("BtnZapretPickReport").IsEnabled = !picking && !autoConfiguring &&
                IO.File.Exists(Bundle.PickFile(Bundle.DefaultBase, "autopick-detail", UseZapret2));
        }

        private void ExportZapretReport()
        {
            if (picking || autoConfiguring) return;
            try { ExportReport(IO.File.ReadAllText(Bundle.PickFile(Bundle.DefaultBase, "autopick-detail", UseZapret2)),
                UseZapret2 ? "zapret2" : "zapret1"); }
            catch (IO.IOException) { Toast("Отчёт ещё не готов"); }
            catch (UnauthorizedAccessException) { Toast("Отчёт недоступен"); }
        }

        private void RefreshRoute()
        {
            NetworkInterface n = Net.BestInterface(NetworkRouteTarget);
            nic = n;
            routeVpn = Net.IsVpn(Net.BestInterface(DefaultPingTarget)) || Net.IsVpn(Net.BestInterface("162.159.135.232"));
            ApplyStatus();
            UpdateNetInfo();
            DetectConnectionChange();
        }

        private void DetectConnectionChange()
        {
            string key = (nic != null ? nic.Id : "none") + "|" + routeVpn + "|" + proc.Running + "|" + proc.Strategy;
            if (connKey == null)
            {
                connKey = key;
                lastVpn = routeVpn;
                lastRunning = proc.Running;
                lastStrategy = proc.Strategy;
                return;
            }
            if (key == connKey) return;
            connKey = key;

            string label = nic == null ? "нет сети"
                : routeVpn != lastVpn ? (routeVpn ? "VPN вкл" : "VPN выкл")
                : proc.Running != lastRunning ? (proc.Running ? "обход вкл" : "обход выкл")
                : proc.Strategy != lastStrategy ? StrategyMarkerName()
                : "сеть";
            lastVpn = routeVpn;
            lastRunning = proc.Running;
            lastStrategy = proc.Strategy;
            OnConnectionChanged(label);
        }

        private string StrategyMarkerName()
        {
            StrategyInfo s = strategies.FirstOrDefault(x => x.Name.Equals(proc.Strategy, StringComparison.OrdinalIgnoreCase));
            return s != null ? s.ShortName : "стратегия";
        }

        // Current metrics are measured again for the new route. Chart history stays, with a marker at the switch.
        private void OnConnectionChanged(string label)
        {
            probeEpoch++;
            changeRetries = 1;
            probeDue = DateTime.UtcNow.AddSeconds(2.5);

            if (!picking)
            {
                markers.Add(new ChartMarker { TrafficIndex = trafficTotal, PingIndex = pingTotal, Label = label, Color = nic == null ? Red : routeVpn ? Amber : Green });
                markers.RemoveAll(m => trafficTotal - m.TrafficIndex >= GraphPoints && pingTotal - m.PingIndex >= GraphPoints);
            }

            pingWindow.Clear();
            G<TextBlock>("MPing").Text = "—";
            G<TextBlock>("MJitter").Text = "—";
            G<TextBlock>("MLoss").Text = "—";
            G<TextBlock>("PingRange").Text = "";

            foreach (ProbeTarget t in targets.Concat(new[] { telegramDesktop }))
            {
                if (t.History.Count > 0 && !double.IsNaN(t.History[t.History.Count - 1])) t.History.Add(double.NaN);
                t.Last = null;
                ProbeRow row = probeRows[t];
                row.Dot.Fill = Blue;
                row.Value.Inlines.Clear();
                row.Value.Inlines.Add(new System.Windows.Documents.Run("обновляю…") { Foreground = Muted });
            }
            foreach (var pair in healthRows)
            {
                pair.Value.Item1.Fill = Blue;
                pair.Value.Item2.Text = "обновляю…";
                pair.Value.Item2.Foreground = Muted;
            }
            SetProbeStatus("Обновляю…");
        }

        private async void RefreshProcessAsync()
        {
            if (procBusy) return;
            procBusy = true;
            try
            {
                ProcessState st = await Task.Run(() => Zapret.ReadProcess());
                if (st.Running && lastCpu >= 0)
                {
                    double elapsed = (DateTime.UtcNow - lastCpuAt).TotalSeconds;
                    if (elapsed > 0) cpuPercent = Math.Max(0, (st.CpuTicks - lastCpu) / 1e7 / elapsed / Environment.ProcessorCount * 100);
                }
                lastCpu = st.Running ? st.CpuTicks : -1;
                lastCpuAt = DateTime.UtcNow;
                proc = st;
                ApplyStatus();
                DetectConnectionChange();
            }
            catch { }
            finally { procBusy = false; }
        }

        private async Task RefreshPingAsync()
        {
            if (pingBusy) return;
            pingBusy = true;
            try
            {
                int timeout = ProbeTimeoutMs;
                string target = NetworkRouteTarget;
                long ms = await Task.Run(() => Net.PingOnce(target, timeout));
                if (NetworkRouteTarget != target) return;
                pingWindow.Add(ms);
                if (pingWindow.Count > 30) pingWindow.RemoveAt(0);
                pingSeries.Add(ms >= 0 ? ms : double.NaN);
                pingTotal++;
                if (pingSeries.Count > GraphPoints) pingSeries.RemoveAt(0);
                UpdatePingMetrics(ms);
            }
            finally { pingBusy = false; }
        }

        private void UpdatePingMetrics(long now)
        {
            List<long> good = pingWindow.Where(v => v >= 0).ToList();
            G<TextBlock>("MPing").Text = now >= 0 ? now + " мс" : "нет";
            double jitter = 0;
            for (int i = 1; i < good.Count; i++) jitter += Math.Abs(good[i] - good[i - 1]);
            G<TextBlock>("MJitter").Text = good.Count > 1 ? (jitter / (good.Count - 1)).ToString("0.#") + " мс" : "—";
            G<TextBlock>("MLoss").Text = pingWindow.Count > 0 ? ((pingWindow.Count - good.Count) * 100 / pingWindow.Count) + " %" : "—";
            G<TextBlock>("PingRange").Text = good.Count == 0 ? "—" : "мин " + good.Min() + " · макс " + good.Max() + " мс";
            double pingPeak = pingSeries.Where(v => !double.IsNaN(v)).DefaultIfEmpty(0).Max();
            pingScale = Math.Max(Math.Max(20, pingPeak * 1.2), pingScale * 0.97);
            DrawChart(G<Canvas>("PingGraph"), new[] { Tuple.Create<IList<double>, Brush, Brush>(pingSeries, Blue, BlueFill) }, pingScale, true,
                "до " + (int)pingScale + " мс · 6 мин");
            if (compact) ApplyStatus();
        }

        private void UpdateTraffic()
        {
            NetworkInterface n = nic;
            try
            {
                // Every second adds one point, so a network switch shows as a gap instead of wiping the chart.
                if (n == null)
                {
                    lastRx = -1;
                    lastNicId = "";
                    if (rxSeries.Count > 0) AddTraffic(double.NaN, double.NaN);
                }
                else
                {
                    IPInterfaceStatistics stats = n.GetIPStatistics();
                    if (n.Id != lastNicId) { lastNicId = n.Id; lastRx = -1; }
                    if (lastRx >= 0 && stats.BytesReceived >= lastRx && stats.BytesSent >= lastTx)
                        AddTraffic(stats.BytesReceived - lastRx, stats.BytesSent - lastTx);
                    else if (rxSeries.Count > 0) AddTraffic(double.NaN, double.NaN);
                    lastRx = stats.BytesReceived;
                    lastTx = stats.BytesSent;
                }
                if (rxSeries.Count == 0) return;

                double rxNow = rxSeries[rxSeries.Count - 1], txNow = txSeries[txSeries.Count - 1];
                string now = double.IsNaN(rxNow) ? "переключение…" : "↓ " + Net.Speed(rxNow) + "   ↑ " + Net.Speed(txNow);
                G<TextBlock>("TrafficNow").Text = now;
                G<TextBlock>("TrafficNow2").Text = now;
                double peak = rxSeries.Concat(txSeries).Where(v => !double.IsNaN(v)).DefaultIfEmpty(0).Max();
                trafficScale = Math.Max(Math.Max(1024, peak * 1.15), trafficScale * 0.98);
                string scale = "до " + Net.Speed(trafficScale) + " · 3 мин";
                var series = new[]
                {
                    Tuple.Create<IList<double>, Brush, Brush>(rxSeries, Blue, BlueFill),
                    Tuple.Create<IList<double>, Brush, Brush>(txSeries, Green, GreenFill)
                };
                if (G<UIElement>("PageOverview").Visibility == Visibility.Visible) DrawChart(G<Canvas>("TrafficGraph"), series, trafficScale, false, scale);
                if (G<UIElement>("PageNetwork").Visibility == Visibility.Visible) DrawChart(G<Canvas>("TrafficGraph2"), series, trafficScale, false, scale);
            }
            catch { }
        }

        private void AddTraffic(double rx, double tx)
        {
            rxSeries.Add(rx);
            txSeries.Add(tx);
            trafficTotal++;
            if (rxSeries.Count > GraphPoints) { rxSeries.RemoveAt(0); txSeries.RemoveAt(0); }
        }

        private void UpdateNetInfo()
        {
            NetworkInterface n = nic;
            info["Маршрут"].Text = n == null ? "нет маршрута" : Net.IsVpn(n) ? "через VPN" : "напрямую";
            info["Маршрут"].ToolTip = "Маршрут Windows до " + NetworkRouteTarget;
            info["Маршрут"].Foreground = n == null ? Red : Net.IsVpn(n) ? Amber : Green;
            info["Состояние"].Text = proc.Running ? (proc.IsService ? "служба работает" : "работает") : "остановлен";
            info["Состояние"].Foreground = proc.Running ? Green : Muted;
            info["Стратегия"].Text = proc.Running ? (proc.Strategy.Length > 0 ? proc.Strategy : "не определена") : "—";
            info["PID"].Text = proc.Running ? proc.Pid.ToString() : "—";
            info["Время работы"].Text = proc.Running ? Uptime() : "—";
            info["Процессор"].Text = proc.Running ? cpuPercent.ToString("0.0") + " %" : "—";
            info["Память"].Text = proc.Running ? Net.Size(proc.Memory) : "—";
            if (n == null)
            {
                foreach (string key in new[] { "Адаптер", "Скорость линка", "Шлюз", "DNS", "Принято всего", "Отправлено всего", "Ошибки и отбросы" })
                    info[key].Text = "—";
                return;
            }
            try
            {
                IPInterfaceProperties ip = n.GetIPProperties();
                IPInterfaceStatistics s = n.GetIPStatistics();
                info["Адаптер"].Text = n.Name;
                info["Скорость линка"].Text = n.Speed > 0 ? Net.Speed(n.Speed / 8.0) : "—";
                GatewayIPAddressInformation gw = ip.GatewayAddresses.FirstOrDefault(a => a.Address.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork);
                info["Шлюз"].Text = gw != null ? gw.Address.ToString() : "—";
                info["DNS"].Text = string.Join(", ", ip.DnsAddresses.Where(a => a.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork).Take(2).Select(a => a.ToString()));
                TcpConnectionInformation[] tcp = IPGlobalProperties.GetIPGlobalProperties().GetActiveTcpConnections();
                info["TCP-соединения"].Text = tcp.Count(c => c.State == TcpState.Established && !System.Net.IPAddress.IsLoopback(c.RemoteEndPoint.Address)).ToString();
                info["Принято всего"].Text = Net.Size(s.BytesReceived);
                info["Отправлено всего"].Text = Net.Size(s.BytesSent);
                info["Ошибки и отбросы"].Text = (s.IncomingPacketsWithErrors + s.OutgoingPacketsWithErrors + s.IncomingPacketsDiscarded + s.OutgoingPacketsDiscarded).ToString();
            }
            catch { }
        }

        private string Uptime()
        {
            if (proc.Started == default(DateTime)) return "—";
            TimeSpan t = DateTime.Now - proc.Started;
            if (t.TotalSeconds < 0) t = TimeSpan.Zero;
            if (t.TotalDays >= 1) return (int)t.TotalDays + " д " + t.Hours + " ч";
            if (t.TotalHours >= 1) return (int)t.TotalHours + " ч " + t.Minutes + " мин";
            if (t.TotalMinutes >= 1) return (int)t.TotalMinutes + " мин";
            return t.Seconds + " с";
        }

        private void DrawChart(Canvas c, IEnumerable<Tuple<IList<double>, Brush, Brush>> series, double max, bool pingAxis, string scale)
        {
            c.Children.Clear();
            double w = c.Width, h = c.Height;
            c.Children.Add(new Shape.Line { X1 = 0, X2 = w, Y1 = h * 0.5, Y2 = h * 0.5, Stroke = Line, StrokeThickness = 1, StrokeDashArray = new DoubleCollection { 3, 4 } });

            foreach (Tuple<IList<double>, Brush, Brush> s in series)
            {
                IList<double> d = s.Item1;
                var segment = new List<Point>();
                for (int i = 0; i <= d.Count; i++)
                {
                    if (i < d.Count && !double.IsNaN(d[i]))
                    {
                        segment.Add(new Point(w * (i + GraphPoints - d.Count) / (GraphPoints - 1), h - 2 - Math.Min(1, d[i] / max) * (h - 6)));
                        continue;
                    }
                    if (segment.Count >= 2)
                    {
                        var fill = new StreamGeometry();
                        using (StreamGeometryContext g = fill.Open())
                        {
                            g.BeginFigure(new Point(segment[0].X, h), true, true);
                            g.PolyLineTo(segment, true, true);
                            g.LineTo(new Point(segment[segment.Count - 1].X, h), false, false);
                        }
                        fill.Freeze();
                        c.Children.Add(new Shape.Path { Data = fill, Fill = s.Item3 });
                        c.Children.Add(new Shape.Polyline { Points = new PointCollection(segment), Stroke = s.Item2, StrokeThickness = 1.5, StrokeLineJoin = PenLineJoin.Round });
                    }
                    segment = new List<Point>();
                }
            }

            long end = pingAxis ? pingTotal : trafficTotal;
            double lastLabelX = double.MinValue;
            foreach (ChartMarker m in markers)
            {
                long age = end - (pingAxis ? m.PingIndex : m.TrafficIndex);
                if (age < 0 || age >= GraphPoints) continue;
                double x = w * (GraphPoints - 1 - age) / (GraphPoints - 1);
                c.Children.Add(new Shape.Line { X1 = x, X2 = x, Y1 = 0, Y2 = h, Stroke = m.Color, StrokeThickness = 1, StrokeDashArray = new DoubleCollection { 2, 3 }, Opacity = 0.8 });
                if (x - lastLabelX < 58 || x < 96) continue;
                var label = new TextBlock { Text = m.Label, FontSize = 9.5, Foreground = m.Color };
                label.Measure(new Size(double.PositiveInfinity, double.PositiveInfinity));
                Canvas.SetLeft(label, Math.Max(0, x - label.DesiredSize.Width - 3));
                Canvas.SetTop(label, 0);
                c.Children.Add(label);
                lastLabelX = x;
            }

            var scaleText = new TextBlock { Text = scale, FontSize = 9.5, Foreground = Muted };
            Canvas.SetLeft(scaleText, 0);
            Canvas.SetTop(scaleText, 0);
            c.Children.Add(scaleText);
        }

        private static void DrawSpark(Canvas c, IList<double> d, Brush stroke)
        {
            c.Children.Clear();
            List<double> valid = d.Where(v => !double.IsNaN(v)).ToList();
            if (d.Count < 2 || valid.Count == 0) return;
            double max = valid.Max() * 1.15, min = valid.Min() * 0.85, range = Math.Max(1, max - min);
            var p = new PointCollection();
            for (int i = 0; i <= d.Count; i++)
            {
                if (i < d.Count && !double.IsNaN(d[i]))
                {
                    p.Add(new Point(c.Width * i / (d.Count - 1), c.Height - 2 - (d[i] - min) / range * (c.Height - 4)));
                    continue;
                }
                if (p.Count >= 2) c.Children.Add(new Shape.Polyline { Points = p, Stroke = stroke, StrokeThickness = 1.4, StrokeLineJoin = PenLineJoin.Round });
                p = new PointCollection();
            }
        }

        // ---------- Status ----------
        private void ApplyStatus()
        {
            Brush color;
            string title, sub;
            if (picking) { color = Blue; title = "Подбор стратегии"; sub = pickText; }
            else if (installing) { color = Blue; title = "Подготовка…"; sub = "Распаковка и запуск обхода"; }
            else if (root == null && !proc.Running) { color = Grey; title = "Готов к запуску"; sub = "Нажмите «Включить»"; }
            else if (proc.Running && routeVpn) { color = Amber; title = "Трафик идёт через VPN"; sub = StrategyLabel() + " · VPN включён"; }
            else if (proc.Running) { color = Green; title = "Обход активен"; sub = StrategyLabel() + " · " + Uptime(); }
            else { color = Grey; title = "Остановлен"; sub = "Стратегия: " + PlannedShortName(); }

            if (compact && pingWindow.Count > 0 && !picking && !installing)
            {
                long p = pingWindow[pingWindow.Count - 1];
                sub = StrategyLabel() + (p >= 0 ? " · " + p + " мс" : " · нет пинга");
            }

            G<TextBlock>("StatusTitle").Text = compact && proc.Running && routeVpn ? "Через VPN" : title;
            G<TextBlock>("StatusSub").Text = sub;
            G<Shape.Ellipse>("StatusDot").Fill = color;
            G<Shape.Ellipse>("StatusHalo").Fill = color;

            Button power = G<Button>("BtnPower");
            power.Content = proc.Running ? "Остановить" : "Включить";
            power.Background = proc.Running ? ButtonBg : Blue;
            power.Foreground = proc.Running ? Text : DarkText;
            power.IsEnabled = !NetworkChangeInProgress && !proc.IsService;
            power.ToolTip = proc.IsService ? "zapret уже запущен как служба Windows, виджет не может им управлять" : null;
            if (trayPower != null) { trayPower.Text = proc.Running ? "Остановить" : "Включить"; trayPower.Enabled = power.IsEnabled; }
            if (tray != null)
            {
                string t = "Zapret: " + title;
                tray.Text = t.Length > 63 ? t.Substring(0, 63) : t;
            }
            RenderStrategies();
        }

        private string StrategyLabel()
        {
            if (!proc.Running) return "Остановлен";
            StrategyInfo s = strategies.FirstOrDefault(x => x.Name.Equals(proc.Strategy, StringComparison.OrdinalIgnoreCase));
            return s != null ? "Стратегия " + s.ShortName : (proc.Strategy.Length > 0 ? proc.Strategy : "Стратегия не определена");
        }

        private StrategyInfo PlannedStrategy()
        {
            string saved = settings.Get(StrategySetting);
            return strategies.FirstOrDefault(s => s.MatchesName(saved))
                ?? strategies.FirstOrDefault(s => s.IsBest)
                ?? strategies.FirstOrDefault(s => s.MatchesName(UseZapret2 ? Bundle.Zapret2Default : Bundle.DefaultStrategy))
                ?? strategies.FirstOrDefault();
        }

        private string PlannedShortName()
        {
            StrategyInfo s = PlannedStrategy();
            return s != null ? s.ShortName : "нет";
        }

        private void StartHalo()
        {
            var a = new DoubleAnimation(0.10, 0.30, TimeSpan.FromSeconds(1.6)) { AutoReverse = true, RepeatBehavior = RepeatBehavior.Forever, EasingFunction = new SineEase() };
            G<Shape.Ellipse>("StatusHalo").BeginAnimation(UIElement.OpacityProperty, a);
        }

        private void SetCompact(bool value)
        {
            compact = value;
            double bottom = win.Top + win.Height, right = win.Left + win.Width;
            Visibility v = value ? Visibility.Collapsed : Visibility.Visible;
            G<UIElement>("NavBar").Visibility = v;
            G<UIElement>("Pages").Visibility = v;
            win.Width = value ? CompactWidth : FullWidth;
            win.Height = value ? CompactHeight : FullHeight;
            win.Left = right - win.Width;
            win.Top = Math.Max(SystemParameters.VirtualScreenTop, bottom - win.Height);
            G<Button>("BtnCompact").Content = value ? "" : "";
            ApplyStatus();
        }

        private void UpdatePinVisual()
        {
            Button b = G<Button>("BtnPin");
            b.Content = win.Topmost ? "" : "";
            b.Foreground = win.Topmost ? Blue : B("#D8DBE2");
        }

        // ---------- Actions ----------
        private bool autoConfiguring;
        private string autoConfigurationReport;
        private readonly string[] autoConfigurationStages = new string[5];

        private async Task<int> RunSetupHelper(string args)
        {
            return await Task.Run(() => Zapret.RunElevatedWait(Assembly.GetExecutingAssembly().Location, args));
        }

        private void ShowAutoConfigure()
        {
            var dialog = WidgetModal("Автонастройка GoyDPI", 460);
            var panel = ModalBody(dialog);
            var names = new[] { "Списки", "Стратегия Zapret", "WARP", "DNS WARP", "Прокси Telegram" };
            var markers = new TextBlock[names.Length];
            var stepRows = new Border[names.Length];
            var repeats = new Button[names.Length];
            for (int i = 0; i < names.Length; i++)
            {
                var row = new DockPanel();
                repeats[i] = new Button { Content = "↻", ToolTip = "Повторить · " + names[i],
                    Style = (Style)win.FindResource("Btn"), Padding = new Thickness(5, 0, 5, 0),
                    Margin = new Thickness(8, 0, 0, 0), Visibility = Visibility.Collapsed };
                DockPanel.SetDock(repeats[i], Dock.Right);
                row.Children.Add(repeats[i]);
                var marker = new TextBlock { Text = "Ожидает", Foreground = Muted, VerticalAlignment = VerticalAlignment.Center };
                markers[i] = marker;
                DockPanel.SetDock(marker, Dock.Right);
                row.Children.Add(marker);
                row.Children.Add(new TextBlock { Text = names[i], FontWeight = FontWeights.SemiBold });
                stepRows[i] = new Border { Child = row, CornerRadius = new CornerRadius(6), Background = B("#171A22"),
                    Padding = new Thickness(10, 6, 10, 6), Margin = new Thickness(0, 0, 0, 4) };
                panel.Children.Add(stepRows[i]);
            }
            int currentStep = -1;
            Action<int, string> showStep = (index, label) =>
            {
                bool active = label == "Проверка";
                if (active) currentStep = index;
                else if (currentStep == index) currentStep = -1;
                autoConfigurationStages[index] = label;
                markers[index].Text = label;
                markers[index].Foreground = active ? Blue : label == "Готово" ? Green : Amber;
                stepRows[index].Background = active ? B("#20354A") : B("#171A22");
            };
            for (int i = 0; i < names.Length; i++)
            {
                if (autoConfigurationStages[i] == null) continue;
                showStep(i, autoConfigurationStages[i]);
                repeats[i].Visibility = Visibility.Visible;
            }
            var setup = new StackPanel { Margin = new Thickness(0, 8, 0, 0) };
            panel.Children.Add(setup);
            var external = WarpSwitch("Внешний генератор WARP", false);
            external.ToolTip = "Сервис получает закрытый ключ профиля.";
            setup.Children.Add(external);
            var hint = new TextBlock { Text = WarpTunnel.Status().HasValue ? "WARP временно отключится." :
                "Windows запросит права администратора.", Foreground = Muted, Margin = new Thickness(0, 8, 0, 0) };
            setup.Children.Add(hint);

            var status = new TextBlock { Foreground = Text, TextWrapping = TextWrapping.Wrap, MaxHeight = 48 };
            status.SetBinding(FrameworkElement.ToolTipProperty, new System.Windows.Data.Binding("Text") { Source = status });
            var progressBar = new ProgressBar { Height = 3, Margin = new Thickness(0, 10, 0, 0),
                IsIndeterminate = true, Foreground = Blue, Background = B("#1CFFFFFF"), BorderThickness = new Thickness(0) };
            var progressContent = new StackPanel();
            progressContent.Children.Add(status);
            progressContent.Children.Add(progressBar);
            var progress = new Border { Background = B("#171A22"), CornerRadius = new CornerRadius(8),
                Padding = new Thickness(12, 10, 12, 10), Child = progressContent, Visibility = Visibility.Collapsed };
            panel.Children.Add(progress);

            var actions = new DockPanel { LastChildFill = false, Margin = new Thickness(0, 14, 0, 0) };
            var report = new Button { Content = "Экспорт отчёта .txt", Style = (Style)win.FindResource("Btn"),
                Visibility = string.IsNullOrWhiteSpace(autoConfigurationReport) ? Visibility.Collapsed : Visibility.Visible };
            report.Click += (sender, args) => ExportReport(autoConfigurationReport, "auto", dialog);
            actions.Children.Add(report);
            var start = new Button { Content = "Начать настройку", IsDefault = true,
                Style = (Style)win.FindResource("PrimaryBtn") };
            DockPanel.SetDock(start, Dock.Right);
            actions.Children.Add(start);
            var cancel = new Button { Content = "Остановить", Style = (Style)win.FindResource("Btn"),
                Visibility = Visibility.Collapsed };
            DockPanel.SetDock(cancel, Dock.Right);
            actions.Children.Add(cancel);
            panel.Children.Add(actions);

            CancellationTokenSource cancellation = null;
            bool finished = false;
            Action requestCancel = () =>
            {
                if (cancellation == null || cancellation.IsCancellationRequested) return;
                cancellation.Cancel();
                cancel.IsEnabled = false;
                status.Text = "Останавливаю после текущей проверки…";
            };
            cancel.Click += (sender, args) => requestCancel();
            dialog.Closing += (sender, args) =>
            {
                if (cancellation == null) return;
                args.Cancel = true;
                requestCancel();
            };
            dialog.PreviewKeyDown += (sender, args) =>
            {
                if (args.Key != System.Windows.Input.Key.Escape) return;
                args.Handled = true;
                dialog.Close();
            };
            Func<int?, Task> run = async onlyStep =>
            {
                if (shotPath != null || cancellation != null) return;
                RefreshRoute();
                bool warpWasRunning = WarpTunnel.Status().HasValue;
                string blocker = null;
                if (NetworkChangeInProgress) blocker = "Дождитесь завершения сетевой операции.";
                else if (listsDirty) blocker = "Сохраните или отмените изменения списков.";
                else if ((routeVpn && !warpWasRunning) || Zapret.ReadProcess().IsService)
                    blocker = "Отключите сторонний VPN и службу zapret.";
                if (blocker != null)
                {
                    hint.Text = blocker;
                    hint.Foreground = Amber;
                    return;
                }
                bool useExternal = external.IsChecked == true;
                if (useExternal && (!onlyStep.HasValue || onlyStep == 2) &&
                    !ConfirmWarp(dialog, "Внешний генератор WARP", "Продолжить",
                    "Сервис получает закрытый ключ профиля.")) return;

                cancellation = new CancellationTokenSource();
                if (!onlyStep.HasValue)
                    for (int i = 0; i < names.Length; i++) showStep(i, "Ожидает");
                setup.Visibility = start.Visibility = report.Visibility = Visibility.Collapsed;
                progress.Visibility = progressBar.Visibility = cancel.Visibility = Visibility.Visible;
                cancel.IsEnabled = true;
                foreach (var repeat in repeats) repeat.Visibility = Visibility.Collapsed;
                cancel.Focus();
                try
                {
                    await ConfigureAutomatically(warpWasRunning, useExternal, status, showStep, cancellation.Token, onlyStep);
                }
                finally
                {
                    if (currentStep >= 0)
                        showStep(currentStep, cancellation.IsCancellationRequested ? "Остановлено" : "Не завершено");
                    cancellation.Dispose();
                    cancellation = null;
                    finished = true;
                    progressBar.Visibility = cancel.Visibility = Visibility.Collapsed;
                    start.Content = "Закрыть";
                    start.Visibility = Visibility.Visible;
                    report.Visibility = string.IsNullOrWhiteSpace(autoConfigurationReport) ? Visibility.Collapsed : Visibility.Visible;
                    foreach (var repeat in repeats) repeat.Visibility = Visibility.Visible;
                    start.Focus();
                }
            };
            start.Click += async (sender, args) => { if (finished) dialog.Close(); else await run(null); };
            for (int i = 0; i < repeats.Length; i++)
            {
                int step = i;
                repeats[i].Click += async (sender, args) => await run(step);
            }
            ShowWidgetModal(dialog, panel);
        }

        private async Task ConfigureAutomatically(bool warpWasRunning, bool useExternal, TextBlock status,
            Action<int, string> showStep, CancellationToken token, int? onlyStep)
        {
            string previousReport = onlyStep.HasValue ? autoConfigurationReport : null;
            var report = new List<string> { (onlyStep.HasValue ? "Повтор этапа" : "Настройка GoyDPI") +
                " · " + DateTimeOffset.Now.ToString("yyyy-MM-dd HH:mm zzz") };
            string pending = IO.Path.Combine(IO.Path.GetTempPath(), "goydpi-setup-" + Guid.NewGuid().ToString("N"));
            string cancelFile = pending + ".cancel";
            var cancelRegistration = token.Register(() =>
            {
                try { IO.File.WriteAllText(cancelFile, "cancel"); }
                catch (IO.IOException) { }
                catch (UnauthorizedAccessException) { }
            });
            autoConfiguring = true;
            autoConfigurationReport = null;
            UpdateReportButtons();
            var timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
            string stage = "Готовлю списки и проверяю zapret1 и zapret2…";
            timer.Tick += (sender, args) =>
            {
                if (token.IsCancellationRequested || !stage.StartsWith("Готовлю", StringComparison.Ordinal)) return;
                try
                {
                    var fields = IO.File.ReadAllText(Bundle.PickProgressPath).Trim().Split('|');
                    if (fields.Length != 4 || fields[0] != IO.Path.GetFileName(cancelFile)) return;
                    status.Text = fields[1] == "baseline" ? "Сравниваю с подключением без движка…" :
                        fields[1] == "repeat" ? "Финальная проверка · " + fields[3] :
                        fields[3].Length == 0 ? stage : "Проверяю " + fields[3];
                }
                catch (IO.IOException) { }
                catch (UnauthorizedAccessException) { }
            };
            timer.Start();
            bool suspendedWarp = false;
            bool configured = false;
            string previousProfile = warpProfilePath;
            string previousEndpoint = settings.Get("warpEndpoint");
            string previousDns = settings.Get("warpCustomDns");
            bool previousGeoHide = settings.GetBool("warpGeoHide");
            try
            {
                if (warpWasRunning && onlyStep != 4)
                {
                    status.Text = "Временно отключаю WARP…";
                    suspendedWarp = await RunSetupHelper("--warp-stop") == 0;
                    if (!suspendedWarp) throw new InvalidOperationException("Не удалось временно отключить WARP");
                    token.ThrowIfCancellationRequested();
                    RefreshRoute();
                    if (routeVpn) throw new InvalidOperationException("Сторонний VPN всё ещё активен");
                }
                bool listsApplied = false, strategyApplied = false, telegramApplied = false;
                if (!onlyStep.HasValue || onlyStep <= 1)
                {
                    status.Text = stage = onlyStep == 0 ? "Применяю рекомендуемые списки…" : stage;
                    IO.Directory.CreateDirectory(pending);
                    var recommended = new TachyonEntry[0];
                    if (onlyStep != 1)
                    {
                        showStep(0, "Проверка");
                        ListTools.WritePending(pending, ListTools.WidgetServices, new string[0], ListTools.ServiceDomains());
                        recommended = await StageRecommendedLists(pending, report, token);
                }
                token.ThrowIfCancellationRequested();
                if (onlyStep != 0) showStep(1, "Проверка");
                int code = await RunSetupHelper("--auto-config-dpi --pending \"" + pending + "\" --cancel-file \"" +
                    cancelFile + "\" --probe-timeout " + ProbeTimeoutMs / 1000 +
                    (onlyStep == 0 ? " --lists-only" : onlyStep == 1 ? " --strategies-only" : ""));
                if (code == -1) throw new OperationCanceledException();
                string[] summary = IO.File.Exists(Bundle.AutoConfigDpiReport)
                    ? IO.File.ReadAllLines(Bundle.AutoConfigDpiReport) : new string[0];
                listsApplied = summary.Skip(1).Contains("Списки применены");
                strategyApplied = code == 0 && summary.Length > 0 && summary[0].Length > 0;
                if (onlyStep != 1) showStep(0, listsApplied ? "Готово" : "Не применены");
                if (onlyStep != 0) showStep(1, strategyApplied ? "Готово" : "Не подобрана");
                if (listsApplied)
                {
                    report.Add("Списки: включены сервисы виджета, пользовательские списки сохранены");
                    if (recommended.Length > 0)
                    {
                        settings.Set("tachyonLists", string.Join(",", ActiveTachyonIds().Union(recommended.Select(item => item.id))));
                        RememberTachyonTitles(recommended);
                        report.Add("Tachyon: " + string.Join(", ", recommended.Select(item => item.title)));
                    }
                }
                SetRoot(Bundle.Find(), true);
                token.ThrowIfCancellationRequested();
                if (code == 0)
                {

                    if (summary.Length > 0 && summary[0].Length > 0)
                    {
                        string winner = summary[0];
                        bool version2 = winner.StartsWith("zapret2 (", StringComparison.Ordinal);
                        settings.Set("dpiEngine", version2 ? "zapret2" : "zapret1");
                        settings.Set(version2 ? "strategyZapret2" : "strategy", winner);
                        G<ComboBox>("DpiEngine").SelectedIndex = version2 ? 1 : 0;
                        report.Add("Выбрана стратегия: " + winner);
                        SetRoot(root, false);
                    }
                    foreach (var line in summary.Skip(1))
                    {
                        var fields = line.Split('|');
                        if (fields.Length != 4 || (fields[0] != "zapret1" && fields[0] != "zapret2"))
                        {
                            if (line != "Списки применены") report.Add(line);
                            continue;
                        }
                        settings.Set(fields[0] == "zapret2" ? "strategyZapret2" : "strategy", fields[1]);
                        report.Add(fields[0] + " · " + fields[1] + " · " + fields[2] + " баллов · " + fields[3] + " мс");
                    }
                }
                else report.Add("Zapret: " + Bundle.ReadLastError());
                if (onlyStep != 0) foreach (bool version2 in new[] { false, true })
                {
                    string path = Bundle.PickFile(Bundle.DefaultBase, "autopick-detail", version2);
                    if (IO.File.Exists(path)) report.Add(IO.File.ReadAllText(path));
                }
                }

                string profile = onlyStep == 3 && IO.File.Exists(warpProfilePath) ? warpProfilePath : null;
                if (!onlyStep.HasValue || onlyStep == 2)
                {
                    stage = "Подбираю WARP…";
                    showStep(2, "Проверка");
                    status.Text = stage;
                    if (!WarpTunnel.HasKeyTool)
                    {
                        try
                        {
                            var package = WarpTunnel.BundledPackage(null);
                            int install = await Task.Run(() => WarpTunnel.InstallPackage(package));
                            report.Add("AmneziaWG: код установки " + install);
                        }
                        catch (Exception ex) { report.Add("AmneziaWG: " + ex.GetType().Name); }
                        token.ThrowIfCancellationRequested();
                    }
                    if (WarpTunnel.HasKeyTool)
                    {
                        profile = await AutoPickWarp(true, useExternal, token,
                            message => { if (!token.IsCancellationRequested) status.Text = message; });
                        if (!string.IsNullOrEmpty(warpPickReport)) report.Add(warpPickReport);
                        if (profile != null && !warpWasRunning)
                            report.Add("WARP: профиль выбран · подключение выключено");
                    }
                    else report.Add("WARP: AmneziaWG недоступен");
                    showStep(2, profile != null ? "Готово" : "Не подтверждён");
                }
                token.ThrowIfCancellationRequested();
                string dnsResult = null;
                if (!onlyStep.HasValue || onlyStep == 3)
                {
                    if (profile != null)
                    {
                        showStep(3, "Проверка");
                        status.Text = "Проверяю DNS через WARP…";
                        dnsResult = await ConfigureWarpDns(profile, report, token, message => status.Text = message);
                    }
                    else report.Add("DNS WARP: пропущен · нет проверенного профиля WARP");
                    showStep(3, dnsResult ?? (profile == null ? "Нет WARP" : "Прежний DNS"));
                    }

                    token.ThrowIfCancellationRequested();
                    if (!onlyStep.HasValue || onlyStep == 4)
                    {
                    status.Text = "Подбираю прокси Telegram Desktop…";
                    showStep(4, "Проверка");
                    telegramApplied = await ConfigureTelegramRelay(report, token);
                    showStep(4, telegramApplied ? "Готово" : "Реле не подтверждено");
                }
                token.ThrowIfCancellationRequested();
                configured = true;
                int completed = (listsApplied ? 1 : 0) + (strategyApplied ? 1 : 0) + (profile != null ? 1 : 0) +
                    (dnsResult != null ? 1 : 0) + (telegramApplied ? 1 : 0);
                bool success = onlyStep == 0 ? listsApplied : onlyStep == 1 ? strategyApplied :
                    onlyStep == 2 ? profile != null : onlyStep == 3 ? dnsResult != null : telegramApplied;
                status.Text = onlyStep.HasValue ? (success ? "Повтор завершён" : "Этап не подтверждён") :
                    "Выполнено " + completed + " из 5 этапов.";
                report.Add(status.Text);
            }
            catch (OperationCanceledException) { status.Text = "Настройка отменена"; report.Add(status.Text); }
            catch (Exception ex) { status.Text = "Настройка остановлена: " + ex.Message; report.Add(status.Text); }
            timer.Stop();
            string finalStatus = status.Text;
            try
            {
                if (suspendedWarp && !WarpTunnel.Status().HasValue)
                {
                    status.Text = "Восстанавливаю WARP…";
                    if (configured)
                        await ToggleWarp(true);
                    if (!WarpTunnel.Status().HasValue)
                    {
                        warpProfilePath = previousProfile;
                        settings.Set("warpProfilePath", previousProfile ?? "");
                        settings.Set("warpEndpoint", previousEndpoint);
                        settings.Set("warpCustomDns", previousDns);
                        settings.SetBool("warpGeoHide", previousGeoHide);
                        G<CheckBox>("ChkWarpGeoHide").IsChecked = previousGeoHide;
                        G<TextBlock>("WarpProfile").Text = previousProfile == null
                            ? "Профиль AmneziaWG не выбран" : IO.Path.GetFileName(previousProfile);
                        if (previousProfile != null) await ToggleWarp(true);
                    }
                    report.Add(WarpTunnel.Status().HasValue ? "WARP подключён снова" : "WARP: не удалось восстановить подключение");
                }
            }
            catch (Exception ex) { report.Add("Восстановление WARP: " + ex.GetType().Name); }
            finally
            {
                status.Text = finalStatus;
                autoConfigurationReport = (string.IsNullOrEmpty(previousReport) ? "" :
                    previousReport + Environment.NewLine + Environment.NewLine) + string.Join(Environment.NewLine, report);
                cancelRegistration.Dispose();
                try
                {
                    IO.File.Delete(cancelFile);
                    foreach (string file in IO.Directory.GetFiles(pending)) IO.File.Delete(file);
                    IO.Directory.Delete(pending);
                }
                catch (IO.IOException) { }
                catch (UnauthorizedAccessException) { }
                autoConfiguring = false;
                UpdateReportButtons();
                RefreshWarp();
                RefreshSoon();
            }
        }

        private async Task<TachyonEntry[]> StageRecommendedLists(string pending, List<string> report, CancellationToken token)
        {
            var active = ActiveTachyonIds();
            var defaults = new[] { "youtube", "discord" };
            if (defaults.All(id => active.Contains(id, StringComparer.Ordinal))) return new TachyonEntry[0];
            string staged = IO.Path.Combine(pending, "tachyon");
            try
            {
                IO.Directory.CreateDirectory(staged);
                int timeout = ProbeTimeoutMs;
                var selected = await Task.Run(() =>
                {
                    var requested = active.Union(defaults, StringComparer.Ordinal).ToArray();
                    var catalog = LoadTachyonCatalog(timeout);
                    var entries = catalog.Where(item => requested.Contains(item.id) && CanUseTachyonWithZapret(item)).ToArray();
                    if (entries.Length != requested.Length)
                        throw new IO.InvalidDataException("Каталог не содержит часть наборов");
                    StageTachyon(entries.Where(item => item.recommended_action != "block").ToArray(), staged, timeout, false);
                    return entries;
                });
                token.ThrowIfCancellationRequested();
                foreach (string file in IO.Directory.GetFiles(staged))
                    IO.File.Move(file, IO.Path.Combine(pending, IO.Path.GetFileName(file)));
                return selected;
            }
            catch (OperationCanceledException) { throw; }
            catch (Exception ex) { report.Add("Tachyon: списки сохранены без обновления · " + ex.GetType().Name); }
            finally
            {
                try
                {
                    foreach (string file in IO.Directory.GetFiles(staged)) IO.File.Delete(file);
                    IO.Directory.Delete(staged);
                }
                catch (IO.IOException) { }
                catch (UnauthorizedAccessException) { }
            }
            return new TachyonEntry[0];
        }

        private async Task<string> ConfigureWarpDns(string profile, List<string> report, CancellationToken token,
            Action<string> showProgress)
        {
            if (WarpAppsOnly) { report.Add("DNS WARP: режим приложений использует системный DNS"); return null; }
            if (WarpTunnel.Status().HasValue) { report.Add("DNS WARP: уже работает туннель"); return null; }
            bool started = false;
            bool browserCheck = false;
            string[] verifiedAddresses = null;
            try
            {
                string args = "--warp-start \"" + profile + "\" --warp-routes " + WarpTunnel.FullIPv4 + " --probe-timeout " + ProbeTimeoutMs / 1000;
                string endpoint = settings.Get("warpEndpoint");
                if (!string.IsNullOrEmpty(endpoint)) args += " --warp-endpoint " + endpoint;
                int code = await RunSetupHelper(args);
                started = code == 0 || code == 31;
                if (started)
                {
                    int tested = 0;
                    bool deadline = false;
                    var results = await DnsBenchmark.Run(ProbeTimeoutMs, true, token,
                        new Progress<DnsBenchmark.Result>(_ => showProgress("Проверяю DNS через WARP · проверено " + (++tested))),
                        warpAuto: true, onAutoDeadline: () => deadline = true);
                    showProgress("Завершаю проверку DNS…");
                    if (deadline) report.Add("DNS WARP: истёк лимит 60 с · завершено проверок " + results.Length);
                    var verified = DnsBenchmark.Recommend(results, requireWarp: true);
                    if (verified.Length == 0)
                    {
                        verified = DnsBenchmark.RecommendWarpBrowserCheck(results);
                        browserCheck = verified.Length > 0;
                    }
                    verifiedAddresses = verified.Select(row => row.Address).ToArray();
                    if (verified.Length > 0)
                        report.Add("DNS WARP: " + string.Join(", ", verified.Select(row => row.Address + " · " + row.Median + " мс")) +
                            (browserCheck ? " · для одного из сервисов нужна проверка в браузере" : ""));
                    else if (results.Any(row => row.ControlAnswers > 0 && row.Web.Any(probe => probe != null && probe.HttpChallenge)))
                        report.Add("DNS WARP: DNS отвечает · нужна проверка в браузере · сохранён прежний DNS");
                    else report.Add("DNS WARP: ни один резолвер не прошёл все проверки · сохранён прежний DNS");
                    foreach (var row in results)
                    {
                        report.Add("DNS WARP | " + row.Address + " | UDP с привязкой к WARP " + row.ControlAnswers + "/" +
                            (DnsBenchmark.Attempts * 2) + " · системный маршрут " +
                            (DnsBenchmark.IsWarpAddress(row.Address) ? "через WARP" : "вне WARP") +
                            " | ChatGPT " + row.Answers[2] + "/" + DnsBenchmark.Attempts + " · " +
                            DnsReportWeb(ChatGptWebLabel(row), row.Web[2]) +
                            " | Gemini " + row.Answers[4] + "/" + DnsBenchmark.Attempts + " · " +
                            DnsReportWeb(DnsWebLabel(row.Web[4]), row.Web[4]) +
                            (row.UdpErrors.Count == 0 ? "" : " | UDP: " + string.Join(", ", row.UdpErrors)));
                    }
                }
                else report.Add("DNS WARP: не поднялся тестовый туннель · код " + code);
            }
            catch (OperationCanceledException) { }
            catch (Exception ex) { report.Add("DNS WARP: " + ex.Message); }

            if (started)
            {
                try
                {
                    if (await RunSetupHelper("--warp-stop") != 0)
                    {
                        report.Add("DNS WARP: временный туннель нужно остановить вручную");
                        verifiedAddresses = null;
                    }
                }
                catch (Exception ex)
                {
                    report.Add("DNS WARP: не удалось остановить временный туннель · " + ex.GetType().Name);
                    verifiedAddresses = null;
                }
            }
            token.ThrowIfCancellationRequested();
            if (verifiedAddresses != null && verifiedAddresses.Length > 0)
            {
                G<CheckBox>("ChkWarpGeoHide").IsChecked = false;
                settings.Set("warpCustomDns", string.Join(",", verifiedAddresses));
                return browserCheck ? "DNS готов · проверка в браузере" : "Готово";
            }
            return null;
        }

        private static string DnsReportWeb(string label, ProbeResult probe)
        {
            if (probe == null || string.IsNullOrEmpty(probe.Route)) return label;
            return label + " · " + probe.Route;
        }

        private async Task<bool> ConfigureTelegramRelay(List<string> report, CancellationToken token)
        {
            try
            {
                var domains = TgBridge.RelayChoices();
                var timings = await TelegramRelayProcess.Measure(ProbeTimeoutMs);
                token.ThrowIfCancellationRequested();
                var selected = domains.Zip(timings, (domain, elapsed) => Tuple.Create(domain, elapsed))
                    .Where(item => item.Item2 >= 0).OrderBy(item => item.Item2).FirstOrDefault();
                if (selected == null)
                {
                    report.Add("Telegram Desktop: ни одно реле не ответило · оставляю автовыбор");
                    if (tgBridge == null && settings.Get("tgRelay").Length == 0) await ToggleTgBridge();
                    return false;
                }
                bool wasRunning = tgBridge != null;
                string previous = settings.Get("tgRelay");
                if (wasRunning && previous == selected.Item1)
                {
                    report.Add("Telegram Desktop: активное реле " + selected.Item1 + " · " + selected.Item2 + " мс");
                    return true;
                }
                settings.Set("tgRelay", selected.Item1);
                if (wasRunning) StopTgBridge();
                await ToggleTgBridge();
                if (tgBridge == null)
                {
                    settings.Set("tgRelay", previous);
                    report.Add("Telegram Desktop: выбранное реле не запустилось");
                    if (wasRunning) await ToggleTgBridge();
                    return false;
                }
                report.Add("Telegram Desktop: " + selected.Item1 + " · WebSocket " + selected.Item2 + " мс · " +
                    G<TextBlock>("TgBridgeStatus").Text);
                return true;
            }
            catch (OperationCanceledException) { throw; }
            catch (Exception ex) { report.Add("Telegram Desktop: " + ex.GetType().Name); return false; }
        }

        private void TogglePower()
        {
            if (!CanChangeNetwork()) return;
            if (proc.Running)
            {
                Guarded(() =>
                {
                    if (Zapret.Stop(proc)) { Toast("Останавливаю zapret…"); RefreshSoon(); }
                    else Toast("Действие отменено");
                });
                return;
            }
            if (root == null && !UseZapret2) { InstallAndStart(); return; }
            StrategyInfo s = PlannedStrategy();
            if (s == null) { Toast("Стратегии не найдены"); return; }
            Launch(s);
        }

        // First run: one UAC prompt unpacks zapret and starts a bundled strategy.
        private async void InstallAndStart()
        {
            if (installing) return;
            installing = true;
            ApplyStatus();
            try
            {
                string bundledStrategy = Bundle.BundledStrategy(settings.Get("strategy"));
                string helperArgs = "--install-runtime --start \"" + bundledStrategy + "\"";
                int code = await Task.Run(() => Zapret.RunElevatedWait(Assembly.GetExecutingAssembly().Location, helperArgs));
                if (code == -1) Toast("Действие отменено");
                else if (code != 0) Toast("Не удалось подготовить zapret: " + Bundle.ReadLastError());
                else
                {
                    settings.Set("strategy", bundledStrategy);
                    SetRoot(Bundle.Find(), false);
                    RefreshSoon();
                }
            }
            catch (Exception ex) { Toast("Ошибка: " + ex.Message); }
            finally
            {
                installing = false;
                ApplyStatus();
            }
        }

        private async void Launch(StrategyInfo s)
        {
            if (proc.IsService) { Toast("zapret уже запущен как служба Windows, виджет не может им управлять."); return; }
            if (!CanChangeNetwork()) return;
            launching = true;
            ApplyStatus();
            try
            {
                Toast("Запускаю стратегию " + s.ShortName + "…");
                string helperArgs = "--run-strategy --guard-switch --start \"" + s.Name + "\"";
                int code = await Task.Run(() => Zapret.RunElevatedWait(Assembly.GetExecutingAssembly().Location, helperArgs));
                if (code == -1) Toast("Действие отменено");
                else if (code == Bundle.StrategyRestored) Toast("Прежняя стратегия восстановлена");
                else if (code != 0) Toast("Не удалось запустить: " + Bundle.ReadLastError());
                else
                {
                    settings.Set(StrategySetting, s.Name);
                    if (root == null && UseZapret2) SetRoot(Bundle.Find(), false);
                    Toast("Стратегия " + s.ShortName + " включена");
                }
                RefreshSoon();
            }
            catch (Exception ex) { Toast("Ошибка: " + ex.Message); }
            finally
            {
                launching = false;
                ApplyStatus();
            }
        }

        private void RefreshSoon()
        {
            foreach (int sec in new[] { 2, 5, 9 })
            {
                var t = new DispatcherTimer { Interval = TimeSpan.FromSeconds(sec) };
                t.Tick += (s, e) => { t.Stop(); RefreshProcessAsync(); };
                t.Start();
            }
        }

        private async void ToggleAutoPick()
        {
            Button button = G<Button>("BtnRunSuite");
            if (picking)
            {
                try { IO.File.WriteAllText(pickCancelFile, "1"); }
                catch { Toast("Не удалось отправить команду отмены"); return; }
                button.IsEnabled = false;
                pickText = "Отмена, возвращаю прежнюю стратегию…";
                G<TextBlock>("StrategyHint").Text = pickText;
                ApplyStatus();
                return;
            }
            if (shotPath == null)
            {
                if ((root == null && !UseZapret2) || !CanChangeNetwork()) return;
                if (proc.IsService) { Toast("zapret уже запущен как служба Windows, подбор недоступен."); return; }
                RefreshRoute();
                if (routeVpn) { Toast("Отключите VPN: через него подбор покажет неверный результат."); return; }
                if (WarpTunnel.Status().HasValue) { Toast("Отключите WARP перед подбором"); return; }
            }

            var dialog = WidgetModal("Подбор стратегий", 460);
            var panel = ModalBody(dialog, "Пустое поле · тест Discord и YouTube");
            var sites = new TextBox { Style = (Style)win.FindResource("Input"), Height = 32,
                Text = settings.Get("pickTargets"), ToolTip = "До восьми доменов через пробел или запятую" };
            panel.Children.Add(sites);
            var start = new Button { Content = "Начать подбор", Style = (Style)win.FindResource("PrimaryBtn"),
                Margin = new Thickness(0, 10, 0, 0), IsDefault = true };
            string targets = null;
            start.Click += (s, e) =>
            {
                try { targets = Bundle.NormalizePickTargets(sites.Text); dialog.DialogResult = true; }
                catch (InvalidOperationException ex) { start.Content = ex.Message; }
            };
            panel.Children.Add(start);
            if (!ShowWidgetModal(dialog, panel)) return;
            settings.Set("pickTargets", targets);

            string runId = "cancel-autopick-" + Guid.NewGuid().ToString("N");
            string cancelFile = IO.Path.Combine(WindowsNetworkProfiles.UserDirectory, runId);
            try { IO.Directory.CreateDirectory(IO.Path.GetDirectoryName(cancelFile)); }
            catch { Toast("Не удалось подготовить автоподбор"); return; }
            pickCancelFile = cancelFile;
            picking = true;
            UpdateReportButtons();
            pickText = "Запрашиваю разрешение…";
            G<TextBlock>("StrategyHint").Text = pickText;
            button.Content = "Отменить";
            renderedStrategyKey = "";
            ApplyStatus();

            var poll = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(700) };
            DateTime lastResultsWrite = DateTime.UtcNow;
            poll.Tick += (s, e) =>
            {
                try
                {
                    string[] p = IO.File.ReadAllText(Bundle.PickProgressPath).Trim().Split('|');
                    if (p.Length == 4 && p[0] == runId && button.IsEnabled)
                    {
                        pickStrategy = p[1] == "baseline" || p[1] == "finish" ? null : p[3];
                        if (p[1] == "pause")
                            pickText = "Пауза · отключите VPN (" + p[3] + " из " + p[2] + " проверено)";
                        else if (p[1] == "finish")
                            pickText = "Применяю итоговую стратегию…";
                        else if (p[1] == "baseline")
                            pickText = "Контрольный замер без zapret…";
                        else if (p[1] == "repeat")
                            pickText = "Финальная проверка · " + p[3];
                        else
                            pickText = p[1] + " из " + p[2] + " · " + p[3];
                        var hint = G<TextBlock>("StrategyHint");
                        hint.Text = pickText;
                        hint.ToolTip = pickText;
                        DateTime resultsWrite = IO.File.GetLastWriteTimeUtc(Bundle.PickFile(Bundle.DefaultBase, "autopick", UseZapret2));
                        if (resultsWrite > lastResultsWrite)
                        {
                            lastResultsWrite = resultsWrite;
                            strategies = Zapret.LoadStrategies(root, UseZapret2);
                            renderedStrategyKey = "";
                        }
                        ApplyStatus();
                    }
                }
                catch { }
            };
            poll.Start();
            try
            {
                string helperArgs = "--auto-pick --probe-timeout " + (ProbeTimeoutMs / 1000) + " --cancel-file \"" + cancelFile + "\"";
                if (UseZapret2) helperArgs += " --zapret2";
                if (targets.Length > 0) helperArgs += " --targets " + targets;
                int code = await Task.Run(() => Zapret.RunElevatedWait(Assembly.GetExecutingAssembly().Location, helperArgs));
                bool wasCancelled = IO.File.Exists(cancelFile);
                poll.Stop();
                picking = false;
                UpdateReportButtons();
                if (root == null && UseZapret2) SetRoot(Bundle.Find(), false);
                else ReloadStrategies();
                if (code == -1) Toast("Действие отменено");
                else if (code != 0) Notify("Подбор остановлен: " + Bundle.ReadLastError() + ". Проверенные стратегии сохранены.");
                else if (wasCancelled) Notify("Подбор отменён, проверенные стратегии сохранены");
                else
                {
                    StrategyInfo best = strategies.FirstOrDefault(x => x.IsBest);
                    if (best != null)
                    {
                        settings.Set(StrategySetting, best.Name);
                        Notify("Подбор завершён, включена стратегия " + best.ShortName + ". VPN можно включать.");
                    }
                    else Notify("Улучшение не подтверждено · прежняя стратегия восстановлена");
                }
                RefreshSoon();
            }
            catch (Exception ex) { Toast("Ошибка: " + ex.Message); }
            finally
            {
                poll.Stop();
                picking = false;
                UpdateReportButtons();
                pickCancelFile = null;
                pickStrategy = null;
                try { IO.File.Delete(cancelFile); } catch { }
                ReloadStrategies();
                renderedStrategyKey = "";
                ApplyStatus();
            }
        }

        private void Guarded(Action a)
        {
            try { a(); }
            catch (Exception ex) { Toast("Ошибка: " + ex.Message); }
        }

        // Shown in the widget and as a Windows notification, because the user may be away while VPN is off.
        private void Notify(string text)
        {
            Toast(text);
            try { if (tray != null) tray.ShowBalloonTip(6000, "GoyDPI", text, WF.ToolTipIcon.Info); } catch { }
        }

        private void Toast(string text)
        {
            G<TextBlock>("ToastText").Text = text;
            G<UIElement>("Toast").Visibility = Visibility.Visible;
            toastTimer.Stop();
            toastTimer.Start();
        }

        private void DismissToast()
        {
            toastTimer.Stop();
            G<UIElement>("Toast").Visibility = Visibility.Collapsed;
        }

        private void SetRoot(string value, bool save)
        {
            root = value;
            if (save && value != null) settings.Set("root", value);
            ReloadStrategies();
        }

        private void ReloadStrategies()
        {
            strategies = Zapret.LoadStrategies(root, UseZapret2);
            UpdateReportButtons();
            renderedStrategyKey = "";
            var candidates = strategies.Where(s => s.Name != Bundle.Zapret2WireGuard).ToList();
            int picked = candidates.Count(s => s.Picked);
            if (!picking)
            {
                G<TextBlock>("StrategyHint").Text = root == null && !UseZapret2 ? "Появятся после включения"
                    : picked == 0 ? "Будет проверено стратегий: " + candidates.Count + " · без VPN"
                    : picked < candidates.Count ? "Проверено " + picked + " из " + candidates.Count
                    : "Все проверены";
                G<TextBlock>("StrategyHint").ToolTip = null;
                Button suite = G<Button>("BtnRunSuite");
                suite.Content = picked == 0 ? "Автоподбор" : picked < candidates.Count ? "Проверить остальные" : "Повторить";
                suite.IsEnabled = root != null || UseZapret2;
            }
            RenderStrategies();
            ReloadLists(false);
        }

        private void RenderStrategies()
        {
            string active = !picking && proc.Running ? proc.Strategy : "";
            string key = active + "|" + proc.IsService + "|" + strategies.Count + "|" + picking + "|" + pickStrategy;
            if (key == renderedStrategyKey) return;
            renderedStrategyKey = key;

            StackPanel list = G<StackPanel>("StrategyList");
            list.Children.Clear();
            foreach (StrategyInfo s in strategies)
            {
                StrategyInfo item = s;
                bool isActive = s.MatchesName(active);
                var card = new Border
                {
                    Background = CardBg,
                    BorderBrush = isActive ? Green : Line,
                    BorderThickness = new Thickness(1),
                    CornerRadius = new CornerRadius(8),
                    Padding = new Thickness(12, 8, 8, 8),
                    Margin = new Thickness(0, 0, 0, 5)
                };
                var grid = new Grid();
                grid.ColumnDefinitions.Add(new ColumnDefinition());
                grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                var left = new StackPanel();
                var head = new StackPanel { Orientation = Orientation.Horizontal };
                head.Children.Add(new TextBlock { Text = s.ShortName, FontWeight = FontWeights.SemiBold, FontSize = 12.5 });
                if (picking && s.ShortName == pickStrategy) head.Children.Add(Badge("проверяется", Blue));
                else if (!picking && s.IsBest) head.Children.Add(Badge("лучшая", Blue));
                left.Children.Add(head);
                if (s.HasScore)
                {
                    var chips = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 3, 0, 0) };
                    chips.Children.Add(Score("Discord", s.DiscordOk, s.DiscordTotal));
                    chips.Children.Add(Score("YouTube", s.YoutubeOk, s.YoutubeTotal));
                    if (s.OtherTotal > 0) chips.Children.Add(Score("Другие", s.OtherOk, s.OtherTotal));
                    if (s.LatencyMs > 0) chips.Children.Add(new TextBlock { Text = s.LatencyMs + " мс", FontSize = 11, Foreground = Muted });
                    left.Children.Add(chips);
                }
                else left.Children.Add(new TextBlock { Text = "ещё не проверялась", FontSize = 11, Foreground = Muted, Margin = new Thickness(0, 3, 0, 0) });
                grid.Children.Add(left);

                var button = new Button
                {
                    Style = (Style)win.FindResource("Btn"),
                    Content = isActive ? "Активна" : "Включить",
                    Padding = new Thickness(11, 5, 11, 5),
                    FontSize = 12,
                    VerticalAlignment = VerticalAlignment.Center,
                    IsEnabled = !isActive && !proc.IsService && !picking
                };
                if (isActive) button.Foreground = Green;
                button.Click += (o, e) => Launch(item);
                Grid.SetColumn(button, 1);
                grid.Children.Add(button);
                card.Child = grid;
                list.Children.Add(card);
            }
        }

        private static Border Badge(string text, Brush color)
        {
            return new Border
            {
                BorderBrush = color,
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(4),
                Padding = new Thickness(5, 0, 5, 1),
                Margin = new Thickness(7, 0, 0, 0),
                VerticalAlignment = VerticalAlignment.Center,
                Child = new TextBlock { Text = text, FontSize = 10, Foreground = color }
            };
        }

        private static TextBlock Score(string name, int ok, int total)
        {
            Brush c = total == 0 ? Muted : ok == total ? Green : ok * 2 >= total ? Amber : Red;
            var t = new TextBlock { FontSize = 11, Margin = new Thickness(0, 0, 10, 0) };
            t.Inlines.Add(new System.Windows.Documents.Run(name + " ") { Foreground = Muted });
            t.Inlines.Add(new System.Windows.Documents.Run(ok + "/" + total) { Foreground = c });
            return t;
        }

        // ---------- Service diagnostics ----------
        private void ShowRouteExplanation()
        {
            var dialog = WidgetModal("Маршрут сайта", 420);
            var panel = ModalBody(dialog, "Системный маршрут IPv4");
            var host = new TextBox { Style = (Style)win.FindResource("Input"), Text = "www.youtube.com", MaxLength = 253 };
            var result = new TextBlock { Foreground = Text, TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 8, 0, 0) };
            var check = new Button { Content = "Проверить", Style = (Style)win.FindResource("PrimaryBtn"),
                Margin = new Thickness(0, 8, 0, 0), IsDefault = true };
            check.Click += async (sender, args) =>
            {
                string target = host.Text.Trim();
                if (Uri.CheckHostName(target) == UriHostNameType.Unknown) { result.Text = "Введите домен или IP"; return; }
                check.IsEnabled = host.IsEnabled = false;
                result.Text = "Проверяю…";
                try
                {
                    IPAddress literal;
                    var lookup = IPAddress.TryParse(target, out literal) ? Task.FromResult(new[] { literal }) : Dns.GetHostAddressesAsync(target);
                    if (await Task.WhenAny(lookup, Task.Delay(ProbeTimeoutMs)) != lookup) { result.Text = "DNS не ответил"; return; }
                    var addresses = (await lookup).Where(address => address.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork)
                        .Distinct().Take(8).Select(Net.ExplainIpv4Route).ToArray();
                    result.Text = addresses.Length == 0 ? "Нет адресов IPv4" : string.Join("\n", addresses);
                }
                catch (Exception) { result.Text = "Маршрут недоступен"; }
                finally { check.IsEnabled = host.IsEnabled = true; }
            };
            panel.Children.Add(host);
            panel.Children.Add(check);
            panel.Children.Add(result);
            ShowWidgetModal(dialog, panel);
        }

        private void SetProbeStatus(string text)
        {
            G<TextBlock>("TestsSub").Text = text;
            G<TextBlock>("HealthSub").Text = text;
        }

        private async Task RunProbes()
        {
            if (probing || NetworkChangeInProgress || tgFinding) return;
            probing = true;
            G<Button>("BtnRunProbes").IsEnabled = false;
            G<Button>("BtnQuickTest").IsEnabled = false;
            SetProbeStatus("Проверяю…");
            int epoch = probeEpoch;
            try
            {
                foreach (ProbeTarget t in targets) probeRows[t].Dot.Fill = Blue;
                int timeout = ProbeTimeoutMs;
                var measured = targets.ToList();
                var tasks = measured.Select(target => Task.Run(() =>
                {
                    var result = Net.ProbeAt(target.Host, !target.TlsOnly, timeout, false, null, target.Path,
                        detectBlockPage: !target.TlsOnly);
                    if (result.HttpStatus >= 400 && !result.HttpChallenge)
                    {
                        result.Ok = false;
                        result.Error = "HTTP " + result.HttpStatus;
                    }
                    return result;
                })).ToList();
                string proxyRoute;
                var proxy = TelegramLatencyProxy(out proxyRoute);
                if (proxy != null)
                {
                    probeRows[telegramDesktop].Dot.Fill = Blue;
                    measured.Add(telegramDesktop);
                    tasks.Add(Task.Run(() => MeasureTelegramProxy(proxy, proxyRoute, timeout)));
                }
                var results = await Task.WhenAll(tasks);
                if (epoch != probeEpoch || NetworkChangeInProgress) return;
                for (int i = 0; i < results.Length; i++)
                {
                    var target = measured[i];
                    var result = results[i];
                    target.Last = result;
                    target.History.Add(result.Ok ? result.TcpMs + result.TlsMs : double.NaN);
                    if (target.History.Count > 24) target.History.RemoveAt(0);
                    RenderProbe(target);
                }
                RenderHealth();
                SetProbeStatus("Проверено · " + DateTime.Now.ToString("HH:mm:ss"));

                // Right after a switch the network may still be settling, so a failed check is repeated once.
                bool coreOk = targets.Where(t => t.Group == "Discord" || t.Group == "YouTube").All(t => t.Last != null && t.Last.Ok);
                if (!coreOk && changeRetries > 0 && !probeDue.HasValue)
                {
                    changeRetries--;
                    probeDue = DateTime.UtcNow.AddSeconds(4);
                }
                else
                {
                    if (coreOk) changeRetries = 0;
                    RecordMeasured();
                }
            }
            catch (Exception ex) { SetProbeStatus("Ошибка проверки"); Toast("Ошибка проверки: " + ex.Message); }
            finally
            {
                if (epoch == probeEpoch && NetworkChangeInProgress)
                    probeDue = DateTime.UtcNow.AddSeconds(2);
                probing = false;
                G<Button>("BtnRunProbes").IsEnabled = true;
                G<Button>("BtnQuickTest").IsEnabled = true;
            }
        }

        private static ProbeResult MeasureTelegramProxy(TelegramProxy proxy, string route, int timeout)
        {
            int latency = TelegramTools.CheckProxy(proxy, timeout);
            return new ProbeResult { Ok = latency >= 0, TcpMs = Math.Max(0, latency), Route = route,
                Error = "Нет ответа" };
        }

        // Saves a live score for the active strategy. Results through VPN say nothing about the strategy.
        private void RecordMeasured()
        {
            if (shotPath != null || routeVpn || !proc.Running || proc.Strategy.Length == 0) return;
            List<ProbeTarget> discord = targets.Where(t => t.Group == "Discord" && t.Last != null).ToList();
            List<ProbeTarget> youtube = targets.Where(t => t.Group == "YouTube" && t.Last != null).ToList();
            List<ProbeTarget> ok = discord.Concat(youtube).Where(t => t.Last.Ok).ToList();
            int ms = ok.Count > 0 ? (int)ok.Average(t => t.Last.TcpMs + t.Last.TlsMs) : 0;
            try
            {
                Zapret.SaveMeasured(Zapret.MeasuredPath, proc.Strategy, discord.Count(t => t.Last.Ok), discord.Count, youtube.Count(t => t.Last.Ok), youtube.Count, ms);
                if (G<UIElement>("PageStrategies").Visibility == Visibility.Visible) ReloadStrategies();
            }
            catch { }
        }

        private void RenderProbe(ProbeTarget t)
        {
            ProbeRow row = probeRows[t];
            ProbeResult r = t.Last;
            row.Dot.Fill = r.Ok ? Green : Red;
            row.Value.Inlines.Clear();
            if (r.Ok)
            {
                row.Value.Inlines.Add(new System.Windows.Documents.Run((t.TlsOnly ? "TLS · " : "") + (r.TcpMs + r.TlsMs) + " мс")
                    { Foreground = Text, FontWeight = FontWeights.SemiBold });
                row.Value.Inlines.Add(new System.Windows.Documents.LineBreak());
                string details = t == telegramDesktop ? r.Route : "TCP " + r.TcpMs + " · TLS " + r.TlsMs +
                    (r.Route.Length == 0 ? "" : " · " + r.Route);
                row.Value.Inlines.Add(new System.Windows.Documents.Run(details) { Foreground = Muted, FontSize = 9.5 });
            }
            else row.Value.Inlines.Add(new System.Windows.Documents.Run(r.Error) { Foreground = Red });
            row.Value.ToolTip = string.IsNullOrEmpty(r.Route) ? null : (t == telegramDesktop ? "Проверка MTProto · " : "Маршрут Windows · ") + r.Route;
            DrawSpark(row.Spark, t.History, r.Ok ? Green : Grey);
        }

        private void RenderHealth()
        {
            foreach (var pair in healthRows)
            {
                string proxyRoute;
                if (pair.Key == telegramDesktop.Group)
                {
                    var result = telegramDesktop.Last;
                    bool enabled = TelegramLatencyProxy(out proxyRoute) != null;
                    ((FrameworkElement)pair.Value.Item2.Parent).Visibility = enabled ? Visibility.Visible : Visibility.Collapsed;
                    if (!enabled) continue;
                    pair.Value.Item1.Fill = result == null ? Blue : result.Ok ? Green : Red;
                    pair.Value.Item2.Foreground = result != null && !result.Ok ? Red : Text;
                    pair.Value.Item2.Text = (result == null ? "проверяю…" : result.Ok ? result.TcpMs + " мс" : result.Error) + " · " + proxyRoute;
                    continue;
                }
                List<ProbeTarget> group = targets.Where(t => t.Group == pair.Key && t.Last != null).ToList();
                if (group.Count == 0) continue;
                List<ProbeTarget> ok = group.Where(t => t.Last.Ok).ToList();
                Brush color = ok.Count == group.Count ? Green : ok.Count > 0 ? Amber : Red;
                string text = ok.Count == 0 ? (group.Count == 1 ? group[0].Last.Error : "Нет ответа")
                    : ((int)ok.Average(t => t.Last.TcpMs + t.Last.TlsMs)) + " мс" + (ok.Count < group.Count ? " · частично" : "");
                var routes = group.Select(t => t.Last.Route).Where(x => x.Length > 0).Distinct().ToArray();
                if (routes.Length == 1) text += " · " + routes[0];
                else if (routes.Length > 1) text += " · разные маршруты";
                pair.Value.Item1.Fill = color;
                pair.Value.Item2.Text = text;
                pair.Value.Item2.Foreground = ok.Count == 0 ? Red : Text;
            }
            UpdateTelegramDirect();
        }

        // ---------- Updates ----------
        private bool appUpdateBusy;
        private AppDistribution.Release availableAppUpdate;
        private DateTime nextAppUpdateCheck;
        private DateTime retryAppInstall;

        private async Task CheckApplicationUpdate(bool manual)
        {
            if (appUpdateBusy) return;
            appUpdateBusy = true;
            var status = G<TextBlock>("AppUpdateStatus");
            var check = G<Button>("BtnUpdateApp");
            var install = G<Button>("BtnInstallApp");
            check.IsEnabled = install.IsEnabled = false;
            nextAppUpdateCheck = DateTime.UtcNow.AddHours(6);
            if (manual) status.Text = "Проверяю GitHub…";
            try
            {
                availableAppUpdate = await AppDistribution.Check();
                if (availableAppUpdate != null && availableAppUpdate.FeedTag != null)
                {
                    status.Text = "Лента GitHub · " + availableAppUpdate.FeedTag;
                    status.ToolTip = "GitHub API ограничил запросы. Доступна страница выпуска.";
                    install.Content = "Открыть выпуск";
                    install.Visibility = string.IsNullOrEmpty(availableAppUpdate.Url) ? Visibility.Collapsed : Visibility.Visible;
                    nextAppUpdateCheck = DateTime.UtcNow.AddMinutes(30);
                }
                else if (availableAppUpdate != null)
                {
                    status.ToolTip = null;
                    status.Text = "Доступна версия " + availableAppUpdate.Version.ToString(3);
                    install.Content = AppDistribution.IsInstalled() ? "Обновить" : "Скачать Setup";
                    install.Visibility = Visibility.Visible;
                }
                else
                {
                    install.Visibility = Visibility.Collapsed;
                    if (manual) status.Text = "Установлена актуальная версия.";
                }
            }
            catch (Exception ex)
            {
                Trace.WriteLine("GoyDPI update check: " + ex.Message);
                if (manual) status.Text = "Не удалось проверить обновления.";
            }
            finally { appUpdateBusy = false; check.IsEnabled = install.IsEnabled = true; }
        }

        private async Task InstallApplicationUpdate(bool automatic)
        {
            var update = availableAppUpdate;
            if (appUpdateBusy || update == null || !CanChangeNetwork()) return;
            if (update.FeedTag != null || !AppDistribution.IsInstalled())
            {
                if (automatic || string.IsNullOrEmpty(update.Url)) return;
                try { Process.Start(new ProcessStartInfo(update.Url) { UseShellExecute = true }); }
                catch (Exception ex) { Toast("Не удалось открыть ссылку · " + ex.Message); }
                return;
            }
            if (WarpTunnel.Status().HasValue)
            {
                if (!automatic) Toast("Отключите WARP перед обновлением GoyDPI.");
                return;
            }
            if (!automatic && !ConfirmWarp("Обновить GoyDPI до " + update.Version.ToString(3) + "?", "Обновить",
                "Приложение перезапустится.")) return;
            var check = G<Button>("BtnUpdateApp");
            var install = G<Button>("BtnInstallApp");
            var status = G<TextBlock>("AppUpdateStatus");
            check.IsEnabled = install.IsEnabled = false;
            appUpdateBusy = true;
            updatingRuntime = true;
            status.Text = "Загружаю установщик…";
            try
            {
                await AppDistribution.StartInstaller(update);
                Exit();
            }
            catch (Exception ex)
            {
                retryAppInstall = DateTime.UtcNow.AddHours(1);
                status.Text = "Обновление не установлено.";
                Toast("Ошибка обновления GoyDPI · " + ex.Message);
            }
            finally { appUpdateBusy = updatingRuntime = false; check.IsEnabled = install.IsEnabled = true; }
        }

        private async Task CheckGitHubEndpoints()
        {
            var button = G<Button>("BtnGitHubDiagnostics");
            button.IsEnabled = false;
            try
            {
                string[] urls =
                {
                    "https://api.github.com/repos/amnezia-vpn/amneziawg-windows-client/releases/latest",
                    "https://raw.githubusercontent.com/Dushnilin/tachyon-lists/main/release/catalog.json",
                    "https://github.com/amnezia-vpn/amneziawg-windows-client/releases/download/3.1.0/amneziawg-amd64-3.1.0.msi"
                };
                string[] labels = { "GitHub API", "GitHub Raw", "MSI AmneziaWG" };
                var results = await Task.WhenAll(urls.Select((url, i) => Task.Run(() => ProbeGitHubUrl(url, i == 2))));
                var dialog = WidgetModal("Диагностика GitHub", 460);
                var panel = ModalBody(dialog, "Запросы тем же сетевым стеком, что и загрузки виджета.");
                string[] report = labels.Zip(results, (label, result) => label + " · " + result).ToArray();
                foreach (string line in report)
                    panel.Children.Add(new TextBlock { Text = line, ToolTip = line, TextTrimming = TextTrimming.CharacterEllipsis,
                        Foreground = Text, Margin = new Thickness(0, 3, 0, 3) });
                var copy = new Button { Content = "Экспорт .txt", Style = (Style)win.FindResource("Btn"),
                    HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(0, 8, 0, 0) };
                copy.Click += (s, e) =>
                {
                    if (ExportReport(string.Join(Environment.NewLine, report), "github", dialog))
                        copy.Content = "Сохранено";
                };
                panel.Children.Add(copy);
                ShowWidgetModal(dialog, panel);
            }
            finally { button.IsEnabled = true; }
        }

        private static string ProbeGitHubUrl(string url, bool range)
        {
            var request = (HttpWebRequest)WebRequest.Create(url);
            request.UserAgent = "GoyDPI";
            request.Timeout = request.ReadWriteTimeout = 10000;
            if (range) request.AddRange(0, 0);
            var timer = Stopwatch.StartNew();
            try
            {
                using (var deadline = new Timer(_ => request.Abort(), null, 12000, Timeout.Infinite))
                using (var response = (HttpWebResponse)request.GetResponse())
                {
                    string host = response.ResponseUri.Host;
                    return "HTTP " + (int)response.StatusCode + " · " + timer.ElapsedMilliseconds + " мс · " + host;
                }
            }
            catch (WebException ex)
            {
                var response = ex.Response as HttpWebResponse;
                if (response == null) return ex.Status == WebExceptionStatus.RequestCanceled ? "Таймаут" : ex.Status.ToString();
                using (response) return "HTTP " + (int)response.StatusCode + " · " + response.ResponseUri.Host;
            }
        }

        private int updateCheckGeneration;

        private void ResetUpdateView()
        {
            updateCheckGeneration++;
            update = null;
            G<TextBlock>("UpdateHeading").Text = UseZapret2 ? "Обновления zapret2" : "Обновления zapret1";
            G<TextBlock>("UpdateStatus").Text = "Не проверялось";
            G<TextBlock>("UpdateStatus").ToolTip = null;
            G<Button>("BtnInstallUpdate").Visibility = Visibility.Collapsed;
            G<UIElement>("UpdateNote").Visibility = Visibility.Collapsed;
            G<Button>("BtnCheckUpdate").IsEnabled = true;
        }

        private async Task CheckUpdate()
        {
            Button b = G<Button>("BtnCheckUpdate");
            TextBlock status = G<TextBlock>("UpdateStatus");
            ResetUpdateView();
            int generation = updateCheckGeneration;
            bool zapret2 = UseZapret2;
            b.IsEnabled = false;
            status.Text = "Проверяю GitHub…";
            try
            {
                string local = zapret2 ? Bundle.Zapret2Version(Bundle.DefaultBase)
                    : root != null ? Zapret.ReadVersionText(root) : Bundle.BundledVersion();
                string localFlowseal = zapret2 ? Bundle.FlowsealVersion(Bundle.DefaultBase) : "";
                UpdateInfo found = null;
                try
                {
                    found = zapret2 ? await Updater.CheckZapret2(local, localFlowseal) : await Updater.Check(local);
                }
                catch (WebException ex)
                {
                    if (!GitHubReleaseFeed.RateLimited(ex)) throw;
                }
                if (found == null)
                {
                    found = await Updater.CheckReleaseFeeds(local, localFlowseal, zapret2);
                }
                if (generation != updateCheckGeneration) return;
                update = found;
                Button install = G<Button>("BtnInstallUpdate");
                bool canInstall = update.IsNewer && (zapret2 || root != null)
                    && !string.IsNullOrEmpty(update.ZipUrl) && !string.IsNullOrEmpty(update.Sha256);
                install.Visibility = canInstall ? Visibility.Visible : Visibility.Collapsed;
                G<UIElement>("UpdateNote").Visibility = canInstall ? Visibility.Visible : Visibility.Collapsed;
                if (update.FeedOnly)
                {
                    status.Text = "Лента GitHub · " + update.Tag +
                        (update.Flowseal == null ? "" : " · Flowseal " + update.Flowseal.Tag);
                    status.ToolTip = "GitHub API ограничил запросы. Доступна страница выпуска.";
                    install.Content = "Открыть выпуск";
                    install.Visibility = Visibility.Visible;
                }
                else if (canInstall)
                {
                    status.Text = zapret2 ? "Доступно · " + update.Tag + " · Flowseal " + update.Flowseal.Tag
                        : "Доступна " + update.Tag + ", у вас " + local;
                    install.Content = "Установить " + update.Tag + " (" + Net.Size(update.Size + (update.Flowseal == null ? 0 : update.Flowseal.Size)) + ")";
                }
                else if (update.IsNewer)
                    status.Text = root == null && !zapret2 ? "Сначала запустите zapret1" : "Нет архива релиза с SHA-256";
                else status.Text = "Последний выпуск " + (zapret2 ? "zapret2" : "zapret1") + " · " + update.Tag;
            }
            catch (Exception ex)
            {
                if (generation == updateCheckGeneration)
                {
                    status.Text = "Не удалось проверить";
                    status.ToolTip = ex.Message;
                }
            }
            finally { if (generation == updateCheckGeneration) b.IsEnabled = true; }
        }

        private async Task InstallUpdate()
        {
            bool zapret2 = UseZapret2;
            if (update != null && update.FeedOnly)
            {
                try { Process.Start(new ProcessStartInfo(update.PageUrl) { UseShellExecute = true }); }
                catch (Exception ex) { Toast("Не удалось открыть ссылку · " + ex.Message); }
                return;
            }
            if (update == null || !update.IsNewer || (!zapret2 && root == null)) return;
            if (!CanChangeNetwork()) return;
            if (!zapret2 && proc.ServiceInstalled)
            {
                Toast("Установлена служба zapret, обновление через виджет недоступно.");
                return;
            }
            Button install = G<Button>("BtnInstallUpdate");
            Button check = G<Button>("BtnCheckUpdate");
            ProgressBar bar = G<ProgressBar>("UpdateProgress");
            TextBlock status = G<TextBlock>("UpdateStatus");
            install.IsEnabled = false;
            check.IsEnabled = false;
            bar.IsIndeterminate = true;
            bar.Visibility = Visibility.Visible;
            status.Text = "Скачиваю и проверяю " + update.Tag + "…";
            updatingRuntime = true;
            try
            {
                string activeName = proc.Running ? proc.Strategy : "";
                string helperArgs = "--update-runtime --tag \"" + update.Tag + "\"";
                if (zapret2) helperArgs += " --zapret2 --flowseal-tag \"" + update.Flowseal.Tag + "\"";
                else
                {
                    helperArgs += " --url \"" + update.ZipUrl + "\" --sha \"" + update.Sha256 + "\" --from \"" + root.TrimEnd('\\') + "\"";
                    if (activeName.Length > 0 && proc.ImageName != "winws2.exe")
                        helperArgs += " --start \"" + activeName + "\"";
                }
                int code = await Task.Run(() => Zapret.RunElevatedWait(Assembly.GetExecutingAssembly().Location, helperArgs));
                if (code == -1) { status.Text = "Обновление отменено"; return; }
                if (code != 0) { status.Text = "Обновление не установлено: " + Bundle.ReadLastError(); return; }
                if (zapret2) SetRoot(root, false);
                else SetRoot(Bundle.TargetFor(Bundle.DefaultBase, update.Tag), true);
                install.Visibility = Visibility.Collapsed;
                G<UIElement>("UpdateNote").Visibility = Visibility.Collapsed;
                status.Text = "Установлена версия " + update.Tag;
                if (!zapret2 && proc.ImageName != "winws2.exe" && activeName.Length > 0 && !strategies.Any(s => s.MatchesName(activeName)))
                    Toast("Обновлено. Стратегии " + activeName + " больше нет, выберите другую.");
                else Toast("Обновление установлено");
                RefreshSoon();
            }
            catch (Exception ex) { status.Text = "Обновление не установлено: " + ex.Message; }
            finally
            {
                updatingRuntime = false;
                bar.IsIndeterminate = false;
                bar.Visibility = Visibility.Collapsed;
                install.IsEnabled = true;
                check.IsEnabled = true;
            }
        }

        // ---------- Autostart of the widget itself ----------
        private static bool HasLegacyAutostart()
        {
            try
            {
                using (RegistryKey k = Registry.CurrentUser.OpenSubKey(RunKey))
                    return k != null && k.GetValue("ZapretWidget") != null;
            }
            catch { return false; }
        }

        private static bool IsAutostart()
        {
            try { return AppDistribution.HasStartupTask() || HasLegacyAutostart(); }
            catch { return HasLegacyAutostart(); }
        }

        private void SetAutostart(bool on)
        {
            try
            {
                AppDistribution.SetStartupTask(on);
                using (RegistryKey k = Registry.CurrentUser.CreateSubKey(RunKey))
                    k.DeleteValue("ZapretWidget", false);
            }
            catch (Exception ex) { Toast("Не удалось изменить автозапуск: " + ex.Message); }
        }
    }
}
