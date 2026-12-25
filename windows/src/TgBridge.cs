using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace GoyDPI
{
    /// <summary>
    /// Local MTProto proxy for Telegram Desktop, after Flowseal/tg-ws-proxy (MIT).
    /// Telegram connects to 127.0.0.1; traffic is re-encrypted and carried over WebSocket,
    /// either straight to Telegram's web endpoints or through Cloudflare-fronted domains
    /// when Telegram's own addresses are blocked.
    /// </summary>
    public sealed class TgBridge : IDisposable
    {
        private const string DomainsUrl = "https://raw.githubusercontent.com/Flowseal/tg-ws-proxy/main/.github/cfproxy-domains.txt";

        // Same obfuscated list as tg-ws-proxy (decoded by Decode below).
        private static readonly string[] EncodedDomains =
        {
            "virkgj.com", "vmmzovy.com", "mkuosckvso.com", "zaewayzmplad.com", "twdmbzcm.com", "awzwsldi.com",
            "clngqrflngqin.com", "tjacxbqtj.com", "bxaxtxmrw.com", "dmohrsgmohcrwb.com", "vwbmtmoi.com", "khgrre.com",
            "ulihssf.com", "tmhqsdqmfpmk.com", "xwuwoqbm.com", "orgcnunpj.com", "zhkuldz.com", "zypoljnslxa.com",
            "efabnxaowuzs.com", "zaftuzsftqdq.com"
        };

        private readonly byte[] secret;
        private readonly object sync = new object();
        private TcpListener listener;
        private CancellationTokenSource cts;
        private List<string> domains;
        private string preferredDomain;

        public int Port { get; private set; }
        public bool ForceCloudflare;
        public string SelectedRelay { get; set; }
        public int ConnectionTimeout = 10000;
        public int Active, Total, Failed;
        public long BytesUp, BytesDown;
        public string LastRoute = "", LastError = "";
        public bool Running { get { return listener != null; } }

        public TgBridge(byte[] secret)
        {
            this.secret = secret;
            domains = EncodedDomains.Select(Decode).ToList();
        }

        internal static string[] RelayChoices()
        {
            return EncodedDomains.Take(6).Select(Decode).ToArray();
        }

        internal static async Task<int> TestRelay(string domain, int timeout)
        {
            if (!RelayChoices().Contains(domain)) return -1;
            var timer = System.Diagnostics.Stopwatch.StartNew();
            using (RawWs ws = await RawWs.Connect("kws2." + domain, true, timeout))
                return ws == null ? -1 : (int)timer.ElapsedMilliseconds;
        }

        public string Link
        {
            get { return "tg://proxy?server=127.0.0.1&port=" + Port + "&secret=dd" + BitConverter.ToString(secret).Replace("-", "").ToLowerInvariant(); }
        }

        public TelegramProxy AsProxy()
        {
            return new TelegramProxy { Server = "127.0.0.1", Port = Port, Secret = "dd" + BitConverter.ToString(secret).Replace("-", ""), Key = secret };
        }

        public static string Decode(string s)
        {
            if (!s.EndsWith(".com")) return s;
            string p = s.Substring(0, s.Length - 4);
            int n = p.Count(char.IsLetter);
            var sb = new StringBuilder();
            foreach (char c in p)
            {
                if (!char.IsLetter(c)) { sb.Append(c); continue; }
                int b = c > '`' ? 97 : 65;
                sb.Append((char)(((c - b - n) % 26 + 26) % 26 + b));
            }
            return sb + ".co.uk";
        }

        public void Start(int preferredPort)
        {
            Stop();
            for (int port = preferredPort; port < preferredPort + 20; port++)
            {
                try
                {
                    var l = new TcpListener(IPAddress.Loopback, port);
                    l.Start();
                    listener = l;
                    Port = port;
                    break;
                }
                catch (SocketException) { }
            }
            if (listener == null) throw new InvalidOperationException("Нет свободного порта");
            cts = new CancellationTokenSource();
            var accept = AcceptLoop(listener, cts.Token);
            var refresh = Task.Run(() => RefreshDomains());
        }

        public void Stop()
        {
            if (cts != null) cts.Cancel();
            if (listener != null) { try { listener.Stop(); } catch { } }
            listener = null;
        }

        public void Dispose() { Stop(); }

        private void RefreshDomains()
        {
            try
            {
                ServicePointManager.SecurityProtocol |= (SecurityProtocolType)3072;
                using (var w = new WebClient())
                {
                    w.Headers[HttpRequestHeader.UserAgent] = "GoyDPI";
                    List<string> list = w.DownloadString(DomainsUrl).Split('\n').Select(x => x.Trim())
                        .Where(x => x.Length > 0 && !x.StartsWith("#")).Select(Decode)
                        .Where(x => System.Text.RegularExpressions.Regex.IsMatch(x, @"^([a-z0-9-]+\.)+[a-z]{2,}$")).Distinct().ToList();
                    if (list.Count >= 3) lock (sync) domains = list;
                }
            }
            catch { }
        }

        private async Task AcceptLoop(TcpListener l, CancellationToken token)
        {
            while (!token.IsCancellationRequested)
            {
                TcpClient client;
                try { client = await l.AcceptTcpClientAsync(); }
                catch { return; }
                var handled = Handle(client, token);
            }
        }

        private static async Task<bool> ReadExact(Stream s, byte[] buffer, int count)
        {
            int offset = 0;
            while (offset < count)
            {
                int n = await s.ReadAsync(buffer, offset, count - offset);
                if (n <= 0) return false;
                offset += n;
            }
            return true;
        }

        private static byte[] Slice(byte[] a, int start, int length)
        {
            var r = new byte[length];
            Buffer.BlockCopy(a, start, r, 0, length);
            return r;
        }

        private static byte[] GenerateRelayInit(byte[] tag, short dcIdx)
        {
            var rnd = new byte[64];
            using (var rng = RandomNumberGenerator.Create())
            {
                uint[] reserved = { 0x44414548u, 0x54534F50u, 0x20544547u, 0xEEEEEEEEu, 0xDDDDDDDDu, 0x02010316u, 0x4954504Fu };
                do { rng.GetBytes(rnd); }
                while (rnd[0] == 0xEF || reserved.Contains(BitConverter.ToUInt32(rnd, 0)) || BitConverter.ToUInt32(rnd, 4) == 0);
            }
            var plain = (byte[])rnd.Clone();
            Buffer.BlockCopy(tag, 0, plain, 56, 4);
            Buffer.BlockCopy(BitConverter.GetBytes(dcIdx), 0, plain, 60, 2);
            using (var enc = new AesCtr(Slice(rnd, 8, 32), Slice(rnd, 40, 16)))
            {
                byte[] encrypted = enc.Transform(plain);
                Buffer.BlockCopy(encrypted, 56, rnd, 56, 8);
            }
            return rnd;
        }

        private async Task Handle(TcpClient client, CancellationToken token)
        {
            Interlocked.Increment(ref Active);
            Interlocked.Increment(ref Total);
            RawWs ws = null;
            try
            {
                client.NoDelay = true;
                NetworkStream local = client.GetStream();
                var init = new byte[64];
                Task<bool> read = ReadExact(local, init, 64);
                if (await Task.WhenAny(read, Task.Delay(10000)) != read || !read.Result) return;

                var cltDec = new AesCtr(TelegramTools.Sha256(Slice(init, 8, 32), secret), Slice(init, 40, 16));
                byte[] plainInit = cltDec.Transform(init);
                byte[] tag = Slice(plainInit, 56, 4);
                if (!(tag.All(b => b == 0xEF) || tag.All(b => b == 0xEE) || tag.All(b => b == 0xDD))) { Interlocked.Increment(ref Failed); LastError = "неверный secret"; return; }
                short dcIdx = BitConverter.ToInt16(plainInit, 60);
                int dc = Math.Abs((int)dcIdx);
                bool media = dcIdx < 0;
                if (dc >= 10000) return;

                byte[] reversed = Slice(init, 8, 48).Reverse().ToArray();
                var cltEnc = new AesCtr(TelegramTools.Sha256(Slice(reversed, 0, 32), secret), Slice(reversed, 32, 16));

                byte[] relay = GenerateRelayInit(tag, dcIdx);
                var tgEnc = new AesCtr(Slice(relay, 8, 32), Slice(relay, 40, 16));
                tgEnc.Transform(new byte[64]);
                byte[] relayReversed = Slice(relay, 8, 48).Reverse().ToArray();
                var tgDec = new AesCtr(Slice(relayReversed, 0, 32), Slice(relayReversed, 32, 16));

                ws = await ConnectUpstream(dc, media);
                if (ws == null) { Interlocked.Increment(ref Failed); return; }
                await ws.Send(relay);

                var splitter = new MsgSplitter(tag[0]);
                Task up = Task.Run(async () =>
                {
                    var buffer = new byte[65536];
                    while (true)
                    {
                        int n = await local.ReadAsync(buffer, 0, buffer.Length);
                        if (n <= 0)
                        {
                            byte[] tail = splitter.Flush();
                            if (tail != null) await ws.Send(tail);
                            return;
                        }
                        Interlocked.Add(ref BytesUp, n);
                        byte[] plain = cltDec.Transform(buffer, 0, n);
                        byte[] cipher = tgEnc.Transform(plain);
                        foreach (byte[] part in splitter.Split(cipher, plain)) await ws.Send(part);
                    }
                });
                Task down = Task.Run(async () =>
                {
                    while (true)
                    {
                        byte[] data = await ws.Receive();
                        if (data == null) return;
                        Interlocked.Add(ref BytesDown, data.Length);
                        byte[] outgoing = cltEnc.Transform(tgDec.Transform(data));
                        await local.WriteAsync(outgoing, 0, outgoing.Length);
                    }
                });
                await Task.WhenAny(up, down);
            }
            catch (Exception ex) { LastError = ex.Message; }
            finally
            {
                if (ws != null) ws.Dispose();
                try { client.Close(); } catch { }
                Interlocked.Decrement(ref Active);
            }
        }

        private static string[] DirectHosts(int dc, bool media)
        {
            if (dc == 203) dc = 2;
            return media
                ? new[] { "kws" + dc + "-1.web.telegram.org", "kws" + dc + ".web.telegram.org" }
                : new[] { "kws" + dc + ".web.telegram.org" };
        }

        private async Task<RawWs> ConnectUpstream(int dc, bool media)
        {
            List<string> pool;
            string preferred;
            lock (sync)
            {
                pool = domains.ToList();
                preferred = preferredDomain;
            }
            var order = new List<string>();
            if (SelectedRelay != null && RelayChoices().Contains(SelectedRelay)) order.Add(SelectedRelay);
            if (preferred != null && pool.Contains(preferred)) order.Add(preferred);
            var rnd = new Random();
            order.AddRange(pool.Where(d => !order.Contains(d)).OrderBy(d => rnd.Next()).ToArray());
            order = order.Distinct().ToList();

            // Start the relay immediately, even if a direct connection is still pending.
            var initial = order.Take(SelectedRelay == null ? 3 : 1).Select(domain => new
            {
                Domain = domain,
                Connection = RawWs.Connect("kws" + dc + "." + domain, true, ConnectionTimeout)
            }).ToList();
            if (!ForceCloudflare && SelectedRelay == null)
                initial.AddRange(DirectHosts(dc, media).Select(host => new
                {
                    Domain = (string)null,
                    Connection = RawWs.Connect(host, true, ConnectionTimeout)
                }));
            while (initial.Count > 0)
            {
                var attempt = await Task.WhenAny(initial.Select(entry => entry.Connection));
                var completed = initial.First(entry => entry.Connection == attempt);
                initial.Remove(completed);
                RawWs ws = await attempt;
                if (ws == null) continue;
                foreach (var remaining in initial)
                {
                    var cleanup = remaining.Connection.ContinueWith(t => { if (t.Result != null) t.Result.Dispose(); });
                }
                if (completed.Domain != null)
                    lock (sync) preferredDomain = completed.Domain;
                LastRoute = completed.Domain == null ? "напрямую" : "Cloudflare";
                return ws;
            }

            int alreadyTried = SelectedRelay == null ? 3 : 1;
            var fallback = order.Take(6).Select((domain, index) => new
            {
                Domain = domain,
                Connection = ConnectRelayFallback("kws" + dc + "." + domain, index < alreadyTried)
            }).ToList();
            while (fallback.Count > 0)
            {
                var attempt = await Task.WhenAny(fallback.Select(entry => entry.Connection));
                var completed = fallback.First(entry => entry.Connection == attempt);
                fallback.Remove(completed);
                RawWs ws = await attempt;
                if (ws == null) continue;
                foreach (var remaining in fallback)
                {
                    var cleanup = remaining.Connection.ContinueWith(t => { if (t.Result != null) t.Result.Dispose(); });
                }
                lock (sync) preferredDomain = completed.Domain;
                LastRoute = "Cloudflare";
                return ws;
            }
            LastError = "нет связи с Cloudflare";
            return null;
        }

        private async Task<RawWs> ConnectRelayFallback(string host, bool triedTls)
        {
            RawWs ws = triedTls ? null : await RawWs.Connect(host, true, ConnectionTimeout);
            return ws ?? await RawWs.Connect(host, false, ConnectionTimeout);
        }

        /// <summary>Splits the re-encrypted stream into whole MTProto transport packets, one per WebSocket frame.</summary>
        private sealed class MsgSplitter
        {
            private readonly byte proto;
            private readonly List<byte> cipher = new List<byte>(), plain = new List<byte>();
            private bool disabled;

            public MsgSplitter(byte tagByte) { proto = tagByte; }

            public List<byte[]> Split(byte[] chunk, byte[] plainChunk)
            {
                var parts = new List<byte[]>();
                if (disabled) { parts.Add(chunk); return parts; }
                cipher.AddRange(chunk);
                plain.AddRange(plainChunk);
                int offset = 0;
                while (offset < cipher.Count)
                {
                    int avail = cipher.Count - offset;
                    int length = NextLength(offset, avail);
                    if (length < 0) break;
                    if (length == 0)
                    {
                        parts.Add(cipher.GetRange(offset, avail).ToArray());
                        offset = cipher.Count;
                        disabled = true;
                        break;
                    }
                    parts.Add(cipher.GetRange(offset, length).ToArray());
                    offset += length;
                }
                cipher.RemoveRange(0, offset);
                plain.RemoveRange(0, offset);
                return parts;
            }

            public byte[] Flush()
            {
                if (cipher.Count == 0) return null;
                byte[] tail = cipher.ToArray();
                cipher.Clear();
                plain.Clear();
                return tail;
            }

            // -1: need more data; 0: unknown framing, stop splitting.
            private int NextLength(int offset, int avail)
            {
                if (proto == 0xEF)
                {
                    int first = plain[offset];
                    int payload, header;
                    if (first == 0x7F || first == 0xFF)
                    {
                        if (avail < 4) return -1;
                        payload = (plain[offset + 1] | (plain[offset + 2] << 8) | (plain[offset + 3] << 16)) * 4;
                        header = 4;
                    }
                    else { payload = (first & 0x7F) * 4; header = 1; }
                    if (payload <= 0) return 0;
                    return avail < header + payload ? -1 : header + payload;
                }
                if (avail < 4) return -1;
                int len = (plain[offset] | (plain[offset + 1] << 8) | (plain[offset + 2] << 16) | (plain[offset + 3] << 24)) & 0x7FFFFFFF;
                if (len <= 0) return 0;
                return avail < 4 + len ? -1 : 4 + len;
            }
        }

        /// <summary>Minimal client WebSocket over TCP or TLS with the "binary" subprotocol Telegram expects.</summary>
        private sealed class RawWs : IDisposable
        {
            private readonly TcpClient tcp;
            private readonly Stream stream;
            private readonly SemaphoreSlim writeLock = new SemaphoreSlim(1);
            private readonly RandomNumberGenerator rng = RandomNumberGenerator.Create();
            private bool closed;

            private RawWs(TcpClient tcp, Stream stream) { this.tcp = tcp; this.stream = stream; }

            public static async Task<RawWs> Connect(string host, bool tls, int timeoutMs)
            {
                var tcp = new TcpClient { NoDelay = true };
                Task deadline = Task.Delay(timeoutMs);
                try
                {
#if GOYDPI_UNIX
                    Task connect = UnixRelay.ConnectAsync(tcp, host, tls ? 443 : 80);
#else
                    Task connect = tcp.ConnectAsync(host, tls ? 443 : 80);
#endif
                    if (await Task.WhenAny(connect, deadline) != connect) { tcp.Close(); return null; }
                    await connect;
                    Stream s = tcp.GetStream();
                    if (tls)
                    {
                        var ssl = new SslStream(s, false);
                        Task auth = ssl.AuthenticateAsClientAsync(host);
                        if (await Task.WhenAny(auth, deadline) != auth) { tcp.Close(); return null; }
                        await auth;
                        s = ssl;
                    }
                    var key = new byte[16];
                    using (var r = RandomNumberGenerator.Create()) r.GetBytes(key);
                    byte[] request = Encoding.ASCII.GetBytes(
                        "GET /apiws HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Key: " + Convert.ToBase64String(key) + "\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: binary\r\n\r\n");
                    Task write = s.WriteAsync(request, 0, request.Length);
                    if (await Task.WhenAny(write, deadline) != write) { tcp.Close(); return null; }
                    await write;

                    var header = new List<byte>();
                    var one = new byte[1];
                    Task<bool> readHeader = Task.Run(async () =>
                    {
                        while (header.Count < 8192)
                        {
                            int n = await s.ReadAsync(one, 0, 1);
                            if (n <= 0) return false;
                            header.Add(one[0]);
                            int c = header.Count;
                            if (c >= 4 && header[c - 4] == 13 && header[c - 3] == 10 && header[c - 2] == 13 && header[c - 1] == 10) return true;
                        }
                        return false;
                    });
                    if (await Task.WhenAny(readHeader, deadline) != readHeader || !await readHeader) { tcp.Close(); return null; }
                    string status = Encoding.ASCII.GetString(header.ToArray()).Split('\n')[0];
                    if (!status.Contains(" 101")) { tcp.Close(); return null; }
                    return new RawWs(tcp, s);
                }
                catch { tcp.Close(); return null; }
            }

            public async Task Send(byte[] data) { await SendFrame(0x2, data); }

            private async Task SendFrame(int opcode, byte[] data)
            {
                var frame = new List<byte> { (byte)(0x80 | opcode) };
                if (data.Length < 126) frame.Add((byte)(0x80 | data.Length));
                else if (data.Length < 65536) { frame.Add(0x80 | 126); frame.Add((byte)(data.Length >> 8)); frame.Add((byte)data.Length); }
                else { frame.Add(0x80 | 127); for (int i = 7; i >= 0; i--) frame.Add((byte)((long)data.Length >> (8 * i))); }
                var mask = new byte[4];
                rng.GetBytes(mask);
                frame.AddRange(mask);
                var masked = new byte[data.Length];
                for (int i = 0; i < data.Length; i++) masked[i] = (byte)(data[i] ^ mask[i & 3]);
                frame.AddRange(masked);
                byte[] bytes = frame.ToArray();
                await writeLock.WaitAsync();
                try { await stream.WriteAsync(bytes, 0, bytes.Length); }
                finally { writeLock.Release(); }
            }

            public async Task<byte[]> Receive()
            {
                var message = new List<byte>();
                while (!closed)
                {
                    var h = new byte[2];
                    if (!await ReadExact(stream, h, 2)) return null;
                    bool fin = (h[0] & 0x80) != 0;
                    int opcode = h[0] & 0x0F;
                    long length = h[1] & 0x7F;
                    if (length == 126) { var e = new byte[2]; if (!await ReadExact(stream, e, 2)) return null; length = (e[0] << 8) | e[1]; }
                    else if (length == 127) { var e = new byte[8]; if (!await ReadExact(stream, e, 8)) return null; length = 0; for (int i = 0; i < 8; i++) length = (length << 8) | e[i]; }
                    if (length > 16 * 1024 * 1024) return null;
                    byte[] maskKey = null;
                    if ((h[1] & 0x80) != 0) { maskKey = new byte[4]; if (!await ReadExact(stream, maskKey, 4)) return null; }
                    var payload = new byte[length];
                    if (!await ReadExact(stream, payload, (int)length)) return null;
                    if (maskKey != null) for (int i = 0; i < payload.Length; i++) payload[i] ^= maskKey[i & 3];

                    if (opcode == 0x8) { closed = true; try { await SendFrame(0x8, new byte[0]); } catch { } return null; }
                    if (opcode == 0x9) { try { await SendFrame(0xA, payload); } catch { } continue; }
                    if (opcode == 0xA) continue;
                    message.AddRange(payload);
                    if (fin) return message.ToArray();
                }
                return null;
            }

            public void Dispose()
            {
                closed = true;
                try { stream.Dispose(); } catch { }
                try { tcp.Close(); } catch { }
            }
        }
    }
}
