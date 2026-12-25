package main

import (
	"encoding/base64"
	"strings"
	"testing"
)

func example() string {
	key := base64.StdEncoding.EncodeToString([]byte(strings.Repeat("x", 32)))
	return "[Interface]\nPrivateKey = " + key + "\nAddress = 172.16.0.2/32\nDNS = 1.1.1.1\nJc = 4\nI1 = <b 0xaaff>\n[Peer]\nPublicKey = " + key + "\nAllowedIPs = 149.154.167.51/32\nEndpoint = example.org:2408\n"
}
func TestRoutes(t *testing.T) {
	for _, dual := range []bool{false, true} {
		raw := example()
		if dual {
			raw = strings.Replace(raw, "/32", "/32, 2606:4700::2/128", 1)
		}
		cleaned, _, e := profile(strings.ReplaceAll(raw, "\n", "\r\n"))
		if e != nil || !strings.Contains(cleaned, "0.0.0.0/0") || strings.Contains(cleaned, "149.154.") || strings.Contains(cleaned, "::/0") != dual {
			t.Fatal("routes", e)
		}
		again, _, e := profile(cleaned)
		if e != nil || cleaned != again {
			t.Fatal("round trip")
		}
	}
}
func TestReject(t *testing.T) {
	for _, bad := range []string{"PostUp = id", "PreDown = true", "SaveConfig = true", "MTU = 13", "DNS = $(id)", "[Peer]", "Jmin = 1; id", "Table = 123", "I2 = foo\rPostUp = foo"} {
		if _, _, e := profile(strings.Replace(example(), "[Peer]", bad+"\n[Peer]", 1)); e == nil {
			t.Error(bad)
		}
	}
	for _, bad := range []string{"0", "65536", "1; id"} {
		if _, _, e := profile(strings.Replace(example(), "2408", bad, 1)); e == nil {
			t.Error(bad)
		}
	}
}

func TestQuantity(t *testing.T) {
	for n, want := range map[uint64]string{991: "991 Б", 1024: "1.0 КиБ", 1572864: "1.5 МиБ", 1 << 30: "1.0 ГиБ"} {
		if quantity(n) != want {
			t.Error(n)
		}
	}
}

func TestDomains(t *testing.T) {
	v, e := domains("Example.org.\nexample.ORG a.test")
	if e != nil || v != "example.org\na.test" {
		t.Fatal(v, e)
	}
	for _, bad := range []string{"a..b", "127.0.0.1", "https://example.org", "-a.example"} {
		if _, e := domains(bad); e == nil {
			t.Error(bad)
		}
	}
}
