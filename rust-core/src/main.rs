mod compare;
#[cfg(all(target_os="windows",target_arch="x86_64"))]
mod divert;

fn packet_policy(policy:Policy)->std::io::Result<Policy>{packet_mode(policy,false)}
fn packet_mode(policy: Policy, sni:bool) -> std::io::Result<Policy> {
    #[cfg(all(target_os="windows",target_arch="x86_64"))]
    {
        divert::check()?;
        Ok(policy.with_verified_packet_hook(if sni {divert::attach_sni} else {divert::attach}).with_sni_packet_hook(divert::attach_sni))
    }
    #[cfg(not(all(target_os="windows",target_arch="x86_64")))]
    {
        let _ = (policy,sni);
        Err(std::io::Error::new(std::io::ErrorKind::Unsupported,"packet mode requires Windows x64 and WinDivert 2.2"))
    }
}
use goydpi_core::{serve_limited, Plan, Policy, ServeConfig, Split};
use std::{env, fs, net::TcpListener};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<_> = env::args().skip(1).collect();
    let (args, dir) = match args.as_slice() {
        [flag, dir, rest @ ..] if flag == "--lists" => (rest, Some(dir)),
        _ => (args.as_slice(), None),
    };
    let load = |file: &str| {
        let policy = Policy::parse(&fs::read_to_string(file)?)?;
        match dir {
            Some(path) => policy.with_windows_lists(path),
            None => Ok(policy),
        }
    };
    match args.iter().map(String::as_str).collect::<Vec<_>>().as_slice() {
        ["compare"] => compare::run(false, false)?,
        ["compare", "--cold"] => compare::cold()?,
        ["compare", "--strategies"] => compare::run(false, true)?,
        ["compare", "--install-driver"] => compare::run(true, false)?,
        ["packet-check"] | ["packet-check", "--install-driver"] => {
            #[cfg(all(target_os="windows",target_arch="x86_64"))]
            {
                let _driver = divert::selftest(args.len() == 2)?;
                divert::check_torst()?;
            }
            #[cfg(not(all(target_os="windows",target_arch="x86_64")))]
            return Err("packet-check requires Windows x64 and WinDivert 2.2".into());
        }
        ["capabilities"] => println!("{}", goydpi_core::capabilities::report()?),
        ["--version"] => println!("GoyDPI Core {}", env!("CARGO_PKG_VERSION")),
        ["plan", raw] => println!("{}", raw.parse::<Split>()?),
        ["selftest", raw] => {
            let plan = raw.parse::<Split>()?;
            let payload: Vec<u8> = (0..1048576u32).map(|i| (i ^ (i >> 8)) as u8).collect();
            for len in [0, 1, 3, 7, 8191, 8192, 16384, 16385, payload.len()] {
                let mut output = Vec::new();
                let count = plan.forward(&mut &payload[..len], &mut output)?;
                if count != len as u64 || output != payload[..len] {
                    return Err("data integrity failure".into());
                }
            }
            println!("PASS {plan} 9");
        }
        ["check", file] => { load(file)?; println!("OK"); }
        ["route", file, host, plan] => {
            let policy = load(file)?;
            let plan = policy.plan_for(host, None, plan.parse()?)?;
            if policy.blocked(host)? { println!("BLOCK"); }
            else if plan.enabled() { println!("{plan}"); }
            else { println!("DIRECT"); }
        }
        ["route", file, host] => {
            println!("{}", if load(file)?.blocked(host)? { "BLOCK" } else { "DIRECT" });
        }
        ["apply-profile", path, dir] => {
            goydpi_core::profile_store::apply(dir.as_ref(), path.as_ref())?;
            println!("OK");
        }
        ["rollback-profile", dir] => {
            goydpi_core::profile_store::rollback(dir.as_ref())?;
            println!("OK");
        }
        [cmd @ ("catalog-build" | "catalog-build-strict" | "catalog-import" | "catalog-status" | "catalog-list" | "catalog-rollback"), dir, rest @ ..] =>
            goydpi_core::catalog_store::run(cmd, dir.as_ref(), rest)?,
        ["preview-coverage", command] => println!("{}", goydpi_core::catalog::Preview::parse(command)?.coverage_report()),
        ["preview-coverage-load", dir] => println!("{}", goydpi_core::catalog_store::load_preview(dir.as_ref())?.coverage_report()),
        ["preview-save", dir, command] => goydpi_core::catalog_store::save_preview(dir.as_ref(), command)?,
        ["preview-load", dir, port] => println!("{}", goydpi_core::catalog_store::load_preview(dir.as_ref())?.report(port)?),
        ["preview-rollback", dir] => goydpi_core::catalog_store::rollback_preview(dir.as_ref())?,
        ["strategy-preview", port, command] => println!("{}", goydpi_core::catalog::preview(command, port)?),
        ["strategy-audit", paths @ ..] => println!("{}", goydpi_core::catalog::strategy_audit(paths)?),
        ["compatibility", paths @ ..] => println!("{}", goydpi_core::catalog::compatibility(paths)?),
        ["audit", path] if !path.to_ascii_lowercase().ends_with(".md") =>
            goydpi_core::catalog::print_audit(path.as_ref())?,
        ["audit", paths @ ..] => goydpi_core::catalog::print_sources(paths)?,
        ["check-profile", path] => {
            ServeConfig::from_profile(&fs::read_to_string(path)?)?.check_platform()?;
            println!("OK");
        }
        ["serve", file, port, options @ ..] => {
            let mut chain = None;
            let config = match (*port, options) {
                (_, ["--chain", command, flags @ ..]) => {
                    if !matches!(flags, [] | ["--max-sessions", _]) {
                        return Err("only --max-sessions may follow a chain".into());
                    }
                    let mut cfg = ServeConfig::parse(port, flags)?;
                    match goydpi_core::catalog::Preview::parse(command) {
                        Ok(parsed) => chain = Some(parsed),
                        Err(reason) => {
                            cfg.plan = goydpi_core::catalog::single_chain(command).ok_or(reason)?;
                        }
                    }
                    cfg
                }
                ("--profile", [path]) => ServeConfig::from_profile(&fs::read_to_string(path)?)?,
                ("--profile", _) => return Err("expected --profile FILE without overrides".into()),
                (_, ["--catalog", dir, key, flags @ ..]) => {
                    if !matches!(flags, [] | ["--max-sessions", _]) {
                        return Err("only --max-sessions may follow a catalog key".into());
                    }
                    let mut cfg = ServeConfig::parse(port, flags)?;
                    cfg.plan = goydpi_core::catalog_store::select_plan(dir.as_ref(), key)?;
                    cfg
                }
                (_, ["--catalog", ..]) => return Err("expected --catalog DIR KEY".into()),
                _ => ServeConfig::parse(port, options)?,
            };
            config.check_platform()?;
            let policy = load(file)?;
            let policy = if let Some(chain) = chain { policy.with_port_chain(chain) } else { policy };
            let policy = if config.quic_pair { policy.with_quic_pair() } else { policy };
            let (policy, split) = match config.plan {
                Plan::AutoRecords(stages) => (packet_policy(policy)?.adaptive_records(stages)?, Split::default()),
                Plan::AutoChain(stages) => (packet_policy(policy)?.adaptive_chain(stages)?, Split::default()),
                Plan::Auto => (policy.adaptive(), Split::default()),
                Plan::AutoQuic => (policy.adaptive_quic(), Split::default()),
                Plan::AutoUdp => (policy.adaptive_udp(), Split::default()),
                Plan::AutoConnect => (policy.adaptive_connect(), Split::default()),
                Plan::AutoDual => (policy.adaptive_dual(), Split::default()),
                Plan::AutoHybrid => (policy.adaptive_hybrid(), Split::default()),
                Plan::AutoDns => (policy.adaptive_dns(), Split::default()),
                Plan::DisorderChain(trigger, n) => (packet_policy(policy)?.disorder_chain(trigger, n)?, Split::default()),
                Plan::Disorder | Plan::DisorderTorst => {
                    let policy = packet_policy(policy)?.disorder(config.plan == Plan::DisorderTorst)?;
                    (policy, Split::default())
                }
                Plan::PacketSni => (packet_mode(policy, true)?, Split::default()),
                Plan::Packet => (packet_policy(policy)?, Split::default()),
                Plan::AutoPacketRace => (packet_policy(policy)?.adaptive_race(), Split::default()),
                Plan::AutoPacketFast => (packet_policy(policy)?.adaptive_early_packet(), Split::default()),
                Plan::AutoPacket => (packet_policy(policy)?.adaptive(), Split::default()),
                Plan::Stream(plan) => (policy, plan),
            };
            let socket = TcpListener::bind(("127.0.0.1", config.port))?;
            println!("SOCKS5 {}", socket.local_addr()?);
            serve_limited(socket, policy, split, config.max_sessions)?;
        }
        [] | ["--help"] => println!("goydpi-core [--lists DIR] --version | capabilities | compare [--install-driver|--strategies|--cold] | packet-check [--install-driver] | plan PLAN | selftest PLAN | check FILE | route FILE HOST [PLAN] | catalog-build DIR FILE... | catalog-build-strict DIR FILE... | strategy-preview PORT COMMAND | preview-coverage COMMAND | preview-coverage-load DIR | preview-save DIR COMMAND | preview-load DIR PORT | preview-rollback DIR | strategy-audit FILE... | catalog-import DIR | catalog-status DIR | catalog-list DIR | catalog-rollback DIR | compatibility FILE... | audit FILE... | check-profile PROFILE | apply-profile PROFILE DIR | rollback-profile DIR | serve FILE --profile PROFILE | serve FILE PORT --chain COMMAND [--max-sessions N] | serve FILE PORT --catalog DIR KEY [--max-sessions N] | serve FILE PORT [direct|split:N,N|split:N[,N...],sni|split:N[,N...],mid-sni|split:N[,N...],mid-sld|split:tls|split:sni|split:mid-sni|split:sni,mid-sni|http:lower-host|http:split-host|http:split-method|http:host-order|http:host-space|http:target-escape-case|http:pace-head|http:explicit-accept|http:escape-path|http:absolute-target|split:mid-sld|split:1,5,sni|split:5,sni|split:1,5,mid-sni|split:5,mid-sni|split:1,5,mid-sld|split:5,mid-sld|split:1,sni|split:1,mid-sni|split:1,mid-sld|tlsrec:N+s[,N+s...]|tlsrec:end-N[,end-M...]|tlsrec:sni-start|tlsrec:sni-length|tlsrec:sni-type|tlsrec:sni-list|tlsrec:extension-length|tlsrec:extension-start|tlsrec:suites|tlsrec:extensions|tlsrec:session-id|tlsrec:compression|tlsrec:hello-body|tlsrec:body-sni|tlsrec:body-mid-sni|tlsrec:body-sni-length|tlsrec:body-extension-start|tlsrec:body-sni-list|tlsrec:body-extension-length|tlsrec:body-sni-type|tlsrec:body-extensions|tlsrec:body-suites|tlsrec:body-compression|tlsrec:random|tlsrec:first-dot|tlsrec:first-label|tlsrec:mid-first-label|tlsrec:mid-last-label|tlsrec:sld-head|tlsrec:sld-tail|tlsrec:first-tail|tlsrec:last-head|tlsrec:last-dot|tlsrec:last-label|tlsrec:mid-sni|tlsrec:mid-sld|disorder:1|disorder:1/{{torst|reset|timeout}}/tlsrec:N+s|auto|auto-quic|auto-udp|auto-connect|auto-dual|auto-dns|auto-hybrid|auto-chain:torst=1+s/3+s,reset=8+s|packet|packet-sni|auto-packet|auto-packet-fast|auto-packet-race] [--quic-pair] [--max-sessions N]"),
        _ => return Err("invalid arguments, see --help".into()),
    }
    Ok(())
}
