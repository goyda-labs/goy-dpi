"""Linux ss parser fixtures. No privileged sockets required."""
import unittest
from tcp_memory import socket_bytes

ROW = '0 0 local peer users:(("core",pid=17,fd=8))'
MEM = 'skmem:(r10,rb1000,t300,tb4000,f20,w30,o40,bl0,d0)'


class Accounting(unittest.TestCase):
    def test_wrapped_and_inline(self):
        data = ROW + ' ' + MEM + '\n' + ROW + '\n\t' + MEM
        self.assertEqual(socket_bytes(data, 17, 1), 200)

    def test_unrelated_pid_and_zero(self):
        data = ROW.replace("17,", "170,") + '\n' + (ROW + ' skmem:(o0,w0,r0,f0)\n') * 2
        self.assertEqual(socket_bytes(data, 17, 1), 0)

    def test_incomplete_sample(self):
        for mem in ['', MEM.replace('w30', 'w?'), MEM.replace('o40', 'o40,o41')]:
            with self.subTest(mem=mem), self.assertRaises(RuntimeError):
                socket_bytes((ROW + ' ' + mem + '\n') * 2, 17, 1)

    def test_missing_peer(self):
        with self.assertRaisesRegex(RuntimeError, 'observed 1'):
            socket_bytes(ROW + ' ' + MEM, 17, 1)


if __name__ == '__main__':
    unittest.main()
