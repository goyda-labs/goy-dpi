using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Reflection;
using System.Security.Cryptography;
using System.ServiceProcess;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;

namespace GoyDPI
{
    internal static partial class WarpTunnel
    {
        private static string WarpWatchDirectory { get { return Path.Combine(Bundle.DefaultBase, "warp-private"); } }
        private static string WarpWatchStatePath { get { return Path.Combine(WarpWatchDirectory, "watch.json"); } }
        private static string WarpWatchStatusPath { get { return Path.Combine(Bundle.DefaultBase, "warp-reserve.txt"); } }

        private sealed class WarpWatchState
        {
            public WarpWatchState() { }
            public string Id { get; set; }
            public string Peer { get; set; }
            public string Primary { get; set; }
            public string[] Backups { get; set; }
            public bool AppsOnly { get; set; }
            public int Timeout { get; set; }
        }

        internal static string WarpPoolFingerprint(string profile, bool ignoreEndpoint = false)
        {
            string normalized = Validate(profile);
            if (ignoreEndpoint)
                normalized = Regex.Replace(normalized, @"(?im)^Endpoint = [^\n]+\n", "");
            using (var sha = SHA256.Create())
                return Convert.ToBase64String(sha.ComputeHash(Encoding.UTF8.GetBytes(normalized)));
        }

        internal static string[] ParseWarpBackups(string input)
        {
            return (input ?? "").Split(';').Where(IsGenerationEndpoint)
                .Distinct(StringComparer.OrdinalIgnoreCase).Take(2).ToArray();
        }

        private static int ProbeWarpHttps(NetworkInterface adapter, IPAddress source, int timeout)
        {
            var route = Net.BestInterface(CloudflareProbeAddress);
            if (route == null || route.Id != adapter.Id) return -1;
            var elapsed = Stopwatch.StartNew();
            var response = Net.ProbeAt("one.one.one.one", true, timeout, true, IPAddress.Parse(CloudflareProbeAddress),
                "/cdn-cgi/trace", sourceAddress: source);
            route = Net.BestInterface(CloudflareProbeAddress);
            return response.Ok && route != null && route.Id == adapter.Id ? (int)elapsed.ElapsedMilliseconds : -1;
        }

        private static int FinishWarpStart(string[] args, string profile, string directory, int result)
        {
            var endpoints = ParseWarpBackups(Program.Arg(args, "--warp-backups"));
            if (endpoints.Length == 0) return result;
            try
            {
                string primary = ReadGenerationEndpoint(profile);
                var peers = Regex.Matches(profile, @"(?im)^PublicKey = ([^\r\n]+)$");
                if (!IsGenerationEndpoint(primary) || peers.Count != 1) return result;
                var state = new WarpWatchState
                {
                    Id = Guid.NewGuid().ToString("N"),
                    Peer = ValidateKey(peers[0].Groups[1].Value),
                    Primary = primary,
                    Backups = endpoints.Where(item => !item.Equals(primary, StringComparison.OrdinalIgnoreCase)).ToArray(),
                    AppsOnly = Array.IndexOf(args, "--warp-apps-only") >= 0,
                    Timeout = Net.ProbeTimeout(Program.Arg(args, "--probe-timeout"))
                };
                if (state.Backups.Length == 0) return result;
                File.WriteAllText(WarpWatchStatePath, new JavaScriptSerializer().Serialize(state), Encoding.UTF8);
                using (var worker = Process.Start(new ProcessStartInfo(Assembly.GetExecutingAssembly().Location, "--warp-watch " + state.Id)
                {
                    WorkingDirectory = directory, UseShellExecute = false, CreateNoWindow = true
                }))
                {
                    if (worker == null) throw new InvalidOperationException();
                }
            }
            catch
            {
                StopWarpWatch();
                if (Bundle.IsTrusted(Bundle.DefaultBase)) WriteWarpReserveStatus("Резерв не запустился");
            }
            return result;
        }

        private static WarpWatchState ReadWarpWatch()
        {
            try
            {
                if (!Bundle.IsTrusted(WarpWatchDirectory) || !File.Exists(WarpWatchStatePath) ||
                    (File.GetAttributes(WarpWatchStatePath) & FileAttributes.ReparsePoint) != 0) return null;
                using (var file = new FileStream(WarpWatchStatePath, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete))
                using (var reader = new StreamReader(file))
                    return new JavaScriptSerializer { MaxJsonLength = 4096 }.Deserialize<WarpWatchState>(reader.ReadToEnd());
            }
            catch (IOException) { return null; }
            catch (UnauthorizedAccessException) { return null; }
        }

        private static void StopWarpWatch()
        {
            try
            {
                if (Bundle.IsTrusted(WarpWatchDirectory)) File.Delete(WarpWatchStatePath);
                if (Bundle.IsTrusted(Bundle.DefaultBase)) File.Delete(WarpWatchStatusPath);
            }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
        }

        private static void WriteWarpReserveStatus(string message, string endpoint = "")
        {
            try
            {
                if (File.Exists(WarpWatchStatusPath) &&
                    (File.GetAttributes(WarpWatchStatusPath) & FileAttributes.ReparsePoint) != 0) return;
                string status = message + "\n" + endpoint;
                if (!File.Exists(WarpWatchStatusPath) || File.ReadAllText(WarpWatchStatusPath) != status)
                    File.WriteAllText(WarpWatchStatusPath, status, Encoding.UTF8);
            }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
        }

        internal static string WarpReserveStatus(out string endpoint)
        {
            endpoint = "";
            try
            {
                if (!Bundle.IsTrusted(Bundle.DefaultBase) || !File.Exists(WarpWatchStatusPath)) return "";
                string[] lines = File.ReadAllLines(WarpWatchStatusPath);
                if (lines.Length > 1 && IsGenerationEndpoint(lines[1])) endpoint = lines[1];
                return lines.Length > 0 ? lines[0] : "";
            }
            catch (IOException) { return ""; }
            catch (UnauthorizedAccessException) { return ""; }
        }

        private static bool WatchIsCurrent(string id)
        {
            var state = ReadWarpWatch();
            return state != null && state.Id == id && Status() == ServiceControllerStatus.Running;
        }

        private static bool? WatchHealth(WarpWatchState state)
        {
            var adapter = NetworkInterface.GetAllNetworkInterfaces().FirstOrDefault(item =>
                item.Name.Equals(Name, StringComparison.OrdinalIgnoreCase));
            if (adapter == null) return false;
            IPAddress source = adapter.GetIPProperties().UnicastAddresses.Select(item => item.Address)
                .FirstOrDefault(address => address.AddressFamily == AddressFamily.InterNetwork);
            if (source == null) return null;

            var cloudflare = Net.BestInterface(CloudflareProbeAddress);
            var telegram = Net.BestInterface(ProbeAddress);
            bool checkHttps = cloudflare != null && cloudflare.Id == adapter.Id;
            bool checkTelegram = state.AppsOnly || (telegram != null && telegram.Id == adapter.Id);
            if (!checkHttps && !checkTelegram) return null;

            var https = checkHttps ? Task.Run(() => ProbeWarpHttps(adapter, source, state.Timeout)) : Task.FromResult(-1);
            var tcp = checkTelegram ? ProbeTcp(source, ProbeAddress, state.Timeout) : Task.FromResult(-1);
            Task.WaitAll(https, tcp);
            return https.Result >= 0 || tcp.Result >= 0;
        }

        private static bool? WatchHealthSafely(WarpWatchState state)
        {
            try { return WatchHealth(state); }
            catch (NetworkInformationException) { return false; }
            catch (SocketException) { return false; }
            catch (AggregateException) { return false; }
        }

        private static bool SetWatchedEndpoint(WarpWatchState state, string endpoint)
        {
            if (!IsGenerationEndpoint(endpoint) || !WatchIsCurrent(state.Id)) return false;
            string cli = Path.Combine(Path.GetDirectoryName(ClientPath), "awg.exe");
            using (var process = Process.Start(new ProcessStartInfo(cli, "set " + Name + " peer " + state.Peer + " endpoint " + endpoint)
            {
                UseShellExecute = false, CreateNoWindow = true
            }))
            {
                if (process.WaitForExit(3000)) return process.ExitCode == 0;
                process.Kill();
                return false;
            }
        }

        private static int WatchWarp(string id)
        {
            Guid token;
            if (!Guid.TryParseExact(id, "N", out token)) return 5;
            var state = ReadWarpWatch();
            if (state == null || state.Id != id || state.Backups == null ||
                !IsGenerationEndpoint(state.Primary) || state.Backups.Any(item => !IsGenerationEndpoint(item))) return 5;
            ValidateKey(state.Peer);
            var endpoints = new[] { state.Primary }.Concat(state.Backups).ToArray();
            int current = 0, failures = 0;
            DateTime retryAfter = DateTime.MinValue;
            while (WatchIsCurrent(id))
            {
                Thread.Sleep(5000);
                if (!WatchIsCurrent(id)) break;
                bool? health = WatchHealthSafely(state);
                if (health != false)
                {
                    failures = 0;
                    if (WatchIsCurrent(id))
                        WriteWarpReserveStatus(health == null ? "Резерв · маршрут вне проверки" :
                            current == 0 ? "" : "WARP · резерв " + current + "/" + state.Backups.Length, endpoints[current]);
                    continue;
                }
                if (++failures < 2 || DateTime.UtcNow < retryAfter) continue;
                if (!WatchIsCurrent(id)) break;
                WriteWarpReserveStatus("Проверяю резерв WARP…", endpoints[current]);
                int selected = current;
                for (int step = 1; step < endpoints.Length; step++)
                {
                    int candidate = (current + step) % endpoints.Length;
                    if (!SetWatchedEndpoint(state, endpoints[candidate])) continue;
                    if (WatchHealthSafely(state) != true) continue;
                    selected = candidate;
                    break;
                }
                if (!WatchIsCurrent(id)) break;
                if (selected == current)
                {
                    SetWatchedEndpoint(state, endpoints[current]);
                    retryAfter = DateTime.UtcNow.AddSeconds(45);
                    WriteWarpReserveStatus("Резерв WARP недоступен", endpoints[current]);
                }
                else
                {
                    current = selected;
                    WriteWarpReserveStatus(current == 0 ? "" : "WARP · резерв " + current + "/" + state.Backups.Length, endpoints[current]);
                }
                failures = 0;
            }
            return 0;
        }
    }
}
