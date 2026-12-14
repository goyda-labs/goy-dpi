using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Management;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.ServiceProcess;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Xml;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Reflection;
using Microsoft.Win32;

[assembly: System.Runtime.Versioning.TargetFramework(".NETFramework,Version=v4.6.2")]
[assembly: AssemblyTitle("GoyDPI")]
[assembly: AssemblyProduct("GoyDPI")]
[assembly: AssemblyVersion("1.3.2.0")]
[assembly: AssemblyFileVersion("1.3.2.0")]

namespace GoyDPI
{
    public sealed class AppSettings
    {
        private readonly Dictionary<string, string> values = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        private readonly string path;
        public bool ReadOnly;

        public AppSettings() : this(Path.Combine(WindowsNetworkProfiles.UserDirectory, "settings.ini")) { }

        internal AppSettings(string settingsPath)
        {
            path = settingsPath;
            try
            {
                if (File.Exists(path))
                    foreach (string line in File.ReadAllLines(path, Encoding.UTF8))
                    {
                        int i = line.IndexOf('=');
                        if (i > 0) values[line.Substring(0, i)] = line.Substring(i + 1);
                    }
            }
            catch { }
        }

        public string Get(string key, string fallback = "")
        {
            string v;
            return values.TryGetValue(key, out v) ? v : fallback;
        }

        public bool GetBool(string key, bool fallback = false)
        {
            string v;
            return values.TryGetValue(key, out v) ? v == "1" : fallback;
        }

        public void Set(string key, string value)
        {
            values[key] = value ?? "";
            Save();
        }

        public void SetBool(string key, bool value) { Set(key, value ? "1" : "0"); }

        internal IEnumerable<string> Keys { get { return values.Keys; } }

        private void Save()
        {
            if (ReadOnly) return;
            string staged = path + "." + Guid.NewGuid().ToString("N") + ".tmp";
            try
            {
                Directory.CreateDirectory(Path.GetDirectoryName(path));
                File.WriteAllLines(staged, values.Select(p => p.Key + "=" + p.Value), new UTF8Encoding(false));
                if (File.Exists(path)) File.Replace(staged, path, null);
                else File.Move(staged, path);
            }
            catch { }
            finally { try { File.Delete(staged); } catch { } }
        }
    }

    internal static class WindowsNetworkProfiles
    {
        internal const string Home = "home", Mobile = "mobile";
        internal static readonly string UserRoot = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "ZapretWidget");
        internal static readonly string RuntimeRoot = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "ZapretWidget");

        private static AppSettings Registry() { return new AppSettings(Path.Combine(UserRoot, "profiles.ini")); }
        private static string active;

        internal static string ActiveId
        {
            get
            {
                if (active == null)
                {
                    var registry = Registry();
                    var id = registry.Get("active", Home);
                    active = IsKnown(id, registry) ? id : Home;
                }
                return active;
            }
        }

        internal static string UserDirectory { get { return DirectoryFor(UserRoot); } }
        internal static string RuntimeDirectory { get { return DirectoryFor(RuntimeRoot); } }

        private static string DirectoryFor(string root)
        {
            return ActiveId == Home ? root : Path.Combine(root, "network-profiles", ActiveId);
        }

        private static bool IsCustom(string id) { return Regex.IsMatch(id ?? "", @"\Acustom-[0-9a-f]{32}\z"); }
        private static bool IsKnown(string id, AppSettings registry)
        {
            return id == Home || id == Mobile || (IsCustom(id) && registry.Get(id).Length > 0);
        }

        internal static KeyValuePair<string, string>[] All()
        {
            var registry = Registry();
            return new[] { Home, Mobile }.Concat(registry.Keys.Where(IsCustom).OrderBy(id => registry.Get(id)))
                .Select(id => new KeyValuePair<string, string>(id,
                    registry.Get(id, id == Home ? "Домашний интернет" : "Мобильный интернет"))).ToArray();
        }

        internal static void SaveName(string id, string name)
        {
            var registry = Registry();
            if (id != Home && id != Mobile && !IsCustom(id)) throw new ArgumentException("Некорректный профиль");
            registry.Set(id, name);
            if (Registry().Get(id) != name) throw new IOException("Не удалось сохранить профиль");
        }

        internal static void Activate(string id)
        {
            var registry = Registry();
            if (!IsKnown(id, registry)) throw new ArgumentException("Профиль не найден");
            string previous = ActiveId;
            if (previous == id) return;
            var oldBlock = ReadBlockRules(previous);
            var newBlock = ReadBlockRules(id);
            bool changeBlock = oldBlock.Any(list => list.Count > 0) || newBlock.Any(list => list.Count > 0);
            if (changeBlock) TachyonBlock.Apply(newBlock[0], newBlock[1]);
            try
            {
                registry.Set("active", id);
                if (Registry().Get("active") != id) throw new IOException("Не удалось переключить профиль");
            }
            catch
            {
                if (changeBlock) TachyonBlock.Apply(oldBlock[0], oldBlock[1]);
                throw;
            }
            active = id;
        }

        private static List<string>[] ReadBlockRules(string id)
        {
            string baseDir = id == Home ? RuntimeRoot : Path.Combine(RuntimeRoot, "network-profiles", id);
            string root = Bundle.Find(baseDir);
            return new[] { ListTools.TachyonBlockDomains, ListTools.TachyonBlockSubnets }.Select(kind =>
            {
                var values = new List<string>();
                if (root != null) ListTools.Read(root, kind, values, new List<string>());
                return values.Select(value =>
                {
                    string normalized, error;
                    if (!ListTools.Normalize(kind, value, out normalized, out error))
                        throw new InvalidDataException(error);
                    return normalized;
                }).ToList();
            }).ToArray();
        }
    }

    public sealed class StrategyInfo
    {
        public string Name;
        public string Path;
        internal readonly List<string> Aliases = new List<string>();

        internal bool MatchesName(string name)
        {
            return string.Equals(Name, name, StringComparison.OrdinalIgnoreCase) ||
                Aliases.Contains(name, StringComparer.OrdinalIgnoreCase);
        }

        public int DiscordOk, DiscordTotal, YoutubeOk, YoutubeTotal, OtherOk, OtherTotal;
        public bool HasScore, IsBest, Picked;
        public int LatencyMs;
        internal int ReachableHosts, DownloadBytes;
        public int Score { get { return DiscordOk * 3 + YoutubeOk * 3 + OtherOk; } }

        public string ShortName
        {
            get
            {
                if (Name == "zapret2 (TCP only)") return "Только TCP";
                if (Name.Equals("general", StringComparison.OrdinalIgnoreCase)) return "Базовая";
                Match m = Regex.Match(Name, @"\((.+)\)");
                return m.Success ? m.Groups[1].Value : Name;
            }
        }
    }

    public sealed class ProcessState
    {
        public bool Running, IsService, ServiceInstalled;
        public int Pid;
        public string Strategy = "", ExePath = "", ImageName = "";
        public DateTime Started;
        public long Memory, CpuTicks;
    }

    public sealed class ProbeTarget
    {
        public string Group, Name, Host;
        internal string Path = "/";
        internal bool TlsOnly;
        public readonly List<double> History = new List<double>();
        public ProbeResult Last;
    }

    public sealed class ProbeResult
    {
        public bool Ok;
        public int TcpMs, TlsMs, HttpStatus;
        internal int DownloadBytes;
        public bool HttpChallenge;
        internal string ResponseBody, HttpLocation;
        public string Error = "";
        public string Route = "";
    }

    public sealed class UpdateInfo
    {
        public string Tag, ZipUrl, Sha256, PageUrl;
        public long Size;
        public bool IsNewer;
        internal UpdateInfo Flowseal;
        internal bool FeedOnly;
    }

    public static class Zapret
    {
        public static bool IsRoot(string dir)
        {
            try
            {
                return !string.IsNullOrEmpty(dir) && File.Exists(Path.Combine(dir, "service.bat")) && File.Exists(Path.Combine(dir, "bin", "winws.exe"));
            }
            catch { return false; }
        }

        public static Version ReadVersion(string root)
        {
            Version v;
            return Version.TryParse(ReadVersionText(root), out v) ? v : new Version(0, 0);
        }

        public static string ReadVersionText(string root)
        {
            try
            {
                foreach (string line in File.ReadLines(Path.Combine(root, "service.bat")))
                {
                    Match m = Regex.Match(line, "LOCAL_VERSION=([0-9A-Za-z\\.\\-]+)");
                    if (m.Success) return m.Groups[1].Value;
                }
            }
            catch { }
            return "";
        }

        public static List<StrategyInfo> LoadStrategies(string root, bool zapret2 = false)
        {
            var list = new List<StrategyInfo>();
            if (zapret2) list.AddRange(Bundle.Zapret2Strategies());
            else if (IsRoot(root))
                foreach (string f in Directory.GetFiles(root, "general*.bat"))
                {
                    if (TryReadLauncher(f, false) != null)
                        list.Add(new StrategyInfo { Name = Path.GetFileNameWithoutExtension(f), Path = f });
                }
            ApplyPickResults(list, zapret2);
            var ordered = list.OrderByDescending(s => s.IsBest)
                .ThenByDescending(s => s.HasScore ? s.Score : -1)
                .ThenBy(s => Regex.Replace(s.Name, @"\d+", m => m.Value.PadLeft(6, '0')), StringComparer.OrdinalIgnoreCase);
            return DeduplicateStrategies(ordered, strategy => zapret2 ? Bundle.ReadZapret2Args(root, strategy)
                : BuildArgs(root, strategy.Path));
        }

        internal static List<StrategyInfo> DeduplicateStrategies(IEnumerable<StrategyInfo> strategies,
            Func<StrategyInfo, string> readArgs)
        {
            var unique = new List<StrategyInfo>();
            var byArguments = new Dictionary<string, StrategyInfo>(StringComparer.Ordinal);
            foreach (var strategy in strategies)
            {
                string args;
                try { args = readArgs(strategy); }
                catch (IOException) { unique.Add(strategy); continue; }
                catch (UnauthorizedAccessException) { unique.Add(strategy); continue; }
                catch (InvalidOperationException) { unique.Add(strategy); continue; }

                // Preserve whitespace within quotes and all argument ordering. WireGuard remains manual.
                string key = Regex.Replace(args.Trim(), @"""[^""]*""|[ 	]+", match =>
                    match.Value[0] == '"' ? match.Value : " ");
                if (strategy.Name == Bundle.Zapret2WireGuard) key = "wireguard|" + key;
                StrategyInfo first;
                if (byArguments.TryGetValue(key, out first))
                    first.Aliases.Add(strategy.Name);
                else
                {
                    byArguments.Add(key, strategy);
                    unique.Add(strategy);
                }
            }
            return unique;
        }

        private static void ApplyPickResults(List<StrategyInfo> list, bool zapret2)
        {
            try
            {
                ApplyScoreFile(list, Bundle.PickFile(Bundle.DefaultBase, "autopick", zapret2), true);
                string winner = File.Exists(Bundle.PickFile(Bundle.DefaultBase, "autopick-winner", zapret2)) ? File.ReadAllText(Bundle.PickFile(Bundle.DefaultBase, "autopick-winner", zapret2)).Trim() : null;
                StrategyInfo best = winner == null
                    ? list.Where(s => s.HasScore && s.Score > 0).OrderByDescending(s => s.Score).ThenBy(s => s.LatencyMs).FirstOrDefault()
                    : list.FirstOrDefault(s => s.HasScore && s.Name == winner);
                if (best != null) best.IsBest = true;
                // Live measurements fill in strategies the full auto-pick has not covered yet.
                ApplyScoreFile(list, MeasuredPath, false);
            }
            catch { }
        }

        private static void ApplyScoreFile(List<StrategyInfo> list, string file, bool picked)
        {
            if (!File.Exists(file)) return;
            foreach (string line in File.ReadAllLines(file, Encoding.UTF8))
            {
                string[] p = line.Split('|');
                if (p.Length != 8) continue;
                StrategyInfo s = list.FirstOrDefault(x => x.Name.Equals(p[0], StringComparison.OrdinalIgnoreCase));
                if (s == null || s.HasScore) continue;
                s.DiscordOk = int.Parse(p[1]); s.DiscordTotal = int.Parse(p[2]);
                s.YoutubeOk = int.Parse(p[3]); s.YoutubeTotal = int.Parse(p[4]);
                s.OtherOk = int.Parse(p[5]); s.OtherTotal = int.Parse(p[6]);
                s.LatencyMs = int.Parse(p[7]);
                s.HasScore = true;
                s.Picked = picked;
            }
        }

        public static string MeasuredPath
        {
            get { return Path.Combine(WindowsNetworkProfiles.UserDirectory, "measured.txt"); }
        }

        public static void SaveMeasured(string file, string strategy, int discordOk, int discordTotal, int youtubeOk, int youtubeTotal, int latencyMs)
        {
            Directory.CreateDirectory(Path.GetDirectoryName(file));
            List<string> lines = File.Exists(file)
                ? File.ReadAllLines(file, Encoding.UTF8).Where(l => !l.StartsWith(strategy + "|", StringComparison.OrdinalIgnoreCase)).ToList()
                : new List<string>();
            lines.Add(string.Join("|", strategy, discordOk, discordTotal, youtubeOk, youtubeTotal, 0, 0, latencyMs));
            File.WriteAllLines(file, lines, new UTF8Encoding(false));
        }

        /// <summary>Returns the winws arguments from a strategy .bat, expanded exactly as cmd.exe would.</summary>
        internal static string TryReadLauncher(string path, bool zapret2)
        {
            string text = Regex.Replace(File.ReadAllText(path, Encoding.UTF8), @"\^[ \t]*\r?\n", " ");
            string exe = zapret2 ? "winws2" : "winws";
            Match launch = Regex.Match(text, "^start \"zapret: %~n0\" /min \"%BIN%" + exe + "\\.exe\"[ \t]+(.+?)\\s*$",
                RegexOptions.Multiline | RegexOptions.IgnoreCase);
            return launch.Success ? launch.Groups[1].Value : null;
        }

        public static string BuildArgs(string root, string batPath)
        {
            string launcher = TryReadLauncher(batPath, false);
            if (launcher == null) throw new InvalidOperationException("Не удалось разобрать стратегию " + Path.GetFileName(batPath));
            string full = root.TrimEnd('\\') + "\\";
            string args = launcher
                .Replace("%BIN%", full + "bin\\")
                .Replace("%LISTS%", full + "lists\\")
                .Replace("%GameFilterTCP%", "12")
                .Replace("%GameFilterUDP%", "12");
            if (args.IndexOf('%') >= 0)
                throw new InvalidOperationException("Неизвестный параметр в стратегии " + Path.GetFileName(batPath));

            // cmd.exe removes a caret outside quotes and keeps the next character (--x=^! becomes --x=!).
            var result = new StringBuilder(args.Length);
            bool quoted = false;
            for (int i = 0; i < args.Length; i++)
            {
                char c = args[i];
                if (c == '"') quoted = !quoted;
                if (c == '^' && !quoted && i + 1 < args.Length) { result.Append(args[++i]); continue; }
                result.Append(c);
            }
            string expanded = result.ToString();
            foreach (var list in new[] { ListTools.TachyonDomains, ListTools.TachyonSubnets, ListTools.WidgetServices })
            {
                string path = Path.Combine(root, "lists", list.File);
                if (!File.Exists(path) || new FileInfo(path).Length == 0) continue;
                string option = list.IsIp ? "--ipset=" : "--hostlist=";
                string existing = option + "\"" + Path.Combine(root, "lists", list.IsIp ? "ipset-all.txt" : ListTools.General.File) + "\"";
                expanded = expanded.Replace(existing, existing + " " + option + "\"" + path + "\"");
            }
            return AddDirectExclusions(root, expanded);
        }

        internal static string AddDirectExclusions(string root, string args)
        {
            if (string.IsNullOrEmpty(root)) return args;
            var exclude = new StringBuilder();
            foreach (var list in new[] { ListTools.TachyonDirectDomains, ListTools.TachyonDirectSubnets })
            {
                string path = Path.Combine(root, "lists", list.File);
                if (File.Exists(path) && new FileInfo(path).Length > 0)
                    exclude.Append(list.IsIp ? " --ipset-exclude=\"" : " --hostlist-exclude=\"").Append(path).Append("\"");
            }
            if (exclude.Length > 0)
                args = Regex.Replace(args, @"(?<=\s)--new(?=\s)|$", match =>
                    match.Length == 0 ? exclude.ToString() : exclude.ToString().TrimStart() + " --new");
            return args;
        }

        public static ProcessState ReadProcess(string imageName = null, string baseDir = null)
        {
            var st = new ProcessState();
            try
            {
                using (var sc = new ServiceController("zapret"))
                {
                    st.ServiceInstalled = true;
                    st.IsService = sc.Status == ServiceControllerStatus.Running;
                }
            }
            catch (InvalidOperationException) { st.ServiceInstalled = false; }

            try
            {
                using (var q = new ManagementObjectSearcher("SELECT Name,ProcessId,ExecutablePath,CreationDate,WorkingSetSize,KernelModeTime,UserModeTime FROM Win32_Process WHERE Name='winws.exe' OR Name='winws2.exe'"))
                using (var results = q.Get())
                {
                    foreach (ManagementObject o in results)
                    {
                        using (o)
                        {
                            string name = Convert.ToString(o["Name"]);
                            if (imageName != null && !name.Equals(imageName, StringComparison.OrdinalIgnoreCase)) continue;
                            st.Running = true;
                            st.Pid = Convert.ToInt32(o["ProcessId"]);
                            st.ExePath = Convert.ToString(o["ExecutablePath"]);
                            st.ImageName = name;
                            string created = Convert.ToString(o["CreationDate"]);
                            if (!string.IsNullOrEmpty(created)) st.Started = ManagementDateTimeConverter.ToDateTime(created);
                            st.Memory = Convert.ToInt64(o["WorkingSetSize"]);
                            st.CpuTicks = Convert.ToInt64(o["KernelModeTime"]) + Convert.ToInt64(o["UserModeTime"]);
                        }
                        break;
                    }
                }
            }
            catch { }

            if (st.Running)
            {
                try
                {
                    using (Process p = Process.GetProcessById(st.Pid))
                    {
                        string title = p.MainWindowTitle ?? "";
                        if (title.StartsWith("zapret:")) st.Strategy = title.Substring(7).Trim();
                    }
                }
                catch { }
                string active = Bundle.ReadActive(st.Pid, baseDir);
                if (active.Length > 0) st.Strategy = active;
                if (st.Strategy.Length == 0 && st.ServiceInstalled)
                {
                    try
                    {
                        using (RegistryKey k = Registry.LocalMachine.OpenSubKey(@"System\CurrentControlSet\Services\zapret"))
                            if (k != null) st.Strategy = Convert.ToString(k.GetValue("zapret-discord-youtube", ""));
                    }
                    catch { }
                }
            }
            return st;
        }

        /// <summary>Runs cmd.exe with a UAC prompt. Returns false when the user declines.</summary>
        public static bool RunElevated(string file, string args, string workDir, bool hidden)
        {
            try
            {
                var psi = new ProcessStartInfo(file, args)
                {
                    UseShellExecute = true,
                    Verb = "runas",
                    WorkingDirectory = workDir,
                    WindowStyle = hidden ? ProcessWindowStyle.Hidden : ProcessWindowStyle.Normal
                };
                using (Process.Start(psi)) { }
                return true;
            }
            catch (Win32Exception ex)
            {
                if (ex.NativeErrorCode == 1223) return false;
                throw;
            }
        }

        /// <summary>Runs a program with UAC and waits. Returns its exit code, or -1 when the user declines.</summary>
        public static int RunElevatedWait(string file, string args)
        {
            try
            {
                var psi = new ProcessStartInfo(file, args)
                {
                    UseShellExecute = true,
                    Verb = "runas",
                    WorkingDirectory = Environment.SystemDirectory,
                    WindowStyle = ProcessWindowStyle.Hidden
                };
                using (Process p = Process.Start(psi))
                {
                    p.WaitForExit();
                    return p.ExitCode;
                }
            }
            catch (Win32Exception ex)
            {
                if (ex.NativeErrorCode == 1223) return -1;
                throw;
            }
        }

        public static bool Stop(ProcessState process)
        {
            return process.Pid > 0 && RunElevated(Path.Combine(Environment.SystemDirectory, "taskkill.exe"),
                "/F /PID " + process.Pid + " /FI \"IMAGENAME eq " + process.ImageName + "\"", Environment.SystemDirectory, true);
        }
    }

    public static class Net
    {
        [StructLayout(LayoutKind.Sequential)]
        private struct Ipv4Route
        {
            public uint Destination, Mask, Policy, NextHop, InterfaceIndex, Type, Protocol, Age, NextHopAs;
            public uint Metric1, Metric2, Metric3, Metric4, Metric5;
        }

        [DllImport("iphlpapi.dll")]
        private static extern uint GetBestRoute(uint destination, uint source, out Ipv4Route route);

        [DllImport("iphlpapi.dll")]
        private static extern int GetBestInterface(uint destAddr, out uint bestIfIndex);

        internal static string ExplainIpv4Route(IPAddress address)
        {
            Ipv4Route route;
            if (address.AddressFamily != AddressFamily.InterNetwork ||
                GetBestRoute(BitConverter.ToUInt32(address.GetAddressBytes(), 0), 0, out route) != 0)
                return address + " · Нет маршрута IPv4";
            int bits = BitConverter.GetBytes(route.Mask).Sum(value => Enumerable.Range(0, 8).Count(bit => (value & (1 << bit)) != 0));
            NetworkInterface adapter = FindIpv4Interface(route.InterfaceIndex);
            return address + " → " + new IPAddress(route.Destination) + "/" + bits + " · " +
                (adapter != null ? adapter.Name : "интерфейс " + route.InterfaceIndex);
        }

        public static NetworkInterface BestInterface(string ip)
        {
            try
            {
                uint index;
                uint dest = BitConverter.ToUInt32(IPAddress.Parse(ip).GetAddressBytes(), 0);
                if (GetBestInterface(dest, out index) != 0) return null;
                return FindIpv4Interface(index);
            }
            catch { }
            return null;
        }

        private static NetworkInterface FindIpv4Interface(uint index)
        {
            foreach (NetworkInterface adapter in NetworkInterface.GetAllNetworkInterfaces())
            {
                try
                {
                    var properties = adapter.GetIPProperties().GetIPv4Properties();
                    if (properties != null && properties.Index == index) return adapter;
                }
                catch (NetworkInformationException) { }
            }
            return null;
        }

        public static bool IsVpn(NetworkInterface n)
        {
            if (n == null) return false;
            string s = (n.Name + " " + n.Description).ToLowerInvariant();
            return s.Contains("amnezia") || s.Contains("wireguard") || s.Contains("wintun") || s.Contains("openvpn") || s.Contains("tap-windows") || n.NetworkInterfaceType == NetworkInterfaceType.Ppp;
        }

        // Blocks often pass the TLS handshake and then freeze after ~16 KB, so "deep" also reads real data.
        private static bool ReadBody(SslStream stream, string host, int timeout, bool requireHttpSuccess, string path,
            ProbeResult result, bool captureBody, bool detectBlockPage, int downloadBytes, bool jpeg)
        {
            try
            {
                Task<bool> read = Task.Run(() =>
                {
                    bool download = downloadBytes > 0;
                    string range = download ? "Range: bytes=0-" + (downloadBytes - 1) + "\r\nAccept-Encoding: identity\r\n" : "";
                    byte[] request = Encoding.ASCII.GetBytes("GET " + path + (captureBody || download ? " HTTP/1.0" : " HTTP/1.1") +
                        "\r\nHost: " + host + "\r\nUser-Agent: Mozilla/5.0\r\nAccept: */*\r\n" + range + "Connection: close\r\n\r\n");
                    stream.Write(request, 0, request.Length);
                    var buffer = new byte[8192];
                    const int readLimit = 32768;
                    int total = 0;
                    var headers = new StringBuilder();
                    var body = captureBody ? new StringBuilder() : null;
                    while (download ? headers != null || result.DownloadBytes < downloadBytes : total < readLimit)
                    {
                        int toRead = download && headers == null ? Math.Min(buffer.Length, downloadBytes - result.DownloadBytes) : buffer.Length;
                        int n = stream.Read(buffer, 0, toRead);
                        if (n <= 0) break;
                        if ((requireHttpSuccess || detectBlockPage || download) && headers != null && headers.Length < readLimit)
                        {
                            headers.Append(Encoding.ASCII.GetString(buffer, 0, Math.Min(n, readLimit - headers.Length)));
                            string response = headers.ToString();
                            int end = response.IndexOf("\r\n\r\n", StringComparison.Ordinal);
                            if (end >= 0)
                            {
                                var status = Regex.Match(response, @"^HTTP/1\.[01] (\d{3})(?: |\r\n)");
                                int code;
                                if (status.Success && int.TryParse(status.Groups[1].Value, out code)) result.HttpStatus = code;
                                string header = response.Substring(0, end);
                                var location = Regex.Match(header, @"^Location:[ 	]*([^\r\n]+)", RegexOptions.Multiline | RegexOptions.IgnoreCase);
                                if (location.Success) result.HttpLocation = location.Groups[1].Value.Trim();
                                result.HttpChallenge = Regex.IsMatch(header,
                                    @"^cf-mitigated:[ \t]*challenge[ \t]*\r?$", RegexOptions.Multiline | RegexOptions.IgnoreCase);
                                if (result.HttpChallenge || (requireHttpSuccess && result.HttpStatus >= 300) ||
                                    (detectBlockPage && (result.HttpStatus == 403 || result.HttpStatus == 451 || result.HttpStatus >= 500)))
                                    return false;
                                if (download)
                                {
                                    if ((result.HttpStatus != 200 && result.HttpStatus != 206) ||
                                        Regex.IsMatch(header, @"^Transfer-Encoding:", RegexOptions.Multiline | RegexOptions.IgnoreCase) ||
                                        (jpeg && !Regex.IsMatch(header, @"^Content-Type:[ \t]*image/jpeg(?:[; \t]|\r?$)",
                                            RegexOptions.Multiline | RegexOptions.IgnoreCase))) return false;
                                    result.DownloadBytes = response.Length - end - 4;
                                }
                                if (body != null) body.Append(response.Substring(end + 4));
                                headers = null;
                            }
                            else if (download && headers.Length == readLimit) return false;
                        }
                        else if (download && headers == null) result.DownloadBytes += n;
                        else if (body != null && headers == null)
                            body.Append(Encoding.ASCII.GetString(buffer, 0, n));
                        total += n;
                    }
                    if (download) return result.DownloadBytes >= downloadBytes;
                    if (body != null && headers == null) result.ResponseBody = body.ToString();
                    return total > 0 && (!detectBlockPage || result.HttpStatus > 0) &&
                        (!requireHttpSuccess || (result.HttpStatus >= 200 && result.HttpStatus < 300));
                });
                return read.Wait(timeout) && read.Result;
            }
            catch { return false; }
        }

        internal static int ProbeTimeout(string input)
        {
            int seconds;
            return int.TryParse(input, out seconds) && (seconds == 2 || seconds == 3 || seconds == 5 || seconds == 7 || seconds == 10)
                ? seconds * 1000 : 10000;
        }

        public static ProbeResult Probe(string host, bool deep = false, int timeout = 10000, bool requireHttpSuccess = false)
        {
            return ProbeAt(host, deep, timeout, requireHttpSuccess, null);
        }

        internal static ProbeResult ProbeAt(string host, bool deep, int timeout, bool requireHttpSuccess, IPAddress selectedAddress,
            string path = "/", bool captureBody = false, bool detectBlockPage = false, IPAddress sourceAddress = null,
            int downloadBytes = 0, bool jpeg = false)
        {
            var deadline = Stopwatch.StartNew();
            Func<int> remaining = () => Math.Max(0, timeout - (int)deadline.ElapsedMilliseconds);
            var r = new ProbeResult();
            TcpClient client = null;
            SslStream ssl = null;
            try
            {
                IPAddress ip = selectedAddress;
                if (ip == null)
                {
                    Task<IPAddress[]> dns = Dns.GetHostAddressesAsync(host);
                    if (!dns.Wait(remaining())) { r.Error = "DNS"; return r; }
                    ip = dns.Result.FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork);
                }
                if (ip == null) { r.Error = "DNS"; return r; }
                NetworkInterface adapter = BestInterface(ip.ToString());
                if (adapter != null)
                    r.Route = adapter.Name.Equals("ZapretWidgetWARP", StringComparison.OrdinalIgnoreCase) ? "WARP"
                        : IsVpn(adapter) ? "VPN" : "напрямую";

                client = new TcpClient(AddressFamily.InterNetwork);
                if (sourceAddress != null) client.Client.Bind(new IPEndPoint(sourceAddress, 0));
                client.ReceiveTimeout = timeout;
                client.SendTimeout = timeout;
                Stopwatch sw = Stopwatch.StartNew();
                Task connect = client.ConnectAsync(ip, 443);
                if (!connect.Wait(remaining())) { r.Error = "TCP"; return r; }
                r.TcpMs = (int)sw.ElapsedMilliseconds;

                sw.Restart();
                ssl = new SslStream(client.GetStream(), false, (s, c, ch, e) => e == SslPolicyErrors.None);
                SslStream stream = ssl;
                // TLS 1.3 in Schannel exists only on Windows 11; requesting it on Windows 10 fails.
                SslProtocols protocols = Environment.OSVersion.Version.Build >= 22000 ? (SslProtocols)(3072 | 12288) : (SslProtocols)3072;
                Task auth = Task.Run(() => stream.AuthenticateAsClient(host, null, protocols, false));
                if (!auth.Wait(remaining())) { r.Error = "TLS"; return r; }
                r.TlsMs = (int)sw.ElapsedMilliseconds;
                if (deep && !ReadBody(stream, host, remaining(), requireHttpSuccess, path, r, captureBody, detectBlockPage, downloadBytes, jpeg))
                {
                    r.Error = r.HttpChallenge ? "Проверка браузера" :
                        r.HttpStatus >= 300 ? "HTTP " + r.HttpStatus : downloadBytes > 0 ? "Загрузка не завершена" : "HTTP / данные";
                    return r;
                }
                r.Ok = true;
            }
            catch (AggregateException ex)
            {
                r.Error = r.TcpMs > 0 ? "TLS" : (ex.InnerException is SocketException ? "TCP" : "Ошибка");
            }
            catch { r.Error = r.TcpMs > 0 ? "TLS" : "Ошибка"; }
            finally
            {
                try { if (ssl != null) ssl.Dispose(); } catch { }
                try { if (client != null) client.Close(); } catch { }
            }
            return r;
        }

        public static long PingOnce(string host, int timeout = 10000)
        {
            try
            {
                using (var p = new Ping())
                {
                    PingReply reply = p.Send(host, timeout);
                    return reply.Status == IPStatus.Success ? reply.RoundtripTime : -1;
                }
            }
            catch { return -1; }
        }

        public static string Speed(double bytesPerSec)
        {
            double bits = bytesPerSec * 8;
            if (bits >= 1e9) return (bits / 1e9).ToString("0.0") + " Гбит/с";
            if (bits >= 1e6) return (bits / 1e6).ToString("0.0") + " Мбит/с";
            if (bits >= 1e3) return (bits / 1e3).ToString("0") + " Кбит/с";
            return bits.ToString("0") + " бит/с";
        }

        public static string Size(long bytes, bool binaryUnits = false)
        {
            if (binaryUnits && bytes >= 1L << 40) return (bytes / (double)(1L << 40)).ToString("0.00") + " ТиБ";
            if (bytes >= 1L << 30) return (bytes / (double)(1L << 30)).ToString("0.00") + (binaryUnits ? " ГиБ" : " ГБ");
            if (bytes >= 1L << 20) return (bytes / (double)(1L << 20)).ToString("0.0") + (binaryUnits ? " МиБ" : " МБ");
            if (bytes >= 1L << 10) return (bytes / (double)(1L << 10)).ToString("0") + (binaryUnits ? " КиБ" : " КБ");
            return bytes + " Б";
        }
    }

    /// <summary>The zapret copy embedded in the exe, unpacked to an admin-only folder because it runs elevated.</summary>
    public static class Bundle
    {
        public const string DefaultStrategy = "general (ALT11)";
        public const string Zapret2Default = "zapret2 (TCP + UDP)";
        internal const string BundledZapret2Version = "1.0.6";
        public const string Zapret2WireGuard = "zapret2 (WireGuard)";
        private const string Zapret2Payload = "GoyDPI.Zapret2.zip";

        internal static List<StrategyInfo> Zapret2Strategies(string runtime = null)
        {
            string active = runtime ?? FindZapret2(DefaultBase);
            string directory = active == null ? null : Path.Combine(active, "strategies");
            if (directory != null && Directory.Exists(directory))
                return Directory.GetFiles(directory, "*.args")
                    .Select(path => new StrategyInfo { Name = Path.GetFileNameWithoutExtension(path),
                        Path = Path.Combine("strategies", Path.GetFileName(path)) }).ToList();

            using (Stream stream = Assembly.GetExecutingAssembly().GetManifestResourceStream(Zapret2Payload))
            using (var zip = new ZipArchive(stream, ZipArchiveMode.Read))
                return zip.Entries.Where(e => e.FullName.StartsWith("strategies/", StringComparison.Ordinal)
                    && e.Name.EndsWith(".args", StringComparison.Ordinal))
                    .Select(e => new StrategyInfo { Name = Path.GetFileNameWithoutExtension(e.Name), Path = e.FullName })
                    .ToList();
        }

        private static string PrepareZapret2(string baseDir)
        {
            string current = FindZapret2(baseDir);
            if (current != null) return current;
            using (Stream stream = Assembly.GetExecutingAssembly().GetManifestResourceStream(Zapret2Payload))
            {
                string hash;
                using (var sha = SHA256.Create()) hash = BitConverter.ToString(sha.ComputeHash(stream)).Replace("-", "");
                stream.Position = 0;
                string target = Path.Combine(baseDir, "zapret2-" + hash);
                if (IsTrusted(target) && File.Exists(Path.Combine(target, "winws2.exe"))) return target;
                LockBase(baseDir);
                string staging = target + "." + Guid.NewGuid().ToString("N") + ".tmp";
                try
                {
                    using (var zip = new ZipArchive(stream, ZipArchiveMode.Read, true))
                        Updater.Extract(zip, staging, requireServiceMarker: false);
                    SetAdminOwner(staging);
                    Directory.Move(staging, target);
                }
                finally
                {
                    if (Directory.Exists(staging)) Directory.Delete(staging, true);
                }
                return target;
            }
        }

        private static string FindZapret2(string baseDir)
        {
            try
            {
                if (!IsTrusted(baseDir)) return null;
                string tag = File.ReadAllText(Path.Combine(baseDir, "zapret2-current.txt")).Trim();
                if (!Regex.IsMatch(tag, @"\Av[0-9]+(?:\.[0-9]+){1,3}(?:-[a-f0-9]{8})?\z")) return null;
                string target = Path.Combine(baseDir, "zapret2-" + tag);
                return IsTrusted(target) && File.Exists(Path.Combine(target, "winws2.exe")) ? target : null;
            }
            catch (IOException) { return null; }
            catch (UnauthorizedAccessException) { return null; }
        }

        public static string Zapret2Version(string baseDir)
        {
            string current = FindZapret2(baseDir);
            return current == null ? BundledZapret2Version : Path.GetFileName(current).Substring("zapret2-v".Length).Split('-')[0];
        }

        internal static string FlowsealVersion(string baseDir)
        {
            string runtime = FindZapret2(baseDir);
            if (runtime == null) return "";
            try { return File.ReadAllText(Path.Combine(runtime, "flowseal-version.txt")).Trim(); }
            catch (IOException) { return ""; }
            catch (UnauthorizedAccessException) { return ""; }
        }

        private static void UpdateZapret2(string baseDir, string expectedTag, string expectedFlowseal)
        {
            LockBase(baseDir);
            using (FileStream updateLock = new FileStream(Path.Combine(baseDir, "zapret2-update.lock"),
                FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None))
            {
                string local = Zapret2Version(baseDir);
                UpdateInfo info = Updater.CheckZapret2(local, FlowsealVersion(baseDir)).GetAwaiter().GetResult();
                if (!info.IsNewer || info.Tag != expectedTag || info.Flowseal.Tag != expectedFlowseal)
                    throw new InvalidOperationException("Релиз изменился. Проверьте обновления ещё раз.");
                if (!Regex.IsMatch(info.Tag ?? "", @"\Av[0-9]+(?:\.[0-9]+){1,3}\z"))
                    throw new InvalidOperationException("Неожиданный формат версии zapret2");
                string oldRuntime = FindZapret2(baseDir);
                string suffix = Guid.NewGuid().ToString("N").Substring(0, 8);
                string target = Path.Combine(baseDir, "zapret2-" + info.Tag + "-" + suffix);
                string staging = Path.Combine(baseDir, "zu-" + suffix + ".tmp");
                string marker = Path.Combine(baseDir, "zapret2-current.txt");
                string pendingMarker = staging + ".version";
                string listRoot = Find(baseDir);
                ProcessState previous = null;
                bool restarted = false;
                try
                {
                    using (Stream stream = Assembly.GetExecutingAssembly().GetManifestResourceStream(Zapret2Payload))
                    using (var embedded = new ZipArchive(stream, ZipArchiveMode.Read))
                        Updater.Extract(embedded, staging, requireServiceMarker: false);
                    Updater.InstallZapret2Files(info, staging).GetAwaiter().GetResult();
                    Updater.InstallFlowsealStrategies(info.Flowseal, staging).GetAwaiter().GetResult();
                    foreach (StrategyInfo strategy in Zapret.DeduplicateStrategies(Zapret2Strategies(staging),
                        item => BuildZapret2Args(listRoot, staging, item)))
                    {
                        string args = BuildZapret2Args(listRoot, staging, strategy);
                        using (Process test = Process.Start(new ProcessStartInfo(Path.Combine(staging, "winws2.exe"), "--dry-run " + args)
                        { UseShellExecute = false, CreateNoWindow = true, WorkingDirectory = staging }))
                        {
                            if (!test.WaitForExit(15000))
                            {
                                test.Kill();
                                throw new InvalidOperationException("Проверка стратегии превысила время ожидания: " + strategy.ShortName);
                            }
                            if (test.ExitCode != 0)
                                throw new InvalidOperationException("Новая версия отклонила стратегию: " + strategy.ShortName);
                        }
                    }

                    previous = Zapret.ReadProcess("winws2.exe", baseDir);
                    if (previous.Running && previous.ImageName == "winws2.exe")
                        oldRuntime = oldRuntime ?? PrepareZapret2(baseDir);
                    if (previous.Running && previous.ImageName == "winws2.exe" &&
                        (previous.IsService || string.IsNullOrEmpty(ReadActive(previous.Pid, baseDir)) ||
                        !string.Equals(previous.ExePath, Path.Combine(oldRuntime, "winws2.exe"), StringComparison.OrdinalIgnoreCase)))
                        throw new InvalidOperationException("Остановите внешний экземпляр winws2 перед обновлением");
                    SetAdminOwner(staging);
                    File.WriteAllText(pendingMarker, Path.GetFileName(target).Substring("zapret2-".Length), Encoding.ASCII);
                    Directory.Move(staging, target);
                    try
                    {
                        if (previous.Running && previous.ImageName == "winws2.exe")
                        {
                            restarted = true;
                            string selected = Zapret2Strategies(target).Any(item => item.Name == previous.Strategy)
                                ? previous.Strategy : Zapret2Default;
                            StartHidden(listRoot, selected, baseDir, target, previous);
                        }
                        if (File.Exists(marker)) File.Replace(pendingMarker, marker, null);
                        else File.Move(pendingMarker, marker);
                    }
                    catch
                    {
                        try
                        {
                            if (restarted)
                            {
                                ProcessState current = Zapret.ReadProcess("winws2.exe", baseDir);
                                if (current.Pid != previous.Pid)
                                {
                                    if (current.Running && !string.Equals(current.ExePath, Path.Combine(target, "winws2.exe"),
                                        StringComparison.OrdinalIgnoreCase))
                                        throw new InvalidOperationException("Откат остановлен: запущен другой экземпляр winws2");
                                    StartHidden(listRoot, previous.Strategy, baseDir, oldRuntime, current);
                                }
                            }
                        }
                        finally
                        {
                            try { Directory.Delete(target, true); } catch (IOException) { }
                        }
                        throw;
                    }
                }
                finally
                {
                    if (File.Exists(pendingMarker)) File.Delete(pendingMarker);
                    if (Directory.Exists(staging)) Directory.Delete(staging, true);
                }
            }
        }

        private const string PayloadName = "GoyDPI.Payload.zip";

        public static string DefaultBase
        {
            get { return WindowsNetworkProfiles.RuntimeDirectory; }
        }

        public static string TargetFor(string baseDir, string version)
        {
            return Path.Combine(baseDir, "runtime", Regex.Replace(version, @"[^0-9A-Za-z\.\-]", ""));
        }

        private static Stream OpenPayload()
        {
            return Assembly.GetExecutingAssembly().GetManifestResourceStream(PayloadName);
        }

        internal static string BundledStrategy(string requested)
        {
            if (string.IsNullOrEmpty(requested)) return DefaultStrategy;
            using (Stream stream = OpenPayload())
            using (var zip = new ZipArchive(stream, ZipArchiveMode.Read))
            {
                var entry = zip.Entries.FirstOrDefault(item => item.FullName == item.Name &&
                    item.Name.StartsWith("general", StringComparison.OrdinalIgnoreCase) &&
                    item.Name.Equals(requested + ".bat", StringComparison.OrdinalIgnoreCase));
                return entry != null ? Path.GetFileNameWithoutExtension(entry.Name) : DefaultStrategy;
            }
        }

        public static string BundledVersion()
        {
            try
            {
                using (Stream s = OpenPayload())
                using (var zip = new ZipArchive(s, ZipArchiveMode.Read))
                {
                    ZipArchiveEntry e = zip.GetEntry("service.bat");
                    using (var r = new StreamReader(e.Open()))
                    {
                        Match m = Regex.Match(r.ReadToEnd(), "LOCAL_VERSION=([0-9A-Za-z\\.\\-]+)");
                        return m.Success ? m.Groups[1].Value : "";
                    }
                }
            }
            catch { return ""; }
        }

        public static string Find(string baseDir = null)
        {
            try
            {
                baseDir = baseDir ?? DefaultBase;
                string runtime = Path.Combine(baseDir, "runtime");
                if (!Directory.Exists(runtime) || !IsTrusted(baseDir)) return null;
                return Directory.GetDirectories(runtime)
                    .Where(d => !d.EndsWith(".tmp") && Zapret.IsRoot(d) && IsTrusted(d))
                    .OrderByDescending(Zapret.ReadVersion)
                    .FirstOrDefault();
            }
            catch { return null; }
        }

        public static bool IsTrusted(string dir)
        {
            try
            {
                if (!Directory.Exists(dir)) return false;
                var owner = (SecurityIdentifier)Directory.GetAccessControl(dir, AccessControlSections.Owner).GetOwner(typeof(SecurityIdentifier));
                return owner.IsWellKnown(WellKnownSidType.BuiltinAdministratorsSid) || owner.IsWellKnown(WellKnownSidType.LocalSystemSid);
            }
            catch { return false; }
        }

        public static void SetAdminOwner(string dir)
        {
            DirectorySecurity ds = Directory.GetAccessControl(dir, AccessControlSections.Owner);
            ds.SetOwner(new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null));
            Directory.SetAccessControl(dir, ds);
        }

        internal static void LockBase(string baseDir)
        {
            Directory.CreateDirectory(baseDir);
            var ds = new DirectorySecurity();
            var admins = new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null);
            var system = new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null);
            var users = new SecurityIdentifier(WellKnownSidType.BuiltinUsersSid, null);
            const InheritanceFlags inherit = InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit;
            ds.SetOwner(admins);
            ds.SetAccessRuleProtection(true, false);
            ds.AddAccessRule(new FileSystemAccessRule(admins, FileSystemRights.FullControl, inherit, PropagationFlags.None, AccessControlType.Allow));
            ds.AddAccessRule(new FileSystemAccessRule(system, FileSystemRights.FullControl, inherit, PropagationFlags.None, AccessControlType.Allow));
            ds.AddAccessRule(new FileSystemAccessRule(users, FileSystemRights.ReadAndExecute, inherit, PropagationFlags.None, AccessControlType.Allow));
            Directory.SetAccessControl(baseDir, ds);
            Directory.CreateDirectory(Path.Combine(baseDir, "runtime"));
        }

        private static string InstallBundled(string baseDir)
        {
            string version = BundledVersion();
            if (version.Length == 0) throw new InvalidOperationException("Встроенный архив повреждён");
            string target = TargetFor(baseDir, version);
            if (IsTrusted(target) && Zapret.IsRoot(target)) return target;
            if (Directory.Exists(target)) Directory.Delete(target, true);
            string staging = target + ".tmp";
            if (Directory.Exists(staging)) Directory.Delete(staging, true);
            try
            {
                using (Stream s = OpenPayload())
                using (var zip = new ZipArchive(s, ZipArchiveMode.Read))
                    Updater.Extract(zip, staging);
                if (!Zapret.IsRoot(staging)) throw new InvalidOperationException("Встроенный архив неполный");
                Directory.Move(staging, target);
                SetAdminOwner(target);
            }
            finally
            {
                try { if (Directory.Exists(staging)) Directory.Delete(staging, true); } catch { }
            }
            return target;
        }

        private static string PrepareListRoot(string baseDir)
        {
            LockBase(baseDir);
            return InstallBundled(baseDir);
        }

        /// <summary>Elevated entry point: unpacks or updates zapret and optionally starts a strategy.</summary>
        public static int RunHelper(string[] args)
        {
            string baseDir = Program.Arg(args, "--base") ?? DefaultBase;
            try
            {
                if (Array.IndexOf(args, "--auto-config-dpi") >= 0)
                    return AutoConfigureDpi(baseDir, Program.Arg(args, "--pending"), Program.Arg(args, "--cancel-file"),
                        Net.ProbeTimeout(Program.Arg(args, "--probe-timeout")),
                        Array.IndexOf(args, "--lists-only") >= 0, Array.IndexOf(args, "--strategies-only") >= 0);

                if (Array.IndexOf(args, "--auto-pick") >= 0)
                    return AutoPick(baseDir, Program.Arg(args, "--cancel-file"), Net.ProbeTimeout(Program.Arg(args, "--probe-timeout")),
                        Program.Arg(args, "--targets"), Array.IndexOf(args, "--zapret2") >= 0);

                if (Array.IndexOf(args, "--update-runtime") >= 0 && Array.IndexOf(args, "--zapret2") >= 0)
                {
                    UpdateZapret2(baseDir, Program.Arg(args, "--tag"), Program.Arg(args, "--flowseal-tag"));
                    ClearError(baseDir);
                    return 0;
                }

                string requested = Program.Arg(args, "--start");
                if (Array.IndexOf(args, "--run-strategy") >= 0 && Array.IndexOf(args, "--guard-switch") >= 0)
                {
                    string root = Find(baseDir);
                    if (root == null && IsZapret2Strategy(requested)) root = PrepareListRoot(baseDir);
                    int result = StartGuarded(root, requested, baseDir);
                    ClearError(baseDir);
                    return result;
                }
                if (Array.IndexOf(args, "--run-strategy") >= 0 && IsZapret2Strategy(requested))
                {
                    StartHidden(Find(baseDir) ?? PrepareListRoot(baseDir), requested, baseDir);
                    ClearError(baseDir);
                    return 0;
                }

                bool saveLists = Array.IndexOf(args, "--save-lists") >= 0;
                string dest = saveLists || Array.IndexOf(args, "--run-strategy") >= 0 ? Find(baseDir) : null;
                if (saveLists)
                {
                    if (dest == null) throw new InvalidOperationException("zapret ещё не подготовлен");
                    ListTools.ApplyPending(dest, Program.Arg(args, "--pending"));
                }
                if (dest != null) { }
                else if (Array.IndexOf(args, "--update-runtime") >= 0)
                {
                    LockBase(baseDir);
                    string from = Program.Arg(args, "--from");
                    if (!Zapret.IsRoot(from)) throw new InvalidOperationException("Текущая папка zapret не найдена");
                    var info = new UpdateInfo { Tag = Program.Arg(args, "--tag"), ZipUrl = Program.Arg(args, "--url"), Sha256 = Program.Arg(args, "--sha") };
                    dest = Updater.Install(info, from, baseDir).GetAwaiter().GetResult();
                }
                else
                {
                    LockBase(baseDir);
                    dest = InstallBundled(baseDir);
                }

                string start = Program.Arg(args, "--start");
                bool removedByLegacyUpdate = Array.IndexOf(args, "--update-runtime") >= 0
                    && !string.IsNullOrEmpty(start) && !Zapret.LoadStrategies(dest).Any(s => s.MatchesName(start));
                if (!string.IsNullOrEmpty(start) && !removedByLegacyUpdate)
                    StartHidden(dest, start, baseDir);
                ClearError(baseDir);
                return 0;
            }
            catch (Exception ex)
            {
                try { File.WriteAllText(Path.Combine(baseDir, "last-error.txt"), ex.Message, Encoding.UTF8); } catch { }
                return 2;
            }
        }

        internal static string PickFile(string baseDir, string name, bool zapret2)
        {
            return Path.Combine(baseDir, name + (zapret2 ? "-zapret2-" + Zapret2Version(baseDir) + "-" + FlowsealVersion(baseDir)
                : "-zapret1-" + Zapret.ReadVersion(Find(baseDir))) + ".txt");
        }

        private static bool IsZapret2Strategy(string name)
        {
            return name != null && name.StartsWith("zapret2 (", StringComparison.Ordinal);
        }
        public static string PickProgressPath { get { return Path.Combine(DefaultBase, "autopick-progress.txt"); } }

        public static string ReadActive(int pid, string baseDir = null)
        {
            try
            {
                string[] p = File.ReadAllText(Path.Combine(baseDir ?? DefaultBase, "active.txt"), Encoding.UTF8).Trim().Split(new[] { '|' }, 2);
                return p.Length == 2 && p[0] == pid.ToString() ? p[1] : "";
            }
            catch { return ""; }
        }

        private static void KillWinws()
        {
            foreach (Process p in Process.GetProcessesByName("winws").Concat(Process.GetProcessesByName("winws2")))
            {
                using (p)
                {
                    string name = p.ProcessName;
                    try
                    {
                        if (p.HasExited) continue;
                        p.Kill();
                    }
                    catch (InvalidOperationException)
                    {
                        if (!p.HasExited) throw;
                    }
                    if (!p.WaitForExit(3000))
                        throw new InvalidOperationException("Не удалось остановить " + name);
                }
            }
            System.Threading.Thread.Sleep(400);
        }

        private static bool runtimePrepared;

        // The same preparation the .bat files do through service.bat, without a console.
        private static void PrepareRuntime(string root)
        {
            if (runtimePrepared) return;
            runtimePrepared = true;
            string lists = Path.Combine(root, "lists");
            var defaults = new Dictionary<string, string>
            {
                { "ipset-exclude-user.txt", "203.0.113.113/32\r\n" },
                { "list-general-user.txt", "# Never leave this file empty\r\ndomain.example.abc\r\n" },
                { "list-exclude-user.txt", "domain.example.abc\r\n" }
            };
            foreach (KeyValuePair<string, string> d in defaults)
            {
                string file = Path.Combine(lists, d.Key);
                if (!File.Exists(file)) File.WriteAllText(file, d.Value, Encoding.ASCII);
            }
            try
            {
                var psi = new ProcessStartInfo("netsh.exe", "interface tcp set global timestamps=enabled") { UseShellExecute = false, CreateNoWindow = true };
                using (Process p = Process.Start(psi)) p.WaitForExit(5000);
            }
            catch { }
        }

        /// <summary>Starts winws with no console window. Must run elevated.</summary>
        internal const int StrategyRestored = 32;

        private static int StartGuarded(string root, string next, string baseDir)
        {
            var previous = Zapret.ReadProcess();
            var network = Net.BestInterface("1.1.1.1");
            bool canRestore = previous.Running && !previous.IsService && !string.IsNullOrEmpty(previous.Strategy) &&
                !string.Equals(next, previous.Strategy, StringComparison.OrdinalIgnoreCase);
            bool wasOnline = canRestore && network != null && !Net.IsVpn(network) && CheckSwitchConnectivity();
            if (canRestore && Zapret.ReadProcess().Pid != previous.Pid)
                throw new InvalidOperationException("Активная стратегия изменилась. Повторите выбор.");
            try { StartHidden(root, next, baseDir); }
            catch
            {
                if (!canRestore || Zapret.ReadProcess().Pid == previous.Pid) throw;
                StartHidden(root, previous.Strategy, baseDir);
                return StrategyRestored;
            }
            if (!wasOnline || CheckSwitchConnectivity()) return 0;
            System.Threading.Thread.Sleep(1200);
            if (CheckSwitchConnectivity()) return 0;
            var after = Net.BestInterface("1.1.1.1");
            if (after == null || after.Id != network.Id) return 0;
            var current = Zapret.ReadProcess();
            if (current.IsService || (current.Running && !string.Equals(current.Strategy, next, StringComparison.OrdinalIgnoreCase))) return 0;
            StartHidden(root, previous.Strategy, baseDir, replace: current);
            return StrategyRestored;
        }

        private static bool CheckSwitchConnectivity()
        {
            var probes = new[] { "one.one.one.one", "www.google.com" }.Select(host => Task.Run(() =>
                Net.ProbeAt(host, true, 3500, false, null, detectBlockPage: true).HttpStatus > 0)).ToArray();
            Task.WaitAll(probes);
            return probes.Any(probe => probe.Result);
        }

        public static void StartHidden(string root, string strategy, string baseDir, string zapret2Runtime = null, ProcessState replace = null)
        {
            if (string.IsNullOrEmpty(strategy) || strategy.IndexOfAny(new[] { '\\', '/', ':', '"', '&', '|', '<', '>', '^', '%' }) >= 0)
                throw new InvalidOperationException("Недопустимое имя стратегии");
            bool zapret2 = IsZapret2Strategy(strategy);
            string bin, args;
            string executable = zapret2 ? "winws2.exe" : "winws.exe";
            if (zapret2)
            {
                bin = zapret2Runtime ?? PrepareZapret2(baseDir);
                var preset = Zapret2Strategies(bin).SingleOrDefault(s => s.Name == strategy);
                if (preset == null) throw new InvalidOperationException("Стратегия zapret2 не найдена");
                args = BuildZapret2Args(root, bin, preset);
            }
            else
            {
                if (!Zapret.IsRoot(root)) throw new InvalidOperationException("zapret ещё не подготовлен");
                args = Zapret.BuildArgs(root, Path.Combine(root, strategy + ".bat"));
                PrepareRuntime(root);
                bin = Path.Combine(root, "bin");
            }
            if (Zapret.ReadProcess().IsService)
                throw new InvalidOperationException("Остановите службу zapret перед запуском движка");
            if (replace == null) KillWinws();
            else if (replace.Running) StopRuntimeProcess(replace);
            var psi = new ProcessStartInfo(Path.Combine(bin, executable), args)
            {
                UseShellExecute = false,
                CreateNoWindow = true,
                WorkingDirectory = bin
            };
            using (Process p = Process.Start(psi))
            {
                if (p.WaitForExit(1500)) throw new InvalidOperationException(executable + " завершился с кодом " + p.ExitCode);
                try { File.WriteAllText(Path.Combine(baseDir, "active.txt"), p.Id + "|" + strategy, Encoding.UTF8); }
                catch
                {
                    if (!p.HasExited) { p.Kill(); p.WaitForExit(3000); }
                    throw;
                }
            }
        }

        private static void StopRuntimeProcess(ProcessState expected)
        {
            Process process;
            try { process = Process.GetProcessById(expected.Pid); }
            catch (ArgumentException) { return; }
            using (process)
            {
                if (process.HasExited) return;
                if (!string.Equals(process.MainModule.FileName, expected.ExePath, StringComparison.OrdinalIgnoreCase)
                    || Math.Abs((process.StartTime - expected.Started).TotalSeconds) > 1)
                    throw new InvalidOperationException("Процесс zapret сменился во время обновления");
                process.Kill();
                if (!process.WaitForExit(3000))
                    throw new InvalidOperationException("Не удалось остановить текущий winws2");
            }
        }

        internal static string ReadZapret2Args(string root, StrategyInfo strategy)
        {
            string runtime = FindZapret2(DefaultBase);
            if (runtime != null && File.Exists(Path.Combine(runtime, strategy.Path)))
                return BuildZapret2Args(root, runtime, strategy);

            using (Stream stream = Assembly.GetExecutingAssembly().GetManifestResourceStream(Zapret2Payload))
            using (var zip = new ZipArchive(stream, ZipArchiveMode.Read))
            {
                var entry = zip.GetEntry(strategy.Path.Replace('\\', '/'));
                if (entry == null) throw new InvalidDataException("Стратегия zapret2 не найдена");
                using (var reader = new StreamReader(entry.Open()))
                    return reader.ReadToEnd();
            }
        }

        internal static string BuildZapret2Args(string root, string bin, StrategyInfo strategy)
        {
            string args = File.ReadAllText(Path.Combine(bin, strategy.Path)).Trim();
            if (string.IsNullOrEmpty(root)) return args;
            Func<ListTools.Kind, string, string> option = (kind, flag) =>
            {
                string path = Path.Combine(root, "lists", kind.File);
                return File.Exists(path) && new FileInfo(path).Length > 0 ? " " + flag + "=\"" + path + "\"" : "";
            };

            if (strategy.Name != Zapret2WireGuard)
            {
                string hostlist = strategy.Name.StartsWith("zapret2 (Flowseal ", StringComparison.Ordinal)
                    ? " --hostlist=\"flowseal\\lists\\list-general.txt\""
                    : " --hostlist=\"files\\list-youtube.txt\"";
                string domains = option(ListTools.General, "--hostlist") + option(ListTools.TachyonDomains, "--hostlist")
                    + option(ListTools.WidgetServices, "--hostlist");
                string subnets = option(ListTools.TachyonSubnets, "--ipset");
                string[] profiles = args.Split(new[] { " --new " }, StringSplitOptions.None);
                for (int i = 1; i < profiles.Length; i++)
                {
                    string profile = profiles[i];
                    if (!profile.Contains(hostlist)) continue;
                    profiles[i] = profile.Replace(hostlist, hostlist + domains);
                    if (subnets.Length > 0) profiles[i] += " --new " + profile.Replace(hostlist, subnets);
                }
                args = string.Join(" --new ", profiles);
            }

            string exclude = option(ListTools.Exclude, "--hostlist-exclude") + option(ListTools.IpExclude, "--ipset-exclude");
            if (exclude.Length > 0)
                args = args.Replace(" --new ", exclude + " --new ") + exclude;
            return Zapret.AddDirectExclusions(root, args);
        }

        private static string[] PickTargets(string input)
        {
            if (string.IsNullOrWhiteSpace(input)) return new string[0];
            var values = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (string item in Regex.Split(input, @"[\s,;]+").Where(item => item.Length > 0))
            {
                string host, error;
                if (!ListTools.Normalize(ListTools.General, item, out host, out error))
                    throw new InvalidOperationException("Укажите корректные домены");
                values.Add(host);
                if (values.Count > 8) throw new InvalidOperationException("До восьми доменов за запуск");
            }
            return values.ToArray();
        }

        internal static string NormalizePickTargets(string input)
        {
            return string.Join(",", PickTargets(input));
        }

        private static bool PickNetworkChanged()
        {
            return Net.IsVpn(Net.BestInterface("162.159.135.232")) ||
                WarpTunnel.Status() == ServiceControllerStatus.Running;
        }

        private const int FinalistDownloadBytes = 64 * 1024;
        private static StrategyInfo PickMeasure(string name, string[] hosts, int discord, int youtube, int timeout,
            bool strict, List<string> report, bool confirmDownload = false)
        {
            var result = new StrategyInfo { Name = name, DiscordTotal = discord, YoutubeTotal = youtube,
                OtherTotal = hosts.Length - discord - youtube };
            int thumbnail = Array.IndexOf(hosts, "i.ytimg.com");
            int downloadTarget = confirmDownload ? (thumbnail >= 0 ? thumbnail : Array.IndexOf(hosts, "www.youtube.com")) : -1;
            var tasks = hosts.Select((host, index) => Task.Run(() => index == downloadTarget
                ? Net.ProbeAt(host, true, Math.Max(6000, timeout), true, null,
                    thumbnail >= 0 ? "/vi/aqz-KE-bpKQ/maxresdefault.jpg" : "/", downloadBytes: FinalistDownloadBytes, jpeg: thumbnail >= 0)
                : Net.ProbeAt(host, true, timeout, strict, null, detectBlockPage: true))).ToArray();
            Task.WaitAll(tasks);
            var latency = new List<int>();
            for (int i = 0; i < tasks.Length; i++)
            {
                ProbeResult probe = tasks[i].Result;
                if (probe.Route == "VPN" || probe.Route == "WARP")
                    throw new InvalidOperationException("Маршрут проверки сменился на VPN");
                report.Add(name + " | " + hosts[i] + " | " + (probe.Ok ? "OK " + (probe.TcpMs + probe.TlsMs) + " ms" : probe.Error));
                if (i == downloadTarget)
                {
                    result.DownloadBytes = probe.DownloadBytes;
                    report.Add(name + " | загрузка YouTube | " + probe.DownloadBytes + "/" + FinalistDownloadBytes + " Б");
                }
                if (!probe.Ok) continue;
                result.ReachableHosts |= 1 << i;
                latency.Add(probe.TcpMs + probe.TlsMs);
                if (i < discord) result.DiscordOk++;
                else if (i < discord + youtube) result.YoutubeOk++;
                else result.OtherOk++;
            }
            result.LatencyMs = latency.Count > 0 ? (int)latency.Average() : int.MaxValue;
            return result;
        }

        internal static string AutoConfigDpiReport { get { return Path.Combine(DefaultBase, "auto-config-dpi.txt"); } }

        private static int AutoConfigureDpi(string baseDir, string pending, string cancelFile, int timeout,
            bool listsOnly, bool strategiesOnly)
        {
            LockBase(baseDir);
            string root = Find(baseDir) ?? PrepareListRoot(baseDir);
            string reportPath = Path.Combine(baseDir, "auto-config-dpi.txt");
            var report = new List<string> { "" };
            File.WriteAllText(reportPath, "", Encoding.UTF8);
            try
            {
                if (PickNetworkChanged() || Zapret.ReadProcess().IsService)
                    throw new InvalidOperationException("Перед настройкой отключите VPN, WARP и внешнюю службу zapret");
                if (File.Exists(cancelFile)) return 0;
                if (!strategiesOnly)
                {
                    ListTools.ApplyPending(root, pending);
                    report.Add("Списки применены");
                }
                if (listsOnly)
                {
                    var active = Zapret.ReadProcess();
                    if (active.Running && !string.IsNullOrEmpty(active.Strategy))
                        StartHidden(root, active.Strategy, baseDir);
                    return 0;
                }
                StrategyInfo first = null, second = null;
                AutoPick(baseDir, cancelFile, timeout, "", false, false, value => first = value);
                if (File.Exists(cancelFile)) return 0;
                AutoPick(baseDir, cancelFile, timeout, "", true, false, value => second = value);
                if (File.Exists(cancelFile)) return 0;
                foreach (var candidate in new[] { first, second })
                    if (candidate != null) report.Add(string.Join("|", IsZapret2Strategy(candidate.Name) ? "zapret2" : "zapret1",
                        candidate.Name, candidate.Score, candidate.LatencyMs,
                        "загрузка YouTube " + candidate.DownloadBytes + "/" + FinalistDownloadBytes + " Б"));
                var winner = new[] { first, second }.Where(item => item != null)
                    .OrderByDescending(item => item.Score).ThenByDescending(item => item.DownloadBytes >= FinalistDownloadBytes)
                    .ThenBy(item => item.LatencyMs).FirstOrDefault();
                if (winner == null)
                {
                    report.Add("Улучшение относительно прямого подключения не подтверждено");
                    return 0;
                }
                var previous = Zapret.ReadProcess();
                try { StartHidden(root, winner.Name, baseDir); }
                catch
                {
                    if (previous.Running && !string.IsNullOrEmpty(previous.Strategy))
                        StartHidden(root, previous.Strategy, baseDir);
                    throw;
                }
                report[0] = winner.Name;
                return 0;
            }
            finally { File.WriteAllLines(reportPath, report, Encoding.UTF8); }
        }

        private static int AutoPick(string baseDir, string cancelFile, int timeout, string customTargets, bool zapret2,
            bool applyWinner = true, Action<StrategyInfo> onWinner = null)
        {
            string root = Find(baseDir);
            if (zapret2 && root == null) root = PrepareListRoot(baseDir);
            if (root == null) throw new InvalidOperationException("zapret ещё не подготовлен");
            var custom = PickTargets(customTargets);
            bool strict = custom.Length > 0;
            string[] hosts = strict ? custom : new[] { "discord.com", "gateway.discord.gg", "cdn.discordapp.com",
                "updates.discord.com", "www.youtube.com", "i.ytimg.com", "redirector.googlevideo.com" };
            int discord = strict ? 0 : 4, youtube = strict ? 0 : 3;
            var all = Zapret.LoadStrategies(root, zapret2)
                .Where(s => s.Name != Zapret2WireGuard).ToList();
            if (all.Count == 0) throw new InvalidOperationException("Стратегии winws не найдены");
            if (PickNetworkChanged()) throw new InvalidOperationException("Отключите VPN и WARP");
            ProcessState before = Zapret.ReadProcess();
            if (before.IsService || (before.Running && string.IsNullOrEmpty(before.Strategy)))
                throw new InvalidOperationException("Не удалось определить текущую стратегию для восстановления");
            string target = before.Running ? before.Strategy : "";
            if (zapret2) PrepareZapret2(baseDir);
            string winner = "";
            string prefix = Path.GetFileName(cancelFile) + "|";
            string progress = Path.Combine(baseDir, "autopick-progress.txt");
            string scoresPath = PickFile(baseDir, "autopick", zapret2);
            string winnerPath = PickFile(baseDir, "autopick-winner", zapret2);
            var chart = new Dictionary<string, StrategyInfo>();
            var report = new List<string> { (zapret2 ? "zapret2" : "zapret1") + " · " + DateTimeOffset.Now.ToString("yyyy-MM-dd HH:mm zzz") };
            Func<bool> cancelled = () => !string.IsNullOrEmpty(cancelFile) && File.Exists(cancelFile);
            Func<string> route = () =>
            {
                var adapter = Net.BestInterface("1.1.1.1");
                if (adapter == null) return "";
                var ip = adapter.GetIPProperties();
                return adapter.Id + "|" + string.Join(",", ip.GatewayAddresses.Select(item => item.Address.ToString())) +
                    "|" + string.Join(",", ip.UnicastAddresses.Where(item => item.Address.AddressFamily ==
                        AddressFamily.InterNetwork).Select(item => item.Address.ToString()));
            };
            string initialRoute = route();
            Action verifyNetwork = () =>
            {
                if (PickNetworkChanged() || initialRoute.Length == 0 || route() != initialRoute)
                    throw new InvalidOperationException("Сеть или маршрут изменились во время автоподбора");
            };
            Action publish = () =>
            {
                string temp = scoresPath + ".new";
                File.WriteAllLines(temp, chart.Values.Select(r => string.Join("|", r.Name, r.DiscordOk, r.DiscordTotal,
                    r.YoutubeOk, r.YoutubeTotal, r.OtherOk, r.OtherTotal, r.LatencyMs == int.MaxValue ? 0 : r.LatencyMs)), new UTF8Encoding(false));
                if (File.Exists(scoresPath)) File.Replace(temp, scoresPath, null);
                else File.Move(temp, scoresPath);
            };
            try
            {
                if (cancelled()) return 0;
                File.WriteAllText(winnerPath, "", Encoding.UTF8);
                publish();
                File.WriteAllText(progress, prefix + "baseline||", Encoding.UTF8);
                verifyNetwork();
                KillWinws();
                var baseline = PickMeasure("baseline", hosts, discord, youtube, timeout, strict, report, confirmDownload: true);
                verifyNetwork();
                for (int i = 0; i < all.Count && !cancelled(); i++)
                {
                    verifyNetwork();
                    var strategy = all[i];
                    File.WriteAllText(progress, prefix + (i + 1) + "|" + all.Count + "|" + strategy.ShortName, Encoding.UTF8);
                    try { StartHidden(root, strategy.Name, baseDir); }
                    catch { report.Add(strategy.Name + " | winws не запустился"); continue; }
                    chart[strategy.Name] = PickMeasure(strategy.Name, hosts, discord, youtube, timeout, strict, report);
                    verifyNetwork();
                    publish();
                }
                int needed = strict ? hosts.Length : Math.Max(1, baseline.Score + 1);
                Func<StrategyInfo, bool> qualifies = r =>
                    r.Score >= needed && (r.ReachableHosts & baseline.ReachableHosts) == baseline.ReachableHosts;
                var top = chart.Values.Where(qualifies).OrderByDescending(r => r.Score)
                    .ThenBy(r => r.LatencyMs).Take(3).ToArray();
                var confirmed = new List<StrategyInfo>();
                foreach (var candidate in top)
                {
                    if (cancelled()) break;
                    verifyNetwork();
                    File.WriteAllText(progress, prefix + "repeat||" + candidate.ShortName, Encoding.UTF8);
                    try { StartHidden(root, candidate.Name, baseDir); }
                    catch { report.Add(candidate.Name + " | повторный запуск не удался"); continue; }
                    var repeated = PickMeasure(candidate.Name + " [repeat]", hosts, discord, youtube, timeout, strict, report, confirmDownload: true);
                    verifyNetwork();
                    if (!qualifies(repeated)) continue;
                    repeated.Name = candidate.Name;
                    confirmed.Add(repeated);
                }
                if (!cancelled())
                {
                    var best = confirmed.OrderByDescending(r => r.Score).ThenByDescending(r => r.DownloadBytes >= FinalistDownloadBytes)
                        .ThenBy(r => r.LatencyMs).FirstOrDefault();
                    if (best != null)
                    {
                        winner = best.Name;
                        if (onWinner != null) onWinner(best);
                        chart[winner] = best;
                        publish();
                    }
                }
            }
            finally
            {
                try
                {
                    File.WriteAllText(progress, prefix + "finish||", Encoding.UTF8);
                    string selected = applyWinner && winner.Length > 0 ? winner : target;
                    if (selected.Length > 0)
                    {
                        try { StartHidden(root, selected, baseDir); }
                        catch
                        {
                            if (applyWinner && winner.Length > 0 && target.Length > 0 && target != selected) StartHidden(root, target, baseDir);
                            throw;
                        }
                    }
                    else KillWinws();
                    File.WriteAllText(winnerPath, winner, Encoding.UTF8);
                }
                finally
                {
                    report.Add(cancelled() ? "Подбор отменён" : winner.Length > 0 ? "Лучший профиль: " + winner : "Улучшение не подтверждено");
                    File.WriteAllLines(PickFile(baseDir, "autopick-detail", zapret2), report, Encoding.UTF8);
                    try { File.Delete(progress); } catch { }
                }
            }
            ClearError(baseDir);
            return 0;
        }

        private static void ClearError(string baseDir)
        {
            try { File.Delete(Path.Combine(baseDir, "last-error.txt")); } catch { }
        }

        public static string ReadLastError()
        {
            try { return File.ReadAllText(Path.Combine(DefaultBase, "last-error.txt"), Encoding.UTF8); }
            catch { return "неизвестная ошибка"; }
        }
    }

    internal static class GitHubReleaseFeed
    {
        internal static bool RateLimited(WebException error)
        {
            var response = error.Response as HttpWebResponse;
            return response != null && ((int)response.StatusCode == 429 ||
                (response.StatusCode == HttpStatusCode.Forbidden &&
                    (response.Headers["X-RateLimit-Remaining"] == "0" || response.Headers["Retry-After"] != null)));
        }

        internal static async Task<UpdateInfo> Check(string repository, string localVersion, int? major = null)
        {
            string releaseRoot = "https://github.com/" + repository + "/releases";
            string atom;
            using (var client = new WebClient { Encoding = Encoding.UTF8 })
            {
                client.Headers[HttpRequestHeader.UserAgent] = "GoyDPI";
                using (var timer = new System.Threading.Timer(_ => client.CancelAsync(), null, 12000, System.Threading.Timeout.Infinite))
                    atom = await client.DownloadStringTaskAsync(releaseRoot + ".atom").ConfigureAwait(false);
            }
            return Parse(atom, releaseRoot, localVersion, major);
        }

        internal static UpdateInfo Parse(string atom, string releaseRoot, string localVersion, int? major)
        {
            var document = new XmlDocument { XmlResolver = null };
            using (var input = new StringReader(atom))
            using (var reader = XmlReader.Create(input, new XmlReaderSettings
                { DtdProcessing = DtdProcessing.Prohibit, MaxCharactersInDocument = 2 * 1024 * 1024 }))
                document.Load(reader);

            var ns = new XmlNamespaceManager(document.NameTable);
            ns.AddNamespace("atom", "http://www.w3.org/2005/Atom");
            string heading = releaseRoot + "/tag/";
            var matches = document.SelectNodes("/atom:feed/atom:entry/atom:link[@href]", ns).OfType<XmlElement>()
                .Select(link => link.GetAttribute("href"))
                .Where(href => href.StartsWith(heading, StringComparison.OrdinalIgnoreCase))
                .Select(href => href.Substring(heading.Length))
                .Where(tag => Regex.IsMatch(tag, @"\Av?[0-9]+(?:\.[0-9]+){1,3}\z"))
                .Select(tag => new { Tag = tag, Number = new Version(tag.TrimStart('v')) })
                .Where(item => !major.HasValue || item.Number.Major == major)
                .OrderByDescending(item => item.Number).FirstOrDefault();
            if (matches == null) throw new InvalidDataException("В ленте GitHub нет подходящего выпуска");
            Version local;
            return new UpdateInfo { Tag = matches.Tag, PageUrl = heading + matches.Tag, FeedOnly = true,
                IsNewer = !Version.TryParse(localVersion, out local) || matches.Number > local };
        }
    }

    public static class Updater
    {
        private const string Repo = "Flowseal/zapret-discord-youtube";
        private const string Zapret2Repo = "bol-van/zapret2";
        private const string UserAgent = "GoyDPI";

        internal static async Task<UpdateInfo> CheckReleaseFeeds(string localVersion, string localFlowseal, bool zapret2)
        {
            if (!zapret2) return await GitHubReleaseFeed.Check(Repo, localVersion, 1).ConfigureAwait(false);
            var engine = GitHubReleaseFeed.Check(Zapret2Repo, localVersion);
            var strategies = GitHubReleaseFeed.Check(Repo, localFlowseal, 2);
            await Task.WhenAll(engine, strategies).ConfigureAwait(false);
            var found = engine.Result;
            found.Flowseal = strategies.Result;
            if (!found.IsNewer && found.Flowseal.IsNewer) found.PageUrl = found.Flowseal.PageUrl;
            found.IsNewer |= found.Flowseal.IsNewer;
            return found;
        }

        private static WebClient NewClient()
        {
            ServicePointManager.SecurityProtocol |= (SecurityProtocolType)3072;
            var w = new WebClient { Encoding = Encoding.UTF8 };
            w.Headers[HttpRequestHeader.UserAgent] = UserAgent;
            return w;
        }

        public static async Task<UpdateInfo> Check(string localVersion, bool zapret2 = false)
        {
            string json;
            using (WebClient w = NewClient())
            {
                w.Headers[HttpRequestHeader.Accept] = "application/vnd.github+json";
                json = await w.DownloadStringTaskAsync("https://api.github.com/repos/" + (zapret2 ? Zapret2Repo : Repo) + (zapret2 ? "/releases/latest" : "/releases?per_page=100"));
            }
            var serializer = new JavaScriptSerializer { MaxJsonLength = int.MaxValue };
            var root = zapret2 ? serializer.Deserialize<Dictionary<string, object>>(json)
                : serializer.Deserialize<Dictionary<string, object>[]>(json)
                    .Where(release => !Convert.ToBoolean(release["draft"]) && !Convert.ToBoolean(release["prerelease"]))
                    .Where(release => IsZapret1Tag(Convert.ToString(release["tag_name"])))
                    .OrderByDescending(release => new Version(Convert.ToString(release["tag_name"]).TrimStart('v', 'V')))
                    .FirstOrDefault();
            if (root == null) throw new InvalidOperationException("Стабильный выпуск zapret1 не найден");
            var info = new UpdateInfo { Tag = Convert.ToString(root["tag_name"]), PageUrl = Convert.ToString(root["html_url"]) };
            var assets = root["assets"] as System.Collections.ArrayList;
            if (assets != null)
                foreach (Dictionary<string, object> a in assets)
                {
                    string name = Convert.ToString(a["name"]);
                    if (zapret2 ? name != "zapret2-" + info.Tag + ".zip"
                        : !name.Equals("zapret-discord-youtube-" + info.Tag + ".zip", StringComparison.OrdinalIgnoreCase)) continue;
                    info.ZipUrl = Convert.ToString(a["browser_download_url"]);
                    info.Size = Convert.ToInt64(a["size"]);
                    object digest;
                    if (a.TryGetValue("digest", out digest) && digest != null)
                    {
                        string d = Convert.ToString(digest);
                        if (d.StartsWith("sha256:")) info.Sha256 = d.Substring(7).ToLowerInvariant();
                    }
                    break;
                }
            Version remote, local;
            info.IsNewer = Version.TryParse(info.Tag.TrimStart('v', 'V'), out remote)
                && (!Version.TryParse(localVersion, out local) || remote > local);
            return info;
        }

        private static bool IsZapret1Tag(string tag)
        {
            Version version;
            return Version.TryParse((tag ?? "").TrimStart('v', 'V'), out version) && version.Major == 1;
        }

        internal static async Task InstallZapret2Files(UpdateInfo info, string staging)
        {
            string expectedUrl = "https://github.com/" + Zapret2Repo + "/releases/download/" + info.Tag
                + "/zapret2-" + info.Tag + ".zip";
            if (!Regex.IsMatch(info.Tag ?? "", @"\Av[0-9]+(?:\.[0-9]+){1,3}\z") || info.ZipUrl != expectedUrl
                || !Regex.IsMatch(info.Sha256 ?? "", @"\A[0-9a-f]{64}\z") || info.Size <= 0 || info.Size > 100 * 1024 * 1024)
                throw new InvalidOperationException("GitHub не предоставил ожидаемый архив zapret2 с SHA-256");
            string download = Path.Combine(staging, "update.zip");
            try
            {
                using (WebClient client = NewClient())
                    await client.DownloadFileTaskAsync(info.ZipUrl, download).ConfigureAwait(false);
                using (var sha = SHA256.Create())
                using (var file = File.OpenRead(download))
                {
                    string actual = BitConverter.ToString(sha.ComputeHash(file)).Replace("-", "").ToLowerInvariant();
                    if (actual != info.Sha256 || file.Length != info.Size)
                        throw new InvalidOperationException("Размер или SHA-256 архива zapret2 не совпали");
                }
                string prefix = "zapret2-" + info.Tag + "/";
                using (var zip = ZipFile.OpenRead(download))
                {
                    foreach (string binary in new[] { "winws2.exe", "cygwin1.dll", "WinDivert.dll", "WinDivert64.sys" })
                        ExtractZapret2File(zip, prefix + "binaries/windows-x86_64/" + binary, Path.Combine(staging, binary));
                    foreach (string lua in Directory.GetFiles(Path.Combine(staging, "lua"), "*.lua"))
                        ExtractZapret2File(zip, prefix + "lua/" + Path.GetFileName(lua), lua);
                    foreach (string filter in Directory.GetFiles(Path.Combine(staging, "windivert.filter"), "*.txt")
                        .Where(f => Path.GetFileName(f).StartsWith("windivert_part.", StringComparison.Ordinal)))
                        ExtractZapret2File(zip, prefix + "init.d/windivert.filter.examples/" + Path.GetFileName(filter), filter);
                    ExtractZapret2File(zip, prefix + "files/fake/quic_initial_www_google_com.bin",
                        Path.Combine(staging, "files", "quic_initial_www_google_com.bin"));
                }
            }
            finally
            {
                if (File.Exists(download)) File.Delete(download);
            }
        }

        internal static async Task<UpdateInfo> CheckZapret2(string localVersion, string localFlowseal)
        {
            UpdateInfo engine = await Check(localVersion, true).ConfigureAwait(false);
            string json;
            using (var client = NewClient())
                json = await client.DownloadStringTaskAsync("https://api.github.com/repos/" + Repo + "/releases/latest").ConfigureAwait(false);
            var release = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(json);
            string tag = Convert.ToString(release["tag_name"]);
            Version flows, installed;
            if (!Version.TryParse(tag, out flows) || flows.Major != 2)
                throw new InvalidDataException("Стабильный выпуск стратегий Flowseal для zapret2 не найден");

            string package = "zapret-discord-youtube-" + tag;
            string url = "https://github.com/" + Repo + "/releases/download/" + tag + "/" + package + ".zip";
            var asset = (release["assets"] as System.Collections.ArrayList ?? new System.Collections.ArrayList())
                .Cast<Dictionary<string, object>>().SingleOrDefault(item =>
                    string.Equals(Convert.ToString(item["browser_download_url"]), url, StringComparison.OrdinalIgnoreCase));
            object digest;
            if (asset == null || !asset.TryGetValue("digest", out digest) ||
                !Regex.IsMatch(Convert.ToString(digest), @"\Asha256:[0-9a-f]{64}\z"))
                throw new InvalidOperationException("Нет проверяемого архива стратегий Flowseal");
            long size = Convert.ToInt64(asset["size"]);
            if (size <= 0 || size > 25 * 1024 * 1024) throw new InvalidDataException("Недопустимый размер архива Flowseal");

            engine.Flowseal = new UpdateInfo { Tag = tag, ZipUrl = url, Size = size,
                Sha256 = Convert.ToString(digest).Substring(7) };
            Version remoteEngine, localEngine;
            if (Version.TryParse(engine.Tag.TrimStart('v', 'V'), out remoteEngine) &&
                Version.TryParse(localVersion, out localEngine) && remoteEngine == localEngine &&
                (!Version.TryParse(localFlowseal, out installed) || flows > installed))
                engine.IsNewer = true;
            return engine;
        }

        internal static async Task InstallFlowsealStrategies(UpdateInfo release, string staging)
        {
            string package = "zapret-discord-youtube-" + release.Tag;
            string archive = Path.Combine(staging, "flowseal-update.zip");
            try
            {
                using (var client = NewClient())
                    await client.DownloadFileTaskAsync(release.ZipUrl, archive).ConfigureAwait(false);
                using (var file = File.OpenRead(archive))
                using (var sha = SHA256.Create())
                {
                    string actual = BitConverter.ToString(sha.ComputeHash(file)).Replace("-", "").ToLowerInvariant();
                    if (file.Length != release.Size || actual != release.Sha256)
                        throw new InvalidDataException("Не совпала контрольная сумма архива Flowseal");
                }
                using (var zip = ZipFile.OpenRead(archive))
                    ImportFlowsealStrategies(zip, package + "/", staging);
                File.WriteAllText(Path.Combine(staging, "flowseal-version.txt"), release.Tag, Encoding.ASCII);
            }
            finally
            {
                if (File.Exists(archive)) File.Delete(archive);
            }
        }

        internal static void ImportFlowsealStrategies(ZipArchive zip, string prefix, string staging)
        {
            string data = Path.Combine(staging, "flowseal");
            foreach (string folder in new[] { "lua", "lists" })
                Directory.CreateDirectory(Path.Combine(data, folder));

            foreach (var entry in zip.Entries)
            {
                if (!entry.FullName.StartsWith(prefix, StringComparison.Ordinal) || entry.Name.Length == 0) continue;
                string relative = entry.FullName.Substring(prefix.Length);
                if (Regex.IsMatch(relative, @"\Abin/[a-zA-Z0-9_]+\.bin\z"))
                    ExtractZapret2File(zip, entry.FullName, Path.Combine(staging, entry.Name));
                else if (Regex.IsMatch(relative, @"\A(?:lua/[a-zA-Z0-9_-]+\.lua|lists/[a-zA-Z0-9_-]+\.txt)\z"))
                    ExtractZapret2File(zip, entry.FullName, Path.Combine(data, relative.Replace('/', '\\')));
            }

            var defaults = new Dictionary<string, string>
            {
                { "ipset-exclude-user.txt", "203.0.113.113/32" },
                { "list-general-user.txt", "domain.example.abc" },
                { "list-exclude-user.txt", "domain.example.abc" }
            };
            foreach (var item in defaults)
                File.WriteAllText(Path.Combine(data, "lists", item.Key), item.Value + Environment.NewLine, Encoding.ASCII);

            string launcherFile = Path.Combine(data, "strategy.bat");
            int count = 0;
            try
            {
                foreach (var entry in zip.Entries)
                {
                    if (!entry.FullName.StartsWith(prefix, StringComparison.Ordinal) ||
                        !Regex.IsMatch(entry.FullName.Substring(prefix.Length), @"\Ageneral(?: \([A-Za-z0-9 ]+\))?\.bat\z")) continue;
                    ExtractZapret2File(zip, entry.FullName, launcherFile);
                    string args = Zapret.TryReadLauncher(launcherFile, true);
                    if (args == null) continue;
                    args = args.Replace("%BIN%", "").Replace("%LUA%", @"flowseal\lua\")
                        .Replace("%LISTS%", @"flowseal\lists\").Replace("%GameFilterTCP%", "12")
                        .Replace("%GameFilterUDP%", "12").Replace("%YoutubeWSOptions%", "").Replace("%YoutubeWSProfile%", "");
                    if (args.IndexOfAny(new[] { '%', '^', '\r', '\n' }) >= 0) continue;
                    string name = "zapret2 (Flowseal " + Path.GetFileNameWithoutExtension(entry.Name).Substring("general".Length).Trim(' ', '(', ')') + ")";
                    if (name == "zapret2 (Flowseal )") name = "zapret2 (Flowseal general)";
                    File.WriteAllText(Path.Combine(staging, "strategies", name + ".args"), args, new UTF8Encoding(false));
                    count++;
                }
            }
            finally { if (File.Exists(launcherFile)) File.Delete(launcherFile); }
            if (count == 0) throw new InvalidDataException("В выпуске Flowseal нет совместимых стратегий zapret2");
        }

        private static void ExtractZapret2File(ZipArchive zip, string name, string destination)
        {
            ZipArchiveEntry entry = zip.GetEntry(name);
            if (entry == null || entry.Length == 0 || entry.Length > 32 * 1024 * 1024)
                throw new InvalidOperationException("В релизе отсутствует корректный файл: " + name);
            entry.ExtractToFile(destination, true);
        }

        /// <summary>Downloads the release zip, verifies SHA-256, unpacks next to the current folder and copies user lists.</summary>
        public static async Task<string> Install(UpdateInfo info, string currentRoot, string baseDir)
        {
            string expectedUrl = "https://github.com/" + Repo + "/releases/download/" + info.Tag
                + "/zapret-discord-youtube-" + info.Tag + ".zip";
            if (!IsZapret1Tag(info.Tag) || !string.Equals(info.ZipUrl, expectedUrl, StringComparison.OrdinalIgnoreCase))
                throw new InvalidOperationException("Неожиданный адрес загрузки");
            if (string.IsNullOrEmpty(info.Sha256))
                throw new InvalidOperationException("GitHub не указал контрольную сумму, установка отменена");

            string safeTag = Regex.Replace(info.Tag, @"[^0-9A-Za-z\.\-]", "");
            string dest = Bundle.TargetFor(baseDir, safeTag);
            if (Bundle.IsTrusted(dest) && Zapret.IsRoot(dest)) return dest;
            if (Directory.Exists(dest)) Directory.Delete(dest, true);

            // The download stays inside the admin-only folder, so it cannot be swapped after verification.
            string zip = Path.Combine(baseDir, "update-" + safeTag + ".zip");
            string staging = dest + ".tmp";

            try
            {
                using (WebClient w = NewClient())
                    await w.DownloadFileTaskAsync(info.ZipUrl, zip);

                await Task.Run(() =>
                {
                    string actual;
                    using (SHA256 sha = SHA256.Create())
                    using (FileStream fs = File.OpenRead(zip))
                        actual = BitConverter.ToString(sha.ComputeHash(fs)).Replace("-", "").ToLowerInvariant();
                    if (actual != info.Sha256) throw new InvalidOperationException("Контрольная сумма не совпала, файл удалён");

                    if (Directory.Exists(staging)) Directory.Delete(staging, true);
                    using (ZipArchive archive = ZipFile.OpenRead(zip)) Extract(archive, staging);
                    if (!Zapret.IsRoot(staging) || !Zapret.LoadStrategies(staging).Any())
                        throw new InvalidOperationException("В архиве нет zapret1 с совместимыми стратегиями");
                    string noUpdateFlag = Path.Combine(staging, "utils", "check_updates.enabled");
                    if (File.Exists(noUpdateFlag)) File.Delete(noUpdateFlag);

                    foreach (string name in ListTools.Kinds.Concat(ListTools.Managed).Select(kind => kind.File))
                    {
                        string from = Path.Combine(currentRoot, "lists", name);
                        if (File.Exists(from)) File.Copy(from, Path.Combine(staging, "lists", name), true);
                    }
                    Directory.Move(staging, dest);
                    Bundle.SetAdminOwner(dest);
                });
            }
            finally
            {
                try { if (File.Exists(zip)) File.Delete(zip); } catch { }
                try { if (Directory.Exists(staging)) Directory.Delete(staging, true); } catch { }
            }
            return dest;
        }

        public static void Extract(ZipArchive archive, string target, bool requireServiceMarker = true)
        {
            {
                ZipArchiveEntry marker = archive.Entries
                    .Where(e => e.Name.Equals("service.bat", StringComparison.OrdinalIgnoreCase))
                    .OrderBy(e => e.FullName.Length)
                    .FirstOrDefault();
                if (requireServiceMarker && marker == null) throw new InvalidOperationException("В архиве нет service.bat");
                string prefix = requireServiceMarker ? marker.FullName.Substring(0, marker.FullName.Length - marker.Name.Length) : "";

                string fullTarget = Path.GetFullPath(target).TrimEnd('\\') + "\\";
                foreach (ZipArchiveEntry e in archive.Entries)
                {
                    if (!e.FullName.StartsWith(prefix, StringComparison.Ordinal)) continue;
                    string rel = e.FullName.Substring(prefix.Length);
                    if (rel.Length == 0) continue;
                    string path = Path.GetFullPath(Path.Combine(fullTarget, rel.Replace('/', '\\')));
                    if (!path.StartsWith(fullTarget, StringComparison.OrdinalIgnoreCase))
                        throw new InvalidOperationException("Небезопасный путь в архиве");
                    if (e.Name.Length == 0) { Directory.CreateDirectory(path); continue; }
                    Directory.CreateDirectory(Path.GetDirectoryName(path));
                    e.ExtractToFile(path, true);
                }
            }
        }
    }
}
