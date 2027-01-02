"""Opt-in compatibility probe over HTTP/80. Reports statuses without following redirects."""
from concurrent.futures import ThreadPoolExecutor
import http.client
import socket
import sys
from throughput import proxy, receive

TARGETS = (
    ("example.org", "/"),
    ("neverssl.com", "/"),
    ("httpbin.org", "/status/204"),
    ("www.iana.org", "/"),
    ("www.rfc-editor.org", "/"),
    ("discord.com", "/"),
)

def check(target):
    host, path = target
    name = host.encode()
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=12) as client:
            client.sendall(bytes([5,1,0,5,1,0,3,len(name)]) + name + bytes([0,80]))
            reply = receive(client, 6)
            if reply[:5] != bytes([5,0,5,0,0]):
                return f"{host}: SOCKS {reply[3]}"
            receive(client, {1:6,4:18}[reply[5]])
            client.sendall(f"GET {path} HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n\r\n".encode())
            with http.client.HTTPResponse(client) as response:
                response.begin()
                location = response.getheader("Location")
                return f"{host}: {response.status}, location={location}"
    except Exception as exc:
        return f"{host}: {type(exc).__name__}"

if __name__ == "__main__":
    for plan in ("direct", "http:absolute-target", "http:explicit-accept", "http:pace-head"):
        with proxy(sys.argv[1], plan) as port, ThreadPoolExecutor(6) as pool:
            for report in pool.map(check, TARGETS):
                print(plan, report, flush=True)
