using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Security.Cryptography;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows;

namespace GoyDPI
{
    internal static class AppDistribution
    {
        private const string Repo = "https://github.com/goyda-labs/goy-dpi/releases/download/";
        private const string Asset = "GoyDPI-Windows-x64.exe";
        private static string CurrentExe { get { return Assembly.GetExecutingAssembly().Location; } }

        internal sealed class Release
        {
            public Version Version;
            public string Url;
            public string Hash;
            public long Size;
        }

        internal static int Install()
        {
            try
            {
                string folder = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs", "GoyDPI");
                Directory.CreateDirectory(folder);
                string target = Path.Combine(folder, "GoyDPI.exe");
                if (!File.Exists(target)) File.Copy(CurrentExe, target);
                else if (Assembly.GetExecutingAssembly().GetName().Version > AssemblyName.GetAssemblyName(target).Version)
                {
                    string staged = Path.Combine(folder, Guid.NewGuid().ToString("N") + ".download");
                    try
                    {
                        File.Copy(CurrentExe, staged);
                        File.Replace(staged, target, null);
                    }
                    finally
                    {
                        if (File.Exists(staged)) File.Delete(staged);
                    }
                }
                string menu = Environment.GetFolderPath(Environment.SpecialFolder.Programs);
                Directory.CreateDirectory(menu);
                dynamic shell = Activator.CreateInstance(Type.GetTypeFromProgID("WScript.Shell"));
                dynamic shortcut = shell.CreateShortcut(Path.Combine(menu, "GoyDPI.lnk"));
                shortcut.TargetPath = target;
                shortcut.WorkingDirectory = folder;
                shortcut.Save();
                MessageBox.Show("GoyDPI доступен в меню «Пуск».", "GoyDPI");
                return 0;
            }
            catch (Exception ex) { MessageBox.Show(ex.Message, "Установка GoyDPI"); return 1; }
        }

        private static WebClient Client()
        {
            var client = new WebClient();
            client.Headers[HttpRequestHeader.UserAgent] = "GoyDPI-Windows";
            return client;
        }

        internal static async Task<Release> Check()
        {
            using (var client = Client())
            {
                var json = await client.DownloadStringTaskAsync("https://api.github.com/repos/goyda-labs/goy-dpi/releases?per_page=30");
                var releases = new JavaScriptSerializer().Deserialize<Dictionary<string, object>[]>(json);
                var current = Assembly.GetExecutingAssembly().GetName().Version;
                var found = new List<Release>();
                foreach (var release in releases)
                {
                    if (Equals(release["draft"], true) || Equals(release["prerelease"], true)) continue;
                    string tag = release["tag_name"] as string;
                    Version version;
                    if (tag == null || !Regex.IsMatch(tag, @"\Av\d+\.\d+\.\d+\z") ||
                        !Version.TryParse(tag.Substring(1) + ".0", out version) || version <= current) continue;
                    foreach (var asset in ((System.Collections.IEnumerable)release["assets"]).OfType<Dictionary<string, object>>())
                    {
                        if (!Equals(asset["name"], Asset) || !Equals(asset["state"], "uploaded")) continue;
                        var url = Repo + tag + "/" + Asset;
                        object digest;
                        long size = Convert.ToInt64(asset["size"]);
                        if (Equals(asset["browser_download_url"], url) && asset.TryGetValue("digest", out digest) &&
                            digest is string && Regex.IsMatch((string)digest, @"\Asha256:[0-9a-f]{64}\z") &&
                            size > 0 && size <= 128L * 1024 * 1024)
                            found.Add(new Release { Version = version, Url = url, Hash = ((string)digest).Substring(7), Size = size });
                    }
                }
                return found.OrderByDescending(item => item.Version).FirstOrDefault();
            }
        }

        private static string Hash(string file)
        {
            using (var stream = File.OpenRead(file))
            using (var sha = SHA256.Create())
                return BitConverter.ToString(sha.ComputeHash(stream)).Replace("-", "").ToLowerInvariant();
        }

        internal static async Task Stage(Release update)
        {
            string staged = CurrentExe + "." + Guid.NewGuid().ToString("N") + ".download";
            try
            {
                using (var client = Client()) await client.DownloadFileTaskAsync(update.Url, staged);
                if (new FileInfo(staged).Length != update.Size || Hash(staged) != update.Hash ||
                    AssemblyName.GetAssemblyName(staged).Version != update.Version)
                    throw new InvalidDataException("Скачанный файл не прошёл проверку.");

                string helper = Path.Combine(Path.GetTempPath(), "GoyDPI-update-" + Guid.NewGuid().ToString("N") + ".exe");
                File.Copy(CurrentExe, helper);
                var pid = Process.GetCurrentProcess().Id;
                Process.Start(helper, "--replace-app --parent " + pid + " --destination \"" + CurrentExe +
                    "\" --staged \"" + staged + "\" --sha256 " + update.Hash);
            }
            catch { if (File.Exists(staged)) File.Delete(staged); throw; }
        }

        internal static int Replace(string[] args)
        {
            try
            {
                string target = Program.Arg(args, "--destination");
                string expected = Program.Arg(args, "--sha256");
                int parent = int.Parse(Program.Arg(args, "--parent"));
                try
                {
                    using (var process = Process.GetProcessById(parent))
                        if (!process.WaitForExit(30000)) throw new IOException("GoyDPI не завершился.");
                }
                catch (ArgumentException) { }
                string staged = Program.Arg(args, "--staged");
                if (Hash(staged) != expected) throw new InvalidDataException("Контрольная сумма изменилась.");
                File.Replace(staged, target, null);
                Process.Start(target);
                return 0;
            }
            catch (Exception ex) { MessageBox.Show(ex.Message, "Обновление GoyDPI"); return 1; }
        }
    }
}
