package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"golang.org/x/net/dns/dnsmessage"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"time"
)

type serviceDNS struct{ Default, ChatGPT, Gemini string }

func readDNS() serviceDNS {
	var v serviceDNS
	json.Unmarshal([]byte(readSetting("service-dns.json")), &v)
	return v
}
func (s serviceDNS) forHost(host string) string {
	if s.ChatGPT != "" && hits(host, "chatgpt.com openai.com oaistatic.com oaiusercontent.com") {
		return s.ChatGPT
	}
	if s.Gemini != "" && hits(host, "gemini.google.com generativelanguage.googleapis.com aistudio.google.com") {
		return s.Gemini
	}
	return s.Default
}
func catalogDNS() map[string]string {
	out := dnsNames()
	counts := map[string]int{}
	for _, line := range strings.Split(dnsCatalog, "\n") {
		v := strings.Split(line, "\t")
		if len(v) < 2 || !strings.HasPrefix(v[1], "https://") || out[v[1]] != "" {
			continue
		}
		counts[v[0]]++
		out[v[1]] = fmt.Sprintf("%s DoH № %d", v[0], counts[v[0]])
	}
	return out
}
func resolve(ctx context.Context, server, host string, dial dialFunc) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, timeout())
	defer cancel()
	errDNS := errors.New("Нет ответа DNS")
	if !strings.HasPrefix(server, "https://") {
		r := net.Resolver{PreferGo: true, Dial: func(c context.Context, network, addr string) (net.Conn, error) {
			return dial(c, network, net.JoinHostPort(server, "53"))
		}}
		ips, e := r.LookupIP(ctx, "ip4", strings.TrimSuffix(host, ".")+".")
		if e == nil {
			for _, ip := range ips {
				if ip.IsGlobalUnicast() && !ip.IsPrivate() {
					return ip.String(), nil
				}
			}
		}
		return "", errDNS
	}
	name, e := dnsmessage.NewName(strings.TrimSuffix(host, ".") + ".")
	if e != nil {
		return "", errDNS
	}
	msg := dnsmessage.Message{Header: dnsmessage.Header{RecursionDesired: true}, Questions: []dnsmessage.Question{{Name: name, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET}}}
	b, e := msg.Pack()
	if e != nil {
		return "", e
	}
	req, e := http.NewRequestWithContext(ctx, "POST", server, bytes.NewReader(b))
	if e != nil {
		return "", e
	}
	req.Header.Set("Accept", "application/dns-message")
	req.Header.Set("Content-Type", "application/dns-message")
	t := &http.Transport{DialContext: dial, DisableKeepAlives: true}
	c := http.Client{Transport: t, Timeout: timeout(), CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	res, e := c.Do(req)
	if e != nil {
		return "", errDNS
	}
	defer res.Body.Close()
	b, e = io.ReadAll(io.LimitReader(res.Body, 65536))
	var response dnsmessage.Message
	if e != nil || res.StatusCode != 200 || response.Unpack(b) != nil || !response.Response || response.RCode != dnsmessage.RCodeSuccess || len(response.Questions) != 1 || response.Questions[0] != msg.Questions[0] {
		return "", errDNS
	}
	for _, ans := range response.Answers {
		if a, ok := ans.Body.(*dnsmessage.AResource); ok {
			addr := netip.AddrFrom4(a.A)
			if addr.IsGlobalUnicast() && !addr.IsPrivate() {
				return addr.String(), nil
			}
		}
	}
	return "", errDNS
}
func configureDNS(ctx context.Context, f map[string]string) (string, error) {
	cfg := serviceDNS{f["default"], f["chat"], f["gemini"]}
	known := catalogDNS()
	for _, s := range []string{cfg.Default, cfg.ChatGPT, cfg.Gemini} {
		if s != "" && known[s] == "" {
			return "", errors.New("Выберите DNS из каталога")
		}
	}
	if f["save"] == "true" {
		b, _ := json.Marshal(cfg)
		return "DNS сохранены", writeSetting("service-dns.json", string(b))
	}
	d := (&net.Dialer{}).DialContext
	var lines []string
	for _, host := range []string{"google.com", "chatgpt.com", "gemini.google.com"} {
		server := cfg.forHost(host)
		if server == "" {
			continue
		}
		t := time.Now()
		ip, e := resolve(ctx, server, host, d)
		if e != nil {
			lines = append(lines, host+" · нет DNS")
			continue
		}
		lines = append(lines, fmt.Sprintf("%s · %s · %d мс · %s", host, ip, time.Since(t).Milliseconds(), httpCheck(ctx, host, ip, d)))
	}
	if len(lines) == 0 {
		return "", errors.New("Сначала выберите сервер")
	}
	return strings.Join(lines, "\n"), nil
}
