use crate::{invalid, normalize, Policy, Split};
use std::{collections::HashSet, fs, io, net::IpAddr, path::Path};

#[derive(Default)]
pub(crate) struct Lists {
    selected: HashSet<String>,
    excluded: HashSet<String>,
    networks: Vec<(IpAddr, u8)>,
}

fn network(raw: &str) -> io::Result<(IpAddr, u8)> {
    let (address, prefix) = raw
        .split_once('/')
        .map_or((raw, None), |(a, p)| (a, Some(p)));
    let ip: IpAddr = address.parse().map_err(|_| invalid())?;
    let width = if ip.is_ipv4() { 32 } else { 128 };
    let bits = match prefix {
        None => width,
        Some(p) if p.bytes().all(|b| b.is_ascii_digit()) => {
            p.parse::<u8>().map_err(|_| invalid())?
        }
        _ => return Err(invalid()),
    };
    if bits == 0 || bits > width {
        return Err(invalid());
    }
    if let IpAddr::V6(v6) = ip {
        if let Some(v4) = v6.to_ipv4_mapped() {
            if bits <= 96 {
                return Err(invalid());
            }
            return Ok((v4.into(), bits - 96));
        }
    }
    Ok((ip, bits))
}

fn contains(base: IpAddr, bits: u8, addr: IpAddr) -> bool {
    match (base, addr.to_canonical()) {
        (IpAddr::V4(a), IpAddr::V4(b)) => {
            (u32::from(a) ^ u32::from(b)).leading_zeros() >= bits.into()
        }
        (IpAddr::V6(a), IpAddr::V6(b)) => {
            (u128::from(a) ^ u128::from(b)).leading_zeros() >= bits.into()
        }
        _ => false,
    }
}

fn read_list(
    dir: &Path,
    file: &str,
    placeholder: &str,
    mut add: impl FnMut(&str) -> io::Result<()>,
) -> io::Result<()> {
    let text = fs::read_to_string(dir.join(file))
        .map_err(|e| io::Error::new(e.kind(), format!("{file}: {e}")))?;
    for (i, line) in text.trim_start_matches('\u{feff}').lines().enumerate() {
        let rule = line.split('#').next().unwrap().trim();
        if rule.is_empty() || rule == placeholder {
            continue;
        }
        add(rule).map_err(|_| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                format!("{file}: invalid entry at line {}", i + 1),
            )
        })?;
    }
    Ok(())
}

impl Lists {
    fn load(dir: &Path) -> io::Result<Self> {
        let mut lists = Self::default();
        for (file, set) in [
            ("list-general-user.txt", &mut lists.selected),
            ("list-exclude-user.txt", &mut lists.excluded),
        ] {
            read_list(dir, file, "domain.example.abc", |raw| {
                let name = normalize(raw)?;
                if name.parse::<IpAddr>().is_ok() {
                    return Err(invalid());
                }
                set.insert(name);
                Ok(())
            })?;
        }
        read_list(dir, "ipset-exclude-user.txt", "203.0.113.113/32", |raw| {
            lists.networks.push(network(raw)?);
            Ok(())
        })?;
        Ok(lists)
    }

    pub(crate) fn applies(&self, mut host: &str, address: Option<IpAddr>) -> bool {
        if host.parse::<IpAddr>().is_ok() {
            return false;
        }
        let mut selected = false;
        loop {
            if self.excluded.contains(host) {
                return false;
            }
            selected |= self.selected.contains(host);
            match host.split_once('.') {
                Some((_, parent)) => host = parent,
                None => break,
            }
        }
        selected
            && !address.is_some_and(|ip| {
                self.networks
                    .iter()
                    .any(|&(base, bits)| contains(base, bits, ip))
            })
    }
}

impl Policy {
    /// Read all three normalized user files from the Windows lists directory.
    pub fn with_windows_lists(mut self, dir: impl AsRef<Path>) -> io::Result<Self> {
        self.lists = Some(std::sync::Arc::new(Lists::load(dir.as_ref())?));
        Ok(self)
    }

    /// Select a plan after the caller has checked block rules for host and address.
    pub fn plan_for(&self, host: &str, address: Option<IpAddr>, plan: Split) -> io::Result<Split> {
        let name = normalize(host)?;
        if self
            .lists
            .as_ref()
            .is_some_and(|l| !l.applies(&name, address))
        {
            return Ok(Split::default());
        }
        Ok(plan)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn prefixes() {
        for raw in ["192.0.2.9/24", "2001:db8::1/64", "::ffff:192.0.2.9/120"] {
            let (base, bits) = network(raw).unwrap();
            let (inside, outside) = if base.is_ipv4() {
                ("::ffff:192.0.2.255", "192.0.3.0")
            } else {
                ("2001:db8::ffff", "2001:db8:0:1::")
            };
            assert!(contains(base, bits, inside.parse().unwrap()));
            assert!(!contains(base, bits, outside.parse().unwrap()));
        }
        for raw in [
            "1.2.3.4/0",
            "::/0",
            "::/129",
            "1.2.3.4/33",
            "::/",
            "::/+1",
            "bad",
        ] {
            assert!(network(raw).is_err());
        }
    }
    #[test]
    fn resolved_exclusion() {
        let mut lists = Lists::default();
        lists.selected.insert("example.org".into());
        lists.networks.push(network("192.0.2.0/24").unwrap());
        assert!(lists.applies("a.example.org", Some("192.0.3.1".parse().unwrap())));
        assert!(!lists.applies("a.example.org", Some("192.0.2.1".parse().unwrap())));
        assert!(!lists.applies("notexample.org", None));
        lists.excluded.insert("a.example.org".into());
        assert!(!lists.applies("sub.a.example.org", None));
    }
}
