package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"time"
)

func selectedPreset(id string) (preset, bool) {
	for _, p := range availablePresets() {
		if p.ID == id {
			return p, true
		}
	}
	return preset{}, false
}
func passed(rows []result) int {
	count := 0
	for _, r := range rows {
		if len(r.Status) > 5 && r.Status[:6] == "HTTP 2" {
			count++
		}
	}
	return count
}
func routeSource() string {
	c, e := net.DialUDP("udp", nil, &net.UDPAddr{IP: net.IPv4(1, 1, 1, 1), Port: 443})
	if e != nil {
		return ""
	}
	defer c.Close()
	return c.LocalAddr().(*net.UDPAddr).IP.String()
}
func (a *panel) replaceStrategy(ctx context.Context, id string) (string, error) {
	p := a.proxy
	on, old, _ := p.status()
	prev, ok := selectedPreset(old)
	next, found := selectedPreset(id)
	if !found || !ok || !on {
		return "", errors.New("Сначала запустите движок")
	}
	if next.ID == prev.ID {
		return "Стратегия уже включена", nil
	}
	source := routeSource()
	before := passed(diagnostics(ctx, p.address))
	if ctx.Err() != nil {
		return "", ctx.Err()
	}
	p.stop()
	err := p.start(next)
	if err == nil {
		after := passed(diagnostics(ctx, p.address))
		if source != "" && source == routeSource() && before > 0 && after == 0 {
			err = errors.New("Пропали ответы HTTPS")
		}
		if ctx.Err() != nil {
			err = ctx.Err()
		}
		if err == nil {
			err = writeSetting("preset", next.ID)
		}
		if err == nil {
			return fmt.Sprintf("HTTPS · %d → %d", before, after), nil
		}
		p.stop()
	}
	if restore := p.start(prev); restore != nil {
		return "", fmt.Errorf("Не удалось восстановить %s: %w", prev.Name, restore)
	}
	return "", fmt.Errorf("%w. Восстановлено · %s", err, prev.Name)
}
func isolatedServices(ctx context.Context) (string, error) {
	d, _, e := saved()
	if e != nil {
		return "", invalid
	}
	ctx, cancel := context.WithTimeout(ctx, 22*time.Second)
	defer cancel()
	n, closeNet, e := isolated(ctx, d)
	if e != nil {
		return "", e
	}
	defer closeNet()
	if _, e = trace(ctx, n.DialContext); e != nil {
		return "", e
	}
	var out string
	for _, host := range []string{"chatgpt.com", "gemini.google.com"} {
		ip, err := n.LookupContextHost(ctx, host)
		label := "нет DNS"
		if err == nil && len(ip) > 0 {
			label = httpCheck(ctx, host, ip[0], n.DialContext)
		}
		out += host + " · " + label + "\n"
	}
	return out, nil
}
