"""Loopback mixed SOCKS UDP flows with address changes and measured echo drops."""
from contextlib import ExitStack
from concurrent.futures import ThreadPoolExecutor
import select
import socket
import argparse
import time
from throughput import receive, proxy


def trial(port, burst, rounds, drop, window):
    with ExitStack() as stack:
        def udp(host):
            family = socket.AF_INET6 if ":" in host else socket.AF_INET
            s = stack.enter_context(socket.socket(family, socket.SOCK_DGRAM))
            s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1024*1024)
            s.bind((host, 0))
            s.settimeout(3)
            return s

        tcp = stack.enter_context(socket.create_connection(("127.0.0.1", port), timeout=5))
        tcp.sendall(bytes([5,1,0,5,3,0,1])+bytes(6))
        reply = receive(tcp, 12)
        assert reply[:4] == bytes([5,0,5,0])
        relay = ("127.0.0.1", int.from_bytes(reply[-2:], "big"))
        client = udp("127.0.0.1")
        peers = [udp(host) for host in ("127.0.0.1", "127.0.0.1", "::1")]

        def header(peer):
            host, dest = peer.getsockname()[:2]
            return bytes([0,0,0,4 if ":" in host else 1])+socket.inet_pton(peer.family,host)+dest.to_bytes(2,"big")

        def packet(i):
            # Two interleaved CIDs, then the same CID at a different endpoint.
            dest = peers[(i//4)%3]
            v = b"\xc0\0\0\0\1" if (i//12)%2 == 0 else b"\xd0\x6b\x33\x43\xcf"
            cid = (i//12*2 + (i%2 if (i//12)%3 else 0)).to_bytes(8,"big")
            raw = v + b"\x08" + cid + bytes([0,0,68,158]) + bytes(1178) + i.to_bytes(4,"big")
            if i%7 == 6:
                raw = b"plain" + raw[-4:]
            return dest, raw

        seen, echoed, returned = set(), set(), set()
        def drain(duration):
            end = time.monotonic()+duration
            while time.monotonic() < end:
                ready = select.select([client,*peers],[],[],max(0,end-time.monotonic()))[0]
                if not ready:
                    break
                for s in ready:
                    data, addr = s.recvfrom(2048)
                    i = int.from_bytes(data[-4:],"big")
                    peer, raw = packet(i)
                    if s == client:
                        assert addr == relay and data == header(peer)+raw
                        assert i in echoed and i not in returned
                        returned.add(i)
                    else:
                        assert s == peer and data == raw and i not in seen
                        seen.add(i)
                        if not drop or i%drop:
                            s.sendto(raw,addr)
                            echoed.add(i)
                if len(seen) == sent and len(returned) == len(echoed):
                    break

        for r in range(rounds):
            sent = (r+1)*burst
            for i in range(r*burst,sent):
                dest, raw = packet(i)
                client.sendto(header(dest)+raw,relay)
            drain(window)
        before = len(returned)
        if len(seen) < sent or len(returned) < len(echoed):
            drain(2.0)
        late = len(returned) - before
        if burst == 4:
            # A different client port must not take over a bound association.
            stranger = udp("127.0.0.1")
            stranger.sendto(header(peers[0])+b"foreign",relay)
            client.sendto(header(peers[0])+b"owner",relay)
            data, source = peers[0].recvfrom(2048)
            assert data == b"owner"
            peers[0].sendto(b"reply",source)
            client.settimeout(2)
            assert client.recv(2048) == header(peers[0])+b"reply"
            assert not select.select([stranger,peers[0]],[],[],0.05)[0]
        return sent, sent-len(seen), len(seen)-len(echoed), len(echoed)-len(returned), late


def main(exe, window):
    for mode in ("direct","auto-quic","auto-udp"):
        with proxy(exe,mode) as port, ThreadPoolExecutor(8) as pool:
            for burst, rounds, drop in [(4,48,0),(12,32,11),(64,12,11),(256,6,11)]:
                jobs = [pool.submit(trial,port,burst,rounds,drop,window) for _ in range(8)]
                sent, up, skipped, down, late = map(sum,zip(*(j.result() for j in jobs)))
                print(mode, "burst",burst,"sent",sent,"missing_up",up,"intentional",skipped,"missing_down",down,"late",late,flush=True)
                if burst == 4:
                    assert not up and not down


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("exe")
    parser.add_argument("--paced", action="store_true", help="allow 500 ms per burst instead of 15 ms")
    args = parser.parse_args()
    main(args.exe, 0.5 if args.paced else 0.015)
