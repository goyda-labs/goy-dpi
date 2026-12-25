package main

import (
	"context"
	"net"
	"net/http"
	"os"
	"os/exec"
	"runtime"
	"strings"
	"testing"
	"time"
)

func TestPacketContainer(t *testing.T) {
	if os.Getenv("GOY_TEST_NFQ") != "isolated" {
		t.Skip()
	}
	if _, e := os.Stat("/.dockerenv"); e != nil {
		t.Fatal(e)
	}
	sandbox(t)
	// Compatible TCP positions from the two launcher formats, including a duplicate.
	if _, e := storeStrategies("flow-presets", strings.Join([]string{
		"--lua-desync=multisplit:pos=1,sld,sld+3,endhost-1",
		"--lua-desync=multisplit:pos=sld,sld+3,endhost-1",
		"--lua-desync=multisplit:pos=1,midsld-1,endhost-1",
		"--lua-desync=multidisorder:pos=1,sld+2,midsld+2,endhost-3",
		"--lua-desync=multisplit:pos=1,sld+2,midsld+2,endhost-3",
		"--lua-desync=multisplit:pos=2,sld+2,midsld+2,endhost-3",
		"--dpi-desync=multisplit --dpi-desync-split-pos=1,sld,sld+3,endhost-1",
	}, " --new ")); e != nil {
		t.Fatal(e)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 55*time.Second)
	defer cancel()
	cmd, cleanup, e := packetCommand(1000, "/engines", rules{Include: "example.com", Exclude: "direct.example.com", Block: "blocked.example.com", IPs: "192.0.2.0/24", Widget: true}, false)
	if e != nil {
		t.Fatal(e)
	}
	defer cleanup()
	cmd.Args[2] = strings.ReplaceAll(cmd.Args[2], "echo engine", "cat log block.log >&2;echo engine")
	// Exercise the real filtering queue on loopback in an isolated namespace.
	if os.Getenv("GOY_TEST_NOQUEUE") == "" {
		l, err := net.Listen("tcp4", "127.0.0.1:80")
		if err != nil {
			t.Fatal(err)
		}
		defer l.Close()
		go http.Serve(l, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusNoContent) }))
		cmd.Args[2] = strings.Replace(cmd.Args[2], "meta skuid != $uid return", "meta skuid != 0 return", 1)
		cmd.Args[2] = strings.Replace(cmd.Args[2], "oifname lo return", "", 1)
	}
	cmd.Stderr = os.Stderr
	s, e := openPacket(ctx, cmd)
	if e != nil {
		t.Fatal(e)
	}
	defer s.stop()
	if len(s.names) != 14 {
		t.Fatal(s.names)
	}
	for i := range s.names {
		e = s.selectMode(ctx, i)
		if os.Getenv("GOY_TEST_NOQUEUE") != "" {
			if e == nil || exec.Command("nft", "list", "table", "inet", "goydpi_1000").Run() == nil {
				t.Fatal("expected failure before table creation")
			}
			t.Log(e)
			return
		}
		if e != nil {
			t.Fatal(e)
		}
		if i == 0 || i == 4 {
			for _, host := range []string{"direct.example.com", "blocked.example.com", "sub.blocked.example.com", "other.example.com"} {
				req, _ := http.NewRequestWithContext(ctx, "GET", "http://127.0.0.1/", nil)
				req.Host = host
				req.Close = true
				client := http.Client{Timeout: 500 * time.Millisecond}
				res, err := client.Do(req)
				if err == nil {
					res.Body.Close()
				}
				if strings.Contains(host, "blocked.") != (err != nil) {
					t.Fatalf("mode %d: %s: %v", i, host, err)
				}
			}
		}
		data, e := exec.Command("nft", "list", "table", "inet", "goydpi_1000").CombinedOutput()
		if e != nil || !strings.Contains(string(data), "queue") || !strings.Contains(string(data), "chain blocked") || (strings.Count(string(data), "udp dport") == 2) != (i == 3 || i == 7) {
			t.Fatal(e, string(data))
		}
	}
	if e = s.stop(); e != nil {
		t.Fatal(e)
	}
	if exec.Command("nft", "list", "table", "inet", "goydpi_1000").Run() == nil {
		t.Fatal("table left")
	}
}
func TestFetchPacket(t *testing.T) {
	if runtime.GOOS != "linux" || os.Getenv("GOY_TEST_FETCH") == "" {
		t.Skip()
	}
	sandbox(t)
	if _, e := fetchPacket(context.Background()); e != nil {
		t.Fatal(e)
	}
}
