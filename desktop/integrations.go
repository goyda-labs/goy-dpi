package main

import (
	"bufio"
	"context"
	"crypto/sha256"
	"encoding/json"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"time"
)

const version = "1.4.1"

type relay struct {
	cmd  *exec.Cmd
	in   io.WriteCloser
	done chan struct{}
	link string
}

func relayPath() string {
	if runtime.GOOS == "darwin" {
		return sibling("../Resources/Relay.exe")
	}
	return sibling("Relay.exe")
}
func mono() string {
	if p, e := exec.LookPath("mono"); e == nil {
		return p
	}
	return "/Library/Frameworks/Mono.framework/Versions/Current/Commands/mono"
}
func (r *relay) running() bool {
	if r.cmd == nil {
		return false
	}
	select {
	case <-r.done:
		return false
	default:
		return true
	}
}
func (r *relay) stop() {
	if r.cmd == nil {
		return
	}
	r.in.Close()
	select {
	case <-r.done:
	case <-time.After(2 * time.Second):
		r.cmd.Process.Kill()
		<-r.done
	}
	*r = relay{}
}
func (r *relay) start(choice, port string) error {
	if r.running() {
		return nil
	}
	r.stop()
	if strings.ContainsAny(choice, "\r\n") {
		return errors.New("Неверное имя реле")
	}
	cmd := exec.Command(mono(), relayPath(), "start")
	cmd.Env = append(os.Environ(), "GOYDPI_TG_SOCKS="+port)
	in, e := cmd.StdinPipe()
	if e != nil {
		return e
	}
	out, e := cmd.StdoutPipe()
	if e != nil {
		return e
	}
	if cmd.Start() != nil {
		return errors.New("Для Telegram нужен Mono")
	}
	done := make(chan struct{})
	*r = relay{cmd, in, done, ""}
	ready := make(chan string, 1)
	go func() {
		line, _ := bufio.NewReader(out).ReadString('\n')
		ready <- strings.TrimSpace(line)
		cmd.Wait()
		close(done)
	}()
	fmt.Fprintln(in, choice)
	select {
	case link := <-ready:
		if strings.HasPrefix(link, "tg://proxy?server=127.0.0.1&") {
			r.link = link
			return nil
		}
	case <-time.After(8 * time.Second):
	}
	r.stop()
	return errors.New("Реле не запустилось")
}
func relayCall(ctx context.Context, mode, link string, ports ...string) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, 24*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, mono(), relayPath(), mode)
	if len(ports) > 0 {
		cmd.Env = append(os.Environ(), "GOYDPI_TG_SOCKS="+ports[0])
	}
	cmd.Stdin = strings.NewReader(link + "\n")
	b, e := cmd.Output()
	if e != nil {
		return "", errors.New("Проверьте Mono, подключение и ссылку Telegram")
	}
	s := strings.TrimSpace(string(b))
	if mode == "check" {
		n, e := strconv.Atoi(s)
		if e != nil || n < 0 {
			return "", errors.New("Нет ответа MTProto")
		}
		return fmt.Sprintf("MTProto · %d мс", n), nil
	}
	if s == "" {
		return "", errors.New("Рабочие прокси не найдены")
	}
	return s, nil
}
func openTelegram(raw string) error {
	u, e := url.Parse(raw)
	if e != nil || u.User != nil || u.Host != "proxy" || u.Scheme != "tg" || u.Path != "" || u.Query().Get("secret") == "" {
		return errors.New("Неверная ссылка")
	}
	p := "xdg-open"
	if runtime.GOOS == "darwin" {
		p = "/usr/bin/open"
	}
	return exec.Command(p, u.String()).Run()
}
func systemService(ctx context.Context, name, verb string) (string, error) {
	if runtime.GOOS != "linux" || name != "zapret" && name != "zapret2" {
		return "", errors.New("Системная служба недоступна")
	}
	unit := name + ".service"
	if verb == "status" {
		b, _ := exec.CommandContext(ctx, "/usr/bin/systemctl", "is-active", unit).Output()
		return unit + " · " + strings.TrimSpace(string(b)), nil
	}
	if verb != "start" && verb != "stop" {
		return "", errors.New("Неизвестная команда")
	}
	if exec.Command("/usr/bin/pkexec", "/usr/bin/systemctl", verb, unit).Run() != nil {
		return "", errors.New("Проверьте установленную службу и разрешения Polkit")
	}
	return systemService(ctx, name, "status")
}
func startupSettings() (bool, bool) {
	home, _ := os.UserHomeDir()
	path := filepath.Join(filepath.Dir(baseDir()), "autostart", "goydpi.desktop")
	if runtime.GOOS == "darwin" {
		path = filepath.Join(home, "Library", "LaunchAgents", "labs.goyda.GoyDPI.plist")
	}
	b, e := os.ReadFile(path)
	return e == nil, strings.Contains(string(b), "--tray")
}
func startup(on, tray bool) (string, error) {
	path, e := os.Executable()
	if e != nil {
		return "", e
	}
	home, e := os.UserHomeDir()
	if e != nil {
		return "", e
	}
	var dir, file, content string
	if runtime.GOOS == "darwin" {
		dir = filepath.Join(home, "Library", "LaunchAgents")
		file = "labs.goyda.GoyDPI.plist"
		var b strings.Builder
		xml.EscapeText(&b, []byte(sibling("GoyDPI")))
		content = `<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>Label</key><string>labs.goyda.GoyDPI</string><key>ProgramArguments</key><array><string>` + b.String() + `</string></array><key>RunAtLoad</key><true/></dict></plist>`
	} else {
		dir = filepath.Join(filepath.Dir(baseDir()), "autostart")
		file = "goydpi.desktop"
		if strings.ContainsAny(path, "\r\n%$\"\\`") {
			return "", errors.New("Неподдерживаемый путь")
		}
		content = "[Desktop Entry]\nType=Application\nName=GoyDPI\nStartupWMClass=goydpi\nExec=\"" + sibling("GoyDPI.sh") + "\"\n"
	}
	if tray {
		if runtime.GOOS == "darwin" {
			content = strings.Replace(content, "</array>", "<string>--tray</string></array>", 1)
		} else {
			content = strings.TrimSuffix(content, "\n") + " --tray\n"
		}
	}
	if !on {
		e = os.Remove(filepath.Join(dir, file))
		if os.IsNotExist(e) {
			e = nil
		}
		return "Автозапуск выключен", e
	}
	if e = os.MkdirAll(dir, 0700); e != nil {
		return "", e
	}
	return "Автозапуск включён", atomicWrite(dir, file, content)
}

type releaseAsset struct {
	Name, Digest string
	Size         int64
	URL          string `json:"browser_download_url"`
}
type releaseInfo struct {
	Tag    string `json:"tag_name"`
	Assets []releaseAsset
}

var tagPattern = regexp.MustCompile(`^v?([0-9]{1,6})\.([0-9]{1,6})\.([0-9]{1,6})$`)

func newer(tag string) bool {
	a, b := tagPattern.FindStringSubmatch(tag), tagPattern.FindStringSubmatch(version)
	if len(a) != 4 {
		return false
	}
	for i := 1; i < 4; i++ {
		x, _ := strconv.Atoi(a[i])
		y, _ := strconv.Atoi(b[i])
		if x != y {
			return x > y
		}
	}
	return false
}
func release(ctx context.Context, repo string, download bool) (string, error) {
	const flow = "Flowseal/zapret-discord-youtube"
	if repo != flow && repo != "hufrea/byedpi" && repo != "bol-van/zapret" && repo != "bol-van/zapret2" {
		repo = "goyda-labs/goy-dpi"
	}
	c := &http.Client{Timeout: 60 * time.Second, CheckRedirect: func(req *http.Request, via []*http.Request) error {
		if len(via) > 4 || req.URL.Scheme != "https" {
			return http.ErrUseLastResponse
		}
		return nil
	}}
	req, _ := http.NewRequestWithContext(ctx, "GET", "https://api.github.com/repos/"+repo+"/releases/latest", nil)
	res, e := c.Do(req)
	if e != nil {
		return "", errors.New("GitHub недоступен")
	}
	defer res.Body.Close()
	var info releaseInfo
	if res.StatusCode != 200 || json.NewDecoder(io.LimitReader(res.Body, 2000000)).Decode(&info) != nil {
		return "", fmt.Errorf("GitHub · HTTP %d", res.StatusCode)
	}
	if (repo != "goyda-labs/goy-dpi" && !download) || (repo == "goyda-labs/goy-dpi" && !newer(info.Tag)) {
		return repo + " · " + info.Tag, nil
	}
	name := "goydpi-" + runtime.GOOS + "-" + runtime.GOARCH + ".tar.gz"
	var member, bin string
	if repo == flow {
		if !tagPattern.MatchString(info.Tag) {
			return "", invalid
		}
		name = "zapret-discord-youtube-" + strings.TrimPrefix(info.Tag, "v") + ".zip"
	} else if repo != "goyda-labs/goy-dpi" {
		name, member, bin = engineAsset(repo, info.Tag, runtime.GOOS, runtime.GOARCH)
		if name == "" {
			return info.Tag + " · нет совместимой сборки", nil
		}
	}
	for _, a := range info.Assets {
		if a.Name != name || a.Size <= 0 || a.Size > 300<<20 || a.URL != "https://github.com/"+repo+"/releases/download/"+info.Tag+"/"+name || !strings.HasPrefix(a.Digest, "sha256:") {
			continue
		}
		if !download {
			return "Доступно обновление " + info.Tag, nil
		}
		home, e := os.UserHomeDir()
		if e != nil {
			return "", e
		}
		dir := filepath.Join(home, "Downloads")
		if repo == flow {
			dir = os.TempDir()
		}
		if e = os.MkdirAll(dir, 0700); e != nil {
			return "", e
		}
		target := filepath.Join(dir, info.Tag+"-"+name)
		req, _ = http.NewRequestWithContext(ctx, "GET", a.URL, nil)
		r, e := c.Do(req)
		if e != nil {
			return "", e
		}
		defer r.Body.Close()
		if r.StatusCode != 200 {
			return "", errors.New("Ошибка загрузки")
		}
		f, e := os.CreateTemp(dir, ".goydpi-")
		if e != nil {
			return "", e
		}
		defer os.Remove(f.Name())
		h := sha256.New()
		n, e := io.Copy(io.MultiWriter(f, h), io.LimitReader(r.Body, a.Size+1))
		end := f.Close()
		if e != nil || end != nil || n != a.Size || fmt.Sprintf("sha256:%x", h.Sum(nil)) != a.Digest {
			return "", errors.New("Не совпадает SHA-256")
		}
		if repo == flow {
			return loadFlow(f.Name())
		}
		if bin != "" {
			return installEngine(f.Name(), member, bin, info.Tag)
		}
		if managed() {
			return install(f.Name())
		}
		if e = os.Link(f.Name(), target); e != nil {
			return "", e
		}
		return "Проверено · " + target, nil
	}
	return info.Tag + " · нет сборки для этой платформы", nil
}
