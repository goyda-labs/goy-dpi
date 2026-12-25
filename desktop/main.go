package main

import (
	"context"
	"crypto/rand"
	_ "embed"
	"errors"
	"flag"
	"fmt"
	"html/template"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

//go:embed index.html
var page string

var view = template.Must(template.New("index").Parse(page))

type preset struct {
	ID, Name string
	args     []string
}

var presets = []preset{
	{"tpws-split", "zapret1 · tpws · Split 1", []string{"--split-pos=1"}},
	{"tpws-import-d7b50019801f3f80", "zapret1 · tpws · Split 2", []string{"--split-pos=2"}},
	{"tpws-import-a8e155e777ed1280", "zapret1 · tpws · Split SNI", []string{"--split-pos=2,sniext+1"}},
	{"tpws-import-e57f300865df8230", "zapret1 · tpws · Disorder", []string{"--split-pos=1,midsld", "--disorder"}},
	{"tpws-tls", "zapret1 · tpws · TLS", []string{"--tlsrec=sniext+1", "--split-pos=1"}},
	{"tpws-host", "zapret1 · tpws · Host", []string{"--hostcase", "--split-pos=host+1,midsld"}},
	{"split", "ByeDPI · Разделение TLS", []string{"--split", "1+s"}},
	{"oob", "ByeDPI · OOB + TLS", []string{"--oob", "1", "--tlsrec", "1+s"}},
}

type proxy struct {
	router  *routeSession
	gw      *gateway
	mu      sync.Mutex
	binary  string
	address string
	process *exec.Cmd
	done    chan struct{}
	active  string
	lastErr string
}

func (p *proxy) start(strategy preset) error {
	if strings.HasPrefix(strategy.ID, "tpws-") {
		return p.startWith(strategy, enginePath("tpws", program("tpws")))
	}
	binary := p.binary
	if binary == program("ciadpi") {
		binary = enginePath("ciadpi", binary)
	}
	return p.startWith(strategy, binary)
}
func (p *proxy) startWith(strategy preset, binary string) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.process != nil {
		return errors.New("сначала остановите прокси")
	}
	listener, err := net.Listen("tcp4", p.address)
	if err != nil {
		return errors.New("Порт прокси занят")
	}
	keeping := false
	defer func() {
		if !keeping {
			listener.Close()
		}
	}()
	inner, err := freeAddr()
	if err != nil {
		return err
	}
	host, port, _ := net.SplitHostPort(inner)

	base := []string{"--ip", host, "--port", port}
	if strings.HasPrefix(strategy.ID, "tpws-") {

		base = []string{"--socks", "--bind-addr=" + host, "--port=" + port}
	}
	if binary == "" {
		return errors.New("Движок не установлен")
	}
	cmd := exec.Command(binary, append(base, strategy.args...)...)
	cmd.Stdout, cmd.Stderr = os.Stderr, os.Stderr
	if err := cmd.Start(); err != nil {
		return fmt.Errorf("запуск движка: %w", err)
	}
	done := make(chan struct{})
	p.process, p.done, p.active, p.lastErr = cmd, done, strategy.ID, ""
	go func() {
		err := cmd.Wait()
		close(done)
		p.mu.Lock()
		defer p.mu.Unlock()
		if p.process == cmd {
			p.router.stop()
			p.router = nil
			if p.gw != nil {
				p.gw.close()
				p.gw = nil
			}
			p.process = nil
			p.lastErr = fmt.Sprintf("Движок завершился: %v", err)
		}
	}()
	for deadline := time.Now().Add(2 * time.Second); time.Now().Before(deadline); {
		select {
		case <-done:
			p.process = nil
			return errors.New("Движок завершился при запуске. Проверьте вывод в терминале")
		default:
		}
		if socksReady(inner) {
			p.gw = newGateway(listener, inner, getRules())
			keeping = true
			go p.gw.serve()
			return nil
		}
		time.Sleep(45 * time.Millisecond)
	}
	p.stopLocked()
	return errors.New("прокси не открыл SOCKS5-порт")
}

func socksReady(address string) bool {
	conn, err := net.DialTimeout("tcp4", address, 150*time.Millisecond)
	if err != nil {
		return false
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(150 * time.Millisecond))
	if _, err := conn.Write([]byte{5, 1, 0}); err != nil {
		return false
	}
	var reply [2]byte
	_, err = io.ReadFull(conn, reply[:])
	return err == nil && reply == [2]byte{5, 0}
}

func (p *proxy) stopLocked() {
	p.router.stop()
	p.router = nil
	if p.process == nil {
		return
	}
	if p.gw != nil {
		p.gw.close()
		p.gw = nil
	}
	p.process.Process.Signal(syscall.SIGTERM)
	select {
	case <-p.done:
	case <-time.After(time.Second):
		p.process.Process.Kill()
		<-p.done
	}
	p.process = nil
}

func (p *proxy) stop() {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.stopLocked()
}

func (p *proxy) status() (bool, string, string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.process != nil, p.active, p.lastErr
}

type result struct{ Name, Status string }

func diagnostics(ctx context.Context, address string) []result {
	endpoints := []struct{ name, url string }{
		{"YouTube", "https://www.youtube.com/generate_204"},
		{"Discord", "https://discord.com/api/v10/gateway"},
		{"Telegram Web", "https://web.telegram.org/"},
		{"Google Video", "https://redirector.googlevideo.com/generate_204"},
		{"ChatGPT", "https://chatgpt.com/"}, {"Gemini", "https://gemini.google.com/"}, {"Cloudflare", "https://www.cloudflare.com/cdn-cgi/trace"},
	}
	transport := &http.Transport{}
	if address != "" {
		transport.Proxy = http.ProxyURL(&url.URL{Scheme: "socks5h", Host: address})
	}
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport: transport, Timeout: timeout(),
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	results := make([]result, len(endpoints))
	var wg sync.WaitGroup
	for i, target := range endpoints {
		wg.Add(1)
		go func() {
			defer wg.Done()
			start := time.Now()
			req, _ := http.NewRequestWithContext(ctx, http.MethodGet, target.url, nil)
			resp, err := client.Do(req)
			status := "Нет ответа по HTTPS"
			if err == nil {
				defer resp.Body.Close()
				status = fmt.Sprintf("HTTP %d · %d мс", resp.StatusCode, time.Since(start).Milliseconds())
				if target.name == "ChatGPT" || target.name == "Gemini" {
					b, _ := io.ReadAll(io.LimitReader(resp.Body, 32768))
					text := strings.ToLower(string(b))
					if strings.Contains(text, "unsupported_country") || strings.Contains(text, "not available in your country") {
						status = "Ограничение региона"
					} else if resp.Header.Get("cf-mitigated") == "challenge" || strings.Contains(text, "just a moment") || resp.StatusCode == 403 || resp.StatusCode == 429 {
						status = "Проверить в браузере"
					}
				}
				if target.name == "Cloudflare" {
					b, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
					for _, line := range strings.Split(string(b), "\n") {
						if strings.HasPrefix(line, "warp=") {
							status += " · " + line
						}
					}
				}
			}
			results[i] = result{target.name, status}
		}()
	}
	wg.Wait()
	return results
}

func serve(listener net.Listener, p *proxy, watch bool) error {
	token := rand.Text()
	host := listener.Addr().String()
	mux := http.NewServeMux()
	a := &panel{proxy: p}
	a.register(mux, token)
	defer func() {
		a.gate.Lock()
		defer a.gate.Unlock()
		a.stopTelegram()
		a.apps.stop()
		a.stopPacket()
	}()
	var metricsMu sync.Mutex
	metrics := measurements{readSetting("ping"), "—", "—", "—"}
	if metrics.Target == "" {
		metrics.Target = "1.1.1.1"
	}
	render := func(w http.ResponseWriter, message string, results []result, tabs ...string) {
		tab := "home"
		if len(results) > 0 {
			tab = "tests"
		}
		if len(tabs) > 0 {
			tab = tabs[0]
		}
		metricsMu.Lock()
		m := metrics
		if v := readSetting("ping"); v != "" && v != m.Target {
			m = measurements{v, "—", "—", "—"}
		}
		metricsMu.Unlock()
		running, selected, failure := p.status()
		_, coverage, err := saved()
		if message == "" {
			message = failure
		}
		if !running {
			selected = readSetting("preset")
		}
		if selected == "" {
			selected = presets[0].ID
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		if err := view.Execute(w, struct {
			Tab, Hosts                                 string
			Metrics                                    measurements
			Token, Address, Selected, Message, Traffic string
			Running, Active, Saved                     bool
			Coverage                                   string
			Presets                                    []preset
			Results                                    []result
		}{tab, getRules().Include, m, token, p.address, selected, message, tunnelStatus(), running, active(), err == nil, coverage, availablePresets(), results}); err != nil {
			log.Print(err)
		}
	}
	mux.HandleFunc("GET /"+token+"/{$}", func(w http.ResponseWriter, r *http.Request) { render(w, "", nil) })
	mux.HandleFunc("POST /"+token+"/action", func(w http.ResponseWriter, r *http.Request) {
		if !a.gate.TryLock() {
			render(w, "Дождитесь завершения операции", nil)
			return
		}
		defer a.gate.Unlock()
		r.Body = http.MaxBytesReader(w, r.Body, 300000)
		var parseErr error
		if strings.HasPrefix(r.Header.Get("Content-Type"), "multipart/form-data") {
			parseErr = r.ParseMultipartForm(300000)
		} else {
			parseErr = r.ParseForm()
		}
		if parseErr != nil || r.PostForm.Get("token") != token {
			http.Error(w, "Запрос отклонён", http.StatusForbidden)
			return
		}
		if a.packetName() != "" && (r.PostForm.Get("action") == "start" || r.PostForm.Get("action") == "up") {
			render(w, "Сначала отключите nfqws", nil)
			return
		}
		switch r.PostForm.Get("action") {
		case "import", "up", "down", "delete":
			if p.routedTCP() {
				render(w, "Сначала остановите системный TCP", nil)
				return
			}
			if a.tgTunnel.running() {
				render(w, "Сначала остановите реле Telegram", nil)
				return
			}
			if a.apps.running() {
				render(w, "Остановите WARP приложений", nil)
				return
			}
			if !warpMu.TryLock() {
				render(w, "WARP занят", nil)
				return
			}
			defer warpMu.Unlock()
			var err error
			switch r.PostForm.Get("action") {
			case "up":
				err = tunnel(true)
			case "down":
				err = tunnel(false)
			default:
				if active() {
					err = errors.New("Сначала отключите WARP")
				} else if r.PostForm.Get("action") == "delete" {
					err = os.Remove(profilePath())
					os.Remove(setting("reserves"))
					os.Remove(setting("routes"))
					os.Remove(setting("before.json"))
				} else {
					raw := r.PostForm.Get("profile")
					if r.MultipartForm != nil && len(r.MultipartForm.File["config"]) > 0 {
						file, _, readErr := r.FormFile("config")
						if readErr != nil {
							render(w, "Ошибка открытия профиля", nil)
							return
						}
						defer file.Close()
						data, readErr := io.ReadAll(io.LimitReader(file, 65537))
						if readErr != nil {
							render(w, "Ошибка чтения профиля", nil)
							return
						}
						raw = string(data)
					}
					err = saveProfile(raw)
					if err == nil {
						os.Remove(setting("reserves"))
						os.Remove(setting("routes"))
					}
				}
			}
			if err != nil {
				render(w, err.Error(), nil)
				return
			}
			http.Redirect(w, r, "/"+token+"/", http.StatusSeeOther)
		case "lists":
			if running, _, _ := p.status(); running || a.packetName() != "" {
				render(w, "Сначала остановите движок", nil, "lists")
				return
			}
			hosts, err := domains(r.PostForm.Get("hosts"))
			if err == nil {
				rules := getRules()
				rules.Include = hosts
				err = saveRules(rules)
			}
			if err != nil {
				render(w, err.Error(), nil, "lists")
				return
			}
			render(w, "", nil, "lists")
		case "ping":
			m, err := measure(r.Context(), strings.TrimSpace(r.PostForm.Get("target")))
			if err == nil {
				err = writeSetting("ping", m.Target)
			}
			if err != nil {
				render(w, err.Error(), nil, "net")
				return
			}
			metricsMu.Lock()
			metrics = m
			metricsMu.Unlock()
			render(w, "", nil, "net")
		case "system":
			render(w, "", diagnostics(r.Context(), ""))
		case "start":
			for _, strategy := range availablePresets() {
				if strategy.ID == r.PostForm.Get("preset") {
					if err := p.start(strategy); err != nil {
						render(w, err.Error(), nil)
					} else {
						_ = writeSetting("preset", strategy.ID)
						http.Redirect(w, r, "/"+token+"/", http.StatusSeeOther)
					}
					return
				}
			}
			http.Error(w, "Неизвестная стратегия", http.StatusBadRequest)
		case "stop":
			p.stop()
			http.Redirect(w, r, "/"+token+"/", http.StatusSeeOther)
		case "check":
			if running, _, _ := p.status(); running {
				render(w, "", diagnostics(r.Context(), p.address))
			} else {
				render(w, "Сначала запустите прокси", nil)
			}
		default:
			http.Error(w, "Неизвестное действие", http.StatusBadRequest)
		}
	})
	server := &http.Server{ReadHeaderTimeout: 3 * time.Second, Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != host {
			http.Error(w, "Недопустимый адрес", http.StatusForbidden)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; connect-src 'self'; img-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'; form-action 'self'; base-uri 'none'")
		mux.ServeHTTP(w, r)
	})}
	ctx, unsubscribe := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer unsubscribe()
	go a.watch(ctx)
	defer p.stop()
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		<-ctx.Done()
		timeout, cancel := context.WithTimeout(context.Background(), 9*time.Second)
		defer cancel()
		if err := server.Shutdown(timeout); err != nil {
			server.Close()
		}
	}()
	address := "http://" + host + "/" + token + "/"
	fmt.Println(address)
	if watch {
		go func() { io.Copy(io.Discard, os.Stdin); unsubscribe() }()
	}
	if err := server.Serve(listener); !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	<-stopped
	return nil
}

func main() {
	engine := flag.String("engine", "", "путь к исполняемому файлу ByeDPI")
	port := flag.Int("socks-port", 10808, "порт локального прокси")
	watch := flag.Bool("watch", false, "завершать при закрытии окна")
	flag.Parse()
	if *port < 1024 || *port > 65535 {
		log.Fatal("порт должен быть в диапазоне 1024–65535")
	}
	name := *engine
	if name == "" {
		name = "ciadpi"
		if executable, err := os.Executable(); err == nil {
			if adjacent, err := exec.LookPath(filepath.Join(filepath.Dir(executable), name)); err == nil {
				name = adjacent
			}
		}
	}
	binary, err := exec.LookPath(name)
	if err != nil {
		binary = ""
	}
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		log.Fatal(err)
	}
	if err := serve(listener, &proxy{binary: binary, address: "127.0.0.1:" + strconv.Itoa(*port)}, *watch); err != nil {
		log.Fatal(err)
	}
}
