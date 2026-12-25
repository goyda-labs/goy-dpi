package main

import (
	"bufio"
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"time"
)

// The privileged session accepts only fixed numeric choices. It never interprets
// a launcher, profile, file name or engine flags from the web view.
var packetHashes = map[string]string{
	"amd64": "f34615964d7321650197cd69d3f7cbfdaabe8118b5a0d57c6e41dccdff658999",
	"arm64": "75fc3d6352eb9ebf510dfa470797c5ea079c475755ae3c0a79b1e9aaaf0c37a6",
}
var packetModes = []string{
	"zapret1 · Split", "zapret1 · SNI", "zapret1 · Disorder", "zapret1 · TCP + QUIC",
	"zapret2 · Split", "zapret2 · Disorder", "zapret2 · SNI", "zapret2 · TCP + QUIC",
}

// Imported files only supply validated split positions, never commands or Lua.
func packetCatalog() ([]string, string) {
	names := slices.Clone(packetModes)
	var cases strings.Builder
	imported, _ := tcpPresets(readSetting("tcp-presets") + " --new " + readSetting("flow-presets"))
	for _, p := range imported {
		pos := strings.TrimPrefix(p.args[0], "--split-pos=")
		method := "multisplit"
		if len(p.args) > 1 {
			method = "multidisorder"
		}
		if method == "multisplit" && pos == "1,midsld" {
			continue
		}
		fmt.Fprintf(&cases, "  %d) engine=./nfqws2; set -- $lua $filters --filter-tcp=80,443 '--lua-desync=%s:pos=%s';;\n", len(names), method, pos)
		names = append(names, strings.Replace(p.Name, "tpws", "zapret2", 1))
	}
	return names, cases.String()
}
func savedMode(names []string) int {
	old := readSetting("packet-mode")
	if i := slices.Index(names, old); i >= 0 {
		return i
	}
	if i, e := strconv.Atoi(old); e == nil && i >= 0 && i < 4 {
		return i
	}
	return -1
}

func packetFiles(dir string) map[string]archiveTool {
	cpu := map[string]string{"amd64": "x86_64", "arm64": "arm64"}[runtime.GOARCH]
	hash := map[string]string{"amd64": "4b2e7811b1f69968792702dc69a9b899055d42ac3195738fe2476cade6811936", "arm64": "adfab62bed1d16c8994968413efbfabef399eca09f6f542466d44857eb2f0484"}[runtime.GOARCH]
	return map[string]archiveTool{
		"zapret2-v1.0.9/binaries/linux-" + cpu + "/nfqws2": {filepath.Join(dir, "nfqws2"), hash},
		"zapret2-v1.0.9/lua/zapret-lib.lua":                {filepath.Join(dir, "zapret-lib.lua"), "e5a0e83ca363f8df8ff8e7460fa1dc5e3b4a930932be1048593a9465fffbd944"},
		"zapret2-v1.0.9/lua/zapret-antidpi.lua":            {filepath.Join(dir, "zapret-antidpi.lua"), "89f7185d50f9313fd0678ee71edfee96b1d5a88925226067824ee0396f2d9bee"},
	}
}
func packetDir() string {
	return filepath.Join(baseDir(), "engines", "nfq-72.13-1.0.9-"+runtime.GOARCH)
}
func packetPath() string { return filepath.Join(packetDir(), "nfqws") }
func packetReady() bool {
	if runtime.GOOS != "linux" {
		return false
	}
	for _, f := range packetFiles(packetDir()) {
		if _, e := os.Stat(f.path); e != nil {
			return false
		}
	}
	_, e := os.Stat(packetPath())
	return e == nil
}
func fetchPacket(ctx context.Context) (string, error) {
	if runtime.GOOS != "linux" || baseDir() == "" || packetHashes[runtime.GOARCH] == "" {
		return "", invalid
	}
	if e := os.MkdirAll(filepath.Dir(packetPath()), 0700); e != nil {
		return "", e
	}
	cpu := map[string]string{"amd64": "x86_64", "arm64": "arm64"}[runtime.GOARCH]
	if _, e := fetchTool(ctx, packetPath(), "https://github.com/bol-van/zapret/releases/download/v72.13/zapret-v72.13.tar.gz", "zapret-v72.13/binaries/linux-"+cpu+"/nfqws", packetHashes[runtime.GOARCH], "nfqws 72.13"); e != nil {
		return "", e
	}
	return fetchTools(ctx, "https://github.com/bol-van/zapret2/releases/download/v1.0.9/zapret2-v1.0.9.tar.gz", "zapret1 и zapret2", packetFiles(packetDir()))
}

// Snapshot validated text separately. The privileged helper rechecks every
// digest after copying, so a concurrent profile change cannot substitute data.
func packetCommand(uid int, dir string, r rules, privileged bool) (*exec.Cmd, func(), error) {
	files, clean, e := packetSnapshot(dir, r)
	if e != nil {
		return nil, nil, e
	}
	var setup strings.Builder
	for _, f := range files {
		fmt.Fprintf(&setup, "copy '%s' %s %s\n", strings.ReplaceAll(f.path, "'", "'\\''"), filepath.Base(f.path), f.hash)
	}
	args := []string{"/bin/sh", "-c", packetScript(uid, setup.String())}
	if privileged {
		args = append([]string{"/usr/bin/pkexec"}, args...)
	}
	return exec.Command(args[0], args[1:]...), clean, nil
}
func packetSnapshot(dir string, r rules) (map[string]archiveTool, func(), error) {
	tmp, e := os.MkdirTemp("", "goy-rules-")
	if e != nil {
		return nil, nil, e
	}
	clean := func() { os.RemoveAll(tmp) }
	files := packetFiles(dir)
	files["nfqws"] = archiveTool{filepath.Join(dir, "nfqws"), packetHashes[runtime.GOARCH]}
	for name, raw := range map[string]string{"include": r.effective(), "exclude": r.Exclude, "block": r.Block, "ips": r.IPs} {
		var text string
		if name == "ips" {
			text, e = prefixes(raw)
		} else {
			text, e = domains(raw)
		}
		if e != nil {
			clean()
			return nil, nil, e
		}
		if text != "" {
			text += "\n"
		}
		path := filepath.Join(tmp, name)
		if e = os.WriteFile(path, []byte(text), 0600); e != nil {
			clean()
			return nil, nil, e
		}
		files[name] = archiveTool{path, fmt.Sprintf("%x", sha256.Sum256([]byte(text)))}
	}
	return files, clean, nil
}
func packetScript(uid int, setup string) string {
	_, extra := packetCatalog()
	return fmt.Sprintf(`set -eu
export PATH=/usr/sbin:/usr/bin:/sbin:/bin LC_ALL=C
cd /
umask 077
uid=%d
tab=goydpi_$uid
queue=$((42000 + uid %% 10000))
command -v nft >/dev/null || exit 1
d=$(mktemp -d /run/goydpi-nfq.XXXXXXXX)
child=
blocker=
owned=
stop(){
 failed=0
 if [ -n "$owned" ]; then nft delete table inet "$tab" && owned= || failed=1; fi
 if [ -n "$child" ]; then kill "$child" 2>/dev/null || :; wait "$child" || :; child=; fi
 if [ -n "$blocker" ]; then kill "$blocker" 2>/dev/null || :; wait "$blocker" || :; blocker=; fi
 return "$failed"
}
trap 'stop || :; rm -rf "$d"' EXIT
trap 'exit 1' HUP TERM INT
copy(){
 head -c 16777216 < "$1" > "$d/$2"
 test "$(sha256sum "$d/$2" | cut -d' ' -f1)" = "$3"
}
%s
chmod 700 "$d/nfqws" "$d/nfqws2"
cd "$d"
chgrp 2147483647 . include exclude ips block zapret-*.lua
chmod 750 .
chmod 640 include exclude ips block zapret-*.lua
filters=
if [ -s include ]; then filters="--hostlist=include"; fi
if [ -s exclude ]; then filters="$filters --hostlist-exclude=exclude"; fi
if [ -s ips ]; then filters="$filters --ipset-exclude=ips"; fi
lua="--lua-init=@zapret-lib.lua --lua-init=@zapret-antidpi.lua"
alive(){
 kill -0 "$child" && { [ -z "$blocker" ] || kill -0 "$blocker"; }
}
check_queue(){
 if [ -r /proc/net/netfilter/nfnetlink_queue ]; then
   awk -v q="$1" '$1==q {found=1} END{exit !found}' /proc/net/netfilter/nfnetlink_queue || { echo queue;exit 1; }
 fi
}
echo ready
while IFS= read -r mode; do
 if [ "$mode" = status ]; then alive || exit 1; echo live; continue; fi
 stop
 udp=
 engine=./nfqws
 case "$mode" in
  off) echo off; continue;;
  0) set -- $filters --dpi-desync=multisplit --dpi-desync-split-pos=1;;
  1) set -- $filters --dpi-desync=multisplit --dpi-desync-split-pos=2,sniext+1;;
  2) set -- $filters --dpi-desync=multidisorder --dpi-desync-split-pos=1,midsld;;
  3) set -- $filters --filter-tcp=80,443 --dpi-desync=multisplit --dpi-desync-split-pos=1 --new $filters --filter-udp=443 --filter-l7=quic --dpi-desync=fake;;
  4) engine=./nfqws2; set -- $lua $filters --filter-tcp=80,443 --lua-desync=multisplit:pos=1,midsld;;
  5) engine=./nfqws2; set -- $lua $filters --filter-tcp=80,443 --lua-desync=multidisorder:pos=1,midsld;;
  6) engine=./nfqws2; set -- $lua $filters --filter-tcp=80,443 --lua-desync=multisplit:pos=2,sniext+1;;
  7) engine=./nfqws2; set -- $lua $filters --filter-tcp=80,443 --lua-desync=multidisorder:pos=1,midsld --new $filters --filter-udp=443 --filter-l7=quic --payload=quic_initial --lua-desync=fake:blob=fake_default_quic:repeats=6;;
%s  *) exit 1;;
 esac
 case "$mode" in 3|7) udp="udp dport 443 counter queue num $queue bypass";; esac
 guard=
 if [ -s block ]; then
  bq=$((queue+10000))
  ./nfqws2 --qnum="$bq" $lua --hostlist=block --lua-desync=drop </dev/null >block.log 2>&1 &
  blocker=$!
  guard="chain blocked {
   type filter hook output priority -151; policy accept;
   meta skuid != $uid return
   oifname lo return
   meta mark & 0x40000000 != 0 return
   tcp dport { 80,443 } counter queue num $bq bypass
   udp dport 443 counter queue num $bq bypass
  }"
 fi
 "$engine" --qnum="$queue" "$@" </dev/null >log 2>&1 &
 child=$!
 sleep 0.4
 alive 2>/dev/null || { echo engine;exit 1; }
 check_queue "$queue"
 if [ -n "$blocker" ]; then check_queue "$bq"; fi
 nft -f - <<RULES
create table inet $tab
table inet $tab {
 $guard
 chain output {
  type filter hook output priority mangle; policy accept;
  meta skuid != $uid return
  oifname "lo" return
  meta mark & 0x40000000 != 0 return
  ip daddr { 0.0.0.0/8, 10.0.0.0/8, 127.0.0.0/8, 169.254.0.0/16, 172.16.0.0/12, 192.168.0.0/16, 224.0.0.0/4 } return
  ip6 daddr { ::1, fc00::/7, fe80::/10, ff00::/8 } return
  tcp dport { 80,443 } counter queue num $queue bypass
  $udp
 }
}
RULES
 owned=1
 echo active
done`, uid, setup, extra)
}

type packetSession struct {
	in       io.WriteCloser
	events   chan string
	done     chan error
	mode     int
	names    []string
	previous int
}

func (s *packetSession) read(ctx context.Context, want string) error {
	select {
	case <-ctx.Done():
		return ctx.Err()
	case msg := <-s.events:
		if msg == want {
			return nil
		}
		if msg == "engine" || msg == "queue" {
			return errors.New("Проверьте стратегию и поддержку NFQUEUE")
		}
		return errors.New("Проверьте Polkit, nftables и NFQUEUE")
	}
}
func (s *packetSession) stop() error {
	if s == nil {
		return nil
	}
	s.in.Close()
	select {
	case e := <-s.done:
		return e
	case <-time.After(4 * time.Second):
		return errors.New("Проверьте завершение nfqws")
	}
}
func (s *packetSession) selectMode(ctx context.Context, i int) error {
	if i < 0 || i >= len(s.names) {
		return invalid
	}
	if _, e := fmt.Fprintln(s.in, i); e != nil {
		return e
	}
	wait, cancel := context.WithTimeout(ctx, 6*time.Second)
	defer cancel()
	if e := s.read(wait, "active"); e != nil {
		return e
	}
	s.mode = i
	return nil
}
func openPacket(ctx context.Context, cmd *exec.Cmd) (*packetSession, error) {
	in, e := cmd.StdinPipe()
	if e != nil {
		return nil, e
	}
	out, e := cmd.StdoutPipe()
	if e != nil {
		in.Close()
		return nil, e
	}
	if e = cmd.Start(); e != nil {
		in.Close()
		return nil, e
	}
	names, _ := packetCatalog()
	s := &packetSession{names: names, previous: savedMode(names), in: in, events: make(chan string, 2), done: make(chan error, 1)}
	go func() {
		scan := bufio.NewScanner(out)
		for scan.Scan() {
			s.events <- scan.Text()
		}
		close(s.events)
		s.done <- cmd.Wait()
		close(s.done)
	}()
	if e = s.read(ctx, "ready"); e != nil {
		s.stop()
		return nil, e
	}
	return s, nil
}
func newPacket(ctx context.Context) (*packetSession, error) {
	if !packetReady() {
		return nil, errors.New("Сначала загрузите nfqws")
	}
	if os.Getuid() <= 0 {
		return nil, errors.New("Запустите клиент без sudo")
	}
	if _, e := os.Stat("/usr/sbin/nft"); e != nil {
		return nil, errors.New("Установите nftables")
	}
	cmd, cleanup, e := packetCommand(os.Getuid(), packetDir(), getRules(), true)
	if e != nil {
		return nil, e
	}
	defer cleanup()
	return openPacket(ctx, cmd)
}
