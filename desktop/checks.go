package main

import (
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

//go:embed assets/dns-catalog.tsv
var dnsCatalog string

func dnsNames() map[string]string {
	out := map[string]string{"1.1.1.1": "Cloudflare", "8.8.8.8": "Google", "5.175.161.40": "GeoHide"}
	counts := map[string]int{}
	for _, line := range strings.Split(dnsCatalog, "\n") {
		v := strings.Split(line, "\t")
		if len(v) < 2 {
			continue
		}
		a, e := netip.ParseAddr(v[1])
		if e != nil || !a.Is4() || out[v[1]] != "" {
			continue
		}
		counts[v[0]]++
		out[v[1]] = fmt.Sprintf("%s № %d", v[0], counts[v[0]])
	}
	return out
}
func timeout() time.Duration {
	n, _ := strconv.Atoi(readSetting("timeout"))
	if n < 2 || n > 10 {
		n = 5
	}
	return time.Duration(n) * time.Second
}
func speed(ctx context.Context, proxyAddr string) (int64, error) {
	return downloadProbe(ctx, proxyAddr, false)
}
func downloadProbe(ctx context.Context, proxyAddr string, thumbnail bool) (int64, error) {
	t := &http.Transport{DisableCompression: true}
	if proxyAddr != "" {
		t.Proxy = http.ProxyURL(&url.URL{Scheme: "socks5h", Host: proxyAddr})
	}
	defer t.CloseIdleConnections()
	c := &http.Client{Transport: t, Timeout: timeout() + 3*time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	target := "https://speed.cloudflare.com/__down?bytes=1000000"
	if thumbnail {
		target = "https://i.ytimg.com/vi/aqz-KE-bpKQ/maxresdefault.jpg"
	}
	req, _ := http.NewRequestWithContext(ctx, "GET", target, nil)
	if thumbnail {
		req.Header.Set("Range", "bytes=0-65535")
	}
	start := time.Now()
	res, e := c.Do(req)
	if e != nil {
		return 0, e
	}
	defer res.Body.Close()
	if thumbnail {
		b, e := io.ReadAll(io.LimitReader(res.Body, 65536))
		if e != nil || res.StatusCode != 200 && res.StatusCode != 206 || len(b) != 65536 || b[0] != 255 || b[1] != 216 {
			return 0, errors.New("Превью недоступно")
		}
		return int64(float64(len(b)*8) / time.Since(start).Seconds() / 1000), nil
	}
	n, e := io.Copy(io.Discard, io.LimitReader(res.Body, 1000001))
	if e != nil || res.StatusCode != 200 || n != 1000000 {
		return 0, errors.New("Не получен контрольный файл")
	}
	return int64(float64(n*8) / time.Since(start).Seconds() / 1000), nil
}
func httpCheck(ctx context.Context, host, ip string, dial dialFunc) string {
	t := &http.Transport{DisableKeepAlives: true, DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
		return dial(ctx, "tcp", net.JoinHostPort(ip, "443"))
	}}
	c := http.Client{Transport: t, Timeout: timeout(), CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	req, _ := http.NewRequestWithContext(ctx, "GET", "https://"+host+"/", nil)
	r, e := c.Do(req)
	if e != nil {
		return "нет HTTPS"
	}
	defer r.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(r.Body, 32768))
	text := strings.ToLower(string(b))
	if strings.Contains(text, "unsupported_country") || strings.Contains(text, "not available in your country") {
		return "регион"
	}
	if r.Header.Get("cf-mitigated") == "challenge" || strings.Contains(text, "just a moment") || r.StatusCode == 403 || r.StatusCode == 429 {
		return "проверить в браузере"
	}
	if r.StatusCode >= 200 && r.StatusCode < 400 {
		return "HTTPS " + strconv.Itoa(r.StatusCode)
	}
	return fmt.Sprint("HTTP ", r.StatusCode)
}
func pickDNS(ctx context.Context, raw, servers string, log logLine) (string, error) {
	var addrs []string
	seen := map[string]bool{}
	for _, ip := range strings.Fields(strings.ReplaceAll(servers, ",", " ")) {
		a, e := netip.ParseAddr(ip)
		if e != nil || !a.Is4() || !a.IsGlobalUnicast() {
			return "", errors.New("Укажите IPv4 DNS")
		}
		if !seen[ip] {
			addrs = append(addrs, ip)
			seen[ip] = true
		}
	}
	if len(addrs) == 0 || len(addrs) > 12 {
		return "", errors.New("Выберите от 1 до 12 серверов")
	}
	n, closeNet, e := isolated(ctx, raw)
	if e != nil {
		return "", e
	}
	defer closeNet()
	if _, e := trace(ctx, n.DialContext); e != nil {
		return "", e
	}
	type score struct {
		ip      string
		points  int
		elapsed time.Duration
	}
	results := make(chan score, len(addrs))
	var wg sync.WaitGroup
	for _, ip := range addrs {
		wg.Add(1)
		go func() {
			defer wg.Done()
			var timings []time.Duration
			base, verified := false, false
			pts := 0
			var desc []string
			for _, host := range []string{"google.com", "chatgpt.com", "gemini.google.com"} {
				c, cancel := context.WithTimeout(ctx, timeout())
				start := time.Now()
				found, err := resolve(c, ip, host, n.DialContext)
				timings = append(timings, time.Since(start))
				label := "нет DNS"
				if err == nil {
					label = "DNS OK"
					if host != "google.com" {
						label = httpCheck(c, host, found, n.DialContext)
					}
					if strings.HasPrefix(label, "HTTPS") {
						verified = true
						pts += 5
					} else if label == "DNS OK" {
						base = true
						pts++
					} else if label == "проверить в браузере" {
						pts += 2
					}
				}
				cancel()
				desc = append(desc, host+" "+label)
			}
			sort.Slice(timings, func(i, j int) bool { return timings[i] < timings[j] })
			median := timings[len(timings)/2]
			log(fmt.Sprintf("%s · %d мс · %s", ip, median.Milliseconds(), strings.Join(desc, " · ")))
			if base && verified {
				results <- score{ip, pts, median}
			}
		}()
	}
	wg.Wait()
	close(results)
	best := score{}
	for v := range results {
		if v.points > best.points || v.points == best.points && v.elapsed < best.elapsed {
			best = v
		}
	}
	if ctx.Err() != nil {
		return "", ctx.Err()
	}
	if best.points < 5 {
		return "", errors.New("Нет DNS с подтверждённым HTTPS")
	}
	return best.ip, nil
}
func pickStrategy(ctx context.Context, binary string, log logLine) (preset, error) {
	direct := diagnostics(ctx, "")
	passed := 0
	for _, v := range direct {
		if strings.HasPrefix(v.Status, "HTTP 2") {
			passed++
		}
	}
	log(fmt.Sprintf("Без локального движка · %d/%d", passed, len(direct)))
	type ranked struct {
		thumb   bool
		p       preset
		count   int
		rate    int64
		elapsed time.Duration
	}
	var ranks []ranked
	scores := map[string]string{}
	defer func() {
		if ctx.Err() == nil {
			if data, err := json.Marshal(scores); err == nil {
				if err = writeSetting("scores.json", string(data)); err != nil {
					log("Не удалось сохранить замеры")
				}
			}
		}
	}()
	probe := func(p preset, final bool) ranked {
		r := ranked{p: p}
		scores[p.ID] = "Ошибка запуска"
		addr, e := freeAddr()
		if e != nil {
			return r
		}
		test := &proxy{binary: binary, address: addr}
		if e = test.start(p); e != nil {
			log(p.Name + " · " + e.Error())
			return r
		}
		defer test.stop()
		start := time.Now()
		rows := diagnostics(ctx, addr)
		r.elapsed = time.Since(start)
		for _, v := range rows {
			if strings.HasPrefix(v.Status, "HTTP 2") {
				r.count++
			}
		}
		log(fmt.Sprintf("%s · %d/%d · %d мс", p.Name, r.count, len(rows), r.elapsed.Milliseconds()))
		scores[p.ID] = fmt.Sprintf("%d/%d сервисов · %d мс", r.count, len(rows), r.elapsed.Milliseconds())
		if final && r.count > 0 {
			if _, err := downloadProbe(ctx, addr, true); err == nil {
				log(p.Name + " · YouTube 64/64 КиБ")
				r.thumb = true
				scores[p.ID] += " · YouTube ✓"
			} else {
				log(p.Name + " · превью недоступно")
			}
			r.rate, e = speed(ctx, addr)
			if e == nil {
				scores[p.ID] += fmt.Sprintf(" · %.1f Мбит/с", float64(r.rate)/1000)
				log(fmt.Sprintf("%s · %.1f Мбит/с", p.Name, float64(r.rate)/1000))
			} else {
				log(p.Name + " · загрузка не подтверждена")
			}
		}
		return r
	}
	order := func() {
		sort.SliceStable(ranks, func(i, j int) bool {
			a, b := ranks[i], ranks[j]
			if a.count != b.count {
				return a.count > b.count
			}
			if a.thumb != b.thumb {
				return a.thumb
			}
			if a.rate != b.rate {
				return a.rate > b.rate
			}
			return a.elapsed < b.elapsed
		})
	}
	for _, p := range availablePresets() {
		if ctx.Err() != nil {
			return preset{}, ctx.Err()
		}
		if r := probe(p, false); r.count > 0 {
			ranks = append(ranks, r)
		}
	}
	order()
	if len(ranks) > 2 {
		ranks = ranks[:2]
	}
	for i := range ranks {
		if ctx.Err() != nil {
			return preset{}, ctx.Err()
		}
		ranks[i] = probe(ranks[i].p, true)
	}
	order()
	if len(ranks) == 0 || ranks[0].count == 0 {
		return preset{}, errors.New("Нет ответов сервисов")
	}
	if ctx.Err() != nil {
		return preset{}, ctx.Err()
	}
	return ranks[0].p, nil
}
func explain(ctx context.Context, host string) (string, error) {
	if strings.Contains(host, "://") {
		u, e := url.Parse(host)
		if e != nil {
			return "", e
		}
		host = u.Hostname()
	}
	if !hostname.MatchString(host) && net.ParseIP(host) == nil {
		return "", errors.New("Укажите сайт или IP")
	}
	ips, e := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
	if e != nil || len(ips) == 0 {
		return "", errors.New("Нет адреса")
	}
	r := getRules()
	var out []string
	for _, ip := range ips {
		if len(out) == 4 {
			break
		}
		via := "неизвестно"
		c, e := net.DialUDP("udp", nil, &net.UDPAddr{IP: ip.AsSlice(), Port: 443})
		if e == nil {
			local := c.LocalAddr().(*net.UDPAddr).IP
			c.Close()
			ifs, _ := net.Interfaces()
			for _, i := range ifs {
				as, _ := i.Addrs()
				for _, a := range as {
					addr, _, _ := net.ParseCIDR(a.String())
					if local.Equal(addr) {
						via = i.Name
					}
				}
			}
		}
		out = append(out, ip.String()+" → "+via+" · по IP: "+r.decision(ip.String()))
	}
	return "SOCKS5 · " + r.decision(host) + "\nСистемный маршрут\n" + strings.Join(out, "\n"), nil
}
func exportText(kind, text string) (string, error) {
	if strings.TrimSpace(text) == "" {
		return "", errors.New("Нет готового отчёта")
	}
	home, e := os.UserHomeDir()
	if e != nil {
		return "", e
	}
	dir := filepath.Join(home, "Downloads")
	if e = os.MkdirAll(dir, 0700); e != nil {
		return "", e
	}
	ext := ".txt"
	if kind == "rules" {
		ext = ".json"
	}
	f, e := os.CreateTemp(dir, "GoyDPI-"+kind+"-"+time.Now().Format("20060102-150405")+"-*"+ext)
	if e != nil {
		return "", e
	}
	_, e = f.WriteString(text + "\n")
	end := f.Close()
	if e != nil {
		return "", e
	}
	return f.Name(), end
}
func serviceName() string {
	if runtime.GOOS == "linux" {
		return "Linux"
	}
	return "macOS"
}

func automaticDNS(raw string) string {
	var out []string
	seen := map[string]bool{}
	for _, ip := range strings.Fields(strings.ReplaceAll(field(raw, "DNS"), ",", " ") + " 5.175.161.40 1.1.1.1 8.8.8.8 9.9.9.9 77.88.8.8 94.140.14.14 1.0.0.1 8.8.4.4 149.112.112.112 77.88.8.1 94.140.15.15 208.67.222.222") {
		a, e := netip.ParseAddr(ip)
		if e == nil && a.Is4() && a.IsGlobalUnicast() && !seen[ip] {
			seen[ip] = true
			out = append(out, ip)
		}
		if len(out) == 12 {
			break
		}
	}
	return strings.Join(out, " ")
}
