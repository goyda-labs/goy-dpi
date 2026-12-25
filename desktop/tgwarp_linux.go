package main

import (
	"net"
	"syscall"
)

func bindWarp(fd int, network string, dev *net.Interface) error {
	return syscall.BindToDevice(fd, dev.Name)
}
