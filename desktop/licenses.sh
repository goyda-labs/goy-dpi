#!/bin/sh
set -eu
go list -m -f '{{if not .Main}}{{.Path}}@{{.Version}} {{.Dir}}{{end}}' all | while read -r name dir; do
  [ -n "$dir" ] || continue
  for f in LICENSE LICENSE.txt LICENSE.md NOTICE; do
    if [ -f "$dir/$f" ]; then
      printf '\n%s\n' "$name"
      cat "$dir/$f"
    fi
  done
done
