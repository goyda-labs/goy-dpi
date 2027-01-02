//! Loopback open-loop load generator. The relay runs in another process.
use std::{
    io::{self, Read, Write},
    net::{TcpStream, UdpSocket},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    thread,
    time::{Duration, Instant},
};

const HOST: &str = "127.0.0.1";
const N: usize = 8;
fn socket() -> UdpSocket {
    let s = UdpSocket::bind((HOST, 0)).unwrap();
    s.set_read_timeout(Some(Duration::from_millis(100)))
        .unwrap();
    s
}
fn number(b: &[u8]) -> u64 {
    u64::from_be_bytes(b.try_into().unwrap())
}
fn stats(mut samples: Vec<u64>) -> String {
    samples.sort_unstable();
    let n = samples.len();
    let p = |k: usize| samples[(n * k).div_ceil(100) - 1] as f64 / 1000.;
    format!("{:.1}/{:.1}/{:.1}", p(50), p(95), p(99))
}
fn main() {
    let args: Vec<_> = std::env::args()
        .skip(1)
        .map(|s| s.parse::<usize>().unwrap())
        .collect();
    let [port, rate, seconds, burst] = args[..] else {
        panic!("port pps seconds burst")
    };
    assert!(
        port <= 65535
            && (1..=100000).contains(&rate)
            && (1..=60).contains(&seconds)
            && (1..=64).contains(&burst)
    );
    let total = rate * seconds;
    let clock = Instant::now();
    let now = move || clock.elapsed().as_nanos() as u64;
    let echo = socket();
    let mut head = [0, 0, 0, 1, 127, 0, 0, 1, 0, 0];
    head[8..].copy_from_slice(&echo.local_addr().unwrap().port().to_be_bytes());
    let done = Arc::new(AtomicBool::new(false));
    let finished = done.clone();
    let server = thread::spawn(move || {
        let mut b = [0; 1201];
        while !finished.load(Ordering::Relaxed) {
            match echo.recv_from(&mut b) {
                Ok((n, addr)) => {
                    let at = now();
                    assert_eq!(n, 1200);
                    b[16..24].copy_from_slice(&at.to_be_bytes());
                    echo.send_to(&b[..n], addr).unwrap();
                }
                Err(e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock
                    ) => {}
                Err(e) => panic!("{e}"),
            }
        }
    });
    let mut clients = vec![];
    let mut readers = vec![];
    for id in 0..N {
        let mut tcp = TcpStream::connect((HOST, port as u16)).unwrap();
        tcp.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        tcp.write_all(&[5, 1, 0, 5, 3, 0, 1, 0, 0, 0, 0, 0, 0])
            .unwrap();
        let mut reply = [0; 12];
        tcp.read_exact(&mut reply).unwrap();
        assert_eq!(&reply[..10], &[5, 0, 5, 0, 0, 1, 127, 0, 0, 1]);
        let s = socket();
        s.connect((HOST, u16::from_be_bytes([reply[10], reply[11]])))
            .unwrap();
        let rx = s.try_clone().unwrap();
        clients.push((tcp, s));
        let stop = done.clone();
        readers.push(thread::spawn(move || {
            let mut rows = Vec::with_capacity(total / N + 1);
            let mut b = [0; 1211];
            while !stop.load(Ordering::Relaxed) {
                match rx.recv(&mut b) {
                    Ok(n) => {
                        let at = now();
                        assert_eq!(n, 1210);
                        assert_eq!(b[..10], head);
                        let i = number(&b[10..18]) as usize;
                        assert_eq!(i / burst % N, id);
                        assert!(b[34..n].iter().all(|&x| x == 0x57));
                        let from = number(&b[18..26]);
                        let middle = number(&b[26..34]);
                        rows.push((i, middle - from, at - middle, at - from));
                    }
                    Err(e)
                        if matches!(
                            e.kind(),
                            io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock
                        ) => {}
                    Err(e) => panic!("{e}"),
                }
            }
            rows
        }));
    }
    println!("ready");
    io::stdin().read_exact(&mut [0]).unwrap();
    let start = now();
    let mut packet = [0x57; 1210];
    packet[..10].copy_from_slice(&head);
    let mut lag = vec![];
    for i in 0..total {
        if i % burst == 0 {
            let target = start + (i as u64 * 1_000_000_000) / rate as u64;
            while now() < target {
                std::hint::spin_loop();
            }
            lag.push(now() - target);
        }
        packet[10..18].copy_from_slice(&(i as u64).to_be_bytes());
        packet[18..26].copy_from_slice(&now().to_be_bytes());
        clients[i / burst % N].1.send(&packet).unwrap();
    }
    println!("sent {:.4}", (now() - start) as f64 / 1e9);
    thread::sleep(Duration::from_millis(300));
    done.store(true, Ordering::Relaxed);
    server.join().unwrap();
    let mut seen = vec![false; total];
    let (mut up, mut down, mut rtt) = (vec![], vec![], vec![]);
    for reader in readers {
        for (i, u, d, r) in reader.join().unwrap() {
            assert!(!seen[i]);
            seen[i] = true;
            up.push(u);
            down.push(d);
            rtt.push(r);
        }
    }
    println!(
        "lost={} up={} down={} rtt={} lag={}",
        total - rtt.len(),
        stats(up),
        stats(down),
        stats(rtt),
        stats(lag)
    );
}
