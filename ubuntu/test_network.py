import os
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
import ssl
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch

import client


class Reply(BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(int(self.path[1:]))
        self.send_header("Content-Length", "0")
        self.end_headers()


class Checks(unittest.TestCase):
    def test_retries(self):
        request = Mock(side_effect=[("TLS", False, True), ("403", False, False)])
        result = client.compare_site("url", 1, True, False, threading.Event(), request)
        self.assertEqual(result, ("—", "403", 2, False))
        self.assertEqual(request.call_count, 2)
        request = Mock(return_value=("timeout", False, True))
        client.compare_site("url", 1, True, True, threading.Event(), request)
        self.assertEqual([x.args[1] for x in request.call_args_list], [0, 1, 1, 1, 1])

    def test_coverage(self):
        release = Path(__file__).resolve().parents[1] / "rust-core/target/release"
        with patch.object(client, "HERE", release):
            core = client.Core()
        action = "--lua-desync=multisplit:pos=1"
        command = f"{action} --new {action} --new --filter-tcp=~1-65535 {action}"
        report = core.coverage(command + "\n")
        rows = [client.describe_block(item) for item in report["blocks"]]
        self.assertIn("Без перекрытий", rows[0][0])
        self.assertIn("Полностью перекрыт", rows[1][0])
        self.assertIn("Тот же план: 65535", rows[1][1])
        self.assertIn("исключает все порты", rows[2][0])
        for bad in ["", "invalid", "а"*8200, command + "\n" + command]:
            with self.assertRaises(ValueError):
                core.coverage(bad)
        self.assertEqual(core.status(), 0)

    def test_https(self):
        client.HERE = Path(__file__).resolve().parents[1] / "rust-core/target/release"
        core = client.Core()
        core.apply("auto", 0)
        self.addCleanup(core.stop)
        with tempfile.TemporaryDirectory() as tmp, HTTPServer(("127.0.0.1", 0), Reply) as server:
            cert, key = str(Path(tmp)/"cert.pem"), str(Path(tmp)/"key.pem")
            subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                            "-days", "1", "-subj", "/CN=localhost", "-addext",
                            "subjectAltName=IP:127.0.0.1", "-keyout", key, "-out", cert],
                           check=True, stderr=subprocess.DEVNULL)
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(cert, key)
            server.socket = context.wrap_socket(server.socket, server_side=True)
            threading.Thread(target=server.serve_forever, daemon=True).start()
            try:
                with patch.dict(os.environ, {"CURL_CA_BUNDLE": cert, "NO_PROXY": "*"}):
                    for code in (200, 302, 403):
                        url = f"https://127.0.0.1:{server.server_port}/{code}"
                        result = client.compare_site(url, core.port(), True, True, threading.Event())
                        self.assertTrue(all(x.startswith(str(code)) for x in result[:2]), result)
                        self.assertEqual(result[2:], (1, code == 200))
                self.assertEqual(core.stats().total, 3)
            finally:
                server.shutdown()


if __name__ == "__main__":
    unittest.main()
