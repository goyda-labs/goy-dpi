using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading.Tasks;

namespace ZapretWidget
{
    /// <summary>AES-256-CTR, the stream cipher of MTProto transport obfuscation. Keystream is made 64 blocks at a time.</summary>
    internal sealed class AesCtr : IDisposable
    {
        private readonly System.Security.Cryptography.ICryptoTransform aes;
        private readonly byte[] counter, counters = new byte[1024], keystream = new byte[1024];
        private int position = 1024;

        public AesCtr(byte[] key, byte[] iv)
        {
            using (var a = System.Security.Cryptography.Aes.Create())
            {
                a.Mode = System.Security.Cryptography.CipherMode.ECB;
                a.Padding = System.Security.Cryptography.PaddingMode.None;
                aes = a.CreateEncryptor(key, null);
            }
            counter = (byte[])iv.Clone();
        }

        private void Refill()
        {
            for (int block = 0; block < 64; block++)
            {
                Buffer.BlockCopy(counter, 0, counters, block * 16, 16);
                for (int j = 15; j >= 0 && ++counter[j] == 0; j--) { }
            }
            aes.TransformBlock(counters, 0, 1024, keystream, 0);
            position = 0;
        }

        public byte[] Transform(byte[] data) { return Transform(data, 0, data.Length); }

        public byte[] Transform(byte[] data, int offset, int count)
        {
            var result = new byte[count];
            for (int i = 0; i < count; i++)
            {
                if (position == 1024) Refill();
                result[i] = (byte)(data[offset + i] ^ keystream[position++]);
            }
            return result;
        }

        public void Dispose() { aes.Dispose(); }
    }

    public sealed class TelegramProxy
    {
        public string Server, Secret, FakeTlsDomain;
        public int Port;
        public bool FakeTls;
        public byte[] Key;

        public string Link
        {
            get { return "tg://proxy?server=" + Uri.EscapeDataString(Server) + "&port=" + Port + "&secret=" + Uri.EscapeDataString(Secret); }
        }
    }

    /// <summary>Parses and checks MTProto proxy links (tg://proxy and t.me/proxy).</summary>
    public static class TelegramTools
    {
        private static readonly Regex HostRegex = new Regex(@"^(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z0-9-]{2,63}$", RegexOptions.IgnoreCase);

        public static bool TryParse(string input, out TelegramProxy proxy, out string error)
        {
            proxy = null;
            error = "Нужна ссылка вида tg://proxy?server=…&port=…&secret=…";
            string s = (input ?? "").Trim();
            int q = s.IndexOf('?');
            if (q < 0 || !Regex.IsMatch(s.Substring(0, q), @"^(tg://proxy|(https?://)?(t\.me|telegram\.me)/proxy)$", RegexOptions.IgnoreCase)) return false;

            var query = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            foreach (string part in s.Substring(q + 1).Split('&'))
            {
                int eq = part.IndexOf('=');
                if (eq > 0) query[part.Substring(0, eq)] = Uri.UnescapeDataString(part.Substring(eq + 1).Replace('+', ' ')).Trim();
            }

            string server, portText, secret;
            if (!query.TryGetValue("server", out server) || !query.TryGetValue("port", out portText) || !query.TryGetValue("secret", out secret)) return false;

            server = server.TrimEnd('.');
            IPAddress ip;
            if (!IPAddress.TryParse(server, out ip) && !HostRegex.IsMatch(server)) { error = "Некорректный адрес сервера"; return false; }
            int port;
            if (!int.TryParse(portText, out port) || port < 1 || port > 65535) { error = "Некорректный порт"; return false; }

            byte[] raw = DecodeSecret(secret);
            if (raw == null || raw.Length < 16) { error = "Некорректный secret"; return false; }

            proxy = new TelegramProxy { Server = server, Port = port, Secret = secret };
            proxy.Key = raw.Length == 16 ? raw : raw.Skip(1).Take(16).ToArray();
            if (raw.Length > 17 && raw[0] == 0xEE)
            {
                proxy.FakeTls = true;
                string domain = Encoding.ASCII.GetString(raw, 17, raw.Length - 17);
                proxy.FakeTlsDomain = Regex.IsMatch(domain, @"^[\x21-\x7e]+$") ? domain : null;
            }
            else if (!(raw.Length == 16 || (raw.Length == 17 && raw[0] == 0xDD)))
            {
                proxy = null;
                error = "Некорректный secret";
                return false;
            }
            error = null;
            return true;
        }

        private static byte[] DecodeSecret(string secret)
        {
            if (Regex.IsMatch(secret, "^([0-9a-fA-F]{2})+$"))
                return Enumerable.Range(0, secret.Length / 2).Select(i => Convert.ToByte(secret.Substring(i * 2, 2), 16)).ToArray();
            try
            {
                string b64 = secret.Replace('-', '+').Replace('_', '/');
                while (b64.Length % 4 != 0) b64 += "=";
                return Convert.FromBase64String(b64);
            }
            catch { return null; }
        }

        /// <summary>Median TCP connect time to the proxy over three attempts, or -1 when it does not answer.</summary>
        public static int ConnectMs(string host, int port)
        {
            var times = new List<int>();
            for (int i = 0; i < 3; i++)
            {
                using (var c = new TcpClient())
                {
                    try
                    {
                        Stopwatch sw = Stopwatch.StartNew();
                        Task t = c.ConnectAsync(host, port);
                        if (t.Wait(4000) && c.Connected) times.Add((int)sw.ElapsedMilliseconds);
                    }
                    catch { }
                }
            }
            if (times.Count == 0) return -1;
            times.Sort();
            return times[times.Count / 2];
        }

        public const string PublicListUrl = "https://raw.githubusercontent.com/SoliSpirit/mtproto/master/all_proxies.txt";

        /// <summary>Downloads the public list and keeps only well-formed Fake TLS proxies.</summary>
        public static List<TelegramProxy> DownloadPublicList(int timeout)
        {
            ServicePointManager.SecurityProtocol |= (SecurityProtocolType)3072;
            string text;
            var request = (HttpWebRequest)WebRequest.Create(PublicListUrl);
            request.UserAgent = "ZapretWidget";
            request.Timeout = request.ReadWriteTimeout = timeout;
            using (var deadline = new System.Threading.Timer(_ => request.Abort(), null, timeout, System.Threading.Timeout.Infinite))
            using (var response = request.GetResponse())
            using (var reader = new System.IO.StreamReader(response.GetResponseStream(), Encoding.UTF8))
                text = reader.ReadToEnd();
            var list = new List<TelegramProxy>();
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (string line in text.Split('\n').Take(2000))
            {
                TelegramProxy p;
                string error;
                if (TryParse(line.Trim(), out p, out error) && (!p.FakeTls || p.FakeTlsDomain != null) && seen.Add(p.Server + ":" + p.Port)) list.Add(p);
            }
            return list;
        }

        private static byte[] Hmac(byte[] key, params byte[][] parts)
        {
            using (var h = new System.Security.Cryptography.HMACSHA256(key))
            {
                byte[] all = parts.SelectMany(p => p).ToArray();
                return h.ComputeHash(all);
            }
        }

        private static bool ReadExact(NetworkStream s, byte[] buffer, int offset, int count)
        {
            while (count > 0)
            {
                int n = s.Read(buffer, offset, count);
                if (n <= 0) return false;
                offset += n;
                count -= n;
            }
            return true;
        }

        private static byte[] BuildClientHello(string domain, byte[] key)
        {
            var rnd = new Random();
            Func<int, byte[]> random = n => { var b = new byte[n]; rnd.NextBytes(b); return b; };
            byte[] host = Encoding.ASCII.GetBytes(domain);
            var ext = new List<byte>();
            ext.AddRange(new byte[] { 0x00, 0x00 });
            ext.AddRange(BigEndian16(host.Length + 5)); ext.AddRange(BigEndian16(host.Length + 3)); ext.Add(0x00); ext.AddRange(BigEndian16(host.Length)); ext.AddRange(host);
            ext.AddRange(new byte[] { 0x00, 0x0a, 0x00, 0x04, 0x00, 0x02, 0x00, 0x1d });
            ext.AddRange(new byte[] { 0x00, 0x0b, 0x00, 0x02, 0x01, 0x00 });
            ext.AddRange(new byte[] { 0x00, 0x0d, 0x00, 0x08, 0x00, 0x06, 0x04, 0x03, 0x08, 0x04, 0x04, 0x01 });
            ext.AddRange(new byte[] { 0x00, 0x33, 0x00, 0x26, 0x00, 0x24, 0x00, 0x1d, 0x00, 0x20 }); ext.AddRange(random(32));
            ext.AddRange(new byte[] { 0x00, 0x2b, 0x00, 0x03, 0x02, 0x03, 0x04 });

            var body = new List<byte> { 0x03, 0x03 };
            body.AddRange(new byte[32]);
            body.Add(0x20); body.AddRange(random(32));
            byte[] suites = { 0x13, 0x01, 0x13, 0x02, 0x13, 0x03, 0xc0, 0x2b, 0xc0, 0x2f, 0xc0, 0x2c, 0xc0, 0x30, 0xcc, 0xa9, 0xcc, 0xa8, 0xc0, 0x13, 0xc0, 0x14, 0x00, 0x9c, 0x00, 0x9d, 0x00, 0x2f, 0x00, 0x35 };
            body.AddRange(BigEndian16(suites.Length)); body.AddRange(suites);
            body.AddRange(new byte[] { 0x01, 0x00 });
            // Pad like real clients so the record is 517 bytes.
            int padding = 512 - (4 + body.Count + 2 + ext.Count) - 4;
            if (padding >= 0) { ext.AddRange(new byte[] { 0x00, 0x15 }); ext.AddRange(BigEndian16(padding)); ext.AddRange(new byte[padding]); }
            body.AddRange(BigEndian16(ext.Count)); body.AddRange(ext);

            var hello = new List<byte> { 0x16, 0x03, 0x01 };
            hello.AddRange(BigEndian16(body.Count + 4));
            hello.Add(0x01); hello.Add(0x00); hello.AddRange(BigEndian16(body.Count));
            hello.AddRange(body);
            byte[] result = hello.ToArray();

            // The client random is HMAC(secret, hello) with the current time mixed into the last 4 bytes.
            byte[] digest = Hmac(key, result);
            byte[] time = BitConverter.GetBytes((uint)DateTimeOffset.UtcNow.ToUnixTimeSeconds());
            for (int i = 0; i < 4; i++) digest[28 + i] ^= time[i];
            Array.Copy(digest, 0, result, 11, 32);
            return result;
        }

        private static byte[] BigEndian16(int v) { return new[] { (byte)(v >> 8), (byte)v }; }

        public const int Unreachable = -1, NotAProxy = -2, NoTelegram = -3;

        internal static byte[] Sha256(byte[] a, byte[] b)
        {
            using (var h = System.Security.Cryptography.SHA256.Create()) return h.ComputeHash(a.Concat(b).ToArray());
        }

        private static byte[] ReadRecord(NetworkStream s, out byte type)
        {
            type = 0;
            var header = new byte[5];
            if (!ReadExact(s, header, 0, 5)) return null;
            int length = (header[3] << 8) | header[4];
            if (length > 18000) return null;
            var payload = new byte[length];
            if (!ReadExact(s, payload, 0, length)) return null;
            type = header[0];
            return payload;
        }

        /// <summary>
        /// Checks a proxy end to end: Fake TLS handshake (the proxy must prove it knows the secret),
        /// then an unauthenticated MTProto req_pq that only a real Telegram server answers.
        /// Returns the full round trip in ms, or Unreachable / NotAProxy / NoTelegram.
        /// </summary>
        public static int CheckProxy(TelegramProxy proxy, int timeoutMs)
        {
            using (var c = new TcpClient())
            using (var deadline = new System.Threading.Timer(_ => c.Close(), null, timeoutMs, System.Threading.Timeout.Infinite))
            {
                try
                {
                    Stopwatch sw = Stopwatch.StartNew();
                    Task connect = c.ConnectAsync(proxy.Server, proxy.Port);
                    if (!connect.Wait(timeoutMs) || !c.Connected) return Unreachable;
                    NetworkStream s = c.GetStream();
                    s.ReadTimeout = timeoutMs;
                    s.WriteTimeout = timeoutMs;

                    if (proxy.FakeTls)
                    {
                        byte[] hello = BuildClientHello(proxy.FakeTlsDomain, proxy.Key);
                        s.Write(hello, 0, hello.Length);
                        byte[] clientRandom = hello.Skip(11).Take(32).ToArray();
                        var response = new List<byte>();
                        for (int record = 0; record < 3; record++)
                        {
                            byte type;
                            byte[] payload = ReadRecord(s, out type);
                            if (payload == null) return NotAProxy;
                            response.Add(type); response.AddRange(new byte[] { 0x03, 0x03 }); response.AddRange(BigEndian16(payload.Length));
                            response.AddRange(payload);
                        }
                        byte[] data = response.ToArray();
                        if (data[0] != 0x16 || data.Length < 43) return NotAProxy;
                        byte[] serverRandom = data.Skip(11).Take(32).ToArray();
                        Array.Clear(data, 11, 32);
                        if (!Hmac(proxy.Key, clientRandom, data).SequenceEqual(serverRandom)) return NotAProxy;
                    }

                    // Obfuscated transport header with the padded intermediate protocol and DC 2.
                    var rnd = new Random();
                    var init = new byte[64];
                    do { rnd.NextBytes(init); }
                    while (init[0] == 0xEF || BitConverter.ToUInt32(init, 4) == 0 || new[] { 0x44414548u, 0x54534F50u, 0x20544547u, 0x4954504Fu, 0x02010316u, 0xDDDDDDDDu, 0xEEEEEEEEu }.Contains(BitConverter.ToUInt32(init, 0)));
                    init[56] = init[57] = init[58] = init[59] = 0xDD;
                    init[60] = 0x02; init[61] = 0x00;

                    byte[] reversed = init.Skip(8).Take(48).Reverse().ToArray();
                    using (var enc = new AesCtr(Sha256(init.Skip(8).Take(32).ToArray(), proxy.Key), init.Skip(40).Take(16).ToArray()))
                    using (var dec = new AesCtr(Sha256(reversed.Take(32).ToArray(), proxy.Key), reversed.Skip(32).Take(16).ToArray()))
                    {
                        byte[] encryptedInit = enc.Transform(init);
                        Array.Copy(encryptedInit, 56, init, 56, 8);

                        var nonce = new byte[16];
                        rnd.NextBytes(nonce);
                        var message = new List<byte>();
                        message.AddRange(new byte[8]);
                        message.AddRange(BitConverter.GetBytes((long)DateTimeOffset.UtcNow.ToUnixTimeSeconds() << 32));
                        message.AddRange(BitConverter.GetBytes(20));
                        message.AddRange(new byte[] { 0xF1, 0x8E, 0x7E, 0xBE });
                        message.AddRange(nonce);
                        byte[] packet = enc.Transform(BitConverter.GetBytes(message.Count).Concat(message).ToArray());
                        byte[] outgoing = init.Concat(packet).ToArray();

                        if (proxy.FakeTls)
                        {
                            var framed = new List<byte> { 0x14, 0x03, 0x03, 0x00, 0x01, 0x01, 0x17, 0x03, 0x03 };
                            framed.AddRange(BigEndian16(outgoing.Length));
                            framed.AddRange(outgoing);
                            outgoing = framed.ToArray();
                        }
                        s.Write(outgoing, 0, outgoing.Length);

                        var answer = new List<byte>();
                        while (answer.Count < 28)
                        {
                            if (proxy.FakeTls)
                            {
                                byte type;
                                byte[] payload = ReadRecord(s, out type);
                                if (payload == null) return NoTelegram;
                                if (type == 0x17) answer.AddRange(dec.Transform(payload));
                            }
                            else
                            {
                                var chunk = new byte[256];
                                int n = s.Read(chunk, 0, chunk.Length);
                                if (n <= 0) return NoTelegram;
                                answer.AddRange(dec.Transform(chunk.Take(n).ToArray()));
                            }
                        }
                        int ms = (int)sw.ElapsedMilliseconds;
                        byte[] a = answer.ToArray();
                        bool zeroAuthKey = a.Skip(4).Take(8).All(b => b == 0);
                        bool resPQ = a[24] == 0x63 && a[25] == 0x24 && a[26] == 0x16 && a[27] == 0x05;
                        return zeroAuthKey && resPQ ? ms : NoTelegram;
                    }
                }
                catch (System.IO.IOException) { return NoTelegram; }
                catch { return Unreachable; }
            }
        }

        /// <summary>Hands the link to Telegram Desktop, which asks the user to confirm the proxy.</summary>
        public static void OpenInTelegram(TelegramProxy proxy)
        {
            Process.Start(new ProcessStartInfo(proxy.Link) { UseShellExecute = true });
        }
    }
}
