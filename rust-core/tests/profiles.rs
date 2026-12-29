use goydpi_core::ServeConfig;

const MIN: &str = "version=1\nport=0\nplan=direct\n";

#[test]
fn shipped_profile() {
    assert_eq!(ServeConfig::from_profile(include_str!("../example.profile")).unwrap(),
               ServeConfig::parse("10808", &[]).unwrap());
}

#[test]
fn portable_text() {
    let c = ServeConfig::from_profile("\u{feff}# ok\r\nplan = split:2,1\r\nversion=1\r\nport=0\r\nquic_pair=true\r\nmax_sessions=128").unwrap();
    assert_eq!(c, ServeConfig::parse("0", &["split:1,2","--quic-pair","--max-sessions","128"]).unwrap());
    assert!(c.check_platform().is_ok());
}

#[test]
fn fail_closed() {
    for invalid in ["version=2","plan=auto","port=80","foo=bar","quic_pair=1","max_sessions=129","max_sessions=0","bad","max_sessions="] {
        assert!(ServeConfig::from_profile(&format!("{MIN}{invalid}")).is_err(), "{invalid}");
    }
    for key in ["version=1","port=0","plan=direct"] {
        assert!(ServeConfig::from_profile(&MIN.replace(key, "")).is_err());
    }
    for (from,to) in [("version=1","version=2"),("direct","--quic-pair"),("direct","unknown"),("port=0","port=65536")] {
        assert!(ServeConfig::from_profile(&MIN.replace(from,to)).is_err());
    }
    assert!(ServeConfig::from_profile(&format!("{MIN}#{}", "a".repeat(16384))).is_err());
}

#[test]
fn platform_gate() {
    for name in ["packet","packet-sni","auto-packet"] {
        let c = ServeConfig::from_profile(&MIN.replace("direct",name)).unwrap();
        assert_eq!(c.check_platform().is_ok(),cfg!(all(target_os="windows",target_arch="x86_64")));
    }
}
