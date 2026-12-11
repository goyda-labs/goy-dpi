using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.IO.Pipes;
using System.Linq;
using System.Reflection;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.AccessControl;
using System.Security.Principal;
using System.ServiceProcess;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace GoyDPI
{
    internal static partial class WarpTunnel
    {
        internal const string Name = "ZapretWidgetWARP";
        private const string ServiceName = "AmneziaWGTunnel$" + Name;
        private const string ProbeName = "ZapretWidgetWARPProbe";
        private const string ProbeAddress = "149.154.167.51";
        private const string CloudflareProbeAddress = "1.1.1.1";
        internal const int ProbeTcpBase = 1000;
        internal const int ProbeCloudflareBase = 12000;
        internal const int ProbeHttpsBase = 24000;
        private const string RegistrationUrl = "https://warp-workers.warp-api.cfd/";
        private static readonly string[] WarpGenerationMirrors =
        {
            RegistrationUrl, "https://warp-sub.warp-api.cfd/", "https://warp-vercel-chi.warp-api.cfd/",
            "https://warp-vercel-murex.warp-api.cfd/", "https://warp-netlify.warp-api.cfd/"
        };
        internal static IEnumerable<string> RegistrationHosts()
        {
            return WarpGenerationMirrors.Concat(new[] { CloudflareRegistrationUrl }).Select(url => new Uri(url).Host);
        }

        private const string CloudflareRegistrationUrl = "https://api.cloudflareclient.com/v0a737/reg";
        internal const string TelegramRoutes = "91.108.56.0/22, 91.108.4.0/22, 91.108.8.0/22, 91.108.16.0/22, 91.108.12.0/22, 149.154.160.0/20, 91.105.192.0/23, 91.108.20.0/22, 185.76.151.0/24";
        private const string ReleaseRepo = "amnezia-vpn/amneziawg-windows-client";

        internal sealed class Package
        {
            public Version Version;
            public string Url, Digest, Resource, LocalPath;
            public int Size;
        }

        internal static Package BundledPackage(string localPath = null)
        {
            return new Package
            {
                Version = new Version(3, 1, 0, 0), Size = 3641344,
                Digest = "a1b48ea8699cd347832a3691d832004574ef8ad65bcf887611ac8acb99b7de8b",
                Resource = "GoyDPI.AmneziaWG.msi", LocalPath = localPath
            };
        }

        internal static Version InstalledVersion()
        {
            if (!File.Exists(ClientPath)) return null;
            var file = FileVersionInfo.GetVersionInfo(ClientPath);
            return new Version(file.FileMajorPart, file.FileMinorPart, file.FileBuildPart, file.FilePrivatePart);
        }

        internal static Package FindPackage()
        {
            var request = (HttpWebRequest)WebRequest.Create("https://api.github.com/repos/" + ReleaseRepo + "/releases/latest");
            request.UserAgent = "GoyDPI";
            request.Timeout = request.ReadWriteTimeout = 20000;
            using (var deadline = new System.Threading.Timer(_ => request.Abort(), null, 25000, System.Threading.Timeout.Infinite))
            using (var response = request.GetResponse())
            using (var reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8))
            {
                var chars = new char[1048577];
                int count = reader.ReadBlock(chars, 0, chars.Length);
                if (count == chars.Length) throw new InvalidDataException();
                string json = new string(chars, 0, count);
                var data = (Dictionary<string, object>)new JavaScriptSerializer().DeserializeObject(json);
                string tag = (string)data["tag_name"];
                Version version;
                if (!Version.TryParse(tag.TrimStart('v'), out version)) throw new InvalidDataException();
                version = new Version(version.Major, version.Minor, Math.Max(version.Build, 0), Math.Max(version.Revision, 0));
                string name = "amneziawg-amd64-" + tag.TrimStart('v') + ".msi";
                foreach (Dictionary<string, object> item in (object[])data["assets"])
                {
                    if (!name.Equals(item["name"])) continue;
                    string url = item["browser_download_url"] as string;
                    string expected = "https://github.com/" + ReleaseRepo + "/releases/download/" + tag + "/" + name;
                    string hash = item.ContainsKey("digest") ? item["digest"] as string : null;
                    int size = Convert.ToInt32(item["size"]);
                    if (url != expected || hash == null || !Regex.IsMatch(hash, @"^sha256:[0-9a-fA-F]{64}$") ||
                        size <= 0 || size > 50 * 1024 * 1024) throw new InvalidDataException();
                    return new Package { Version = version, Url = url, Digest = hash.Substring(7), Size = size };
                }
                throw new InvalidDataException();
            }
        }

        internal static int InstallPackage(Package package)
        {
            string path = Path.Combine(Path.GetTempPath(), "AmneziaWG-" + Guid.NewGuid().ToString("N") + ".msi");
            try
            {
                using (var file = new FileStream(path, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                    CopyInstallPackage(package, file);
                using (var locked = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read))
                using (var sha = SHA256.Create())
                {
                    if (locked.Length != package.Size ||
                        !BitConverter.ToString(sha.ComputeHash(locked)).Replace("-", "").Equals(package.Digest, StringComparison.OrdinalIgnoreCase))
                        throw new InvalidDataException();
                    return Zapret.RunElevatedWait(Path.Combine(Environment.SystemDirectory, "msiexec.exe"),
                        "/i \"" + path + "\" /passive /norestart");
                }
            }
            finally { try { File.Delete(path); } catch { } }
        }

        internal static void CopyInstallPackage(Package package, Stream output)
        {
            if (package.LocalPath != null || package.Resource != null)
            {
                using (var input = package.LocalPath != null
                    ? File.OpenRead(package.LocalPath)
                    : Assembly.GetExecutingAssembly().GetManifestResourceStream(package.Resource))
                    CopyInstallPackageBytes(input, output, package.Size);
                return;
            }
            var request = (HttpWebRequest)WebRequest.Create(package.Url);
            request.UserAgent = "GoyDPI";
            request.Timeout = 30000;
            request.ReadWriteTimeout = 30000;
            using (var deadline = new System.Threading.Timer(_ => request.Abort(), null, 120000, System.Threading.Timeout.Infinite))
            using (var response = request.GetResponse())
            using (var input = response.GetResponseStream())
                CopyInstallPackageBytes(input, output, package.Size);
        }

        private static void CopyInstallPackageBytes(Stream input, Stream output, int size)
        {
            if (input == null) throw new InvalidDataException();
            var buffer = new byte[65536];
            int total = 0, count;
            while ((count = input.Read(buffer, 0, buffer.Length)) > 0)
            {
                total += count;
                if (total > size) throw new InvalidDataException();
                output.Write(buffer, 0, count);
            }
            if (total != size) throw new InvalidDataException();
        }

        internal const int MaxRoutes = 512;
        internal const int MaxRouteText = MaxRoutes * 256 + 10;
        internal const string FullIPv4 = "full-ipv4";
        private const string FullIPv4Ranges = "0.0.0.0/1, 128.0.0.0/1";

        internal static string NormalizeRoutes(string routes)
        {
            var result = new List<string>();
            foreach (string raw in Regex.Split(routes, @"[\s,;]+").Where(x => x.Length > 0))
            {
                var parts = raw.Split('/');
                IPAddress address;
                int bits;
                if (parts.Length > 2 || !IPAddress.TryParse(parts[0], out address) ||
                    (address.AddressFamily == AddressFamily.InterNetwork && !Regex.IsMatch(parts[0], @"^\d+\.\d+\.\d+\.\d+$")) ||
                    parts[0].Contains("%") || result.Count >= MaxRoutes) throw new InvalidDataException();
                int maxBits = address.AddressFamily == AddressFamily.InterNetwork ? 32 : 128;
                bits = maxBits;
                if (parts.Length == 2 && (!int.TryParse(parts[1], out bits) || bits < 1 || bits > maxBits))
                    throw new InvalidDataException();
                result.Add(address + "/" + bits);
            }
            if (result.Count == 0) throw new InvalidDataException();
            return string.Join(", ", result.Distinct());
        }

        internal static string NormalizeRouteEntries(string routes)
        {
            var entries = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (string token in Regex.Split(routes, @"[\s,;]+").Where(value => value.Length != 0))
            {
                string value, error;
                if (!ListTools.Normalize(ListTools.IpExclude, token, out value, out error) &&
                    !ListTools.Normalize(ListTools.General, token, out value, out error))
                    throw new InvalidDataException("Некорректный домен или подсеть · " + token);
                entries.Add(value);
                if (entries.Count > MaxRoutes) throw new InvalidDataException("Превышен лимит маршрутов");
            }
            if (entries.Count == 0) throw new InvalidDataException();
            return string.Join(", ", entries);
        }

        internal static string NormalizeRouteSpec(string spec)
        {
            if (string.IsNullOrEmpty(spec) || spec == "telegram" || spec == FullIPv4) return spec;
            string prefix = RouteSpecPrefix(spec);
            return prefix + NormalizeRouteEntries(spec.Substring(prefix.Length));
        }

        private static string RouteSpecPrefix(string spec)
        {
            if (spec.StartsWith("direct:", StringComparison.Ordinal)) return "direct:";
            if (spec.StartsWith(FullIPv4 + ":", StringComparison.Ordinal)) return FullIPv4 + ":";
            return "";
        }

        internal static async Task<Tuple<string, int>> ResolveRouteEntries(string spec, int timeout, bool geoHide = false)
        {
            if (string.IsNullOrEmpty(spec) || spec == "telegram" || spec == FullIPv4) return Tuple.Create(spec, 0);
            string prefix = RouteSpecPrefix(spec);
            bool fullIPv4 = prefix == FullIPv4 + ":";
            var entries = NormalizeRouteEntries(spec.Substring(prefix.Length)).Split(',');
            var routes = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var domains = new List<string>();
            foreach (string entry in entries.Select(value => value.Trim()))
            {
                string value, error;
                if (!ListTools.Normalize(ListTools.IpExclude, entry, out value, out error)) domains.Add(entry);
                else if (!fullIPv4 || value.IndexOf(':') < 0) routes.Add(value);
            }
            var deadline = Task.Delay(timeout);
            var queue = new System.Collections.Concurrent.ConcurrentQueue<string>(domains);
            var resolved = new System.Collections.Concurrent.ConcurrentBag<IPAddress>();
            int success = 0;
            var workers = Enumerable.Range(0, Math.Min(12, domains.Count)).Select(async i =>
            {
                string host;
                while (!deadline.IsCompleted && queue.TryDequeue(out host))
                {
                    try
                    {
                        string name = host;
                        var lookup = geoHide ? Task.Run(() => GeoHideDns.ResolveIPv4(name, timeout)) : Dns.GetHostAddressesAsync(name);
                        if (await Task.WhenAny(lookup, deadline) != lookup) return;
                        var addresses = (await lookup).Where(ip =>
                            (ip.AddressFamily == AddressFamily.InterNetwork || ip.AddressFamily == AddressFamily.InterNetworkV6) &&
                            !IPAddress.IsLoopback(ip) && !ip.IsIPv6LinkLocal && !ip.Equals(IPAddress.Any) && !ip.Equals(IPAddress.IPv6Any)).ToArray();
                        if (addresses.Length == 0) continue;
                        System.Threading.Interlocked.Increment(ref success);
                        foreach (var address in addresses) resolved.Add(address);
                    }
                    catch (SocketException) { }
                }
            });
            await Task.WhenAll(workers);
            foreach (var address in resolved)
                if (!fullIPv4 || address.AddressFamily == AddressFamily.InterNetwork)
                    routes.Add(address + (address.AddressFamily == AddressFamily.InterNetwork ? "/32" : "/128"));
            if (fullIPv4 && routes.Count == 0) return Tuple.Create(FullIPv4, domains.Count - success);
            if (routes.Count == 0) throw new InvalidDataException("DNS не вернул адреса для маршрутов WARP");
            if (routes.Count > MaxRoutes) throw new InvalidDataException("DNS дал больше " + MaxRoutes + " адресов. Сократите список.");
            return Tuple.Create(prefix + NormalizeRoutes(string.Join(", ", routes)), domains.Count - success);
        }

        internal static string ApplyRoutes(string profile, string routes)
        {
            if (string.IsNullOrEmpty(routes)) return profile;
            if (Regex.Matches(profile, @"^\s*\[Peer\][ \t]*\r?$", RegexOptions.Multiline | RegexOptions.IgnoreCase).Count != 1)
                throw new InvalidDataException();
            var allowed = new Regex(@"^[ \t]*AllowedIPs\s*=.*$", RegexOptions.Multiline | RegexOptions.IgnoreCase);
            if (allowed.Matches(profile).Count != 1) throw new InvalidDataException();
            string replacement;
            if (routes.StartsWith("direct:", StringComparison.Ordinal))
            {
                string original = allowed.Match(profile).Value.Split(new[] { '=' }, 2)[1].Split('#')[0];
                replacement = ExcludeRoutes(original, routes.Substring(7));
            }
            else if (routes == FullIPv4) replacement = FullIPv4Ranges;
            else if (routes.StartsWith(FullIPv4 + ":", StringComparison.Ordinal))
                replacement = ExcludeRoutes(FullIPv4Ranges, routes.Substring(FullIPv4.Length + 1));
            else replacement = routes == "telegram" ? TelegramRoutes : NormalizeRoutes(routes);
            return Validate(allowed.Replace(profile, "AllowedIPs = " + replacement));
        }

        private sealed class Prefix
        {
            internal readonly byte[] Bytes;
            internal readonly int Length;

            internal Prefix(byte[] bytes, int length)
            {
                Bytes = bytes;
                Length = length;
                for (int bit = length; bit < bytes.Length * 8; bit++)
                    Bytes[bit / 8] &= (byte)~(128 >> (bit % 8));
            }

            public override string ToString() { return new IPAddress(Bytes) + "/" + Length; }
        }

        private static Prefix ParsePrefix(string text)
        {
            string[] parts = text.Trim().Split('/');
            var address = IPAddress.Parse(parts[0]);
            int max = address.GetAddressBytes().Length * 8;
            int length = parts.Length == 1 ? max : int.Parse(parts[1]);
            if (parts.Length > 2 || length < 0 || length > max) throw new InvalidDataException();
            return new Prefix(address.GetAddressBytes(), length);
        }

        private static void Subtract(Prefix route, Prefix excluded, List<Prefix> remaining)
        {
            if (remaining.Count >= 4096) throw new InvalidDataException("Слишком много маршрутов после применения исключений");
            bool intersects = route.Bytes.Length == excluded.Bytes.Length;
            for (int bit = 0; intersects && bit < Math.Min(route.Length, excluded.Length); bit++)
                intersects = ((route.Bytes[bit / 8] ^ excluded.Bytes[bit / 8]) & (128 >> (bit % 8))) == 0;
            if (!intersects) { remaining.Add(route); return; }
            if (route.Length >= excluded.Length) return;
            byte[] upper = (byte[])route.Bytes.Clone();
            upper[route.Length / 8] |= (byte)(128 >> (route.Length % 8));
            Subtract(new Prefix((byte[])route.Bytes.Clone(), route.Length + 1), excluded, remaining);
            Subtract(new Prefix(upper, route.Length + 1), excluded, remaining);
        }

        internal static string ExcludeRoutes(string original, string exclusions)
        {
            var current = original.Split(',').Select(ParsePrefix).GroupBy(p => p.ToString()).Select(g => g.First()).ToList();
            foreach (Prefix excluded in NormalizeRoutes(exclusions).Split(',').Select(ParsePrefix))
            {
                var next = new List<Prefix>();
                foreach (Prefix route in current) Subtract(route, excluded, next);
                current = next;
            }
            if (current.Count == 0) throw new InvalidDataException("Исключения удаляют все маршруты туннеля");
            return string.Join(", ", current.Select(prefix => prefix.ToString()));
        }

        internal static void SaveGeneratedProfile(string path, string profile)
        {
            string pending = Path.Combine(Path.GetDirectoryName(path), ".warp-" + Guid.NewGuid().ToString("N") + ".tmp");
            try
            {
                using (var stream = new FileStream(pending, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                using (var writer = new StreamWriter(stream, new UTF8Encoding(false))) writer.Write(profile);
                if (File.Exists(path)) File.Replace(pending, path, null);
                else File.Move(pending, path);
            }
            finally { if (File.Exists(pending)) File.Delete(pending); }
        }

        internal static bool HasKeyTool
        {
            get { return File.Exists(Path.Combine(Path.GetDirectoryName(ClientPath), "awg.exe")); }
        }

        internal static string GenerateDirectProfile(string endpoint, int timeout, string template = null, string templateEndpoint = null)
        {
            string privateKey = RunKeyTool("genkey", null);
            string publicKey = RunKeyTool("pubkey", privateKey);
            var serializer = new JavaScriptSerializer { MaxJsonLength = 65536, RecursionLimit = 16 };
            string json = serializer.Serialize(new
            {
                key = publicKey, install_id = "", warp_enabled = true,
                tos = DateTime.UtcNow.ToString("yyyy-MM-dd'T'HH:mm:ss.fff'+00:00'", System.Globalization.CultureInfo.InvariantCulture),
                type = "Linux", locale = "en_US"
            });
            byte[] body = Encoding.UTF8.GetBytes(json);
            var request = (HttpWebRequest)WebRequest.Create(CloudflareRegistrationUrl);
            request.Method = "POST";
            request.ContentType = "application/json";
            request.ContentLength = body.Length;
            request.AllowAutoRedirect = false;
            request.Timeout = request.ReadWriteTimeout = timeout;
            using (var deadline = new System.Threading.Timer(_ => request.Abort(), null, timeout, System.Threading.Timeout.Infinite))
            {
                using (var stream = request.GetRequestStream()) stream.Write(body, 0, body.Length);
                using (var response = (HttpWebResponse)request.GetResponse())
                using (var reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8))
                {
                    var buffer = new char[65537];
                    int count = reader.ReadBlock(buffer, 0, buffer.Length);
                    if (count == buffer.Length) throw new InvalidDataException();
                    return BuildDirectProfile(new string(buffer, 0, count), privateKey, endpoint, template, templateEndpoint);
                }
            }
        }

        private static string RunKeyTool(string command, string input)
        {
            var start = new ProcessStartInfo(Path.Combine(Path.GetDirectoryName(ClientPath), "awg.exe"), command)
            {
                UseShellExecute = false, CreateNoWindow = true, RedirectStandardInput = true,
                RedirectStandardOutput = true, RedirectStandardError = true
            };
            using (var process = Process.Start(start))
            {
                var output = process.StandardOutput.ReadToEndAsync();
                var error = process.StandardError.ReadToEndAsync();
                if (input != null) process.StandardInput.WriteLine(input);
                process.StandardInput.Close();
                if (!process.WaitForExit(4000))
                {
                    process.Kill();
                    throw new IOException("AmneziaWG key generation timed out");
                }
                if (process.ExitCode != 0 || !Task.WaitAll(new Task[] { output, error }, 1000))
                    throw new IOException("AmneziaWG key generation failed");
                return ValidateKey(output.Result.Trim());
            }
        }

        private sealed class WarpRegistration
        {
            public WarpRegistration() { }
            public WarpRegistrationConfig config { get; set; }
        }

        private sealed class WarpRegistrationConfig
        {
            public WarpRegistrationConfig() { }
            public WarpRegistrationInterface @interface { get; set; }
            public WarpRegistrationPeer[] peers { get; set; }
        }

        private sealed class WarpRegistrationInterface
        {
            public WarpRegistrationInterface() { }
            public Dictionary<string, string> addresses { get; set; }
        }

        private sealed class WarpRegistrationPeer
        {
            public WarpRegistrationPeer() { }
            public string public_key { get; set; }
            public Dictionary<string, object> endpoint { get; set; }
        }

        internal static string BuildDirectProfile(string json, string privateKey, string endpoint,
            string template = null, string templateEndpoint = null)
        {
            var data = new JavaScriptSerializer { MaxJsonLength = 65536, RecursionLimit = 16 }.Deserialize<WarpRegistration>(json);
            var config = data == null ? null : data.config;
            if (config == null || config.@interface == null || config.peers == null || config.peers.Length != 1 || config.peers[0] == null)
                throw new InvalidDataException();
            var peer = config.peers[0];
            object host;
            string endpointValue;
            if (peer.endpoint == null || !peer.endpoint.TryGetValue("host", out host) || (endpointValue = host as string) == null ||
                !Regex.IsMatch(endpointValue, @"\A(?:[A-Za-z0-9.-]+|\[[0-9A-Fa-f:]+\]):[0-9]{1,5}\z"))
                throw new InvalidDataException();
            ushort port;
            if (!ushort.TryParse(endpointValue.Substring(endpointValue.LastIndexOf(':') + 1), out port) || port == 0)
                throw new InvalidDataException();
            string v4;
            if (config.@interface.addresses == null || !config.@interface.addresses.TryGetValue("v4", out v4))
                throw new InvalidDataException();
            string profile = FormatProfile(ValidateKey(privateKey), ValidateKey(peer.public_key), v4, endpointValue);
            if (template != null)
            {
                string addressLine = Regex.Match(Validate(template), @"(?im)^Address = ([^\r\n]+)").Groups[1].Value;
                if (addressLine.Split(',').Any(value => value.IndexOf(':') >= 0))
                {
                    string v6;
                    IPAddress ipv6;
                    if (!config.@interface.addresses.TryGetValue("v6", out v6) || string.IsNullOrEmpty(v6) ||
                        !IPAddress.TryParse(v6.Split('/')[0], out ipv6) || ipv6.AddressFamily != AddressFamily.InterNetworkV6)
                        throw new InvalidDataException("Сервис не выдал IPv6 для шаблона.");
                    profile = Regex.Replace(profile, @"(?im)^Address = [^\r\n]+", match => match.Value + ", " + ipv6 + "/128");
                }
                return ApplyGenerationTemplate(profile, template, templateEndpoint);
            }
            return endpoint == "engage.cloudflareclient.com" ? profile : OverrideEndpoint(profile, endpoint);
        }

        private static readonly Regex TemplateSettings = new Regex(
            @"^[ \t]*(?:MTU|DNS|Table|Jc|Jmin|Jmax|S[1-4]|H[1-4]|I[1-5]|HeaderProtectionKey|ContentPaddingAddition|RekeyAfterTime|RekeyTimeout|RejectAfterTime|KeepaliveTimeout|MaxHandshakeAttempts|RandomTrailers|DisableCookies|PersistentKeepalive|AllowedIPs)[ \t]*=[ \t]*[^\r\n#]+",
            RegexOptions.IgnoreCase | RegexOptions.Multiline);

        internal static string ReadGenerationEndpoint(string profile)
        {
            var field = Regex.Match(profile, @"^[ \t]*Endpoint[ \t]*=[ \t]*([^#\r\n]+)",
                RegexOptions.IgnoreCase | RegexOptions.Multiline);
            return field.Groups[1].Value.Trim();
        }

        internal static bool IsGenerationEndpoint(string value)
        {
            if (value == null || !Regex.IsMatch(value, @"\A(?:[A-Za-z0-9.-]+|\[[0-9A-Fa-f:]+\]):[0-9]{1,5}\z"))
                return false;
            int separator = value.LastIndexOf(':');
            ushort port;
            if (!ushort.TryParse(value.Substring(separator + 1), out port) || port == 0) return false;
            string host = value.Substring(0, separator);
            if (!host.StartsWith("[", StringComparison.Ordinal))
            {
                UriHostNameType type = Uri.CheckHostName(host);
                return type == UriHostNameType.Dns || type == UriHostNameType.IPv4;
            }

            IPAddress address;
            return IPAddress.TryParse(host.Trim('[', ']'), out address) && address.AddressFamily == AddressFamily.InterNetworkV6;
        }

        internal static string ApplyGenerationTemplate(string profile, string template, string endpoint)
        {
            if (!IsGenerationEndpoint(endpoint)) throw new InvalidDataException();
            template = Validate(template);
            profile = Validate(profile);
            var parts = Regex.Split(template, @"(?m)^\[(?:Interface|Peer)\]$");
            if (parts.Length != 3) throw new InvalidDataException("Шаблон должен содержать один [Peer].");
            var generated = Regex.Split(profile, @"(?m)^\[(?:Interface|Peer)\]$");
            if (generated.Length != 3) throw new InvalidDataException();
            var interfaceSettings = TemplateSettings.Matches(parts[1]).Cast<Match>().Select(match => match.Value);
            var peerSettings = TemplateSettings.Matches(parts[2]).Cast<Match>()
                .ToDictionary(match => match.Value.Split('=')[0].Trim(), match => match.Value, StringComparer.OrdinalIgnoreCase);
            foreach (string key in new[] { "AllowedIPs", "PersistentKeepalive" })
            {
                if (peerSettings.ContainsKey(key)) continue;
                var fallback = Regex.Match(generated[2], @"(?im)^" + key + @" = [^\r\n]+");
                if (fallback.Success) peerSettings.Add(key, fallback.Value);
            }
            string peerKey = Regex.Match(generated[2], @"(?im)^PublicKey = [^\r\n]+").Value;
            return Validate("[Interface]\n" + TemplateSettings.Replace(generated[1], "").Trim() + "\n" +
                string.Join("\n", interfaceSettings) + "\n[Peer]\n" + peerKey + "\nEndpoint = " + endpoint + "\n" +
                string.Join("\n", peerSettings.Values) + "\n");
        }

        private static string ValidateKey(string value)
        {
            if (value == null || !Regex.IsMatch(value, @"\A[A-Za-z0-9+/]{43}=\z") ||
                Convert.FromBase64String(value).Length != 32) throw new InvalidDataException();
            return value;
        }

        internal static string GenerateProfile(string endpoint, int timeout)
        {
            return BuildProfile(FetchExternalRegistration(RegistrationUrl, timeout), endpoint);
        }

        internal static string FetchWarpGenerationRegistration(int timeout)
        {
            Exception lastError = null;
            foreach (string mirror in WarpGenerationMirrors)
            {
                try
                {
                    string payload = FetchExternalRegistration(mirror, timeout);
                    BuildProfile(payload, "engage.cloudflareclient.com");
                    return payload;
                }
                catch (WebException ex)
                {
                    if (ex.Response != null) ex.Response.Close();
                    lastError = ex;
                }
                catch (InvalidDataException ex) { lastError = ex; }
                catch (ArgumentException ex) { lastError = ex; }
                catch (InvalidOperationException ex) { lastError = ex; }
            }
            throw new IOException("Зеркала WARP Generation не выдали профиль", lastError);
        }

        // Compatibility presets from script.js at 68687f4a5d0cb55b446ca18c7eb9a3e9fdac3880.
        private const string WarpGenerationPreset1 = "I1 = <b 0xc5000000010826d86f66ad7ce163000044d0281711d7710685a10bafa4d241fe2c9bf06b04d70fe08bf8179abba90d0b6a9669fe8afae5600934c2da89bcbd3c5546914323abe59e17963d18214487c24351a70f9e249d46481879825301cd0e271277d7461827f2237b6ddfda7becd1402ab7520c61bf00089f5539dea5080f287906faa23ca79ed139baa90ca7362038477e9947194c2e7285e649bd4072f5caad7a09e18ccac98a8e5d128ceb389274ec4ec83ad2df56c7bcf6f31ac46915a7d793983af1a09e7c14857efcd67f66b7c6c7caec9bfb94ce69eda984acf7d03418ffde28dfc83564b0fbd9c87da81a7c3a7d92aefb99ce6b839fb034c68f35b5c9a1c65d14e1db5d8431224f4fc46f2ff65805c69d4e6fd63b7980a938f6338ab4f5716b17730e718128fd03023cbe67e8a2333a65b9136a1a546070f62e202cd65b000fa46d8c78161fc13d231c336116bc13bcc6af8b1bce505cb47541b0b4e92ba9bc6fc1e33be808d39c97d21722cb6d13a24ab2438c6527495bded7173337a96db10e7c7cb0dff3855dba80665ff5a8f371d4d4dcb8bfbc5d51c9c882b21381c0c18b95e5372138a4c21d52255528ce197fbeb16e2d582a47cc9e19bdb50ac8df0c8984a0b302bb6e3076c26532d264a73bd3fb169d16b0ce290ed1ccb0b7b8f9030e6631ddeb5f26c69a115c89535bdacb2ce8b452d1ced9f9a89c36592bfabf4d7d037f7ed1acc846e42a7649d2abe188b10a8f3bd5b85b22b0509cb4f5ce0d43895ce52b4ca13828210ef6cf71f6cd3b6372a54ee2a49c7eee576b79f9dec4547fe91fc156d57ab0ccbfd727ebe0a825e22ce4c1a002b148481e9654db6cd53b1c24a690772e23dcf5a4c5a4fb955adfc0532d7ca36ab577929db56865b1ecb89667f5289ff0a9824d4c28045b95c06edae09429d80d2d2badc30a19acbe7e82a56ba99fb3e3238ee1e72a2445910be5d28b59337194b29256288c3ad2808f435dd46bebd9b0ccd1e7c4d0f8df811c80baa0d2f6b351e793308498bc30e5dbcab406e23776e22d97ce4ab5e963d0676e376baa13ae43d25c0d3bea1b4798afabadd78709768b9de5deba8217d744f5958d44cacf42d7ea3733375df16cded5701c6c8e8db8416c440aa1cb5db684a1a4f39e24038b90ddd35b1e5fa2c10a79180023c81b4e6bdcce0ed63357005e180b1312e5d4b33d292ca2e9bdbbae747ba15b4fc17e79d01b0c9329d201d5a64f7967832b67a8c673ca8f125c12be31d4fc22104f3e0621fa50ccc228d6bb688c3d2deb56ce547a700100b010d84d90878dc51fe67247e732ec6db944c6cec4b1608d71b0f8d471772bde6a153768fe53c9d2bf5a33630e8bdddffe8ae90ce852fb5263bd6a61df140b0fe114cca39a292e82ef0a7e4f4638b999e465e22c875bbd0310e275bb70e4f66d8da235d93011208d7dec3ead4e826d53518b53b600d30fc40ba74ebff0f6e5b99756f594827b4c18fa54d7840156b485d1c4246a78fea594fad626fb6fb7a40ecb6e3a4957a051a43bdd34ffb576dea0c55b7227df74bdd71ad9f2e28b24bee3aaafe8123f1794e7b9d67093fc1bea931f54453d9e8ceec8d568052d99a1cb2ab051ff496eaa4122156a8dd261a9da2db64c0e9555ac657794c9ff46e6c3eb7ea57dfd762033fc094e2449baf2ae5772829d0cadd95565c74015ced5bc1d559c99ec28e2799e47f0a53589cc936ce094f5e18fccd7c97ad8cff05346cf5588cbb7afa1e3>";
        private const string WarpGenerationPreset3 = "I1 = <b 0x494e56495445207369703a626f624062696c6f78692e636f6d205349502f322e300d0a5669613a205349502f322e302f55445020706333332e61746c616e74612e636f6d3b6272616e63683d7a39684734624b3737366173646864730d0a4d61782d466f7277617264733a2037300d0a546f3a20426f62203c7369703a626f624062696c6f78692e636f6d3e0d0a46726f6d3a20416c696365203c7369703a616c6963654061746c616e74612e636f6d3e3b7461673d313932383330313737340d0a43616c6c2d49443a20613834623463373665363637313040706333332e61746c616e74612e636f6d0d0a435365713a2033313431353920494e564954450d0a436f6e746163743a203c7369703a616c69636540706333332e61746c616e74612e636f6d3e0d0a436f6e74656e742d547970653a206170706c69636174696f6e2f7364700d0a436f6e74656e742d4c656e6774683a20300d0a0d0a>\nI2 = <b 0x5349502f322e302031303020547279696e670d0a5669613a205349502f322e302f55445020706333332e61746c616e74612e636f6d3b6272616e63683d7a39684734624b3737366173646864730d0a546f3a20426f62203c7369703a626f624062696c6f78692e636f6d3e0d0a46726f6d3a20416c696365203c7369703a616c6963654061746c616e74612e636f6d3e3b7461673d313932383330313737340d0a43616c6c2d49443a20613834623463373665363637313040706333332e61746c616e74612e636f6d0d0a435365713a2033313431353920494e564954450d0a436f6e74656e742d4c656e6774683a20300d0a0d0a>";

        internal static readonly KeyValuePair<string, string>[] WarpGenerationRegions =
        {
            new KeyValuePair<string, string>("Польша · LTE", "tel.pl.llimonix.pw"),
            new KeyValuePair<string, string>("Германия · LTE", "tel.de.llimonix.pw"),
            new KeyValuePair<string, string>("Финляндия · LTE", "tel.fi.llimonix.pw"),
            new KeyValuePair<string, string>("Польша", "pl.llimonix.pw"),
            new KeyValuePair<string, string>("Германия", "de.llimonix.pw"),
            new KeyValuePair<string, string>("Финляндия", "fi.llimonix.pw"),
            new KeyValuePair<string, string>("Нидерланды", "nl.llimonix.pw"),
            new KeyValuePair<string, string>("Латвия", "lv.llimonix.pw"),
            new KeyValuePair<string, string>("Эстония", "ee.llimonix.pw"),
            new KeyValuePair<string, string>("Россия", "ru0.llimonix.pw")
        };

        internal static bool IsWarpGenerationRegion(string host)
        {
            return WarpGenerationRegions.Any(region => region.Value.Equals(host, StringComparison.OrdinalIgnoreCase));
        }

        // Standard-server IPv4 ranges and UDP ports from WARP Generation's generateRandomEndpoint.
        internal static readonly string[] WarpGenerationPrefixes = {
            "162.159.192", "162.159.195", "8.6.112", "8.34.70", "8.34.146", "8.35.211", "8.39.125",
            "8.39.204", "8.39.214", "8.47.69", "188.114.96", "188.114.97", "188.114.98", "188.114.99"
        };
        private static readonly int[] WarpGenerationPorts = {
            500, 854, 859, 864, 878, 880, 890, 891, 894, 903, 908, 928, 934, 939, 942, 943, 945, 946,
            955, 968, 987, 988, 1002, 1010, 1014, 1018, 1070, 1074, 1180, 1387, 1701, 1843, 2371,
            2408, 2506, 3138, 3476, 3581, 3854, 4177, 4198, 4233, 4500, 5279, 5956, 7103, 7152,
            7156, 7281, 7559, 8319, 8742, 8854, 8886
        };

        internal static string[] WarpGenerationEndpointSample(Random random, bool variedPorts, int profilePort)
        {
            return new[] { "8.34.70.6:" + (variedPorts ? 2408 : profilePort) }.Concat(
                WarpGenerationPrefixes.Select(prefix => prefix + "." + random.Next(1, 11) + ":" +
                    (variedPorts ? WarpGenerationPorts[random.Next(WarpGenerationPorts.Length)] : profilePort)))
                .Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
        }

        internal static string BuildWarpGenerationProfile(string json, string server, int variant)
        {
            if (variant < 1 || variant > 3) throw new ArgumentOutOfRangeException("variant");
            const string standard = "engage.cloudflareclient.com";
            bool regional = IsWarpGenerationRegion(server);
            if (!regional) ValidateEndpoint(server);
            var random = new Random(Guid.NewGuid().GetHashCode());
            int port = WarpGenerationPorts[random.Next(WarpGenerationPorts.Length)];
            string endpoint = server + ":" + port;
            if (server == standard)
            {
                int index = random.Next(WarpGenerationPrefixes.Length + 1);
                if (index < WarpGenerationPrefixes.Length)
                    endpoint = WarpGenerationPrefixes[index] + "." + random.Next(1, 11) + ":" + port;
            }
            string compatibility = variant == 1 ? WarpGenerationPreset1 : variant == 2 ? WarpQuic.CreateI1() : WarpGenerationPreset3;
            string profile = BuildProfile(json, standard)
                .Replace("Jc = 4\nJmin = 40\nJmax = 70", "Jc = 6\nJmin = 10\nJmax = 50");
            profile = profile.Replace("[Peer]", "S3 = 0\nS4 = 0\n" + compatibility + "\n[Peer]");
            return Validate(profile.Replace("Endpoint = " + standard + ":2408", "Endpoint = " + endpoint));
        }

        private static string FetchExternalRegistration(string url, int timeout)
        {
            var request = (HttpWebRequest)WebRequest.Create(url);
            request.Headers["X-Client"] = "WARP";
            request.AllowAutoRedirect = false;
            request.Timeout = timeout;
            request.ReadWriteTimeout = timeout;
            using (var deadline = new System.Threading.Timer(_ => request.Abort(), null, timeout, System.Threading.Timeout.Infinite))
            using (var response = (HttpWebResponse)request.GetResponse())
            using (var reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8))
            {
                if (response.StatusCode != HttpStatusCode.OK) throw new InvalidDataException();
                var buffer = new char[8193];
                int count = reader.ReadBlock(buffer, 0, buffer.Length);
                if (count == buffer.Length) throw new InvalidDataException();
                return new string(buffer, 0, count);
            }
        }

        internal static string BuildProfile(string json, string endpoint)
        {
            ValidateEndpoint(endpoint);
            var data = new JavaScriptSerializer().Deserialize<Dictionary<string, string>>(json);
            string privateKey = ReadKey(data, "privKey");
            string peerKey = ReadKey(data, "peer_pub");
            string address;
            if (!data.TryGetValue("client_ipv4", out address)) throw new InvalidDataException();
            return FormatProfile(privateKey, peerKey, address, endpoint + ":2408");
        }

        private static string FormatProfile(string privateKey, string peerKey, string address, string endpoint)
        {
            IPAddress ip;
            if (address == null || !IPAddress.TryParse(address.Split('/')[0], out ip) ||
                ip.AddressFamily != AddressFamily.InterNetwork) throw new InvalidDataException();
            return Validate("[Interface]\nPrivateKey = " + privateKey + "\nAddress = " + ip + "/32\nMTU = 1280" +
                "\nJc = 4\nJmin = 40\nJmax = 70\nS1 = 0\nS2 = 0\nH1 = 1\nH2 = 2\nH3 = 3\nH4 = 4\n\n[Peer]" +
                "\nPublicKey = " + peerKey + "\nAllowedIPs = " + TelegramRoutes +
                "\nEndpoint = " + endpoint + "\nPersistentKeepalive = 25\n");
        }

        private static void ValidateEndpoint(string endpoint)
        {
            IPAddress server;
            if (endpoint != "engage.cloudflareclient.com" &&
                (!IPAddress.TryParse(endpoint, out server) || server.AddressFamily != AddressFamily.InterNetwork ||
                    server.ToString() != endpoint))
                throw new InvalidDataException();
        }

        internal static string OverrideEndpoint(string profile, string endpoint)
        {
            if (string.IsNullOrEmpty(endpoint)) return profile;
            bool explicitPort = IsGenerationEndpoint(endpoint);
            if (!explicitPort) ValidateEndpoint(endpoint);
            var field = new Regex(@"^[ \t]*Endpoint[ \t]*=.*$", RegexOptions.Multiline | RegexOptions.IgnoreCase);
            if (field.Matches(profile).Count != 1) throw new InvalidDataException();
            string value = field.Match(profile).Value.Split(new[] { '=' }, 2)[1].Split('#')[0].Trim();
            int separator = value.LastIndexOf(':');
            ushort port;
            if (separator < 1 || !ushort.TryParse(value.Substring(separator + 1), out port) || port == 0)
                throw new InvalidDataException();
            return Validate(field.Replace(profile, "Endpoint = " + (explicitPort ? endpoint : endpoint + ":" + port)));
        }

        private static string ReadKey(Dictionary<string, string> data, string field)
        {
            string value;
            if (data == null || !data.TryGetValue(field, out value) || value == null ||
                !Regex.IsMatch(value, @"^[A-Za-z0-9+/]{43}=$") || Convert.FromBase64String(value).Length != 32)
                throw new InvalidDataException();
            return value;
        }

        internal static string ClientPath
        {
            get
            {
                return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),
                    "AmneziaWG", "amneziawg.exe");
            }
        }

        internal static long? ReadHandshake(string tunnel = Name)
        {
            string cli = Path.Combine(Path.GetDirectoryName(ClientPath), "awg.exe");
            if (!File.Exists(cli)) return null;
            try
            {
                using (var process = Process.Start(new ProcessStartInfo(cli, "show " + tunnel + " latest-handshakes")
                {
                    UseShellExecute = false, CreateNoWindow = true,
                    RedirectStandardOutput = true, RedirectStandardError = true
                }))
                {
                    var output = process.StandardOutput.ReadToEndAsync();
                    var error = process.StandardError.ReadToEndAsync();
                    if (!process.WaitForExit(2000))
                    {
                        process.Kill();
                        return null;
                    }
                    if (!Task.WaitAll(new Task[] { output, error }, 500)) return null;
                    if (process.ExitCode != 0)
                        return Regex.IsMatch(error.Result, "access is denied|permission denied|отказано в доступе", RegexOptions.IgnoreCase)
                            ? (long?)-1 : null;
                    return ParseHandshake(output.Result);
                }
            }
            catch (InvalidOperationException) { return null; }
            catch (System.ComponentModel.Win32Exception) { return null; }
            catch (IOException) { return null; }
        }

        internal static long? ParseHandshake(string output)
        {
            long? latest = null;
            foreach (var row in output.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries))
            {
                var columns = row.Split(new[] { ' ', '\t' }, StringSplitOptions.RemoveEmptyEntries);
                long timestamp;
                if (columns.Length != 2 || !long.TryParse(columns[1], out timestamp) ||
                    timestamp < 0 || timestamp > DateTimeOffset.UtcNow.ToUnixTimeSeconds()) continue;
                if (!latest.HasValue || timestamp > latest.Value) latest = timestamp;
            }
            return latest;
        }

        internal static ServiceControllerStatus? Status(string tunnel = Name)
        {
            using (var service = new ServiceController("AmneziaWGTunnel$" + tunnel))
            {
                try { return service.Status; }
                catch (InvalidOperationException ex)
                {
                    var error = ex.InnerException as System.ComponentModel.Win32Exception;
                    if (error != null && error.NativeErrorCode == 1060) return null;
                    throw;
                }
            }
        }

        internal static string ReadProfile(string path)
        {
            using (var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                if (stream.Length > 65536) throw new InvalidDataException();
                using (var reader = new StreamReader(stream, Encoding.UTF8, true))
                    return Validate(reader.ReadToEnd());
            }
        }

        internal static string Validate(string profile)
        {
            var output = new List<string>();
            var fields = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
            string section = null;
            int peers = 0;
            foreach (string raw in profile.TrimStart('\uFEFF').Split('\n'))
            {
                string line = raw.Split('#')[0].Trim();
                if (line.Length == 0) continue;
                if (line.Equals("[Interface]", StringComparison.OrdinalIgnoreCase))
                {
                    if (section != null) throw new InvalidDataException("Повторный раздел [Interface].");
                    section = "Interface";
                    output.Add("[Interface]");
                    continue;
                }
                if (line.Equals("[Peer]", StringComparison.OrdinalIgnoreCase))
                {
                    if (section == null || !fields.ContainsKey(section == "Interface" ? "PrivateKey" : "PublicKey"))
                        throw new InvalidDataException("В конфиге отсутствует ключ.");
                    section = "Peer";
                    peers++;
                    fields.Clear();
                    output.Add("[Peer]");
                    continue;
                }

                var field = Regex.Match(line, @"^([A-Za-z][A-Za-z0-9]*)[ \t]*=[ \t]*([^\x00-\x1F]+)$");
                if (!field.Success || section == null) throw new InvalidDataException("Некорректная строка .conf.");
                string name = field.Groups[1].Value;
                string value = field.Groups[2].Value.Trim();
                if (Regex.IsMatch(name, @"^(PreUp|PostUp|PreDown|PostDown|SaveConfig)$", RegexOptions.IgnoreCase))
                    throw new InvalidDataException("В .conf обнаружена команда запуска.");
                bool keyField = Regex.IsMatch(name, @"^(PrivateKey|PublicKey|PresharedKey|HeaderProtectionKey)$", RegexOptions.IgnoreCase);
                if (keyField)
                {
                    if ((section == "Interface") != (name.Equals("PrivateKey", StringComparison.OrdinalIgnoreCase) ||
                        name.Equals("HeaderProtectionKey", StringComparison.OrdinalIgnoreCase)))
                        throw new InvalidDataException("Ключ указан в неверном разделе.");
                    ValidateKey(value);
                }
                if (name.Equals("Endpoint", StringComparison.OrdinalIgnoreCase) &&
                    (section != "Peer" || !IsGenerationEndpoint(value)))
                    throw new InvalidDataException("Некорректный Endpoint.");

                bool address = name.Equals("Address", StringComparison.OrdinalIgnoreCase);
                bool allowed = name.Equals("AllowedIPs", StringComparison.OrdinalIgnoreCase);
                bool dns = name.Equals("DNS", StringComparison.OrdinalIgnoreCase);
                if ((address || dns) && section != "Interface" || allowed && section != "Peer")
                    throw new InvalidDataException("Адрес указан в неверном разделе.");
                if (address || allowed)
                {
                    foreach (string item in value.Split(','))
                    {
                        string[] parts = item.Trim().Split('/');
                        IPAddress ip;
                        int prefix;
                        if (parts.Length > 2 || !IPAddress.TryParse(parts[0], out ip) ||
                            (parts.Length == 2 && (!int.TryParse(parts[1], out prefix) || prefix < 0 ||
                                prefix > (ip.AddressFamily == AddressFamily.InterNetwork ? 32 : 128))))
                            throw new InvalidDataException("Некорректный адрес или CIDR.");
                    }
                }
                int previous;
                if (fields.TryGetValue(name, out previous))
                {
                    if (!address && !allowed && !dns) throw new InvalidDataException("Повторное поле в .conf: " + name);
                    output[previous] += ", " + value;
                }
                else
                {
                    fields.Add(name, output.Count);
                    output.Add(name + " = " + value);
                }
            }
            if (peers == 0 || !fields.ContainsKey("PublicKey"))
                throw new InvalidDataException("Отсутствует [Peer] с PublicKey.");
            return string.Join("\n", output) + "\n";
        }

        internal static int RunHelper(string[] args)
        {
            try
            {
                if (Array.IndexOf(args, "--warp-stop-amnezia-driver") >= 0) return WarpApps.PrepareWarpDriver(Array.IndexOf(args, "--disconnect-amnezia") >= 0);
                if (Array.IndexOf(args, "--warp-restore-amnezia") >= 0) return WarpApps.RestoreAmnezia();
                if (!File.Exists(ClientPath)) return 3;
                if (Array.IndexOf(args, "--warp-watch") >= 0) return WatchWarp(Program.Arg(args, "--warp-watch"));
                if (Array.IndexOf(args, "--warp-probe") >= 0) return RunEndpointProbeBatch(args);
                if (Array.IndexOf(args, "--warp-stop") >= 0)
                {
                    StopWarpWatch();
                    return RemoveWarpTunnel() ? 0 : 12;
                }
                if (Status().HasValue) return 4;
                StopWarpWatch();

                bool inverse = Array.IndexOf(args, "--warp-apps-only") >= 0;
                string profile;
                try
                {
                    var original = OverrideEndpoint(ReadProfile(Program.Arg(args, "--warp-start")), Program.Arg(args, "--warp-endpoint"));
                    profile = inverse ? AppOnlyProfile(original) : ApplyRoutes(original, Program.Arg(args, "--warp-routes"));
                    string dns = Program.Arg(args, "--warp-dns");
                    if (!inverse && !string.IsNullOrEmpty(dns)) profile = ApplyDnsServers(profile, dns);
                    else if (!inverse && Array.IndexOf(args, "--warp-geohide") >= 0) profile = ApplyGeoHideDns(profile);
                }
                catch { return 2; }
                var apps = WarpApps.Decode(Program.Arg(args, "--warp-apps"));
                if (inverse && apps.Length == 0) return 10;
                string physical = null;
                if (apps.Length != 0)
                {
                    if (apps.Length > WarpApps.MaxApps || apps.Any(path => !WarpApps.IsApp(path))) return 10;
                    physical = WarpApps.AdapterAddress(false);
                    if (physical == null) return 9;
                    if (WarpApps.AmneziaDriverActive()) return 20;
                    try { WarpApps.StartDriver(Array.IndexOf(args, "--install-warp-driver") >= 0); }
                    catch (Exception ex)
                    {
                        var error = ex.GetBaseException() as System.ComponentModel.Win32Exception;
                        if (error != null && (error.NativeErrorCode == 577 || error.NativeErrorCode == 1275))
                            return 18;
                        if (error != null && error.NativeErrorCode == 5) return 19;
                        if (error != null && (error.NativeErrorCode == 183 || error.NativeErrorCode == 80)) return 20;
                        return 8;
                    }
                }
                if (!Directory.Exists(Bundle.DefaultBase)) Bundle.LockBase(Bundle.DefaultBase);
                string dir = Path.Combine(Bundle.DefaultBase, "warp-private");
                PreparePrivateDirectory(dir);
                string target = Path.Combine(dir, Name + ".conf");
                if (File.Exists(target) && (File.GetAttributes(target) & FileAttributes.ReparsePoint) != 0) return 5;
                string pending = Path.Combine(dir, Guid.NewGuid().ToString("N") + ".tmp");
                try
                {
                    using (var stream = new FileStream(pending, FileMode.CreateNew, FileAccess.Write))
                    using (var writer = new StreamWriter(stream, new UTF8Encoding(false)))
                        writer.Write(profile);
                    if (File.Exists(target)) File.Replace(pending, target, null);
                    else File.Move(pending, target);
                }
                finally { if (File.Exists(pending)) File.Delete(pending); }
                int result = StartWarpService(target);
                if (result != 0) return RemoveWarpTunnel() ? result : 12;
                if (apps.Length != 0)
                {
                    if (WarpApps.Start(dir, physical, apps, inverse)) return FinishWarpStart(args, profile, dir, 0);
                    return RemoveWarpTunnel() ? 11 : 12;
                }

                int timeout = Math.Max(5000, Net.ProbeTimeout(Program.Arg(args, "--probe-timeout")));
                if (!NeedsHandshakeRetry(timeout)) return FinishWarpStart(args, profile, dir, 0);
                if (!RemoveWarpTunnel()) return 12;
                result = StartWarpService(target);
                if (result != 0) return RemoveWarpTunnel() ? result : 12;
                if (!NeedsHandshakeRetry(timeout)) return FinishWarpStart(args, profile, dir, 31);
                return RemoveWarpTunnel() ? 32 : 12;
            }
            catch { return 5; }
        }

        private static int StartWarpService(string profile)
        {
            if (RunClient("/installtunnelservice \"" + profile + "\"") != 0) return 7;
            using (var service = new ServiceController(ServiceName))
            {
                try
                {
                    service.WaitForStatus(ServiceControllerStatus.Running, TimeSpan.FromSeconds(8));
                    return 0;
                }
                catch (System.ServiceProcess.TimeoutException) { return 7; }
                catch (InvalidOperationException) { return 7; }
            }
        }

        private static bool RemoveWarpTunnel()
        {
            if (Status().HasValue) RunClient("/uninstalltunnelservice " + Name);
            return WaitForTunnelRemoval(Name);
        }

        private static bool NeedsHandshakeRetry(int timeout)
        {
            // Only restart when the driver explicitly reports no handshake after routed test traffic.
            var timer = Stopwatch.StartNew();
            string target = null;
            IPAddress source = null;
            do
            {
                foreach (string ip in new[] { ProbeAddress, CloudflareProbeAddress })
                {
                    var route = Net.BestInterface(ip);
                    if (route == null || !route.Name.Equals(Name, StringComparison.OrdinalIgnoreCase)) continue;
                    source = route.GetIPProperties().UnicastAddresses.Select(item => item.Address)
                        .FirstOrDefault(address => address.AddressFamily == AddressFamily.InterNetwork);
                    if (source == null) continue;
                    target = ip;
                    break;
                }
                if (target != null) break;
                System.Threading.Thread.Sleep(200);
            } while (timer.ElapsedMilliseconds < timeout / 2);
            if (target == null || ReadHandshake() != 0) return false;
            int remaining = Math.Max(1, timeout - (int)timer.ElapsedMilliseconds);
            if (ProbeTcp(source, target, remaining).GetAwaiter().GetResult() >= 0) return false;
            return ReadHandshake() == 0;
        }

        internal static string EndpointProbeProfile(string profile, bool telegramRoutes)
        {
            profile = Regex.Replace(profile, @"^[ \t]*(Table|DNS)[ \t]*=[^\n]*\n?", "", RegexOptions.Multiline | RegexOptions.IgnoreCase);
            return ApplyRoutes(profile, telegramRoutes ? "telegram" : ProbeAddress + "/32, " + CloudflareProbeAddress + "/32");
        }

        private static int RunEndpointProbeBatch(string[] args)
        {
            Guid id;
            if (!Guid.TryParseExact(Program.Arg(args, "--probe-pipe"), "N", out id)) return 5;
            string[] endpoints = (Program.Arg(args, "--probe-endpoints") ?? "").Split(',');
            if (endpoints.Length < 1 || endpoints.Length > 32 || endpoints.Distinct().Count() != endpoints.Length) return 5;
            foreach (string endpoint in endpoints)
                if (endpoint != "profile" && !IsGenerationEndpoint(endpoint)) ValidateEndpoint(endpoint);
            string path = Program.Arg(args, "--warp-probe");
            int timeout = Net.ProbeTimeout(Program.Arg(args, "--probe-timeout"));
            using (var pipe = new NamedPipeClientStream(".", "ZapretWarpProbe-" + id.ToString("N"), PipeDirection.Out))
            {
                pipe.Connect(3000);
                using (var writer = new StreamWriter(pipe) { AutoFlush = true })
                {
                    for (int i = 0; i < endpoints.Length; i++)
                    {
                        int result;
                        bool telegramRoutes = Array.IndexOf(args, "--probe-telegram") >= 0;
                        bool https = Array.IndexOf(args, "--probe-https") >= 0;
                        try { result = RunEndpointProbe(path, endpoints[i] == "profile" ? "" : endpoints[i], timeout, telegramRoutes, https); }
                        catch { result = 5; }
                        writer.WriteLine(i + "|" + result);
                        if (result == 4 || result == 12 || result == 17) return result;
                    }
                }
            }
            return 0;
        }

        private static int RunEndpointProbe(string profilePath, string endpoint, int timeout, bool telegramRoutes, bool https)
        {
            if (Status().HasValue) return 4;
            if (!WaitForTunnelRemoval(ProbeName)) return 17;

            string profile = EndpointProbeProfile(OverrideEndpoint(
                ReadProfile(profilePath), endpoint), telegramRoutes && !https);
            if (!Directory.Exists(Bundle.DefaultBase)) Bundle.LockBase(Bundle.DefaultBase);
            string dir = Path.Combine(Bundle.DefaultBase, "warp-private");
            PreparePrivateDirectory(dir);
            string target = Path.Combine(dir, ProbeName + ".conf");
            int result = 5;
            using (var file = new FileStream(target, FileMode.CreateNew, FileAccess.Write))
            using (var writer = new StreamWriter(file, new UTF8Encoding(false))) writer.Write(profile);
            try
            {
                if (RunClient("/installtunnelservice \"" + target + "\"") == 0)
                {
                    using (var service = new ServiceController("AmneziaWGTunnel$" + ProbeName))
                        service.WaitForStatus(ServiceControllerStatus.Running, TimeSpan.FromSeconds(8));
                    result = ProbeEndpointTraffic(timeout, https, telegramRoutes);
                }
            }
            catch (InvalidOperationException) { result = 5; }
            catch (System.ServiceProcess.TimeoutException) { result = 5; }
            finally
            {
                RunClient("/uninstalltunnelservice " + ProbeName);
                if (!WaitForTunnelRemoval(ProbeName)) result = 12;
                else File.Delete(target);
            }
            return result;
        }

        private static bool WaitForTunnelRemoval(string name, int timeout = 5000)
        {
            var timer = Stopwatch.StartNew();
            do
            {
                try
                {
                    if (!Status(name).HasValue && !NetworkInterface.GetAllNetworkInterfaces().Any(adapter =>
                        adapter.Name.Equals(name, StringComparison.OrdinalIgnoreCase))) return true;
                }
                catch (InvalidOperationException ex)
                {
                    var error = ex.InnerException as System.ComponentModel.Win32Exception;
                    if (error == null || error.NativeErrorCode != 1072) throw;
                }
                System.Threading.Thread.Sleep(200);
            }
            while (timer.ElapsedMilliseconds < timeout);
            return false;
        }

        private static int ProbeEndpointTraffic(int timeout, bool https, bool telegramRoutes)
        {
            var routeTimer = Stopwatch.StartNew();
            NetworkInterface adapter = null;
            NetworkInterface route = null;
            IPAddress source = null;
            bool telegramRouted = false, cloudflareRouted = false;
            do
            {
                adapter = NetworkInterface.GetAllNetworkInterfaces().FirstOrDefault(item =>
                    item.Name.Equals(ProbeName, StringComparison.OrdinalIgnoreCase));
                route = Net.BestInterface(ProbeAddress);
                var cloudflareRoute = Net.BestInterface(CloudflareProbeAddress);
                telegramRouted = adapter != null && route != null && route.Id == adapter.Id;
                cloudflareRouted = adapter != null && cloudflareRoute != null && cloudflareRoute.Id == adapter.Id;
                if (https ? cloudflareRouted && (!telegramRoutes || telegramRouted) : cloudflareRouted || telegramRouted)
                {
                    source = adapter.GetIPProperties().UnicastAddresses.Select(entry => entry.Address)
                        .FirstOrDefault(address => address.AddressFamily == AddressFamily.InterNetwork);
                    if (source != null) break;
                }
                System.Threading.Thread.Sleep(200);
            }
            while (routeTimer.ElapsedMilliseconds < timeout);
            if (source == null)
            {
                if (adapter == null) return 13;
                if (!telegramRouted && !cloudflareRouted)
                    return route == null ? 14 : Net.IsVpn(route) ? 15 : 6;
                return 16;
            }
            if (https)
            {
                if (!cloudflareRouted || (telegramRoutes && !telegramRouted)) return 21;
                var response = Task.Run(() => ProbeWarpHttps(adapter, source, timeout));
                var telegramCheck = telegramRoutes ? ProbeTcp(source, ProbeAddress, timeout) : Task.FromResult(0);
                Task.WaitAll(response, telegramCheck);
                if (response.Result < 0) return 21;
                return telegramCheck.Result < 0 ? 22 : ProbeHttpsBase + response.Result;
            }
            var telegram = telegramRouted ? ProbeTcp(source, ProbeAddress, timeout) : Task.FromResult(-1);
            var cloudflare = cloudflareRouted ? ProbeTcp(source, CloudflareProbeAddress, timeout) : Task.FromResult(-1);
            Task.WaitAll(telegram, cloudflare);
            if (telegram.Result >= 0) return ProbeTcpBase + telegram.Result;
            if (cloudflare.Result >= 0) return ProbeCloudflareBase + cloudflare.Result;
            long? handshake = ReadHandshake(ProbeName);
            return handshake > 0 ? 7 : handshake == 0 ? 8 : 9;
        }

        private static async Task<int> ProbeTcp(IPAddress source, string address, int timeout)
        {
            try
            {
                using (var tcp = new TcpClient(AddressFamily.InterNetwork))
                {
                    tcp.Client.Bind(new IPEndPoint(source, 0));
                    var timer = Stopwatch.StartNew();
                    var connect = tcp.ConnectAsync(IPAddress.Parse(address), 443);
                    if (await Task.WhenAny(connect, Task.Delay(timeout)) != connect) return -1;
                    await connect;
                    return (int)Math.Min(timeout, timer.ElapsedMilliseconds);
                }
            }
            catch (SocketException) { return -1; }
        }

        internal static string ApplyGeoHideDns(string profile)
        {
            return ApplyDnsServers(profile, GeoHideDns.Servers);
        }

        internal static string ApplyDnsServers(string profile, string servers)
        {
            var entries = servers.Split(',').Select(value => value.Trim()).ToArray();
            if (entries.Length > 2 || entries.Distinct().Count() != entries.Length ||
                entries.Any(value => !DnsBenchmark.IsUdpServer(value)))
                throw new InvalidDataException("Укажите один или два разных IPv4-адреса DNS");
            var section = new Regex(@"^[ \t]*\[Interface\][ \t]*\r?$", RegexOptions.Multiline | RegexOptions.IgnoreCase);
            var allowed = new Regex(@"^[ \t]*AllowedIPs[ \t]*=[ \t]*([^#\r\n]+)(?:#[^\r\n]*)?", RegexOptions.Multiline | RegexOptions.IgnoreCase);
            if (section.Matches(profile).Count != 1 || allowed.Matches(profile).Count != 1)
                throw new InvalidDataException("DNS WARP требует один интерфейс и один набор AllowedIPs");
            profile = Regex.Replace(profile, @"^[ \t]*DNS[ \t]*=[^\n]*\n?", "", RegexOptions.Multiline | RegexOptions.IgnoreCase);
            profile = section.Replace(profile, "[Interface]\nDNS = " + string.Join(", ", entries));
            var addresses = entries.Select(value => value + "/32");
            return Validate(allowed.Replace(profile, match => "AllowedIPs = " + string.Join(", ",
                match.Groups[1].Value.Split(',').Select(value => value.Trim()).Union(addresses))));
        }

        internal static string AppOnlyProfile(string profile)
        {
            var peers = new Regex(@"^[ \t]*\[Peer\][ \t]*\r?$", RegexOptions.Multiline | RegexOptions.IgnoreCase);
            var iface = new Regex(@"^[ \t]*\[Interface\][ \t]*\r?$", RegexOptions.Multiline | RegexOptions.IgnoreCase);
            var allowed = new Regex(@"^[ \t]*AllowedIPs[ \t]*=.*$", RegexOptions.Multiline | RegexOptions.IgnoreCase);
            if (peers.Matches(profile).Count != 1 || iface.Matches(profile).Count != 1 || allowed.Matches(profile).Count != 1)
                throw new InvalidDataException();
            profile = Regex.Replace(profile, @"^[ \t]*(Table|DNS)[ \t]*=[^\n]*\n?", "", RegexOptions.Multiline | RegexOptions.IgnoreCase);
            profile = iface.Replace(profile, "[Interface]\nTable = off");
            return Validate(allowed.Replace(profile, "AllowedIPs = 0.0.0.0/0"));
        }

        private static void PreparePrivateDirectory(string dir)
        {
            string parent = Path.GetDirectoryName(dir);
            if (!Bundle.IsTrusted(parent) || (File.GetAttributes(parent) & FileAttributes.ReparsePoint) != 0)
                throw new IOException();
            var acl = new DirectorySecurity();
            acl.SetAccessRuleProtection(true, false);
            var admins = new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null);
            acl.SetOwner(admins);
            foreach (WellKnownSidType identity in new[] { WellKnownSidType.BuiltinAdministratorsSid, WellKnownSidType.LocalSystemSid })
                acl.AddAccessRule(new FileSystemAccessRule(new SecurityIdentifier(identity, null),
                    FileSystemRights.FullControl, InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit,
                    PropagationFlags.None, AccessControlType.Allow));
            if (Directory.Exists(dir))
            {
                if (!Bundle.IsTrusted(dir) || (File.GetAttributes(dir) & FileAttributes.ReparsePoint) != 0)
                    throw new IOException();
                Directory.SetAccessControl(dir, acl);
            }
            else Directory.CreateDirectory(dir, acl);
        }

        private static int RunClient(string arguments)
        {
            var start = new ProcessStartInfo(ClientPath, arguments)
            {
                UseShellExecute = false,
                CreateNoWindow = true,
                WorkingDirectory = Path.GetDirectoryName(ClientPath)
            };
            using (var process = Process.Start(start))
                return process.WaitForExit(30000) && process.ExitCode == 0 ? 0 : 6;
        }
    }

    public sealed partial class WidgetController
    {
        private string warpProfilePath;
        private bool warpBusy;
        private bool warpChecking;
        private DateTime warpCheckedAt;
        private long warpLatency = -1;
        private long? warpHandshake;
        private const string TelegramProbeAddress = "149.154.167.51";

        private void InitWarp()
        {
            string savedProfile = settings.Get("warpProfilePath");
            if (File.Exists(savedProfile))
            {
                warpProfilePath = savedProfile;
                G<TextBlock>("WarpProfile").Text = Path.GetFileName(savedProfile);
            }
            G<Button>("BtnWarpRoutes").Click += (s, e) => EditWarpRoutes();
            G<Button>("BtnWarpApps").Click += (s, e) => EditWarpApps();
            G<Button>("BtnWarpCheck").Click += async (s, e) => await CheckWarp(true);
            G<Button>("BtnWarpCheckOpenAI").Click += async (s, e) => await CheckOpenAIRoutes();
            var geoHide = G<CheckBox>("ChkWarpGeoHide");
            geoHide.IsChecked = settings.GetBool("warpGeoHide");
            RoutedEventHandler saveGeoHide = (s, e) =>
            {
                settings.SetBool("warpGeoHide", geoHide.IsChecked == true);
                if (geoHide.IsChecked == true) settings.Set("warpCustomDns", "");
            };
            geoHide.Checked += saveGeoHide;
            geoHide.Unchecked += saveGeoHide;
            G<Button>("BtnWarpDns").Click += (s, e) => ShowDnsBenchmark();
            G<Button>("BtnWarpInstall").Click += async (s, e) => await InstallWarp();
            G<Button>("BtnWarpStopAmneziaDriver").Click += async (s, e) => await StopAmneziaWarpDriver();
            G<Button>("BtnWarpRestoreAmnezia").Click += async (s, e) => await RestoreAmneziaVpn();
            G<Button>("BtnWarpEndpoint").Click += (s, e) =>
            {
                if (warpBusy || warpProfilePath == null || WarpTunnel.Status().HasValue) return;
                string endpoint = ChooseWarpEndpoint("Применить");
                if (endpoint == null) return;
                try
                {
                    WarpTunnel.OverrideEndpoint(WarpTunnel.ReadProfile(warpProfilePath), endpoint);
                    settings.Set("warpEndpoint", endpoint);
                    RefreshWarp();
                    Toast("Сервер изменён · подключите WARP");
                }
                catch { Toast("Этот профиль не поддерживает смену сервера"); }
            };
            G<Button>("BtnWarpImport").Click += (s, e) =>
            {
                if (warpBusy) return;
                var dialog = new Microsoft.Win32.OpenFileDialog
                {
                    Filter = "Профиль AmneziaWG (*.conf)|*.conf",
                    CheckFileExists = true
                };
                if (dialog.ShowDialog(win) != true) return;
                try
                {
                    WarpTunnel.ReadProfile(dialog.FileName);
                    warpProfilePath = dialog.FileName;
                    settings.Set("warpProfilePath", warpProfilePath);
                    settings.Set("warpEndpoint", "");
                    G<TextBlock>("WarpProfile").Text = Path.GetFileName(dialog.FileName);
                    RefreshWarp();
                }
                catch (InvalidDataException ex) { Toast(ex.Message); }
                catch (IOException) { Toast("Не удалось прочитать .conf."); }
                catch (UnauthorizedAccessException) { Toast("Нет доступа к .conf."); }
            };
            G<Button>("BtnWarpToggle").Click += async (s, e) => await ToggleWarp();
            G<Button>("BtnWarpGenerate").Click += async (s, e) => await GenerateWarp();
            G<Button>("BtnWarpAutoPick").Click += async (s, e) => await AutoPickWarp();
            RefreshWarp();
        }

        private sealed class WarpEgress
        {
            internal string Route, Country, Warp, Error;
            internal IPAddress Address;
            internal bool IsForeignWarp
            {
                get { return Route == "WARP" && (Warp == "on" || Warp == "plus") && Address != null &&
                    Country != null && Country != "RU" && Country != "XX" && Country != "ZZ" && Country != "T1"; }
            }
            public override string ToString()
            {
                return Route + " · " + (Error ?? (Address + " · " + Country + " · warp=" + Warp));
            }
        }

        private static WarpEgress ParseWarpEgress(string route, string body)
        {
            var location = Regex.Match(body, @"(?m)^loc=([A-Z]{2})\r?$");
            var warp = Regex.Match(body, @"(?m)^warp=(on|off|plus)\r?$");
            var address = Regex.Match(body, @"(?m)^ip=([^\r\n]+)\r?$");
            IPAddress ip;
            if (!location.Success || !warp.Success || !address.Success || !IPAddress.TryParse(address.Groups[1].Value, out ip))
                return new WarpEgress { Route = route, Error = "ответ без данных об IP, стране или WARP" };
            return new WarpEgress { Route = route, Country = location.Groups[1].Value, Warp = warp.Groups[1].Value, Address = ip };
        }

        private static WarpEgress CheckCloudflareEgress(int timeout, System.Threading.CancellationToken cancellation)
        {
            const string address = "1.1.1.1";
            var adapter = Net.BestInterface(address);
            string route = adapter == null ? "маршрут неизвестен"
                : adapter.Name.Equals(WarpTunnel.Name, StringComparison.OrdinalIgnoreCase) ? "WARP"
                : Net.IsVpn(adapter) ? "VPN" : "напрямую";
            try
            {
                var request = (HttpWebRequest)WebRequest.Create("https://" + address + "/cdn-cgi/trace");
                request.Proxy = null;
                request.AllowAutoRedirect = false;
                request.Timeout = request.ReadWriteTimeout = timeout;
                using (cancellation.Register(request.Abort))
                using (var deadline = new System.Threading.Timer(_ => request.Abort(), null, timeout, System.Threading.Timeout.Infinite))
                using (var response = (HttpWebResponse)request.GetResponse())
                using (var reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8))
                {
                    var buffer = new char[4097];
                    int count = reader.ReadBlock(buffer, 0, buffer.Length);
                    return count == buffer.Length ? new WarpEgress { Route = route, Error = "ответ слишком большой" }
                        : ParseWarpEgress(route, new string(buffer, 0, count));
                }
            }
            catch (WebException ex)
            {
                var response = ex.Response as HttpWebResponse;
                if (response == null) return new WarpEgress { Route = route,
                    Error = ex.Status == WebExceptionStatus.RequestCanceled ? "таймаут" : ex.Status.ToString() };
                using (response) return new WarpEgress { Route = route, Error = "HTTP " + (int)response.StatusCode };
            }
            catch (IOException) { return new WarpEgress { Route = route, Error = "ошибка чтения" }; }
        }

        private static readonly string[] OpenAIProbeHosts =
            { "chatgpt.com", "ws.chatgpt.com", "api.openai.com", "auth.openai.com", "cdn.oaistatic.com" };

        private async Task CheckOpenAIRoutes()
        {
            var button = G<Button>("BtnWarpCheckOpenAI");
            button.IsEnabled = false;
            bool warpActive = WarpTunnel.Status() == ServiceControllerStatus.Running && !WarpAppsOnly;
            bool local = serviceDns.Running;
            string dns = !warpActive ? "" : settings.Get("warpCustomDns");
            if (warpActive && dns.Length == 0 && settings.GetBool("warpGeoHide")) dns = GeoHideDns.Servers;
            string[] servers = dns.Split(',').Select(item => item.Trim()).Where(DnsBenchmark.IsUdpServer).ToArray();
            int timeout = ProbeTimeoutMs;
            Func<string, IPAddress[]> systemDns = host =>
            {
                try
                {
                    var dnsTask = Dns.GetHostAddressesAsync(host);
                    return dnsTask.Wait(timeout) ? dnsTask.Result : new IPAddress[0];
                }
                catch (AggregateException) { return new IPAddress[0]; }
            };
            Func<string, IPAddress[]> selectedDns = host => local
                ? GeoHideDns.ResolveUdp(host, timeout, "127.0.0.1", ServiceDnsProxy.Port)
                : servers.SelectMany(server => GeoHideDns.ResolveUdp(host, timeout, server)).Distinct().ToArray();
            string selectedName = local ? "Локальный SmartDNS" : "Выбранный DNS WARP";
            try
            {
                var system = Task.Run(() => DnsBenchmark.CheckServices(systemDns, timeout, System.Threading.CancellationToken.None));
                var selected = local || servers.Length > 0
                    ? Task.Run(() => DnsBenchmark.CheckServices(selectedDns, timeout, System.Threading.CancellationToken.None))
                    : Task.FromResult<DnsBenchmark.Result>(null);
                await Task.WhenAll(system, selected);
                var dialog = WidgetModal("Проверка ChatGPT и Gemini", 460);
                var panel = ModalBody(dialog);
                var report = new List<string>();
                var checks = new[] { Tuple.Create("Системный DNS", system.Result), Tuple.Create(selectedName, selected.Result) };
                foreach (var check in checks.Where(item => item.Item2 != null))
                {
                    panel.Children.Add(new TextBlock { Text = check.Item1, Foreground = Muted, Margin = new Thickness(0, 6, 0, 2) });
                    report.Add(check.Item1);
                    var row = check.Item2;
                    foreach (int index in new[] { 2, 4 })
                    {
                        var probe = row.Web[index];
                        string outcome = probe == null ? "Нет IPv4 для HTTPS"
                            : index == 2 ? ChatGptWebLabel(row) : DnsWebLabel(probe);
                        string line = (index == 2 ? "ChatGPT" : "Gemini") + " · " + outcome;
                        if (probe != null && probe.Route.Length > 0) line += " · " + probe.Route;
                        report.Add(line);
                        panel.Children.Add(new TextBlock { Text = line,
                            Foreground = DnsBenchmark.ServiceAvailable(row, index) ? Text : Amber,
                            TextTrimming = TextTrimming.CharacterEllipsis, ToolTip = line });
                    }
                }
                var copy = new Button { Content = "Экспорт .txt", Style = (Style)win.FindResource("Btn"),
                    HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(0, 8, 0, 0) };
                copy.Click += (s, e) =>
                {
                    if (ExportReport(string.Join(Environment.NewLine, report), "smartdns", dialog))
                        copy.Content = "Сохранено";
                };
                panel.Children.Add(copy);
                ShowWidgetModal(dialog, panel);
            }
            finally { button.IsEnabled = true; }
        }

        private async Task CheckWarp(bool manual = false)
        {
            if (warpBusy || warpChecking) return;
            var check = G<Button>("BtnWarpCheck");
            var status = G<TextBlock>("WarpCheckStatus");
            warpChecking = true;
            long latency = -1;
            long? handshake = null;
            string result = "Не удалось проверить маршрут WARP", counters = "";
            var traffic = G<TextBlock>("WarpProbeTraffic");
            if (manual) check.IsEnabled = false;
            NetworkInterface adapter = null;
            IPInterfaceStatistics before = null;
            try
            {
                if (WarpTunnel.Status() != ServiceControllerStatus.Running)
                {
                    result = "Служба WARP не запущена";
                    return;
                }
                handshake = await Task.Run(() => WarpTunnel.ReadHandshake());
                adapter = NetworkInterface.GetAllNetworkInterfaces().FirstOrDefault(n => n.Name == WarpTunnel.Name);
                if (adapter == null)
                {
                    result = "Адаптер WARP отсутствует";
                    return;
                }
                string target = WarpAppsOnly ? TelegramProbeAddress
                    : new[] { TelegramProbeAddress, "1.1.1.1" }.FirstOrDefault(address =>
                    {
                        var route = Net.BestInterface(address);
                        return route != null && route.Id == adapter.Id;
                    });
                if (target == null)
                {
                    result = "Контрольные адреса вне маршрутов WARP";
                    return;
                }
                string targetName = target == TelegramProbeAddress ? "Telegram" : "Cloudflare";
                before = adapter.GetIPStatistics();
                using (var tcp = new TcpClient(AddressFamily.InterNetwork))
                {
                    var source = adapter.GetIPProperties().UnicastAddresses.Select(a => a.Address)
                        .First(a => a.AddressFamily == AddressFamily.InterNetwork);
                    tcp.Client.Bind(new IPEndPoint(source, 0));
                    var timer = Stopwatch.StartNew();
                    Task connect = tcp.ConnectAsync(IPAddress.Parse(target), 443);
                    bool answered = await Task.WhenAny(connect, Task.Delay(ProbeTimeoutMs)) == connect;
                    if (answered) await connect;
                    if (answered && WarpTunnel.Status() == ServiceControllerStatus.Running)
                        latency = timer.ElapsedMilliseconds;
                    result = latency >= 0 ? targetName + " · TCP " + latency + " мс"
                        : targetName + " · TCP без ответа";
                }
            }
            catch (SocketException) { result = "TCP не подключился"; }
            catch { result = "Не удалось проверить маршрут WARP"; }
            finally
            {
                if (before != null)
                {
                    try
                    {
                        var after = adapter.GetIPStatistics();
                        counters = "За время TCP-теста · ↓ " + Math.Max(0, after.BytesReceived - before.BytesReceived) +
                            " Б  ↑ " + Math.Max(0, after.BytesSent - before.BytesSent) + " Б";
                    }
                    catch (NetworkInformationException) { counters = "Счётчики адаптера недоступны"; }
                }
                warpLatency = latency;
                warpHandshake = handshake;
                status.Text = result;
                traffic.Text = counters;
                traffic.Visibility = counters.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
                warpChecking = false;
                warpCheckedAt = DateTime.UtcNow;
                check.IsEnabled = true;
                RefreshWarp();
            }
        }

        private string HandshakeStatus()
        {
            if (!warpHandshake.HasValue) return "Нет данных о рукопожатии";
            if (warpHandshake.Value < 0) return "Для проверки нужны права администратора";
            if (warpHandshake.Value == 0) return "Рукопожатия ещё не было";
            long age = Math.Max(0, DateTimeOffset.UtcNow.ToUnixTimeSeconds() - warpHandshake.Value);
            return "Рукопожатие · " + age + " с назад";
        }

        private static string RouteLabel(string routes)
        {
            if (string.IsNullOrEmpty(routes)) return "Из профиля .conf";
            if (routes == "telegram") return "Telegram · 9 подсетей IPv4";
            if (routes == WarpTunnel.FullIPv4) return "Весь IPv4 через WARP";
            if (routes.StartsWith(WarpTunnel.FullIPv4 + ":", StringComparison.Ordinal))
                return "Весь IPv4 · исключений " + routes.Split(',').Length;
            if (routes.StartsWith("direct:", StringComparison.Ordinal)) return "Напрямую · " + routes.Split(',').Length;
            return "Свои маршруты · " + routes.Split(',').Length;
        }

        private enum WarpRouteMode { Profile, Telegram, Custom, Direct, FullIPv4 }

        private void EditWarpRoutes()
        {
            if (warpBusy) return;
            string saved = (shotPath != null ? Program.Arg(args, "--shot-routes") : null) ?? settings.Get("warpRoutes");
            var dialog = WidgetModal("Маршруты WARP", 536);
            var panel = ModalBody(dialog);
            var enabled = WarpSwitch("Правила по адресам", !settings.GetBool("warpRoutesOff"));
            panel.Children.Add(enabled);
            bool savedDirect = !string.IsNullOrEmpty(saved) && saved.StartsWith("direct:", StringComparison.Ordinal);
            bool savedFull = saved == WarpTunnel.FullIPv4 || saved.StartsWith(WarpTunnel.FullIPv4 + ":", StringComparison.Ordinal);
            WarpRouteMode mode = string.IsNullOrEmpty(saved) ? WarpRouteMode.Profile : saved == "telegram" ? WarpRouteMode.Telegram
                : savedFull ? WarpRouteMode.FullIPv4 : savedDirect ? WarpRouteMode.Direct : WarpRouteMode.Custom;
            var tabs = new UniformGrid { Rows = 1, Margin = new Thickness(0, 0, 0, 12) };
            var options = new[] { "Из профиля", "Telegram", "Через WARP", "Напрямую", "Весь IPv4" };
            var modeButtons = new Button[options.Length];
            for (int i = 0; i < options.Length; i++)
            {
                var button = new Button { Content = options[i], Style = (Style)win.FindResource("Btn"),
                    Padding = new Thickness(4, 7, 4, 7), Margin = new Thickness(0, 0, 4, 0) };
                tabs.Children.Add(button);
                modeButtons[i] = button;
            }
            panel.Children.Add(tabs);
            var description = new TextBlock { Foreground = Muted, Margin = new Thickness(0, 0, 0, 10) };
            panel.Children.Add(description);
            var importTachyon = new Button { Content = "Наборы Tachyon…", Style = (Style)win.FindResource("Btn"),
                HorizontalAlignment = HorizontalAlignment.Left, Margin = new Thickness(0, 0, 0, 10) };
            panel.Children.Add(importTachyon);
            var throughWarp = new List<string>();
            var direct = new List<string>();
            var fullExclusions = new List<string>();
            Func<List<string>> currentEntries = () => mode == WarpRouteMode.FullIPv4 ? fullExclusions
                : mode == WarpRouteMode.Direct ? direct : throughWarp;
            var entries = currentEntries();
            string storedEntries = savedFull && saved.Length > WarpTunnel.FullIPv4.Length ? saved.Substring(WarpTunnel.FullIPv4.Length + 1)
                : savedDirect ? saved.Substring(7) : mode == WarpRouteMode.Custom ? saved : "";
            if (storedEntries.Length > 0) entries.AddRange(storedEntries.Split(',').Select(x => x.Trim()));
            var filterBox = new TextBox { Style = (Style)win.FindResource("Input"), Height = 30,
                ToolTip = "Поиск по текущему списку", MinWidth = 130 };
            var toolbar = new DockPanel { Margin = new Thickness(0, 0, 0, 6) };
            var paste = new Button { Content = "Вставить", Style = (Style)win.FindResource("Btn"),
                ToolTip = "Добавить домены и подсети из буфера", Margin = new Thickness(6, 0, 0, 0) };
            DockPanel.SetDock(paste, Dock.Right);
            toolbar.Children.Add(paste);
            var filterField = new Grid();
            filterField.Children.Add(filterBox);
            var filterPlaceholder = new TextBlock { Text = "Найти маршрут", Foreground = Muted,
                VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(10, 0, 0, 0), IsHitTestVisible = false };
            filterField.Children.Add(filterPlaceholder);
            toolbar.Children.Add(filterField);
            panel.Children.Add(toolbar);
            var geoSource = new TextBlock { Text = "GeoIP · DB-IP Lite · CC BY 4.0", Foreground = Muted, FontSize = 10,
                Margin = new Thickness(0, 0, 0, 5), ToolTip = "https://db-ip.com/db/download/ip-to-country-lite" };
            panel.Children.Add(geoSource);
            int rowLimit = 60;
            var rows = new StackPanel();
            var scroll = new ScrollViewer { Content = rows, MaxHeight = 244, VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
            var listFrame = new Border { Child = scroll, BorderBrush = Line, BorderThickness = new Thickness(1),
                Background = B("#181A20"), CornerRadius = new CornerRadius(8), Padding = new Thickness(4) };
            panel.Children.Add(listFrame);
            var addRow = new DockPanel { Margin = new System.Windows.Thickness(0, 8, 0, 0) };
            var add = new Button { Content = "Добавить", Style = (System.Windows.Style)win.FindResource("Btn"),
                Margin = new System.Windows.Thickness(8, 0, 0, 0) };
            DockPanel.SetDock(add, Dock.Right);
            addRow.Children.Add(add);
            var input = new TextBox
            {
                Style = (System.Windows.Style)win.FindResource("Input"), Height = 32,
                ToolTip = "Домены раскрываются в IP через DNS при подключении."
            };
            var field = new Grid();
            field.Children.Add(input);
            var placeholder = new TextBlock { Text = "Домен, IP или CIDR", Foreground = Muted, IsHitTestVisible = false,
                Margin = new Thickness(10, 0, 0, 0), VerticalAlignment = VerticalAlignment.Center };
            field.Children.Add(placeholder);
            input.TextChanged += (s, e) => placeholder.Visibility = input.Text.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
            addRow.Children.Add(field);
            panel.Children.Add(addRow);
            var hint = new TextBlock { Foreground = Muted, Margin = new System.Windows.Thickness(0, 8, 0, 0),
                TextTrimming = System.Windows.TextTrimming.CharacterEllipsis };
            panel.Children.Add(hint);
            var buttons = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = System.Windows.HorizontalAlignment.Right,
                Margin = new System.Windows.Thickness(0, 16, 0, 0) };
            var cancel = new Button { Content = "Отмена", IsCancel = true, Style = (System.Windows.Style)win.FindResource("Btn") };
            var apply = new Button { Content = "Сохранить", IsDefault = true, Style = (System.Windows.Style)win.FindResource("PrimaryBtn"),
                Margin = new System.Windows.Thickness(8, 0, 0, 0) };
            buttons.Children.Add(cancel);
            buttons.Children.Add(apply);
            panel.Children.Add(buttons);
            string routes = "";
            Action validate = () =>
            {
                try
                {
                    routes = mode == WarpRouteMode.Profile ? "" : mode == WarpRouteMode.Telegram ? "telegram"
                        : mode == WarpRouteMode.FullIPv4 && entries.Count == 0 ? WarpTunnel.FullIPv4
                        : WarpTunnel.NormalizeRouteEntries(string.Join(", ", entries));
                    if (mode == WarpRouteMode.FullIPv4 && entries.Count > 0) routes = WarpTunnel.FullIPv4 + ":" + routes;
                    if (mode == WarpRouteMode.Direct) routes = "direct:" + routes;
                    hint.Text = mode == WarpRouteMode.FullIPv4 ? "Исключений IPv4 · " + entries.Count
                        : mode == WarpRouteMode.Direct ? entries.Count + " исключений из маршрутов профиля"
                        : mode == WarpRouteMode.Custom ? entries.Count + " адресов через WARP" : "Изменения вступят в силу при подключении.";
                    hint.Foreground = Muted;
                    apply.IsEnabled = true;
                }
                catch (InvalidDataException)
                {
                    hint.Text = "Добавьте домен, IP или подсеть.";
                    hint.Foreground = Muted;
                    apply.IsEnabled = false;
                }
            };
            Action refresh = null;
            refresh = () =>
            {
                bool editing = mode == WarpRouteMode.Custom || mode == WarpRouteMode.Direct || mode == WarpRouteMode.FullIPv4;
                for (int i = 0; i < options.Length; i++)
                {
                    bool selected = (WarpRouteMode)i == mode;
                    modeButtons[i].Background = selected ? Blue : B("#373942");
                    modeButtons[i].Foreground = selected ? B("#101820") : Text;
                }
                description.Text = mode == WarpRouteMode.Direct ? "Адреса из списка обходят туннель WARP."
                    : mode == WarpRouteMode.Custom ? "Только адреса из списка идут через WARP."
                    : mode == WarpRouteMode.Telegram ? "Через WARP идут IPv4-подсети Telegram."
                    : mode == WarpRouteMode.FullIPv4 ? "IPv4 через WARP · исключения из списка идут напрямую."
                    : "Используются маршруты из выбранного файла .conf.";
                importTachyon.Content = mode == WarpRouteMode.FullIPv4 ? "Исключения Tachyon…" : "Наборы Tachyon…";
                importTachyon.Visibility = editing ? Visibility.Visible : Visibility.Collapsed;
                addRow.Visibility = editing ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;
                listFrame.Visibility = editing || mode == WarpRouteMode.Telegram ? Visibility.Visible : Visibility.Collapsed;
                geoSource.Visibility = toolbar.Visibility = listFrame.Visibility;
                paste.Visibility = editing ? Visibility.Visible : Visibility.Collapsed;
                rows.Children.Clear();
                string filterText = filterBox.Text.Trim();
                var shown = (editing ? entries.ToArray() : WarpTunnel.TelegramRoutes.Split(',').Select(x => x.Trim()).ToArray())
                    .Where(value => value.IndexOf(filterText, StringComparison.OrdinalIgnoreCase) >= 0).ToArray();
                if (shown.Length == 0)
                    rows.Children.Add(new TextBlock { Text = filterText.Length == 0 ? "Список пуст" : "Совпадений нет",
                        Foreground = Muted, Margin = new Thickness(9) });
                foreach (string subnet in shown.Take(rowLimit))
                {
                    var row = new DockPanel { Margin = new System.Windows.Thickness(0, 0, 5, 3) };
                    if (editing)
                    {
                        var remove = new Button { Content = "Удалить", Style = (System.Windows.Style)win.FindResource("Btn"),
                            ToolTip = "Удалить " + subnet };
                        remove.Click += (s, e) => { entries.Remove(subnet); refresh(); };
                        DockPanel.SetDock(remove, Dock.Right);
                        row.Children.Add(remove);
                    }
                    var badge = new Image { Width = 18, Height = 16, Margin = new Thickness(5, 0, 7, 0) };
                    DockPanel.SetDock(badge, Dock.Left);
                    row.Children.Add(badge);
                    var kind = new TextBlock { Foreground = Muted, FontSize = 10.5, Margin = new Thickness(5, 0, 8, 0),
                        VerticalAlignment = VerticalAlignment.Center };
                    DockPanel.SetDock(kind, Dock.Right);
                    row.Children.Add(kind);
                    IPAddress address;
                    if (IPAddress.TryParse(subnet.Split('/')[0], out address))
                    {
                        kind.Text = address.AddressFamily == AddressFamily.InterNetwork ? "IPv4" : "IPv6";
                        if (shotPath == null) LoadRouteCountry(address, badge, kind);
                    }
                    else
                    {
                        kind.Text = "Домен";
                        if (shotPath == null) QueueDomainIcon(subnet, badge);
                    }
                    row.Children.Add(new TextBlock { Text = subnet, TextTrimming = TextTrimming.CharacterEllipsis,
                        VerticalAlignment = VerticalAlignment.Center, Padding = new Thickness(0, 6, 0, 6), ToolTip = subnet });
                    rows.Children.Add(new Border { Child = row, BorderBrush = Line, BorderThickness = new Thickness(0, 0, 0, 1) });
                }
                if (shown.Length > rowLimit)
                {
                    var more = new Button { Content = "Показать ещё · " + (shown.Length - rowLimit),
                        Style = (Style)win.FindResource("Btn"), Margin = new Thickness(4) };
                    more.Click += (s, e) => { rowLimit += 60; refresh(); };
                    rows.Children.Add(more);
                }
                validate();
            };
            filterBox.TextChanged += (s, e) =>
            {
                filterPlaceholder.Visibility = filterBox.Text.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
                rowLimit = 60;
                refresh();
                scroll.ScrollToTop();
            };
            Action<string> addEntries = value =>
            {
                try
                {
                    string normalized = WarpTunnel.NormalizeRouteEntries(string.Join(", ", entries) + ", " + value);
                    entries.Clear();
                    entries.AddRange(normalized.Split(',').Select(x => x.Trim()));
                    input.Clear();
                    refresh();
                    input.Focus();
                }
                catch (InvalidDataException) { hint.Text = "Проверьте IP или CIDR в поле добавления."; hint.Foreground = Red; }
            };
            add.Click += (s, e) => addEntries(input.Text);
            paste.Click += (s, e) =>
            {
                try
                {
                    string clipboard = Clipboard.GetText();
                    if (!string.IsNullOrWhiteSpace(clipboard)) addEntries(clipboard);
                }
                catch (System.Runtime.InteropServices.ExternalException) { hint.Text = "Буфер обмена недоступен"; hint.Foreground = Red; }
            };
            importTachyon.Click += async (s, e) =>
            {
                importTachyon.IsEnabled = false;
                try
                {
                    var destination = entries;
                    var selected = await ChooseWarpTachyon(dialog, mode);
                    if (selected == null || !dialog.IsVisible) return;
                    if (!MergeWarpSubnets(destination, selected))
                    {
                        hint.Text = "Лимит · " + WarpTunnel.MaxRoutes + " записей. Выберите меньше наборов.";
                        hint.Foreground = Red;
                        return;
                    }
                    refresh();
                }
                catch (InvalidDataException ex)
                {
                    hint.Text = ex.Message;
                    hint.Foreground = Red;
                }
                catch
                {
                    hint.Text = "Не удалось загрузить наборы Tachyon";
                    hint.Foreground = Red;
                }
                finally { importTachyon.IsEnabled = true; }
            };
            input.PreviewKeyDown += (s, e) =>
            {
                if (e.Key != System.Windows.Input.Key.Enter) return;
                e.Handled = true;
                addEntries(input.Text);
            };
            for (int i = 0; i < modeButtons.Length; i++)
            {
                var selectedMode = (WarpRouteMode)i;
                modeButtons[i].Click += (s, e) => { mode = selectedMode; entries = currentEntries(); refresh(); };
            }
            apply.Click += (s, e) => dialog.DialogResult = true;
            refresh();
            if (!ShowWidgetModal(dialog, panel)) return;
            settings.Set("warpRoutes", routes);
            settings.SetBool("warpRoutesOff", enabled.IsChecked != true);
            RefreshWarp();
        }

        private static async void LoadRouteCountry(IPAddress address, Image image, TextBlock kind)
        {
            try
            {
                string code = await WarpRouteInfo.Country(address);
                if (code == null) return;
                kind.Text += " · " + code;
                kind.ToolTip = "Страна первого IP по базе DB-IP Lite";
                image.Source = await WarpRouteInfo.Flag(code);
            }
            catch { }
        }

        private static void QueueDomainIcon(string host, Image image)
        {
            if (image.IsVisible)
            {
                LoadRouteDomainIcon(host, image);
                return;
            }
            DependencyPropertyChangedEventHandler ready = null;
            ready = (sender, args) =>
            {
                if (!image.IsVisible) return;
                image.IsVisibleChanged -= ready;
                LoadRouteDomainIcon(host, image);
            };
            image.IsVisibleChanged += ready;
        }

        private static async void LoadRouteDomainIcon(string host, Image image)
        {
            try
            {
                var icon = await WarpRouteInfo.DomainIcon(host);
                if (icon != null) image.Source = icon;
            }
            catch { }
        }

        private static bool MergeWarpSubnets(List<string> destination, string[] selected)
        {
            var combined = destination.Concat(selected).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
            if (combined.Length > WarpTunnel.MaxRoutes) return false;
            string normalized = WarpTunnel.NormalizeRouteEntries(string.Join(", ", combined));
            destination.Clear();
            destination.AddRange(normalized.Split(',').Select(value => value.Trim()));
            return true;
        }

        private static bool TachyonMatchesWarpDirection(TachyonEntry entry, bool direct)
        {
            return (entry.Has("subnets") || entry.Has("domains")) &&
                entry.recommended_action == (direct ? "direct" : "proxy");
        }

        private static void AddWarpTachyonServiceHosts(string id, HashSet<string> result)
        {
            if (id != "openai" && id != "ai_all") return;
            // The upstream plaintext list contains domain suffixes. DNS lookups need concrete hostnames.
            result.UnionWith(OpenAIProbeHosts);
            result.UnionWith(new[]
            {
                "chat.openai.com", "desktop.chat.openai.com", "platform.openai.com", "cdn.platform.openai.com",
                "auth0.openai.com", "setup.auth.openai.com", "files.oaiusercontent.com",
                "challenges.cloudflare.com", "cdn.openaimerge.com", "tcr9i.chat.openai.com"
            });
        }

        private async Task<string[]> ChooseWarpTachyon(Window owner, WarpRouteMode mode)
        {
            int timeout = ProbeTimeoutMs;
            var catalog = await Task.Run(() => LoadTachyonCatalog(timeout));
            if (!owner.IsVisible) return null;
            bool direct = mode == WarpRouteMode.Direct || mode == WarpRouteMode.FullIPv4;
            var eligible = catalog.Where(entry => TachyonMatchesWarpDirection(entry, direct)).ToArray();
            string scope = (direct ? "Напрямую · Direct" : "Через WARP · VPN / Proxy") +
                " · до " + WarpTunnel.MaxRoutes + " записей";
            var chosen = ChooseTachyonSets(eligible, new HashSet<string>(StringComparer.Ordinal), owner, scope, true);
            if (chosen == null || chosen.Length == 0) return null;
            return await Task.Run(() =>
            {
                var checksums = Encoding.UTF8.GetString(FetchTachyon("sha256sums.txt", timeout));
                var result = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                foreach (var entry in chosen)
                {
                    if (entry.RuleCount() > WarpTunnel.MaxRoutes)
                        throw new InvalidDataException("Набор превышает лимит · " + (entry.title ?? entry.id).Split('—')[0].Trim());
                    try
                    {
                        if (entry.Has("subnets"))
                            AddTachyonEntries("subnets/" + entry.id + ".lst", checksums, result, ListTools.IpExclude, timeout);
                        if (entry.Has("domains"))
                            AddTachyonEntries("domains/" + entry.id + ".lst", checksums, result, ListTools.General, timeout);
                        AddWarpTachyonServiceHosts(entry.id, result);
                    }
                    catch (InvalidDataException)
                    {
                        throw new InvalidDataException("Не удалось проверить файл набора · " + entry.id);
                    }
                    if (result.Count > WarpTunnel.MaxRoutes)
                        throw new InvalidDataException("Лимит · " + WarpTunnel.MaxRoutes + " записей. Выберите меньше наборов.");
                }
                if (result.Count == 0) throw new InvalidDataException("В выбранных наборах нет подходящих маршрутов");
                return result.OrderBy(value => value).ToArray();
            });
        }

        private void CaptureWarpModal(Window dialog, Border frame)
        {
            if (shotPath != null)
            {
                dialog.Loaded += (s, e) => dialog.Dispatcher.BeginInvoke(new Action(() =>
                {
                    frame.UpdateLayout();
                    var bitmap = new RenderTargetBitmap((int)frame.ActualWidth, (int)frame.ActualHeight, 96, 96, PixelFormats.Pbgra32);
                    bitmap.Render(frame);
                    var png = new PngBitmapEncoder();
                    png.Frames.Add(BitmapFrame.Create(bitmap));
                    using (var output = File.Create(shotPath)) png.Save(output);
                    dialog.Close();
                }));
            }
        }

        private Border ModalFrame(FrameworkElement content)
        {
            return new Border { Child = content, Background = B("#242730"), BorderBrush = B("#65748B"),
                BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(12) };
        }

        private Window WidgetModal(string title, double width)
        {
            return new Window
            {
                Owner = win, Title = title, Width = width, SizeToContent = SizeToContent.Height,
                WindowStartupLocation = WindowStartupLocation.CenterOwner, WindowStyle = WindowStyle.None,
                ResizeMode = ResizeMode.NoResize, ShowInTaskbar = false, AllowsTransparency = true, Background = Brushes.Transparent,
                Foreground = Brushes.White
            };
        }

        private StackPanel ModalBody(Window dialog, string description = null)
        {
            var panel = new StackPanel { Margin = new Thickness(20) };
            var header = new DockPanel { Margin = new Thickness(0, 0, 0, 10), Background = Brushes.Transparent };
            header.MouseLeftButtonDown += (s, e) =>
            {
                if (e.ButtonState == System.Windows.Input.MouseButtonState.Pressed)
                    dialog.DragMove();
            };
            var closeIcon = new System.Windows.Shapes.Path
            {
                Data = Geometry.Parse("M 1,1 L 9,9 M 9,1 L 1,9"), Stroke = Text, StrokeThickness = 1.4,
                StrokeStartLineCap = PenLineCap.Round, StrokeEndLineCap = PenLineCap.Round
            };
            var close = new Button { Content = closeIcon, Width = 30, Height = 30, Padding = new Thickness(0),
                Style = (Style)win.FindResource("Btn"), ToolTip = "Закрыть" };
            System.Windows.Automation.AutomationProperties.SetName(close, "Закрыть");
            DockPanel.SetDock(close, Dock.Right);
            close.Click += (s, e) => dialog.Close();
            header.Children.Add(close);
            header.Children.Add(new TextBlock { Text = dialog.Title, FontSize = 18, FontWeight = FontWeights.SemiBold,
                VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 0, 8, 0) });
            panel.Children.Add(header);
            if (description != null)
                panel.Children.Add(new TextBlock { Text = description, Foreground = Muted, TextWrapping = TextWrapping.Wrap,
                    Margin = new Thickness(0, 0, 0, 12) });
            return panel;
        }

        private ListBox ModalOptions()
        {
            var rowStyle = new Style(typeof(ListBoxItem));
            rowStyle.Setters.Add(new Setter(Control.PaddingProperty, new Thickness(9, 5, 9, 5)));
            rowStyle.Setters.Add(new Setter(Control.HorizontalContentAlignmentProperty, HorizontalAlignment.Stretch));
            return new ListBox { Background = B("#171A22"), Foreground = Brushes.White, BorderBrush = B("#525B6D"),
                BorderThickness = new Thickness(1), MaxHeight = 210, ItemContainerStyle = rowStyle };
        }

        private bool ShowWidgetModal(Window dialog, StackPanel panel)
        {
            var frame = ModalFrame(panel);
            dialog.Content = frame;
            CaptureWarpModal(dialog, frame);
            return dialog.ShowDialog() == true;
        }

        private static readonly string[] WarpServerCandidates =
            new[] { "8.34.70.6" }.Concat(WarpTunnel.WarpGenerationPrefixes.Select(prefix => prefix + ".1")).ToArray();
        private static readonly int[] RecommendedWarpPorts = { 2408, 500, 4500 };
        private static readonly int[] RecommendedWarpMtus = { 1280, 1360 };

        private string warpPickReport;

        private static int[] WarpTrialValues(string input, int minimum, int maximum)
        {
            var values = new List<int>();
            foreach (string part in input.Split(new[] { ',', ' ', ';' }, StringSplitOptions.RemoveEmptyEntries))
            {
                int value;
                if (!int.TryParse(part, out value) || value < minimum || value > maximum)
                    throw new FormatException("Допустимый диапазон: " + minimum + "–" + maximum);
                if (!values.Contains(value)) values.Add(value);
            }
            if (values.Count > 2) throw new FormatException("Введите до двух значений.");
            return values.ToArray();
        }

        private ComboBox WarpTrialOptions(StackPanel panel, string label, int[] suggested, string modeKey, TextBox input)
        {
            var row = new DockPanel { Margin = new Thickness(0, 5, 0, 0) };
            var mode = new ComboBox { Width = 205, ItemsSource = new[] {
                "Авто · " + string.Join(", ", suggested), "Из профиля", "Вручную" } };
            int saved;
            mode.SelectedIndex = int.TryParse(settings.Get(modeKey), out saved) && saved >= 0 && saved <= 2 ? saved : 0;
            DockPanel.SetDock(mode, Dock.Right);
            row.Children.Add(mode);
            row.Children.Add(new TextBlock { Text = label, VerticalAlignment = VerticalAlignment.Center });
            panel.Children.Add(row);
            panel.Children.Add(input);
            Action render = () => input.Visibility = mode.SelectedIndex == 2 ? Visibility.Visible : Visibility.Collapsed;
            mode.SelectionChanged += (sender, args) => render();
            render();
            return mode;
        }

        private static string WarpTrialProfile(string profile, int port, int mtu)
        {
            if (port != 0)
                profile = Regex.Replace(profile, @"(?im)^([ \t]*Endpoint[ \t]*=[^#\r\n]+):\d+[ \t]*(?:#[^\r\n]*)?$",
                    match => match.Groups[1].Value + ":" + port);
            if (mtu != 0)
            {
                profile = Regex.Replace(profile, @"(?im)^[ \t]*MTU[ \t]*=[^\r\n]+\r?\n?", "");
                profile = Regex.Replace(profile, @"(?im)^\[Interface\][ \t]*\r?$", "[Interface]\nMTU = " + mtu);
            }
            return WarpTunnel.Validate(profile);
        }

        private string WarpPickReportPath
        {
            get { return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "ZapretWidget", "warp-autopick.txt"); }
        }

        private string ReadWarpPickReport()
        {
            if (warpPickReport != null) return warpPickReport;
            try { return File.ReadAllText(WarpPickReportPath); }
            catch (IOException) { return ""; }
            catch (UnauthorizedAccessException) { return ""; }
        }

        private async Task<string> AutoPickWarp(bool automatic = false, bool external = false,
            System.Threading.CancellationToken cancellation = default(System.Threading.CancellationToken), Action<string> progress = null)
        {
            if (shotPath == null && ((!automatic && !CanChangeNetwork()) || WarpTunnel.Status().HasValue)) { Toast("Отключи WARP перед подбором"); return null; }
            RefreshRoute();
            if (shotPath == null && routeVpn) { Toast("Отключи активный VPN перед подбором"); return null; }
            if (shotPath == null && !WarpTunnel.HasKeyTool) { Toast("Для подбора установи AmneziaWG"); return null; }

            string template = null, templateEndpoint = null;
            if (warpProfilePath != null)
            {
                try
                {
                    template = WarpTunnel.ReadProfile(warpProfilePath);
                    templateEndpoint = ProfileEndpoint(settings.Get("warpEndpoint"));
                    WarpTunnel.ApplyGenerationTemplate(template, template, templateEndpoint);
                }
                catch { template = null; }
            }

            bool useCurrent = template != null;
            bool useTemplate = template != null;
            int[] ports = RecommendedWarpPorts;
            bool variedPorts = true;
            int[] mtus = RecommendedWarpMtus;
            if (!automatic)
            {
                var dialog = WidgetModal("Расширенный подбор WARP", 460);
                var panel = ModalBody(dialog);
                var includeCurrent = WarpSwitch("Текущий профиль", useCurrent);
                includeCurrent.IsEnabled = useCurrent;
                var includeTemplate = WarpSwitch("Новый профиль из шаблона", false);
                includeTemplate.IsEnabled = useCurrent;
                var includeExternal = WarpSwitch("WARP Generation", false);
                includeExternal.ToolTip = "Внешний сервис знает ключ выданного профиля.";
                panel.Children.Add(includeCurrent);
                panel.Children.Add(includeTemplate);
                panel.Children.Add(includeExternal);
                var portInput = new TextBox { Text = settings.Get("warpTrialPorts"), Margin = new Thickness(0, 3, 0, 7),
                    Padding = new Thickness(5, 3, 5, 3), Background = B("#171A22"), Foreground = Text, BorderBrush = B("#525B6D") };
                var mtuInput = new TextBox { Text = settings.Get("warpTrialMtus"), Margin = new Thickness(0, 3, 0, 7),
                    Padding = new Thickness(5, 3, 5, 3), Background = B("#171A22"), Foreground = Text, BorderBrush = B("#525B6D") };
                portInput.ToolTip = "До двух портов через запятую.";
                mtuInput.ToolTip = "До двух значений от 1280 до 1500.";
                var portMode = WarpTrialOptions(panel, "UDP-порты", RecommendedWarpPorts, "warpPortMode", portInput);
                var mtuMode = WarpTrialOptions(panel, "MTU", RecommendedWarpMtus, "warpMtuMode", mtuInput);
                var error = new TextBlock { TextWrapping = TextWrapping.Wrap, Foreground = Amber };
                panel.Children.Add(error);
                var start = new Button { Content = "Начать подбор", IsDefault = true, Margin = new Thickness(0, 10, 0, 0),
                    Style = (Style)win.FindResource("PrimaryBtn") };
                start.Click += (sender, args) =>
                {
                    try
                    {
                        ports = portMode.SelectedIndex == 0 ? RecommendedWarpPorts : portMode.SelectedIndex == 1
                            ? new int[0] : WarpTrialValues(portInput.Text, 1, 65535);
                        mtus = mtuMode.SelectedIndex == 0 ? RecommendedWarpMtus : mtuMode.SelectedIndex == 1
                            ? new int[0] : WarpTrialValues(mtuInput.Text, 1280, 1500);
                        dialog.DialogResult = true;
                    }
                    catch (FormatException ex) { error.Text = ex.Message; }
                };
                panel.Children.Add(start);
                if (!ShowWidgetModal(dialog, panel) || shotPath != null) return null;
                variedPorts = portMode.SelectedIndex == 0;
                settings.Set("warpPortMode", portMode.SelectedIndex.ToString());
                settings.Set("warpMtuMode", mtuMode.SelectedIndex.ToString());
                settings.Set("warpTrialPorts", portInput.Text);
                settings.Set("warpTrialMtus", mtuInput.Text);
                useCurrent = includeCurrent.IsChecked == true;
                useTemplate = includeTemplate.IsChecked == true;
                external = includeExternal.IsChecked == true;
                if (external && !ConfirmWarp("Внешний генератор WARP", "Продолжить",
                    "Сервис знает ключ профиля.")) return null;
            }

            int timeout = ProbeTimeoutMs;
            const string host = "engage.cloudflareclient.com";
            var generators = new List<KeyValuePair<string, Func<string>>>
            {
                new KeyValuePair<string, Func<string>>("Cloudflare", () => WarpTunnel.GenerateDirectProfile(host, timeout))
            };
            if (useCurrent)
                generators.Insert(0, new KeyValuePair<string, Func<string>>("Текущий профиль",
                    () => WarpTunnel.OverrideEndpoint(template, settings.Get("warpEndpoint"))));
            if (useTemplate)
                generators.Add(new KeyValuePair<string, Func<string>>("Шаблон .conf",
                    () => WarpTunnel.GenerateDirectProfile(host, timeout, template, templateEndpoint)));
            if (external)
            {
                var registration = new Lazy<string>(() => WarpTunnel.FetchWarpGenerationRegistration(timeout));
                for (int i = 1; i <= 3; i++)
                {
                    int variant = i;
                    generators.Add(new KeyValuePair<string, Func<string>>("WARP Generation · " + variant,
                        () => WarpTunnel.BuildWarpGenerationProfile(registration.Value, host, variant)));
                }
            }

            string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "ZapretWidget", "WARP");
            var temporary = new List<string>();
            var status = G<TextBlock>("WarpStatus");
            var pick = G<Button>("BtnWarpAutoPick");
            var candidates = new List<Tuple<int, string, string, string>>();
            int profilesTested = 0;
            var random = new Random(Guid.NewGuid().GetHashCode());
            string lastFailure = null;
            var report = new List<string> { "Подбор WARP · " + DateTimeOffset.Now.ToString("yyyy-MM-dd HH:mm zzz"),
                "Проверка TCP · тайм-аут " + timeout / 1000 + " с" };
            warpPickReport = null;
            bool telegramRoutes = !WarpAppsOnly && !settings.GetBool("warpRoutesOff") && settings.Get("warpRoutes") == "telegram";
            warpBusy = true;
            UpdateReportButtons();
            pick.IsEnabled = G<Button>("BtnWarpGenerate").IsEnabled = G<Button>("BtnWarpImport").IsEnabled =
                G<Button>("BtnWarpToggle").IsEnabled = false;
            try
            {
                Directory.CreateDirectory(dir);
                if (automatic && useCurrent && !external && SavedWarpBackups().Length > 0)
                {
                    string selectedEndpoint = settings.Get("warpEndpoint");
                    var endpoint = new[] { string.IsNullOrEmpty(selectedEndpoint) ? "profile" : selectedEndpoint };
                    bool stable = true;
                    for (int attempt = 0; attempt < 2; attempt++)
                    {
                        cancellation.ThrowIfCancellationRequested();
                        if (progress != null) progress("Проверяю текущий WARP…");
                        int result = 5;
                        int exit = await ProbeWarpEndpoints(warpProfilePath, endpoint, timeout, telegramRoutes || WarpAppsOnly,
                            (index, code) => result = code, https: true);
                        report.Add("Текущий профиль | " + templateEndpoint + " | " + EndpointProbeResult(exit == 0 ? result : exit));
                        if (exit != 0) return null;
                        if (result < WarpTunnel.ProbeHttpsBase) { stable = false; break; }
                    }
                    cancellation.ThrowIfCancellationRequested();
                    if (stable)
                    {
                        report.Add("Текущий профиль подтверждён");
                        return warpProfilePath;
                    }
                }
                foreach (var generator in generators)
                {
                    cancellation.ThrowIfCancellationRequested();
                    string profile;
                    status.Text = generator.Key + " · получаю профиль…";
                    if (progress != null) progress(status.Text);
                    try { profile = await Task.Run(generator.Value); }
                    catch (WebException ex)
                    {
                        var response = ex.Response as HttpWebResponse;
                        lastFailure = generator.Key + " · " + (response == null ? ex.Status.ToString() : "HTTP " + (int)response.StatusCode);
                        report.Add(lastFailure);
                        if (ex.Response != null) ex.Response.Close();
                        continue;
                    }
                    catch (InvalidDataException) { lastFailure = generator.Key + " · некорректный профиль"; report.Add(lastFailure); continue; }
                    catch (ArgumentException) { lastFailure = generator.Key + " · некорректные данные"; report.Add(lastFailure); continue; }
                    catch (IOException) { lastFailure = generator.Key + " · сервис профилей недоступен"; report.Add(lastFailure); continue; }
                    profilesTested++;

                    var variants = new[] { Tuple.Create(0, 0) }
                        .Concat(ports.Select(port => Tuple.Create(port, 0)))
                        .Concat(mtus.Select(mtu => Tuple.Create(0, mtu)));
                    var seenProfiles = new HashSet<string>(StringComparer.Ordinal);
                    foreach (var variant in variants)
                    {
                        cancellation.ThrowIfCancellationRequested();
                        string trial = WarpTrialProfile(profile, variant.Item1, variant.Item2);
                        if (!seenProfiles.Add(trial)) continue;
                        string path = Path.Combine(dir, ".probe-" + Guid.NewGuid().ToString("N") + ".conf");
                        temporary.Add(path);
                        WarpTunnel.SaveGeneratedProfile(path, trial);
                        string endpoint = WarpTunnel.ReadGenerationEndpoint(trial);
                        string mtu = Regex.Match(trial, @"(?im)^[ 	]*MTU[ 	]*=[ 	]*(\d+)").Groups[1].Value;
                        bool baseVariant = variant.Item1 == 0 && variant.Item2 == 0;
                        bool siteProfile = generator.Key.StartsWith("WARP Generation", StringComparison.Ordinal);
                        string rememberedEndpoint = baseVariant && variedPorts ? templateEndpoint : "";
                        IEnumerable<string> pool = new[] { "profile", host, rememberedEndpoint };
                        if (baseVariant && siteProfile)
                        {
                            int port = int.Parse(endpoint.Substring(endpoint.LastIndexOf(':') + 1));
                            pool = pool.Concat(WarpTunnel.WarpGenerationEndpointSample(random, variedPorts, port));
                        }
                        else if (baseVariant) pool = pool.Concat(WarpServerCandidates);
                        else if (siteProfile) pool = pool.Concat(new[] { "8.34.70.6", "162.159.195.1" });
                        string[] endpoints = pool.Where(value => !string.IsNullOrEmpty(value)).ToArray();
                        endpoints = endpoints.GroupBy(item => item == "profile" ? endpoint :
                            WarpTunnel.ReadGenerationEndpoint(WarpTunnel.OverrideEndpoint(trial, item)),
                            StringComparer.OrdinalIgnoreCase).Select(group => group.First()).ToArray();
                        if (baseVariant)
                            report.Add("Пул | " + generator.Key + " | " + (siteProfile ? "WARP Generation" : "профиль и адреса WARP"));
                        int exit = await ProbeWarpEndpoints(path, endpoints, timeout, telegramRoutes, (index, result) =>
                        {
                            string actual = endpoints[index] == "profile" ? endpoint :
                                WarpTunnel.ReadGenerationEndpoint(WarpTunnel.OverrideEndpoint(trial, endpoints[index]));
                            lastFailure = generator.Key + " · " + EndpointProbeResult(result);
                            report.Add(generator.Key + " | " + actual + " | MTU " + (mtu.Length > 0 ? mtu : "авто") + " | " + EndpointProbeResult(result));
                            status.Text = (index + 1) + "/" + endpoints.Length + " · " + lastFailure;
                            if (progress != null) progress(status.Text);
                            if (result >= WarpTunnel.ProbeTcpBase)
                                candidates.Add(Tuple.Create(result, path, endpoints[index], generator.Key));
                        });
                        if (exit != 0)
                        {
                            report.Add(EndpointProbeResult(exit));
                            Toast(EndpointProbeResult(exit));
                            return null;
                        }
                    }
                }
                var finalists = candidates.OrderBy(item => item.Item1).Select(item => new
                {
                    Profile = WarpTunnel.OverrideEndpoint(WarpTunnel.ReadProfile(item.Item2),
                        item.Item3 == "profile" ? "" : item.Item3),
                    Trial = item
                }).Select(item => new
                {
                    item.Profile, item.Trial,
                    Endpoint = WarpTunnel.ReadGenerationEndpoint(item.Profile),
                    Pool = WarpTunnel.WarpPoolFingerprint(item.Profile, true)
                }).GroupBy(item => item.Pool + "|" + item.Endpoint).Select(group => group.First()).ToList();
                var verified = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
                Func<string, string, Task<int>> confirm = async (label, profile) =>
                {
                    cancellation.ThrowIfCancellationRequested();
                    status.Text = "Проверяю HTTPS…";
                    if (progress != null) progress(status.Text);
                    string path = Path.Combine(dir, ".probe-" + Guid.NewGuid().ToString("N") + ".conf");
                    temporary.Add(path);
                    WarpTunnel.SaveGeneratedProfile(path, profile);
                    int result = 5;
                    int exit = await ProbeWarpEndpoints(path, new[] { "profile" }, timeout, telegramRoutes || WarpAppsOnly,
                        (index, code) => result = code, https: true);
                    report.Add("Финал | " + label + " | " + WarpTunnel.ReadGenerationEndpoint(profile) + " | " +
                        EndpointProbeResult(exit == 0 ? result : exit));
                    if (exit != 0) throw new InvalidOperationException(EndpointProbeResult(exit));
                    return result;
                };

                var httpsFinalists = finalists.GroupBy(item => item.Endpoint, StringComparer.OrdinalIgnoreCase)
                    .Select(group => group.First()).Take(5).ToList();
                foreach (var candidate in httpsFinalists)
                    verified[candidate.Pool + "|" + candidate.Endpoint] = await confirm(candidate.Trial.Item4, candidate.Profile);
                var winner = finalists.Where(item => verified.ContainsKey(item.Pool + "|" + item.Endpoint) &&
                        verified[item.Pool + "|" + item.Endpoint] >= WarpTunnel.ProbeHttpsBase)
                    .OrderBy(item => verified[item.Pool + "|" + item.Endpoint]).FirstOrDefault();
                bool httpsConfirmed = winner != null;
                if (winner == null)
                {
                    foreach (var candidate in httpsFinalists.Take(3))
                    {
                        cancellation.ThrowIfCancellationRequested();
                        string path = Path.Combine(dir, ".probe-" + Guid.NewGuid().ToString("N") + ".conf");
                        temporary.Add(path);
                        WarpTunnel.SaveGeneratedProfile(path, candidate.Profile);
                        int code = 5;
                        int exit = await ProbeWarpEndpoints(path, new[] { "profile" }, timeout, telegramRoutes || WarpAppsOnly,
                            (index, result) => code = result);
                        report.Add("Повтор TCP | " + candidate.Endpoint + " | " + EndpointProbeResult(exit == 0 ? code : exit));
                        if (exit != 0) throw new InvalidOperationException(EndpointProbeResult(exit));
                        if (code < WarpTunnel.ProbeTcpBase) continue;
                        verified[candidate.Pool + "|" + candidate.Endpoint] = code;
                        winner = candidate;
                        break;
                    }
                }
                if (winner == null)
                {
                    report.Add("Профиль не выбран");
                    Toast(profilesTested == 0 ? "Не получен ни один профиль" :
                        (finalists.Count > 0 ? "HTTPS через WARP недоступен" : lastFailure ?? "WARP не ответил"));
                    return null;
                }
                var backups = new List<string>();
                var alternatives = finalists.Where(item => item.Pool == winner.Pool &&
                    !item.Endpoint.Equals(winner.Endpoint, StringComparison.OrdinalIgnoreCase))
                    .Select(item => item.Profile)
                    .Concat(WarpServerCandidates.Select(address => WarpTunnel.OverrideEndpoint(winner.Profile, address)))
                    .GroupBy(WarpTunnel.ReadGenerationEndpoint, StringComparer.OrdinalIgnoreCase)
                    .Where(group => !group.Key.Equals(winner.Endpoint, StringComparison.OrdinalIgnoreCase))
                    .Select(group => group.First()).Take(6);
                foreach (string profile in httpsConfirmed ? alternatives : Enumerable.Empty<string>())
                {
                    string endpoint = WarpTunnel.ReadGenerationEndpoint(profile);
                    int result;
                    if (!verified.TryGetValue(winner.Pool + "|" + endpoint, out result))
                        result = await confirm("Резерв", profile);
                    if (result < WarpTunnel.ProbeHttpsBase) continue;
                    backups.Add(endpoint);
                    if (backups.Count == 2) break;
                }
                cancellation.ThrowIfCancellationRequested();
                string target = Path.Combine(dir, "WARP-" + DateTime.Now.ToString("yyyyMMdd-HHmmss") + "-" +
                    Guid.NewGuid().ToString("N").Substring(0, 6) + ".conf");
                WarpTunnel.SaveGeneratedProfile(target, winner.Profile);
                warpProfilePath = target;
                settings.Set("warpProfilePath", target);
                settings.Set("warpEndpoint", "");
                settings.Set("warpFailover", WarpTunnel.WarpPoolFingerprint(winner.Profile) + "|" + string.Join(";", backups));
                G<TextBlock>("WarpProfile").Text = Path.GetFileName(target);
                string outcome = EndpointProbeResult(verified[winner.Pool + "|" + winner.Endpoint]);
                report.Add("Победитель: " + winner.Trial.Item4 + " · " + winner.Endpoint + " · " + outcome);
                if (!httpsConfirmed) report.Add("Профиль подтверждён повтором TCP; HTTPS не подтверждён.");
                report.Add("Резерв: " + (backups.Count == 0 ? "нет" : string.Join(", ", backups)));
                Toast(outcome + " · резерв " + backups.Count + "/2");
                return target;
            }
            catch (OperationCanceledException) { report.Add("Подбор отменён"); return null; }
            catch (InvalidOperationException ex) { report.Add(ex.Message); Toast(ex.Message); return null; }
            catch (Exception ex) { report.Add("Ошибка: " + ex.GetType().Name); Toast("Не удалось завершить подбор WARP"); return null; }
            finally
            {
                warpPickReport = string.Join(Environment.NewLine, report);
                try { File.WriteAllText(WarpPickReportPath, warpPickReport, Encoding.UTF8); }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
                foreach (string path in temporary)
                    try { File.Delete(path); } catch (IOException) { } catch (UnauthorizedAccessException) { }
                warpBusy = false;
                UpdateReportButtons();
                pick.IsEnabled = G<Button>("BtnWarpGenerate").IsEnabled = G<Button>("BtnWarpImport").IsEnabled = true;
                RefreshWarp();
            }
        }

        private async Task GenerateWarp()
        {
            if (warpBusy) return;
            int? generator = ChooseWarpGenerator();
            if (!generator.HasValue) return;
            bool direct = generator.Value == 1 || generator.Value == 2;
            string endpoint = "engage.cloudflareclient.com";
            string template = null, templateEndpoint = null;
            if (generator.Value == 2)
            {
                var open = new Microsoft.Win32.OpenFileDialog { Filter = "Профиль AmneziaWG (*.conf)|*.conf", CheckFileExists = true };
                if (open.ShowDialog(win) != true) return;
                try
                {
                    template = WarpTunnel.ReadProfile(open.FileName);
                    string currentEndpoint = string.Equals(warpProfilePath, open.FileName, StringComparison.OrdinalIgnoreCase)
                        ? ProfileEndpoint(settings.Get("warpEndpoint")) : "";
                    templateEndpoint = ChooseTemplateEndpoint(currentEndpoint.Length == 0
                        ? WarpTunnel.ReadGenerationEndpoint(template) : currentEndpoint);
                    if (templateEndpoint == null) return;
                    WarpTunnel.ApplyGenerationTemplate(template, template, templateEndpoint);
                }
                catch { Toast("Проверьте формат шаблона и адрес сервера"); return; }
            }
            else
            {
                endpoint = direct ? "" : ChooseWarpGenerationRegion();
                if (endpoint == null) return;
                if (endpoint.Length == 0) endpoint = ChooseWarpEndpoint();
                if (endpoint == null) return;
            }
            var dialog = new Microsoft.Win32.SaveFileDialog
            {
                Filter = "Профиль AmneziaWG (*.conf)|*.conf",
                FileName = "WARP-" + DateTime.Now.ToString("yyyyMMdd-HHmmss") + ".conf"
            };
            if (dialog.ShowDialog(win) != true) return;
            warpBusy = true;
            G<Button>("BtnWarpGenerate").IsEnabled = false;
            G<Button>("BtnWarpImport").IsEnabled = false;
            G<Button>("BtnWarpToggle").IsEnabled = false;
            G<TextBlock>("WarpStatus").Text = "Получаю профиль WARP…";
            try
            {
                int timeout = ProbeTimeoutMs;
                string profile = await Task.Run(() => direct ? WarpTunnel.GenerateDirectProfile(endpoint, timeout, template, templateEndpoint)
                    : WarpTunnel.BuildWarpGenerationProfile(WarpTunnel.FetchWarpGenerationRegistration(timeout),
                        endpoint, generator.Value - 2));
                WarpTunnel.SaveGeneratedProfile(dialog.FileName, profile);
                warpProfilePath = dialog.FileName;
                settings.Set("warpProfilePath", warpProfilePath);
                settings.Set("warpEndpoint", "");
                G<TextBlock>("WarpProfile").Text = Path.GetFileName(dialog.FileName);
                Toast("Профиль WARP создан и выбран");
            }
            catch (WebException ex)
            {
                var response = ex.Response as HttpWebResponse;
                try
                {
                    Toast(response != null ? (direct ? "Cloudflare" : "Внешний генератор") + " · HTTP " + (int)response.StatusCode
                        : ex.Status == WebExceptionStatus.Timeout || ex.Status == WebExceptionStatus.RequestCanceled
                            ? "Сервис профилей не ответил за " + ProbeTimeoutMs / 1000 + " с"
                            : ex.Status == WebExceptionStatus.NameResolutionFailure ? "DNS не нашёл сервис профилей"
                            : "Сервис профилей недоступен · " + ex.Status);
                }
                finally { if (response != null) response.Close(); }
            }
            catch (InvalidDataException) { Toast("Сервис вернул некорректный WARP-профиль"); }
            catch (ArgumentException) { Toast("Сервис вернул некорректный WARP-профиль"); }
            catch (IOException ex)
            {
                var responseError = ex.InnerException as WebException;
                Toast(responseError == null ? "Не удалось получить или сохранить профиль WARP"
                    : "Зеркала WARP Generation недоступны · " + responseError.Status);
            }
            catch { Toast("Не удалось получить или сохранить профиль WARP"); }
            finally
            {
                warpBusy = false;
                G<Button>("BtnWarpGenerate").IsEnabled = true;
                G<Button>("BtnWarpImport").IsEnabled = true;
                RefreshWarp();
            }
        }

        private int? ChooseWarpGenerator()
        {
            var dialog = WidgetModal("Генератор WARP", 460);
            var panel = ModalBody(dialog, WarpTunnel.HasKeyTool
                ? "Прямая регистрация · приватный ключ остаётся на ПК."
                : "Для прямой регистрации установи AmneziaWG в диагностике.");
            var actions = new UniformGrid { Rows = 1 };
            var local = new Button { Content = "Через Cloudflare", IsDefault = true, IsEnabled = WarpTunnel.HasKeyTool,
                Style = (Style)win.FindResource("PrimaryBtn"), Margin = new Thickness(0, 0, 4, 0) };
            var external = new Button { Content = "WARP Generation…", Style = (Style)win.FindResource("Btn"),
                Margin = new Thickness(4, 0, 0, 0) };
            var template = new Button { Content = "На основе рабочего .conf", Style = (Style)win.FindResource("Btn"),
                IsEnabled = WarpTunnel.HasKeyTool, Margin = new Thickness(0, 8, 0, 0) };
            int generator = 1;
            local.Click += (s, e) => dialog.DialogResult = true;
            external.Click += (s, e) => { generator = 0; dialog.DialogResult = true; };
            template.Click += (s, e) => { generator = 2; dialog.DialogResult = true; };
            actions.Children.Add(local);
            actions.Children.Add(external);
            panel.Children.Add(actions);
            panel.Children.Add(template);
            if (!ShowWidgetModal(dialog, panel)) return null;
            if (generator != 0) return generator;
            return ChooseWarpGenerationVariant();
        }

        private int? ChooseWarpGenerationVariant()
        {
            var dialog = WidgetModal("WARP Generation", 460);
            var panel = ModalBody(dialog, "AWG 2.0 · внешнее зеркало выдаёт профиль и знает ключ.");
            var buttons = new UniformGrid { Rows = 1 };
            int selected = 0;
            foreach (int variant in new[] { 1, 2, 3 })
            {
                int value = variant;
                var button = new Button { Content = "Вариант " + value, Margin = new Thickness(3, 0, 3, 0),
                    Style = (Style)win.FindResource("Btn") };
                button.Click += (s, e) => { selected = value; dialog.DialogResult = true; };
                buttons.Children.Add(button);
            }
            panel.Children.Add(buttons);
            return ShowWidgetModal(dialog, panel) ? selected + 2 : (int?)null;
        }

        private string ChooseWarpGenerationRegion()
        {
            var dialog = WidgetModal("Регион WARP Generation", 460);
            var panel = ModalBody(dialog, "Регион относится к серверу llimonix.");
            var items = ModalOptions();
            items.Items.Add("Стандартный Cloudflare");
            foreach (var region in WarpTunnel.WarpGenerationRegions)
                items.Items.Add(region.Key + (region.Value.StartsWith("tel.", StringComparison.Ordinal) ? "" : " · с регистрацией"));
            items.SelectedIndex = 0;
            panel.Children.Add(items);
            var next = new Button { Content = "Далее", Style = (Style)win.FindResource("PrimaryBtn"),
                HorizontalAlignment = HorizontalAlignment.Right, IsDefault = true, Margin = new Thickness(0, 10, 0, 0) };
            next.Click += (s, e) => dialog.DialogResult = true;
            panel.Children.Add(next);
            if (!ShowWidgetModal(dialog, panel)) return null;
            if (items.SelectedIndex <= 0) return "";
            var selected = WarpTunnel.WarpGenerationRegions[items.SelectedIndex - 1];
            if (!selected.Value.StartsWith("tel.", StringComparison.Ordinal) && !ConfirmWarp("Сервер llimonix", "Продолжить",
                "Для этого сервера нужна регистрация у llimonix.")) return null;
            return selected.Value;
        }

        private string ChooseTemplateEndpoint(string endpoint)
        {
            var dialog = WidgetModal("Сервер из шаблона", 460);
            var panel = ModalBody(dialog, "Укажите адрес и UDP-порт рабочего сервера.");
            var input = new TextBox { Text = endpoint, Height = 32, Style = (Style)win.FindResource("Input") };
            var next = new Button { Content = "Далее", Style = (Style)win.FindResource("PrimaryBtn"),
                IsDefault = true, Margin = new Thickness(0, 10, 0, 0), IsEnabled = WarpTunnel.IsGenerationEndpoint(endpoint) };
            input.TextChanged += (s, e) => next.IsEnabled = WarpTunnel.IsGenerationEndpoint(input.Text.Trim());
            next.Click += (s, e) => dialog.DialogResult = true;
            panel.Children.Add(input);
            panel.Children.Add(next);
            return ShowWidgetModal(dialog, panel) ? input.Text.Trim() : null;
        }

        private string ChooseWarpEndpoint(string action = "Далее")
        {
            const string host = "engage.cloudflareclient.com";
            var dialog = WidgetModal("Сервер WARP", 460);
            var panel = ModalBody(dialog, "ICMP измеряет пинг. Туннель использует UDP.");
            var items = ModalOptions();
            string original = action == "Применить" ? ProfileEndpoint("") : "";
            int portSeparator = original.LastIndexOf(':');
            string originalHost = portSeparator > 0 ? original.Substring(0, portSeparator) : "";
            bool regional = WarpTunnel.IsWarpGenerationRegion(originalHost);
            var candidates = regional ? new string[0] : WarpServerCandidates;
            var endpoints = new List<string> { regional ? "profile" : host };
            endpoints.AddRange(candidates);
            items.Items.Add(regional ? "Из профиля · " + original : "Авто · " + host);
            foreach (string ip in candidates) items.Items.Add(ip);
            items.SelectedIndex = Math.Max(0, endpoints.IndexOf(settings.Get("warpEndpoint")));
            panel.Children.Add(items);
            var buttons = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = System.Windows.HorizontalAlignment.Right,
                Margin = new System.Windows.Thickness(0, 12, 0, 0) };
            var style = (System.Windows.Style)win.FindResource("Btn");
            var test = new Button { Content = "Пинг", Style = style, Margin = new Thickness(6, 0, 0, 0),
                IsEnabled = !regional, Visibility = regional ? Visibility.Collapsed : Visibility.Visible };
            var cancel = new Button { Content = "Отмена", Style = style, IsCancel = true, Margin = new System.Windows.Thickness(6, 0, 0, 0) };
            var next = new Button { Content = action, Style = (Style)win.FindResource("PrimaryBtn"), IsDefault = true, Margin = new Thickness(6, 0, 0, 0) };
            var results = new Dictionary<string, string>(StringComparer.Ordinal);
            test.Click += async (s, e) =>
            {
                test.IsEnabled = false;
                test.Content = "Проверяю…";
                try
                {
                    int budget = ProbeTimeoutMs;
                    var timer = Stopwatch.StartNew();
                    var lookup = Dns.GetHostAddressesAsync(host);
                    var resolved = await Task.WhenAny(lookup, Task.Delay(Math.Min(2000, budget / 4))) == lookup && lookup.Status == TaskStatus.RanToCompletion
                        ? lookup.Result.Where(ip => ip.AddressFamily == AddressFamily.InterNetwork).Select(ip => ip.ToString())
                        : Enumerable.Empty<string>();
                    var addresses = resolved.Concat(candidates).Distinct().Take(10).Select(IPAddress.Parse).ToArray();
                    int remaining = Math.Max(1, budget - (int)timer.ElapsedMilliseconds);
                    var timings = await Task.WhenAll(addresses.Select(async ip =>
                    {
                        try
                        {
                            using (var ping = new Ping())
                            {
                                PingReply reply = await ping.SendPingAsync(ip, remaining);
                                return reply.Status == IPStatus.Success ? reply.RoundtripTime : -1;
                            }
                        }
                        catch { return -1; }
                    }));
                    if (!dialog.IsVisible) return;
                    string selected = endpoints[Math.Max(0, items.SelectedIndex)];
                    endpoints.RemoveRange(1, endpoints.Count - 1);
                    while (items.Items.Count > 1) items.Items.RemoveAt(1);
                    foreach (int i in Enumerable.Range(0, addresses.Length).OrderBy(i => timings[i] < 0 ? long.MaxValue : timings[i]))
                    {
                        endpoints.Add(addresses[i].ToString());
                        string label;
                        string address = addresses[i].ToString();
                        if (!results.TryGetValue(address, out label))
                            label = timings[i] < 0 ? "ICMP не ответил" : timings[i] + " мс ICMP";
                        items.Items.Add(address + " · " + label);
                    }
                    items.SelectedIndex = Math.Max(0, endpoints.IndexOf(selected));
                }
                catch { if (dialog.IsVisible) Toast("Не удалось получить адреса WARP"); }
                finally { test.IsEnabled = true; test.Content = "Пинг"; }
            };
            next.Click += (s, e) => dialog.DialogResult = true;
            var tunnelTest = new Button { Content = "Проверить все", Style = style };
            var probeStatus = new TextBlock { Foreground = Muted, Margin = new Thickness(0, 8, 0, 0),
                TextTrimming = TextTrimming.CharacterEllipsis, Text = "Тест TCP через WARP для всех серверов." };
            bool canProbe = action == "Применить" && warpProfilePath != null && File.Exists(WarpTunnel.ClientPath);
            bool testingTunnel = false;
            dialog.Closing += (s, e) => { if (testingTunnel) e.Cancel = true; };
            tunnelTest.Click += async (s, e) =>
            {
                if ((!regional && !test.IsEnabled) || !CanChangeNetwork()) return;
                RefreshRoute();
                if (routeVpn)
                {
                    probeStatus.Text = "Отключи активный VPN перед проверкой.";
                    return;
                }
                string[] batch = endpoints.ToArray();
                int timeout = ProbeTimeoutMs;
                testingTunnel = warpBusy = true;
                tunnelTest.IsEnabled = test.IsEnabled = next.IsEnabled = cancel.IsEnabled = items.IsEnabled = false;
                probeStatus.Text = "Проверяю сервер 1 из " + batch.Length + "…";
                try
                {
                    int bestIndex = -1, bestCode = int.MaxValue;
                    results.Clear();
                    for (int i = 0; i < batch.Length; i++)
                        items.Items[i] = (i == 0 ? "Авто · " : "") + batch[i];
                    bool telegramRoutes = !WarpAppsOnly && !settings.GetBool("warpRoutesOff") && settings.Get("warpRoutes") == "telegram";
                    int exit = await ProbeWarpEndpoints(warpProfilePath, batch, timeout, telegramRoutes, (index, result) =>
                    {
                        string label = EndpointProbeResult(result);
                        results[batch[index]] = label;
                        int selected = items.SelectedIndex;
                        items.Items[index] = (regional ? original : index == 0 ? "Авто" : batch[index]) + " · " + label;
                        items.SelectedIndex = selected;
                        if (result >= WarpTunnel.ProbeTcpBase && result < bestCode)
                        {
                            bestCode = result;
                            bestIndex = index;
                        }
                        if (index + 1 < batch.Length)
                            probeStatus.Text = "Проверяю сервер " + (index + 2) + " из " + batch.Length + "…";
                    });
                    if (exit != 0) probeStatus.Text = EndpointProbeResult(exit);
                    else if (bestIndex < 0) probeStatus.Text = "Нет подтверждённого TCP через WARP.";
                    else
                    {
                        items.SelectedIndex = bestIndex;
                        probeStatus.Text = bestCode >= WarpTunnel.ProbeCloudflareBase
                            ? "Cloudflare доступен, TCP Telegram не подтверждён."
                            : "Выбран сервер с минимальной задержкой до Telegram.";
                    }
                }
                catch { probeStatus.Text = "Не удалось запустить тест WARP"; }
                finally
                {
                    testingTunnel = warpBusy = false;
                    tunnelTest.IsEnabled = test.IsEnabled = next.IsEnabled = cancel.IsEnabled = items.IsEnabled = true;
                    RefreshWarp();
                }
            };
            if (canProbe)
            {
                panel.Children.Add(probeStatus);
                buttons.Children.Add(tunnelTest);
            }
            buttons.Children.Add(test);
            buttons.Children.Add(cancel);
            buttons.Children.Add(next);
            panel.Children.Add(buttons);
            if (!ShowWidgetModal(dialog, panel)) return null;
            return regional ? "" : endpoints[Math.Max(0, items.SelectedIndex)];
        }

        private static async Task<int> ProbeWarpEndpoints(string profile, string[] endpoints, int timeout, bool telegramRoutes, Action<int, int> onResult, bool https = false)
        {
            string id = Guid.NewGuid().ToString("N");
            using (var pipe = new NamedPipeServerStream("ZapretWarpProbe-" + id, PipeDirection.In, 1,
                PipeTransmissionMode.Byte, PipeOptions.Asynchronous))
            {
                var connection = Task.Factory.FromAsync(pipe.BeginWaitForConnection, pipe.EndWaitForConnection, null);
                string arguments = "--warp-probe \"" + profile + "\" --probe-pipe " + id +
                    " --probe-endpoints " + string.Join(",", endpoints) + " --probe-timeout " + timeout / 1000;
                if (telegramRoutes) arguments += " --probe-telegram";
                if (https) arguments += " --probe-https";
                var worker = Task.Run(() => Zapret.RunElevatedWait(Assembly.GetExecutingAssembly().Location, arguments));
                if (await Task.WhenAny(connection, worker) == worker && !connection.IsCompleted) return await worker;
                await connection;
                int expected = 0;
                using (var reader = new StreamReader(pipe))
                {
                    string line;
                    while ((line = await reader.ReadLineAsync()) != null)
                    {
                        var fields = line.Split('|');
                        int index, result;
                        if (fields.Length != 2 || !int.TryParse(fields[0], out index) || !int.TryParse(fields[1], out result) ||
                            index != expected || index >= endpoints.Length) throw new InvalidDataException();
                        onResult(index, result);
                        expected++;
                    }
                }
                int exit = await worker;
                return exit == 0 && expected != endpoints.Length ? 5 : exit;
            }
        }

        private static string EndpointProbeResult(int result)
        {
            if (result >= WarpTunnel.ProbeHttpsBase) return "HTTPS " + (result - WarpTunnel.ProbeHttpsBase) + " мс";
            if (result >= WarpTunnel.ProbeCloudflareBase) return "Cloudflare " + (result - WarpTunnel.ProbeCloudflareBase) + " мс";
            if (result >= WarpTunnel.ProbeTcpBase) return "Telegram " + (result - WarpTunnel.ProbeTcpBase) + " мс";
            switch (result)
            {
                case -1: return "Тест отменён";
                case 4: return "Отключи активный WARP перед тестом";
                case 6: return "Windows оставила маршрут вне WARP";
                case 7: return "Рукопожатие есть · TCP без ответа";
                case 8: return "Рукопожатия нет";
                case 9: return "TCP без ответа · статус рукопожатия неизвестен";
                case 12: return "Не удалось удалить временный туннель";
                case 13: return "Адаптер тестового WARP не появился";
                case 14: return "Windows не нашла маршрут теста";
                case 15: return "Маршрут теста перехватил другой VPN";
                case 16: return "Тестовый адаптер без IPv4";
                case 17: return "Предыдущий тестовый туннель ещё активен";
                case 21: return "HTTPS через WARP недоступен";
                case 22: return "Telegram через WARP недоступен";
                default: return "Не удалось запустить тестовый туннель";
            }
        }

        private bool ConfirmWarp(string title, string action, params string[] lines)
        {
            var dialog = WidgetModal(title, 460);
            var panel = ModalBody(dialog);
            foreach (string line in lines)
                panel.Children.Add(new TextBlock { Text = line, Foreground = Muted, FontSize = 12,
                    TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 0, 0, 4) });
            var buttons = new StackPanel { Orientation = Orientation.Horizontal,
                HorizontalAlignment = System.Windows.HorizontalAlignment.Right, Margin = new System.Windows.Thickness(0, 16, 0, 0) };
            var cancel = new Button { Content = "Отмена", IsCancel = true, Style = (System.Windows.Style)win.FindResource("Btn") };
            var ok = new Button { Content = action, IsDefault = true, Style = (System.Windows.Style)win.FindResource("PrimaryBtn"),
                Margin = new System.Windows.Thickness(8, 0, 0, 0) };
            ok.Click += (s, e) => dialog.DialogResult = true;
            buttons.Children.Add(cancel);
            buttons.Children.Add(ok);
            panel.Children.Add(buttons);
            return ShowWidgetModal(dialog, panel);
        }

        private int ChooseAmneziaInstallSource()
        {
            var dialog = WidgetModal("Установка AmneziaWG", 460);
            var panel = ModalBody(dialog, "Встроенный пакет x64 · версия 3.1.0");
            var actions = new UniformGrid { Rows = 1 };
            int selected = -1;
            string[] labels = { "Встроенный MSI", "Из GitHub", "Из файла…" };
            for (int i = 0; i < labels.Length; i++)
            {
                int source = i;
                var button = new Button { Content = labels[i], Margin = new Thickness(3, 0, 3, 0),
                    IsDefault = i == 0, Style = (Style)win.FindResource(i == 0 ? "PrimaryBtn" : "Btn") };
                if (i == 2) button.ToolTip = "Официальный amneziawg-amd64-3.1.0.msi из браузера";
                button.Click += (s, e) => { selected = source; dialog.DialogResult = true; };
                actions.Children.Add(button);
            }
            panel.Children.Add(actions);
            return ShowWidgetModal(dialog, panel) ? selected : -1;
        }

        private async Task InstallWarp()
        {
            if (!CanChangeNetwork()) return;
            warpBusy = true;
            var button = G<Button>("BtnWarpInstall");
            var status = G<TextBlock>("WarpStatus");
            button.IsEnabled = false;
            G<Button>("BtnWarpToggle").IsEnabled = false;
            string stage = "Проверка релиза";
            try
            {
                if (WarpTunnel.Status().HasValue) { Toast("Сначала отключите туннель виджета"); return; }
                int source = ChooseAmneziaInstallSource();
                if (source < 0) return;
                string local = null;
                if (source == 2)
                {
                    var dialog = new Microsoft.Win32.OpenFileDialog
                    {
                        Filter = "Официальный MSI AmneziaWG (*.msi)|*.msi", CheckFileExists = true
                    };
                    if (dialog.ShowDialog(win) != true) return;
                    local = dialog.FileName;
                }

                WarpTunnel.Package package;
                if (source == 1)
                {
                    status.Text = "Проверяю релизы AmneziaWG…";
                    try { package = await Task.Run(() => WarpTunnel.FindPackage()); }
                    catch (WebException)
                    {
                        Toast("GitHub недоступен · выбери «Встроенный MSI»");
                        return;
                    }
                }
                else package = WarpTunnel.BundledPackage(local);
                var installed = WarpTunnel.InstalledVersion();
                if (installed != null && installed >= package.Version) { Toast("Эта версия AmneziaWG уже установлена или новее"); return; }
                if (!ConfirmWarp("AmneziaWG " + package.Version, installed == null ? "Установить" : "Обновить",
                    source == 1 ? "Официальный пакет будет загружен с GitHub." : "Установка из MSI без загрузки с GitHub.",
                    "Windows запросит разрешение на установку.")) return;
                status.Text = source == 1 ? "Загружаю установщик…" : "Проверяю установщик…";
                stage = source == 1 ? "Загрузка установщика" : "Проверка MSI";
                int code = await Task.Run(() => WarpTunnel.InstallPackage(package));
                if (code == 3010 || code == 1641) Toast("Установлено. Windows требует перезагрузку");
                else if (code == 0) Toast("AmneziaWG установлен");
                else if (code == -1 || code == 1602) Toast("Установка отменена");
                else Toast("Ошибка установки AmneziaWG. Код " + code);
            }
            catch (WebException ex) { Toast(stage + " · " + ex.Status); }
            catch (InvalidDataException) { Toast(stage + " · пакет или SHA-256 не совпал"); }
            catch (Exception ex) { Toast(stage + " · " + ex.GetType().Name); }
            finally { warpBusy = false; RefreshWarp(); }
        }

        private void RefreshWarp()
        {
            if (warpBusy) return;
            var status = G<TextBlock>("WarpStatus");
            var button = G<Button>("BtnWarpToggle");
            try
            {
                bool installed = File.Exists(WarpTunnel.ClientPath);
                var state = WarpTunnel.Status();
                bool running = state == ServiceControllerStatus.Running;
                if (!running) { warpCheckedAt = DateTime.MinValue; warpLatency = -1; warpHandshake = null; }
                bool confirmed = running && warpLatency >= 0 && (DateTime.UtcNow - warpCheckedAt).TotalSeconds < 40;
                status.Foreground = confirmed ? Green : Muted;
                status.Text = state.HasValue ? (running ? (confirmed ? "● WARP отвечает · " + warpLatency + " мс" : "○ " + HandshakeStatus()) : "Служба · " + state.Value)
                    : installed ? "Туннель отключён" : "Требуется AmneziaWG для Windows";
                if (running && shotPath == null && !warpChecking && (DateTime.UtcNow - warpCheckedAt).TotalSeconds >= 30)
                {
                    var probe = CheckWarp();
                }
                string liveEndpoint = "";
                string reserve = running ? WarpTunnel.WarpReserveStatus(out liveEndpoint) : "";
                if (reserve.Length > 0) status.Text = reserve;
                var install = G<Button>("BtnWarpInstall");
                install.Content = installed ? "Обновить AWG" : "Установить AWG";
                install.IsEnabled = !state.HasValue;
                var stopAmnezia = G<Button>("BtnWarpStopAmneziaDriver");
                stopAmnezia.Visibility = WarpApps.AmneziaDriverActive() ? Visibility.Visible : Visibility.Collapsed;
                var restoreAmnezia = G<Button>("BtnWarpRestoreAmnezia");
                var manager = WarpApps.AmneziaManagerStatus();
                restoreAmnezia.Visibility = manager.HasValue && manager != ServiceControllerStatus.Running
                    ? Visibility.Visible : Visibility.Collapsed;
                G<CheckBox>("ChkWarpGeoHide").IsEnabled = !state.HasValue && !WarpAppsOnly;
                var endpointButton = G<Button>("BtnWarpEndpoint");
                endpointButton.IsEnabled = !state.HasValue && warpProfilePath != null;
                G<Button>("BtnWarpAutoPick").IsEnabled = !state.HasValue && WarpTunnel.HasKeyTool;
                string endpoint = settings.Get("warpEndpoint");
                string effectiveEndpoint = liveEndpoint.Length > 0 ? liveEndpoint : ProfileEndpoint(endpoint);
                endpointButton.ToolTip = effectiveEndpoint.Length == 0 ? "Сервер из .conf" : effectiveEndpoint;
                var endpointStatus = G<TextBlock>("WarpEffectiveEndpoint");
                endpointStatus.Text = effectiveEndpoint.Length == 0 ? "" : "Endpoint · " + effectiveEndpoint;
                endpointStatus.Visibility = effectiveEndpoint.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
                var apps = G<Button>("BtnWarpApps");
                int appCount = ReadWarpApps().Length;
                G<TextBlock>("WarpAppsSummary").Text = settings.GetBool("warpAppsOff") ? "Правила по .exe выключены" : WarpAppsOnly ? "Через WARP · " + appCount
                    : appCount == 0 ? "Исключений по .exe нет" : "Напрямую по IPv4 · " + appCount;
                apps.IsEnabled = !state.HasValue;
                apps.ToolTip = state.HasValue ? "Отключите WARP, чтобы изменить список" : "Исключения WARP для приложений";
                G<TextBlock>("WarpRouteSummary").Text = WarpAppsOnly ? "Маршрут задают приложения"
                    : settings.GetBool("warpRoutesOff") ? "Маршруты из профиля .conf" : RouteLabel(settings.Get("warpRoutes"));
                var routesButton = G<Button>("BtnWarpRoutes");
                routesButton.IsEnabled = !WarpAppsOnly;
                routesButton.ToolTip = WarpAppsOnly ? "Доступно с режимом «Выбранные напрямую»" : "Маршруты по адресам и доменам";
                var telemetry = G<TextBlock>("WarpTelemetry");
                telemetry.Text = WarpTelemetry(state == ServiceControllerStatus.Running);
                telemetry.Visibility = telemetry.Text.Length == 0 ? System.Windows.Visibility.Collapsed : System.Windows.Visibility.Visible;
                button.Content = state.HasValue ? "Отключить" : "Подключить";
                button.IsEnabled = installed && (state.HasValue || warpProfilePath != null);
            }
            catch { status.Text = "Статус службы недоступен"; button.IsEnabled = false; }
        }

        private string[] SavedWarpBackups()
        {
            if (string.IsNullOrEmpty(warpProfilePath)) return new string[0];
            string[] saved = settings.Get("warpFailover").Split('|');
            if (saved.Length != 2 || saved[1].Length == 0) return new string[0];
            try
            {
                string profile = WarpTunnel.OverrideEndpoint(WarpTunnel.ReadProfile(warpProfilePath), settings.Get("warpEndpoint"));
                return WarpTunnel.WarpPoolFingerprint(profile) == saved[0] ? WarpTunnel.ParseWarpBackups(saved[1]) : new string[0];
            }
            catch (IOException) { return new string[0]; }
            catch (UnauthorizedAccessException) { return new string[0]; }
        }

        private string ProfileEndpoint(string endpoint)
        {
            if (string.IsNullOrEmpty(warpProfilePath)) return "";
            try
            {
                string profile = WarpTunnel.OverrideEndpoint(WarpTunnel.ReadProfile(warpProfilePath), endpoint);
                return Regex.Match(profile, @"^[ \t]*Endpoint[ \t]*=[ \t]*([^#\r\n]+)",
                    RegexOptions.Multiline | RegexOptions.IgnoreCase).Groups[1].Value.Trim();
            }
            catch { return ""; }
        }

        private string WarpTelemetry(bool running)
        {
            if (!running) return "";
            var adapter = NetworkInterface.GetAllNetworkInterfaces().FirstOrDefault(n =>
                n.Name.Equals(WarpTunnel.Name, StringComparison.OrdinalIgnoreCase));
            if (adapter == null) return "Ожидаю адаптер WARP";
            var route = Net.BestInterface(TelegramProbeAddress);
            var stats = adapter.GetIPStatistics();
            return (WarpAppsOnly ? "Трафик WARP" : route != null && route.Id == adapter.Id ? "Telegram через WARP" : "Маршрут Telegram вне WARP") +
                "  ·  ↓ " + Net.Size(stats.BytesReceived, true) + "  ↑ " + Net.Size(stats.BytesSent, true);
        }

        private async Task StopAmneziaWarpDriver()
        {
            if (!CanChangeNetwork()) return;
            var button = G<Button>("BtnWarpStopAmneziaDriver");
            try
            {
                bool disconnect = WarpApps.AmneziaTunnelActive();
                if (!ConfirmWarp("Освободить драйвер для WARP?", "Подготовить WARP",
                    disconnect ? "Активное VPN-подключение будет прервано." : "Туннель AmneziaVPN отключён.",
                    "Виджет остановит службы Amnezia и запустит драйвер WARP.")) return;
                warpBusy = true;
                button.IsEnabled = false;
                int result = await Task.Run(() => Zapret.RunElevatedWait(
                    Assembly.GetExecutingAssembly().Location, "--warp-stop-amnezia-driver" + (disconnect ? " --disconnect-amnezia" : "")));
                if (result == 0) result = WarpApps.VerifyWarpDriver();
                switch (result)
                {
                    case 0: Toast("Драйвер WARP готов · можно подключиться"); break;
                    case 18: Toast("Windows заблокировала запуск драйвера WARP"); break;
                    case 26: Toast("Сначала отключи WARP в виджете"); break;
                    case 28: Toast("AmneziaVPN снова запустила службу или драйвер"); break;
                    case 29: Toast("Устройство драйвера всё ещё занято"); break;
                    case 30: Toast("Windows не подтвердила запуск драйвера WARP"); break;
                    case -1: Toast("Запрос Windows отменён"); break;
                    case 21: Toast("Туннель AmneziaVPN снова активен"); break;
                    default: Toast(AmneziaStopStatus(result)); break;
                }
            }
            catch { Toast("Не удалось проверить или остановить службу Amnezia"); }
            finally
            {
                warpBusy = false;
                button.IsEnabled = true;
                RefreshWarp();
            }
        }

        private async Task RestoreAmneziaVpn()
        {
            if (!CanChangeNetwork()) return;
            var button = G<Button>("BtnWarpRestoreAmnezia");
            warpBusy = true;
            button.IsEnabled = false;
            try
            {
                int result = await Task.Run(() => Zapret.RunElevatedWait(
                    Assembly.GetExecutingAssembly().Location, "--warp-restore-amnezia"));
                switch (result)
                {
                    case 0: Toast("Служба запущена · открой AmneziaVPN"); break;
                    case -1: Toast("Запрос Windows отменён"); break;
                    case 26: Toast("Сначала отключи WARP в виджете"); break;
                    case 27: Toast("Служба AmneziaVPN не установлена"); break;
                    default: Toast(AmneziaStopStatus(result)); break;
                }
            }
            catch { Toast("Не удалось запустить службу AmneziaVPN"); }
            finally
            {
                warpBusy = false;
                button.IsEnabled = true;
                RefreshWarp();
            }
        }

        private static string AmneziaStopStatus(int result)
        {
            int step = result / WarpApps.AmneziaStopErrorBase;
            int code = result % WarpApps.AmneziaStopErrorBase;
            string name = step == 1 ? "Туннель" : step == 2 || step == 4 ? "Служба AmneziaVPN" : step == 5 ? "Драйвер WARP" : "Драйвер";
            return step >= 1 && step <= 5 ? name + " · ошибка Windows " + code
                : "Не удалось остановить AmneziaVPN";
        }

        private async Task ToggleWarp(bool automatic = false)
        {
            if (!automatic && !CanChangeNetwork()) return;
            try
            {
                bool stop = WarpTunnel.Status().HasValue;
                bool inverse = WarpAppsOnly;
                bool geoHide = !inverse && settings.GetBool("warpGeoHide");
                string customDns = inverse ? "" : settings.Get("warpCustomDns");
                var apps = stop || settings.GetBool("warpAppsOff") ? new string[0] : ReadWarpApps();
                string routes = "";
                string endpoint = settings.Get("warpEndpoint");
                if (!stop)
                {
                    RefreshRoute();
                    if (routeVpn) { Toast("Отключите активный VPN перед запуском WARP"); return; }
                    if (warpProfilePath == null) return;
                    try
                    {
                        routes = settings.GetBool("warpRoutesOff") ? "" : settings.Get("warpRoutes") ?? "";
                        var profile = WarpTunnel.OverrideEndpoint(WarpTunnel.ReadProfile(warpProfilePath), endpoint);
                        if (inverse) WarpTunnel.AppOnlyProfile(profile);
                        else if (string.IsNullOrEmpty(routes) || routes == "telegram") WarpTunnel.ApplyRoutes(profile, routes);
                    }
                    catch { Toast("Проверьте профиль и подсети CIDR"); return; }
                    if ((inverse || apps.Length > 0) && !WarpApps.CanUseDriver)
                    {
                        Toast("В этой сборке недоступен драйвер WARP для правил по приложениям");
                        return;
                    }
                    if (inverse && apps.Length == 0) { Toast("Добавьте хотя бы один .exe"); return; }
                    if (!automatic && !ConfirmWarp("Подключение WARP", "Подключить",
                        inverse ? "Системный DNS Windows останется без изменений." :
                        customDns.Length > 0 ? "DNS WARP · " + customDns :
                        geoHide ? "DNS WARP · GeoHide" : "Windows применит DNS из профиля.",
                        inverse ? "Только выбранные приложения · IPv4" : "Маршруты · " + RouteLabel(routes))) return;
                }
                int unresolved = 0;
                if (!stop && !inverse)
                {
                    warpBusy = true;
                    G<TextBlock>("WarpStatus").Text = "Подготавливаю маршруты WARP…";
                    var resolved = await WarpTunnel.ResolveRouteEntries(routes, ProbeTimeoutMs, geoHide);
                    routes = resolved.Item1;
                    var routeProfile = WarpTunnel.ApplyRoutes(WarpTunnel.ReadProfile(warpProfilePath), routes);
                    if (customDns.Length > 0) WarpTunnel.ApplyDnsServers(routeProfile, customDns);
                    else if (geoHide) WarpTunnel.ApplyGeoHideDns(routeProfile);
                    unresolved = resolved.Item2;
                    if (unresolved > 0 && (automatic || !ConfirmWarp("Часть доменов не разрешилась", "Подключить",
                        "DNS не вернул адреса для " + unresolved + " доменов.",
                        "Подключить WARP с доступными маршрутами?"))) return;
                }
                string args = stop ? "--warp-stop" : "--warp-start \"" + warpProfilePath + "\"";
                if (!stop) args += " --probe-timeout " + ProbeTimeoutMs / 1000;
                if (!stop && customDns.Length > 0) args += " --warp-dns \"" + customDns + "\"";
                else if (!stop && geoHide) args += " --warp-geohide";
                if (!stop && endpoint.Length > 0) args += " --warp-endpoint " + endpoint;
                if (!stop)
                {
                    var backup = SavedWarpBackups();
                    if (backup.Length > 0) args += " --warp-backups \"" + string.Join(";", backup) + "\"";
                }
                if (!stop && inverse) args += " --warp-apps-only";
                else if (!stop && routes.Length > 0) args += " --warp-routes \"" + routes + "\"";
                if (!stop)
                {
                    if (apps.Any(path => !WarpApps.IsApp(path))) { Toast("Проверьте пути к .exe в списке приложений"); return; }
                    if (apps.Length != 0)
                    {
                        if (WarpApps.AdapterAddress(false) == null)
                        {
                            Toast("Windows не выбрала прямой IPv4-маршрут");
                            return;
                        }
                        if (WarpApps.AmneziaDriverActive())
                        {
                            Toast("Драйвер занят AmneziaVPN");
                            return;
                        }
                        args += " --warp-apps " + WarpApps.Encode(apps);
                        if (!WarpApps.DriverPresent)
                        {
                            if (!automatic && !ConfirmWarp("Драйвер WARP", "Установить и подключить",
                                "Mullvad 1.3.0.0 · маршрутизация приложений",
                                "Windows запросит права администратора.")) return;
                            args += " --install-warp-driver";
                        }
                    }
                }
                warpBusy = true;
                G<Button>("BtnWarpImport").IsEnabled = false;
                G<Button>("BtnWarpToggle").IsEnabled = false;
                G<TextBlock>("WarpStatus").Text = stop ? "Отключаю…" : "Подключаю…";
                int code = await Task.Run(() => Zapret.RunElevatedWait(System.Reflection.Assembly.GetExecutingAssembly().Location, args));
                if (code == -1) Toast("Запрос Windows отменён");
                else if (code == 7) Toast("AmneziaWG не запустил службу туннеля");
                else if (code == 8) Toast("Не удалось установить или запустить драйвер Mullvad 1.3.0.0");
                else if (code == 9) Toast("Windows не выбрала прямой IPv4-маршрут");
                else if (code == 10) Toast("Проверьте пути к .exe в списке приложений");
                else if (code == 11) Toast("Правила не применились. WARP отключён");
                else if (code == 12) Toast("Не удалось полностью остановить туннель WARP");
                else if (code == 18) Toast("Windows заблокировала запуск драйвера Mullvad");
                else if (code == 19) Toast("Windows отказала в доступе к драйверу");
                else if (code == 20) Toast("Драйвер раздельного туннелирования уже занят");
                else if (code == 31) { Toast("WARP запущен после повторной попытки"); RefreshSoon(); }
                else if (code == 32) Toast("WARP отключён · дважды не было рукопожатия");
                else if (code != 0) Toast("Не удалось изменить состояние туннеля. Код " + code);
                else RefreshSoon();
            }
            catch (InvalidDataException ex) { Toast(ex.Message); }
            catch { Toast("Не удалось выполнить операцию WARP"); }
            finally
            {
                warpBusy = false;
                G<Button>("BtnWarpImport").IsEnabled = true;
                RefreshWarp();
            }
        }
    }
}
