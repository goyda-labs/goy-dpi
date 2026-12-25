package main

import (
	"archive/zip"
	"io"
	"path"
	"strings"
)

// Read just the launchers as data. Never extract or execute the archive.
func loadFlow(file string) (string, error) {
	z, e := zip.OpenReader(file)
	if e != nil {
		return "", e
	}
	defer z.Close()
	var raw strings.Builder
	for _, f := range z.File {
		name := strings.ToLower(path.Base(strings.ReplaceAll(f.Name, "\\", "/")))
		if !strings.HasPrefix(name, "general") || !strings.HasSuffix(name, ".bat") || !f.Mode().IsRegular() {
			continue
		}
		remaining := 1<<20 - raw.Len() - len(" --new ")
		if remaining < 0 || f.UncompressedSize64 > uint64(remaining) {
			return "", invalid
		}
		stream, e := f.Open()
		if e != nil {
			return "", e
		}
		n, e := io.Copy(&raw, io.LimitReader(stream, int64(remaining)+1))
		stream.Close()
		if e != nil || n > int64(remaining) {
			return "", invalid
		}
		raw.WriteString(" --new ")
	}
	return storeStrategies("flow-presets", raw.String())
}
