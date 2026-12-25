package main

import (
	"archive/tar"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"time"
	"unicode"
)

type routeSession struct {
	dir  string
	done chan struct{}
}

func (s *routeSession) stop() {
	if s == nil {
		return
	}
	os.RemoveAll(s.dir)
	select {
	case <-s.done:
	case <-time.After(4 * time.Second):
	}
}
func processNames(input string) ([]string, error) {
	var names []string
	seen := map[string]bool{}
	for _, v := range strings.Split(input, "\n") {
		v = strings.TrimSpace(v)
		if v == "" || seen[v] {
			continue
		}
		if len(v) > 160 || len(names) >= 96 || strings.ContainsAny(v, "/\\") || strings.IndexFunc(v, unicode.IsControl) >= 0 {
			return nil, errors.New("Укажите имена процессов по одному на строку")
		}
		seen[v] = true
		names = append(names, v)
	}
	if len(names) == 0 {
		return nil, errors.New("Добавьте хотя бы одно приложение")
	}
	return names, nil
}

func appConfig(names []string, inverse bool, port int, endpoint string) ([]byte, error) {
	type obj = map[string]any
	selected, other := "warp", "direct"
	if inverse {
		selected, other = other, selected
	}
	rules := []obj{
		{"ip_is_private": true, "action": "route", "outbound": "direct"},
		{"process_name": []string{"goydpi", "goydpi-core", "sing-box"}, "action": "route", "outbound": "direct"},
	}
	if host, _, err := net.SplitHostPort(endpoint); err == nil && net.ParseIP(host) != nil {
		bits := "/32"
		if strings.Contains(host, ":") {
			bits = "/128"
		}
		rules = append(rules, obj{"ip_cidr": []string{host + bits}, "network": "udp", "action": "route", "outbound": "direct"})
	}
	rules = append(rules, obj{"process_name": names, "action": "route", "outbound": selected})
	return json.Marshal(obj{
		"inbounds":  []obj{{"type": "tun", "address": []string{"172.30.251.1/30", "fdfe:1234:abcd::1/126"}, "mtu": 1280, "auto_route": true, "stack": "system"}},
		"outbounds": []obj{{"type": "direct", "tag": "direct"}, {"type": "socks", "tag": "warp", "server": "127.0.0.1", "server_port": port, "version": "5"}},
		"route":     obj{"auto_detect_interface": true, "rules": rules, "final": other},
	})
}

const boxVersion = "1.14.11"

var boxTarget = runtime.GOOS + "-" + runtime.GOARCH
var boxSHA = map[string]string{
	"darwin-arm64": "80e165694161a24acdd538dfe456a8036f19fbb4f19d3e62dbc6860a9dd05e6d",
	"linux-arm64":  "c7abde4741ec364851f78105efdc369a9abc3f5cd91fb726ee26ae165ae412ef",
	"darwin-amd64": "471d3d1b8c4b3491331f2f57ffdefdcf23a140bb8b99ab1f149f08a586e5eb7e",
	"linux-amd64":  "3e061edbe5b44c1d6fcaa56858ed68bd3dec500151c2d183f7788dbc130b04a5",
}

func routerBinary() string {
	return filepath.Join(baseDir(), "engines", "sing-box-"+boxVersion+"-"+boxTarget)
}
func fetchRouter(ctx context.Context) (string, error) {
	dest := routerBinary()
	if baseDir() == "" || boxSHA[boxTarget] == "" {
		return "", invalid
	}
	if err := os.MkdirAll(filepath.Dir(dest), 0700); err != nil {
		return "", err
	}
	name := "sing-box-" + boxVersion + "-" + boxTarget
	return fetchTool(ctx, dest, "https://github.com/SagerNet/sing-box/releases/download/v"+boxVersion+"/"+name+".tar.gz", name+"/sing-box", boxSHA[boxTarget], "sing-box "+boxVersion)
}

type archiveTool struct{ path, hash string }

func fetchTool(ctx context.Context, dest, url, member, hash, label string) (string, error) {
	return fetchTools(ctx, url, label, map[string]archiveTool{member: {dest, hash}})
}
func fetchTools(ctx context.Context, url, label string, files map[string]archiveTool) (string, error) {
	req, err := http.NewRequestWithContext(ctx, "GET", url, nil)
	if err != nil {
		return "", err
	}
	c := http.Client{Timeout: 180 * time.Second}
	res, err := c.Do(req)
	if err != nil {
		return "", err
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return "", fmt.Errorf("GitHub · HTTP %d", res.StatusCode)
	}
	gz, err := gzip.NewReader(io.LimitReader(res.Body, 100<<20))
	if err != nil {
		return "", err
	}
	defer gz.Close()
	tr := tar.NewReader(io.LimitReader(gz, 240<<20))
	for {
		h, err := tr.Next()
		if err != nil {
			return "", err
		}
		file, ok := files[h.Name]
		if !ok {
			continue
		}
		dest, hash := file.path, file.hash
		if h.Typeflag != tar.TypeReg || h.Size > 128<<20 {
			return "", invalid
		}
		f, err := os.CreateTemp(filepath.Dir(dest), ".box-")
		if err != nil {
			return "", err
		}
		defer os.Remove(f.Name())
		digest := sha256.New()
		_, err = io.CopyN(io.MultiWriter(f, digest), tr, h.Size)
		end := f.Close()
		if err != nil {
			return "", err
		}
		if end != nil {
			return "", end
		}
		if fmt.Sprintf("%x", digest.Sum(nil)) != hash {
			return "", errors.New("Не совпадает SHA-256 " + label)
		}
		if err = os.Rename(f.Name(), dest); err != nil {
			return "", err
		}
		delete(files, h.Name)
		if len(files) == 0 {
			return label + " · SHA-256 проверена", nil
		}
	}
}
func routerScript(binary, dir string, config []byte) string {
	// User paths are quoted. Recheck the pinned binary in the private root directory before execution.
	binary = "'" + strings.ReplaceAll(binary, "'", "'\\''") + "'"

	return fmt.Sprintf(`set -eu
export PATH=/usr/bin:/bin:/usr/sbin:/sbin
cd /
umask 077
d=$(mktemp -d /var/run/goydpi-apps.XXXXXXXX)
trap 'rm -rf "$d"' EXIT
bin="$d/sing-box"
head -c 134217729 < %s > "$bin"
if [ "$(uname)" = Darwin ]; then
 digest=$(shasum -a 256 "$bin")
else
 digest=$(sha256sum "$bin")
fi
test "${digest%%%% *}" = %s
chmod 700 "$bin"
cat > "$d/config.json" <<'GOYDPI_JSON'
%s
GOYDPI_JSON
"$bin" check -c "$d/config.json"
test -d %s
"$bin" run -c "$d/config.json" >"$d/log" 2>&1 &
child=$!
trap 'kill "$child" 2>/dev/null || true; wait "$child" || true; rm -rf "$d"' EXIT
while test -d %s && kill -0 %d 2>/dev/null; do
 kill -0 "$child" 2>/dev/null || exit 1
 sleep 1
done`, binary, boxSHA[boxTarget], config, dir, dir, os.Getpid())
}

func (b *browserTunnel) startRouting(ctx context.Context, input string, inverse bool, authorize func(string) error) (string, error) {
	names, e := processNames(input)
	if e != nil {
		return "", e
	}
	binary := routerBinary()
	if _, e = os.Stat(binary); e != nil {
		return "", errors.New("Сначала загрузите sing-box")
	}
	if b.running() {
		return "", errors.New("Сначала остановите WARP приложений")
	}
	if e = b.start(ctx); e != nil {
		return "", e
	}
	ok := false
	defer func() {
		if !ok {
			b.stop()
		}
	}()
	b.mu.RLock()
	port := b.gw.listener.Addr().(*net.TCPAddr).Port
	endpoint := b.endpoint
	b.mu.RUnlock()
	data, e := appConfig(names, inverse, port, endpoint)
	if e != nil {
		return "", e
	}
	dir, e := os.MkdirTemp("/tmp", "goydpi-session-")
	if e != nil {
		return "", e
	}
	before := tunNames()
	s := &routeSession{dir: dir, done: make(chan struct{})}
	b.mu.Lock()
	b.router = s
	b.mu.Unlock()
	go func() {
		defer close(s.done)
		defer os.RemoveAll(dir)
		_ = authorize(routerScript(binary, dir, data))
	}()
	// Wait for a new TUN interface before reporting success.

	tick := time.NewTicker(250 * time.Millisecond)
	defer tick.Stop()
	deadline := time.After(75 * time.Second)
	for {
		select {
		case <-s.done:
			return "", errors.New("Маршрутизация не запущена · проверьте sing-box и права администратора")
		case <-ctx.Done():
			return "", ctx.Err()
		case <-deadline:
			return "", errors.New("Нет ответа от sing-box")
		case <-tick.C:
			for name := range tunNames() {
				if !before[name] {
					if e = writeSetting("app-processes", strings.Join(names, "\n")); e != nil {
						return "", e
					}
					if e = writeSetting("app-inverse", fmt.Sprint(inverse)); e != nil {
						return "", e
					}
					ok = true
					return "WARP · " + name, nil
				}
			}
		}
	}
}
func tunNames() map[string]bool {
	out := map[string]bool{}
	list, _ := net.Interfaces()
	for _, i := range list {
		addrs, _ := i.Addrs()
		for _, addr := range addrs {
			if strings.HasPrefix(addr.String(), "172.30.251.1/") {
				out[i.Name] = true
			}
		}
	}
	return out
}
func processList() []string {
	paths := []string{"/Applications", "/System/Applications"}
	if runtime.GOOS == "linux" {
		paths = []string{"/usr/share/applications", "/usr/local/share/applications"}
	}
	var result []string
	for _, p := range paths {
		list, _ := os.ReadDir(p)
		for _, f := range list {
			if strings.HasSuffix(f.Name(), ".app") {
				items, _ := os.ReadDir(filepath.Join(p, f.Name(), "Contents/MacOS"))
				for _, file := range items {
					if !file.IsDir() {
						result = append(result, file.Name())
					}
				}
			} else if strings.HasSuffix(f.Name(), ".desktop") {
				data, _ := os.ReadFile(filepath.Join(p, f.Name()))
				for _, line := range strings.Split(string(data), "\n") {
					if strings.HasPrefix(line, "Exec=") {
						args := strings.Fields(line[5:])
						if len(args) > 0 && args[0] != "env" {
							result = append(result, filepath.Base(args[0]))
						}
						break
					}
				}
			}
		}
	}
	return result
}
