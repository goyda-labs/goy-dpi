package main

import (
	"context"
	"fmt"
	"math"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
)

func setting(k string) string { return filepath.Join(filepath.Dir(profilePath()), k) }
func readSetting(k string) string {
	b, _ := os.ReadFile(setting(k))
	return strings.TrimSpace(string(b))
}
func writeSetting(k, v string) error {
	if profilePath() == "" {
		return os.ErrNotExist
	}
	return atomicWrite(filepath.Dir(profilePath()), k, v)
}
func atomicWrite(dir, k, v string) error {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	f, e := os.CreateTemp(dir, ".setting")
	if e != nil {
		return e
	}
	defer os.Remove(f.Name())
	if _, e = f.WriteString(v); e != nil {
		f.Close()
		return e
	}
	if e = f.Close(); e != nil {
		return e
	}
	return os.Rename(f.Name(), filepath.Join(dir, k))
}
func domains(raw string) (string, error) {
	var lines []string
	seen := map[string]bool{}
	for _, s := range strings.Fields(strings.ToLower(raw)) {
		s = strings.TrimSuffix(s, ".")
		if !hostname.MatchString(s) || len(s) > 253 || !strings.Contains(s, ".") || net.ParseIP(s) != nil {
			return "", fmt.Errorf("Укажите домены без протокола и пути")
		}
		for _, label := range strings.Split(s, ".") {
			if len(label) == 0 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
				return "", fmt.Errorf("Некорректный домен")
			}
		}
		if !seen[s] {
			lines = append(lines, s)
			seen[s] = true
		}
	}
	return strings.Join(lines, "\n"), nil
}

type measurements struct{ Target, Ping, Jitter, Loss string }

var timing = regexp.MustCompile(`time[=<]([0-9.]+) ms`)

func measure(ctx context.Context, target string) (measurements, error) {
	m := measurements{target, "—", "—", "—"}
	if !hostname.MatchString(target) {
		return m, fmt.Errorf("Укажите домен или IPv4")
	}
	ctx, cancel := context.WithTimeout(ctx, 9*time.Second)
	defer cancel()
	ips, e := net.DefaultResolver.LookupIP(ctx, "ip4", target)
	if e != nil || len(ips) == 0 || !ips[0].IsGlobalUnicast() {
		return m, fmt.Errorf("Нет подходящего IPv4")
	}
	cmd := exec.CommandContext(ctx, "ping", "-n", "-c", "4", ips[0].String())
	cmd.Env = append(os.Environ(), "LC_ALL=C")
	b, e := cmd.Output()
	if e != nil && !strings.Contains(string(b), "4 packets transmitted") {
		return m, fmt.Errorf("Проверка ICMP недоступна")
	}
	hits := timing.FindAllStringSubmatch(string(b), -1)
	n := len(hits)
	if n > 4 {
		return m, fmt.Errorf("Повторные ответы ICMP")
	}
	m.Loss = fmt.Sprintf("%d%%", 25*(4-n))
	var prev, sum, j float64
	for i, h := range hits {
		v, _ := strconv.ParseFloat(h[1], 64)
		sum += v
		if i > 0 {
			j += math.Abs(v - prev)
		}
		prev = v
	}
	if n > 0 {
		m.Ping = fmt.Sprintf("%.1f мс", sum/float64(n))
	}
	if n > 1 {
		m.Jitter = fmt.Sprintf("%.1f мс", j/float64(n-1))
	}
	return m, nil
}
