using System;
using System.ComponentModel;
using System.Linq;
using System.Security.Cryptography;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;

namespace ZapretWidget
{
    public sealed partial class WidgetController
    {
        private TelegramProxy tgProxy;
        private TelegramRelayProcess tgBridge;
        private bool preferPublicTelegram;

        private TelegramProxy TelegramLatencyProxy(out string route)
        {
            if (tgBridge != null && tgBridge.Port > 0 && (!preferPublicTelegram || tgProxy == null))
            {
                route = "встроенный прокси";
                return tgBridge.AsProxy();
            }
            route = tgProxy == null ? "" : "публичный прокси";
            return tgProxy;
        }

        private void TelegramProbeChanged()
        {
            string route;
            var proxy = TelegramLatencyProxy(out route);
            probeEpoch++;
            telegramDesktop.Last = null;
            telegramDesktop.History.Clear();
            var row = probeRows[telegramDesktop];
            row.Card.Visibility = proxy == null ? Visibility.Collapsed : Visibility.Visible;
            row.Dot.Fill = Blue;
            row.Value.Text = "проверяю…";
            row.Value.ToolTip = route;
            row.Spark.Children.Clear();
            RenderHealth();
            if (shotPath == null && !exiting) probeDue = DateTime.UtcNow;
        }

        private async Task ToggleTgBridge()
        {
            if (tgBridge != null)
            {
                StopTgBridge();
                return;
            }

            var status = G<TextBlock>("TgBridgeStatus");
            var timing = G<TextBlock>("TgBridgeTiming");
            TelegramRelayProcess bridge = null;
            try
            {
                byte[] secret;
                try { secret = Convert.FromBase64String(settings.Get("tgBridgeKey") ?? ""); }
                catch (FormatException) { secret = new byte[0]; }
                if (secret.Length != 16)
                {
                    secret = new byte[16];
                    using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(secret);
                    settings.Set("tgBridgeKey", Convert.ToBase64String(secret));
                }
                int port;
                if (!int.TryParse(settings.Get("tgBridgePort"), out port) || port < 1024 || port > 65516)
                    port = 1443;
                bridge = new TelegramRelayProcess(secret, port, settings.Get("tgRelay"), ProbeTimeoutMs);
                tgBridge = bridge;
                G<Button>("BtnTgBridge").Content = "Остановить";
                status.Text = "Запускаю локальный прокси…";
                await bridge.WaitForListener();
                if (tgBridge != bridge || exiting) return;
                preferPublicTelegram = false;
                TelegramProbeChanged();
                settings.Set("tgBridgePort", bridge.Port.ToString());
                G<Button>("BtnTgBridgeOpen").IsEnabled = true;
                status.Text = "Проверяю соединение с Telegram…";
                string[] result = (await bridge.ReadProbe()).Split('|');
                if (tgBridge != bridge || exiting) return;
                int ms;
                if (result.Length != 2 || !int.TryParse(result[0], out ms)) throw new InvalidOperationException();
                status.Text = ms >= 0 ? (result[1] == "relay" ? "Telegram отвечает · через реле" : "Telegram отвечает")
                    : "Порт открыт · Telegram не ответил";
                timing.Text = ms >= 0 ? ms + " мс" : "";
            }
            catch
            {
                if (tgBridge != bridge || exiting) return;
                StopTgBridge();
                status.Text = "Не удалось запустить процесс прокси";
            }
        }

        private void StopTgBridge()
        {
            if (tgBridge != null) tgBridge.Dispose();
            tgBridge = null;
            TelegramProbeChanged();
            G<Button>("BtnTgBridge").Content = "Запустить прокси";
            G<Button>("BtnTgBridgeOpen").IsEnabled = false;
            G<TextBlock>("TgBridgeStatus").Text = "Выключен";
            G<TextBlock>("TgBridgeTiming").Text = "";
        }

        private void InitTelegram()
        {
            G<Button>("BtnTgRelay").Click += (s, e) => ChooseTgRelay();
            G<Button>("BtnTgBridge").Click += async (s, e) => await ToggleTgBridge();
            G<Button>("BtnTgBridgeOpen").Click += (s, e) =>
            {
                if (tgBridge == null) return;
                try
                {
                    if (preferPublicTelegram)
                    {
                        preferPublicTelegram = false;
                        TelegramProbeChanged();
                    }
                    System.Diagnostics.Process.Start(tgBridge.Link);
                    Toast("Подтвердите подключение прокси в Telegram");
                }
                catch (Win32Exception) { Toast("Не удалось открыть Telegram Desktop"); }
            };
            TextBox input = G<TextBox>("TgProxyInput");
            input.TextChanged += (s, e) => ValidateTgProxy(true);
            G<Button>("BtnTgCheck").Click += async (s, e) => await CheckTgProxy();
            G<Button>("BtnTgAdd").Click += (s, e) => AddTgProxy();
            G<Button>("BtnTgFind").Click += async (s, e) => await FindPublicProxies();
            input.Text = settings.Get("tgProxy");
            ValidateTgProxy(false);
        }

        private void ChooseTgRelay()
        {
            string[] domains = TgBridge.RelayChoices();
            var dialog = WidgetModal("Сервер прокси Telegram", 460);
            var panel = ModalBody(dialog, "Измерение показывает время открытия WebSocket до реле.");
            var list = ModalOptions();
            list.Items.Add("Автовыбор");
            foreach (string domain in domains) list.Items.Add(domain);
            list.SelectedIndex = Array.IndexOf(domains, settings.Get("tgRelay")) + 1;
            panel.Children.Add(list);
            var buttons = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right,
                Margin = new Thickness(0, 12, 0, 0) };
            var style = (Style)win.FindResource("Btn");
            var test = new Button { Content = "Измерить", Style = style };
            var cancel = new Button { Content = "Отмена", Style = style, IsCancel = true, Margin = new Thickness(6, 0, 0, 0) };
            var save = new Button { Content = "Сохранить", Style = (Style)win.FindResource("PrimaryBtn"),
                IsDefault = true, Margin = new Thickness(6, 0, 0, 0) };
            test.Click += async (s, e) =>
            {
                test.IsEnabled = false;
                test.Content = "Проверяю…";
                int[] results;
                try { results = await TelegramRelayProcess.Measure(ProbeTimeoutMs); }
                catch { results = new int[0]; }
                if (!dialog.IsVisible) return;
                int selected = list.SelectedIndex;
                for (int i = 0; i < domains.Length; i++)
                    list.Items[i + 1] = domains[i] + (i >= results.Length ? " · проверка недоступна" :
                        results[i] < 0 ? " · WebSocket не открыт" : " · " + results[i] + " мс");
                list.SelectedIndex = Math.Max(0, selected);
                test.Content = "Измерить";
                test.IsEnabled = true;
            };
            save.Click += (s, e) => dialog.DialogResult = true;
            buttons.Children.Add(test);
            buttons.Children.Add(cancel);
            buttons.Children.Add(save);
            panel.Children.Add(buttons);
            if (!ShowWidgetModal(dialog, panel)) return;
            settings.Set("tgRelay", list.SelectedIndex > 0 ? domains[list.SelectedIndex - 1] : "");
            if (tgBridge != null) Toast("Выбор применится после перезапуска прокси");
        }

        private void ValidateTgProxy(bool save)
        {
            TextBox input = G<TextBox>("TgProxyInput");
            TextBlock status = G<TextBlock>("TgProxyStatus");
            G<UIElement>("TgProxyPlaceholder").Visibility = input.Text.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
            string error;
            TelegramProxy parsed;
            string oldLink = tgProxy == null ? "" : tgProxy.Link;
            bool ok = TelegramTools.TryParse(input.Text, out parsed, out error);
            tgProxy = ok ? parsed : null;
            G<Button>("BtnTgCheck").IsEnabled = ok;
            G<Button>("BtnTgAdd").IsEnabled = ok;

            status.Visibility = input.Text.Trim().Length == 0 ? Visibility.Collapsed : Visibility.Visible;
            if (!ok)
            {
                status.Text = error;
                status.Foreground = Red;
            }
            else
            {
                status.Text = parsed.Server + ":" + parsed.Port + (parsed.FakeTls ? " · с маскировкой" : " · без маскировки");
                status.Foreground = parsed.FakeTls ? Green : Amber;
            }
            if (save && (ok || input.Text.Trim().Length == 0)) settings.Set("tgProxy", input.Text.Trim());
            string newLink = tgProxy == null ? "" : tgProxy.Link;
            if (oldLink != newLink && (tgBridge == null || preferPublicTelegram)) TelegramProbeChanged();
        }

        private async Task CheckTgProxy()
        {
            TelegramProxy proxy = tgProxy;
            if (proxy == null) return;
            Button check = G<Button>("BtnTgCheck");
            TextBlock status = G<TextBlock>("TgProxyStatus");
            check.IsEnabled = false;
            status.Text = "Проверяю…";
            status.Foreground = Muted;
            try
            {
                int timeout = ProbeTimeoutMs;
                int ms = await Task.Run(() => TelegramTools.CheckProxy(proxy, timeout));
                string via = routeVpn ? " · через VPN" : "";
                status.Text = ms >= 0 ? "Работает · " + ms + " мс" + via
                    : ms == TelegramTools.NotAProxy ? "Неверный secret" + via
                    : ms == TelegramTools.NoTelegram ? "Telegram не отвечает" + via
                    : "Недоступен" + via;
                status.Foreground = ms >= 0 ? Green : Red;
            }
            finally { check.IsEnabled = tgProxy != null; }
        }

        private void AddTgProxy()
        {
            if (tgProxy == null) return;
            try
            {
                if (!preferPublicTelegram && tgBridge != null)
                {
                    preferPublicTelegram = true;
                    TelegramProbeChanged();
                }
                TelegramTools.OpenInTelegram(tgProxy);
                Toast("Подтвердите подключение прокси в окне Telegram");
            }
            catch (Win32Exception) { Toast("Telegram Desktop не найден. Установите его и нажмите ещё раз"); }
            catch (Exception ex) { Toast("Не удалось открыть Telegram: " + ex.Message); }
        }

        private bool tgFinding;

        // Downloads the public list and checks every proxy all the way to a real Telegram server.
        private async Task FindPublicProxies()
        {
            if (tgFinding) return;
            tgFinding = true;
            Button find = G<Button>("BtnTgFind");
            TextBlock status = G<TextBlock>("TgFindStatus");
            StackPanel found = G<StackPanel>("TgFound");
            find.IsEnabled = false;
            found.Children.Clear();
            status.Visibility = Visibility.Visible;
            status.Foreground = Muted;
            status.Text = "Загружаю список…";
            try
            {
                int listTimeout = ProbeTimeoutMs;
                System.Collections.Generic.List<TelegramProxy> list = await Task.Run(() => TelegramTools.DownloadPublicList(listTimeout));
                int done = 0;
                var results = new System.Collections.Concurrent.ConcurrentBag<Tuple<TelegramProxy, int>>();
                using (var gate = new System.Threading.SemaphoreSlim(24))
                {
                    var tasks = list.Select(async p =>
                    {
                        await gate.WaitAsync();
                        try
                        {
                            int timeout = ProbeTimeoutMs;
                            int ms = await Task.Run(() => TelegramTools.CheckProxy(p, timeout));
                            if (ms >= 0) results.Add(Tuple.Create(p, ms));
                        }
                        finally
                        {
                            gate.Release();
                            done++;
                            status.Text = "Проверено " + done + "/" + list.Count + " · рабочих " + results.Count;
                        }
                    }).ToList();
                    await Task.WhenAll(tasks);
                }

                // Proxies disguised as HTTPS survive DPI better, so they go first among similar speeds.
                var best = results.OrderBy(r => r.Item2 + (r.Item1.FakeTls ? 0 : 150)).Take(5).ToList();
                status.Text = (best.Count == 0 ? "Рабочих нет" : "Рабочих " + results.Count + " из " + list.Count) + (routeVpn ? " · через VPN" : "");
                status.Foreground = best.Count == 0 ? Red : routeVpn ? Amber : Muted;
                foreach (Tuple<TelegramProxy, int> r in best) found.Children.Add(BuildFoundRow(r.Item1, r.Item2));
            }
            catch (Exception ex)
            {
                status.Text = "Список не загрузился";
                status.ToolTip = ex.Message;
                status.Foreground = Red;
            }
            finally
            {
                tgFinding = false;
                find.IsEnabled = true;
                probeDue = DateTime.UtcNow.AddSeconds(1);
            }
        }

        private Border BuildFoundRow(TelegramProxy proxy, int ms)
        {
            var card = new Border { Background = CardBg, BorderBrush = Line, BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(7), Padding = new Thickness(10, 6, 6, 6), Margin = new Thickness(0, 0, 0, 4) };
            var grid = new Grid();
            grid.ColumnDefinitions.Add(new ColumnDefinition());
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var info = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
            info.Children.Add(new TextBlock { Text = proxy.Server, FontSize = 12, TextTrimming = TextTrimming.CharacterEllipsis });
            info.Children.Add(new TextBlock
            {
                Text = ms + " мс · " + (proxy.FakeTls ? "с маскировкой" : "без маскировки"),
                FontSize = 10.5,
                Foreground = proxy.FakeTls ? Green : Amber,
                TextTrimming = TextTrimming.CharacterEllipsis
            });
            var use = new Button { Style = (Style)win.FindResource("Btn"), Content = "Использовать", Padding = new Thickness(9, 4, 9, 4), FontSize = 12, VerticalAlignment = VerticalAlignment.Center };
            use.Click += (s, e) =>
            {
                G<TextBox>("TgProxyInput").Text = proxy.Link;
                AddTgProxy();
            };
            Grid.SetColumn(use, 1);
            grid.Children.Add(info);
            grid.Children.Add(use);
            card.Child = grid;
            return card;
        }

        // Direct reachability comes from the regular latency check of the Telegram servers.
        private void UpdateTelegramDirect()
        {
            TextBlock direct = G<TextBlock>("TgDirect");
            var group = targets.Where(t => t.Group == "Telegram" && t.Last != null).ToList();
            if (group.Count == 0) { direct.Text = "проверка…"; direct.Foreground = Muted; return; }
            bool ok = group.Any(t => t.Last.Ok);
            if (routeVpn)
            {
                direct.Text = ok ? "работает через VPN" : "недоступен даже через VPN";
                direct.Foreground = ok ? Amber : Red;
            }
            else
            {
                direct.Text = ok ? "доступен напрямую" : "заблокирован напрямую";
                direct.Foreground = ok ? Green : Red;
            }
        }
    }
}
