package main

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
)

// Same compatibility record as WarpQuic.CreatePacket. The Windows worker
// uses BCrypt for AES-GCM, while this implementation uses the Go library.
func generationRecord() (string, error) {
	names := []string{"cdnjs.cloudflare.com", "cloudflare.com", "speed.cloudflare.com", "wikipedia.org", "pypi.org", "microsoft.com"}
	var choice [2]byte
	rand.Read(choice[:])
	record, e := compatibilityRecord(names[int(choice[1])%len(names)], choice[0])
	if e != nil {
		return "", e
	}
	return "I1 = <b 0x" + hex.EncodeToString(record) + ">", nil
}
func compatibilityRecord(name string, id byte) ([]byte, error) {
	sized := func(b []byte) []byte { return append(binary.BigEndian.AppendUint16(nil, uint16(len(b))), b...) }
	variable := func(n int) []byte {
		if n < 64 {
			return []byte{byte(n)}
		}
		return binary.BigEndian.AppendUint16(nil, uint16(n)|0x4000)
	}
	sni := sized(append([]byte{0}, sized([]byte(name))...))
	extensions := sized(append([]byte{0, 0}, sized(sni)...))
	tail := append([]byte{0, 0, 0, 0}, extensions...)
	payload := append([]byte{6, 0, 1, 1, 6, 38}, variable(len(tail))...)
	payload = append(payload, tail...)
	header := append([]byte{0xc0, 0, 0, 0, 1, 1, id, 0, 0}, variable(1+len(payload)+16)...)
	header = append(header, 0)
	salt, _ := hex.DecodeString("38762cf7f55934b34d179ae6a4c80cadccbb7f0a")
	initial, e := hkdf.Extract(sha256.New, []byte{id}, salt)
	if e != nil {
		return nil, e
	}
	derive := func(key []byte, label string, n int) ([]byte, error) {
		label = "tls13 " + label
		info := append([]byte{0, byte(n), byte(len(label))}, label...)
		return hkdf.Expand(sha256.New, key, string(append(info, 0)), n)
	}
	secret, e := derive(initial, "client in", 32)
	if e != nil {
		return nil, e
	}
	key, e := derive(secret, "quic key", 16)
	if e != nil {
		return nil, e
	}
	iv, e := derive(secret, "quic iv", 12)
	if e != nil {
		return nil, e
	}
	hp, e := derive(secret, "quic hp", 16)
	if e != nil {
		return nil, e
	}
	block, e := aes.NewCipher(key)
	if e != nil {
		return nil, e
	}
	gcm, e := cipher.NewGCM(block)
	if e != nil {
		return nil, e
	}
	sealed := gcm.Seal(nil, iv, payload, header)
	protector, e := aes.NewCipher(hp)
	if e != nil {
		return nil, e
	}
	var mask [16]byte
	protector.Encrypt(mask[:], sealed[3:19])
	header[0] ^= mask[0] & 15
	header[len(header)-1] ^= mask[1]
	return append(header, sealed...), nil
}
