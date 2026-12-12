using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Reflection;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;

namespace GoyDPI
{
    internal static class DnsBenchmark
    {
        internal const int Attempts = 2;
        private static readonly int[] WebChecks = { 2, 4 };
        private static readonly int[] AutoChecks = { 0, 1, 2, 4 };
        internal static readonly string[] Hosts = { "google.com", "yandex.ru", "chatgpt.com", "claude.ai",
            "gemini.google.com", "chat.qwen.ai", "chat.deepseek.com", "telegram.org", "www.youtube.com", "discord.com" };

        // Public resolver inventory from Tachyon, with GeoHide UDP and DoH added.
        // https://github.com/Dushnilin/tachyon/blob/main/tachyon/files/usr/lib/dns/benchmark.uc
        private static readonly string[,] BuiltInResolvers =
        {
            { "Яндекс", "77.88.8.8" },
            { "Яндекс", "77.88.8.1" },
            { "Яндекс", "https://common.dot.dns.yandex.net/dns-query" },
            { "Cloudflare", "1.1.1.1" },
            { "Cloudflare", "1.0.0.1" },
            { "Cloudflare Family", "1.0.0.3" },
            { "Cloudflare", "https://cloudflare-dns.com/dns-query" },
            { "Google", "8.8.8.8" },
            { "Google", "8.8.4.4" },
            { "Google", "https://dns.google/dns-query" },
            { "AdGuard", "94.140.14.14" },
            { "AdGuard", "https://dns.adguard-dns.com/dns-query" },
            { "Comss.one", "92.223.109.31" },
            { "Comss.one", "https://dns.comss.one/dns-query" },
            { "Malw.link", "179.254.166.171" },
            { "Malw.link", "164.5.224.81" },
            { "Malw.link", "https://dns.malw.link/dns-query" },
            { "Mafioznik", "https://dns.mafioznik.xyz/dns-query" },
            { "Перевал Free", "153.80.200.170" },
            { "Перевал Free", "https://free.pereval.top/dns-query" },
            { "MagicDNS", "https://dns.magicdns.ru/dns-query" },
            { "Control D", "76.76.2.0" },
            { "Control D", "https://freedns.controld.com/p0" },
            { "Quad9", "9.9.9.9" },
            { "Quad9", "https://dns.quad9.net/dns-query" },
            { "Mullvad", "194.242.2.2" },
            { "Mullvad", "https://dns.mullvad.net/dns-query" },
            { "OpenDNS", "208.67.222.222" },
            { "OpenDNS", "https://doh.opendns.com/dns-query" },
            { "AliDNS", "https://dns.alidns.com/dns-query" },
            { "DNS.SB", "https://doh.dns.sb/dns-query" },
            { "DNSPod", "https://dns.pub/dns-query" },
            { "NextDNS", "https://dns.nextdns.io" },
            { "DNS4EU", "https://unfiltered.joindns4.eu/dns-query" },
            { "360 DNS", "https://doh.360.cn/dns-query" },
            { "CIRA Canadian Shield", "https://private.canadianshield.cira.ca/dns-query" },
            { "Digitale Gesellschaft", "https://dns.digitale-gesellschaft.ch/dns-query" },
            { "Restena", "https://dnspub.restena.lu/dns-query" },
            { "IIJ", "https://public.dns.iij.jp/dns-query" },
            { "LibreDNS", "https://doh.libredns.gr/dns-query" },
            { "SWITCH", "https://dns.switch.ch/dns-query" },
            { "Applied Privacy", "https://doh.applied-privacy.net/query" },
            { "UncensoredDNS", "https://anycast.uncensoreddns.org/dns-query" },
            { "RethinkDNS", "https://sky.rethinkdns.com/dns-query" },
            { "Comcast Xfinity", "https://doh.xfinity.com/dns-query" },
            { "GeoHide", "5.175.161.3" },
            { "GeoHide", "5.175.161.40" },
            { "GeoHide EU", "37.221.93.128" },
            { "GeoHide EU", "37.221.93.141" },
            { "DNS IPv4", "111.88.96.50" },
            { "DNS IPv4", "111.88.96.51" },
            { "DNS IPv6", "2a00:ab00:1233:26::50" },
            { "DNS IPv6", "2a00:ab00:1233:26::51" },
            { "GeoHide", "https://eu.geohide.ru/dns-query" }
        };

        private static readonly HashSet<string> SmartEndpoints = new HashSet<string>(StringComparer.Ordinal);
        private static readonly string[][] Resolvers = LoadResolvers();

        private static string[][] LoadResolvers()
        {
            var rows = new List<string[]>();
            var seen = new HashSet<string>(StringComparer.Ordinal);
            for (int i = 0; i < BuiltInResolvers.GetLength(0); i++)
            {
                rows.Add(new[] { BuiltInResolvers[i, 0], BuiltInResolvers[i, 1] });
                seen.Add(BuiltInResolvers[i, 1]);
                if (Regex.IsMatch(BuiltInResolvers[i, 0], @"^(GeoHide|Malw\.link|Mafioznik|Перевал|MagicDNS|Comss\.one)"))
                    SmartEndpoints.Add(BuiltInResolvers[i, 1]);
            }
            using (var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream("GoyDPI.DnsCatalog.tsv"))
            using (var reader = new StreamReader(stream))
            {
                string line;
                while ((line = reader.ReadLine()) != null)
                {
                    if (line.StartsWith("#", StringComparison.Ordinal)) continue;
                    var fields = line.Split('\t');
                    if (fields.Length >= 2 && seen.Add(fields[1])) rows.Add(fields);
                    if (fields.Length == 3 && fields[2] == "Smart") SmartEndpoints.Add(fields[1]);
                }
            }
            return NameResolvers(rows);
        }

        private static string[][] NameResolvers(List<string[]> rows)
        {
            var duplicateNames = new HashSet<string>(rows.GroupBy(row => row[0], StringComparer.OrdinalIgnoreCase)
                .Where(group => group.Count() > 1).Select(group => group.Key), StringComparer.OrdinalIgnoreCase);
            foreach (var row in rows.Where(row => duplicateNames.Contains(row[0])))
            {
                string protocol = ResolverTransport(row[1]);
                if (protocol == "UDP") protocol = row[1].Contains(":") ? "IPv6" : "";
                if (protocol.Length > 0 && !row[0].EndsWith(" " + protocol, StringComparison.OrdinalIgnoreCase))
                    row[0] += " " + protocol;
            }
            foreach (var group in rows.GroupBy(row => row[0], StringComparer.OrdinalIgnoreCase).Where(group => group.Count() > 1))
            {
                int number = 0;
                foreach (var row in group) row[0] += " № " + (++number);
            }
            return rows.ToArray();
        }

        internal sealed class Result
        {
            internal string Name, Address, Transport;
            internal readonly int[] Answers = new int[Hosts.Length];
            internal readonly string[] Addresses = new string[Hosts.Length];
            internal readonly ProbeResult[] Web = new ProbeResult[Hosts.Length];
            internal readonly string[] WebAddress = new string[Hosts.Length];
            internal readonly int[] WebAttempts = new int[Hosts.Length];
            internal readonly HashSet<string> UdpErrors = new HashSet<string>(StringComparer.Ordinal);
            internal string ChatGptCountry, ChatGptIp;
            internal int WebAnswers { get { return WebChecks.Count(index => Web[index] != null && Web[index].Ok); } }
            internal bool VerifiedForeignChatGpt { get { return IsForeignCountry(ChatGptCountry) &&
                ServiceAvailable(this, 2); } }
            internal int ControlAnswers { get { return Answers[0] + Answers[1]; } }
            internal long Median;
        }

        internal static int Count { get { return Resolvers.Length; } }
        internal static int SmartCount { get { return Resolvers.Count(row => SmartEndpoints.Contains(row[1])); } }

        internal static bool IsUdpServer(string value)
        {
            IPAddress address;
            return IPAddress.TryParse(value, out address) &&
                address.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork &&
                address.ToString() == value && !IPAddress.IsLoopback(address) && !address.Equals(IPAddress.Any);
        }

        internal static string[][] UdpServers()
        {
            return Resolvers.Where(row => IsPublicWebAddress(row[1])).ToArray();
        }

        internal static bool ServiceAvailable(Result row, int index, bool requireWarp = false)
        {
            ProbeResult web = row.Web[index];
            return web != null && web.Ok && (requireWarp ? web.Route == "WARP" : IsEligibleRoute(web.Route)) &&
                (index != 2 || row.ChatGptCountry != "RU");
        }

        internal static Result[] Recommend(Result[] results, bool requireWarp = false)
        {
            return RankCandidates(results.Where(row => IsStableResolver(row) &&
                    ServiceAvailable(row, 2, requireWarp) && ServiceAvailable(row, 4, requireWarp) &&
                    (!requireWarp || IsWarpAddress(row.Address))));
        }

        internal static Result[] RecommendWarpBrowserCheck(Result[] results)
        {
            return RankCandidates(results.Where(row => IsStableResolver(row) && IsWarpAddress(row.Address) &&
                ((ServiceAvailable(row, 2, true) && NeedsBrowserCheck(row, 4)) ||
                 (ServiceAvailable(row, 4, true) && NeedsBrowserCheck(row, 2)))));
        }

        private static bool IsStableResolver(Result row)
        {
            return IsUdpServer(row.Address) && row.ControlAnswers == Attempts * 2 &&
                row.Answers[2] == Attempts && row.Answers[4] == Attempts;
        }

        private static bool NeedsBrowserCheck(Result row, int index)
        {
            var probe = row.Web[index];
            return probe != null && probe.Route == "WARP" && probe.HttpChallenge &&
                (index != 2 || row.ChatGptCountry != "RU");
        }

        private static Result[] RankCandidates(IEnumerable<Result> candidates)
        {
            return candidates
                .OrderByDescending(row => row.VerifiedForeignChatGpt)
                .ThenByDescending(row => row.Answers.Sum()).ThenBy(row => row.Median)
                .ThenBy(row => row.Address, StringComparer.Ordinal).Take(2).ToArray();
        }

        internal static bool IsWarpAddress(string value)
        {
            var adapter = Net.BestInterface(value);
            return adapter != null && adapter.Name.Equals(WarpTunnel.Name, StringComparison.OrdinalIgnoreCase);
        }

        internal static ProbeResult ProbeService(string host, IPAddress address, int timeout)
        {
            var elapsed = Stopwatch.StartNew();
            var uri = new Uri("https://" + host + (host == "gemini.google.com" ? "/app" : "/"));
            var visited = new HashSet<string>(StringComparer.Ordinal);
            ProbeResult result = null;
            while (visited.Count < 3 && visited.Add(uri.AbsoluteUri))
            {
                int remaining = timeout - (int)elapsed.ElapsedMilliseconds;
                if (remaining <= 0) break;
                result = ClassifyService(Net.ProbeAt(host, true, remaining, true, address,
                    uri.PathAndQuery, captureBody: true));
                Uri next;
                if (result.HttpStatus < 300 || result.HttpStatus >= 400 ||
                    result.Error == "Регион недоступен" || result.Error == "Требуется вход" ||
                    string.IsNullOrEmpty(result.HttpLocation) || !Uri.TryCreate(uri, result.HttpLocation, out next) ||
                    next.Scheme != Uri.UriSchemeHttps || !next.Host.Equals(host, StringComparison.OrdinalIgnoreCase) ||
                    !next.IsDefaultPort || next.UserInfo.Length != 0) break;
                uri = next;
            }
            return result ?? new ProbeResult { Error = "HTTPS · таймаут" };
        }

        internal static ProbeResult ClassifyService(ProbeResult result)
        {
            string body = result.ResponseBody ?? "";
            string location = result.HttpLocation ?? "";
            if (Regex.IsMatch(location, @"unsupported[-_]?country|country[-_]?not[-_]?supported|not[-_]?available[-_]?in[-_]?your",
                    RegexOptions.IgnoreCase) ||
                Regex.IsMatch(body, @"""(?:code|error)""\s*:\s*""(?:unsupported_country(?:_region_territory)?|country_not_supported|region_not_supported)""",
                    RegexOptions.IgnoreCase) ||
                Regex.IsMatch(body, @"<(title|h1)[^>]*>[^<]{0,100}(not available in your (country|region)|unsupported country)[^<]{0,100}</(title|h1)>",
                    RegexOptions.IgnoreCase))
            {
                result.Ok = false;
                result.Error = "Регион недоступен";
            }
            else if (result.HttpStatus >= 300 && result.HttpStatus < 400 &&
                Regex.IsMatch(location, @"^https://(?:www\.)?google\.com/sorry(?:/|\?|$)", RegexOptions.IgnoreCase))
            {
                result.HttpChallenge = true;
                result.Error = "Проверка Google";
            }
            else if (result.HttpChallenge)
                result.Error = "Проверка браузера";
            else if (result.HttpStatus >= 300 && result.HttpStatus < 400 &&
                Regex.IsMatch(location, @"^https://(?:accounts\.google\.com|auth\.openai\.com)(?:/|$)", RegexOptions.IgnoreCase))
                result.Error = "Требуется вход";
            return result;
        }

        internal static async Task<Result[]> Run(int timeout, bool smartOnly, CancellationToken cancellation, IProgress<Result> progress,
            bool warpAuto = false, Action onAutoDeadline = null)
        {
            var binding = warpAuto ? await WaitForWarpDnsInterface(timeout, cancellation).ConfigureAwait(false) : null;
            var webCache = new ConcurrentDictionary<string, Lazy<ProbeResult>>();
            using (var budget = CancellationTokenSource.CreateLinkedTokenSource(cancellation))
            using (var gate = new SemaphoreSlim(16))
            {
                if (warpAuto) budget.CancelAfter(60000);
                var testToken = budget.Token;
                var tasks = Resolvers.Where(row => !smartOnly || SmartEndpoints.Contains(row[1]) ||
                    (warpAuto && (row[1] == "1.1.1.1" || row[1] == "1.0.0.1" || row[1] == "1.0.0.3" ||
                        row[1] == "8.8.8.8" || row[1] == "9.9.9.9")))
                    .Where(row => !warpAuto || IsUdpServer(row[1])).Select(async entry =>
                {
                    try
                    {
                        await gate.WaitAsync(testToken).ConfigureAwait(false);
                        try
                        {
                            var result = await Task.Run(() =>
                            {
                                var row = Measure(entry[0], entry[1], warpAuto ? Math.Min(timeout, 1500) : timeout,
                                    testToken, binding == null ? null : binding.Item1, binding == null ? 0 : binding.Item2);
                                if (!warpAuto || (row.ControlAnswers == Attempts * 2 &&
                                    row.Answers[2] == Attempts && row.Answers[4] == Attempts))
                                    CheckWeb(row, warpAuto ? Math.Min(timeout, 2500) : timeout, testToken, webCache, warpAuto);
                                return row;
                            }, testToken).ConfigureAwait(false);
                            progress.Report(result);
                            return result;
                        }
                        finally { gate.Release(); }
                    }
                    catch (OperationCanceledException)
                    {
                        if (!warpAuto || cancellation.IsCancellationRequested) throw;
                        return null;
                    }
                });
                var results = await Task.WhenAll(tasks).ConfigureAwait(false);
                cancellation.ThrowIfCancellationRequested();
                if (results.Any(row => row == null) && onAutoDeadline != null) onAutoDeadline();
                return results.Where(row => row != null).OrderByDescending(row => row.VerifiedForeignChatGpt)
                    .ThenByDescending(row => row.WebAnswers).ThenByDescending(row => row.ControlAnswers)
                    .ThenBy(row => row.Median < 0 ? long.MaxValue : row.Median).ToArray();
            }
        }

        private static async Task<Tuple<IPAddress, int>> WaitForWarpDnsInterface(int timeout, CancellationToken cancellation)
        {
            var timer = Stopwatch.StartNew();
            do
            {
                cancellation.ThrowIfCancellationRequested();
                var adapter = NetworkInterface.GetAllNetworkInterfaces().FirstOrDefault(item =>
                    item.OperationalStatus == OperationalStatus.Up &&
                    item.Name.Equals(WarpTunnel.Name, StringComparison.OrdinalIgnoreCase));
                if (adapter != null)
                {
                    var properties = adapter.GetIPProperties();
                    var source = properties.UnicastAddresses.FirstOrDefault(item =>
                        item.Address.AddressFamily == AddressFamily.InterNetwork &&
                        item.DuplicateAddressDetectionState == DuplicateAddressDetectionState.Preferred);
                    var ipv4 = properties.GetIPv4Properties();
                    // The temporary full-IPv4 tunnel installs separate routes for the two halves of IPv4.
                    if (source != null && ipv4 != null &&
                        new[] { "9.9.9.9", "149.154.167.51" }.All(target =>
                        {
                            var route = Net.BestInterface(target);
                            return route != null && route.Id == adapter.Id;
                        }))
                        return Tuple.Create(source.Address, ipv4.Index);
                }
                await Task.Delay(200, cancellation).ConfigureAwait(false);
            }
            while (timer.ElapsedMilliseconds < Math.Max(8000, timeout));
            throw new InvalidOperationException("IPv4-адрес и маршруты временного WARP не готовы");
        }

        internal static Result CheckServices(Func<string, IPAddress[]> resolve, int timeout, CancellationToken token)
        {
            var result = new Result();
            foreach (int index in WebChecks)
            {
                token.ThrowIfCancellationRequested();
                result.Addresses[index] = string.Join(", ", resolve(Hosts[index]).Select(address => address.ToString()));
            }
            CheckWeb(result, timeout, token, new ConcurrentDictionary<string, Lazy<ProbeResult>>());
            return result;
        }

        private static int ServicePriority(ProbeResult result, int index, string country, bool requireWarp)
        {
            if (result == null) return 0;
            if (result.Ok && (requireWarp ? result.Route == "WARP" : IsEligibleRoute(result.Route)))
            {
                if (index != 2 || IsForeignCountry(country)) return 6;
                return country == null ? 5 : 4;
            }
            if (result.Ok) return 3;
            if (result.Error == "Регион недоступен" || result.HttpChallenge || result.HttpStatus != 0) return 2;
            return 1;
        }

        private static void CheckWeb(Result row, int timeout, CancellationToken cancellation,
            ConcurrentDictionary<string, Lazy<ProbeResult>> cache, bool requireWarp = false)
        {
            foreach (int index in WebChecks)
            {
                if (string.IsNullOrEmpty(row.Addresses[index])) continue;
                string host = Hosts[index];
                foreach (string value in row.Addresses[index].Split(new[] { ", " }, StringSplitOptions.RemoveEmptyEntries)
                    .Where(IsPublicWebAddress).Take(requireWarp ? 2 : 8))
                {
                    cancellation.ThrowIfCancellationRequested();
                    row.WebAttempts[index]++;
                    var probe = cache.GetOrAdd(host + "|" + value, key => new Lazy<ProbeResult>(
                        () => ProbeService(host, IPAddress.Parse(value), timeout))).Value;
                    string country = null, exitIp = null;
                    if (index == 2 && (probe.Ok || probe.HttpChallenge))
                    {
                        var trace = cache.GetOrAdd(host + "|trace|" + value, key => new Lazy<ProbeResult>(
                            () => Net.ProbeAt(host, true, timeout, true, IPAddress.Parse(value), "/cdn-cgi/trace", true))).Value;
                        if (trace.Ok && trace.Route == probe.Route)
                            ReadServiceLocation(trace.ResponseBody, out country, out exitIp);
                    }
                    int priority = ServicePriority(probe, index, country, requireWarp);
                    int previous = ServicePriority(row.Web[index], index, index == 2 ? row.ChatGptCountry : null, requireWarp);
                    if (priority > previous)
                    {
                        row.Web[index] = probe;
                        row.WebAddress[index] = value;
                        if (index == 2)
                        {
                            row.ChatGptCountry = country;
                            row.ChatGptIp = exitIp;
                        }
                    }
                    if (priority == 6) break;
                }
            }
        }

        private static bool IsEligibleRoute(string route)
        {
            return route == "WARP" || route == "напрямую";
        }

        private static bool IsForeignCountry(string country)
        {
            return country != null && country != "RU";
        }

        private static void ReadServiceLocation(string body, out string country, out string exitIp)
        {
            country = exitIp = null;
            if (string.IsNullOrEmpty(body)) return;
            var location = Regex.Match(body, @"(?m)^loc=([A-Z]{2})\r?$");
            var address = Regex.Match(body, @"(?m)^ip=([^\r\n]+)\r?$");
            IPAddress ip;
            string code = location.Groups[1].Value;
            if (!location.Success || code == "XX" || code == "ZZ" || !address.Success ||
                !IPAddress.TryParse(address.Groups[1].Value, out ip)) return;
            country = code;
            exitIp = ip.ToString();
        }

        private static bool IsPublicWebAddress(string value)
        {
            if (!IsUdpServer(value)) return false;
            byte[] ip = IPAddress.Parse(value).GetAddressBytes();
            return ip[0] != 0 && ip[0] != 10 && ip[0] != 127 && ip[0] < 224 &&
                !(ip[0] == 100 && ip[1] >= 64 && ip[1] <= 127) &&
                !(ip[0] == 169 && ip[1] == 254) && !(ip[0] == 172 && ip[1] >= 16 && ip[1] <= 31) &&
                !(ip[0] == 192 && ip[1] == 168) && !(ip[0] == 198 && (ip[1] == 18 || ip[1] == 19));
        }

        internal static Result Measure(string name, string endpoint, int timeout, CancellationToken cancellation,
            IPAddress sourceAddress = null, int interfaceIndex = 0)
        {
            string transport = ResolverTransport(endpoint);
            var result = new Result { Name = name, Address = endpoint, Transport = transport, Median = -1 };
            if (transport != "UDP" && transport != "DoH" && transport != "DoT") return result;
            Action<string> onUdpFailure = sourceAddress == null ? (Action<string>)null
                : reason => { result.UdpErrors.Add(reason); };
            var timings = new List<long>();
            foreach (int i in sourceAddress == null ? Enumerable.Range(0, Hosts.Length) : AutoChecks)
            {
                var addresses = new List<IPAddress>();
                var seen = new HashSet<IPAddress>();
                for (int trial = 0; trial < Attempts; trial++)
                {
                    cancellation.ThrowIfCancellationRequested();
                    var timer = Stopwatch.StartNew();
                    var response = transport == "DoH" ? GeoHideDns.ResolveHttps(Hosts[i], timeout, endpoint, cancellation)
                        : transport == "DoT" ? GeoHideDns.ResolveTls(Hosts[i], timeout, new Uri(endpoint), cancellation)
                        : GeoHideDns.ResolveUdp(Hosts[i], timeout, endpoint, 53, cancellation,
                            sourceAddress, interfaceIndex, onUdpFailure);
                    if (response.Length == 0) continue;
                    result.Answers[i]++;
                    if (i < 2) timings.Add(timer.ElapsedMilliseconds);
                    foreach (var address in response)
                        if (seen.Add(address)) addresses.Add(address);
                }
                result.Addresses[i] = string.Join(", ", addresses);
            }
            cancellation.ThrowIfCancellationRequested();
            if (timings.Count != 0)
            {
                timings.Sort();
                int middle = timings.Count / 2;
                result.Median = (timings[middle] + timings[(timings.Count - 1) / 2]) / 2;
            }
            return result;
        }

        private static string ResolverTransport(string endpoint)
        {
            IPAddress ip;
            if (IPAddress.TryParse(endpoint, out ip))
            {
                if (ip.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork)
                    return IsPublicWebAddress(endpoint) ? "UDP" : "Локальный IP";
                byte first = ip.GetAddressBytes()[0];
                return IPAddress.IsLoopback(ip) || ip.Equals(IPAddress.IPv6Any) || ip.IsIPv6LinkLocal ||
                    ip.IsIPv6Multicast || (first & 0xfe) == 0xfc ? "Локальный IP" : "UDP";
            }
            Uri uri;
            if (endpoint.Contains("[ID]") || endpoint.Contains("{") || endpoint.Contains("<") ||
                !Uri.TryCreate(endpoint, UriKind.Absolute, out uri)) return "Шаблон";
            switch (uri.Scheme)
            {
                case "https": return "DoH";
                case "tls": return "DoT";
                case "quic": return "DoQ";
                case "h3": return "DoH3";
                case "sdns": return "DNSCrypt";
                default: return uri.Scheme;
            }
        }
    }

    public sealed partial class WidgetController
    {
        private readonly ServiceDnsProxy serviceDns = new ServiceDnsProxy();

        private void ShowDnsBenchmark()
        {
            var dialog = WidgetModal("DNS WARP", Math.Min(980, SystemParameters.WorkArea.Width - 24));
            var panel = ModalBody(dialog, "ChatGPT · страна на маршруте сервиса  |  Gemini · проверка HTTPS");
            var timeout = new ComboBox { Width = 76, Height = 32, ItemsSource = new[] { "1 с", "2 с", "3 с", "5 с", "10 с" },
                SelectedIndex = 2, Margin = new Thickness(8, 0, 0, 0), Padding = new Thickness(8, 0, 8, 0),
                VerticalContentAlignment = VerticalAlignment.Center };
            System.Windows.Automation.AutomationProperties.SetName(timeout, "Таймаут DNS-запроса");
            var controls = new WrapPanel { Margin = new Thickness(0, 0, 0, 10) };
            controls.Children.Add(new TextBlock { Text = "Таймаут запроса", VerticalAlignment = VerticalAlignment.Center });
            controls.Children.Add(timeout);
            var scope = new ComboBox { Width = 135, Height = 32, Margin = new Thickness(16, 0, 0, 0),
                VerticalContentAlignment = VerticalAlignment.Center, SelectedIndex = 0,
                ItemsSource = new[] { "Smart DNS", "Весь каталог" } };
            System.Windows.Automation.AutomationProperties.SetName(scope, "Какие DNS проверять");
            controls.Children.Add(scope);
            var search = new TextBox { Width = 175, Height = 32, Margin = new Thickness(16, 0, 0, 0),
                Padding = new Thickness(8, 0, 8, 0), VerticalContentAlignment = VerticalAlignment.Center,
                Foreground = Text, Background = B("#191D26"), BorderBrush = B("#525B6D"), ToolTip = "Имя, IP или протокол" };
            System.Windows.Automation.AutomationProperties.SetName(search, "Фильтр по имени, IP или протоколу");
            controls.Children.Add(new TextBlock { Text = "Фильтр", Margin = new Thickness(16, 0, 0, 0),
                VerticalAlignment = VerticalAlignment.Center, Foreground = Muted });
            controls.Children.Add(search);
            var eligibleOnly = new CheckBox { Content = "Зарубежный выход", Foreground = Text,
                VerticalContentAlignment = VerticalAlignment.Center, VerticalAlignment = VerticalAlignment.Center,
                Margin = new Thickness(12, 0, 0, 0), ToolTip = "Показать только подтверждённый зарубежный выход для ChatGPT" };
            controls.Children.Add(eligibleOnly);
            panel.Children.Add(controls);
            var egressRow = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 0, 0, 10) };
            var egressFlag = new Image { Width = 18, Height = 12, Margin = new Thickness(0, 0, 7, 0), Visibility = Visibility.Collapsed };
            var egressText = new TextBlock { Text = "Выход WARP · проверяется при подборе DNS", Foreground = Muted };
            egressRow.Children.Add(egressFlag);
            egressRow.Children.Add(egressText);
            panel.Children.Add(egressRow);
            var rows = new StackPanel();
            var displayedResults = new List<DnsBenchmark.Result>();
            Func<DnsBenchmark.Result, bool> matchesFilter = row =>
                (eligibleOnly.IsChecked != true || row.VerifiedForeignChatGpt) &&
                (row.Name + " " + row.Address + " " + row.Transport).IndexOf(search.Text.Trim(),
                    StringComparison.OrdinalIgnoreCase) >= 0;
            Action renderFiltered = () =>
            {
                rows.Children.Clear();
                foreach (var row in displayedResults.Where(matchesFilter)) rows.Children.Add(DnsBenchmarkRow(null, row));
            };
            search.TextChanged += (s, e) => renderFiltered();
            eligibleOnly.Checked += (s, e) => renderFiltered();
            eligibleOnly.Unchecked += (s, e) => renderFiltered();
            string[] headings = { "Резолвер", "Медиана", "База", "ChatGPT", "Claude", "Gemini",
                "Qwen", "DeepSeek", "Telegram", "YouTube", "Discord" };
            panel.Children.Add(DnsBenchmarkRow(headings, null));
            var scroll = new ScrollViewer { Content = rows, VerticalScrollBarVisibility = ScrollBarVisibility.Visible,
                MaxHeight = Math.Min(360, SystemParameters.WorkArea.Height / 2), MinHeight = 96 };
            var scrollStyle = win.TryFindResource(typeof(System.Windows.Controls.Primitives.ScrollBar));
            if (scrollStyle != null) scroll.Resources[typeof(System.Windows.Controls.Primitives.ScrollBar)] = scrollStyle;
            panel.Children.Add(scroll);
            Func<int> selectedCount = () => scope.SelectedIndex == 0 ? DnsBenchmark.SmartCount : DnsBenchmark.Count;
            var status = new TextBlock { Text = "Адресов к проверке · " + selectedCount(),
                Foreground = Muted, VerticalAlignment = VerticalAlignment.Center, TextTrimming = TextTrimming.CharacterEllipsis };
            var footer = new DockPanel { Margin = new Thickness(0, 12, 0, 0) };
            var start = new Button { Content = "Подобрать DNS", Style = (Style)win.FindResource("PrimaryBtn"),
                Margin = new Thickness(8, 0, 0, 0), Width = 148, Height = 32, Padding = new Thickness(10, 0, 10, 0) };
            DockPanel.SetDock(start, Dock.Right);
            footer.Children.Add(start);
            var copyReport = new Button { Content = "Экспорт .txt", Style = (Style)win.FindResource("Btn"),
                Height = 32, Margin = new Thickness(8, 0, 0, 0), IsEnabled = false };
            DockPanel.SetDock(copyReport, Dock.Right);
            footer.Children.Add(copyReport);
            footer.Children.Add(status);
            panel.Children.Add(footer);
            scope.SelectionChanged += (s, e) => status.Text = "Адресов к следующей проверке · " + selectedCount();
            copyReport.Click += (s, e) =>
            {
                var report = new List<string> { "Резолвер\tАдрес\tПротокол\tМедиана DNS, мс\tБаза\tChatGPT\tСтрана ChatGPT\tМаршрут ChatGPT\tIP назначения ChatGPT\tGemini\tClaude\tQwen\tDeepSeek\tTelegram\tYouTube\tDiscord" };
                foreach (var row in displayedResults.Where(matchesFilter))
                {
                    var chat = row.Web[2];
                    report.Add(string.Join("\t", new[] { row.Name, row.Address, row.Transport,
                        row.Median < 0 ? "" : row.Median.ToString(), row.ControlAnswers + "/4", DnsWebLabel(chat),
                        row.ChatGptCountry, chat == null ? "" : chat.Route, row.WebAddress[2], DnsWebLabel(row.Web[4]) }
                        .Concat(new[] { 3, 5, 6, 7, 8, 9 }.Select(index => row.Answers[index] + "/2"))));
                }
                if (ExportReport(string.Join(Environment.NewLine, report), "dns-warp", dialog))
                    copyReport.Content = "Сохранено";
            };
            var dnsPanel = new DockPanel { Margin = new Thickness(0, 14, 0, 0) };
            var saveDns = new Button { Content = "Сохранить вручную", Style = (Style)win.FindResource("Btn"),
                Margin = new Thickness(8, 0, 0, 0), Width = 148, Height = 32, Padding = new Thickness(10, 0, 10, 0),
                VerticalAlignment = VerticalAlignment.Bottom };
            DockPanel.SetDock(saveDns, Dock.Right);
            dnsPanel.Children.Add(saveDns);
            var selectors = new System.Windows.Controls.Primitives.UniformGrid { Rows = 1 };
            var primary = WarpDnsSelector(new Thickness(0, 0, 4, 0));
            var secondary = WarpDnsSelector(new Thickness(4, 0, 0, 0));
            var dnsBoxes = new[] { primary, secondary };
            string[] labels = { "Основной DNS", "Резервный DNS" };
            for (int i = 0; i < dnsBoxes.Length; i++)
            {
                var field = new StackPanel();
                field.Children.Add(new TextBlock { Text = labels[i], Foreground = Muted, Margin = new Thickness(9, 0, 0, 4) });
                System.Windows.Automation.AutomationProperties.SetName(dnsBoxes[i], labels[i]);
                field.Children.Add(dnsBoxes[i]);
                selectors.Children.Add(field);
            }
            dnsPanel.Children.Add(selectors);
            panel.Children.Add(dnsPanel);
            var dnsHint = new TextBlock { Text = "DNS WARP · IPv4 UDP · применяется при следующем подключении",
                Foreground = Muted, TextTrimming = TextTrimming.CharacterEllipsis, Margin = new Thickness(0, 6, 0, 0) };
            panel.Children.Add(dnsHint);
            var localRow = new DockPanel { Margin = new Thickness(0, 10, 0, 0) };
            var localButton = new Button { Content = serviceDns.Running ? "Остановить DNS" : "Запустить DNS",
                Style = (Style)win.FindResource("Btn"), Width = 148, Height = 32,
                Margin = new Thickness(8, 0, 0, 0), Padding = new Thickness(10, 0, 10, 0),
                IsEnabled = serviceDns.Running };
            var localStatus = new TextBlock { Text = serviceDns.Running ? "Локальный DNS · 127.0.0.1:" + ServiceDnsProxy.Port :
                "DNS по сервисам · сначала запустите подбор", Foreground = Muted,
                VerticalAlignment = VerticalAlignment.Center, TextTrimming = TextTrimming.CharacterEllipsis };
            DockPanel.SetDock(localButton, Dock.Right);
            localRow.Children.Add(localButton);
            localRow.Children.Add(localStatus);
            panel.Children.Add(localRow);
            string[] chatDns = new string[0], geminiDns = new string[0];
            string generalDns = null;
            localButton.Click += async (s, e) =>
            {
                localButton.IsEnabled = false;
                start.IsEnabled = false;
                try
                {
                    if (serviceDns.Running)
                    {
                        serviceDns.Stop();
                        localStatus.Text = "Локальный DNS остановлен";
                    }
                    else
                    {
                        localStatus.Text = "Запуск локального DNS…";
                        bool generalReady = await serviceDns.Start(chatDns, geminiDns, generalDns);
                        localStatus.Text = "127.0.0.1:" + ServiceDnsProxy.Port + " · DNS сервисов ответил" +
                            (generalReady ? " · общий DNS ответил" : " · общий DNS не ответил");
                    }
                }
                catch (Exception ex) { localStatus.Text = ex.Message; }
                finally
                {
                    localButton.Content = serviceDns.Running ? "Остановить DNS" : "Запустить DNS";
                    localButton.IsEnabled = serviceDns.Running || chatDns.Length > 0 || geminiDns.Length > 0;
                    start.IsEnabled = true;
                }
            };
            var saved = settings.Get("warpCustomDns", "").Split(',');
            if (saved[0].Length == 0 && settings.GetBool("warpGeoHide")) saved = GeoHideDns.Servers.Split(',');
            FillWarpDnsOptions(primary, "Из профиля", saved[0].Trim(), null);
            FillWarpDnsOptions(secondary, "Без резервного", saved.Length > 1 ? saved[1].Trim() : "", null);
            Action<string, string> savePair = (first, second) =>
            {
                G<CheckBox>("ChkWarpGeoHide").IsChecked = false;
                settings.Set("warpCustomDns", second.Length > 0 ? first + "," + second : first);
                dnsHint.Text = WarpAppsOnly
                    ? "Сохранено · доступно после выхода из режима «Приложения в WARP»"
                    : "Сохранено · применяется при следующем подключении WARP";
            };
            saveDns.Click += (s, e) =>
            {
                string first = primary.SelectedValue as string ?? "";
                string second = secondary.SelectedValue as string ?? "";
                if (second.Length > 0 && (first.Length == 0 || first == second))
                {
                    dnsHint.Text = "Для резервного DNS выберите другой адрес и укажите основной.";
                    return;
                }
                savePair(first, second);
            };
            CancellationTokenSource run = null;
            bool closed = false;
            dialog.Closed += (s, e) =>
            {
                closed = true;
                if (run != null) run.Cancel();
            };
            start.Click += async (s, e) =>
            {
                if (run != null)
                {
                    start.IsEnabled = false;
                    run.Cancel();
                    return;
                }
                var cancellation = new CancellationTokenSource();
                run = cancellation;
                rows.Children.Clear();
                displayedResults.Clear();
                copyReport.Content = "Экспорт .txt";
                copyReport.IsEnabled = false;
                start.Content = "Остановить";
                egressFlag.Visibility = Visibility.Collapsed;
                egressFlag.Source = null;
                egressText.Foreground = Muted;
                egressText.Text = "Выход WARP · проверяю…";
                timeout.IsEnabled = false;
                scope.IsEnabled = false;
                primary.IsEnabled = secondary.IsEnabled = saveDns.IsEnabled = false;
                localButton.IsEnabled = false;
                chatDns = geminiDns = new string[0];
                bool smartOnly = scope.SelectedIndex == 0;
                int total = selectedCount();
                status.Text = "Готово 0 / " + total;
                var progress = new Progress<DnsBenchmark.Result>(result =>
                {
                    if (closed || run != cancellation) return;
                    displayedResults.Add(result);
                    if (matchesFilter(result)) rows.Children.Add(DnsBenchmarkRow(null, result));
                    status.Text = "Готово " + displayedResults.Count + " / " + total;
                });
                try
                {
                    int[] seconds = { 1, 2, 3, 5, 10 };
                    int timeoutMs = seconds[timeout.SelectedIndex] * 1000;
                    var results = await DnsBenchmark.Run(timeoutMs, smartOnly, cancellation.Token, progress);
                    if (closed) return;
                    var egress = await Task.Run(() => CheckCloudflareEgress(timeoutMs, cancellation.Token));
                    cancellation.Token.ThrowIfCancellationRequested();
                    if (closed) return;
                    egressText.Text = "Выход по Cloudflare Trace · " + egress;
                    egressText.Foreground = egress.IsForeignWarp ? B("#79E5B6") : Amber;
                    if (egress.Country != null)
                    {
                        var flag = WarpRouteInfo.Flag(egress.Country);
                        var updateFlag = flag.ContinueWith(task => dialog.Dispatcher.InvokeAsync(() =>
                        {
                            if (!closed && task.Status == TaskStatus.RanToCompletion && task.Result != null &&
                                egressText.Text == "Выход по Cloudflare Trace · " + egress)
                            {
                                egressFlag.Source = task.Result;
                                egressFlag.Visibility = Visibility.Visible;
                            }
                        }));
                    }
                    displayedResults.Clear();
                    displayedResults.AddRange(results);
                    renderFiltered();
                    var best = DnsBenchmark.Recommend(results);
                    var responsive = results.Where(row => row.ControlAnswers > 0).OrderByDescending(row => row.ControlAnswers)
                        .ThenBy(row => row.Median).ToArray();
                    generalDns = responsive.Where(row => DnsBenchmark.IsUdpServer(row.Address))
                        .Select(row => row.Address).FirstOrDefault() ?? "1.1.1.1";
                    chatDns = responsive.Where(row => DnsBenchmark.ServiceAvailable(row, 2))
                        .OrderByDescending(row => row.VerifiedForeignChatGpt).Take(2).Select(row => row.Address).ToArray();
                    geminiDns = responsive.Where(row => DnsBenchmark.ServiceAvailable(row, 4))
                        .Take(2).Select(row => row.Address).ToArray();
                    if (!serviceDns.Running) localStatus.Text = chatDns.Length > 0 || geminiDns.Length > 0
                        ? "DNS по сервисам готов к запуску · Windows DNS без изменений"
                        : "DNS по сервисам · HTTPS не подтверждён";
                    string first = best.Length == 0 ? primary.SelectedValue as string : best[0].Address;
                    string second = best.Length == 0 ? secondary.SelectedValue as string : best.Length == 2 ? best[1].Address : "";
                    FillWarpDnsOptions(primary, "Из профиля", first, results);
                    FillWarpDnsOptions(secondary, "Без резервного", second, results);
                    if (best.Length > 0) dnsHint.Text = "DNS рекомендован · нажмите «Сохранить»";
                    else if (results.Any(row => row.ControlAnswers > 0 && row.Web.Any(probe => probe != null && probe.HttpChallenge)))
                        dnsHint.Text = "DNS отвечает · нужна проверка в браузере";
                    else dnsHint.Text = "HTTPS обоих сервисов не подтверждён";
                    status.Text = "DNS ответил: " + results.Count(row => row.Answers.Any(count => count > 0)) + " / " + results.Length
                        + " · зарубежный ChatGPT: " + results.Count(row => row.VerifiedForeignChatGpt)
                        + " · Gemini HTTPS: " + results.Count(row => row.Web[4] != null && row.Web[4].Ok);
                }
                catch (OperationCanceledException)
                {
                    if (!closed)
                    {
                        status.Text = "Остановлено · готово " + displayedResults.Count + " / " + total;
                        egressText.Text = "Выход WARP · проверка отменена";
                    }
                }
                catch (Exception ex)
                {
                    if (!closed) status.Text = "Ошибка теста DNS · " + ex.Message;
                }
                finally
                {
                    run = null;
                    cancellation.Dispose();
                    if (!closed)
                    {
                        start.Content = "Подобрать DNS";
                        start.IsEnabled = true;
                        timeout.IsEnabled = true;
                        scope.IsEnabled = true;
                        copyReport.IsEnabled = displayedResults.Count > 0;
                        primary.IsEnabled = secondary.IsEnabled = saveDns.IsEnabled = true;
                        localButton.IsEnabled = serviceDns.Running || chatDns.Length > 0 || geminiDns.Length > 0;
                    }
                }
            };
            if (shotPath != null && Array.IndexOf(args, "--shot-dns-results") >= 0)
            {
                string[] providers = { "Tamaev DNS", "Без межаў DNS", "MagicDNS", "Geodema DNS", "Перевал Free", "GeoHide EU" };
                string[] addresses = { "https://tamaev-gifts.xyz/dns-query", "181.215.40.49",
                    "https://dns.magicdns.ru/dns-query", "179.236.130.10", "153.80.200.170", "37.221.93.128" };
                string[] countries = { "DE", "NL", "DE", "GB", "US", "NL" };
                int[] medians = { 118, 154, 156, 157, 167, 149 };
                for (int i = 0; i < providers.Length; i++)
                {
                    var result = new DnsBenchmark.Result { Name = providers[i], Address = addresses[i], Median = medians[i],
                        Transport = addresses[i].StartsWith("https://", StringComparison.Ordinal) ? "DoH" : "UDP",
                        ChatGptCountry = countries[i] };
                    for (int j = 0; j < result.Answers.Length; j++) result.Answers[j] = 2;
                    result.Web[2] = new ProbeResult { Ok = true, Route = "WARP", HttpStatus = 200 };
                    result.Web[4] = i < 5 ? new ProbeResult { Ok = true, Route = "WARP", HttpStatus = 200 } :
                        new ProbeResult { Error = "TCP", Route = "WARP" };
                    displayedResults.Add(result);
                }
                renderFiltered();
                status.Text = "DNS ответил: 6 / 6 · зарубежный ChatGPT: 6 · Gemini HTTPS: 5";
                egressText.Text = "Выход WARP · пример результатов";
                copyReport.IsEnabled = true;
            }
            ShowWidgetModal(dialog, panel);
        }

        private static ComboBox WarpDnsSelector(Thickness margin)
        {
            return new ComboBox { Height = 32, Margin = margin, Padding = new Thickness(8, 0, 8, 0),
                VerticalContentAlignment = VerticalAlignment.Center, DisplayMemberPath = "Key", SelectedValuePath = "Value" };
        }

        private static void FillWarpDnsOptions(ComboBox box, string defaultLabel, string selected, DnsBenchmark.Result[] results)
        {
            var options = new List<KeyValuePair<string, string>> { new KeyValuePair<string, string>(defaultLabel, "") };
            if (results == null)
            {
                foreach (var entry in DnsBenchmark.UdpServers())
                    options.Add(new KeyValuePair<string, string>(entry[0] + " · " + entry[1], entry[1]));
            }
            else
            {
                var measured = new HashSet<string>(StringComparer.Ordinal);
                foreach (var result in results.Where(row => row.Transport == "UDP" && DnsBenchmark.IsUdpServer(row.Address)))
                {
                    measured.Add(result.Address);
                    options.Add(new KeyValuePair<string, string>(result.Name + " · " + result.Address +
                        (result.Median < 0 ? " · нет медианы" : " · " + result.Median + " мс") +
                        " · " + result.ControlAnswers + "/4", result.Address));
                }
                foreach (var entry in DnsBenchmark.UdpServers().Where(row => !measured.Contains(row[1])))
                    options.Add(new KeyValuePair<string, string>(entry[0] + " · " + entry[1], entry[1]));
            }
            box.ItemsSource = options;
            box.SelectedValue = selected ?? "";
            if (box.SelectedIndex < 0) box.SelectedIndex = 0;
        }

        private Grid DnsBenchmarkRow(string[] headings, DnsBenchmark.Result result)
        {
            bool header = headings != null;
            var row = new Grid { Margin = new Thickness(0, 0, header ? SystemParameters.VerticalScrollBarWidth : 0, 1),
                Background = B(header ? "#242730" : "#191D26") };
            string[] values = headings;
            if (!header)
            {
                values = new[] { result.Name + " · " + result.Transport,
                    result.Median < 0 ? "—" : result.Median + " мс", result.ControlAnswers + "/4" }
                    .Concat(result.Answers.Skip(2).Select((count, index) =>
                        index == 0 || index == 2
                            ? index == 0 ? ChatGptWebLabel(result) : DnsWebLabel(result.Web[index + 2])
                            : count + "/" + DnsBenchmark.Attempts)).ToArray();
            }
            for (int i = 0; i < values.Length; i++)
            {
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(i == 0 ? 3.4 : 1, GridUnitType.Star) });
                var cell = new TextBlock { Text = values[i], Foreground = header ? Muted : Text, FontSize = 12,
                    Margin = new Thickness(5, 6, 5, 6), TextTrimming = TextTrimming.CharacterEllipsis,
                    TextAlignment = i == 0 ? TextAlignment.Left : TextAlignment.Center };
                if (!header && i == 0)
                {
                    if (result.Transport == "UDP") cell.Text += " " + result.Address;
                    cell.ToolTip = result.Transport + " · " + result.Address +
                        (result.Transport == "UDP" || result.Transport == "DoH" || result.Transport == "DoT"
                            ? "" : Environment.NewLine + "Адрес из каталога · измерение недоступно");
                }
                if (!header && i >= 3)
                {
                    int host = i - 1;
                    cell.Foreground = B(result.Answers[host] == 0 ? "#FF9A9F" :
                        result.Answers[host] == DnsBenchmark.Attempts ? "#79E5B6" : "#FFCE83");
                    cell.ToolTip = DnsBenchmark.Hosts[host] + " · " + (string.IsNullOrEmpty(result.Addresses[host])
                        ? "Нет IPv4-ответа" : result.Addresses[host]);
                    if (host == 2 || host == 4)
                    {
                        var web = result.Web[host];
                        bool verified = DnsBenchmark.ServiceAvailable(result, host);
                        cell.Foreground = B(verified ? "#79E5B6" :
                            web != null && (web.HttpChallenge || (host == 2 && web.HttpStatus == 403) ||
                                (web.Ok && (host != 2 || result.ChatGptCountry != "RU")))
                                ? "#FFCE83" : "#FF9A9F");
                        cell.ToolTip += web == null ? " · HTTPS не проверен" :
                            " · " + (web.Ok ? "HTTP 2xx" : web.Error) + " · " + web.Route +
                            Environment.NewLine + "Проверенный адрес: " + result.WebAddress[host] +
                            " · проверено адресов: " + result.WebAttempts[host];
                        if (host == 2 && web != null)
                        {
                            cell.ToolTip += result.ChatGptCountry == null ? " · страна не подтверждена" :
                                " · ChatGPT trace: " + result.ChatGptIp + " · " + result.ChatGptCountry;
                            if (web.HttpStatus == 403)
                                cell.ToolTip += Environment.NewLine + "403 получен запросом виджета. Доступность в браузере не проверена.";
                        }
                    }
                }
                if (!header && i == 1)
                    cell.Foreground = B(result.Median < 0 ? "#FF9A9F" :
                        result.Median <= 100 ? "#79E5B6" : result.Median <= 300 ? "#FFCE83" : "#FF9A9F");
                if (!header && i == 2)
                    cell.Foreground = B(result.ControlAnswers == 0 ? "#FF9A9F" :
                        result.ControlAnswers == DnsBenchmark.Attempts * 2 ? "#79E5B6" : "#FFCE83");
                Grid.SetColumn(cell, i);
                row.Children.Add(cell);
            }
            return row;
        }

        private static string ChatGptWebLabel(DnsBenchmark.Result row)
        {
            var probe = row.Web[2];
            if (probe == null || row.ChatGptCountry == null)
                return DnsWebLabel(probe);
            if (probe.Error == "Регион недоступен" || probe.HttpChallenge || probe.Error == "Требуется вход")
                return DnsWebLabel(probe);
            if (probe.Ok) return row.ChatGptCountry == "RU" ? "HTTPS · RU" : "HTTPS · " + row.ChatGptCountry;
            return row.ChatGptCountry + (probe.HttpStatus >= 300 ? " · " + probe.HttpStatus : " · ?");
        }

        private static string DnsWebLabel(ProbeResult probe)
        {
            if (probe == null) return "—";
            if (probe.Ok) return "HTTPS ✓";
            if (probe.Error == "Регион недоступен" || probe.Error == "Требуется вход" ||
                probe.Error == "Проверка Google") return probe.Error;
            if (probe.HttpChallenge) return "Проверка браузера";
            if (probe.HttpStatus >= 300) return "HTTP " + probe.HttpStatus;
            return probe.Error == "TCP" || probe.Error == "TLS" ? probe.Error : "HTTPS —";
        }
    }
}
