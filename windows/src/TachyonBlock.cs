using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;

namespace ZapretWidget
{
    internal static class TachyonBlock
    {
        private const string Begin = "# BEGIN ZAPRET WIDGET TACHYON BLOCK";
        private const string End = "# END ZAPRET WIDGET TACHYON BLOCK";
        private const string RulePrefix = "Zapret Widget Tachyon Block {5EED5120-503E-46A0-AD70-F0BCCF0B8389} ";
        private static readonly Encoding ByteEncoding = Encoding.GetEncoding(28591);

        [DllImport("dnsapi.dll")]
        private static extern bool DnsFlushResolverCache();

        internal static string BuildHosts(string original, IEnumerable<string> domains)
        {
            if (original.IndexOf('\0') >= 0) throw new InvalidDataException("hosts имеет неподдерживаемую кодировку");
            const string newline = "\r\n";
            int start = original.IndexOf(newline + Begin + newline, StringComparison.Ordinal);
            int end = original.IndexOf(newline + End + newline, StringComparison.Ordinal);
            if (start >= 0 || end >= 0)
            {
                if (start < 0 || end < start ||
                    original.IndexOf(newline + Begin + newline, start + 1, StringComparison.Ordinal) >= 0 ||
                    original.IndexOf(newline + End + newline, end + 1, StringComparison.Ordinal) >= 0)
                    throw new InvalidDataException("Повреждён раздел Tachyon в hosts");
                original = original.Remove(start, end + newline.Length + End.Length + newline.Length - start);
            }
            var list = domains.Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
            if (list.Length == 0) return original;
            var result = new StringBuilder(original);
            result.Append(newline).Append(Begin).Append(newline);
            foreach (string domain in list)
            {
                result.Append("0.0.0.0 ").Append(domain).Append(newline);
                result.Append(":: ").Append(domain).Append(newline);
            }
            return result.Append(End).Append(newline).ToString();
        }

        internal static void Apply(IEnumerable<string> domains, IEnumerable<string> subnets)
        {
            string path = Path.Combine(Environment.SystemDirectory, "drivers", "etc", "hosts");
            string before = ByteEncoding.GetString(File.ReadAllBytes(path));
            string next = BuildHosts(before, domains);
            var addresses = subnets.Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
            dynamic policy = Activator.CreateInstance(Type.GetTypeFromProgID("HNetCfg.FwPolicy2", true));
            var previous = new Dictionary<int, string>();
            foreach (dynamic rule in policy.Rules)
            {
                string name = rule.Name;
                int index;
                if (name.StartsWith(RulePrefix, StringComparison.Ordinal) && int.TryParse(name.Substring(RulePrefix.Length), out index))
                    previous[index] = rule.RemoteAddresses;
            }
            var current = new Dictionary<int, string>(previous);
            try
            {
                var desired = new Dictionary<int, string>();
                for (int i = 0; i < addresses.Length; i += 256)
                    desired.Add(i / 256, string.Join(",", addresses.Skip(i).Take(256)));
                ApplyFirewall(policy, current, desired);
                if (next != before) WriteHosts(path, next);
            }
            catch
            {
                ApplyFirewall(policy, current, previous);
                throw;
            }
            if (next != before) DnsFlushResolverCache();
        }

        private static void ApplyFirewall(dynamic policy, Dictionary<int, string> current, Dictionary<int, string> desired)
        {
            foreach (var item in desired)
            {
                string old;
                if (current.TryGetValue(item.Key, out old) && old == item.Value) continue;
                string name = RulePrefix + item.Key;
                if (old != null) policy.Rules.Item(name).RemoteAddresses = item.Value;
                else
                {
                    dynamic rule = Activator.CreateInstance(Type.GetTypeFromProgID("HNetCfg.FWRule", true));
                    rule.Name = name;
                    rule.Description = "Исходящие CIDR из наборов Tachyon Block";
                    rule.Direction = 2; // NET_FW_RULE_DIR_OUT
                    rule.Action = 0; // NET_FW_ACTION_BLOCK
                    rule.Protocol = 256; // NET_FW_IP_PROTOCOL_ANY
                    rule.Profiles = int.MaxValue;
                    rule.RemoteAddresses = item.Value;
                    rule.Enabled = true;
                    policy.Rules.Add(rule);
                }
                current[item.Key] = item.Value;
            }
            foreach (int index in current.Keys.Where(index => !desired.ContainsKey(index)).ToArray())
            {
                policy.Rules.Remove(RulePrefix + index);
                current.Remove(index);
            }
        }

        private static void WriteHosts(string path, string content)
        {
            string pending = Path.Combine(Path.GetDirectoryName(path), "hosts.zapret-" + Guid.NewGuid().ToString("N"));
            try
            {
                File.WriteAllBytes(pending, ByteEncoding.GetBytes(content));
                File.Replace(pending, path, null);
            }
            finally { if (File.Exists(pending)) File.Delete(pending); }
        }
    }
}
