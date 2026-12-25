package main

import (
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"fmt"
	"github.com/amnezia-vpn/amneziawg-go/conn"
	"github.com/amnezia-vpn/amneziawg-go/device"
	"github.com/amnezia-vpn/amneziawg-go/tun/netstack"
	"golang.org/x/net/dns/dnsmessage"
	"io"
	"net"
	"net/netip"
	"os"
	"strings"
	"testing"
	"time"
)

func sandbox(t *testing.T) {
	t.Helper()
	tmp := t.TempDir()
	t.Setenv("HOME", tmp)
	t.Setenv("XDG_CONFIG_HOME", tmp)
}
func TestSwitch(t *testing.T) {
	sandbox(t)
	if e := saveProfile(example()); e != nil {
		t.Fatal(e)
	}
	if e := saveRules(rules{Include: "example.com"}); e != nil {
		t.Fatal(e)
	}
	if e := backup(); e != nil {
		t.Fatal(e)
	}
	if e := writeSetting("preset", "oob"); e != nil {
		t.Fatal(e)
	}
	if e := restore(); e != nil || readSetting("preset") != "" {
		t.Fatal("restore", e)
	}
	if switchProfile("../escape") == nil {
		t.Fatal("traversal")
	}
	if e := switchProfile(mobileName); e != nil {
		t.Fatal(e)
	}
	if getRules().Include != "" {
		t.Fatal("profile leak")
	}
	if _, _, e := saved(); !os.IsNotExist(e) {
		t.Fatal("warp leak")
	}
	if e := switchProfile(homeName); e != nil || getRules().Include != "example.com" {
		t.Fatal(e)
	}
	if _, _, e := saved(); e != nil {
		t.Fatal(e)
	}
}
func TestPolicy(t *testing.T) {
	l, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		t.Fatal(e)
	}
	r := rules{"a.com", "x.a.com", "10.0.0.0/8", "bad.x.a.com", false}
	g := newGateway(l, "", r)
	defer g.close()
	for h, want := range map[string]string{"a.com": "Обход", "b.a.com": "Обход", "x.a.com": "Исключения", "bad.x.a.com": "Блокировка", "10.2.3.4": "IP-исключения", "other.com": "Системный маршрут"} {
		if g.route(h) != want || r.decision(h) != want {
			t.Error(h)
		}
	}
	if s, e := group("ai_all"); e != nil || !strings.Contains(s, "chatgpt.com") {
		t.Fatal(e)
	}
}
func TestCandidates(t *testing.T) {
	d, _, _ := profile(example())
	opts, e := variants(d, "2408,443 443", "1280,1380")
	if e != nil || len(opts) != 4 || field(opts[0], "Endpoint") != "example.org:2408" {
		t.Fatal(e)
	}
	if _, e := variants(d, "0", ""); e == nil {
		t.Fatal("bad port")
	}
	if _, e := routed(d, "0.0.0.0/0\nPostUp = id"); e == nil {
		t.Fatal("route injection")
	}
	if !newer("v1.10.1") || newer("v1.3.2") || newer("../../x") {
		t.Fatal("version")
	}
}
func TestIsolatedAWG(t *testing.T) {
	key := func() *ecdh.PrivateKey {
		k, e := ecdh.X25519().GenerateKey(rand.Reader)
		if e != nil {
			t.Fatal(e)
		}
		return k
	}
	server, client := key(), key()
	tun, stack, e := netstack.CreateNetTUN([]netip.Addr{netip.MustParseAddr("10.13.0.1")}, nil, 1280)
	if e != nil {
		t.Fatal(e)
	}
	dev := device.NewDevice(tun, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	defer dev.Close()
	l, e := net.ListenPacket("udp4", "127.0.0.1:0")
	if e != nil {
		t.Fatal(e)
	}
	port := l.LocalAddr().(*net.UDPAddr).Port
	l.Close()
	if e = dev.IpcSet(fmt.Sprintf("private_key=%x\nlisten_port=%d\npublic_key=%x\nallowed_ip=10.13.0.2/32\n", server.Bytes(), port, client.PublicKey().Bytes())); e != nil {
		t.Fatal(e)
	}
	if e = dev.Up(); e != nil {
		t.Fatal(e)
	}
	remote, e := stack.ListenUDPAddrPort(netip.MustParseAddrPort("10.13.0.1:5353"))
	if e != nil {
		t.Fatal(e)
	}
	defer remote.Close()
	enc := base64.StdEncoding.EncodeToString
	raw, e := warpFormat(enc(client.Bytes()), enc(server.PublicKey().Bytes()), "10.13.0.2", fmt.Sprintf("127.0.0.1:%d", port))
	if e != nil {
		t.Fatal(e)
	}
	n, closeClient, e := isolated(context.Background(), raw)
	if e != nil {
		t.Fatal(e)
	}
	defer closeClient()
	c, e := n.DialContext(context.Background(), "udp", "10.13.0.1:5353")
	if e != nil {
		t.Fatal(e)
	}
	defer c.Close()
	remote.SetDeadline(time.Now().Add(4 * time.Second))
	c.SetDeadline(time.Now().Add(4 * time.Second))
	if _, e = c.Write([]byte("probe")); e != nil {
		t.Fatal(e)
	}
	b := make([]byte, 128)
	size, peer, e := remote.ReadFrom(b)
	if e != nil || string(b[:size]) != "probe" {
		t.Fatal(e)
	}
	if _, e = remote.WriteTo([]byte("reply"), peer); e != nil {
		t.Fatal(e)
	}
	size, e = c.Read(b)
	if e != nil || string(b[:size]) != "reply" {
		t.Fatal(e)
	}
	dns, err := stack.ListenUDPAddrPort(netip.MustParseAddrPort("10.13.0.1:53"))
	if err != nil {
		t.Fatal(err)
	}
	defer dns.Close()
	dns.SetDeadline(time.Now().Add(4 * time.Second))
	go func() {
		packet := make([]byte, 4096)
		n, src, err := dns.ReadFrom(packet)
		if err != nil {
			return
		}
		var m dnsmessage.Message
		if m.Unpack(packet[:n]) != nil || len(m.Questions) != 1 {
			return
		}
		m.Response = true
		m.RecursionAvailable = true
		m.Answers = []dnsmessage.Resource{{Header: dnsmessage.ResourceHeader{Name: m.Questions[0].Name, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET, TTL: 10}, Body: &dnsmessage.AResource{A: [4]byte{192, 0, 2, 11}}}}
		answer, e := m.Pack()
		if e == nil {
			dns.WriteTo(answer, src)
		}
	}()
	got, err := resolve(context.Background(), "10.13.0.1", "goydpi-test.example", n.DialContext)
	if err != nil || got != "192.0.2.11" {
		t.Fatalf("DNS over tunnel: %q, %v", got, err)
	}

	if os.Getenv("GOY_TEST_RELAY") != "" {
		sandbox(t)
		// Route relay names to our isolated peer. Only the peer can receive
		// this ClientHello, even in a container without external interfaces.
		remoteTCP, e := stack.ListenTCPAddrPort(netip.MustParseAddrPort("10.13.0.1:443"))
		if e != nil {
			t.Fatal(e)
		}
		defer remoteTCP.Close()
		listener, e := net.Listen("tcp4", "127.0.0.1:0")
		if e != nil {
			t.Fatal(e)
		}
		gateway := newGateway(listener, "", rules{})
		defer gateway.close()
		gateway.warpDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
			if !strings.HasPrefix(addr, "kws2.") || !strings.HasSuffix(addr, ":443") {
				return nil, invalid
			}
			return n.DialContext(ctx, network, "10.13.0.1:443")
		}
		go gateway.serve()
		hello := make(chan bool, 1)
		go func() {
			for {
				stream, err := remoteTCP.Accept()
				if err != nil {
					return
				}
				stream.SetReadDeadline(time.Now().Add(4 * time.Second))
				var header [3]byte
				_, err = io.ReadFull(stream, header[:])
				stream.Close()
				if err == nil && header[0] == 22 && header[1] == 3 {
					select {
					case hello <- true:
					default:
					}
				}
			}
		}()
		_, localPort, _ := net.SplitHostPort(listener.Addr().String())
		if _, e = relayCall(context.Background(), "fastest", "", localPort); e == nil {
			t.Fatal("unexpected success without TLS server")
		}
		select {
		case <-hello:
			t.Log("Telegram TLS reached the isolated AmneziaWG peer")
		case <-time.After(2 * time.Second):
			t.Fatal("no ClientHello over AmneziaWG")
		}
	}

}
func TestReleaseContents(t *testing.T) {
	if os.Getenv("GOYDPI_TEST_ARCHIVE") == "" {
		t.Skip("run after packaging")
	}
	sandbox(t)
	if e := stageFiles(targetApp(), os.Getenv("GOYDPI_TEST_ARCHIVE")); e != nil {
		t.Fatal(e)
	}
}
func TestTachyonRules(t *testing.T) {
	sandbox(t)
	items, e := group("ai_all")
	if e != nil {
		t.Fatal(e)
	}
	if e = saveRules(rules{Block: items, Widget: true}); e != nil {
		t.Fatal(e)
	}
	if getRules().decision("chatgpt.com") != "Блокировка" {
		t.Fatal("wrong precedence")
	}
}
func TestGenerationModes(t *testing.T) {
	for region := range modes.Regions {
		for _, mode := range []string{"", "1", "2", "3"} {
			d, _, _ := profile(example())
			d, _ = warpFormat(field(d, "PrivateKey"), field(d, "PublicKey"), "10.0.0.1", "example.org:443")
			out, e := applyMode(d, region, mode)
			if e != nil || !strings.HasPrefix(field(out, "Endpoint"), modes.Regions[region]+":") || mode != "" && field(out, "I1") == "" {
				t.Fatal(region, mode, e)
			}
		}
	}
}
func TestNoEmptyUpdate(t *testing.T) {
	sandbox(t)
	if newer("v1.3.2") || newer("not-a-version") {
		t.Fatal("tag")
	}
	if _, err := rotateScript("';id", "127.0.0.1:53"); err == nil {
		t.Fatal("untrusted key")
	}
	d, _, _ := profile(example())
	if _, err := rotateScript(field(d, "PublicKey"), "10.0.0.1:53\nid"); err == nil {
		t.Fatal("port not validated")
	}
	d = change(d, "Jc", "5000000")
	if _, _, e := profile(d); e == nil {
		t.Fatal("unbounded junk count")
	}
}
func TestServices(t *testing.T) {
	cfg := serviceDNS{"1.1.1.1", "5.175.161.40", "https://dns.google/dns-query"}
	if cfg.forHost("auth.openai.com") != cfg.ChatGPT || cfg.forHost("gemini.google.com") != cfg.Gemini || cfg.forHost("example.org") != cfg.Default {
		t.Fatal("DNS selection")
	}
	if len(catalogDNS()) < 50 {
		t.Fatal("DNS catalog")
	}
}
func TestProfileMultiLine(t *testing.T) {
	raw := strings.Replace(example(), "Address = 172.16.0.2/32", "address = 172.16.0.2\nAddress = 2606:4700::2/128\nDNS = 8.8.8.8", 1)
	raw = strings.Replace(raw, "[Peer]", "[peer]", 1)
	d, _, e := profile(raw)
	if e != nil || field(d, "DNS") != "8.8.8.8, 1.1.1.1" || field(d, "Address") != "172.16.0.2/32, 2606:4700::2/128" {
		t.Fatal(e)
	}
}
