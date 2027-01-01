"""Loopback only. Exercise the explicit chain entry point, never a shell."""
import json
from pathlib import Path
import socket
import subprocess
import sys
import tempfile

from throughput import receive


def exercise(exe, rules, command, accepted):
    with subprocess.Popen([exe, "serve", rules, "0", "--chain", command],
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as proc:
        try:
            if not accepted:
                assert proc.wait(timeout=5) != 0 and not proc.stdout.read(), command
                return
            line = proc.stdout.readline()
            assert line.startswith("SOCKS5 127.0.0.1:"), (command, proc.stderr.read())
            port = int(line.split(":")[-1])
            with socket.socket() as listener:
                listener.bind(("127.0.0.1", 0))
                listener.listen()
                listener.settimeout(6)
                with socket.create_connection(("127.0.0.1", port), timeout=6) as client:
                    client.sendall(bytes([5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1])
                                   + listener.getsockname()[1].to_bytes(2, "big"))
                    assert receive(client, 12)[:4] == bytes([5, 0, 5, 0])
                    with listener.accept()[0] as peer:
                        peer.settimeout(5)
                        data = bytes(range(256))
                        client.sendall(data)
                        assert receive(peer, len(data)) == data
                        peer.sendall(data)
                        assert receive(client, len(data)) == data
        finally:
            if proc.poll() is None:
                proc.terminate()
            proc.wait(timeout=5)


if __name__ == "__main__":
    exe = Path(sys.argv[1]).resolve()
    cases = json.loads(Path(__file__).with_name("strategy_cases.json").read_text(encoding="utf-8"))
    with tempfile.TemporaryDirectory() as tmp:
        rules = Path(tmp) / "rules.txt"
        rules.write_text("", encoding="utf-8")
        commands = [cmd for source in cases["local"] for cmd in source["commands"]]
        assert len(commands) == 8
        for i, command in enumerate(commands):
            exercise(exe, rules, command, i < 5)
        print("PASS local 5 accepted with echo, 3 rejected")
        for row in Path(__file__).with_name("conditional.tsv").read_text(encoding="utf-8").splitlines():
            command, _, expected = row.split("\t")
            exercise(exe, rules, command, expected != "reject")
        exercise(exe, rules, "--filter-tcp=* --lua-desync=multisplit:pos=1 --new --lua-desync=multisplit:pos=2", True)
        print("PASS conditional cases and matching wildcard")
