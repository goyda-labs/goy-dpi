using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Windows.Forms;

namespace ZapretWidgetDiagnostics
{
    internal static class RouteProbe
    {
        private const string TraceUrl = "https://www.cloudflare.com/cdn-cgi/trace";

        [STAThread]
        private static void Main(string[] args)
        {
            string name = Path.GetFileName(Assembly.GetExecutingAssembly().Location);
            if (args.Length == 3 && (args[0] == "--measure" || args[0] == "--measure-dns"))
            {
                try
                {
                    var target = IPAddress.Parse(args[1]);
                    if (!target.Equals(IPAddress.Parse("149.154.167.51")) && !target.Equals(IPAddress.Parse("1.1.1.1")))
                        throw new InvalidDataException();
                    if (args[0] == "--measure-dns")
                    {
                        if (!target.Equals(IPAddress.Parse("1.1.1.1"))) throw new InvalidDataException();
                        File.WriteAllText(args[2], MeasureDns(target));
                        return;
                    }
                    using (var tcp = new TcpClient(AddressFamily.InterNetwork))
                    {
                        var task = tcp.ConnectAsync(target, 443);
                        if (!task.Wait(5000)) throw new TimeoutException();
                        File.WriteAllText(args[2], ((IPEndPoint)tcp.Client.LocalEndPoint).Address.ToString());
                    }
                    Environment.ExitCode = 0;
                }
                catch { Environment.ExitCode = 2; }
                return;
            }
            bool selfTest = args.Length == 1 && args[0] == "--self-test";
            try
            {
                string trace = selfTest ? "warp=on\nip=192.0.2.1\n" : DownloadTrace();
                string result = ReadWarpStatus(trace);
                if (selfTest)
                {
                    Environment.ExitCode = result == "on" && ReadWarpStatus("warp=off\n") == "off" &&
                        ReadWarpStatus("other=on\n") == null ? 0 : 1;
                    return;
                }
                string status = result == "on" || result == "plus" ? "Обнаружен выход через WARP."
                    : result == "off" ? "Cloudflare не обнаружил WARP на этом соединении."
                    : "Cloudflare не вернул статус WARP.";
                MessageBox.Show(status, name, MessageBoxButtons.OK, MessageBoxIcon.Information);
            }
            catch (Exception ex)
            {
                Environment.ExitCode = 1;
                if (!selfTest)
                    MessageBox.Show("Проверка соединения не удалась. " +
                        (ex is WebException ? ((WebException)ex).Status.ToString() : ex.GetType().Name),
                        name, MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        }

        private static string MeasureDns(IPAddress target)
        {
            var id = Guid.NewGuid().ToByteArray();
            var packet = new List<byte> { id[0], id[1], 1, 0, 0, 1, 0, 0, 0, 0, 0, 0 };
            foreach (string label in new[] { "example", "com" })
            {
                packet.Add((byte)label.Length);
                packet.AddRange(Encoding.ASCII.GetBytes(label));
            }
            packet.AddRange(new byte[] { 0, 0, 1, 0, 1 });
            using (var client = new UdpClient(AddressFamily.InterNetwork))
            {
                client.Client.ReceiveTimeout = 4000;
                client.Connect(target, 53);
                byte[] request = packet.ToArray();
                client.Send(request, request.Length);
                IPEndPoint peer = null;
                byte[] reply = client.Receive(ref peer);
                if (reply.Length < 12 || reply[0] != id[0] || reply[1] != id[1] ||
                    (reply[2] & 0x82) != 0x80 || (reply[3] & 15) != 0 || (reply[6] == 0 && reply[7] == 0))
                    throw new InvalidDataException("Invalid DNS answer");
                return ((IPEndPoint)client.Client.LocalEndPoint).Address.ToString();
            }
        }

        private static string DownloadTrace()
        {
            ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
            var request = (HttpWebRequest)WebRequest.Create(TraceUrl);
            request.Proxy = null;
            request.AllowAutoRedirect = false;
            request.Timeout = 6000;
            request.ReadWriteTimeout = 4000;
            using (var response = (HttpWebResponse)request.GetResponse())
            using (var reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8))
            {
                var buffer = new char[4097];
                int count = reader.ReadBlock(buffer, 0, buffer.Length);
                if (response.StatusCode != HttpStatusCode.OK || count == buffer.Length)
                    throw new InvalidDataException();
                return new string(buffer, 0, count);
            }
        }

        private static string ReadWarpStatus(string trace)
        {
            foreach (string line in trace.Split('\n'))
                if (line.StartsWith("warp=", StringComparison.Ordinal))
                    return line.Substring(5).Trim();
            return null;
        }
    }
}
