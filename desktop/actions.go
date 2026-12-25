package main

import (
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

//go:embed client.js
var script string

//go:embed assets/icon.png
var icon []byte

type panel struct {
	packet   *packetSession
	notice   string
	tgTunnel browserTunnel
	apps     browserTunnel
	gate     sync.Mutex
	mu       sync.Mutex
	abort    context.CancelFunc
	lines    []string
	proxy    *proxy
	telegram relay
}

func (a *panel) log(s string) { a.mu.Lock(); defer a.mu.Unlock(); a.lines = append(a.lines, s) }
func (a *panel) read() string { a.mu.Lock(); defer a.mu.Unlock(); return strings.Join(a.lines, "\n") }
func (a *panel) busy() bool {
	running, _, _ := a.proxy.status()
	return running || a.packetName() != "" || a.apps.running() || active() || a.telegram.running()
}
func jsonReply(w http.ResponseWriter, data any) {
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(data)
}
func (a *panel) register(mux *http.ServeMux, token string) {
	base := "/" + token + "/"
	mux.HandleFunc("GET "+base+"client.js", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/javascript")
		fmt.Fprint(w, script)
	})
	mux.HandleFunc("GET "+base+"icon.png", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "image/png")
		w.Write(icon)
	})
	mux.HandleFunc("GET "+base+"progress", func(w http.ResponseWriter, r *http.Request) { jsonReply(w, a.read()) })
	mux.HandleFunc("GET "+base+"stats", func(w http.ResponseWriter, r *http.Request) {
		a.proxy.mu.Lock()
		gw := a.proxy.gw
		a.proxy.mu.Unlock()
		stats := "Прокси выключен"
		if gw != nil {
			stats = "↓ " + quantity(gw.rx.Load()) + " · ↑ " + quantity(gw.tx.Load())
		}
		var total uint64
		if gw != nil {
			total = gw.rx.Load() + gw.tx.Load()
		}
		a.mu.Lock()
		notice := a.notice
		a.notice = ""
		a.mu.Unlock()
		var running any
		if a.gate.TryLock() {
			running = map[string]any{"packet": a.packetName(), "tg": a.telegram.running(), "tcp": a.proxy.routedTCP()}
			a.gate.Unlock()
		}
		jsonReply(w, []any{stats, tunnelStatus(), a.apps.status(), total, notice, running})
	})
	mux.HandleFunc("POST "+base+"api", func(w http.ResponseWriter, r *http.Request) {
		r.Body = http.MaxBytesReader(w, r.Body, 32<<20)
		var f map[string]string
		if r.Header.Get("X-GoyDPI") != token || json.NewDecoder(r.Body).Decode(&f) != nil {
			http.Error(w, "Запрос отклонён", 403)
			return
		}
		op := f["op"]
		if op == "cancel" {
			a.mu.Lock()
			if a.abort != nil {
				a.abort()
			}
			a.mu.Unlock()
			jsonReply(w, "")
			return
		}
		if op == "metrics" {
			data, e := a.run(r.Context(), op, f)
			if e != nil {
				http.Error(w, e.Error(), 400)
				return
			}
			jsonReply(w, data)
			return
		}
		if !a.gate.TryLock() {
			http.Error(w, "Дождитесь предыдущей операции", 409)
			return
		}
		defer a.gate.Unlock()
		limit := 5 * time.Minute
		if op == "auto" || op == "pick" {
			limit = 20 * time.Minute
		}
		ctx, cancel := context.WithTimeout(r.Context(), limit)
		a.mu.Lock()
		a.abort = cancel
		a.mu.Unlock()
		defer func() { cancel(); a.mu.Lock(); a.abort = nil; a.mu.Unlock() }()
		data, e := a.run(ctx, op, f)
		if e != nil {
			http.Error(w, e.Error(), 400)
			return
		}
		jsonReply(w, data)
	})
}
func (a *panel) run(ctx context.Context, op string, f map[string]string) (any, error) {
	stopped := errors.New("Сначала остановите активные подключения GoyDPI")
	switch op {
	case "importStrategies":
		if a.busy() {
			return nil, stopped
		}
		if f["reset"] == "true" {
			if e := writeSetting("flow-presets", ""); e != nil {
				return nil, e
			}
			return "Сброшено", writeSetting("tcp-presets", "")
		}
		return importStrategies(f["raw"])
	case "tcpRoute":
		if active() || a.apps.running() || a.packetName() != "" {
			return nil, stopped
		}
		return "Системный TCP включён", a.proxy.routeTCP(ctx)
	case "tcpDirect":
		a.proxy.stopTCP()
		return "Оставлен локальный прокси", nil
	case "packetFetch":
		if a.busy() {
			return nil, stopped
		}
		return fetchPacket(ctx)
	case "packetStart":
		i, e := strconv.Atoi(f["mode"])
		if e != nil {
			return nil, invalid
		}
		return a.startPacket(ctx, i)
	case "packetStop":
		return "nfqws отключён", a.stopPacket()
	case "fetchRouter":
		return fetchRouter(ctx)
	case "state":
		names, _ := packetCatalog()
		_, routerErr := os.Stat(routerBinary())
		autoStart, tray := startupSettings()
		data, _, _ := saved()
		on, _, _ := a.proxy.status()
		return map[string]any{
			"tcpRoute": a.proxy.routedTCP(), "packetReady": packetReady(), "packetModes": names, "packetMode": strconv.Itoa(max(0, savedMode(names))), "packetName": a.packetName(), "startup": autoStart, "tray": tray, "routerReady": routerErr == nil, "appNames": readSetting("app-processes"), "appInverse": readSetting("app-inverse"), "scores": readSetting("scores.json"), "regions": modes.Regions, "running": on, "failover": readSetting("failover"), "serviceDNS": readDNS(),
			"allDNS": catalogDNS(), "installed": managed(), "browsers": browsers(),
			"reserves": readSetting("reserves"), "profile": current(), "profiles": profileNames(),
			"rules": getRules(), "groups": groups(), "dns": dnsNames(), "endpoint": field(data, "Endpoint"),
			"resolvers": field(data, "DNS"), "mtu": field(data, "MTU"), "routes": readSetting("routes"),
			"timeout": int(timeout() / time.Second), "tgWarp": a.tgTunnel.running(), "tg": a.telegram.running(), "os": serviceName(),
			"version": version, "update": readSetting("update"), "interval": readSetting("interval"),
			"choice": readSetting("relay"), "warpActive": active(),
		}, nil
	case "installedApps":
		return processList(), nil
	case "appRouting":
		if a.busy() {
			return nil, stopped
		}
		return a.apps.startRouting(ctx, f["names"], f["inverse"] == "true", authorizeTunnel)
	case "browser":
		if active() || a.tgTunnel.running() {
			return nil, stopped
		}
		return a.apps.launch(ctx, f["browser"])
	case "browserStop":
		a.apps.stop()
		return "WARP приложений отключён", nil
	case "profile":
		if a.busy() {
			return nil, stopped
		}
		if err := switchProfile(f["name"]); err != nil {
			return nil, err
		}
		a.mu.Lock()
		a.lines = nil
		a.mu.Unlock()
		return current(), nil
	case "checkRules":
		return "Формат списков проверен", validateRules(&rules{f["hosts"], f["exclude"], f["ips"], f["block"], false})
	case "rules":
		if on, _, _ := a.proxy.status(); on || a.packetName() != "" {
			return nil, stopped
		}
		return "Правила сохранены", saveRules(rules{f["hosts"], f["exclude"], f["ips"], f["block"], f["widget"] == "true"})
	case "group":
		return group(f["name"])
	case "exportRules":
		b, _ := json.MarshalIndent(getRules(), "", "  ")
		return exportText("rules", string(b))
	case "route":
		text, e := explain(ctx, strings.TrimSpace(f["site"]))
		if e == nil {
			if name := a.packetName(); name != "" {
				text = name + "\n" + strings.TrimPrefix(text, "SOCKS5 · ")
			} else if a.proxy.routedTCP() {
				text = "Системный TCP · " + strings.TrimPrefix(text, "SOCKS5 · ")
			}
		}
		return text, e
	case "health":
		addr := ""
		if f["via"] == "proxy" {
			if ok, _, _ := a.proxy.status(); !ok {
				return nil, errors.New("Запустите прокси")
			}
			addr = a.proxy.address
		}
		return diagnostics(ctx, addr), nil
	case "healthReport":
		return exportText("diagnostics", f["text"])
	case "serviceDNS":
		if f["save"] == "true" && a.busy() {
			return nil, stopped
		}
		return configureDNS(ctx, f)
	case "metrics":
		target := readSetting("ping")
		if target == "" {
			target = "1.1.1.1"
		}
		return measure(ctx, target)
	case "speed":
		n, e := speed(ctx, "")
		if e != nil {
			return nil, errors.New("Контрольная загрузка не прошла")
		}
		return fmt.Sprintf("%.2f Мбит/с", float64(n)/1000), nil
	case "auto", "pick", "warpPick", "dnsPick", "stage":
		return a.configure(ctx, op, f)
	case "report":
		return exportText("auto", a.read())
	case "warpEdit":
		if active() || a.tgTunnel.running() || a.apps.running() {
			return nil, stopped
		}
		raw, _, e := saved()
		if e != nil {
			return nil, invalid
		}
		for _, k := range []string{"DNS", "Endpoint", "MTU"} {
			v := strings.TrimSpace(f[k])
			if strings.ContainsAny(v, "\r\n#") {
				return nil, invalid
			}
			raw = change(raw, k, v)
		}
		routes := f["routes"]
		if routes == "telegram" {
			routes = telegramRoutes
		}
		clean, e := prefixes(routes)
		if e != nil {
			return nil, e
		}
		if e = saveProfile(raw); e != nil {
			return nil, e
		}
		_ = os.Remove(setting("reserves"))
		return "Профиль обновлён", writeSetting("routes", clean)
	case "generate":
		if active() || a.tgTunnel.running() || a.apps.running() {
			return nil, stopped
		}
		if _, e := os.Stat(profilePath()); e == nil {
			return nil, errors.New("Для нового ключа создайте отдельный профиль сети")
		}
		data, e := createWarp(ctx, f)
		if e != nil {
			return nil, e
		}
		return "Профиль создан", saveProfile(data)
	case "replace":
		if a.proxy.routedTCP() {
			return nil, errors.New("Сначала отключите системный TCP")
		}
		return a.replaceStrategy(ctx, f["preset"])
	case "ai":
		if dial := a.existingDial(); dial != nil {
			if _, e := trace(ctx, dial); e != nil {
				return nil, e
			}
			var out string
			for _, host := range []string{"chatgpt.com", "gemini.google.com"} {
				out += host + " · " + httpCheck(ctx, host, host, dial) + "\n"
			}
			return out, nil
		}
		if active() {
			return nil, stopped
		}
		return isolatedServices(ctx)
	case "warpCheck":
		if dial := a.existingDial(); dial != nil {
			if _, e := trace(ctx, dial); e != nil {
				return nil, e
			}
			return "Выход WARP подтверждён", nil
		}
		if active() && readSetting("routes") == "" {
			if _, e := trace(ctx, nil); e != nil {
				return nil, e
			}
			return "Системный выход WARP подтверждён", nil
		}
		if active() {
			return nil, stopped
		}
		d, _, e := saved()
		if e != nil {
			return nil, invalid
		}
		t, e := probeWarp(ctx, d)
		if e != nil {
			return nil, e
		}
		return fmt.Sprintf("WARP · HTTPS %d мс", t.Milliseconds()), nil
	case "restore":
		if a.busy() {
			return nil, stopped
		}
		return "Восстановлено", restore()
	case "tgStart":
		if e := a.startTelegram(ctx, f["choice"], f["tgWarp"] != "false", false); e != nil {
			return nil, e
		}
		return "Реле запущено", writeSetting("relay", f["choice"])
	case "tgStop":
		a.stopTelegram()
		return "Реле остановлено", nil
	case "tgFind":
		return relayCall(ctx, "find", "")
	case "tgRelays":
		return relayCall(ctx, "relays", "")
	case "tgCheck", "tgOpen":
		link := strings.TrimSpace(f["link"])
		if link == "" && a.telegram.running() {
			link = a.telegram.link
		}
		if link == "" {
			return nil, errors.New("Запустите реле или укажите ссылку")
		}
		if op == "tgOpen" {
			return "Ссылка передана Telegram", openTelegram(link)
		}
		return relayCall(ctx, "check", link)
	case "startup":
		return startup(f["enabled"] == "true", f["tray"] == "true")
	case "install":
		if a.busy() {
			return nil, stopped
		}
		return install("")
	case "resetEngine":
		if a.busy() {
			return nil, stopped
		}
		if f["bin"] != "tpws" && f["bin"] != "ciadpi" {
			return nil, invalid
		}
		if err := os.Remove(engineFile(f["bin"])); err != nil && !os.IsNotExist(err) {
			return nil, err
		}
		return "Встроенная версия", nil
	case "release":
		if f["download"] == "true" && a.busy() {
			return nil, stopped
		}
		return release(ctx, f["repo"], f["download"] == "true")
	case "service":
		return systemService(ctx, f["name"], f["verb"])
	case "prefs":
		if f["timeout"] != "2" && f["timeout"] != "3" && f["timeout"] != "5" && f["timeout"] != "7" && f["timeout"] != "10" {
			return nil, invalid
		}
		for _, k := range []string{"timeout", "interval", "update", "failover"} {
			if e := writeSetting(k, f[k]); e != nil {
				return nil, e
			}
		}
		return "Настройки сохранены", nil
	}
	return nil, errors.New("Неизвестная операция")
}

var tracked = []string{"packet-mode", "flow-presets", "tcp-presets", "app-processes", "app-inverse", "scores.json", "rules.json", "service-dns.json", "reserves", "preset", "warp.conf", "routes", "timeout", "ping", "interval", "update"}

func backup() error {
	snap := map[string]string{}
	for _, k := range tracked {
		b, e := os.ReadFile(setting(k))
		if e == nil {
			snap[k] = string(b)
		} else if !os.IsNotExist(e) {
			return e
		}
	}
	b, _ := json.Marshal(snap)
	return writeSetting("before.json", string(b))
}
func restore() error {
	var snap map[string]string
	if json.Unmarshal([]byte(readSetting("before.json")), &snap) != nil || snap == nil {
		return errors.New("Нет резервной копии")
	}
	if raw, ok := snap["warp.conf"]; ok {
		if _, _, e := profile(raw); e != nil {
			return e
		}
	}
	for _, k := range tracked {
		if v, ok := snap[k]; ok {
			if e := writeSetting(k, v); e != nil {
				return e
			}
		} else if e := os.Remove(setting(k)); e != nil && !os.IsNotExist(e) {
			return e
		}
	}
	return nil
}
func (a *panel) configure(ctx context.Context, op string, f map[string]string) (string, error) {
	if op == "stage" && f["step"] == "Telegram" && a.telegram.running() {
		return relayCall(ctx, "check", a.telegram.link)
	}
	if op == "stage" && f["step"] == "Стратегия" {
		if running, _, _ := a.proxy.status(); running {
			return "", errors.New("Остановите прокси для повторного подбора")
		}
	}
	retryTelegram := op == "stage" && f["step"] == "Telegram"
	if a.apps.running() || a.tgTunnel.running() || (!retryTelegram && (a.packetName() != "" || active())) || op != "stage" && a.busy() {
		return "", errors.New("Остановите подключения GoyDPI перед подбором")
	}
	if !retryTelegram {
		if e := backup(); e != nil {
			return "", e
		}
	}
	a.mu.Lock()
	a.lines = []string{time.Now().Format("02.01.2006 15:04") + " · " + current()}
	a.mu.Unlock()
	steps := []string{"Списки", "Стратегия", "WARP", "DNS WARP", "Режим", "Подключение", "Telegram"}
	compare := op == "auto" && f["compare"] == "true"
	connect := f["connect"] == "true"
	launch := f["start"] == "true"
	only := map[string]string{"pick": "Стратегия", "warpPick": "WARP", "dnsPick": "DNS WARP", "stage": f["step"]}[op]
	var warpOK, startedWarp bool
	var winner preset
	var failed int
	for _, stage := range steps {
		if only != "" && stage != only {
			continue
		}
		if ctx.Err() != nil {
			break
		}
		if stage == "Режим" && !compare {
			a.log(stage + " · пропущено")
			continue
		}
		if stage == "Подключение" && !connect {
			a.log(stage + " · пропущено")
			continue
		}
		if only == "" && (stage == "DNS WARP" || stage == "Telegram") && !warpOK {
			a.log(stage + " · пропущено")
			continue
		}
		if stage == "Подключение" && !warpOK && only == "" {
			a.log(stage + " · пропущено")
			continue
		}
		a.log(stage + " · проверка")
		e := func() error {
			switch stage {
			case "Списки":
				r := getRules()
				r.Widget = true
				return saveRules(r)
			case "Стратегия":
				if f["flow"] == "true" {
					msg, e := release(ctx, "Flowseal/zapret-discord-youtube", true)
					if e != nil {
						a.log("Flowseal · " + e.Error() + " · сохранён прежний набор")
					} else {
						a.log("Flowseal · " + msg)
					}
				}
				if f["systemd"] == "true" {
					return compareUnits(ctx, a.log)
				}
				p, e := pickStrategy(ctx, a.proxy.binary, a.log)
				if e != nil {
					return e
				}
				winner = p
				a.log("Выбрано · " + p.Name)
				return writeSetting("preset", p.ID)
			case "WARP":
				d, _, e := saved()
				existing := e == nil
				if e != nil {
					if !os.IsNotExist(e) || f["generate"] != "true" {
						return errors.New("Нужен .conf или разрешение на генерацию")
					}
					d, e = createWarp(ctx, f)
					if e != nil {
						return e
					}
				}
				choice, e := pickWarp(ctx, d, f["ports"], f["mtus"], a.log)
				if existing && errors.Is(e, noWarp) && f["renew"] == "true" && ctx.Err() == nil {
					a.log("Проверка нового профиля Cloudflare")
					d, e = createWarp(ctx, map[string]string{})
					if e == nil {
						choice, e = pickWarp(ctx, d, f["ports"], f["mtus"], a.log)
					}
				}
				if e != nil {
					return e
				}
				if ctx.Err() != nil {
					return ctx.Err()
				}
				old := readSetting("reserves")
				if e = writeSetting("reserves", ""); e != nil {
					return e
				}
				if e = saveProfile(choice.raw); e != nil {
					_ = writeSetting("reserves", old)
					return e
				}
				if e = writeSetting("reserves", choice.reserves); e != nil {
					return e
				}
				warpOK = true
				return nil
			case "DNS WARP":
				d, _, e := saved()
				if e != nil {
					return errors.New("Нет профиля WARP")
				}
				servers := f["servers"]
				if servers == "" {
					servers = "1.1.1.1 8.8.8.8 5.175.161.40"
				}
				ip, e := pickDNS(ctx, d, servers, a.log)
				if e != nil {
					return e
				}
				a.log("DNS · " + ip)
				return saveProfile(change(d, "DNS", ip))
			case "Режим":
				packets := f["packet"] == "true"
				if packets && !packetReady() {
					msg, e := fetchPacket(ctx)
					if e != nil {
						a.log("Движки · " + e.Error())
						packets = false
					} else {
						a.log(msg)
					}
				}
				choice, err := a.compare(ctx, winner, warpOK && connect && readSetting("routes") == "", packets)
				connect = choice == "WARP"
				launch = choice != "" && choice == winner.Name
				return err
			case "Подключение":
				if only != "" {
					raw, _, e := saved()
					if e != nil {
						return e
					}
					if _, e = probeWarp(ctx, raw); e != nil {
						return e
					}
				}
				if err := tunnel(true); err != nil {
					return err
				}
				startedWarp = true
				if readSetting("routes") != "" {
					a.log("Подключены выбранные маршруты")
					return nil
				}
				verifyCtx, cancel := context.WithTimeout(ctx, 14*time.Second)
				defer cancel()
				if _, err := trace(verifyCtx, nil); err != nil {
					if stop := tunnel(false); stop != nil {
						return errors.New("Отключите WARP вручную")
					}
					startedWarp = false
					return fmt.Errorf("%w · маршруты восстановлены", err)
				}
				a.log("Системный выход WARP подтверждён")
				return nil
			case "Telegram":
				if ctx.Err() != nil {
					return ctx.Err()
				}

				if e := a.startTelegram(ctx, f["choice"], true, true); e != nil {
					return e
				}
				a.log("Telegram · через WARP")
				v, e := relayCall(ctx, "check", a.telegram.link)
				if e != nil {
					a.stopTelegram()
					return e
				}
				a.log(v)
				return nil
			}
			return nil
		}()
		if e != nil {
			failed++
			a.log(stage + " · " + e.Error())
		} else {
			a.log(stage + " · готово")
		}
	}
	localStarted := false
	if ctx.Err() == nil && winner.ID != "" && launch {
		if e := a.proxy.start(winner); e != nil {
			a.log(e.Error())
			failed++
		} else {
			localStarted = true
		}
		if localStarted && f["tcpRoute"] == "true" && !active() {
			e := func() error {
				if _, e := os.Stat(routerBinary()); os.IsNotExist(e) {
					if _, e = fetchRouter(ctx); e != nil {
						return e
					}
				}
				return a.proxy.routeTCP(ctx)
			}()
			if e != nil {
				a.log("Только локальный прокси · " + e.Error())
				failed++
			} else {
				a.log("Системный TCP включён")
			}
		}
	}
	if ctx.Err() != nil {
		if localStarted {
			a.proxy.stop()
		}
		if op == "stage" && only == "Telegram" {
			a.stopTelegram()
			a.log("Telegram · остановлено")
			return a.read(), nil
		}
		if only == "" || only == "Telegram" {
			a.stopTelegram()
		}
		if a.packet != nil && compare {
			_ = a.stopPacket()
		}
		if startedWarp && active() {
			if err := tunnel(false); err != nil {
				a.log("Остановлено · перед восстановлением отключите WARP")
				return a.read(), nil
			}
		}
		if e := restore(); e != nil {
			a.log("Ошибка восстановления · " + e.Error())
		} else {
			a.log("Остановлено · параметры восстановлены")
		}
		return a.read(), nil
	}
	a.log(fmt.Sprintf("Завершено · ошибок %d", failed))
	return a.read(), nil
}
