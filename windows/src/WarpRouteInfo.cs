using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Media.Imaging;

namespace ZapretWidget
{
    internal static class WarpRouteInfo
    {
        private struct Range
        {
            internal byte[] First, Last;
            internal string Country;
        }

        private static readonly Lazy<Task<Range[][]>> Database = new Lazy<Task<Range[][]>>(() => Task.Run(() => LoadDatabase()));
        private static readonly ConcurrentDictionary<string, Lazy<Task<BitmapSource>>> Images =
            new ConcurrentDictionary<string, Lazy<Task<BitmapSource>>>(StringComparer.Ordinal);
        private static readonly SemaphoreSlim Downloads = new SemaphoreSlim(4);
        private static readonly string Cache = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "ZapretWidget", "route-icons");

        internal static async Task<string> Country(IPAddress address)
        {
            byte[] target = address.GetAddressBytes();
            var ranges = (await Database.Value.ConfigureAwait(false))[target.Length == 4 ? 0 : 1];
            int low = 0, high = ranges.Length - 1;
            while (low <= high)
            {
                int middle = low + (high - low) / 2;
                var range = ranges[middle];
                if (Compare(target, range.First) < 0) high = middle - 1;
                else if (Compare(target, range.Last) > 0) low = middle + 1;
                else return IsCountry(range.Country) ? range.Country : null;
            }
            return null;
        }

        private static bool IsCountry(string value)
        {
            return value.Length == 2 && value.All(c => c >= 'A' && c <= 'Z') && value != "ZZ";
        }

        private static int Compare(byte[] first, byte[] second)
        {
            for (int i = 0; i < first.Length; i++)
                if (first[i] != second[i]) return first[i] - second[i];
            return 0;
        }

        private static Range[][] LoadDatabase()
        {
            var ranges = new[] { new List<Range>(), new List<Range>() };
            using (var data = Assembly.GetExecutingAssembly().GetManifestResourceStream("ZapretWidget.GeoIp.csv.gz"))
            using (var stream = new GZipStream(data, CompressionMode.Decompress))
            using (var reader = new StreamReader(stream))
            {
                string line;
                while ((line = reader.ReadLine()) != null)
                {
                    string[] fields = line.Split(',');
                    IPAddress first, last;
                    if (fields.Length != 3 || !IPAddress.TryParse(fields[0], out first) ||
                        !IPAddress.TryParse(fields[1], out last) || first.AddressFamily != last.AddressFamily) continue;
                    byte[] start = first.GetAddressBytes();
                    ranges[start.Length == 4 ? 0 : 1].Add(new Range
                    {
                        First = start, Last = last.GetAddressBytes(), Country = string.Intern(fields[2])
                    });
                }
            }
            return ranges.Select(list =>
            {
                list.Sort((left, right) => Compare(left.First, right.First));
                return list.ToArray();
            }).ToArray();
        }

        internal static Task<BitmapSource> DomainIcon(string host)
        {
            if (host.Length > 253 || Uri.CheckHostName(host) != UriHostNameType.Dns) return Task.FromResult<BitmapSource>(null);
            string url = "https://www.google.com/s2/favicons?sz=32&domain=" + Uri.EscapeDataString(host);
            return Icon("domain-" + host.LowerInvariantHash(), url);
        }

        private static string LowerInvariantHash(this string value)
        {
            using (var hash = System.Security.Cryptography.SHA256.Create())
                return BitConverter.ToString(hash.ComputeHash(System.Text.Encoding.ASCII.GetBytes(value.ToLowerInvariant())))
                    .Replace("-", "");
        }

        internal static Task<BitmapSource> Flag(string country)
        {
            if (!IsCountry(country)) return Task.FromResult<BitmapSource>(null);
            string code = country.ToLowerInvariant();
            return Icon("flag-" + code, "https://flagcdn.com/w40/" + code + ".png");
        }

        private static Task<BitmapSource> Icon(string key, string url)
        {
            return Images.GetOrAdd(key, _ => new Lazy<Task<BitmapSource>>(() =>
                Task.Run(() => GetImage(key, url)))).Value;
        }

        private static BitmapSource ReadCached(string path)
        {
            try
            {
                var file = new FileInfo(path);
                if (!file.Exists || file.Length > 131072 || DateTime.UtcNow - file.LastWriteTimeUtc > TimeSpan.FromDays(30))
                    return null;
                return Decode(File.ReadAllBytes(path));
            }
            catch { return null; }
        }

        private static async Task<BitmapSource> GetImage(string key, string url)
        {
            string path = Path.Combine(Cache, key + ".png");
            var cached = ReadCached(path);
            if (cached != null) return cached;
            string miss = path + ".miss";
            await Downloads.WaitAsync().ConfigureAwait(false);
            try
            {
                if (DateTime.UtcNow - File.GetLastWriteTimeUtc(miss) < TimeSpan.FromHours(12)) return null;
                var request = (HttpWebRequest)WebRequest.Create(url);
                request.Timeout = request.ReadWriteTimeout = 3500;
                request.MaximumAutomaticRedirections = 2;
                using (var timer = new Timer(_ => request.Abort(), null, 4500, Timeout.Infinite))
                using (var response = (HttpWebResponse)request.GetResponse())
                using (var stream = response.GetResponseStream())
                using (var output = new MemoryStream())
                {
                    var buffer = new byte[4096];
                    int read;
                    while ((read = stream.Read(buffer, 0, buffer.Length)) != 0)
                    {
                        if (output.Length + read > 131072) throw new InvalidDataException();
                        output.Write(buffer, 0, read);
                    }
                    byte[] bytes = output.ToArray();
                    var image = Decode(bytes);
                    try
                    {
                        Directory.CreateDirectory(Cache);
                        File.WriteAllBytes(path, bytes);
                    }
                    catch (IOException) { }
                    catch (UnauthorizedAccessException) { }
                    return image;
                }
            }
            catch (Exception ex)
            {
                var error = ex as WebException;
                if (error != null && error.Response != null) error.Response.Dispose();
                try { Directory.CreateDirectory(Cache); File.WriteAllBytes(miss, new byte[0]); } catch { }
                return null;
            }
            finally { Downloads.Release(); }
        }

        private static BitmapSource Decode(byte[] bytes)
        {
            using (var stream = new MemoryStream(bytes, false))
            {
                var image = new BitmapImage();
                image.BeginInit();
                image.CacheOption = BitmapCacheOption.OnLoad;
                image.DecodePixelWidth = 40;
                image.StreamSource = stream;
                image.EndInit();
                image.Freeze();
                return image;
            }
        }
    }
}
