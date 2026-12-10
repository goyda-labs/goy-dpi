using System;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;

namespace GoyDPI
{
    internal sealed class ServiceDnsProxy
    {
        internal const int Port = 5453;
        private Process process;
        private string directory;
        internal bool Running { get { return process != null && !process.HasExited; } }

        internal async Task<bool> Start(string[] chatGpt, string[] gemini, string general)
        {
            Stop();
            directory = Path.Combine(Path.GetTempPath(), "GoyDPI-dns-" + Guid.NewGuid().ToString("N"));
            try
            {
                Directory.CreateDirectory(directory);
                using (var resource = Assembly.GetExecutingAssembly().GetManifestResourceStream("GoyDPI.DnsProxy.zip"))
                using (var archive = new ZipArchive(resource, ZipArchiveMode.Read))
                {
                    foreach (string file in new[] { "dnsproxy.exe", "LICENSE", "README.md" })
                        archive.GetEntry("windows-amd64/" + file).ExtractToFile(Path.Combine(directory, file));
                }
                string configuration = Path.Combine(directory, "upstreams.txt");
                var upstreams = new[] { general }
                    .Concat(chatGpt.Select(value => "[/chatgpt.com/openai.com/oaistatic.com/oaiusercontent.com/]" + value))
                    .Concat(gemini.Select(value => "[/gemini.google.com/generativelanguage.googleapis.com/aistudio.google.com/]" + value));
                File.WriteAllLines(configuration, upstreams);
                process = Process.Start(new ProcessStartInfo(Path.Combine(directory, "dnsproxy.exe"),
                    "-l 127.0.0.1 -p " + Port + " --cache --timeout=3s --bootstrap=1.1.1.1 --upstream=\"" + configuration + "\"")
                    { UseShellExecute = false, CreateNoWindow = true });
                var active = process;
                return await Task.Run(() =>
                {
                    bool listening = false;
                    for (int attempt = 0; attempt < 20 && !active.HasExited; attempt++)
                    {
                        try
                        {
                            using (var client = new TcpClient(AddressFamily.InterNetwork))
                                client.Connect(IPAddress.Loopback, Port);
                            listening = true;
                            break;
                        }
                        catch (SocketException) { Thread.Sleep(100); }
                    }
                    if (!listening || active.HasExited)
                        throw new InvalidOperationException("Прокси не открыл 127.0.0.1:" + Port + " · возможно, порт занят.");
                    if (chatGpt.Length > 0 && GeoHideDns.ResolveUdp("chatgpt.com", 4000, "127.0.0.1", Port).Length == 0)
                        throw new InvalidOperationException("DNS прокси не вернул IPv4 для ChatGPT.");
                    if (gemini.Length > 0 && GeoHideDns.ResolveUdp("gemini.google.com", 4000, "127.0.0.1", Port).Length == 0)
                        throw new InvalidOperationException("DNS прокси не вернул IPv4 для Gemini.");
                    return GeoHideDns.ResolveUdp("example.com", 4000, "127.0.0.1", Port).Length > 0;
                });
            }
            catch
            {
                Stop();
                throw;
            }
        }

        internal void Stop()
        {
            if (process != null)
            {
                try { if (!process.HasExited) { process.Kill(); process.WaitForExit(1200); } }
                catch (InvalidOperationException) { }
                catch (System.ComponentModel.Win32Exception) { }
                finally { process.Dispose(); process = null; }
            }
            if (directory != null)
            {
                try { Directory.Delete(directory, true); }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
                finally { directory = null; }
            }
        }
    }
}
