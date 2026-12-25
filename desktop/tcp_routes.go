package main

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"os"
	"strings"
	"time"
)

// Sniff HTTP Host and TLS SNI before forwarding the original destination IP
// to the selected engine. Leave unrecognised processes outside the tunnel
// to prevent a proxy loop when process lookup is unavailable.
func tcpConfig(port int, r rules) ([]byte, error) {
	type obj = map[string]any
	routes := []obj{
		{"ip_is_private": true, "action": "route", "outbound": "direct"},
		{"process_name": []string{"goydpi", "goydpi-core", "sing-box", "tpws", "ciadpi"}, "action": "route", "outbound": "direct"},
		{"network": "tcp", "port": []int{80, 443}, "action": "sniff", "sniffer": []string{"http", "tls"}, "timeout": "500ms"},
	}
	if hosts := strings.Fields(r.Block); len(hosts) > 0 {
		routes = append(routes, obj{"domain_suffix": hosts, "action": "reject"})
	}
	if hosts := strings.Fields(r.Exclude); len(hosts) > 0 {
		routes = append(routes, obj{"domain_suffix": hosts, "action": "route", "outbound": "direct"})
	}
	if ips := strings.Fields(r.IPs); len(ips) > 0 {
		routes = append(routes, obj{"ip_cidr": ips, "action": "route", "outbound": "direct"})
	}
	target := obj{"network": "tcp", "port": []int{80, 443}, "process_path_regex": []string{".+"}, "action": "route", "outbound": "strategy"}
	if hosts := strings.Fields(r.effective()); len(hosts) > 0 {
		target["domain_suffix"] = hosts
	}
	routes = append(routes, target)
	return json.Marshal(obj{
		"inbounds":  []obj{{"type": "tun", "address": []string{"172.30.251.1/30", "fdfe:1234:abcd::1/126"}, "mtu": 1280, "auto_route": true, "stack": "system"}},
		"outbounds": []obj{{"type": "direct", "tag": "direct"}, {"type": "socks", "tag": "strategy", "server": "127.0.0.1", "server_port": port, "version": "5"}},
		"route":     obj{"auto_detect_interface": true, "rules": routes, "final": "direct"},
	})
}

func (p *proxy) routeTCP(ctx context.Context) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.gw == nil || p.router != nil {
		return errors.New("Сначала запустите локальную стратегию")
	}
	addr, e := net.ResolveTCPAddr("tcp4", p.gw.upstream)
	if e != nil {
		return e
	}
	data, e := tcpConfig(addr.Port, getRules())
	if e != nil {
		return e
	}
	if len(data) > 95000 {
		return errors.New("Сократите списки для системного TCP")
	}
	if _, e = os.Stat(routerBinary()); e != nil {
		return errors.New("Загрузите sing-box")
	}
	if len(tunNames()) != 0 {
		return errors.New("Системный маршрут уже занят")
	}
	dir, e := os.MkdirTemp("/tmp", "goydpi-session-")
	if e != nil {
		return e
	}
	s := &routeSession{dir: dir, done: make(chan struct{})}
	defer func() {
		if p.router == nil {
			s.stop()
		}
	}()
	go func() {
		defer close(s.done)
		defer os.RemoveAll(dir)
		_ = authorizeTunnel(routerScript(routerBinary(), dir, data))
	}()
	tick := time.NewTicker(250 * time.Millisecond)
	defer tick.Stop()
	wait, cancel := context.WithTimeout(ctx, 75*time.Second)
	defer cancel()
	for {
		select {
		case <-wait.Done():
			return wait.Err()
		case <-p.done:
			return errors.New("Движок остановлен")
		case <-s.done:
			return errors.New("Проверьте sing-box и права администратора")
		case <-tick.C:
			if len(tunNames()) > 0 {
				p.router = s
				return nil
			}
		}
	}
}
func (p *proxy) routedTCP() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.router == nil {
		return false
	}
	select {
	case <-p.router.done:
		p.router = nil
		return false
	default:
		return true
	}
}

func (p *proxy) stopTCP() {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.router.stop()
	p.router = nil
}
