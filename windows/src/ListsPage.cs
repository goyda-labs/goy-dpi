using System;
using System.Collections.Generic;
using System.Linq;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using IO = System.IO;
using Shape = System.Windows.Shapes;

namespace ZapretWidget
{
    public sealed partial class WidgetController
    {
        private const int MaxRenderedRows = 150;

        private sealed class ListRow
        {
            public string Value, Status = "не проверено";
            public Brush Color = Grey;
            public bool IsNew;
            public Shape.Ellipse Dot;
            public TextBlock StatusText;
        }

        private readonly Dictionary<ListTools.Kind, List<ListRow>> listRows = new Dictionary<ListTools.Kind, List<ListRow>>();
        private readonly Dictionary<ListTools.Kind, List<string>> listComments = new Dictionary<ListTools.Kind, List<string>>();
        private HashSet<string> builtInDomains = new HashSet<string>();
        private ListTools.Kind listKind = ListTools.General;
        private bool listsDirty, listsSaving, listsChecking;
        private bool loadingServiceRules;
        private bool tachyonBlockTab;
        private string[] pendingSharedTachyon;
        private bool loadingTachyonTitles;
        private TachyonEntry[] tachyonTitles;

        private void InitLists()
        {
            G<Button>("BtnShareSettings").Click += (s, e) => ShareSettings();
            var offline = G<CheckBox>("ChkTachyonOffline");
            offline.IsChecked = settings.GetBool("tachyonOffline");
            Volatile.Write(ref tachyonOffline, offline.IsChecked == true ? 1 : 0);
            RoutedEventHandler changeOffline = (s, e) =>
            {
                bool enabled = offline.IsChecked == true;
                Volatile.Write(ref tachyonOffline, enabled ? 1 : 0);
                Volatile.Write(ref tachyonPreferredSource, 0);
                settings.SetBool("tachyonOffline", enabled);
            };
            offline.Checked += changeOffline;
            offline.Unchecked += changeOffline;
            var tachyon = G<Button>("BtnTachyon");
            tachyon.Click += async (s, e) => await ImportTachyon();
            foreach (ListTools.Kind k in ListTools.Kinds) { listRows[k] = new List<ListRow>(); listComments[k] = new List<string>(); }

            G<RadioButton>("SegGeneral").Checked += (s, e) => SelectKind(ListTools.General);
            G<RadioButton>("SegExclude").Checked += (s, e) => SelectKind(ListTools.Exclude);
            G<RadioButton>("SegIp").Checked += (s, e) => SelectKind(ListTools.IpExclude);
            G<RadioButton>("SegBlock").Checked += (s, e) => SelectKind(listKind, true);
            G<RadioButton>("NavLists").Checked += async (s, e) =>
            {
                ReloadLists(false);
                await LoadMissingTachyonTitles();
            };

            TextBox input = G<TextBox>("ListInput");
            input.TextChanged += (s, e) => ValidateInput();
            input.KeyDown += (s, e) => { if (e.Key == Key.Enter) { AddFromText(input.Text); e.Handled = true; } };
            G<Button>("BtnListAdd").Click += (s, e) => AddFromText(input.Text);
            G<Button>("BtnListPaste").Click += (s, e) =>
            {
                string text = "";
                try { text = Clipboard.GetText(); } catch { }
                if (string.IsNullOrWhiteSpace(text)) Toast("В буфере обмена нет текста");
                else AddFromText(text);
            };
            G<Button>("BtnListCheckAll").Click += async (s, e) => await CheckRows(listRows[listKind].ToList(), listKind);
            G<Button>("BtnListCancel").Click += (s, e) => { if (!listsSaving) ReloadLists(true); };
            G<Button>("BtnListApply").Click += async (s, e) => await ApplyLists();
            var serviceRules = G<CheckBox>("ChkWidgetServiceRules");
            RoutedEventHandler serviceChanged = (s, e) => { if (!loadingServiceRules) SetDirty(true); };
            serviceRules.Checked += serviceChanged;
            serviceRules.Unchecked += serviceChanged;
            SelectKind(ListTools.General);
        }

        private sealed class TachyonCatalog
        {
            public TachyonCatalog() { }
            public int version { get; set; }
            public TachyonEntry[] lists { get; set; }
        }

        private sealed class TachyonEntry
        {
            public TachyonEntry() { }
            public string id { get; set; }
            public string group { get; set; }
            public string title { get; set; }
            public string description { get; set; }
            public string recommended_action { get; set; }
            public Dictionary<string, int> counts { get; set; }
            public Dictionary<string, string> files { get; set; }

            public long RuleCount(bool subnetsOnly = false)
            {
                return counts == null ? 0 : counts.Where(pair => !subnetsOnly || pair.Key == "ipv4_cidr" || pair.Key == "ipv6_cidr")
                    .Sum(pair => (long)Math.Max(0, pair.Value));
            }

            public bool Has(string kind)
            {
                string path;
                return files != null && files.TryGetValue(kind, out path) && path == "release/" + kind + "/" + id + ".lst";
            }
        }

        private static string TachyonGroup(TachyonEntry entry)
        {
            if (entry.recommended_action == "direct") return "Напрямую";
            if (entry.recommended_action == "block")
                return entry.id.StartsWith("ads_", StringComparison.Ordinal) ||
                    new[] { "android_ads_block", "xiaomi_smarttv_ads", "win_spy", "telemetry_mobile_block" }.Contains(entry.id)
                    ? "Реклама и телеметрия" : "Блокировка угроз и контента";
            switch (entry.group)
            {
                case "regional": return "Региональные ограничения";
                case "ai": return "ИИ и ассистенты";
                case "social": return "Общение и соцсети";
                case "media": return "Видео, музыка и медиа";
                case "gaming": return "Игры и платформы";
                case "tech": return "Приложения и разработка";
                case "infra": return "CDN, облака и DNS";
                case "internal": return entry.id == "google_meet" ? "Общение и соцсети" : "Региональные ограничения";
                default: return "Другие сервисы";
            }
        }

        private FrameworkElement TachyonGroupHeader(string name)
        {
            return new Border
            {
                Background = B("#27303D"), CornerRadius = new CornerRadius(5),
                Margin = new Thickness(0, 10, 0, 5), Padding = new Thickness(8, 5, 8, 5),
                Child = new TextBlock { Text = name.ToUpperInvariant(), Foreground = Blue,
                    FontSize = 11, FontWeight = FontWeights.Bold }
            };
        }

        private DockPanel TachyonLabel(string id, TachyonEntry entry, bool showAction)
        {
            string title = entry == null ? id : entry.title ?? id;
            string[] parts = title.Split(new[] { " — ", " – " }, 2, StringSplitOptions.None);
            var label = new DockPanel();
            if (entry != null)
            {
                string action = showAction ? entry.recommended_action == "direct" ? "Direct"
                    : entry.recommended_action == "block" ? "Блокировка" : "" : "";
                var details = new StackPanel { VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(10, 0, 0, 0) };
                long count = entry.RuleCount();
                long lastTwo = count % 100, last = count % 10;
                string word = lastTwo >= 11 && lastTwo <= 14 ? "правил" : last == 1 ? "правило" : last >= 2 && last <= 4 ? "правила" : "правил";
                details.Children.Add(new TextBlock { Text = count.ToString("N0") + " " + word,
                    Foreground = Muted, FontSize = 11, TextAlignment = TextAlignment.Right });
                if (action.Length > 0)
                    details.Children.Add(new TextBlock { Text = action, FontSize = 10, TextAlignment = TextAlignment.Right,
                        Foreground = entry.recommended_action == "direct" ? Green : Amber });
                DockPanel.SetDock(details, Dock.Right);
                label.Children.Add(details);
            }
            var names = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
            names.Children.Add(new TextBlock { Text = parts[0], FontWeight = FontWeights.SemiBold,
                TextTrimming = TextTrimming.CharacterEllipsis });
            if (parts.Length == 2)
                names.Children.Add(new TextBlock { Text = parts[1], Foreground = Muted, FontSize = 10.5,
                    TextTrimming = TextTrimming.CharacterEllipsis, Margin = new Thickness(0, 2, 0, 0) });
            label.Children.Add(names);
            label.ToolTip = entry == null ? title : title + "\n" + entry.description;
            return label;
        }

        private static bool CanUseTachyonWithZapret(TachyonEntry entry)
        {
            if (!entry.Has("domains") && !entry.Has("subnets")) return false;
            if (entry.recommended_action == "direct" || entry.recommended_action == "block") return true;
            string description = entry.description ?? "";
            int close = description.IndexOf(']');
            return description.StartsWith("[", StringComparison.Ordinal) && close > 0 &&
                description.Substring(0, close).IndexOf("Desync", StringComparison.OrdinalIgnoreCase) >= 0;
        }

        private static bool TachyonMatchesTab(TachyonEntry entry, ListTools.Kind kind, bool blockTab)
        {
            if (!CanUseTachyonWithZapret(entry)) return false;
            if (blockTab) return entry.recommended_action == "block";
            if (entry.recommended_action == "block") return false;
            if (entry.recommended_action != "direct") return kind == ListTools.General;
            return kind == ListTools.Exclude ? entry.Has("domains")
                : kind == ListTools.IpExclude && entry.Has("subnets");
        }

        private TachyonEntry[] ChooseTachyonSets(TachyonEntry[] entries, HashSet<string> selected, Window owner, string scope, bool warp)
        {
            var dialog = WidgetModal("Каталог Tachyon", 510);
            dialog.Owner = owner;
            var panel = ModalBody(dialog, scope);
            var rows = new StackPanel();
            var search = new TextBox { Style = (Style)win.FindResource("Input"), Height = 32, ToolTip = "Поиск по названию и группе" };
            panel.Children.Add(search);
            panel.Children.Add(new ScrollViewer { Content = rows, MaxHeight = 380, VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
                Margin = new Thickness(0, 8, 0, 8) });
            Action render = () =>
            {
                rows.Children.Clear();
                string filter = search.Text.Trim();
                var matches = entries.Where(entry => ((entry.title ?? entry.id) + " " + entry.id + " " + TachyonGroup(entry) + " " + entry.description)
                    .IndexOf(filter, StringComparison.OrdinalIgnoreCase) >= 0);
                foreach (var group in matches.GroupBy(TachyonGroup).OrderBy(group => group.Key))
                {
                    rows.Children.Add(TachyonGroupHeader(group.Key));
                    foreach (var entry in group)
                    {
                        var label = TachyonLabel(entry.id, entry, !warp);
                        label.Margin = new Thickness(7, 4, 10, 4);
                        var toggle = WarpSwitch("", selected.Contains(entry.id));
                        toggle.Content = label;
                        toggle.Margin = new Thickness(0);
                        toggle.Checked += (s, e) => selected.Add(entry.id);
                        toggle.Unchecked += (s, e) => selected.Remove(entry.id);
                        var row = new Border { Child = toggle, Background = B("#1B1E26"),
                            CornerRadius = new CornerRadius(6), Padding = new Thickness(0, 0, 7, 0),
                            Margin = new Thickness(0, 0, 0, 4) };
                        row.ToolTip = (entry.title ?? entry.id) + "\n" + entry.description;
                        rows.Children.Add(row);
                    }
                }
            };
            search.TextChanged += (s, e) => render();
            render();
            var apply = new Button { Content = warp ? "Добавить маршруты" : "Загрузить и применить",
                Style = (Style)win.FindResource("PrimaryBtn") };
            apply.Click += (s, e) => dialog.DialogResult = true;
            panel.Children.Add(apply);
            return ShowWidgetModal(dialog, panel) ? entries.Where(entry => selected.Contains(entry.id)).ToArray() : null;
        }

        private async Task ImportTachyon()
        {
            if (root == null || listsSaving) { Toast("Сначала установите компоненты zapret"); return; }
            if (pendingSharedTachyon != null) { Toast("Примените или отмените импорт списков"); return; }
            var button = G<Button>("BtnTachyon");
            button.IsEnabled = false;
            string pending = null;
            bool locked = false;
            try
            {
                int timeout = ProbeTimeoutMs;
                var entries = await Task.Run(() => LoadTachyonCatalog(timeout));
                var selected = new HashSet<string>(settings.Get("tachyonLists").Split(','), StringComparer.Ordinal);
                var shown = entries.Where(entry => TachyonMatchesTab(entry, listKind, tachyonBlockTab)).ToArray();
                string scope = tachyonBlockTab ? "Блокировка" : listKind.Title;
                var chosen = ChooseTachyonSets(shown, selected, win, scope, false);
                if (chosen == null || listsSaving || pendingSharedTachyon != null || !CanChangeNetwork()) return;
                var enabled = entries.Where(entry => selected.Contains(entry.id) && CanUseTachyonWithZapret(entry)).ToArray();
                listsSaving = locked = true;
                bool blockSelected = enabled.Any(entry => entry.recommended_action == "block");
                bool hadBlock = new[] { ListTools.TachyonBlockDomains, ListTools.TachyonBlockSubnets }.Any(kind =>
                    IO.File.Exists(IO.Path.Combine(root, "lists", kind.File)));
                if (blockSelected && !ConfirmWarp("Применить блокировку Tachyon?", "Применить",
                    "Домены блокируются по точному имени через hosts.",
                    "Подсети блокируются для исходящих подключений Windows.")) return;
                pending = IO.Path.Combine(IO.Path.GetTempPath(), "zapret-tachyon-" + Guid.NewGuid().ToString("N"));
                await Task.Run(() => StageTachyon(enabled, pending, timeout, blockSelected || hadBlock));
                string args = "--save-lists --pending \"" + pending + "\"";
                if (proc.Running && proc.Strategy.Length > 0) args += " --start \"" + proc.Strategy + "\"";
                int code = await Task.Run(() => Zapret.RunElevatedWait(Assembly.GetExecutingAssembly().Location, args));
                if (code == -1) { Toast("Применение отменено"); return; }
                if (code != 0) { Toast("Ошибка применения · " + Bundle.ReadLastError()); return; }
                settings.Set("tachyonLists", string.Join(",", enabled.Select(entry => entry.id)));
                RememberTachyonTitles(enabled);
                RenderListRows();
                RefreshSoon();
                Toast("Наборов Tachyon применено · " + enabled.Length);
            }
            catch { Toast("Не удалось загрузить или применить каталог Tachyon"); }
            finally
            {
                if (pending != null)
                    try
                    {
                        foreach (var kind in ListTools.Managed) IO.File.Delete(IO.Path.Combine(pending, kind.File));
                        if (IO.Directory.Exists(pending)) IO.Directory.Delete(pending);
                    }
                    catch (IO.IOException) { }
                    catch (UnauthorizedAccessException) { }
                if (locked) listsSaving = false;
                button.IsEnabled = true;
            }
        }

        private static TachyonEntry[] LoadTachyonCatalog(int timeout)
        {
            var serializer = new System.Web.Script.Serialization.JavaScriptSerializer { MaxJsonLength = 4000000 };
            TachyonCatalog catalog = null;
            FetchValidatedTachyon("catalog.json", timeout, bytes =>
            {
                catalog = serializer.Deserialize<TachyonCatalog>(System.Text.Encoding.UTF8.GetString(bytes));
                return catalog != null && catalog.version == 1 && catalog.lists != null &&
                    catalog.lists.Length > 0 && catalog.lists.Length <= 500;
            });
            return catalog.lists.Where(entry => entry != null && System.Text.RegularExpressions.Regex.IsMatch(entry.id ?? "", "^[a-z0-9_]{1,64}$"))
                .GroupBy(entry => entry.id).Select(group => group.First()).OrderBy(entry => entry.group)
                .ThenBy(entry => entry.title).ToArray();
        }

        private string[] ActiveTachyonIds()
        {
            return settings.Get("tachyonLists").Split(new[] { ',' }, StringSplitOptions.RemoveEmptyEntries);
        }

        private void RememberTachyonTitles(TachyonEntry[] entries)
        {
            tachyonTitles = entries;
            settings.Set("tachyonTitles", new System.Web.Script.Serialization.JavaScriptSerializer().Serialize(entries));
        }

        private TachyonEntry[] CachedTachyonTitles()
        {
            if (tachyonTitles != null) return tachyonTitles;
            try
            {
                tachyonTitles = new System.Web.Script.Serialization.JavaScriptSerializer()
                    .Deserialize<TachyonEntry[]>(settings.Get("tachyonTitles"));
            }
            catch { }
            return tachyonTitles ?? (tachyonTitles = new TachyonEntry[0]);
        }

        private async Task LoadMissingTachyonTitles()
        {
            string[] active = ActiveTachyonIds();
            if (active.Length == 0 || loadingTachyonTitles || shotPath != null) return;
            var known = new HashSet<string>(CachedTachyonTitles().Select(entry => entry.id), StringComparer.Ordinal);
            if (active.All(known.Contains)) return;
            loadingTachyonTitles = true;
            try
            {
                int timeout = ProbeTimeoutMs;
                var catalog = await Task.Run(() => LoadTachyonCatalog(timeout));
                var selected = new HashSet<string>(ActiveTachyonIds(), StringComparer.Ordinal);
                RememberTachyonTitles(catalog.Where(entry => selected.Contains(entry.id)).ToArray());
                RenderTachyonRows();
            }
            catch { }
            finally { loadingTachyonTitles = false; }
        }

        private bool RenderTachyonRows()
        {
            var panel = G<StackPanel>("TachyonSelectedRows");
            panel.Children.Clear();
            var titles = CachedTachyonTitles().Where(entry => entry != null && entry.id != null)
                .GroupBy(entry => entry.id).ToDictionary(group => group.Key, group => group.First());
            string[] active = ActiveTachyonIds().Where(id =>
            {
                TachyonEntry entry;
                return titles.TryGetValue(id, out entry) && TachyonMatchesTab(entry, listKind, tachyonBlockTab);
            }).ToArray();
            G<Button>("BtnTachyon").Content = active.Length > 0 ? "Tachyon · " + active.Length : "Tachyon…";
            panel.Visibility = active.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
            if (active.Length == 0) return false;
            panel.Children.Add(TachyonGroupHeader("Наборы Tachyon · " + active.Length));
            foreach (string id in active)
            {
                var entry = titles[id];
                panel.Children.Add(new Border { Child = TachyonLabel(id, entry, true), Background = CardBg, BorderBrush = Line,
                    BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(8), Padding = new Thickness(10, 7, 10, 7),
                    Margin = new Thickness(0, 0, 0, 5) });
            }
            return true;
        }

        private static void StageTachyon(TachyonEntry[] entries, string pending, int timeout, bool reconcileBlock)
        {
            var output = ListTools.Managed.Where(kind => kind != ListTools.WidgetServices &&
                (reconcileBlock || (kind != ListTools.TachyonBlockDomains && kind != ListTools.TachyonBlockSubnets)))
                .ToDictionary(kind => kind, kind => new HashSet<string>(StringComparer.OrdinalIgnoreCase));
            if (entries.Length > 0)
            {
                var checksums = System.Text.Encoding.UTF8.GetString(FetchTachyon("sha256sums.txt", timeout));
                foreach (var entry in entries)
                {
                    var domains = entry.recommended_action == "block" ? ListTools.TachyonBlockDomains
                        : entry.recommended_action == "direct" ? ListTools.TachyonDirectDomains : ListTools.TachyonDomains;
                    var subnets = entry.recommended_action == "block" ? ListTools.TachyonBlockSubnets
                        : entry.recommended_action == "direct" ? ListTools.TachyonDirectSubnets : ListTools.TachyonSubnets;
                    if (entry.Has("domains")) AddTachyonEntries("domains/" + entry.id + ".lst", checksums, output[domains], domains, timeout);
                    if (entry.Has("subnets")) AddTachyonEntries("subnets/" + entry.id + ".lst", checksums, output[subnets], subnets, timeout);
                }
            }
            foreach (var pair in output)
                ListTools.WritePending(pending, pair.Key, new string[0], pair.Value.OrderBy(value => value));
        }

        private static void AddTachyonEntries(string file, string checksums, HashSet<string> values, ListTools.Kind kind, int timeout)
        {
            var expected = System.Text.RegularExpressions.Regex.Match(checksums, @"(?m)^([0-9a-f]{64})[ \t]+" +
                System.Text.RegularExpressions.Regex.Escape(file) + @"\r?$");
            if (!expected.Success) throw new IO.InvalidDataException();
            byte[] bytes = FetchValidatedTachyon(file, timeout, candidate =>
            {
                using (var sha = System.Security.Cryptography.SHA256.Create())
                    return BitConverter.ToString(sha.ComputeHash(candidate)).Replace("-", "")
                        .Equals(expected.Groups[1].Value, StringComparison.OrdinalIgnoreCase);
            });
            foreach (string line in System.Text.Encoding.UTF8.GetString(bytes).Split('\n'))
            {
                string entry = line.Trim();
                if (entry.Length == 0 || entry.StartsWith("#") || (!kind.IsIp && entry.IndexOfAny(new[] { '/', ':' }) >= 0)) continue;
                string value, error;
                if (ListTools.Normalize(kind, entry, out value, out error)) values.Add(value);
            }
            if (values.Count > 500000) throw new IO.InvalidDataException();
        }

        private static readonly string[] TachyonSources =
        {
            "https://raw.githubusercontent.com/Dushnilin/tachyon-lists/main/release/{0}",
            "https://api.github.com/repos/Dushnilin/tachyon-lists/contents/release/{0}?ref=main",
            "https://cdn.jsdelivr.net/gh/Dushnilin/tachyon-lists@main/release/{0}",
            "https://fastly.jsdelivr.net/gh/Dushnilin/tachyon-lists@main/release/{0}",
            "https://testingcf.jsdelivr.net/gh/Dushnilin/tachyon-lists@main/release/{0}",
            "https://gcore.jsdelivr.net/gh/Dushnilin/tachyon-lists@main/release/{0}"
        };
        private const int BundledTachyonSource = -1;
        private static int tachyonPreferredSource, tachyonOffline;

        private static byte[] FetchTachyon(string file, int timeout)
        {
            return FetchValidatedTachyon(file, timeout, bytes =>
                System.Text.RegularExpressions.Regex.IsMatch(System.Text.Encoding.UTF8.GetString(bytes),
                    @"(?m)^[0-9a-f]{64}[ \t]+(?:catalog\.json|(?:domains|subnets)/[a-z0-9_]+\.lst)\r?$"));
        }

        private static byte[] FetchValidatedTachyon(string file, int timeout, Func<byte[], bool> accept)
        {
            int preferred = Volatile.Read(ref tachyonPreferredSource);
            var sources = Volatile.Read(ref tachyonOffline) != 0
                ? new[] { BundledTachyonSource }.AsEnumerable()
                : new[] { preferred }.Concat(Enumerable.Range(0, TachyonSources.Length)
                    .Concat(new[] { BundledTachyonSource }).Where(i => i != preferred));
            foreach (int index in sources)
            {
                try
                {
                    byte[] bytes = FetchTachyonSource(file, timeout, index);
                    if (!accept(bytes)) continue;
                    Volatile.Write(ref tachyonPreferredSource, index);
                    return bytes;
                }
                catch (System.Net.WebException ex)
                {
                    if (ex.Response != null) ex.Response.Close();
                }
                catch (IO.InvalidDataException) { }
                catch (IO.IOException) { }
                catch (ArgumentException) { }
                catch (InvalidOperationException) { }
                catch (FormatException) { }
            }
            throw new IO.IOException("Tachyon · не удалось получить подходящий файл");
        }

        private sealed class GitHubFileContents
        {
            public GitHubFileContents() { }
            public string encoding { get; set; }
            public string content { get; set; }
        }

        private static byte[] FetchTachyonSource(string file, int timeout, int index)
        {
            if (index == BundledTachyonSource)
            {
                using (var resource = Assembly.GetExecutingAssembly().GetManifestResourceStream("ZapretWidget.Tachyon.zip"))
                using (var archive = new IO.Compression.ZipArchive(resource, IO.Compression.ZipArchiveMode.Read))
                {
                    var entry = archive.GetEntry(file);
                    if (entry == null || entry.Length > 16 * 1024 * 1024) throw new IO.InvalidDataException();
                    using (var stream = entry.Open())
                    using (var output = new IO.MemoryStream((int)entry.Length))
                    {
                        stream.CopyTo(output);
                        return output.ToArray();
                    }
                }
            }
            var request = (System.Net.HttpWebRequest)System.Net.WebRequest.Create(string.Format(TachyonSources[index], file));
            if (index == 1)
            {
                request.UserAgent = "ZapretWidget";
                request.Accept = "application/vnd.github.raw+json";
            }
            request.AllowAutoRedirect = false;
            request.Timeout = request.ReadWriteTimeout = timeout;
            using (var timer = new Timer(_ => request.Abort(), null, timeout, Timeout.Infinite))
            using (var response = (System.Net.HttpWebResponse)request.GetResponse())
            using (var stream = response.GetResponseStream())
            using (var output = new IO.MemoryStream())
            {
                if (response.StatusCode != System.Net.HttpStatusCode.OK) throw new IO.InvalidDataException();
                var buffer = new byte[8192];
                int read;
                while ((read = stream.Read(buffer, 0, buffer.Length)) > 0)
                {
                    if (output.Length + read > 16 * 1024 * 1024) throw new IO.InvalidDataException();
                    output.Write(buffer, 0, read);
                }
                byte[] bytes = output.ToArray();
                if (index != 1 || response.ContentType == null ||
                    response.ContentType.IndexOf("application/json", StringComparison.OrdinalIgnoreCase) < 0) return bytes;
                var payload = new System.Web.Script.Serialization.JavaScriptSerializer { MaxJsonLength = 16000000 }
                    .Deserialize<GitHubFileContents>(System.Text.Encoding.UTF8.GetString(bytes));
                return payload != null && payload.encoding == "base64" && !string.IsNullOrEmpty(payload.content)
                    ? Convert.FromBase64String(payload.content) : bytes;
            }
        }

        private sealed class SharedSettings
        {
            public SharedSettings() { }
            public int Version { get; set; }
            public string Strategy { get; set; }
            public string Routes { get; set; }
            public bool RoutesOff { get; set; }
            public string[] Apps { get; set; }
            public bool AppsOnly { get; set; }
            public bool AppsOff { get; set; }
            public Dictionary<string, string[]> Lists { get; set; }
            public string[] Tachyon { get; set; }
            public bool? WidgetServices { get; set; }
            public string PickTargets { get; set; }
        }

        private void ShareSettings()
        {
            var dialog = WidgetModal("Поделиться настройками", 460);
            var panel = ModalBody(dialog, "Стратегия, правила WARP и пользовательские списки.");
            var actions = new System.Windows.Controls.Primitives.UniformGrid { Rows = 1 };
            var export = new Button { Content = "Экспортировать", Style = (Style)win.FindResource("PrimaryBtn"), Margin = new Thickness(0, 0, 4, 0) };
            export.ToolTip = "Файл содержит пути к выбранным .exe на этом ПК.";
            var import = new Button { Content = "Импортировать", Style = (Style)win.FindResource("Btn"), Margin = new Thickness(4, 0, 0, 0) };
            export.Click += (s, e) => dialog.DialogResult = true;
            bool importing = false;
            import.Click += (s, e) => { importing = true; dialog.DialogResult = true; };
            actions.Children.Add(export);
            actions.Children.Add(import);
            panel.Children.Add(actions);
            if (!ShowWidgetModal(dialog, panel)) return;
            try
            {
                var serializer = SharedSettingsSerializer();
                const string filter = "Настройки Zapret Widget (*.json)|*.json";
                if (!importing)
                {
                    var save = new Microsoft.Win32.SaveFileDialog { FileName = "ZapretWidget-settings.json", Filter = filter };
                    if (save.ShowDialog(win) != true) return;
                    string json = serializer.Serialize(CaptureSharedSettings());
                    if (System.Text.Encoding.UTF8.GetByteCount(json) > SharedSettingsLimit)
                        throw new IO.InvalidDataException();
                    IO.File.WriteAllText(save.FileName, json);
                    Toast("Файл настроек сохранён");
                    return;
                }
                if (warpBusy || WarpTunnel.Status().HasValue || listsSaving || listsChecking)
                {
                    Toast("Отключите WARP и дождитесь завершения операций со списками");
                    return;
                }
                var open = new Microsoft.Win32.OpenFileDialog { Filter = filter, CheckFileExists = true };
                if (open.ShowDialog(win) != true) return;
                if (new IO.FileInfo(open.FileName).Length > SharedSettingsLimit) throw new IO.InvalidDataException();
                var shared = serializer.Deserialize<SharedSettings>(IO.File.ReadAllText(open.FileName));
                string routes;
                string[] apps;
                Dictionary<ListTools.Kind, string[]> entries;
                PrepareSharedSettings(shared, out routes, out apps, out entries);
                if (!ConfirmWarp("Импорт настроек", "Импортировать", "Правила WARP будут заменены. Списки будут объединены.",
                    (shared.Apps ?? new string[0]).Length == apps.Length ? "Списки применяются на вкладке «Списки»." : "Отсутствующие .exe пропущены. Добавьте их заново.")) return;
                bool pendingLists = ApplySharedSettings(shared, routes, apps, entries);
                Toast(pendingLists ? "Настройки импортированы · примените списки" : "Настройки импортированы");
            }
            catch { Toast("Не удалось прочитать или сохранить настройки"); }
        }

        private const int SharedSettingsLimit = 4000000;

        private SharedSettings CaptureSharedSettings()
        {
            if (!listsDirty) ReloadLists(false);
            var planned = PlannedStrategy();
            return new SharedSettings
            {
                Version = 2, Strategy = planned != null ? planned.Name : settings.Get("strategy"),
                Tachyon = pendingSharedTachyon ?? ActiveTachyonIds(),
                WidgetServices = root != null ? (bool?)(G<CheckBox>("ChkWidgetServiceRules").IsChecked == true) : null,
                PickTargets = settings.Get("pickTargets"),
                Routes = settings.Get("warpRoutes"), RoutesOff = settings.GetBool("warpRoutesOff"),
                Apps = ReadWarpApps(), AppsOnly = settings.Get("warpAppsMode") == "only", AppsOff = settings.GetBool("warpAppsOff"),
                Lists = ListTools.Kinds.ToDictionary(k => k.File, k => listRows[k].Select(r => r.Value).ToArray())
            };
        }

        private static void PrepareSharedSettings(SharedSettings shared, out string routes, out string[] apps,
            out Dictionary<ListTools.Kind, string[]> entries)
        {
            ValidateSharedSettings(shared);
            routes = shared.Routes ?? "";
            if (routes.Length > WarpTunnel.MaxRouteText) throw new IO.InvalidDataException();
            routes = WarpTunnel.NormalizeRouteSpec(routes);
            var paths = shared.Apps ?? new string[0];
            if (paths.Length > WarpApps.MaxApps) throw new IO.InvalidDataException();
            apps = paths.Where(p => p != null && WarpApps.IsApp(p)).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
            entries = new Dictionary<ListTools.Kind, string[]>();
            foreach (var kind in ListTools.Kinds)
            {
                string[] values;
                if (!shared.Lists.TryGetValue(kind.File, out values) || values == null || values.Length > 20000)
                    throw new IO.InvalidDataException();
                entries[kind] = values.Select(value =>
                {
                    string normalized, error;
                    if (value == null || value.Length > 256 || !ListTools.Normalize(kind, value, out normalized, out error))
                        throw new IO.InvalidDataException();
                    return normalized;
                }).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
            }
        }

        private bool ApplySharedSettings(SharedSettings shared, string routes, string[] apps,
            Dictionary<ListTools.Kind, string[]> entries)
        {
            if (!listsDirty) ReloadLists(false);
            if (!string.IsNullOrEmpty(shared.Strategy)) settings.Set("strategy", shared.Strategy);
            if (shared.Version == 2 && shared.PickTargets != null) settings.Set("pickTargets", shared.PickTargets);
            bool serviceChanged = shared.Version == 2 && shared.WidgetServices.HasValue &&
                G<CheckBox>("ChkWidgetServiceRules").IsChecked != shared.WidgetServices;
            if (serviceChanged) G<CheckBox>("ChkWidgetServiceRules").IsChecked = shared.WidgetServices;
            if (shared.Version == 2 && shared.Tachyon != null)
            {
                var imported = (pendingSharedTachyon ?? ActiveTachyonIds()).Union(shared.Tachyon, StringComparer.Ordinal).ToArray();
                if (!new HashSet<string>(ActiveTachyonIds(), StringComparer.Ordinal).SetEquals(imported))
                    pendingSharedTachyon = imported;
            }
            settings.Set("warpRoutes", routes);
            settings.SetBool("warpRoutesOff", shared.RoutesOff);
            settings.Set("warpApps", WarpApps.Encode(apps));
            settings.Set("warpAppsMode", shared.AppsOnly ? "only" : "");
            settings.SetBool("warpAppsOff", shared.AppsOff);
            int added = 0;
            foreach (var pair in entries)
            {
                var known = new HashSet<string>(listRows[pair.Key].Select(row => row.Value), StringComparer.OrdinalIgnoreCase);
                foreach (var value in pair.Value.Where(known.Add))
                {
                    listRows[pair.Key].Add(new ListRow { Value = value, IsNew = true });
                    added++;
                }
            }
            bool pendingLists = added > 0 || serviceChanged || pendingSharedTachyon != null;
            if (pendingLists)
            {
                SetDirty(true);
                G<RadioButton>("NavLists").IsChecked = true;
                RenderListRows();
            }
            RefreshWarp();
            RefreshSoon();
            return pendingLists;
        }

        private static System.Web.Script.Serialization.JavaScriptSerializer SharedSettingsSerializer()
        {
            return new System.Web.Script.Serialization.JavaScriptSerializer { MaxJsonLength = 4000000, RecursionLimit = 12 };
        }

        private static void ValidateSharedSettings(SharedSettings shared)
        {
            if (shared == null || (shared.Version != 1 && shared.Version != 2) || shared.Lists == null ||
                (shared.Strategy != null && (shared.Strategy.Length > 128 || shared.Strategy.Any(char.IsControl))))
                throw new IO.InvalidDataException();
            if (shared.Version == 1) return;
            if (shared.Tachyon != null && (shared.Tachyon.Length > 500 || shared.Tachyon.Any(id =>
                id == null || !System.Text.RegularExpressions.Regex.IsMatch(id, @"\A[a-z0-9_]{1,64}\z"))))
                throw new IO.InvalidDataException();
            if (shared.PickTargets != null) shared.PickTargets = Bundle.NormalizePickTargets(shared.PickTargets);
        }

        private void SelectKind(ListTools.Kind kind, bool blockTab = false)
        {
            listKind = kind;
            tachyonBlockTab = blockTab;
            var manual = blockTab ? Visibility.Collapsed : Visibility.Visible;
            G<UIElement>("ListInputRow").Visibility = manual;
            G<Button>("BtnListPaste").Visibility = manual;
            G<Button>("BtnListCheckAll").Visibility = manual;
            G<TextBlock>("ListHint").Text = blockTab ? "Блокировка доменов и подсетей из наборов Tachyon" : kind.Hint;
            G<TextBlock>("ListPlaceholder").Text = kind.Example;
            G<TextBox>("ListInput").Text = "";
            ValidateInput();
            RenderListRows();
        }

        private void ReloadLists(bool force)
        {
            if (listRows.Count == 0 || (listsDirty && !force)) return;
            var serviceRules = G<CheckBox>("ChkWidgetServiceRules");
            loadingServiceRules = true;
            try
            {
                serviceRules.IsEnabled = root != null;
                var file = root == null ? null : new IO.FileInfo(IO.Path.Combine(root, "lists", ListTools.WidgetServices.File));
                serviceRules.IsChecked = file != null && file.Exists && file.Length > 0;
            }
            finally { loadingServiceRules = false; }
            foreach (ListTools.Kind k in ListTools.Kinds)
            {
                var known = listRows[k].ToDictionary(r => r.Value, StringComparer.OrdinalIgnoreCase);
                listRows[k].Clear();
                listComments[k].Clear();
                if (root == null) continue;
                var entries = new List<string>();
                try { ListTools.Read(root, k, entries, listComments[k]); } catch { }
                foreach (string e in entries)
                {
                    ListRow old;
                    listRows[k].Add(known.TryGetValue(e, out old) && !old.IsNew ? old : new ListRow { Value = e });
                }
            }
            builtInDomains = root != null ? ListTools.ReadBuiltIn(root) : new HashSet<string>();
            pendingSharedTachyon = null;
            SetDirty(false);
            RenderListRows();
        }

        private void SetDirty(bool value)
        {
            listsDirty = value;
            G<UIElement>("ListApplyBar").Visibility = value ? Visibility.Visible : Visibility.Collapsed;
        }

        private static IEnumerable<string> SplitTokens(string text)
        {
            return (text ?? "").Split(new[] { ' ', '\t', '\r', '\n', ',', ';' }, StringSplitOptions.RemoveEmptyEntries)
                .Select(t => t.Trim()).Where(t => t.Length > 0 && !t.StartsWith("#"));
        }

        private void ValidateInput()
        {
            TextBox input = G<TextBox>("ListInput");
            TextBlock status = G<TextBlock>("ListInputStatus");
            G<UIElement>("ListPlaceholder").Visibility = input.Text.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
            List<string> tokens = SplitTokens(input.Text).ToList();
            bool canAdd = root != null && !listsSaving;
            if (tokens.Count == 0)
            {
                status.Visibility = Visibility.Collapsed;
                G<Button>("BtnListAdd").IsEnabled = false;
                return;
            }
            status.Visibility = Visibility.Visible;
            if (tokens.Count > 1)
            {
                int good = tokens.Count(t => { string v, er; return ListTools.Normalize(listKind, t, out v, out er); });
                status.Text = "Распознано " + good + " из " + tokens.Count;
                status.Foreground = good == tokens.Count ? Green : Amber;
                G<Button>("BtnListAdd").IsEnabled = canAdd && good > 0;
                return;
            }
            string value, error;
            if (!ListTools.Normalize(listKind, tokens[0], out value, out error))
            {
                status.Text = error;
                status.Foreground = Red;
                G<Button>("BtnListAdd").IsEnabled = false;
            }
            else if (listRows[listKind].Any(r => r.Value.Equals(value, StringComparison.OrdinalIgnoreCase)))
            {
                status.Text = value + " уже есть в этом списке";
                status.Foreground = Amber;
                G<Button>("BtnListAdd").IsEnabled = false;
            }
            else if (listKind == ListTools.General && ListTools.CoveredBy(builtInDomains, value))
            {
                status.Text = value + " уже входит во встроенный список";
                status.Foreground = Amber;
                G<Button>("BtnListAdd").IsEnabled = false;
            }
            else
            {
                status.Text = "Будет добавлено: " + value;
                status.Foreground = Green;
                G<Button>("BtnListAdd").IsEnabled = canAdd;
            }
        }

        private void AddFromText(string text)
        {
            if (root == null) { Toast("Списки станут доступны после первого включения"); return; }
            int invalid = 0, duplicates = 0, conflicts = 0;
            var added = new List<ListRow>();
            List<ListRow> rows = listRows[listKind];
            foreach (string token in SplitTokens(text))
            {
                string value, error;
                if (!ListTools.Normalize(listKind, token, out value, out error)) { invalid++; continue; }
                if (rows.Any(r => r.Value.Equals(value, StringComparison.OrdinalIgnoreCase))
                    || (listKind == ListTools.General && ListTools.CoveredBy(builtInDomains, value))) { duplicates++; continue; }
                if (listKind == ListTools.General && listRows[ListTools.Exclude].Any(r => r.Value.Equals(value, StringComparison.OrdinalIgnoreCase))) conflicts++;
                if (listKind == ListTools.Exclude && listRows[ListTools.General].Any(r => r.Value.Equals(value, StringComparison.OrdinalIgnoreCase))) conflicts++;
                var row = new ListRow { Value = value, IsNew = true };
                rows.Insert(added.Count, row);
                added.Add(row);
            }
            if (added.Count > 0)
            {
                SetDirty(true);
                G<TextBox>("ListInput").Text = "";
                RenderListRows();
                var ignored = CheckRows(added, listKind);
            }
            var message = new List<string>();
            if (added.Count > 0) message.Add("добавлено " + added.Count);
            if (duplicates > 0) message.Add("уже есть " + duplicates);
            if (invalid > 0) message.Add("с ошибкой " + invalid);
            if (conflicts > 0) message.Add("есть и в другом списке " + conflicts);
            if (message.Count > 0 && (added.Count != 1 || duplicates + invalid + conflicts > 0))
                Toast(char.ToUpper(message[0][0]) + string.Join(", ", message).Substring(1));
        }

        private void RemoveRow(ListRow row)
        {
            listRows[listKind].Remove(row);
            SetDirty(true);
            RenderListRows();
        }

        private void RenderListRows()
        {
            bool hasTachyon = RenderTachyonRows();
            StackPanel panel = G<StackPanel>("ListRows");
            panel.Children.Clear();
            List<ListRow> rows = !tachyonBlockTab && listRows.ContainsKey(listKind) ? listRows[listKind] : new List<ListRow>();
            G<TextBlock>("ListCount").Visibility = hasTachyon && rows.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
            G<TextBlock>("ListCount").Text = root == null ? "Списки появятся после первого включения"
                : rows.Count == 0 ? "Список пока пуст"
                : "Записей: " + rows.Count + (rows.Count > MaxRenderedRows ? ", показаны первые " + MaxRenderedRows : "");
            G<Button>("BtnListCheckAll").IsEnabled = rows.Count > 0 && !listsChecking;

            foreach (ListRow r in rows.Take(MaxRenderedRows))
            {
                ListRow row = r;
                var card = new Border { Background = CardBg, BorderBrush = row.IsNew ? Blue : Line, BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(8), Padding = new Thickness(12, 6, 6, 6), Margin = new Thickness(0, 0, 0, 5) };
                var grid = new Grid();
                grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(14) });
                if (!listKind.IsIp) grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(25) });
                grid.ColumnDefinitions.Add(new ColumnDefinition());
                grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                row.Dot = new Shape.Ellipse { Width = 8, Height = 8, Fill = row.Color, HorizontalAlignment = HorizontalAlignment.Left, VerticalAlignment = VerticalAlignment.Center };
                var names = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
                names.Children.Add(new TextBlock { Text = row.Value, FontSize = 12.5, TextTrimming = TextTrimming.CharacterEllipsis, ToolTip = row.Value });
                row.StatusText = new TextBlock { Text = row.Status, FontSize = 10.5, Foreground = Muted, TextTrimming = TextTrimming.CharacterEllipsis };
                names.Children.Add(row.StatusText);

                var check = new Button { Style = (Style)win.FindResource("IconBtn"), Content = "", ToolTip = "Проверить" };
                check.Click += async (s, e) => await CheckRows(new List<ListRow> { row }, listKind);
                var remove = new Button { Style = (Style)win.FindResource("IconBtn"), Content = "", ToolTip = "Удалить" };
                remove.Click += (s, e) => RemoveRow(row);

                int nameColumn = listKind.IsIp ? 1 : 2;
                Grid.SetColumn(names, nameColumn);
                Grid.SetColumn(check, nameColumn + 1);
                Grid.SetColumn(remove, nameColumn + 2);
                if (!listKind.IsIp)
                {
                    var icon = new Image { Width = 16, Height = 16, HorizontalAlignment = HorizontalAlignment.Left,
                        VerticalAlignment = VerticalAlignment.Center };
                    Grid.SetColumn(icon, 1);
                    grid.Children.Add(icon);
                    if (shotPath == null) QueueDomainIcon(row.Value, icon);
                }
                grid.Children.Add(row.Dot); grid.Children.Add(names); grid.Children.Add(check); grid.Children.Add(remove);
                card.Child = grid;
                panel.Children.Add(card);
            }
        }

        private static Tuple<Brush, string> CheckValue(ListTools.Kind kind, string value, int timeout)
        {
            if (kind.IsIp)
            {
                if (value.Contains("/")) return Tuple.Create(Muted, "подсеть, формат верный");
                long ms = Net.PingOnce(value, timeout);
                return ms >= 0 ? Tuple.Create(Green, "отвечает · " + ms + " мс") : Tuple.Create(Amber, "не отвечает на ping");
            }
            var timer = System.Diagnostics.Stopwatch.StartNew();
            ProbeResult r = Net.Probe(value, true, timeout);
            int remaining = timeout - (int)timer.ElapsedMilliseconds;
            if (!r.Ok && r.Error == "DNS" && remaining > 0 && !value.StartsWith("www."))
                r = Net.Probe("www." + value, true, remaining);
            if (r.Ok) return Tuple.Create(Green, "доступен · " + (r.TcpMs + r.TlsMs) + " мс");
            if (r.Error == "DNS") return Tuple.Create(Red, "домен не найден");
            if (r.Error == "TCP") return Tuple.Create(Red, "нет соединения, вероятно блокировка по IP");
            return Tuple.Create(Amber, "блокируется, нужен обход");
        }

        private static void ShowRow(ListRow row)
        {
            if (row.Dot != null) row.Dot.Fill = row.Color;
            if (row.StatusText != null) row.StatusText.Text = row.Status;
        }

        private async Task CheckRows(List<ListRow> rows, ListTools.Kind kind)
        {
            if (rows.Count == 0) return;
            bool whole = rows.Count > 1;
            if (whole) { listsChecking = true; G<Button>("BtnListCheckAll").IsEnabled = false; }
            using (var gate = new SemaphoreSlim(6))
            {
                string suffix = routeVpn ? " · через VPN" : "";
                var tasks = rows.Select(async row =>
                {
                    await gate.WaitAsync();
                    try
                    {
                        row.Color = Blue;
                        row.Status = "проверяю…";
                        ShowRow(row);
                        string value = row.Value;
                        int timeout = ProbeTimeoutMs;
                        Tuple<Brush, string> result = await Task.Run(() => CheckValue(kind, value, timeout));
                        row.Color = result.Item1;
                        row.Status = result.Item2 + suffix;
                        ShowRow(row);
                    }
                    finally { gate.Release(); }
                }).ToList();
                await Task.WhenAll(tasks);
            }
            if (whole)
            {
                listsChecking = false;
                G<Button>("BtnListCheckAll").IsEnabled = listRows[listKind].Count > 0;
            }
        }

        private async Task ApplyLists()
        {
            if (root == null || listsSaving) return;
            if (!CanChangeNetwork()) return;
            listsSaving = true;
            Button apply = G<Button>("BtnListApply");
            apply.IsEnabled = false;
            string pending = IO.Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "ZapretWidget", "lists-pending");
            try
            {
                if (IO.Directory.Exists(pending)) IO.Directory.Delete(pending, true);
                foreach (ListTools.Kind k in ListTools.Kinds)
                    ListTools.WritePending(pending, k, listComments[k], listRows[k].Select(r => r.Value));
                ListTools.WritePending(pending, ListTools.WidgetServices, new string[0],
                    G<CheckBox>("ChkWidgetServiceRules").IsChecked == true ? ListTools.ServiceDomains() : new string[0]);

                TachyonEntry[] sharedTachyon = null;
                if (pendingSharedTachyon != null)
                {
                    int timeout = ProbeTimeoutMs;
                    var selection = new HashSet<string>(pendingSharedTachyon, StringComparer.Ordinal);
                    var catalog = await Task.Run(() => LoadTachyonCatalog(timeout));
                    sharedTachyon = catalog.Where(entry => selection.Contains(entry.id) && CanUseTachyonWithZapret(entry)).ToArray();
                    if (sharedTachyon.Length != selection.Count)
                    {
                        Toast("В каталоге нет части импортированных наборов Tachyon");
                        return;
                    }
                    bool block = sharedTachyon.Any(entry => entry.recommended_action == "block");
                    if (block && !ConfirmWarp("Применить блокировку Tachyon?", "Применить",
                        "Домены блокируются через hosts.", "Подсети блокируются для исходящих подключений Windows.")) return;
                    await Task.Run(() => StageTachyon(sharedTachyon, pending, timeout, block));
                }

                string helperArgs = "--save-lists --pending \"" + pending + "\"";
                if (proc.Running)
                {
                    StrategyInfo planned = PlannedStrategy();
                    string strategy = proc.Strategy.Length > 0 ? proc.Strategy : planned != null ? planned.Name : "";
                    if (strategy.Length > 0) helperArgs += " --start \"" + strategy + "\"";
                }
                string args2 = helperArgs;
                int code = await Task.Run(() => Zapret.RunElevatedWait(Assembly.GetExecutingAssembly().Location, args2));
                if (code == -1) Toast("Действие отменено, изменения не сохранены");
                else if (code != 0) Toast("Не удалось сохранить: " + Bundle.ReadLastError());
                else
                {
                    if (sharedTachyon != null)
                    {
                        settings.Set("tachyonLists", string.Join(",", sharedTachyon.Select(entry => entry.id)));
                        RememberTachyonTitles(sharedTachyon);
                        }
                    foreach (ListTools.Kind k in ListTools.Kinds)
                        foreach (ListRow r in listRows[k]) r.IsNew = false;
                    ReloadLists(true);
                    Toast(proc.Running ? "Списки применены, обход перезапущен" : "Списки сохранены");
                    RefreshSoon();
                }
            }
            catch (Exception ex) { Toast("Ошибка: " + ex.Message); }
            finally
            {
                try { if (IO.Directory.Exists(pending)) IO.Directory.Delete(pending, true); } catch { }
                listsSaving = false;
                apply.IsEnabled = true;
            }
        }
    }
}
