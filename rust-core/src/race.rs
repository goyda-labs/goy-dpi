//! Optional delayed second TCP connection. No application bytes are duplicated.
use crate::{
    auto::{hello, Prefix},
    stats::Counters,
    tls, VerifiedPacketHook,
};
use std::{
    io,
    net::SocketAddr,
    sync::atomic::Ordering,
    time::{Duration, Instant},
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpStream,
    time::timeout,
};

static SLOTS: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(8);

// Skip one compatibility ChangeCipherSpec before checking for progress. This is
// evidence of client progress, not verification of the full TLS handshake.
pub(super) fn client_continued(prefix: &[u8]) -> bool {
    let prefix = prefix.strip_prefix(&[20, 3, 3, 0, 1, 1]).unwrap_or(prefix);
    matches!(prefix, [22 | 23, 3, 0..=3, hi, lo, _, ..] if *hi != 0 || *lo != 0)
}

fn eligible(buf: &[u8]) -> bool {
    buf.len() >= 9
        && buf.len() == 5 + usize::from(u16::from_be_bytes([buf[3], buf[4]]))
        && matches!(
            tls::record_boundary(buf, tls::Boundary::Offset(1)),
            Ok(Some(_))
        )
        && tls::fresh_name(buf).is_some()
}

async fn candidate(
    addr: SocketAddr,
    hook: VerifiedPacketHook,
    data: &[u8],
    counters: Option<&Counters>,
) -> io::Result<TcpStream> {
    // Queue short bursts without exceeding the process-wide socket budget.
    let _slot = timeout(Duration::from_millis(1500), SLOTS.acquire())
        .await?
        .map_err(|_| io::ErrorKind::Interrupted)?;
    let socket = TcpStream::connect(addr).await?.into_std()?;
    let (tx, rx) = std::sync::mpsc::channel();
    let (socket, guard) =
        tokio::task::spawn_blocking(move || hook(&socket, tx).map(|guard| (socket, guard)))
            .await??;
    let mut stream = TcpStream::from_std(socket)?;
    let result = stream.write_all(data).await;
    tokio::task::spawn_blocking(move || drop(guard)).await?;
    result?;
    count(counters, data.len());
    if rx.try_recv().is_err() {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut header = [0; 6];
    let n = stream.peek(&mut header).await?;
    if !hello(&header[..n], 2) {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok(stream)
}

fn count(counters: Option<&Counters>, len: usize) {
    if let Some(stats) = counters {
        stats.tcp_up.fetch_add(len as u64, Ordering::Relaxed);
    }
}

pub(super) struct Start {
    pub sent: Prefix,
    pub packet: bool,
    pub expired: bool,
    pub failed: bool,
    pub response: Option<Instant>,
}

pub(super) async fn start(
    client: &mut TcpStream,
    upstream: &mut TcpStream,
    hook: VerifiedPacketHook,
    counters: Option<&Counters>,
    delay: Duration,
) -> io::Result<Option<Start>> {
    let mut buf = vec![0; 16389];
    let mut byte = [0];
    let n = tokio::select! {
        biased;
        _ = upstream.peek(&mut byte) => return Ok(None),
        result = client.peek(&mut buf) => result?,
        _ = tokio::time::sleep(Duration::from_secs(300)) => return Err(io::ErrorKind::TimedOut.into()),
    };
    buf.truncate(n);
    if !eligible(&buf) {
        return Ok(None);
    }
    client.read_exact(&mut buf).await?;
    timeout(Duration::from_secs(10), upstream.write_all(&buf)).await??;
    count(counters, n);
    let mut sent = Prefix::default();
    sent.record(&buf, &mut true);
    sent.first_at = Some(Instant::now());
    let mut result = Start {
        sent,
        packet: false,
        expired: false,
        failed: false,
        response: None,
    };
    let addr = upstream.peer_addr()?;
    let mut other = [0];
    let expedite = tokio::sync::Notify::new();
    let reserve = async {
        tokio::select! {
            _ = tokio::time::sleep(delay) => {},
            _ = expedite.notified() => {},
        }
        candidate(addr, hook, &buf, counters).await
    };
    let deadline = tokio::time::sleep(Duration::from_secs(12));
    tokio::pin!(reserve, deadline);
    let mut backup_failed = false;
    loop {
        tokio::select! {
            biased;
            read = client.peek(&mut other) => {
                result.sent.input_ended = !matches!(read, Ok(1));
                break;
            },
            read = upstream.peek(&mut byte), if !result.failed => {
                if matches!(read, Ok(1)) {
                    result.response = Some(Instant::now());
                    break;
                }
                // EOF and reset are not winning responses. Keep an in-flight
                // candidate alive, or wake it if still in its delay period.
                result.failed = true;
                expedite.notify_one();
            },
            next = &mut reserve, if !backup_failed => match next {
                Ok(stream) => {
                    *upstream = stream;
                    result.failed = false;
                    result.packet = true;
                    break;
                }
                Err(_) => backup_failed = true,
            },
            _ = &mut deadline => {
                result.expired = !result.failed;
                break;
            }
        }
        if result.failed && backup_failed {
            break;
        }
    }
    Ok(Some(result))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cancelled_or_rejected_server_reply_does_not_confirm_a_race() {
        for kind in [22, 23] {
            let frame = [kind, 3, 3, 0, 1, 1];
            for len in 0..frame.len() {
                assert!(!client_continued(&frame[..len]));
            }
            assert!(client_continued(&frame));
        }
        let data = [20, 3, 3, 0, 1, 1, 23, 3, 3, 0, 20, 42];
        for split in 0..data.len() {
            let mut observed = Prefix::default();
            observed.record(&data[..split], &mut false);
            assert!(!client_continued(observed.continuation()));
            observed.record(&data[split..], &mut false);
            assert!(client_continued(observed.continuation()));
        }
        assert!(!client_continued(&[21, 3, 3, 0, 2, 2]));
        assert!(!client_continued(&[22, 3, 3, 0, 0, 1]));
    }

    #[test]
    fn cached_hello_is_not_client_progress() {
        let hello = tls::fixture();
        let ccs = [20, 3, 3, 0, 1, 1];
        let next = [23, 3, 3, 0, 8, 42];
        let data = [hello.as_slice(), &ccs, &next].concat();
        for split in 0..=data.len() {
            let mut observed = Prefix::upload(true);
            observed.record(&data[..split], &mut false);
            assert_eq!(client_continued(observed.continuation()), split == data.len());
            observed.record(&data[split..], &mut false);
            assert!(client_continued(observed.continuation()));
            assert_eq!(observed.bytes(), &hello[..6]);
        }
    }

    #[test]
    fn fragmented_hello_never_counts_as_progress() {
        let hello = tls::fixture();
        let body = &hello[5..];
        for cuts in [vec![48], vec![8, 48], vec![1, 2, 3, 4, 17, 48]] {
            let mut wire = Vec::new();
            let mut start = 0;
            for end in cuts.into_iter().chain([body.len()]) {
                wire.extend_from_slice(&[22, 3, 3, 0, (end - start) as u8]);
                wire.extend_from_slice(&body[start..end]);
                start = end;
            }
            wire.extend_from_slice(&[20, 3, 3, 0, 1, 1, 23, 3, 3, 0, 8, 42]);
            for split in 0..wire.len() {
                let mut sent = Prefix::upload(true);
                sent.record(&wire[..split], &mut false);
                assert!(!client_continued(sent.continuation()));
                sent.record(&wire[split..], &mut false);
                assert!(client_continued(sent.continuation()));
            }
        }
    }

    #[test]
    fn malformed_or_over_budget_hello_cannot_confirm_a_strategy() {
        let hello = tls::fixture();
        let mut too_many = Vec::new();
        for byte in &hello[5..] {
            too_many.extend_from_slice(&[22, 3, 3, 0, 1, *byte]);
        }
        let mut short = hello.clone();
        short[8] -= 1;
        let mut truncated = hello.clone();
        truncated.pop();
        let mut bad = hello;
        bad[5] = 2;
        for mut wire in [too_many, short, truncated, bad, vec![22, 3, 3, 0, 0]] {
            wire.extend_from_slice(&[23, 3, 3, 0, 8, 42]);
            let mut observed = Prefix::upload(true);
            for byte in &wire {
                observed.record(std::slice::from_ref(byte), &mut false);
            }
            assert!(!client_continued(observed.continuation()));
        }
    }

    #[test]
    fn only_a_single_fresh_named_record_is_eligible() {
        let data = tls::fixture();
        assert!(eligible(&data));
        for n in 0..data.len() {
            assert!(!eligible(&data[..n]));
        }
        for kind in [35, 41, 42] {
            let mut altered = data.clone();
            altered[53] = kind;
            assert!(!eligible(&altered));
        }
        let mut ech = data.clone();
        ech[52..54].copy_from_slice(&0xfe0du16.to_be_bytes());
        assert!(!eligible(&ech));
        let mut extra = data;
        extra.push(23);
        assert!(!eligible(&extra));
    }
}
