"""Local QUIC v1/v2 relay, first-pair order and concurrent echo checks."""
import asyncio
import contextlib
import socket
import statistics
import subprocess
import sys
import tempfile
import time
from pathlib import Path
from aioquic.asyncio import connect, QuicConnectionProtocol
from aioquic.asyncio.server import QuicServer
from aioquic.quic.configuration import QuicConfiguration
from aioquic.quic.packet import QuicProtocolVersion as Version

DATA = bytes(range(256))*4096


async def echo(reader, writer):
    while chunk := await reader.read(65536):
        writer.write(chunk)
    writer.write_eof()


@contextlib.asynccontextmanager
async def tunnel(port, cert, version, large):
    sent, received = [], []

    class Server(QuicServer):
        def datagram_received(self, data, addr):
            if len(received)<2:
                received.append(bytes(data))
            super().datagram_received(data, addr)

    config = QuicConfiguration(is_client=False, alpn_protocols=["goydpi-test"],
                               supported_versions=[version])
    config.load_cert_chain(cert, cert.with_name("key.pem"))
    # Multiple ALPN offers exercise a real ClientHello spanning two datagrams.
    offers = ["goydpi-test"] + ([str(i)+"x"*180 for i in range(8)] if large else [])
    client = QuicConfiguration(is_client=True, alpn_protocols=offers, server_name="localhost",
                               cafile=str(cert), supported_versions=[version])
    transport, server = await asyncio.get_running_loop().create_datagram_endpoint(
        lambda: Server(configuration=config, stream_handler=lambda r,w: asyncio.create_task(echo(r,w))),
        local_addr=("127.0.0.1",0))
    header = bytes([0,0,0,1,127,0,0,1])+transport.get_extra_info("sockname")[1].to_bytes(2,"big")
    reader, writer = await asyncio.open_connection("127.0.0.1",port)
    try:
        writer.write(bytes([5,1,0,5,3,0,1])+bytes(6))
        reply = await reader.readexactly(12)
        assert reply[:10]==bytes([5,0,5,0,0,1,127,0,0,1])
        relay = int.from_bytes(reply[-2:],"big")

        class SocksTransport:
            def __init__(self, transport):
                self.transport=transport
            def sendto(self, data, addr):
                if len(sent)<2:
                    sent.append(bytes(data))
                self.transport.sendto(header+data,addr)

        class SocksProtocol(QuicConnectionProtocol):
            def connection_made(self, transport):
                super().connection_made(SocksTransport(transport))
            def datagram_received(self, data, addr):
                assert data.startswith(header)
                super().datagram_received(data[len(header):],addr)

        start=time.perf_counter()
        async with connect("127.0.0.1",relay,configuration=client,create_protocol=SocksProtocol) as conn:
            elapsed=(time.perf_counter()-start)*1000
            r,w=await conn.create_stream()
            yield r,w,sent,received,elapsed
    finally:
        server.close()
        writer.close()
        await writer.wait_closed()


async def load(pid,port,cert,pair):
    import psutil
    process=psutil.Process(pid)
    for count in (1,4,8):
        async with contextlib.AsyncExitStack() as stack:
            sessions=await asyncio.gather(*(stack.enter_async_context(
                tunnel(port,cert,Version.VERSION_1,True)) for _ in range(count)))
            readers=[s[0] for s in sessions]
            writers=[s[1] for s in sessions]
            async def ping(r,w):
                times=[]
                for _ in range(50):
                    start=time.perf_counter()
                    w.write(DATA[:64])
                    assert await r.readexactly(64)==DATA[:64]
                    times.append((time.perf_counter()-start)*1000)
                return times
            samples=sorted(sum(await asyncio.gather(*map(ping,readers,writers)),[]))
            rss=[process.memory_info().rss]
            async def monitor():
                while True:
                    rss.append(process.memory_info().rss)
                    await asyncio.sleep(.005)
            task=asyncio.create_task(monitor())
            rates=[]
            try:
                for _ in range(3):
                    start=time.perf_counter()
                    for w in writers:
                        w.write(DATA)
                    replies=await asyncio.gather(*(r.readexactly(len(DATA)) for r in readers))
                    elapsed=time.perf_counter()-start
                    assert all(reply==DATA for reply in replies)
                    rates.append(len(DATA)*count*8/elapsed/1e6)
                for w in writers:
                    w.write_eof()
                await asyncio.gather(*(r.read() for r in readers))
            finally:
                task.cancel()
                await asyncio.gather(task,return_exceptions=True)
            print(f"QUIC pair={pair} n={count} Mbps={statistics.median(rates):.2f} "
                  f"rtt50_ms={statistics.median(samples):.3f} rtt95_ms={samples[int(.95*len(samples))-1]:.3f} "
                  f"rss_MiB={max(rss)/2**20:.2f}",flush=True)


async def singleton(port, pair):
    reader, writer = await asyncio.open_connection("127.0.0.1",port)
    writer.write(bytes([5,1,0,5,3,0,1])+bytes(6))
    reply=await reader.readexactly(12)
    assert reply[:10]==bytes([5,0,5,0,0,1,127,0,0,1])
    relay=("127.0.0.1",int.from_bytes(reply[-2:],"big"))
    with socket.socket(type=socket.SOCK_DGRAM) as client, socket.socket(type=socket.SOCK_DGRAM) as peer:
        peer.bind(("127.0.0.1",0))
        peer.settimeout(2)
        header=bytes([0,0,0,1,127,0,0,1])+peer.getsockname()[1].to_bytes(2,"big")
        times=[]
        for i in range(25):
            # Synthetic header for the relay timeout path; no QUIC peer involved.
            d=bytes([192,0,0,0,1,8])+i.to_bytes(8,"big")+bytes([0,0,68,158])+bytes(1182)
            start=time.perf_counter()
            client.sendto(header+d, relay)
            assert peer.recv(2048)==d
            times.append((time.perf_counter()-start)*1000)
    writer.close()
    await writer.wait_closed()
    print(f"UDP singleton pair={pair} median_ms={statistics.median(times):.3f}",flush=True)


async def run(exe, folder):
    key, cert = folder/"key.pem", folder/"cert.pem"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost",
                    "-keyout", key, "-out", cert], check=True, stderr=subprocess.PIPE)
    for pair in (False,True):
        args=[exe,"serve","rules.txt","0","auto"]+(["--quic-pair"] if pair else [])
        proxy=subprocess.Popen(args,stdout=subprocess.PIPE,text=True)
        try:
            port=int(proxy.stdout.readline().strip().split(":")[-1])
            for version in (Version.VERSION_1,Version.VERSION_2):
                for large in (False,True):
                    async with tunnel(port,cert,version,large) as (r,w,sent,received,ms):
                        w.write(DATA)
                        w.write_eof()
                        assert await r.read()==DATA
                        # A default ClientHello can span several Initial packets too.
                        assert len(sent)==2
                        length=7+sent[0][5]+sent[0][6+sent[0][5]]
                        same=sent[0][1:length]==sent[1][1:length] and sent[0][0]>>4==sent[1][0]>>4
                        reverse=pair and same
                        assert received==(sent[::-1] if reverse else sent), (version, pair, large)
                        if large and pair:
                            assert reverse
                        print(f"PASS {version.name} pair={pair} large={large} reordered={reverse}, 1 MiB echo, handshake={ms:.2f}ms")
            await singleton(port,pair)
            if "--load" in sys.argv:
                await load(proxy.pid,port,cert,pair)
        finally:
            proxy.terminate()
            proxy.wait(timeout=5)


if __name__=="__main__":
    with tempfile.TemporaryDirectory() as tmp:
        asyncio.run(asyncio.wait_for(run(sys.argv[1],Path(tmp)),300))
