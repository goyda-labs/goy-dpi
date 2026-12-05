using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Threading.Tasks;
using System.Windows.Forms;

internal static class SplitVmCheck
{
    private static readonly string Bin = AppDomain.CurrentDomain.BaseDirectory;
    private static readonly IPAddress Target = IPAddress.Parse("149.154.167.51");

    [STAThread]
    private static int Main(string[] args)
    {
        bool inverse = args.Length == 1 && args[0] == "--inverse";
        try
        {
            string result = Run(inverse);
            if (inverse) Console.WriteLine(result);
            else MessageBox.Show(result, "WARP · проверка исключений");
            return 0;
        }
        catch (Exception ex)
        {
            if (inverse) Console.WriteLine(ex.Message);
            else MessageBox.Show(ex.Message, "WARP · проверка остановлена");
            return 1;
        }
    }

    private static string Run(bool inverse)
    {
        var active = NetworkInterface.GetAllNetworkInterfaces().Where(n => n.OperationalStatus == OperationalStatus.Up).ToArray();
        var warp = active.SingleOrDefault(n => n.Name == "ZapretWidgetWARP");
        if (warp == null) throw new InvalidOperationException("Адаптер ZapretWidgetWARP не найден. Подключите WARP в виджете.");
        var lan = active.Where(n => n.Id != warp.Id && n.GetIPProperties().GatewayAddresses.Any(g =>
            g.Address.AddressFamily == AddressFamily.InterNetwork && !g.Address.Equals(IPAddress.Any))).ToArray();
        if (lan.Length != 1) throw new InvalidOperationException("Не удалось однозначно выбрать IPv4-адаптер интернета.");
        string tunnel = Address(warp);
        string physical = Address(lan[0]);
        var before = MeasureBoth();
        var dnsBefore = inverse ? MeasureBoth(true) : null;
        string baseline = inverse ? physical : tunnel;
        if (before.Any(x => x != baseline))
            return "Baseline did not match: " + Format(before, tunnel, physical);

        string arguments = "--driver-abi-1.3 " + (inverse ? physical + " " + tunnel : tunnel + " " + physical) + " \"" +
            Path.Combine(Bin, "WarpRouteExcluded.exe") + "\"";
        var start = new ProcessStartInfo(Path.Combine(Bin, "SplitTunnelVm.exe"), arguments)
        {
            UseShellExecute = false, CreateNoWindow = true, RedirectStandardInput = true,
            RedirectStandardOutput = true, RedirectStandardError = true, WorkingDirectory = Bin
        };
        string[] during;
        string[] dnsDuring = null;
        using (var controller = Process.Start(start))
        {
            var ready = controller.StandardOutput.ReadLineAsync();
            var errors = controller.StandardError.ReadToEndAsync();
            try
            {
                if (!ready.Wait(12000) || ready.Result == null || !ready.Result.StartsWith("Rule applied.", StringComparison.Ordinal))
                    throw new InvalidOperationException("Контроллер не применил правило. " +
                        (errors.Wait(1000) ? errors.Result.Trim() : "Истекло время ожидания."));
                during = MeasureBoth();
                if (inverse) dnsDuring = MeasureBoth(true);
            }
            finally
            {
                if (!controller.HasExited)
                {
                    try { controller.StandardInput.WriteLine(); controller.StandardInput.Flush(); }
                    catch (IOException) { }
                }
                if (!controller.WaitForExit(8000))
                    throw new InvalidOperationException("Контроллер не подтвердил снятие правила.");
            }
            if (controller.ExitCode != 0)
                throw new InvalidOperationException("Контроллер завершился с ошибкой. " + errors.Result.Trim());
        }
        var after = MeasureBoth();
        if (inverse)
            return "Control .exe / selected .exe\r\nTCP before: " + Format(before, tunnel, physical, true) +
                "\r\nTCP with rule: " + Format(during, tunnel, physical, true) +
                "\r\nTCP after: " + Format(after, tunnel, physical, true) +
                "\r\nUDP DNS before: " + Format(dnsBefore, tunnel, physical, true) +
                "\r\nUDP DNS with rule: " + Format(dnsDuring, tunnel, physical, true) +
                "\r\nUDP DNS after: " + Format(MeasureBoth(true), tunnel, physical, true);
        bool passed = during[0] == tunnel && during[1] == physical && after.All(x => x == tunnel);
        return "Контрольный .exe / исключённый .exe\r\n\r\n" +
               "До правила · " + Format(before, tunnel, physical) + "\r\n" +
               "С правилом · " + Format(during, tunnel, physical) + "\r\n" +
               "После снятия · " + Format(after, tunnel, physical) + "\r\n\r\n" +
               (passed ? "Изоляция приложений подтверждена." : "Изоляция приложений не подтверждена.");
    }

    private static string Address(NetworkInterface adapter)
    {
        return adapter.GetIPProperties().UnicastAddresses
            .Select(x => x.Address).First(x => x.AddressFamily == AddressFamily.InterNetwork).ToString();
    }

    private static string[] MeasureBoth(bool dns = false)
    {
        return new[] { "WarpRouteControl.exe", "WarpRouteExcluded.exe" }
            .Select(executable => Measure(executable, dns)).ToArray();
    }

    private static string Measure(string executable, bool dns)
    {
        string result = Path.Combine(Path.GetTempPath(), "warp-route-" + Guid.NewGuid().ToString("N") + ".txt");
        try
        {
            string command = dns ? "--measure-dns 1.1.1.1" : "--measure " + Target;
            var start = new ProcessStartInfo(Path.Combine(Bin, executable), command + " \"" + result + "\"")
            { UseShellExecute = false, CreateNoWindow = true, WorkingDirectory = Bin };
            using (var process = Process.Start(start))
                if (!process.WaitForExit(8000) || process.ExitCode != 0) return null;
            return File.ReadAllText(result).Trim();
        }
        finally { if (File.Exists(result)) File.Delete(result); }
    }

    private static string Format(string[] values, string tunnel, string physical, bool english = false)
    {
        return string.Join(" / ", values.Select(value => value == tunnel ? "WARP" : value == physical ? (english ? "direct" : "напрямую") :
            value == null ? (english ? "no reply" : "TCP не ответил") : value));
    }
}
