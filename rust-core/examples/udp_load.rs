//! Loopback only. One outstanding 1200-byte echo per independent association.
use std::{
    io::{BufRead, BufReader, Read, Write},
    net::{SocketAddr, TcpStream, UdpSocket},
    process::{Child, Command, Stdio},
    sync::mpsc,
    thread,
    time::{Duration, Instant},
};

struct Proxy(Child);
impl Drop for Proxy {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

fn rss(pid: u32) -> String {
    #[cfg(windows)]
    let result = Command::new("powershell.exe")
        .args([
            "-NoProfile",
            "-Command",
            &format!("(Get-Process -Id {pid}).WorkingSet64 / 1024"),
        ])
        .output();
    #[cfg(not(windows))]
    let result = Command::new("ps")
        .args(["-o", "rss=", "-p", &pid.to_string()])
        .output();
    result
        .ok()
        .filter(|o| o.status.success())
        .and_then(|o| {
            String::from_utf8_lossy(&o.stdout)
                .trim()
                .parse::<f64>()
                .ok()
        })
        .map(|k| format!("{:.2}", k / 1024.))
        .unwrap_or_else(|| "NA".into())
}

fn associate(addr: SocketAddr) -> (TcpStream, u16) {
    let mut tcp = TcpStream::connect_timeout(&addr, Duration::from_secs(3)).unwrap();
    tcp.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    tcp.write_all(&[5, 1, 0]).unwrap();
    let mut auth = [0; 2];
    tcp.read_exact(&mut auth).unwrap();
    assert_eq!(auth, [5, 0]);
    tcp.write_all(&[5, 3, 0, 1, 0, 0, 0, 0, 0, 0]).unwrap();
    let mut reply = [0; 10];
    tcp.read_exact(&mut reply).unwrap();
    assert_eq!(&reply[..8], &[5, 0, 0, 1, 127, 0, 0, 1]);
    (tcp, u16::from_be_bytes([reply[8], reply[9]]))
}

const LOCAL: &str = "127.0.0.1";
fn run(exe: &str, n: usize, seconds: u64, relay: bool, paced: bool) {
    let mut proxy = relay.then(|| {
        Proxy(
            Command::new(exe)
                .args(["serve", "rules.txt", "0", "direct", "--max-sessions", "128"])
                .stdout(Stdio::piped())
                .spawn()
                .unwrap(),
        )
    });
    let addr = proxy.as_mut().map(|p| {
        let line = BufReader::new(p.0.stdout.take().unwrap())
            .lines()
            .next()
            .unwrap()
            .unwrap();
        let addr: SocketAddr = line.strip_prefix("SOCKS5 ").unwrap().parse().unwrap();
        assert_eq!(addr.ip(), std::net::Ipv4Addr::LOCALHOST);
        addr
    });
    let mut workers = Vec::new();
    let mut starts = Vec::new();
    let (ready, wait) = mpsc::channel();
    for id in 0..n {
        let echo = UdpSocket::bind((LOCAL, 0)).unwrap();
        let port = echo.local_addr().unwrap().port();
        let socket = UdpSocket::bind((LOCAL, 0)).unwrap();
        let control = addr.map(associate);
        socket
            .connect((LOCAL, control.as_ref().map_or(port, |c| c.1)))
            .unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        let (tx, rx) = mpsc::channel::<Instant>();
        starts.push(tx);
        let ready = ready.clone();
        workers.push(thread::spawn(move || {
            echo.set_read_timeout(Some(Duration::from_millis(100)))
                .unwrap();
            let (done, stop) = mpsc::channel::<()>();
            let server = thread::spawn(move || {
                let mut buf = [0; 1201];
                loop {
                    match echo.recv_from(&mut buf) {
                        Ok((len, peer)) => {
                            assert_eq!(len, 1200);
                            echo.send_to(&buf[..len], peer).unwrap();
                        }
                        Err(e)
                            if matches!(
                                e.kind(),
                                std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock
                            ) =>
                        {
                            if stop.try_recv() == Err(mpsc::TryRecvError::Disconnected) {
                                break;
                            }
                        }
                        Err(e) => panic!("{e}"),
                    }
                }
            });
            let mut packet = [id as u8; 1210];
            packet[..8].copy_from_slice(&[0, 0, 0, 1, 127, 0, 0, 1]);
            packet[8..10].copy_from_slice(&port.to_be_bytes());
            let data = &mut packet[if relay { 0 } else { 10 }..];
            let mut buf = [0; 1211];
            let mut hist = vec![0u64; 100001];
            socket.send(data).unwrap();
            let len = socket.recv(&mut buf).expect("preflight UDP echo");
            assert_eq!(&buf[..len], data);
            socket
                .set_read_timeout(Some(Duration::from_millis(100)))
                .unwrap();
            ready.send(()).unwrap();
            let start = rx.recv().unwrap();
            let end = start + Duration::from_secs(seconds);
            let mut missed = 0u64;
            let mut late = 0u64;
            let mut early = 0u64;
            let mut seq = 0u64;
            let mut first_measured = u64::MAX;
            'send: loop {
                // Give other socket pairs CPU time on small Windows runners.
                if paced && (n >= 32 || (n > 1 && seq % 32 == 31)) {
                    thread::sleep(Duration::from_millis(1));
                }
                seq += 1;
                data[20..28].copy_from_slice(&seq.to_be_bytes());
                let before = Instant::now();
                if before >= end {
                    break;
                }
                if before >= start {
                    first_measured = first_measured.min(seq);
                }
                socket.send(data).unwrap();
                let len = loop {
                    match socket.recv(&mut buf) {
                        Ok(len) => {
                            assert_eq!(len, data.len());
                            let received = u64::from_be_bytes(buf[20..28].try_into().unwrap());
                            if received < seq {
                                if received >= first_measured {
                                    late += 1;
                                }
                                continue;
                            }
                            break len;
                        }
                        Err(e)
                            if matches!(
                                e.kind(),
                                std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock
                            ) =>
                        {
                            if before >= start {
                                missed += 1;
                                if before.elapsed() < Duration::from_millis(95) {
                                    early += 1;
                                }
                            }
                            continue 'send;
                        }
                        Err(e) => panic!("{e}"),
                    }
                };
                let after = Instant::now();
                assert_eq!(&buf[..len], data);
                if before >= start && after <= end {
                    hist[(after - before).as_micros().min(100000) as usize] += 1;
                }
            }
            // Drain stragglers after the window without adding them to goodput.
            if late < missed {
                let drain = Instant::now();
                socket
                    .set_read_timeout(Some(Duration::from_millis(500)))
                    .unwrap();
                while late < missed && drain.elapsed() < Duration::from_millis(500) {
                    match socket.recv(&mut buf) {
                        Ok(len) => {
                            assert_eq!(len, data.len());
                            let received = u64::from_be_bytes(buf[20..28].try_into().unwrap());
                            if received >= first_measured && received < seq {
                                data[20..28].copy_from_slice(&received.to_be_bytes());
                                assert_eq!(&buf[..len], data);
                                late += 1;
                            }
                        }
                        Err(e)
                            if matches!(
                                e.kind(),
                                std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock
                            ) =>
                        {
                            break
                        }
                        Err(e) => panic!("{e}"),
                    }
                }
            }
            drop(done);
            drop(control);
            server.join().unwrap();
            assert!(hist.iter().any(|&v| v > 0));
            (hist, missed, late, early)
        }));
    }
    drop(ready);
    for _ in 0..n {
        wait.recv_timeout(Duration::from_secs(10)).unwrap();
    }
    let start = Instant::now() + Duration::from_millis(500);
    for tx in starts {
        tx.send(start).unwrap();
    }
    thread::sleep(
        start.saturating_duration_since(Instant::now())
            + Duration::from_secs_f64(seconds as f64 / 2.),
    );
    let memory = proxy
        .as_ref()
        .map_or_else(|| "NA".into(), |p| rss(p.0.id()));
    let mut hist = vec![0u64; 100001];
    let mut timeouts = 0;
    let (mut delayed, mut short) = (0, 0);
    for worker in workers {
        let (bins, missed, late, early) = worker.join().unwrap();
        delayed += late;
        short += early;
        timeouts += missed;
        for (sum, v) in hist.iter_mut().zip(bins) {
            *sum += v;
        }
    }
    let total = hist.iter().sum::<u64>();
    let percentile = |p: u64| {
        let mut count = 0;
        hist.iter()
            .position(|v| {
                count += v;
                count * 100 >= p * total
            })
            .unwrap()
    };
    println!("relay={relay} n={n} echoes={total} timeouts={timeouts} late={delayed} early={short} Mbps={:.2} p50_us={} p95_us={} p99_us={} rss_MiB={memory}",total as f64*0.0096/seconds as f64,percentile(50),percentile(95),percentile(99));
}
fn main() {
    let exe = std::env::args().nth(1).expect("path to goydpi-core");
    let seconds = std::env::args().nth(2).map_or(3, |s| s.parse().unwrap());
    assert!((2..=43200).contains(&seconds));
    let paced = match std::env::args().nth(3).as_deref() {
        None => cfg!(windows),
        Some("--paced") => true,
        Some("--unpaced") => false,
        _ => panic!("expected --paced or --unpaced"),
    };
    println!("paced={paced} seconds={seconds}");
    for n in [1, 8, 32, 64, 128] {
        for relay in [false, true] {
            run(&exe, n, seconds, relay, paced);
        }
    }
}
