using System;
using System.Linq;
using System.Security.Cryptography;
using System.Threading.Tasks;
using System.Net;
namespace GoyDPI {
    static class UnixRelay {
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
