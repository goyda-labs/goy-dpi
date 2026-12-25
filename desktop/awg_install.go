package main

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"runtime"
	"strings"
	"time"
)

const awgPackage = "goydpi-awg_1.4.0-1_amd64.deb"
const awgDigest = "c7d9b31eadc205fe4a61aa848457559793a7d1c3cc1bd5acbfd8296f2fe306c1"

func awgPayload(data []byte) ([]byte, error) {
	if fmt.Sprintf("%x", sha256.Sum256(data)) != "89735ccd2fb61168d0256cba40c2aedc1027f95ed904eff1b46f7997007148ac" {
		return nil, errors.New("Не совпадает SHA-256 архива AmneziaWG")
	}
	z, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return nil, err
	}
	f, err := z.Open(awgPackage)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	b, err := io.ReadAll(io.LimitReader(f, 32<<20))
	if err != nil || fmt.Sprintf("%x", sha256.Sum256(b)) != awgDigest {
		return nil, errors.New("Не совпадает SHA-256 пакета AmneziaWG")
	}
	return b, nil
}

// Download as the current user. Only install a verified copy in a root-owned directory.
func prepareAWG() (string, func(), error) {
	osInfo, _ := os.ReadFile("/etc/os-release")
	info := "\n" + strings.ReplaceAll(string(osInfo), "\"", "") + "\n"
	if runtime.GOOS != "linux" || runtime.GOARCH != "amd64" || !strings.Contains(info, "\nID=ubuntu\n") || !strings.Contains(info, "\nVERSION_ID=26.10\n") {
		return "", nil, errors.New("Для этой системы нужен отдельный пакет AmneziaWG Tools")
	}
	for _, dir := range []string{"/usr/bin/", "/usr/local/bin/"} {
		for _, tool := range []string{"awg", "awg-quick", "amneziawg-go"} {
			if _, err := os.Stat(dir + tool); err == nil {
				return "", nil, errors.New("Обнаружена неполная установка AmneziaWG. Проверьте " + dir + tool)
			}
		}
	}
	c := http.Client{Timeout: 90 * time.Second}
	res, err := c.Get("https://github.com/goyda-labs/goy-dpi/releases/download/v1.4.0/GoyDPI-1.4.0-Linux-amd64.zip")
	if err != nil {
		return "", nil, err
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return "", nil, fmt.Errorf("AmneziaWG · GitHub HTTP %d", res.StatusCode)
	}
	data, err := io.ReadAll(io.LimitReader(res.Body, 48<<20))
	if err != nil {
		return "", nil, err
	}
	b, err := awgPayload(data)
	if err != nil {
		return "", nil, err
	}
	f, err := os.CreateTemp("/tmp", "goydpi-awg-")
	if err != nil {
		return "", nil, err
	}
	cleanup := func() { os.Remove(f.Name()) }
	_, err = f.Write(b)
	end := f.Close()
	if err != nil || end != nil {
		cleanup()
		return "", nil, errors.New("Не удалось сохранить пакет AmneziaWG")
	}
	return awgInstallScript(f.Name()), cleanup, nil
}
func awgInstallScript(path string) string {
	return `(
tmp=$(mktemp -d /var/tmp/goydpi.XXXXXXXX)
trap 'rm -rf "$tmp"' EXIT
pkg="$tmp/awg.deb"
head -c 33554432 < ` + path + ` > "$pkg"
test "$(sha256sum "$pkg" | cut -d' ' -f1)" = ` + awgDigest + `
umask 022
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get --no-remove -y install "$pkg"
)
`
}
