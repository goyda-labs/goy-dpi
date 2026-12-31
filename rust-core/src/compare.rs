//! Explicit, sequential HTTPS checks. No external traffic in normal diagnostics.
use goydpi_core::{Policy, Probe};
use std::{
    fs::File,
    io::{self, Write},
    net::{Ipv4Addr, TcpListener, ToSocketAddrs},
    process::{Command, Stdio},
    thread,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

const SITES: [&str; 3] = ["example.org", "www.youtube.com", "discord.com"];
const MODES: [&str; 3] = ["direct", "packet", "auto-packet"];
const STRATEGIES: [&str; 4] = ["direct", "auto", "auto-packet", "disorder-torst-tlsrec"];

#[derive(Default)]
struct Sample {
    strategy: &'static str,
    sent: bool,
    code: u16,
    first: u64,
    total: u64,
    exit: i32,
}
impl Sample {
    fn status(&self) -> &'static str {
        if self.exit != 0 || self.code == 0 {
            "error"
        } else if self.strategy == "fallback-direct" || self.strategy == "none" {
            "fallback"
        } else if matches!(
            self.strategy,
            "packet"
                | "packet-sni"
                | "disorder:1"
                | "torst-reset"
                | "torst-timeout"
                | "reset/tlsrec:1+s"
                | "timeout/tlsrec:1+s"
        ) && !self.sent
        {
            "unconfirmed"
        } else if (200..400).contains(&self.code) {
            "ok"
        } else {
            "http-error"
        }
    }
}

fn metrics(line: &[u8]) -> Option<(u16, u64, u64)> {
    let mut fields = std::str::from_utf8(line).ok()?.split_whitespace();
    let code = fields.next()?.parse().ok()?;
    let ms = |s: &str| s.parse::<f64>().ok().map(|n| (n * 1000.).round() as u64);
    Some((code, ms(fields.next()?)?, ms(fields.next()?)?))
}

fn curl() -> Command {
    #[cfg(windows)]
    let path = std::path::PathBuf::from(
        std::env::var_os("SystemRoot").unwrap_or_else(|| "C:\\Windows".into()),
    )
    .join("System32")
    .join("curl.exe");
    #[cfg(not(windows))]
    let path = "/usr/bin/curl";
    Command::new(path)
}

fn request(host: &str, address: Ipv4Addr, policy: &Policy, strategies: bool) -> io::Result<Sample> {
    let listener = TcpListener::bind("127.0.0.1:0")?;
    listener.set_nonblocking(true)?;
    let proxy = format!("socks5h://{}", listener.local_addr()?);
    let mut child = curl()
        .args([
            "-q",
            "--silent",
            "--head",
            "--http1.1",
            "--proxy",
            &proxy,
            "--noproxy",
            "",
            "--connect-timeout",
            if strategies { "20" } else { "7" },
            "--max-time",
            if strategies { "25" } else { "10" },
            "--output",
            if cfg!(windows) { "NUL" } else { "/dev/null" },
            "--write-out",
            "%{http_code} %{time_starttransfer} %{time_total}",
            &format!("https://{host}/"),
        ])
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .stdout(Stdio::piped())
        .spawn()?;
    let mut probe = Probe {
        host,
        address,
        strategy: "none",
        packet_sent: false,
    };
    let start = Instant::now();
    loop {
        match listener.accept() {
            Ok((socket, _)) => {
                drop(listener);
                socket.set_nonblocking(false)?;
                if probe.run(socket, policy).is_err() {
                    eprintln!("Tunnel failed");
                }
                break;
            }
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                if child.try_wait()?.is_some() {
                    break;
                }
                if start.elapsed() > Duration::from_secs(5) {
                    let _ = child.kill();
                    break;
                }
                thread::sleep(Duration::from_millis(1));
            }
            Err(e) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(e);
            }
        }
    }
    let output = child.wait_with_output()?;
    let (code, first, total) = metrics(&output.stdout).unwrap_or_default();
    Ok(Sample {
        strategy: probe.strategy,
        sent: probe.packet_sent,
        code,
        first,
        total,
        exit: output.status.code().unwrap_or(-1),
    })
}

fn median(values: &mut [u64]) -> Option<u64> {
    values.sort_unstable();
    let n = values.len();
    if n == 0 {
        return None;
    }
    Some((values[(n - 1) / 2] + values[n / 2]) / 2)
}

fn address(host: &str) -> Option<Ipv4Addr> {
    (host, 443)
        .to_socket_addrs()
        .ok()?
        .find_map(|s| match s.ip() {
            std::net::IpAddr::V4(ip)
                if !(ip.is_private()
                    || ip.is_loopback()
                    || ip.is_link_local()
                    || ip.is_unspecified()
                    || ip.is_multicast()
                    || ip.is_broadcast()
                    || ip.is_documentation()) =>
            {
                Some(ip)
            }
            _ => None,
        })
}

pub fn run(install: bool, strategies: bool) -> io::Result<()> {
    let (modes, rounds): (&[&str], usize) = if strategies {
        (&STRATEGIES, 4)
    } else {
        (&MODES, 10)
    };
    let stamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs();
    let name = format!("comparison-{stamp}.csv");
    let mut report = File::create_new(&name)?;
    let mut summary = File::create_new(format!("comparison-{stamp}.txt"))?;
    writeln!(
        summary,
        "GoyDPI {} - HTTPS HEAD, {rounds} rounds, first byte in ms",
        env!("CARGO_PKG_VERSION")
    )?;
    println!("Report: {name}");
    writeln!(
        report,
        "site,round,mode,strategy,packet_sent,http,first_ms,total_ms,curl_exit,status"
    )?;
    #[cfg(all(target_os = "windows", target_arch = "x86_64"))]
    let driver = crate::divert::selftest(install);
    #[cfg(all(target_os = "windows", target_arch = "x86_64"))]
    if let Ok(lease) = &driver {
        writeln!(
            summary,
            "Driver: {}",
            if lease.started {
                "started on demand"
            } else {
                "already running"
            }
        )?;
    }
    #[cfg(not(all(target_os = "windows", target_arch = "x86_64")))]
    let _ = install;
    #[cfg(not(all(target_os = "windows", target_arch = "x86_64")))]
    let driver: io::Result<()> = Err(io::Error::other("Windows x64 only"));
    let ready = driver.is_ok();
    writeln!(
        summary,
        "WinDivert: {}",
        if ready {
            "loopback passed"
        } else {
            "unavailable; direct only"
        }
    )?;
    if let Err(e) = &driver {
        writeln!(summary, "Driver check: {e}")?;
        eprintln!("WinDivert unavailable: {e}. Direct only.");
    }
    writeln!(
        report,
        "loopback,0,packet-check,,,,,,,{}",
        if ready { "ok" } else { "unavailable" }
    )?;
    if strategies && !ready {
        return Err(io::Error::other("four-mode comparison requires WinDivert"));
    }
    if !curl()
        .args(["-q", "--version"])
        .stdout(Stdio::null())
        .status()?
        .success()
    {
        return Err(io::Error::other("system curl unavailable"));
    }
    for host in SITES {
        println!("\n{host}");
        writeln!(summary, "\n{host}")?;
        let Some(ip) = address(host) else {
            println!("No public IPv4 address");
            writeln!(summary, "No public IPv4 address")?;
            for mode in modes {
                writeln!(report, "{host},0,{mode},,,,,,,dns-error")?;
            }
            continue;
        };
        let mut policies = vec![Policy::default()];
        if strategies {
            policies.push(Policy::default().adaptive());
            policies.push(crate::packet_policy(Policy::default())?.adaptive());
            policies.push(crate::packet_policy(Policy::default())?.disorder(true)?);
        } else if ready {
            policies.push(crate::packet_policy(Policy::default())?);
            policies.push(crate::packet_policy(Policy::default())?.adaptive());
        } else {
            for mode in &modes[1..] {
                writeln!(report, "{host},0,{mode},,,,,,,unavailable")?;
            }
        }
        let mut times = vec![Vec::new(); policies.len()];
        // Preserve the four balanced samples. Only continue an unsuccessful
        // adaptive ladder, and report those attempts separately.
        let mut done = vec![false; policies.len()];
        for r in 0..10 {
            let extra = r >= rounds;
            for i in 0..policies.len() {
                let idx = (i + r) % policies.len();
                let mode = modes[idx];
                if extra && (!matches!(mode, "auto" | "auto-packet") || done[idx]) {
                    continue;
                }
                let s = request(host, ip, &policies[idx], strategies)?;
                let status = s.status();
                println!(
                    "{} {mode:<12} {:<15} HTTP {}  {} ms  {status}",
                    r + 1,
                    s.strategy,
                    s.code,
                    s.first
                );
                writeln!(
                    report,
                    "{host},{},{mode},{},{},{},{},{},{},{status}",
                    r + 1,
                    s.strategy,
                    s.sent,
                    s.code,
                    s.first,
                    s.total,
                    s.exit
                )?;
                if extra {
                    writeln!(
                        summary,
                        "extra {} {mode} {} HTTP {} {status}",
                        r + 1,
                        s.strategy,
                        s.code
                    )?;
                }
                if status == "ok" {
                    done[idx] = true;
                    if !extra {
                        times[idx].push(s.first);
                    }
                } else if s.strategy == "none" || (r > 0 && s.strategy == "direct") {
                    // No usable connection or the selector has cycled back.
                    done[idx] = true;
                }
            }
        }
        for i in 0..policies.len() {
            let count = times[i].len();
            let med = median(&mut times[i]).map_or("n/a".into(), |v| format!("{v} ms"));
            let line = format!("{}: {count}/{rounds} OK, median first byte {med}", modes[i]);
            println!("{line}");
            writeln!(summary, "{line}")?;
        }
    }
    println!("Report: {name}");
    if !ready {
        return Err(io::Error::other("WinDivert comparison incomplete"));
    }
    Ok(())
}

/// Sequential HEAD attempts with a fresh selector per site and mode.
/// Exclude DNS and setup, include curl startup and all failed attempts.
pub fn cold() -> io::Result<()> {
    #[cfg(all(target_os = "windows", target_arch = "x86_64"))]
    let _lease = crate::divert::selftest(false)?;
    let packet = crate::packet_policy(Policy::default())?;
    println!("site,mode,attempt,strategy,sent,http,exit,elapsed_ms,status");
    for host in SITES {
        let Some(ip) = address(host) else {
            println!("{host},,,,,,,,dns-error");
            continue;
        };
        for (mode, policy) in [
            ("auto-packet-race", packet.clone().adaptive_race()),
            ("auto-packet-fast", packet.clone().adaptive_early_packet()),
            ("auto-packet", packet.clone().adaptive()),
            ("auto", Policy::default().adaptive()),
        ] {
            let start = Instant::now();
            let mut seen = Vec::new();
            let fast = matches!(mode, "auto-packet-fast" | "auto-packet-race");
            for attempt in 1..=if fast { 11 } else { 10 } {
                let extended = fast && (attempt == 1 || seen.last() == Some(&"direct-timeout"));
                let sample = request(host, ip, &policy, extended)?;
                println!("{host},{mode},{attempt},{},{},{},{},{},{}", sample.strategy,
                    sample.sent, sample.code, sample.exit, start.elapsed().as_millis(), sample.status());
                if sample.status() == "ok" || seen.contains(&sample.strategy) {
                    break;
                }
                seen.push(sample.strategy);
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn curl_timings() {
        assert_eq!(metrics(b"204 0.1215 0.130001"), Some((204, 122, 130)));
        assert_eq!(metrics(b""), None);
        assert_eq!(median(&mut [80, 10, 20, 40]), Some(30));
        assert_eq!(median(&mut []), None);
    }
    #[test]
    fn learned_tls_does_not_claim_a_new_packet_pair() {
        let mut sample = Sample {
            strategy: "timeout/tlsrec:1+s",
            code: 200,
            ..Default::default()
        };
        assert_eq!(sample.status(), "unconfirmed");
        sample.sent = true;
        assert_eq!(sample.status(), "ok");
        sample.strategy = "cached/tlsrec:1+s";
        sample.sent = false;
        assert_eq!(sample.status(), "ok");
    }

    #[test]
    fn packet_success_requires_receipt() {
        let mut sample = Sample {
            strategy: "packet",
            code: 200,
            ..Default::default()
        };
        assert_eq!(sample.status(), "unconfirmed");
        sample.sent = true;
        assert_eq!(sample.status(), "ok");
        sample.code = 403;
        assert_eq!(sample.status(), "http-error");
        sample.exit = 28;
        assert_eq!(sample.status(), "error");
    }
}
