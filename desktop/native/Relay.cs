using System;
using System.Linq;
using System.IO;
using System.Net.Sockets;
using System.Text;
using System.Security.Cryptography;
using System.Threading.Tasks;
using System.Net;
namespace GoyDPI {
    static class UnixRelay {
        static async Task<byte[]> ReadExact(Stream stream, int count) {
            var bytes = new byte[count];
            for (int i = 0; i < count;) {
                int n = await stream.ReadAsync(bytes, i, count - i);
                if (n == 0) throw new EndOfStreamException();
                i += n;
            }
            return bytes;
        }

        public static async Task ConnectAsync(TcpClient tcp, string host, int port) {
            string proxy = Environment.GetEnvironmentVariable("GOYDPI_TG_SOCKS");
            if (String.IsNullOrEmpty(proxy)) {
                await tcp.ConnectAsync(host, port);
                return;
            }
            await tcp.ConnectAsync(IPAddress.Loopback, Int32.Parse(proxy));
            var stream = tcp.GetStream();
            await stream.WriteAsync(new byte[]{5,1,0}, 0, 3);
            var auth = await ReadExact(stream, 2);
            if (auth[0] != 5 || auth[1] != 0) throw new IOException();
            var domain = Encoding.ASCII.GetBytes(host);
            if (domain.Length > 255) throw new IOException();
            var request = new byte[]{5,1,0,3,(byte)domain.Length}.Concat(domain)
                .Concat(new byte[]{(byte)(port >> 8),(byte)port}).ToArray();
            await stream.WriteAsync(request, 0, request.Length);
            // The local GoyDPI gateway always sends an IPv4 bind reply.
            var reply = await ReadExact(stream, 10);
            if (reply[0] != 5 || reply[1] != 0 || reply[2] != 0 || reply[3] != 1)
                throw new IOException();
        }

        static int Main(string[] args) {
            try {
                ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
                if (args[0] == "start") {
                    var secret = new byte[16];
                    using(var rng = RandomNumberGenerator.Create()) rng.GetBytes(secret);
                    using(var bridge = new TgBridge(secret) {ConnectionTimeout = 5000}) {
                        var choice = Console.ReadLine();
                        if(TgBridge.RelayChoices().Contains(choice)) bridge.SelectedRelay = choice;
                        bridge.Start(10888);
                        Console.WriteLine(bridge.AsProxy().Link);
                        Console.ReadLine();
                    }
                } else if(args[0]=="fastest") {
                    var choices=TgBridge.RelayChoices();
                    var ms=Task.WhenAll(choices.Select(domain=>TgBridge.TestRelay(domain,4000))).GetAwaiter().GetResult();
                    var first=Enumerable.Range(0,ms.Length).Where(i=>ms[i]>=0).OrderBy(i=>ms[i]).FirstOrDefault();
                    if(ms[first]>=0) Console.WriteLine(choices[first]);
                } else if(args[0]=="relays") {
                    foreach(var name in TgBridge.RelayChoices()) Console.WriteLine(name);
                } else if(args[0]=="find") {
                    var candidates = TelegramTools.DownloadPublicList(6000).Take(12);
                    var checks = candidates.AsParallel().WithDegreeOfParallelism(4)
                        .Select(p=>new {Proxy=p,Ms=TelegramTools.CheckProxy(p,3500)})
                        .Where(x=>x.Ms>=0).OrderBy(x=>x.Ms).Take(5);
                    foreach(var x in checks) Console.WriteLine(x.Ms+" "+x.Proxy.Link);
                } else {
                    TelegramProxy p; string error;
                    if(!TelegramTools.TryParse(Console.ReadLine(),out p,out error)) return 2;
                    Console.WriteLine(TelegramTools.CheckProxy(p,5000));
                }
                return 0;
            } catch {return 1;}
        }
    }
}
