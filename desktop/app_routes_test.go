package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

func TestAppRouting(t *testing.T) {
	names, err := processNames("Firefox\nFirefox\nGoogle Chrome")
	if err != nil || len(names) != 2 {
		t.Fatal(names)
	}
	if _, err = processNames("/bin/foo"); err == nil {
		t.Fatal("path accepted")
	}
	for _, inv := range []bool{false, true} {
		data, e := appConfig(names, inv, 3456, "8.8.8.8:2408")
		if e != nil || !json.Valid(data) {
			t.Fatal(e)
		}
		if binary := os.Getenv("GOYDPI_CHECK_BOX"); binary != "" {
			cmd := exec.Command(binary, "check", "-c", "stdin")
			cmd.Stdin = strings.NewReader(string(data))
			if out, err := cmd.CombinedOutput(); err != nil {
				t.Fatal(err, string(out))
			}
		}
	}
}
func TestUDPFrame(t *testing.T) {
	b := []byte{0, 0, 0, 1, 1, 1, 1, 1, 0, 53, 42}
	d, n := udpTarget(b)
	if n != 10 || d.String() != "1.1.1.1:53" {
		t.Fatal(d, n)
	}
	for i := 0; i < 10; i++ {
		if _, n = udpTarget(b[:i]); n != 0 {
			t.Fatal(i)
		}
	}
	b[2] = 1
	if _, n = udpTarget(b); n != 0 {
		t.Fatal("fragment")
	}
}
func TestBoxIsolated(t *testing.T) {
	if os.Getenv("GOYDPI_TEST_BOX") != "container" {
		t.Skip()
	}
	l, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		t.Fatal(e)
	}
	g := newGateway(l, "", rules{})
	defer g.close()
	g.warpDial = func(ctx context.Context, network, target string) (net.Conn, error) {
		a, b := net.Pipe()
		go func() {
			defer b.Close()
			buf := make([]byte, 4096)
			n, _ := b.Read(buf)
			if network == "udp" {
				b.Write(buf[:n])
				return
			}
			io.WriteString(b, "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\nwarp")
		}()
		return a, nil
	}
	go g.serve()
	for _, inv := range []bool{false, true} {
		dir := t.TempDir()
		data, _ := appConfig([]string{"curl", "tests"}, inv, l.Addr().(*net.TCPAddr).Port, "192.0.2.3:2408")
		script := routerScript("/usr/bin/sing-box", dir, data)
		script = strings.ReplaceAll(script, " >\"$d/log\" 2>&1", "")
		cmd := exec.Command("/bin/sh", "-c", script)
		cmd.Stdout = os.Stdout
		cmd.Stderr = os.Stderr
		if e = cmd.Start(); e != nil {
			t.Fatal(e)
		}
		defer os.RemoveAll(dir)
		time.Sleep(time.Second)
		if len(tunNames()) == 0 {
			t.Fatal("no interface")
		}
		out, err := exec.Command("/usr/bin/curl", "-s", "--max-time", "2", "--noproxy", "*", "http://203.0.113.11/").Output()
		t.Log("inverse", inv, string(out), err)
		if (string(out) == "warp") == inv {
			t.Fatal("route mismatch")
		}
		c, e := net.Dial("udp4", "203.0.113.12:4444")
		if e != nil {
			t.Fatal(e)
		}
		c.SetDeadline(time.Now().Add(2 * time.Second))
		fmt.Fprint(c, "warp")
		buf := make([]byte, 20)
		n, _ := c.Read(buf)
		c.Close()
		if (string(buf[:n]) == "warp") == inv {
			t.Fatal("udp mismatch", inv, n)
		}
		os.RemoveAll(dir)
		if err = cmd.Wait(); err != nil {
			t.Fatal(err)
		}
		if len(tunNames()) != 0 {
			t.Fatal("tun left up")
		}
	}
}
func TestImportWindowsTCP(t *testing.T) {
	raw := "--filter-udp=443 --dpi-desync=multisplit --dpi-desync-split-pos=2 --new --dpi-desync=fake,multidisorder --dpi-desync-split-pos=host+1,midsld --new --dpi-desync=multisplit --dpi-desync-split-pos=1 --new --dpi-desync=multisplit --dpi-desync-split-pos=1;whoami"
	p, n := tcpPresets(raw + " --new " + raw)
	if len(p) != 1 || n != 7 || strings.Join(p[0].args, " ") != "--split-pos=host+1,midsld --disorder" {
		t.Fatal(p, n)
	}
}
func TestLiveBoxDownload(t *testing.T) {
	if os.Getenv("GOYDPI_LIVE_BOX") != "yes" {
		t.Skip()
	}
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("XDG_CONFIG_HOME", home)
	msg, e := fetchRouter(context.Background())
	if e != nil {
		t.Fatal(e)
	}
	t.Log(msg)
}

func TestTCPRoute(t *testing.T) {
	data, e := tcpConfig(1234, rules{Include: "example.com", Block: "blocked.example.com", Exclude: "direct.example.com", IPs: "192.0.2.0/24"})
	if e != nil {
		t.Fatal(e)
	}
	if binary := os.Getenv("GOYDPI_CHECK_BOX"); binary != "" {
		cmd := exec.Command(binary, "check", "-c", "stdin")
		cmd.Stdin = strings.NewReader(string(data))
		if out, e := cmd.CombinedOutput(); e != nil {
			t.Fatal(e, string(out))
		}
	}
}

func TestBoxIsolatedTCP(t *testing.T) {
	if os.Getenv("GOYDPI_TEST_BOX") != "container" {
		t.Skip()
	}
	sandbox(t)
	l, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		t.Fatal(e)
	}
	g := newGateway(l, "", rules{})
	defer g.close()
	g.warpDial = func(ctx context.Context, network, target string) (net.Conn, error) {
		a, b := net.Pipe()
		go func() {
			defer b.Close()
			buf := make([]byte, 4096)
			b.Read(buf)
			io.WriteString(b, "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\npass")
		}()
		return a, nil
	}
	go g.serve()
	data, e := tcpConfig(l.Addr().(*net.TCPAddr).Port, rules{Include: "example.com", Block: "blocked.example.com", Exclude: "direct.example.com", IPs: "203.0.113.12/32"})
	if e != nil {
		t.Fatal(e)
	}
	dir := t.TempDir()
	cmd := exec.Command("/bin/sh", "-c", strings.ReplaceAll(routerScript("/usr/bin/sing-box", dir, data), " >\"$d/log\" 2>&1", ""))
	cmd.Stderr = os.Stderr
	if e = cmd.Start(); e != nil {
		t.Fatal(e)
	}
	defer func() { os.RemoveAll(dir); cmd.Wait() }()
	time.Sleep(time.Second)
	if len(tunNames()) == 0 {
		t.Fatal("no TUN")
	}
	for _, pair := range [][2]string{{"www.example.com", "11"}, {"direct.example.com", "11"}, {"blocked.example.com", "11"}, {"www.example.com", "12"}, {"unlisted.example", "11"}} {
		out, err := exec.Command("curl", "-s", "--max-time", "1", "--noproxy", "*", "-H", "Host: "+pair[0], "http://203.0.113."+pair[1]+"/").Output()
		t.Log(pair, string(out), err)
		if (string(out) == "pass") != (pair[0] == "www.example.com" && pair[1] == "11") {
			t.Fatal("wrong route")
		}
	}
}
