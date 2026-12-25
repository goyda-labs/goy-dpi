package main

import (
	"golang.org/x/sys/unix"
	"net"
	"strings"
)

func bindWarp(fd int, network string, dev *net.Interface) error {
	if strings.HasSuffix(network, "6") {
		return unix.SetsockoptInt(fd, unix.IPPROTO_IPV6, unix.IPV6_BOUND_IF, dev.Index)
	}
	return unix.SetsockoptInt(fd, unix.IPPROTO_IP, unix.IP_BOUND_IF, dev.Index)
}
