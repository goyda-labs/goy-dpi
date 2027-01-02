//! Optional first-pair scheduling for QUIC v1/v2. Packet contents stay opaque.
use std::{
    io,
    net::SocketAddr,
    time::{Duration, Instant},
};

use tokio::net::UdpSocket;

const WINDOW: Duration = Duration::from_millis(1);
const MAX_FLOWS: usize = 64;

// Version, DCID and SCID (including their length fields).
fn initial(d: &[u8]) -> Option<&[u8]> {
    if d.len() < 1200 {
        return None;
    }
    match (d[0] >> 4, &d[1..5]) {
        (0xc, [0, 0, 0, 1]) | (0xd, [0x6b, 0x33, 0x43, 0xcf]) => {}
        _ => return None,
    }
    let dcid = usize::from(d[5]);
    if !(8..=20).contains(&dcid) {
        return None;
    }
    let scid = usize::from(d[6 + dcid]);
    if scid > 20 {
        return None;
    }
    let end = 7 + dcid + scid;
    let mut fields = &d[end..];
    let token = varint(&mut fields)?;
    fields = fields.get(token..)?;
    let len = varint(&mut fields)?;
    if len < 17 || len > fields.len() {
        return None;
    }
    Some(&d[1..end])
}

fn varint(fields: &mut &[u8]) -> Option<usize> {
    let bytes = 1usize << (fields.first()? >> 6);
    let (value, rest) = fields.split_at_checked(bytes)?;
    *fields = rest;
    let mut n = u64::from(value[0] & 63);
    for b in &value[1..] {
        n = (n << 8) | u64::from(*b);
    }
    n.try_into().ok()
}

#[derive(Default)]
pub(super) struct Pair {
    #[cfg(feature = "udp-profile")]
    pub read_at: Option<Instant>,
    seen: Vec<(SocketAddr, Vec<u8>)>,
    buffer: Vec<u8>,
    queued: Option<(usize, SocketAddr)>,
}

impl Pair {
    pub fn has_queued(&self) -> bool {
        self.queued.is_some()
    }

    pub fn receive(
        &mut self,
        local: &UdpSocket,
        buf: &mut [u8],
    ) -> io::Result<(usize, SocketAddr)> {
        if let Some((n, from)) = self.queued.take() {
            buf[..n].copy_from_slice(&self.buffer[..n]);
            Ok((n, from))
        } else {
            local.try_recv_from(buf)
        }
    }

    pub async fn schedule(
        &mut self,
        local: &UdpSocket,
        from: SocketAddr,
        dest: SocketAddr,
        first: &[u8],
        start: usize,
        wait: bool,
    ) -> io::Result<Option<&[u8]>> {
        let Some(id) = initial(&first[start..]) else {
            return Ok(None);
        };
        if self.seen.len() >= MAX_FLOWS
            || self
                .seen
                .iter()
                .any(|(addr, key)| *addr == dest && key == id)
        {
            return Ok(None);
        }
        self.seen.push((dest, id.to_vec()));
        self.buffer.resize(65536, 0);
        let now = Instant::now();
        let second = loop {
            match local.try_recv_from(&mut self.buffer) {
                Err(e) if wait && e.kind() == io::ErrorKind::WouldBlock && now.elapsed() < WINDOW => {
                    tokio::task::yield_now().await;
                    if now.elapsed() >= WINDOW {
                        break Err(e);
                    }
                }
                result => break result,
            }
        };
        let on_time = now.elapsed() <= WINDOW;

        match second {
            Ok((n, src)) => {
                #[cfg(feature = "udp-profile")]
                { self.read_at = Some(Instant::now()); }
                let d = &self.buffer[..n];
                if on_time
                    && src == from
                    && d.starts_with(&first[..start])
                    && initial(&d[start..]) == Some(id)
                {
                    return Ok(Some(&d[start..]));
                }
                // A different datagram must pass through the normal policy checks.
                self.queued = Some((n, src));
            }
            Err(e) if super::udp::transient(&e) => {}
            Err(e) => return Err(e),
        }
        Ok(None)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn unrelated_datagrams_are_queued() {
        let local = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let other = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = other.local_addr().unwrap();
        let mut d = vec![0u8; 1200];
        d[0] = 0xc0;
        d[4] = 1;
        d[5] = 8;
        d[16] = 0x44;
        d[17] = 0x9e;
        let mut pair = Pair::default();
        other
            .send_to(b"ordinary", local.local_addr().unwrap())
            .await
            .unwrap();
        local.readable().await.unwrap();
        assert!(pair
            .schedule(&local, addr, addr, &d, 0, true)
            .await
            .unwrap()
            .is_none());
        let mut out = [0; 65536];
        assert_eq!(pair.receive(&local, &mut out).unwrap(), (8, addr));
        assert_eq!(&out[..8], b"ordinary");
        d[7] = 1;
        assert!(pair
            .schedule(&local, addr, addr, &d, 0, true)
            .await
            .unwrap()
            .is_none());

        assert!(pair.queued.is_none());
        assert_eq!(pair.seen.len(), 2);
    }

    #[tokio::test]
    async fn auto_only_uses_an_already_queued_matching_pair() {
        let local = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let other = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = other.local_addr().unwrap();
        let mut d = vec![0u8; 1200];
        d[0] = 0xc0;
        d[4] = 1;
        d[5] = 8;
        d[16] = 0x44;
        d[17] = 0x9e;
        let mut pair = Pair::default();
        for matching in [true, false] {
            d[6] += 1;
            let mut next = d.clone();
            next[7] = u8::from(!matching);
            next[1199] = 1;
            other.send_to(&next, local.local_addr().unwrap()).await.unwrap();
            // Readiness alone may still refer to the previous datagram.
            let mut probe = [0; 1200];
            assert_eq!(local.peek_from(&mut probe).await.unwrap(), (next.len(), addr));
            assert_eq!(probe.as_slice(), next);
            let second = pair.schedule(&local, addr, addr, &d, 0, false).await.unwrap();
            assert_eq!(second, matching.then_some(next.as_slice()));
            assert_eq!(pair.has_queued(), !matching);
        }
    }

    #[tokio::test]
    async fn full_table_does_not_consume_the_next_datagram() {
        let local = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let other = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = other.local_addr().unwrap();
        let mut d = vec![0u8; 1200];
        d[0] = 0xc0;
        d[4] = 1;
        d[5] = 8;
        d[16] = 0x44;
        d[17] = 0x9e;
        let mut pair = Pair::default();
        for cid in 1..=65 {
            d[6] = cid;
            other.send_to(&d, local.local_addr().unwrap()).await.unwrap();
            let mut probe = [0; 1200];
            local.peek_from(&mut probe).await.unwrap();
            let next = pair.schedule(&local, addr, addr, &d, 0, false).await.unwrap();
            assert_eq!(next.is_some(), cid <= 64);
        }
        let mut buffer = [0; 1200];
        assert_eq!(pair.receive(&local, &mut buffer).unwrap(), (1200, addr));
        assert_eq!(buffer.as_slice(), d);
        assert_eq!(pair.seen.len(), 64);
    }

    #[test]
    fn bounded_public_headers() {
        let mut d = vec![0u8; 1200];
        d[0] = 0xc0;
        d[4] = 1;
        d[5] = 8;
        d[16] = 0x44;
        d[17] = 0x9e;
        assert!(initial(&d).is_some());
        for i in 0..1200 {
            assert!(initial(&d[..i]).is_none());
        }
        d[0] = 0xd0;
        assert!(initial(&d).is_none());
        d[1..5].copy_from_slice(&[0x6b, 0x33, 0x43, 0xcf]);
        assert!(initial(&d).is_some());
        d[15] = 0xff;
        assert!(initial(&d).is_none());
    }
}
