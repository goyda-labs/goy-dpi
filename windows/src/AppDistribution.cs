using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Security.Cryptography;
using System.Security.Principal;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using Microsoft.Win32;

namespace GoyDPI
{
    internal static class AppDistribution
    {
        private const string Repo = "https://github.com/goyda-labs/goy-dpi/releases/download/";
        private const string Asset = "GoyDPI-Windows-x64-Setup.exe";
        private const string UninstallKey = @"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{7F0527D4-CA13-49DD-A2A9-0A71D3B7A43F}_is1";
        private static string CurrentExe { get { return Assembly.GetExecutingAssembly().Location; } }

        internal sealed class Release
        {
            public Version Version;
            public string Url;
            public string Hash;
            public long Size;
            internal string FeedTag;
        }

        internal static bool IsInstalled()
        {
            using (var key = Registry.LocalMachine.OpenSubKey(UninstallKey))
            {
                string path = key == null ? null : key.GetValue("InstallLocation") as string;
                string standard = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "GoyDPI", "GoyDPI.exe");
                return !string.IsNullOrEmpty(path) &&
                    string.Equals(Path.Combine(path, "GoyDPI.exe"), CurrentExe, StringComparison.OrdinalIgnoreCase) &&
                    string.Equals(standard, CurrentExe, StringComparison.OrdinalIgnoreCase);
            }
        }

        private static string StartupTaskName(string sid) { return "GoyDPI-" + sid; }

        private static dynamic TaskService()
        {
            dynamic service = Activator.CreateInstance(Type.GetTypeFromProgID("Schedule.Service"));
            service.Connect();
            return service;
        }

        internal static bool HasStartupTask()
        {
            using (var identity = WindowsIdentity.GetCurrent())
            {
                try { TaskService().GetFolder(@"\").GetTask(StartupTaskName(identity.User.Value)); return true; }
                catch (System.Runtime.InteropServices.COMException ex)
                {
                    if (ex.ErrorCode != unchecked((int)0x80070002)) throw;
                    return false;
                }
            }
        }

        internal static int RemoveStartupTasks()
        {
            try
            {
                dynamic folder = TaskService().GetFolder(@"\");
                foreach (dynamic task in folder.GetTasks(0))
                {
                    string name = task.Name;
                    if (!name.StartsWith("GoyDPI-S-1-", StringComparison.Ordinal)) continue;
                    foreach (dynamic action in task.Definition.Actions)
                    {
                        if (action.Type == 0 && string.Equals((string)action.Path, CurrentExe, StringComparison.OrdinalIgnoreCase))
                        {
                            folder.DeleteTask(name, 0);
                            break;
                        }
                    }
                }
                return 0;
            }
            catch (Exception ex) { Trace.WriteLine("GoyDPI autostart cleanup: " + ex.Message); return 1; }
        }

        internal static void SetStartupTask(bool enabled)
        {
            using (var identity = WindowsIdentity.GetCurrent())
            {
                string sid = identity.User.Value;
                string name = StartupTaskName(sid);
                dynamic service = TaskService();
                dynamic folder = service.GetFolder(@"\");
                if (!enabled)
                {
                    if (HasStartupTask()) folder.DeleteTask(name, 0);
                    return;
                }
                if (!IsInstalled()) throw new InvalidOperationException("Для автозапуска установите GoyDPI через Setup.exe.");
                dynamic task = service.NewTask(0);
                task.Principal.UserId = sid;
                task.Principal.LogonType = 3; // Interactive token.
                task.Principal.RunLevel = 1; // Highest available privileges.
                task.Settings.DisallowStartIfOnBatteries = false;
                task.Settings.StopIfGoingOnBatteries = false;
                task.Settings.ExecutionTimeLimit = "PT0S";
                dynamic trigger = task.Triggers.Create(9); // Logon.
                trigger.UserId = sid;
                dynamic action = task.Actions.Create(0); // Executable.
                action.Path = CurrentExe;
                action.Arguments = "--tray";
                folder.RegisterTaskDefinition(name, task, 6, sid, null, 3, null); // Create or update.
            }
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
                string json = null;
                try
                {
                    json = await client.DownloadStringTaskAsync("https://api.github.com/repos/goyda-labs/goy-dpi/releases?per_page=30");
                }
                catch (WebException ex)
                {
                    if (!GitHubReleaseFeed.RateLimited(ex)) throw;
                }
                if (json == null)
                {
                    Version currentVersion = Assembly.GetExecutingAssembly().GetName().Version;
                    var feed = await GitHubReleaseFeed.Check("goyda-labs/goy-dpi", currentVersion.ToString()).ConfigureAwait(false);
                    return new Release { FeedTag = feed.Tag, Url = feed.IsNewer ? feed.PageUrl : null };
                }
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

        internal static async Task StartInstaller(Release update)
        {
            if (!IsInstalled()) throw new InvalidOperationException("Сначала установите GoyDPI через Setup.exe.");
            string directory = Path.Combine(Path.GetDirectoryName(CurrentExe), "updates");
            Directory.CreateDirectory(directory);
            string staged = Path.Combine(directory, "GoyDPI-Setup-" + Guid.NewGuid().ToString("N") + ".exe");
            try
            {
                using (var client = Client()) await client.DownloadFileTaskAsync(update.Url, staged);
                VerifyInstaller(staged, update);

                foreach (string previous in Directory.GetFiles(directory, "GoyDPI-Setup-*.exe"))
                    if (previous != staged)
                        try { File.Delete(previous); } catch (IOException) { }
                Process.Start(new ProcessStartInfo(staged, "/SILENT /NORESTART /GOYDPIUPDATE") { UseShellExecute = true });
            }
            catch { if (File.Exists(staged)) File.Delete(staged); throw; }
        }

        internal static void VerifyInstaller(string file, Release update)
        {
            if (new FileInfo(file).Length != update.Size || Hash(file) != update.Hash)
                throw new InvalidDataException("Размер или SHA-256 установщика не совпадает с данными GitHub.");

            var info = FileVersionInfo.GetVersionInfo(file);
            var version = new Version(info.FileMajorPart, info.FileMinorPart, info.FileBuildPart, info.FilePrivatePart);
            if (version != update.Version)
                throw new InvalidDataException("Версия установщика не совпадает с версией релиза GitHub.");
        }
    }
}
