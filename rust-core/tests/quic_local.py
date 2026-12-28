"""Optional QUIC integration test with aioquic and OpenSSL. Loopback only."""
import asyncio
import subprocess
import sys
import tempfile
from pathlib import Path
from aioquic.asyncio import connect, serve, QuicConnectionProtocol
from aioquic.quic.configuration import QuicConfiguration


async def run(exe, folder):
    key, cert = folder/"key.pem", folder/"cert.pem"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost",
                    "-keyout", key, "-out", cert], check=True, stderr=subprocess.PIPE)
    protocols = ["goydpi-test"]
    config = QuicConfiguration(is_client=False, alpn_protocols=protocols)
    config.load_cert_chain(cert, key)
    client = QuicConfiguration(is_client=True, alpn_protocols=protocols,
                               server_name="localhost", cafile=str(cert))

    async def echo(reader, writer):
        data = await reader.read()
        writer.write(data)
        writer.write_eof()

    server = await serve("127.0.0.1", 0, configuration=config,
                         stream_handler=lambda r,w: asyncio.create_task(echo(r,w)))
    port = server._transport.get_extra_info("sockname")[1]
    header = bytes([0,0,0,1,127,0,0,1])+port.to_bytes(2,"big")
    proxy = subprocess.Popen([exe,"serve","rules.txt","0","auto"],stdout=subprocess.PIPE,text=True)
    try:
        control_port = int(proxy.stdout.readline().strip().split(":")[-1])
        reader, writer = await asyncio.open_connection("127.0.0.1",control_port)
        writer.write(bytes([5,1,0,5,3,0,1])+bytes(6))
        reply = await reader.readexactly(12)
        assert reply[:10]==bytes([5,0,5,0,0,1,127,0,0,1])
        relay = int.from_bytes(reply[-2:],"big")

        class SocksTransport:
            def __init__(self, transport):
                self.transport=transport
            def sendto(self, data, addr):
                self.transport.sendto(header+data,addr)

        class SocksProtocol(QuicConnectionProtocol):
            def connection_made(self, transport):
                super().connection_made(SocksTransport(transport))
            def datagram_received(self, data, addr):
                assert data.startswith(header)
                super().datagram_received(data[len(header):],addr)

        async with connect("127.0.0.1",relay,configuration=client,create_protocol=SocksProtocol) as conn:
            r,w = await conn.create_stream()
            data=bytes(range(256))*4096
            w.write(data)
            w.write_eof()
            assert await r.read()==data
            print("PASS QUIC, verified localhost certificate, 1 MiB echo via UDP ASSOCIATE")
        writer.close()
        await writer.wait_closed()
    finally:
        server.close()
        proxy.terminate()
        proxy.wait(timeout=5)


if __name__=="__main__":
    with tempfile.TemporaryDirectory() as tmp:
        asyncio.run(asyncio.wait_for(run(sys.argv[1],Path(tmp)),30))
