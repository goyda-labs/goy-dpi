package main

import (
	"archive/zip"
	"bytes"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"sync"
)

const homeName = "Домашний интернет"
const mobileName = "Мобильный интернет"

var validProfile = regexp.MustCompile(`^[\pL\pN][\pL\pN _-]{0,47}$`)

func baseDir() string {
	d, e := os.UserConfigDir()
	if e != nil {
		return ""
	}
	return filepath.Join(d, "GoyDPI")
}
func current() string {
	data, _ := os.ReadFile(filepath.Join(baseDir(), "current"))
	if validProfile.Match(data) {
		return string(data)
	}
	return homeName
}
func folder(name string) string {
	if name == homeName {
		return baseDir()
	}
	return filepath.Join(baseDir(), "profiles", name)
}
func profileNames() []string {
	names := []string{homeName, mobileName}
	entries, _ := os.ReadDir(filepath.Join(baseDir(), "profiles"))
	for _, e := range entries {
		if e.IsDir() && validProfile.MatchString(e.Name()) && e.Name() != mobileName && e.Name() != homeName {
			names = append(names, e.Name())
		}
	}
	return names
}
func switchProfile(name string) error {
	name = strings.TrimSpace(name)
	if baseDir() == "" || !validProfile.MatchString(name) {
		return errors.New("Имя профиля · от 1 до 48 букв или цифр, пробелы, дефис")
	}
	if e := os.MkdirAll(folder(name), 0700); e != nil {
		return e
	}
	return atomicWrite(baseDir(), "current", name)
}

type rules struct {
	Include, Exclude, IPs, Block string
	Widget                       bool
}

const services = "youtube.com\ngooglevideo.com\nytimg.com\ndiscord.com\ndiscord.gg\ndiscordapp.net\ntelegram.org\nt.me\nchatgpt.com\nopenai.com\ngemini.google.com\nwarp-generation-config.github.io\nwarp-generator.vercel.app\nwarp-workers.warp-api.cfd\nwarp-sub.warp-api.cfd\ngithub.com\ngithubusercontent.com"

func getRules() rules {
	var r rules
	if json.Unmarshal([]byte(readSetting("rules.json")), &r) != nil {
		r.Include = readSetting("hosts.txt")
	}
	return r
}
func (r rules) effective() string {
	if r.Widget {
		return strings.TrimSpace(r.Include + "\n" + services)
	}
	return r.Include
}
func prefixes(raw string) (string, error) {
	var out []string
	seen := map[string]bool{}
	for _, s := range strings.Fields(strings.ReplaceAll(raw, ",", " ")) {
		a, e := netip.ParsePrefix(s)
		if e != nil {
			ip, err := netip.ParseAddr(s)
			if err != nil || ip.Zone() != "" {
				return "", fmt.Errorf("Неверная подсеть %q", s)
			}
			a = netip.PrefixFrom(ip, ip.BitLen())
		}
		s = a.Masked().String()
		if !seen[s] {
			out = append(out, s)
			seen[s] = true
		}
	}
	return strings.Join(out, "\n"), nil
}
func validateRules(r *rules) error {
	for _, p := range []*string{&r.Include, &r.Exclude, &r.Block} {
		v, e := domains(*p)
		if e != nil {
			return e
		}
		*p = v
	}
	ips, e := prefixes(r.IPs)
	if e != nil {
		return e
	}
	r.IPs = ips
	return nil
}
func saveRules(r rules) error {
	if err := validateRules(&r); err != nil {
		return err
	}
	b, _ := json.Marshal(r)
	if len(b) > 10000000 {
		return errors.New("Список больше 10 МБ")
	}
	return writeSetting("rules.json", string(b))
}
func hits(host, list string) bool {
	host = strings.TrimSuffix(strings.ToLower(host), ".")
	for _, s := range strings.Fields(list) {
		if host == s || strings.HasSuffix(host, "."+s) {
			return true
		}
	}
	return false
}
func (r rules) decision(host string) string {
	if hits(host, r.Block) {
		return "Блокировка"
	}
	if hits(host, r.Exclude) {
		return "Исключения"
	}
	if ip, e := netip.ParseAddr(host); e == nil {
		for _, item := range strings.Fields(r.IPs) {
			if p, e := netip.ParsePrefix(item); e == nil && p.Contains(ip) {
				return "IP-исключения"
			}
		}
	}
	if r.effective() == "" || hits(host, r.effective()) {
		return "Обход"
	}
	return "Системный маршрут"
}

//go:embed assets/tachyon-snapshot.zip
var snapshot []byte
var catalog = sync.OnceValue(func() map[string]*zip.File {
	out := map[string]*zip.File{}
	z, e := zip.NewReader(bytes.NewReader(snapshot), int64(len(snapshot)))
	if e != nil {
		return out
	}
	for _, f := range z.File {
		if strings.HasPrefix(f.Name, "domains/") && strings.HasSuffix(f.Name, ".lst") {
			out[strings.TrimSuffix(filepath.Base(f.Name), ".lst")] = f
		}
	}
	return out
})

func groups() []string {
	var g []string
	for k := range catalog() {
		g = append(g, k)
	}
	sort.Strings(g)
	return g
}
func group(name string) (string, error) {
	f := catalog()[name]
	if f == nil || f.UncompressedSize64 > 8000000 {
		return "", errors.New("Нет такой группы")
	}
	reader, e := f.Open()
	if e != nil {
		return "", e
	}
	defer reader.Close()
	b, e := io.ReadAll(reader)
	if e != nil {
		return "", e
	}
	var items []string
	for _, s := range strings.Fields(string(b)) {
		if d, e := domains(s); e == nil {
			items = append(items, d)
		}
	}
	return domains(strings.Join(items, "\n"))
}

type tachyonEntry struct {
	ID, Group, Title, Description string
	Action                        string `json:"recommended_action"`
	Counts                        map[string]int
}

var tachyonCatalog = sync.OnceValue(func() []tachyonEntry {
	var doc struct{ Lists []tachyonEntry }
	z, e := zip.NewReader(bytes.NewReader(snapshot), int64(len(snapshot)))
	if e != nil {
		return nil
	}
	f, e := z.Open("catalog.json")
	if e != nil {
		return nil
	}
	defer f.Close()
	if json.NewDecoder(f).Decode(&doc) != nil {
		return nil
	}
	var entries []tachyonEntry
	for _, entry := range doc.Lists {
		if catalog()[entry.ID] != nil {
			entries = append(entries, entry)
		}
	}
	return entries
})
