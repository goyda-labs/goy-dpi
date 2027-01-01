use goydpi_core::{Plan, ServeConfig, Split};

#[test]
fn defaults() {
    let c = ServeConfig::parse("0", &[]).unwrap();
    assert_eq!(c.port, 0);
    assert_eq!(c.max_sessions, 64);
    assert!(!c.quic_pair);
    assert_eq!(c.plan, Plan::Stream(Split::default()));
}

#[test]
fn order() {
    let a = ServeConfig::parse("10808", &["auto", "--quic-pair", "--max-sessions", "128"]).unwrap();
    let b = ServeConfig::parse("10808", &["auto", "--max-sessions", "128", "--quic-pair"]).unwrap();
    assert_eq!(a,b);
    assert!(a.quic_pair);
    assert_eq!(a.plan,Plan::Auto);
    assert_eq!(a.max_sessions,128);
}

#[test]
fn invalid_options() {
    for args in ["--max-sessions", "--max-sessions 129", "--max-sessions 0",
                 "--quic-pair --quic-pair", "--max-sessions 1 --max-sessions 2",
                 "--unknown", "direct auto", "split:0"] {
        assert!(ServeConfig::parse("80", &args.split_whitespace().collect::<Vec<_>>()).is_err());
    }
    assert!(ServeConfig::parse("65536", &[]).is_err());
}

#[test]
fn parse_without_driver() {
    for (name,mode) in [("packet", Plan::Packet),("packet-sni",Plan::PacketSni),
                        ("auto-packet",Plan::AutoPacket), ("auto-packet-fast",Plan::AutoPacketFast), ("auto-packet-race",Plan::AutoPacketRace)] {
        assert_eq!(ServeConfig::parse("65535",&[name]).unwrap().plan,mode);
    }
    for raw in ["direct","split:1,2","split:tls","split:sni","split:mid-sni","split:mid-sld","split:1,mid-sld","split:1,5,sni","split:5,sni","split:1,5,mid-sni","split:5,mid-sni","split:1,5,mid-sld","split:5,mid-sld","split:1,sni","split:1,mid-sni"] {
        assert_eq!(ServeConfig::parse("0",&[raw]).unwrap().plan,Plan::Stream(raw.parse().unwrap()));
    }
}

#[test]
fn cli_options_before_bind() {
    use std::{io::{BufRead, BufReader}, process::{Command, Stdio}};
    for flags in [["--max-sessions", "1", "--quic-pair"], ["--quic-pair", "--max-sessions", "1"]] {
        let mut child = Command::new(env!("CARGO_BIN_EXE_goydpi-core"))
            .args(["serve", "rules.txt", "0", "direct"]).args(flags)
            .stdout(Stdio::piped()).spawn().unwrap();
        let mut line = String::new();
        let read = BufReader::new(child.stdout.take().unwrap()).read_line(&mut line);
        let _ = child.kill();
        child.wait().unwrap();
        read.unwrap();
        assert!(line.starts_with("SOCKS5 127.0.0.1:"));
    }
}

#[test]
fn bounded_auto_chain() {
    use goydpi_core::{Plan, Trigger};
    let plan = "auto-chain:torst=3+s,reset=8+s,timeout=12+s".parse::<Plan>().unwrap();
    assert!(plan.requires_driver());
    assert_eq!(plan, Plan::AutoChain(vec![(Trigger::Torst, 3), (Trigger::Reset, 8), (Trigger::Timeout, 12)]));
    for args in ["", "none=3+s", "reset=0+s", "torst=253+s", "reset=1+s,",
                 "torst=1+s,timeout=1+s", "reset=1+s,reset=2+s,reset=3+s,reset=4+s,reset=5+s"] {
        assert!(format!("auto-chain:{args}").parse::<Plan>().is_err());
    }
}

#[test]
fn chain_positions_are_grouped_by_stage() {
    use goydpi_core::{Plan, Trigger};
    let plan = "auto-chain:reset=1+s/8+s,timeout=end-3/end-1,torst=8+s".parse::<Plan>().unwrap();
    assert!(plan.requires_driver());
    assert_eq!(plan, Plan::AutoRecords(vec![
        (Trigger::Reset, "tlsrec:1+s,8+s".parse().unwrap()),
        (Trigger::Timeout, "tlsrec:end-3,end-1".parse().unwrap()),
        (Trigger::Torst, "tlsrec:8+s".parse().unwrap()),
    ]));
    for args in ["reset=1+s/", "reset=1+s/1+s", "reset=3+s/2+s", "reset=end-2/1+s",
                 "reset=1+s/3+s,timeout=1+s/3+s", "torst=mid-sni", "reset=end-1/end-2"] {
        assert!(format!("auto-chain:{args}").parse::<Plan>().is_err());
    }
}
