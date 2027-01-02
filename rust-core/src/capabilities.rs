//! Static build capabilities. This query never probes a network or driver.
use crate::ServeConfig;

const MODES: &[(&str, &str)] = &[
    ("direct", "direct"),
    ("http:lower-host", "http:lower-host"),
    ("http:split-host", "http:split-host"),
    ("http:host-order", "http:host-order"),
    ("http:pace-head", "http:pace-head"),
    ("http:explicit-accept", "http:explicit-accept"),
    ("http:escape-path", "http:escape-path"),
    ("http:absolute-target", "http:absolute-target"),
    ("http:target-escape-case", "http:target-escape-case"),
    ("http:host-space", "http:host-space"),
    ("http:split-method", "http:split-method"),
    ("split:numeric,sni", "split:2,7,11,24,sni"),
    ("split:numeric,mid-sni", "split:2,7,11,24,mid-sni"),
    ("split:numeric,mid-sld", "split:2,7,11,24,mid-sld"),
    ("split:numeric", "split:1,2"),
    ("split:tls", "split:tls"),
    ("split:sni", "split:sni"),
    ("split:mid-sni", "split:mid-sni"),
    ("split:sni,mid-sni", "split:sni,mid-sni"),
    ("split:mid-sld", "split:mid-sld"),
    ("split:1,5,sni", "split:1,5,sni"),
    ("split:5,sni", "split:5,sni"),
    ("split:1,5,mid-sni", "split:1,5,mid-sni"),
    ("split:5,mid-sni", "split:5,mid-sni"),
    ("split:1,5,mid-sld", "split:1,5,mid-sld"),
    ("split:5,mid-sld", "split:5,mid-sld"),
    ("split:1,sni", "split:1,sni"),
    ("split:1,mid-sni", "split:1,mid-sni"),
    ("split:1,mid-sld", "split:1,mid-sld"),
    ("tlsrec:numeric+s", "tlsrec:2+s"),
    ("tlsrec:1+s", "tlsrec:1+s"),
    ("tlsrec:3+s", "tlsrec:3+s"),
    ("tlsrec:1+s,3+s", "tlsrec:1+s,3+s"),
    ("tlsrec:end-3,end-1", "tlsrec:end-3,end-1"),
    ("tlsrec:mid-sni", "tlsrec:mid-sni"),
    ("tlsrec:end-N", "tlsrec:end-2"),
    ("tlsrec:sni-start", "tlsrec:sni-start"),
    ("tlsrec:sni-length", "tlsrec:sni-length"),
    ("tlsrec:sni-type", "tlsrec:sni-type"),
    ("tlsrec:sni-list", "tlsrec:sni-list"),
    ("tlsrec:extension-length", "tlsrec:extension-length"),
    ("tlsrec:extension-start", "tlsrec:extension-start"),
    ("tlsrec:suites", "tlsrec:suites"),
    ("tlsrec:extensions", "tlsrec:extensions"),
    ("tlsrec:session-id", "tlsrec:session-id"),
    ("tlsrec:compression", "tlsrec:compression"),
    ("tlsrec:hello-body", "tlsrec:hello-body"),
    ("tlsrec:body-sni", "tlsrec:body-sni"),
    ("tlsrec:body-mid-sni", "tlsrec:body-mid-sni"),
    ("tlsrec:body-sni-length", "tlsrec:body-sni-length"),
    ("tlsrec:body-extension-start", "tlsrec:body-extension-start"),
    ("tlsrec:body-sni-list", "tlsrec:body-sni-list"),
    ("tlsrec:body-extension-length", "tlsrec:body-extension-length"),
    ("tlsrec:body-sni-type", "tlsrec:body-sni-type"),
    ("tlsrec:body-extensions", "tlsrec:body-extensions"),
    ("tlsrec:body-suites", "tlsrec:body-suites"),
    ("tlsrec:body-compression", "tlsrec:body-compression"),
    ("tlsrec:random", "tlsrec:random"),
    ("tlsrec:first-dot", "tlsrec:first-dot"),
    ("tlsrec:last-dot", "tlsrec:last-dot"),
    ("tlsrec:mid-first-label", "tlsrec:mid-first-label"),
    ("tlsrec:sld-head", "tlsrec:sld-head"),
    ("tlsrec:first-tail", "tlsrec:first-tail"),
    ("tlsrec:last-head", "tlsrec:last-head"),
    ("tlsrec:sld-tail", "tlsrec:sld-tail"),
    ("tlsrec:mid-last-label", "tlsrec:mid-last-label"),
    ("tlsrec:first-label", "tlsrec:first-label"),
    ("tlsrec:last-label", "tlsrec:last-label"),
    ("tlsrec:mid-sld", "tlsrec:mid-sld"),
    ("disorder:1", "disorder:1"),
    ("disorder:1/torst/tlsrec:1+s", "disorder:1/torst/tlsrec:1+s"),
    ("disorder:1/torst/tlsrec:numeric+s", "disorder:1/torst/tlsrec:2+s"),
    ("disorder:1/reset/tlsrec:numeric+s", "disorder:1/reset/tlsrec:2+s"),
    ("disorder:1/timeout/tlsrec:numeric+s", "disorder:1/timeout/tlsrec:2+s"),
    ("auto-chain:torst=3+s,reset=8+s", "auto-chain:torst=3+s,reset=8+s"),
    ("auto", "auto"),
    ("auto-quic", "auto-quic"),
    ("auto-udp", "auto-udp"),
    ("auto-connect", "auto-connect"),
    ("auto-dual", "auto-dual"),
    ("auto-hybrid", "auto-hybrid"),
    ("auto-dns", "auto-dns"),
    ("packet", "packet"),
    ("packet-sni", "packet-sni"),
    ("auto-packet-race", "auto-packet-race"),
    ("auto-packet-fast", "auto-packet-fast"),
    ("auto-packet", "auto-packet"),
];

/// All JSON strings come from fixed ASCII identifiers or Cargo's SemVer.
pub fn report() -> Result<String, &'static str> {
    let mut entries = Vec::new();
    for &(id, example) in MODES {
        let config = ServeConfig::parse("0", &[example])?;
        let status = if config.check_platform().is_err() {
            "platform_limited"
        } else if config.plan.requires_driver() {
            "driver_unverified"
        } else {
            "compiled"
        };
        entries.push(format!(r#""{id}":"{status}""#));
    }
    Ok(format!(
        r#"{{"schema":1,"version":"{}","os":"{}","arch":"{}","plans":{{{}}},"quic_pair":"experimental","max_sessions":{}}}"#,
        env!("CARGO_PKG_VERSION"), std::env::consts::OS, std::env::consts::ARCH,
        entries.join(","), ServeConfig::MAX_SESSIONS
    ))
}
