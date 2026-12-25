package main

import (
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
)

var warpMu sync.Mutex
var invalid = errors.New("Проверьте ключи, Address и Endpoint профиля AmneziaWG")
var extensions = map[string]string{"ContentPaddingAddition": "content_padding_addition", "RekeyAfterTime": "rekey_after_time", "RekeyTimeout": "rekey_timeout", "RejectAfterTime": "reject_after_time", "KeepaliveTimeout": "keepalive_timeout", "MaxHandshakeAttempts": "max_handshake_attempts"}
var extra = regexp.MustCompile(`^(Jc|Jmin|Jmax|S[1-4]|H[1-4]|I[1-5])$`)
var safe = regexp.MustCompile(`^[A-Za-z0-9 .,:<>_+-]+$`)
var hostname = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9.-]*$`)

// Reconstruct both sections. Never forward hooks or routing instructions to awg-quick.
func profile(raw string) (string, string, error) {
	if len(raw) > 65536 {
		return "", "", invalid
	}
	section := ""
	seen := map[string]bool{}
	var out, routes []string
	for _, line := range strings.Split(strings.TrimPrefix(raw, "\ufeff"), "\n") {
		line = strings.TrimSpace(strings.SplitN(line, "#", 2)[0])
		if line == "" {
			continue
		}
		if strings.EqualFold(line, "[Interface]") {
			line = "[Interface]"
		} else if strings.EqualFold(line, "[Peer]") {
			line = "[Peer]"
		}
		if line == "[Interface]" && section == "" || line == "[Peer]" && section == "[Interface]" {
			section = line
			out = append(out, line)
			continue
		}
		k, v, ok := strings.Cut(line, "=")
		k = strings.TrimSpace(k)
		for _, key := range []string{"PrivateKey", "PublicKey", "PresharedKey", "HeaderProtectionKey", "AllowedIPs", "Address", "DNS", "Endpoint", "Table", "MTU", "PersistentKeepalive", "Jc", "Jmin", "Jmax", "S1", "S2", "S3", "S4", "H1", "H2", "H3", "H4", "I1", "I2", "I3", "I4", "I5"} {
			if strings.EqualFold(k, key) {
				k = key
				break
			}
		}
		v = strings.TrimSpace(v)
		if !ok || section == "" || (seen[k] && k != "DNS" && k != "Address" && k != "AllowedIPs") || v == "" {
			return "", "", invalid
		}
		seen[k] = true
		peer := k == "PublicKey" || k == "PresharedKey" || k == "Endpoint" || k == "PersistentKeepalive" || k == "AllowedIPs"
		if peer != (section == "[Peer]") {
			return "", "", invalid
		}
		switch k {
		case "PrivateKey", "PublicKey", "PresharedKey", "HeaderProtectionKey":
			b, e := base64.StdEncoding.DecodeString(v)
			if e != nil || len(b) != 32 || base64.StdEncoding.EncodeToString(b) != v {
				return "", "", invalid
			}
		case "Address", "DNS":
			var items []string
			for _, item := range strings.Split(v, ",") {
				item = strings.TrimSpace(item)
				if k == "DNS" {
					items = append(items, item)
					a, e := netip.ParseAddr(item)
					if e != nil || a.Zone() != "" {
						return "", "", invalid
					}
					continue
				}
				if ip, e := netip.ParseAddr(item); e == nil && ip.Zone() == "" {
					item = netip.PrefixFrom(ip, ip.BitLen()).String()
				}
				items = append(items, item)
				a, e := netip.ParsePrefix(item)
				if e != nil || a.Bits() != a.Addr().BitLen() {
					return "", "", invalid
				}
				r := "0.0.0.0/0"
				if a.Addr().Is6() {
					r = "::/0"
				}
				if !strings.Contains(strings.Join(routes, ","), r) {
					routes = append(routes, r)
				}
			}
			v = strings.Join(items, ", ")
			for i, l := range out {
				if strings.HasPrefix(l, k+" = ") {
					v = strings.TrimPrefix(l, k+" = ") + ", " + v
					out = append(out[:i], out[i+1:]...)
					break
				}
			}
		case "Endpoint":
			h, p, e := net.SplitHostPort(v)
			n, err := strconv.ParseUint(p, 10, 16)
			if e != nil || err != nil || n == 0 || (!hostname.MatchString(h) && net.ParseIP(h) == nil) {
				return "", "", invalid
			}
		case "AllowedIPs":
			continue
		case "Table":
			if v == "auto" || v == "off" {
				continue
			}
			return "", "", invalid
		case "MTU", "PersistentKeepalive":
			n, e := strconv.ParseUint(v, 10, 16)
			if e != nil || k == "MTU" && (n < 576 || n > 9000) {
				return "", "", invalid
			}
		default:
			if (!extra.MatchString(k) && extensions[k] == "") || !safe.MatchString(v) {
				return "", "", errors.New("Профиль содержит неподдерживаемую директиву")
			}
		}
		if strings.ContainsAny(v, "\r\x00") {
			return "", "", invalid
		}
		if k == "Jc" || k == "Jmin" || k == "Jmax" || strings.HasPrefix(k, "S") && len(k) == 2 {
			n, e := strconv.ParseUint(v, 10, 16)
			if e != nil || n > 1500 || k == "Jc" && n > 128 {
				return "", "", invalid
			}
		}
		out = append(out, k+" = "+v)
	}
	if seen["Jmin"] && seen["Jmax"] {
		tmp := strings.Join(out, "\n")
		a, _ := strconv.Atoi(field(tmp, "Jmin"))
		b, _ := strconv.Atoi(field(tmp, "Jmax"))
		if a > b {
			return "", "", invalid
		}
	}
	if !seen["PrivateKey"] || !seen["PublicKey"] || !seen["Endpoint"] || len(routes) == 0 {
		return "", "", invalid
	}
	label := "IPv4 + IPv6"
	if len(routes) == 1 {
		label = "Только IPv4 · IPv6 вне туннеля"
		if routes[0] == "::/0" {
			return "", "", invalid
		}
	}
	return strings.Join(out, "\n") + "\nAllowedIPs = " + strings.Join(routes, ", ") + "\n", label, nil
}

func profilePath() string {
	if baseDir() == "" {
		return ""
	}
	return filepath.Join(folder(current()), "warp.conf")
}
func saveProfile(raw string) error {
	data, _, e := profile(raw)
	if e != nil {
		return e
	}
	path := profilePath()
	if path == "" {
		return os.ErrNotExist
	}
	dir := filepath.Dir(path)
	if e = os.MkdirAll(dir, 0700); e != nil {
		return e
	}
	f, e := os.CreateTemp(dir, ".import-")
	if e != nil {
		return e
	}
	defer os.Remove(f.Name())
	_, e = f.WriteString(data)
	closeErr := f.Close()
	if e != nil {
		return e
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(f.Name(), path)
}
func saved() (string, string, error) {
	b, e := os.ReadFile(profilePath())
	if e != nil {
		return "", "Нет профиля", e
	}
	return profile(string(b))
}
func stateDir() string { return fmt.Sprintf("/var/run/goydpi-%d", os.Getuid()) }
func active() bool     { _, e := os.Stat(stateDir()); return e == nil }
func tunnel(up bool) error {
	return applyTunnel(up, authorizeTunnel)
}
func applyTunnel(up bool, authorize func(string) error) error {
	if up == active() {
		return errors.New("Состояние WARP изменилось. Обновите окно")
	}
	dir := stateDir()
	quick := "/usr/bin/awg-quick"
	hash := "sha256sum"
	if runtime.GOOS == "darwin" {
		quick = "/usr/local/bin/awg-quick"
		hash = "/usr/bin/shasum -a 256"
	}
	_, missing := os.Stat(quick)
	if missing != nil && (!os.IsNotExist(missing) || !up || runtime.GOOS != "linux") {
		return fmt.Errorf("Установите AmneziaWG Tools · нужен %s", quick)
	}
	script := "set -eu\numask 077\nexport PATH=/usr/bin:/bin:/usr/sbin:/sbin:/usr/local/bin\ncd /\nd=" + dir + "\nf=$d/goydpi.conf\n"
	command := quick
	if runtime.GOOS == "darwin" {
		bash := "/opt/homebrew/bin/bash"
		if _, e := os.Stat(bash); e != nil {
			bash = "/usr/local/bin/bash"
		}
		if _, e := os.Stat(bash); e != nil {
			return errors.New("Установите Bash 4+ через Homebrew")
		}
		// Some Darwin awg-quick builds still call the command wg.
		command = `PATH="$d:$PATH" ` + bash + " " + quick
	}
	if up {
		data, _, e := saved()
		if e != nil {
			return invalid
		}
		data, e = routed(data, readSetting("routes"))
		if e != nil {
			return e
		}
		if missing != nil {
			setup, cleanup, err := prepareAWG()
			if err != nil {
				return err
			}
			defer cleanup()
			script += setup
		}
		file, e := os.CreateTemp("/tmp", "goydpi-")
		if e != nil {
			return e
		}
		defer os.Remove(file.Name())
		_, e = file.WriteString(data)
		file.Close()
		if e != nil {
			return e
		}
		script += `mkdir "$d"
trap 'rm -f "$f" "$d/wg"; rmdir "$d"' EXIT
head -c 65536 < ` + file.Name() + ` > "$f"
test "$(` + hash + ` "$f" | cut -d' ' -f1)" = ` + fmt.Sprintf("%x", sha256.Sum256([]byte(data))) + "\n"
		if runtime.GOOS == "darwin" {
			script += "ln -s /usr/local/bin/awg $d/wg\n"
		}
		script += command + " up \"$f\" >/dev/null 2>&1\ntrap - EXIT"
		if runtime.GOOS == "darwin" {
			script += `
if test -f /var/run/amneziawg/goydpi.name; then
 cat /var/run/amneziawg/goydpi.name > "$d/interface"
 chmod 644 "$d/interface"
 chmod 711 "$d"
fi`
		}
	} else {
		script += command + " down \"$f\" >/dev/null 2>&1\nrm -f \"$f\" \"$d/wg\" \"$d/interface\"\nrmdir \"$d\""
	}
	return authorize(script)
}
func authorizeTunnel(script string) error {
	var cmd *exec.Cmd
	if runtime.GOOS == "darwin" {
		cmd = exec.Command("/usr/bin/osascript", "-e", "on run argv", "-e", "do shell script (item 1 of argv) with administrator privileges", "-e", "end run", script)
	} else {
		cmd = exec.Command("/usr/bin/pkexec", "/bin/sh", "-c", script)
	}
	if e := cmd.Run(); e != nil {
		return errors.New("Не удалось изменить WARP. Проверьте разрешение администратора и AmneziaWG")
	}
	return nil
}

func quantity(n uint64) string {
	units := []string{"Б", "КиБ", "МиБ", "ГиБ", "ТиБ"}
	i, v := 0, float64(n)
	for v >= 1024 && i < len(units)-1 {
		i++
		v /= 1024
	}
	if i == 0 {
		return fmt.Sprintf("%d Б", n)
	}
	return fmt.Sprintf("%.1f %s", v, units[i])
}

func traffic(name string) string {
	var rx, tx string
	if runtime.GOOS == "darwin" {
		b, e := exec.Command("/usr/sbin/netstat", "-ibn", "-I", name).Output()
		if e != nil {
			return ""
		}
		for _, line := range strings.Split(string(b), "\n") {
			cols := strings.Fields(line)
			if len(cols) >= 10 && cols[0] == name && strings.HasPrefix(cols[2], "<Link") {
				rx, tx = cols[5], cols[8]
				break
			}
		}
	} else {
		read := func(key string) string {
			b, _ := os.ReadFile("/sys/class/net/" + name + "/statistics/" + key + "_bytes")
			return strings.TrimSpace(string(b))
		}
		rx, tx = read("rx"), read("tx")
	}
	a, e1 := strconv.ParseUint(rx, 10, 64)
	b, e2 := strconv.ParseUint(tx, 10, 64)
	if e1 != nil || e2 != nil {
		return ""
	}
	return " · ↓ " + quantity(a) + "  ↑ " + quantity(b)
}
func tunnelStatus() string {
	if !active() {
		return ""
	}
	name := "goydpi"
	if runtime.GOOS == "darwin" {
		b, _ := os.ReadFile(stateDir() + "/interface")
		name = strings.TrimSpace(string(b))
		if !regexp.MustCompile(`^utun[0-9]+$`).MatchString(name) {
			return "Интерфейс не определён"
		}
	}
	device, e := net.InterfaceByName(name)
	if e != nil || device.Flags&net.FlagUp == 0 {
		return "Интерфейс недоступен"
	}
	return fmt.Sprintf("%s · MTU %d", name, device.MTU) + traffic(name)
}
