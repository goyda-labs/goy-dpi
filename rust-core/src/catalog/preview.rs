//! Ordered selection for a limited subset of zapret command lines.
use super::{compatible_launcher, compile, launcher_path};
use std::ops::RangeInclusive;

#[derive(Debug)]
struct Rule {
    ports: Vec<PortFilter>,
    plan: String,
    split: crate::Split,
}

#[derive(Debug)]
pub struct Preview(Vec<Rule>);

fn port(s: &str) -> Result<u16, &'static str> {
    if !s.bytes().all(|b| b.is_ascii_digit()) {
        return Err("invalid port");
    }
    s.parse().ok().filter(|n| *n != 0).ok_or("invalid port")
}

#[derive(Debug)]
struct PortFilter {
    span: RangeInclusive<u16>,
    inverted: bool,
}

impl PortFilter {
    fn matches(&self, port: u16) -> bool {
        self.span.contains(&port) != self.inverted
    }
}

fn range(s: &str) -> Result<PortFilter, &'static str> {
    if s == "*" {
        return Ok(PortFilter { span: 1..=u16::MAX, inverted: false });
    }
    let inverted = s.starts_with('~');
    let s = s.strip_prefix('~').unwrap_or(s);
    let (a, b) = s.split_once('-').unwrap_or((s, s));
    let (a, b) = (port(a)?, port(b)?);
    if a > b {
        return Err("reversed range");
    }
    Ok(PortFilter { span: a..=b, inverted })
}

impl Preview {
    /// Parse the entire logical command before exposing any match.
    pub fn parse(command: &str) -> Result<Self, String> {
        if command.len() > 16384 || command.contains(['\n', '\r']) {
            return Err("expected one command up to 16 KiB".into());
        }
        let mut words: Vec<_> = command.split_whitespace().collect();
        if let Some(first) = words.first_mut() {
            *first = launcher_path(first);
        }
        let mut rules = Vec::new();
        let mut dialect = None;
        for (i, block) in words.split(|w| *w == "--new").enumerate() {
            let error = |why: &str| format!("block {}: {why}", i + 1);
            if i >= 128 || block.is_empty() {
                return Err(error("empty block or too many blocks"));
            }
            let mut ports = None;
            let mut args = Vec::new();
            for (j, &word) in block.iter().enumerate() {
                if let Some(value) = word.strip_prefix("--filter-tcp=") {
                    if ports.is_some() {
                        return Err(error("duplicate filter"));
                    }
                    ports = Some(value.split(',').map(range).collect::<Result<Vec<_>, _>>().map_err(error)?);
                } else {
                    if (i != 0 || j != 0) && !word.starts_with('-') {
                        return Err(error("unexpected positional argument"));
                    }
                    args.push(word);
                }
            }
            let (kind, plan) = compile(&args, true).map_err(error)?;
            if !matches!(kind, "zapret" | "zapret2") || !compatible_launcher(&args, kind)
                || dialect.is_some_and(|d| d != kind)
            {
                return Err(error("unsupported or mixed dialect"));
            }
            dialect = Some(kind);
            let split = plan.parse().map_err(error)?;
            rules.push(Rule { ports: ports.unwrap_or_default(), plan, split });
        }
        Ok(Self(rules))
    }

    pub(crate) fn select(&self, port: u16) -> crate::Split {
        self.matches(port).next()
            .map(|(index, _)| self.0[index - 1].split.clone())
            .unwrap_or_default()
    }

    /// One-based block numbers in source order. The first match wins.
    pub fn matches(&self, port: u16) -> impl Iterator<Item = (usize, &str)> {
        self.0.iter().enumerate().filter_map(move |(i, rule)| {
            (port != 0 && (rule.ports.is_empty() || rule.ports.iter().any(|r| r.matches(port))))
                .then_some((i + 1, rule.plan.as_str()))
        })
    }
}

pub fn preview(command: &str, target: &str) -> Result<String, String> {
    Preview::parse(command)?.report(target)
}

impl Preview {
    pub fn report(&self, target: &str) -> Result<String, String> {
        let mut hits = self.matches(port(target)?);
        let winner = match hits.next() {
            Some((index, plan)) => format!(r#"{{"block":{index},"plan":"{plan}"}}"#),
            None => "null".to_owned(),
        };
        let other = hits.map(|(i, _)| i.to_string()).collect::<Vec<_>>().join(",");
        Ok(format!(r#"{{"schema":1,"scope":"tcp_preview","selected":{winner},"other_matches":[{other}]}}"#))
    }
}


#[derive(Default)]
struct Coverage {
    selected: u32,
    same_plan: u32,
    different_plan: u32,
    blocked_by: std::collections::BTreeSet<usize>,
}

impl Coverage {
    fn json(&self, block: usize) -> String {
        let skipped = self.same_plan + self.different_plan;
        let status = match (self.selected, skipped) {
            (0, 0) => "empty",
            (0, _) => "unreachable",
            (_, 0) => "clear",
            _ => "partial",
        };
        let earlier = self.blocked_by.iter().map(usize::to_string).collect::<Vec<_>>().join(",");
        format!(
            r#"{{"block":{block},"status":"{status}","selected":{},"same_plan":{},"different_plan":{},"blocked_by":[{earlier}]}}"#,
            self.selected, self.same_plan, self.different_plan
        )
    }
}

impl Preview {
    /// Count each TCP port once per matching block, comparing against the actual winner.
    pub fn coverage_report(&self) -> String {
        // Matching is constant between consecutive filter boundaries, even for negation.
        // Use u32 for the exclusive boundary beyond port 65535.
        let mut cuts = vec![1, 65536];
        for rule in &self.0 {
            for filter in &rule.ports {
                cuts.push(u32::from(*filter.span.start()));
                cuts.push(u32::from(*filter.span.end()) + 1);
            }
        }
        cuts.sort_unstable();
        cuts.dedup();
        let mut rows: Vec<_> = self.0.iter().map(|_| Coverage::default()).collect();
        let mut unmatched = 0;
        for pair in cuts.windows(2) {
            let width = pair[1] - pair[0];
            let mut matches = self.matches(pair[0] as u16);
            let Some((winner, plan)) = matches.next() else {
                unmatched += width;
                continue;
            };
            rows[winner - 1].selected += width;
            for (index, other) in matches {
                let row = &mut rows[index - 1];
                row.blocked_by.insert(winner);
                if other == plan {
                    row.same_plan += width;
                } else {
                    row.different_plan += width;
                }
            }
        }
        let blocks = rows.iter().enumerate().map(|(i, row)| row.json(i + 1))
            .collect::<Vec<_>>().join(",");
        format!(r#"{{"schema":1,"scope":"tcp_coverage","unmatched":{unmatched},"blocks":[{blocks}]}}"#)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    const A: &str = "--lua-desync=multisplit:pos=1";
    const B: &str = "--lua-desync=multisplit:pos=2";

    #[test]
    fn source_order_and_boundaries() {
        let p = Preview::parse(&format!("nfqws2 --filter-tcp=1,10-12 {A} --new --filter-tcp=12,65535 {B}")).unwrap();
        for n in [1, 10, 11, 12] {
            assert_eq!(p.matches(n).next(), Some((1, "split:1")));
        }
        assert_eq!(p.select(12).to_string(), "split:1");
        assert_eq!(p.select(65535).to_string(), "split:2");
        assert!(!p.select(13).enabled());
        assert_eq!(p.matches(12).count(), 2);
        assert_eq!(p.matches(65535).next(), Some((2, "split:2")));
        assert_eq!(p.matches(13).next(), None);
        let reversed = Preview::parse(&format!("{B} --new --filter-tcp=12 {A}")).unwrap();
        assert_eq!(reversed.matches(12).next(), Some((1, "split:2")));
    }

    #[test]
    fn reject_whole_command() {
        for tail in ["", "--new", "nfqws2 --lua-desync=multisplit:pos=1",
            "--dpi-desync=multisplit --dpi-desync-split-pos=1", "--unknown", "-s2"] {
            assert!(preview(&format!("{A} --new {tail}"), "1").is_err());
        }
        for value in ["0", "65536", "2-1", "1,", "-1", "1 --filter-tcp=2", "+2"] {
            assert!(Preview::parse(&format!("--filter-tcp={value} {A}")).is_err());
        }
        assert!(Preview::parse(&format!("{A}\n{B}")).is_err());
        assert!(Preview::parse(&[A; 129].join(" --new ")).is_err());
    }

    #[test]
    fn port_list_truth_table_both_dialects() {
        for action in [A, "--dpi-desync=multisplit --dpi-desync-split-pos=1"] {
            let p = Preview::parse(&format!(
                "--filter-tcp=~10-20,15 {action} --new --filter-tcp=* {action}"
            )).unwrap();
            assert!(p.matches(0).next().is_none());
            for n in 1..=u16::MAX {
                let mut hits = p.matches(n);
                if n < 10 || n == 15 || n > 20 {
                    assert_eq!(hits.next(), Some((1, "split:1")));
                }
                assert_eq!(hits.next(), Some((2, "split:1")));
                assert_eq!(hits.next(), None);
            }
            for bad in ["~", "~*", "~~10", "~0", "~65536", "~20-10", "*,"] {
                assert!(Preview::parse(&format!("--filter-tcp={bad} {action}")).is_err());
            }
        }
    }
}
