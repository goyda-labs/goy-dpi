using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Threading.Tasks;

namespace ZapretWidget
{
#if TELEGRAM_WORKER
    internal static class TelegramRelayProcess
    {
        private static int Main(string[] args)
        {
            int timeout;
            if (args.Length != 2 || !int.TryParse(args[1], out timeout) || timeout < 2000 || timeout > 10000) return 2;
            if (args[0] == "--measure")
            {
                int[] results = Task.WhenAll(TgBridge.RelayChoices().Select(domain => TgBridge.TestRelay(domain, timeout)))
                    .GetAwaiter().GetResult();
                Console.WriteLine(string.Join(",", results));
                return 0;
            }
            if (args[0] != "--bridge") return 2;
            try
            {
                int port;
                if (!int.TryParse(Console.ReadLine(), out port) || port < 1024 || port > 65516) return 2;
                byte[] secret = Convert.FromBase64String(Console.ReadLine());
                if (secret.Length != 16) return 2;
                string relay = Console.ReadLine();
                using (var bridge = new TgBridge(secret) { ConnectionTimeout = timeout,
                    SelectedRelay = TgBridge.RelayChoices().Contains(relay) ? relay : null })
                {
                    bridge.Start(port);
                    Console.WriteLine(bridge.Port);
                    var quit = Task.Run(() => Console.ReadLine());
                    var check = Task.Run(() => TelegramTools.CheckProxy(bridge.AsProxy(), timeout));
                    if (Task.WhenAny(quit, check).GetAwaiter().GetResult() != check) return 0;
                    Console.WriteLine(check.Result + "|" + (bridge.LastRoute == "Cloudflare" ? "relay" : "direct"));
                    quit.GetAwaiter().GetResult();
                    return 0;
                }
            }
            catch { return 1; }
        }
    }
#else
    internal sealed class TelegramRelayProcess : IDisposable
    {
        private static readonly object ExtractLock = new object();
        private readonly Process process;
        private readonly byte[] secret;
        private readonly int timeout;
        internal int Port { get; private set; }

        internal TelegramRelayProcess(byte[] secret, int port, string relay, int timeout)
        {
            this.secret = secret;
            this.timeout = timeout;
            process = Launch("--bridge", timeout);
            try
            {
                process.StandardInput.WriteLine(port);
                process.StandardInput.WriteLine(Convert.ToBase64String(secret));
                process.StandardInput.WriteLine(TgBridge.RelayChoices().Contains(relay) ? relay : "");
                process.StandardInput.Flush();
            }
            catch { Dispose(); throw; }
        }

        internal async Task WaitForListener()
        {
            string line = await ReadLine(process, 4000);
            int port;
            if (!int.TryParse(line, out port) || port < 1024 || port > 65535) throw new IOException();
            Port = port;
        }

        internal async Task<string> ReadProbe()
        {
            return await ReadLine(process, timeout + 2500);
        }

        internal string Link
        {
            get { return "tg://proxy?server=127.0.0.1&port=" + Port + "&secret=dd" +
                BitConverter.ToString(secret).Replace("-", "").ToLowerInvariant(); }
        }

        internal TelegramProxy AsProxy()
        {
            return new TelegramProxy { Server = "127.0.0.1", Port = Port, Key = secret };
        }

        internal static async Task<int[]> Measure(int timeout)
        {
            using (var worker = Launch("--measure", timeout))
            {
                string line = await ReadLine(worker, timeout + 2500);
                return line.Split(',').Select(int.Parse).ToArray();
            }
        }

        private static async Task<string> ReadLine(Process worker, int timeout)
        {
            var line = worker.StandardOutput.ReadLineAsync();
            if (await Task.WhenAny(line, Task.Delay(timeout)) != line) throw new TimeoutException();
            string result = await line;
            if (result == null) throw new IOException();
            return result;
        }

        private static Process Launch(string mode, int timeout)
        {
            string path = Extract();
            return Process.Start(new ProcessStartInfo(path, mode + " " + timeout)
            {
                UseShellExecute = false, CreateNoWindow = true,
                RedirectStandardOutput = true, RedirectStandardInput = true
            });
        }

        private static string Extract()
        {
            lock (ExtractLock)
            {
                string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "ZapretWidget", "Telegram");
                Directory.CreateDirectory(dir);
                string path = Path.Combine(dir, "ZapretTelegramRelay.exe");
                using (var buffer = new MemoryStream())
                {
                    using (var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream("ZapretWidget.TelegramRelay.exe"))
                        stream.CopyTo(buffer);
                    byte[] exe = buffer.ToArray();
                    if (File.Exists(path) && new FileInfo(path).Length == exe.Length && File.ReadAllBytes(path).SequenceEqual(exe))
                        return path;
                    string pending = Path.Combine(dir, Guid.NewGuid().ToString("N") + ".tmp");
                    try
                    {
                        File.WriteAllBytes(pending, exe);
                        if (File.Exists(path)) File.Replace(pending, path, null);
                        else File.Move(pending, path);
                    }
                    finally { if (File.Exists(pending)) File.Delete(pending); }
                }
                return path;
            }
        }

        public void Dispose()
        {
            try { process.StandardInput.Close(); } catch (IOException) { }
            process.Dispose();
        }
    }
#endif
}
