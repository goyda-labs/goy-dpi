//! First-response handling for the explicit two-stage TLS policy only.
use crate::{stats::Counters, tls, Split};
use std::{
    io,
    sync::{atomic::Ordering, mpsc::Receiver},
    time::Duration,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpStream,
    time::timeout,
};

#[derive(Clone, Copy, PartialEq)]
pub(super) enum Strategy {
    Once,
    Retry,
}

async fn send(stream: &mut TcpStream, data: &[u8], counters: Option<&Counters>) -> io::Result<()> {
    timeout(Duration::from_secs(10), stream.write_all(data)).await??;
    if let Some(stats) = counters {
        stats.tcp_up.fetch_add(data.len() as u64, Ordering::Relaxed);
    }
    Ok(())
}

// Keep the original ClientHello only until the first server byte, client
// activity, or timeout. Never replay application data, early data or a partial
// handshake. An ordinary EOF is not a reset.
pub(super) async fn first_exchange(
    client: &mut TcpStream,
    upstream: &mut TcpStream,
    guard: &mut Option<Box<dyn Send>>,
    receipt: &mut Receiver<()>,
    counters: Option<&Counters>,
    wait: Duration,
) -> io::Result<()> {
    let mut first = vec![0; 16389];
    let mut byte = [0];
    let mut n = tokio::select! {
        result = upstream.peek(&mut byte) => { result?; return Ok(()); }
        result = client.read(&mut first) => result?,
        _ = tokio::time::sleep(Duration::from_secs(300)) => return Err(io::ErrorKind::TimedOut.into()),
    };
    if n == 0 {
        return Ok(());
    }
    let deadline = tokio::time::Instant::now() + Duration::from_millis(50);
    for _ in 1..64 {
        if tls::record_boundary(&first[..n], 1).is_ok() || n == first.len() {
            break;
        }
        match tokio::time::timeout_at(deadline, client.read(&mut first[n..])).await {
            Err(_) | Ok(Ok(0)) => break,
            Ok(result) => n += result?,
        }
    }
    first.truncate(n);
    let addr = upstream.peer_addr()?;
    send(upstream, &first, counters).await?;
    let Ok(Some(at)) = tls::record_boundary(&first, 1) else {
        return Ok(());
    };
    if n != 5 + usize::from(u16::from_be_bytes([first[3], first[4]])) {
        return Ok(());
    }
    let mut other = [0];
    let response = tokio::select! {
        biased;
        result = client.peek(&mut other) => { result?; return Ok(()); }
        result = upstream.peek(&mut byte) => result,
        _ = tokio::time::sleep(wait) => Err(io::ErrorKind::TimedOut.into()),
    };
    let error = match response {
        Ok(_) => return Ok(()),
        Err(e)
            if matches!(
                e.kind(),
                io::ErrorKind::ConnectionReset | io::ErrorKind::TimedOut
            ) =>
        {
            e
        }
        Err(e) => return Err(e),
    };
    // Finish draining the original hook before reading its acknowledgement.
    if let Some(active) = guard.take() {
        tokio::task::spawn_blocking(move || drop(active)).await?;
    }
    if receipt.try_recv().is_err() {
        return Err(error);
    }
    let fallback: Split = "tlsrec:1+s".parse().expect("fixed TLS plan");
    let records = fallback
        .records(&first, at)
        .ok_or(io::ErrorKind::InvalidData)?;
    let mut next = tokio::select! {
        biased;
        _ = client.peek(&mut other) => return Err(error),
        result = timeout(Duration::from_secs(4), TcpStream::connect(addr)) => result??,
    };
    next.set_nodelay(true)?;
    send(&mut next, &records, counters).await?;
    *upstream = next;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::{net::TcpListener, time::sleep};

    #[derive(Debug, Clone, Copy)]
    enum Event {
        Reset,
        Timeout,
        Reply,
        Eof,
        NewData,
        MissingReceipt,
        Partial,
        Coalesced,
        Cancel,
    }

    async fn pair(listener: &TcpListener) -> (TcpStream, TcpStream) {
        let client = TcpStream::connect(listener.local_addr().unwrap())
            .await
            .unwrap();
        (client, listener.accept().await.unwrap().0)
    }

    async fn scenario(event: Event) {
        let server = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let (mut client, mut proxy) = pair(&server).await;
        let (mut upstream, mut peer) = pair(&server).await;
        let (tx, mut rx) = std::sync::mpsc::channel();
        if !matches!(event, Event::MissingReceipt) {
            tx.send(()).unwrap();
        }
        let mut data = crate::tls::fixture();
        match event {
            Event::Partial => {
                data.pop();
            }
            Event::Coalesced => data.extend_from_slice(b"never resend"),
            _ => {}
        }
        client.write_all(&data).await.unwrap();
        let mut guard: Option<Box<dyn Send>> = Some(Box::new(()));
        let counters = Counters::default();
        let exchange = first_exchange(
            &mut proxy,
            &mut upstream,
            &mut guard,
            &mut rx,
            Some(&counters),
            Duration::from_millis(100),
        );
        let remote = async {
            let mut observed = vec![0; data.len()];
            peer.read_exact(&mut observed).await.unwrap();
            assert_eq!(observed, data);
            match event {
                Event::Reset | Event::MissingReceipt => {
                    socket2::SockRef::from(&peer)
                        .set_linger(Some(Duration::ZERO))
                        .unwrap();
                    drop(peer);
                }
                Event::Reply => peer.write_all(&[21]).await.unwrap(),
                Event::Eof => peer.shutdown().await.unwrap(),
                Event::NewData => client.write_all(b"next").await.unwrap(),
                Event::Cancel => client.shutdown().await.unwrap(),
                Event::Timeout => sleep(Duration::from_millis(160)).await,
                _ => {}
            }
        };
        let (result, _) = tokio::join!(exchange, remote);
        if matches!(event, Event::MissingReceipt) {
            assert_eq!(result.unwrap_err().kind(), io::ErrorKind::ConnectionReset);
        } else {
            result.unwrap();
        }
        if matches!(event, Event::Reset | Event::Timeout) {
            let mut retry = server.accept().await.unwrap().0;
            let mut wire = vec![0; data.len() + 5];
            retry.read_exact(&mut wire).await.unwrap();
            assert_eq!(wire[3..5], [0, 63]);
            assert_eq!(wire[5..68], data[5..68]);
            assert_eq!(wire[68..71], data[..3]);
            assert_eq!(wire[73..], data[68..]);
            assert_eq!(counters.snapshot().tcp_up, (2 * data.len() + 5) as u64);
            retry.write_all(b"ok").await.unwrap();
            let mut echo = [0; 2];
            upstream.read_exact(&mut echo).await.unwrap();
            assert_eq!(&echo, b"ok");
        } else {
            assert_eq!(counters.snapshot().tcp_up, data.len() as u64);
            if matches!(event, Event::Reply) {
                assert_eq!(upstream.read_u8().await.unwrap(), 21);
            }
            if matches!(event, Event::NewData) {
                assert_eq!(proxy.read_u8().await.unwrap(), b'n');
            }
        }
        assert!(
            timeout(Duration::from_millis(15), server.accept())
                .await
                .is_err(),
            "{event:?}"
        );
    }

    #[tokio::test]
    async fn first_response_only_and_no_application_replay() {
        use Event::*;
        for event in [
            Reset,
            Timeout,
            Reply,
            Eof,
            NewData,
            MissingReceipt,
            Partial,
            Coalesced,
            Cancel,
        ] {
            timeout(Duration::from_secs(4), scenario(event))
                .await
                .expect("scenario hung");
        }
    }
}
