using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.RegularExpressions;

namespace GoyDPI
{
    /// <summary>Parsing, strict validation and saving of the user's zapret lists.</summary>
    public static class ListTools
    {
        public sealed class Kind
        {
            public string File, Title, Hint, Example, Placeholder;
            public bool IsIp;
        }

        public static readonly Kind General = new Kind
        {
            File = "list-general-user.txt", Title = "Обход", Example = "example.com или ссылка",
            Hint = "Сайты для обхода, вместе с поддоменами",
            Placeholder = "domain.example.abc"
        };
        public static readonly Kind Exclude = new Kind
        {
            File = "list-exclude-user.txt", Title = "Исключения", Example = "bank.example",
            Hint = "Сайты, которые zapret не трогает",
            Placeholder = "domain.example.abc"
        };
        public static readonly Kind IpExclude = new Kind
        {
            File = "ipset-exclude-user.txt", Title = "IP-исключения", Example = "192.0.2.10 или 192.0.2.0/24",
            Hint = "IP и подсети, которые zapret не трогает",
            Placeholder = "203.0.113.113/32", IsIp = true
        };
        public static readonly Kind[] Kinds = { General, Exclude, IpExclude };
        internal static readonly Kind TachyonDomains = new Kind { File = "tachyon-domains.txt", Title = "Tachyon · домены", Placeholder = General.Placeholder };
        internal static readonly Kind TachyonSubnets = new Kind { File = "tachyon-subnets.txt", Title = "Tachyon · подсети", Placeholder = "192.0.2.1/32", IsIp = true };
        internal static readonly Kind WidgetServices = new Kind { File = "widget-services.txt", Title = "Сервисы виджета", Placeholder = General.Placeholder };
        internal static readonly Kind TachyonDirectDomains = new Kind { File = "tachyon-direct-domains.txt", Title = "Tachyon · Direct", Placeholder = General.Placeholder };
        internal static readonly Kind TachyonDirectSubnets = new Kind { File = "tachyon-direct-subnets.txt", Title = "Tachyon · Direct IP", IsIp = true };
        internal static readonly Kind TachyonBlockDomains = new Kind { File = "tachyon-block-domains.txt", Title = "Tachyon · Block", Placeholder = General.Placeholder };
        internal static readonly Kind TachyonBlockSubnets = new Kind { File = "tachyon-block-subnets.txt", Title = "Tachyon · Block IP", IsIp = true };
        internal static readonly Kind[] Managed = { TachyonDomains, TachyonSubnets, WidgetServices, TachyonDirectDomains,
            TachyonDirectSubnets, TachyonBlockDomains, TachyonBlockSubnets };

        internal static string[] ServiceDomains()
        {
            return TgBridge.RelayChoices().Concat(WarpTunnel.RegistrationHosts()).Concat(new[]
            {
                "web.telegram.org", "warp-generation-config.github.io", "api.github.com", "github.com",
                "raw.githubusercontent.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com",
                "cdn.jsdelivr.net", "fastly.jsdelivr.net", "testingcf.jsdelivr.net", "gcore.jsdelivr.net"
            }).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
        }

        private const int MaxEntries = 20000;
        private static readonly Regex DomainRegex = new Regex(@"^(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+(xn--[a-z0-9-]{2,59}|[a-z]{2,63})$", RegexOptions.Compiled);
        private static readonly Regex Ipv4Regex = new Regex(@"^\d{1,3}(\.\d{1,3}){3}$", RegexOptions.Compiled);

        public static bool Normalize(Kind kind, string input, out string value, out string error)
        {
            return kind.IsIp ? NormalizeIp(input, out value, out error) : NormalizeDomain(input, out value, out error);
        }

        private static bool NormalizeDomain(string input, out string value, out string error)
        {
            value = null;
            error = null;
            string s = (input ?? "").Trim().ToLowerInvariant();
            s = Regex.Replace(s, @"^[a-z][a-z0-9+.\-]*://", "");
            int at = s.IndexOfAny(new[] { '/', '?', '#' });
            if (at >= 0) s = s.Substring(0, at);
            at = s.LastIndexOf('@');
            if (at >= 0) s = s.Substring(at + 1);
            s = Regex.Replace(s, @":\d+$", "");
            if (s.StartsWith("*.")) s = s.Substring(2);
            s = s.Trim('.');
            if (s.Length == 0) { error = "Введите домен"; return false; }

            IPAddress ip;
            if (IPAddress.TryParse(s, out ip)) { error = "Это IP-адрес, здесь нужен домен"; return false; }
            try { s = new IdnMapping().GetAscii(s); }
            catch (ArgumentException) { error = "Некорректный домен"; return false; }
            if (!DomainRegex.IsMatch(s)) { error = "Некорректный домен"; return false; }
            value = s;
            return true;
        }

        private static bool NormalizeIp(string input, out string value, out string error)
        {
            value = null;
            error = "Некорректный IP-адрес или подсеть";
            string[] parts = (input ?? "").Trim().Split('/');
            if (parts.Length > 2) return false;
            IPAddress ip;
            if (!IPAddress.TryParse(parts[0], out ip)) return false;
            bool v4 = ip.AddressFamily == AddressFamily.InterNetwork;
            if (v4 && !Ipv4Regex.IsMatch(parts[0])) return false;
            string text = ip.ToString();
            if (parts.Length == 2)
            {
                int prefix;
                if (!int.TryParse(parts[1], NumberStyles.None, CultureInfo.InvariantCulture, out prefix) || prefix > (v4 ? 32 : 128)) return false;
                if (prefix == 0) { error = "Подсеть /0 охватывает весь интернет"; return false; }
                text += "/" + prefix;
            }
            value = text;
            error = null;
            return true;
        }

        public static void Read(string root, Kind kind, List<string> entries, List<string> comments)
        {
            string file = Path.Combine(root, "lists", kind.File);
            if (!File.Exists(file)) return;
            foreach (string raw in File.ReadAllLines(file))
            {
                string line = raw.Trim();
                if (line.Length == 0 || line == kind.Placeholder) continue;
                if (line.StartsWith("#")) comments.Add(line);
                else if (!entries.Contains(line)) entries.Add(line);
            }
        }

        public static HashSet<string> ReadBuiltIn(string root)
        {
            var set = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (string name in new[] { "list-general.txt", "list-google.txt" })
            {
                try
                {
                    foreach (string line in File.ReadAllLines(Path.Combine(root, "lists", name)))
                        if (line.Trim().Length > 0) set.Add(line.Trim());
                }
                catch { }
            }
            return set;
        }

        /// <summary>True when a domain or one of its parent domains is in the set.</summary>
        public static bool CoveredBy(ICollection<string> set, string domain)
        {
            string d = domain;
            while (true)
            {
                if (set.Contains(d)) return true;
                int dot = d.IndexOf('.');
                if (dot < 0) return false;
                d = d.Substring(dot + 1);
            }
        }

        public static void WritePending(string dir, Kind kind, IEnumerable<string> comments, IEnumerable<string> entries)
        {
            Directory.CreateDirectory(dir);
            File.WriteAllLines(Path.Combine(dir, kind.File), comments.Concat(entries), new UTF8Encoding(false));
        }

        /// <summary>Runs elevated. Everything from the user-writable folder is validated again before it is saved.</summary>
        public static void ApplyPending(string root, string pendingDir)
        {
            if (string.IsNullOrEmpty(pendingDir) || !Directory.Exists(pendingDir))
                throw new InvalidOperationException("Нет данных для сохранения");

            var output = new Dictionary<Kind, List<string>>();
            foreach (Kind kind in Kinds.Concat(Managed))
            {
                string file = Path.Combine(pendingDir, kind.File);
                if (!File.Exists(file)) continue;
                bool tachyon = Managed.Contains(kind) && kind != WidgetServices;
                if (new FileInfo(file).Length > 32 * 1024 * 1024) throw new InvalidOperationException("Слишком большой файл");
                string[] lines = File.ReadAllLines(file, Encoding.UTF8);
                if (lines.Length > (tachyon ? 500000 : MaxEntries)) throw new InvalidOperationException("Слишком большой список: " + kind.Title);

                var comments = new List<string>();
                var entries = new List<string>();
                var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                foreach (string raw in lines)
                {
                    string line = raw.Trim();
                    if (line.Length == 0) continue;
                    if (line.StartsWith("#"))
                    {
                        if (line.Length <= 300 && !line.Any(char.IsControl)) comments.Add(line);
                        continue;
                    }
                    string value = null, error;
                    if (line != kind.Placeholder && !Normalize(kind, line, out value, out error))
                        throw new InvalidOperationException("Ошибка в списке «" + kind.Title + "»: " + line);
                    if (line != kind.Placeholder && seen.Add(line)) entries.Add(tachyon ? value : line);
                }
                // zapret requires list files to be non-empty, so a harmless placeholder always stays.
                var result = new List<string>(comments);
                if (!Managed.Contains(kind)) result.Add(kind.Placeholder);
                result.AddRange(entries);
                output[kind] = result;
            }

            List<string> blockedDomains, blockedSubnets;
            if (output.TryGetValue(TachyonBlockDomains, out blockedDomains) && output.TryGetValue(TachyonBlockSubnets, out blockedSubnets))
                TachyonBlock.Apply(blockedDomains.Where(line => !line.StartsWith("#")), blockedSubnets.Where(line => !line.StartsWith("#")));
            foreach (KeyValuePair<Kind, List<string>> pair in output)
            {
                string target = Path.Combine(root, "lists", pair.Key.File);
                string temp = target + ".new";
                File.WriteAllLines(temp, pair.Value, new UTF8Encoding(false));
                if (File.Exists(target)) File.Replace(temp, target, null);
                else File.Move(temp, target);
            }
        }
    }
}
