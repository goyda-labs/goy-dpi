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
    let _slot = SLOTS.try_acquire().map_err(|_| io::ErrorKind::WouldBlock)?;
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
        response: None,
    };
    let addr = upstream.peer_addr()?;
    let mut other = [0];
    let reserve = async {
        tokio::time::sleep(delay).await;
        match candidate(addr, hook, &buf, counters).await {
            Ok(s) => s,
            Err(_) => std::future::pending().await,
        }
    };
    tokio::select! {
        biased;
        read = upstream.peek(&mut byte) => {
            if matches!(read, Ok(1)) {
                result.response = Some(Instant::now());
            }
        },
        _ = client.peek(&mut other) => {},
        next = reserve => {
            *upstream = next;
            result.packet = true;
        }
        _ = tokio::time::sleep(Duration::from_secs(12)) => result.expired = true,
    }
    Ok(Some(result))
}

#[cfg(test)]
mod tests {
    use super::*;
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
