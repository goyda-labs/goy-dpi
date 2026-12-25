package main

import (
	"context"
	"crypto/ecdh"
	"crypto/rand"
	_ "embed"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"github.com/amnezia-vpn/amneziawg-go/conn"
	"github.com/amnezia-vpn/amneziawg-go/device"
	"github.com/amnezia-vpn/amneziawg-go/tun/netstack"
	"io"
	"net"
	"net/http"
	"net/netip"
	"sort"
	"strconv"
	"strings"
	"time"
)

const telegramRoutes = "91.108.56.0/22, 91.108.4.0/22, 91.108.8.0/22, 91.108.16.0/22, 91.108.12.0/22, 149.154.160.0/20, 91.105.192.0/23, 91.108.20.0/22, 185.76.151.0/24"

func field(raw, k string) string {
	for _, l := range strings.Split(raw, "\n") {
		if strings.HasPrefix(l, k+" = ") {
			return strings.TrimPrefix(l, k+" = ")
		}
	}
	return ""
}
func change(raw, k, v string) string {
	old := field(raw, k)
	if old != "" {
		raw = strings.Replace(raw, k+" = "+old+"\n", "", 1)
	}
	if v == "" {
		return raw
	}
	line := k + " = " + v + "\n"
	if k == "Endpoint" || k == "AllowedIPs" {
		return raw + line
	}
	return strings.Replace(raw, "[Peer]", line+"[Peer]", 1)
}
func routed(data, routes string) (string, error) {
	if routes == "" {
		return data, nil
	}
	r, e := prefixes(routes)
	if e != nil {
		return "", e
	}
	if r == "" {
		return "", invalid
	}
	return change(data, "AllowedIPs", strings.ReplaceAll(r, "\n", ", ")), nil
}
func warpFormat(priv, pub, addr, endpoint string) (string, error) {
	ip, e := netip.ParseAddr(addr)
	if e != nil || !ip.Is4() || strings.ContainsAny(priv+pub+endpoint, "\r\n#") {
		return "", invalid
	}
	raw := "[Interface]\nPrivateKey = " + priv + "\nAddress = " + addr + "/32\nMTU = 1280\nJc = 4\nJmin = 40\nJmax = 70\nS1 = 0\nS2 = 0\nH1 = 1\nH2 = 2\nH3 = 3\nH4 = 4\n[Peer]\nPublicKey = " + pub + "\nEndpoint = " + endpoint + "\nPersistentKeepalive = 25\n"
	data, _, e := profile(raw)
	return data, e
}
func generate(ctx context.Context, external bool) (string, error) {
	c := &http.Client{Timeout: 7 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	fetch := func(req *http.Request, dst any) bool {
		res, e := c.Do(req)
		if e != nil {
			return false
		}
		defer res.Body.Close()
		b, e := io.ReadAll(io.LimitReader(res.Body, 65537))
		return e == nil && len(b) <= 65536 && res.StatusCode == 200 && json.Unmarshal(b, dst) == nil
	}
	if external {
		for _, host := range []string{"warp-workers", "warp-sub", "warp-vercel-chi", "warp-vercel-murex", "warp-netlify"} {
			req, _ := http.NewRequestWithContext(ctx, "GET", "https://"+host+".warp-api.cfd/", nil)
			req.Header.Set("X-Client", "WARP")
			var body map[string]any
			if fetch(req, &body) {
				data, e := warpFormat(fmt.Sprint(body["privKey"]), fmt.Sprint(body["peer_pub"]), fmt.Sprint(body["client_ipv4"]), "engage.cloudflareclient.com:2408")
				if e == nil {
					return data, nil
				}
			}
		}
	} else {
		k, e := ecdh.X25519().GenerateKey(rand.Reader)
		if e != nil {
			return "", e
		}
		enc := base64.StdEncoding.EncodeToString
		payload, _ := json.Marshal(map[string]any{"key": enc(k.PublicKey().Bytes()), "install_id": "", "warp_enabled": true, "tos": time.Now().UTC().Format("2006-01-02T15:04:05.000+00:00"), "type": "Linux", "locale": "en_US"})
		req, _ := http.NewRequestWithContext(ctx, "POST", "https://api.cloudflareclient.com/v0a737/reg", strings.NewReader(string(payload)))
		req.Header.Set("Content-Type", "application/json")
		var body struct {
			Config struct {
				Interface struct{ Addresses map[string]string }
				Peers     []struct {
					Public_key string
					Endpoint   struct{ Host string }
				}
			}
		}
		if fetch(req, &body) && len(body.Config.Peers) == 1 {
			p := body.Config.Peers[0]
			return warpFormat(enc(k.Bytes()), p.Public_key, body.Config.Interface.Addresses["v4"], p.Endpoint.Host)
		}
	}
	return "", errors.New("Регистрация WARP не удалась")
}
func isolated(ctx context.Context, raw string) (*netstack.Net, func(), error) {
	raw, _, err := profile(raw)
	if err != nil {
		return nil, nil, err
	}
	host, port, _ := net.SplitHostPort(field(raw, "Endpoint"))
	ips, err := net.DefaultResolver.LookupNetIP(ctx, "ip4", host)
	if err != nil || len(ips) == 0 {
		return nil, nil, errors.New("Нет IPv4 для Endpoint")
	}
	var addrs, dns []netip.Addr
	for _, s := range strings.Split(field(raw, "Address"), ",") {
		a, _ := netip.ParsePrefix(strings.TrimSpace(s))
		addrs = append(addrs, a.Addr())
	}
	for _, s := range strings.Split(field(raw, "DNS"), ",") {
		if a, e := netip.ParseAddr(strings.TrimSpace(s)); e == nil {
			dns = append(dns, a)
		}
	}
	if len(dns) == 0 {
		dns = []netip.Addr{netip.MustParseAddr("1.1.1.1")}
	}
	mtu, _ := strconv.Atoi(field(raw, "MTU"))
	if mtu == 0 {
		mtu = 1280
	}
	if mtu > 1500 || mtu < 1280 {
		return nil, nil, errors.New("Для проверки укажите MTU 1280–1500")
	}
	var u strings.Builder
	for k, name := range extensions {
		if v := field(raw, k); v != "" {
			fmt.Fprintf(&u, "%s=%s\n", name, v)
		}
	}
	if k := field(raw, "HeaderProtectionKey"); k != "" {
		key, _ := base64.StdEncoding.DecodeString(k)
		fmt.Fprintf(&u, "header_protection_key=%x\n", key)
	}
	for _, key := range []string{"PrivateKey", "Jc", "Jmin", "Jmax", "S1", "S2", "S3", "S4", "H1", "H2", "H3", "H4", "I1", "I2", "I3", "I4", "I5", "PublicKey", "PresharedKey"} {
		v := field(raw, key)
		if v == "" {
			continue
		}
		if strings.HasSuffix(key, "Key") {
			b, _ := base64.StdEncoding.DecodeString(v)
			fmt.Fprintf(&u, "%s_key=%x\n", strings.ToLower(strings.TrimSuffix(key, "Key")), b)
		} else {
			fmt.Fprintf(&u, "%s=%s\n", strings.ToLower(key), v)
		}
	}
	if v := field(raw, "PersistentKeepalive"); v != "" {
		fmt.Fprintf(&u, "persistent_keepalive_interval=%s\n", v)
	}
	fmt.Fprintf(&u, "endpoint=%s\nallowed_ip=0.0.0.0/0\n", net.JoinHostPort(ips[0].Unmap().String(), port))
	if strings.Contains(field(raw, "AllowedIPs"), "::/0") {
		u.WriteString("allowed_ip=::/0\n")
	}
	tun, n, e := netstack.CreateNetTUN(addrs, dns, mtu)
	if e != nil {
		return nil, nil, e
	}
	dev := device.NewDevice(tun, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	if e = dev.IpcSet(u.String()); e != nil || dev.Up() != nil {
		dev.Close()
		return nil, nil, errors.New("AmneziaWG отклонил параметры")
	}
	return n, dev.Close, nil
}

type dialFunc func(context.Context, string, string) (net.Conn, error)

func trace(ctx context.Context, d dialFunc) (time.Duration, error) {
	t := &http.Transport{DialContext: d, DisableKeepAlives: true}
	defer t.CloseIdleConnections()
	c := &http.Client{Transport: t, Timeout: 6 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	start := time.Now()
	ctx, cancel := context.WithTimeout(ctx, 6*time.Second)
	defer cancel()
	failure := errors.New("Нет ответа HTTPS от Cloudflare")
	for _, host := range []string{"1.1.1.1", "1.0.0.1", "www.cloudflare.com"} {
		if ctx.Err() != nil {
			break
		}
		attempt, stop := context.WithTimeout(ctx, 2*time.Second)
		req, _ := http.NewRequestWithContext(attempt, "GET", "https://"+host+"/cdn-cgi/trace", nil)
		res, e := c.Do(req)
		if e != nil {
			stop()
			continue
		}
		b, e := io.ReadAll(io.LimitReader(res.Body, 4096))
		res.Body.Close()
		stop()
		if e != nil || res.StatusCode != 200 {
			continue
		}
		failure = errors.New("Выход WARP не подтверждён")
		for _, line := range strings.Fields(string(b)) {
			if line == "warp=on" || line == "warp=plus" {
				return time.Since(start), nil
			}
			if line == "warp=off" {
				return 0, failure
			}
		}
	}
	return 0, failure
}
func probeWarp(ctx context.Context, raw string) (time.Duration, error) {
	ctx, cancel := context.WithTimeout(ctx, 7*time.Second)
	defer cancel()
	n, close, e := isolated(ctx, raw)
	if e != nil {
		return 0, e
	}
	defer close()
	return trace(ctx, n.DialContext)
}
func variants(raw, ports, mtus string) ([]string, error) {
	host, p, _ := net.SplitHostPort(field(raw, "Endpoint"))
	mtu := field(raw, "MTU")
	if mtu == "" {
		mtu = "1280"
	}
	var out []string
	seen := map[string]bool{}
	fields := func(v string) []string { return strings.Fields(strings.ReplaceAll(v, ",", " ")) }
	for _, a := range fields(p + " " + ports) {
		for _, b := range fields(mtu + " " + mtus) {
			port, e := strconv.ParseUint(a, 10, 16)
			m, er := strconv.Atoi(b)
			if e != nil || port == 0 || er != nil || m < 1280 || m > 1500 {
				return nil, invalid
			}
			id := fmt.Sprintf("%d-%d", port, m)
			if seen[id] {
				continue
			}
			seen[id] = true
			out = append(out, change(change(raw, "Endpoint", net.JoinHostPort(host, a)), "MTU", b))
			if len(out) > 16 {
				return nil, errors.New("Максимум 16 сочетаний")
			}
		}
	}
	return out, nil
}

type logLine func(string)

func pickWarp(ctx context.Context, data, ports, mtus string, log logLine) (string, error) {
	opts, e := variants(data, ports, mtus)
	if e != nil {
		return "", e
	}
	type candidate struct {
		raw string
		ms  time.Duration
	}
	var ok []candidate
	for _, v := range opts {
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		t, e := probeWarp(ctx, v)
		desc := field(v, "Endpoint") + " · MTU " + field(v, "MTU")
		if e != nil {
			log(desc + " · " + e.Error())
			continue
		}
		log(fmt.Sprintf("%s · %d мс", desc, t.Milliseconds()))
		ok = append(ok, candidate{v, t})
	}
	sort.SliceStable(ok, func(i, j int) bool { return ok[i].ms < ok[j].ms })
	if len(ok) == 0 {
		return "", errors.New("Нет подтверждённых выходов WARP")
	}
	for _, v := range ok {
		if _, e := probeWarp(ctx, v.raw); e == nil {
			primary := field(v.raw, "Endpoint")
			var reserves []string
			for _, alt := range ok {
				ep := field(alt.raw, "Endpoint")
				if ep == primary || field(alt.raw, "MTU") != field(v.raw, "MTU") {
					continue
				}
				if _, err := probeWarp(ctx, alt.raw); err == nil {
					reserves = append(reserves, ep)
				}
				if len(reserves) == 2 {
					break
				}
			}
			if ctx.Err() != nil {
				return "", ctx.Err()
			}
			if err := writeSetting("reserves", strings.Join(reserves, " ")); err != nil {
				return "", err
			}
			log(fmt.Sprintf("Резервных адресов · %d", len(reserves)))
			return v.raw, nil
		}
	}
	return "", errors.New("Повторная проверка не прошла")
}
