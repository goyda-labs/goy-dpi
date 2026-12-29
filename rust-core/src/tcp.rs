//! Duplex TCP forwarding. One future per direction, owned by the session.
use crate::{auto::Prefix, Split};
use std::{io, time::Duration};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    net::TcpStream,
    time::{timeout, timeout_at, Instant},
};

async fn pump(
    mut src: impl AsyncRead + Unpin,
    mut dst: impl AsyncWrite + Unpin,
    split: &Split,
    mut observe: Option<&mut Prefix>,
    idle: Duration,
) -> io::Result<()> {
    let mut scan = !split.enabled();
    let mut buf = vec![
        0;
        if split.dynamic() {
            crate::tls::MAX_WIRE
        } else {
            4096
        }
    ];
    let mut n = 0;
    let mut deadline = Instant::now() + idle;
    if split.dynamic() {
        for attempt in 0..64 {
            if n == buf.len() || Instant::now() >= deadline {
                break;
            }
            let size = match timeout_at(deadline, src.read(&mut buf[n..])).await {
                Err(_) if n > 0 => break,
                other => other??,
            };
            if size == 0 {
                break;
            }
            if let Some(prefix) = observe.as_deref_mut() {
                prefix.record(&buf[n..n + size], &mut scan);
            }
            n += size;
            if let Ok(point) = split.offset(&buf[..n]) {
                if let Some(at) = point {
                    timeout(idle, dst.write_all(&buf[..at])).await??;
                    timeout(idle, dst.write_all(&buf[at..n])).await??;
                    if let Some(prefix) = observe.as_deref_mut() {
                        prefix.sni = true;
                    }
                    n = 0;
                }
                break;
            }
            if attempt == 0 {
                deadline = Instant::now() + Duration::from_millis(50);
            }
        }
        if n > 0 {
            timeout(idle, dst.write_all(&buf[..n])).await??;
        }
    }
    #[cfg(feature = "tcp-profile")]
    let mut stats = crate::profile::Profile::default();
    let capacity = 65536;
    #[cfg(feature = "tcp-profile")]
    let capacity = crate::profile::kib("PROFILE_COPY", capacity / 1024);
    let mut points = split.points().iter().copied();
    let mut next = points.next();
    let mut offset = 0;
    loop {
        let size = next.map_or(buf.len(), |at| (at - offset).min(buf.len()));
        #[cfg(feature = "tcp-profile")]
        let started = std::time::Instant::now();
        let n = timeout(idle, src.read(&mut buf[..size])).await??;
        #[cfg(feature = "tcp-profile")]
        stats.read(started, n);
        if n == 0 {
            return dst.shutdown().await;
        }
        if let Some(prefix) = observe.as_deref_mut() {
            prefix.record(&buf[..n], &mut scan);
        }
        #[cfg(feature = "tcp-profile")]
        let started = std::time::Instant::now();
        timeout(idle, dst.write_all(&buf[..n])).await??;
        #[cfg(feature = "tcp-profile")]
        stats.write(started);
        if let Some(at) = next {
            offset += n;
            if offset == at {
                next = points.next();
            }
        }
        if n == buf.len() && n < capacity {
            buf.resize(capacity, 0);
        }
    }
}

pub(super) async fn transfer(
    client: &mut TcpStream,
    upstream: &mut TcpStream,
    split: &Split,
    observe: bool,
    probe: bool,
) -> (Prefix, Prefix) {
    let idle = Duration::from_secs(if probe { 12 } else { 300 });
    #[cfg(feature = "tcp-profile")]
    for sock in [&*client, &*upstream] {
        let socket = socket2::SockRef::from(sock);
        if std::env::var_os("PROFILE_SEND").is_some() {
            socket
                .set_send_buffer_size(crate::profile::kib("PROFILE_SEND", 64))
                .unwrap();
        }
        if std::env::var_os("PROFILE_RECV").is_some() {
            socket
                .set_recv_buffer_size(crate::profile::kib("PROFILE_RECV", 64))
                .unwrap();
        }
    }
    let (cr, cw) = client.split();
    let (ur, uw) = upstream.split();
    let (mut sent, mut received) = (Prefix::default(), Prefix::default());
    {
        let direct = Split::default();
        let upload = pump(cr, uw, split, observe.then_some(&mut sent), idle);
        let download = pump(ur, cw, &direct, observe.then_some(&mut received), idle);
        tokio::pin!(upload, download);
        // Keep the other direction alive after a clean half-close. Diagnostic
        // clients instead close the tunnel as soon as curl exits.
        tokio::select! {
            result=&mut upload => if result.is_ok() && !probe {let _=download.await;},
            result=&mut download => if result.is_ok() {let _=upload.await;},
        }
    }
    (sent, received)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        pin::Pin,
        task::{Context, Poll},
    };

    #[derive(Default)]
    struct Capture(Vec<Vec<u8>>);
    impl AsyncWrite for Capture {
        fn poll_write(
            mut self: Pin<&mut Self>,
            _: &mut Context<'_>,
            data: &[u8],
        ) -> Poll<io::Result<usize>> {
            self.0.push(data.to_vec());
            Poll::Ready(Ok(data.len()))
        }
        fn poll_flush(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
            Poll::Ready(Ok(()))
        }
        fn poll_shutdown(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
            Poll::Ready(Ok(()))
        }
    }
    impl std::io::Write for Capture {
        fn write(&mut self, data: &[u8]) -> io::Result<usize> {
            self.0.push(data.to_vec());
            Ok(data.len())
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    #[tokio::test]
    async fn matches_stream_plans() {
        let data = crate::tls::fixture();
        for plan in [
            "direct",
            "split:1",
            "split:2",
            "split:3,7",
            "split:tls",
            "split:sni",
            "split:mid-sni",
        ] {
            let split: Split = plan.parse().unwrap();
            let mut expected = Capture::default();
            split.forward(&mut data.as_slice(), &mut expected).unwrap();
            let mut actual = Capture::default();
            let mut prefix = Prefix::default();
            pump(
                data.as_slice(),
                &mut actual,
                &split,
                Some(&mut prefix),
                Duration::from_secs(2),
            )
            .await
            .unwrap();
            assert_eq!(actual.0, expected.0, "{plan}");
            assert_eq!(prefix.bytes(), &data[..6]);
            assert_eq!(prefix.sni, split.dynamic() || !split.enabled());
        }
    }

    #[tokio::test]
    async fn fragmented_input_and_incomplete_header() {
        let data = crate::tls::fixture();
        let split: Split = "split:mid-sni".parse().unwrap();
        let (mut writer, reader) = tokio::io::duplex(16);
        let mut actual = Capture::default();
        let mut prefix = Prefix::default();
        let idle = Duration::from_secs(2);
        let ((), result) = tokio::join!(
            async {
                writer.write_all(&data).await.unwrap();
                writer.shutdown().await.unwrap();
            },
            pump(reader, &mut actual, &split, Some(&mut prefix), idle)
        );
        result.unwrap();
        assert_eq!(actual.0.concat(), data);
        assert!(prefix.sni);

        let (mut writer, reader) = tokio::io::duplex(16);
        let (dst, mut peer) = tokio::io::duplex(16);
        let ((), result) = tokio::join!(
            async {
                writer.write_all(&data[..3]).await.unwrap();
                let mut bytes = [0; 3];
                timeout(Duration::from_secs(1), peer.read_exact(&mut bytes))
                    .await
                    .unwrap()
                    .unwrap();
                assert_eq!(bytes, data[..3]);
                writer.shutdown().await.unwrap();
            },
            pump(reader, dst, &split, None, idle)
        );
        result.unwrap();
    }
}
