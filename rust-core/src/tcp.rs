//! Duplex TCP forwarding. One future per direction, owned by the session.
use crate::{auto::Prefix, Split};
use std::{io, time::Duration};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    net::TcpStream,
    time::{timeout, timeout_at, Instant},
};

// Grow only directions that filled the small initial buffer. Hold the
// budget until both halves close, including a long-lived half-close.
fn capacity(
    _src: &tokio::net::tcp::ReadHalf<'_>,
    _dst: &tokio::net::tcp::WriteHalf<'_>,
    _lease: &mut Option<tokio::sync::SemaphorePermit<'static>>,
) -> usize {
    #[cfg(feature = "tcp-profile")]
    return crate::profile::kib("PROFILE_COPY", 64);

    #[cfg(all(windows, not(feature = "tcp-profile")))]
    {
        static BULK: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(16);
        if let Ok(permit) = BULK.try_acquire() {
            *_lease = Some(permit);
            let input = socket2::SockRef::from(_src.as_ref());
            let output = socket2::SockRef::from(_dst.as_ref());
            const WINDOW: usize = 512 * 1024;
            if input.recv_buffer_size().is_ok_and(|n| n < WINDOW) {
                let _ = input.set_recv_buffer_size(WINDOW);
            }
            if output.send_buffer_size().is_ok_and(|n| n < WINDOW) {
                let _ = output.set_send_buffer_size(WINDOW);
            }
            return 256 * 1024;
        }
    }
    #[cfg(not(feature = "tcp-profile"))]
    65536
}

// Keep a single timer per direction. Fast operations do not touch the timer
// wheel. An early wake from an older operation only rearms the timer.
async fn with_idle<T>(
    mut alarm: std::pin::Pin<&mut tokio::time::Sleep>,
    idle: Duration,
    operation: impl std::future::Future<Output = io::Result<T>>,
) -> io::Result<T> {
    use std::{
        future::{poll_fn, Future},
        task::Poll,
    };
    tokio::pin!(operation);
    let mut deadline = None;
    poll_fn(|cx| {
        if let Poll::Ready(value) = operation.as_mut().poll(cx) {
            return Poll::Ready(value);
        }
        let end = *deadline.get_or_insert_with(|| Instant::now() + idle);
        while alarm.as_mut().poll(cx).is_ready() {
            if Instant::now() >= end {
                return Poll::Ready(Err(io::ErrorKind::TimedOut.into()));
            }
            alarm.as_mut().reset(end);
        }
        Poll::Pending
    })
    .await
}

// Only the first full, unfragmented ClientHello is eligible. If the first read
// has an incomplete record or contains extra bytes, keep the normal timeout.
fn complete_hello(data: &[u8]) -> bool {
    data.len() >= 9
        && data.len() == 5 + usize::from(u16::from_be_bytes([data[3], data[4]]))
        && matches!(crate::tls::record_boundary(data, crate::tls::Boundary::Offset(1)), Ok(Some(_)))
}

enum First<'a> {
    Upload(&'a tokio::sync::Notify),
    Download(&'a tokio::sync::Notify, Duration),
}

fn arm_first_response(first: &mut Option<First<'_>>, observe: Option<&mut Prefix>, data: &[u8]) {
    if let Some(First::Upload(ready)) = first.take() {
        if complete_hello(data) {
            if let Some(prefix) = observe {
                prefix.first_at = Some(std::time::Instant::now());
            }
            ready.notify_one();
        }
    }
}

async fn pump<R: AsyncRead + Unpin, W: AsyncWrite + Unpin>(
    mut src: R,
    mut dst: W,
    split: &Split,
    mut observe: Option<&mut Prefix>,
    mut first: Option<First<'_>>,
    idle: Duration,
    grow: impl FnOnce(&R, &W) -> usize,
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
            if let Ok((point, distinct_sld)) = split.offset(&buf[..n]) {
                if let Some(at) = point {
                    let http_wire = split.expanded_http(&buf[..n], at);
                    let http_edit = if http_wire.is_some() {
                        Some(true)
                    } else {
                        split.prepare_http(&mut buf[..n], at)
                    };
                    if let Some(wire) = http_wire {
                        timeout(idle, dst.write_all(&wire)).await??;
                    } else if http_edit.is_some() {
                        timeout(idle, dst.write_all(&buf[..n])).await??;
                    } else if let Some(pause) = split.http_head_pause() {
                        timeout(idle, async {
                            dst.write_all(&buf[..at]).await?;
                            dst.flush().await?;
                            tokio::time::sleep(pause).await;
                            dst.write_all(&buf[at..n]).await
                        }).await??;
                    } else if let Some(records) = split.records(&buf[..n], at) {
                        timeout(idle, dst.write_all(&records)).await??;
                        if let Some(prefix) = observe.as_deref_mut() {
                            if let Some(range) = crate::tls::sni(&buf[..n]) {
                                let name = &buf[range];
                                if let Some(first) = name.iter().position(|b| *b == b'.') {
                                    let last = name.iter().rev().take_while(|&&b| b != b'.').count();
                                    // Both cuts must be distinct from each other and offsets 1 and 3.
                                    let edges = crate::tls::penultimate(name)
                                        .is_some_and(|label| label.start >= 3 && label.len() >= 3);
                                    prefix.labels = Some((first, last, edges));
                                }
                            }
                        }
                    } else {
                        let mut start = 0;
                        for end in split.cuts(at, &buf[..n]) {
                            timeout(idle, dst.write_all(&buf[start..end])).await??;
                            start = end;
                        }
                        timeout(idle, dst.write_all(&buf[at..n])).await??;
                    }
                    if let Some(prefix) = observe.as_deref_mut() {
                        prefix.http_request = split.is_http();
                        prefix.http_effective = prefix.http_request && http_edit.unwrap_or(true);
                        prefix.sni = !prefix.http_request;
                        prefix.distinct_sld = distinct_sld;
                    }
                    // Dynamic record plans consume the hello before the regular pump.
                    arm_first_response(&mut first, observe.as_deref_mut(), &buf[..n]);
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
    let mut grow = Some(grow);
    let alarm = tokio::time::sleep(idle);
    tokio::pin!(alarm);
    let mut points = split.points().iter().copied();
    let mut next = points.next();
    let mut offset = 0;
    loop {
        let size = next.map_or(buf.len(), |at| (at - offset).min(buf.len()));
        #[cfg(feature = "tcp-profile")]
        let started = std::time::Instant::now();
        let read = with_idle(alarm.as_mut(), idle, src.read(&mut buf[..size]));
        let n = if let Some(First::Download(ready, limit)) = first {
            first = None;
            tokio::select! {
                biased;
                result = read => {
                    let n = result?;
                    if n > 0 {
                        if let Some(prefix) = observe.as_deref_mut() {
                            prefix.first_at = Some(std::time::Instant::now());
                        }
                    }
                    n
                },
                _ = async {
                    ready.notified().await;
                    tokio::time::sleep(limit).await;
                } => {
                    if let Some(prefix) = observe.as_deref_mut() {
                        prefix.cold_timeout = true;
                    }
                    return Err(io::ErrorKind::TimedOut.into());
                }
            }
        } else {
            let result = read.await;
            if matches!(result, Ok(0) | Err(_)) {
                if let Some(prefix) = observe.as_deref_mut() {
                    prefix.input_ended = true;
                    prefix.reset = matches!(&result, Err(e) if e.kind() == io::ErrorKind::ConnectionReset);
                }
            }
            result?
        };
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
        with_idle(alarm.as_mut(), idle, dst.write_all(&buf[..n])).await?;
        #[cfg(feature = "tcp-profile")]
        stats.write(started);
        arm_first_response(&mut first, observe.as_deref_mut(), &buf[..n]);
        if let Some(at) = next {
            offset += n;
            if offset == at {
                next = points.next();
            }
        }
        if n == buf.len() {
            if let Some(resize) = grow.take() {
                buf.resize(resize(&src, &dst).max(n), 0);
            }
        }
    }
}

use std::{pin::Pin, sync::atomic::{AtomicU64, Ordering}, task::{Context, Poll}};

struct Meter<'a, W>(W, Option<&'a AtomicU64>);

impl<W: AsyncWrite + Unpin> AsyncWrite for Meter<'_, W> {
    fn poll_write(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &[u8]) -> Poll<io::Result<usize>> {
        let result = Pin::new(&mut self.0).poll_write(cx, buf);
        if let (Poll::Ready(Ok(n)), Some(counter)) = (&result, self.1) {
            counter.fetch_add(*n as u64, Ordering::Relaxed);
        }
        result
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.0).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.0).poll_shutdown(cx)
    }
}

pub(super) async fn transfer(
    client: &mut TcpStream,
    upstream: &mut TcpStream,
    split: &Split,
    upload_prefix: Option<Prefix>,
    probe: bool,
    cold: Option<Duration>,
    counters: Option<&crate::stats::Counters>,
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
    let (mut up, mut down) = (None, None);
    let (cr, cw) = client.split();
    let (ur, uw) = upstream.split();
    let observe = upload_prefix.is_some();
    let (mut sent, mut received) = (upload_prefix.unwrap_or_default(), Prefix::default());
    {
        let direct = Split::default();
        let uw = Meter(uw, counters.map(|c| &c.tcp_up));
        let cw = Meter(cw, counters.map(|c| &c.tcp_down));
        let ready = tokio::sync::Notify::new();
        let upload = pump(cr, uw, split, observe.then_some(&mut sent),
            cold.map(|_| First::Upload(&ready)), idle, |r, w| {
            capacity(r, &w.0, &mut up)
        });
        let download = pump(
            ur,
            cw,
            &direct,
            observe.then_some(&mut received),
            cold.map(|limit| First::Download(&ready, limit)),
            idle,
            |r, w| capacity(r, &w.0, &mut down),
        );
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

    #[test]
    fn timer_requires_exactly_one_complete_named_hello() {
        let mut data = crate::tls::fixture();
        for n in 0..data.len() {
            assert!(!complete_hello(&data[..n]));
        }
        assert!(complete_hello(&data));
        data.push(23);
        assert!(!complete_hello(&data));
    }

    #[tokio::test]
    async fn first_response_disarms_deadline_and_silence_is_reported() {
        for respond in [true, false] {
            let ready = tokio::sync::Notify::new();
            let (mut peer, reader) = tokio::io::duplex(16);
            let mut prefix = Prefix::default();
            let mut output = Vec::new();
            let plan = Split::default();
            let limit = Duration::from_millis(10);
            if respond {
                peer.write_all(&[22]).await.unwrap();
            }
            ready.notify_one();
            let ((), result) = tokio::join!(
                async {
                    tokio::time::sleep(limit * 3).await;
                    if respond {
                        peer.write_all(&[3]).await.unwrap();
                        peer.shutdown().await.unwrap();
                    }
                },
                async {
                    // A clean EOF after the second byte completes the relay.
                    pump(reader, &mut output, &plan, Some(&mut prefix),
                         Some(First::Download(&ready, limit)), Duration::from_secs(2),
                         |_, _| 4096).await
                }
            );
            assert_eq!(prefix.cold_timeout, !respond);
            if respond {
                result.unwrap();
                assert_eq!(output, [22, 3]);
            } else {
                assert_eq!(result.unwrap_err().kind(), io::ErrorKind::TimedOut);
            }
        }
    }

    #[tokio::test]
    async fn stale_alarm_does_not_expire_a_new_read() {
        let idle = Duration::from_millis(20);
        let alarm = tokio::time::sleep(Duration::ZERO);
        tokio::pin!(alarm);
        alarm.as_mut().await;
        let start = Instant::now();
        let err = timeout(
            Duration::from_secs(2),
            with_idle(
                alarm.as_mut(),
                idle,
                std::future::pending::<io::Result<()>>(),
            ),
        )
        .await
        .unwrap()
        .unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::TimedOut);
        assert!(start.elapsed() >= idle);
        let result = with_idle(alarm.as_mut(), idle, async { Ok(42) })
            .await
            .unwrap();
        assert_eq!(result, 42);
    }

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
    async fn http_plans_preserve_body_and_split_at_exact_offsets() {
        let request = b"HEAD / HTTP/1.1\r\nHost: example.org\r\n\r\nHost: keep";
        for (name, cut) in [
            ("http:split-method", Some(1)),
            ("http:split-host", Some(28)),
            ("http:pace-head", Some(b"HEAD / HTTP/1.1\r\n".len())),
            ("http:lower-host", None),
        ] {
            let split: Split = name.parse().unwrap();
            assert_eq!(split.to_string(), name);
            let mut sync = Capture::default();
            split.forward(&mut request.as_slice(), &mut sync).unwrap();
            let mut out = Capture::default();
            let mut prefix = Prefix::default();
            let start = Instant::now();
            pump(request.as_slice(), &mut out, &split, Some(&mut prefix), None,
                Duration::from_secs(2), |_, _| 65536).await.unwrap();
            assert!(prefix.http_request && prefix.http_effective && !prefix.sni);
            if let Some(pause) = split.http_head_pause() {
                assert!(start.elapsed() >= pause);
            }
            assert_eq!(out.0, sync.0);
            if let Some(at) = cut {
                assert_eq!(out.0, [&request[..at], &request[at..]]);
            } else {
                assert_eq!(out.0.concat(), b"HEAD / HTTP/1.1\r\nhost: example.org\r\n\r\nHost: keep");
            }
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
            "split:sni,mid-sni",
            "split:mid-sld",
            "split:2,7,11,24,mid-sld",
            "split:1,5,sni",
            "split:5,sni",
            "split:1,5,mid-sni",
            "split:5,mid-sni",
            "split:1,5,mid-sld",
            "split:5,mid-sld",
            "split:1,sni",
            "split:1,mid-sni",
            "split:1,mid-sld",
            "tlsrec:1+s",
            "tlsrec:3+s",
            "tlsrec:1+s,3+s,8+s",
            "tlsrec:end-8,end-3,end-1",
            "tlsrec:end-2",
            "tlsrec:sni-start",
            "tlsrec:sni-length",
            "tlsrec:sni-type",
            "tlsrec:sni-list",
            "tlsrec:extension-length",
            "tlsrec:extension-start",
            "tlsrec:suites",
            "tlsrec:extensions",
            "tlsrec:session-id",
            "tlsrec:compression",
            "tlsrec:hello-body",
            "tlsrec:body-sni",
            "tlsrec:body-mid-sni",
            "tlsrec:body-sni-length",
            "tlsrec:body-extension-start",
            "tlsrec:body-sni-list",
            "tlsrec:body-extension-length",
            "tlsrec:body-sni-type",
            "tlsrec:body-extensions",
            "tlsrec:body-suites",
            "tlsrec:body-compression",
            "tlsrec:random",
            "tlsrec:first-dot",
            "tlsrec:last-dot",
            "tlsrec:mid-first-label",
            "tlsrec:sld-head",
            "tlsrec:first-tail",
            "tlsrec:last-head",
            "tlsrec:sld-tail",
            "tlsrec:mid-last-label",
            "tlsrec:first-label",
            "tlsrec:last-label",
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
                None,
                Duration::from_secs(2),
                |_, _| 65536,
            )
            .await
            .unwrap();
            assert_eq!(actual.0, expected.0, "{plan}");
            assert_eq!(prefix.bytes(), &data[..6]);
            assert_eq!(prefix.distinct_sld, matches!(plan, "split:mid-sni" | "split:1,mid-sni" | "split:5,mid-sni" | "split:1,5,mid-sni"));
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
            pump(
                reader,
                &mut actual,
                &split,
                Some(&mut prefix),
                None,
                idle,
                |_, _| 65536
            )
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
            pump(reader, dst, &split, None, None, idle, |_, _| 65536)
        );
        result.unwrap();
    }
}
