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
use goydpi_core::{serve_limited, Policy, Split};
use std::{env, fs, net::TcpListener};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<_> = env::args().skip(1).collect();
    let (args, dir) = match args.as_slice() {
        [flag, dir, rest @ ..] if flag == "--lists" => (rest, Some(dir)),
        _ => (args.as_slice(), None),
    };
    let (args, limit) = match args {
        [rest @ .., flag, value] if flag == "--max-sessions" && rest.first().is_some_and(|s| s == "serve") => {
            let limit = value.parse::<usize>()?;
            if !(1..=128).contains(&limit) { return Err("expected 1..=128 sessions".into()); }
            (rest, limit)
        }
        _ => (args, 64),
    };
    let (args,quic)=match args {
        [rest @ ..,flag] if flag=="--quic-pair" && rest.first().is_some_and(|cmd|cmd=="serve")=>(rest,true),
        _=>(args,false),
    };
    let load = |file: &str| {
        let policy = Policy::parse(&fs::read_to_string(file)?)?;
        match dir {
            Some(path) => policy.with_windows_lists(path),
            None => Ok(policy),
        }
    };
    match args.iter().map(String::as_str).collect::<Vec<_>>().as_slice() {
        ["compare"] => compare::run(false)?,
        ["compare", "--install-driver"] => compare::run(true)?,
        ["packet-check"] | ["packet-check", "--install-driver"] => {
            #[cfg(all(target_os="windows",target_arch="x86_64"))]
            divert::selftest(args.len() == 2)?;
            #[cfg(not(all(target_os="windows",target_arch="x86_64")))]
            return Err("packet-check requires Windows x64 and WinDivert 2.2".into());
        }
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
        ["serve", file, port] | ["serve", file, port, _] => {
            let policy = load(file)?;
            let policy=if quic {policy.with_quic_pair()} else {policy};
            let (policy, split) = match args.get(3).map(String::as_str).unwrap_or("direct") {
                "auto" => (policy.adaptive(), Split::default()),
                "packet-sni" => (packet_mode(policy,true)?, Split::default()),
                "packet" => (packet_policy(policy)?, Split::default()),
                "auto-packet" => (packet_policy(policy)?.adaptive(), Split::default()),
                plan => (policy, plan.parse()?),
            };
            let socket = TcpListener::bind(("127.0.0.1", port.parse::<u16>()?))?;
            println!("SOCKS5 {}", socket.local_addr()?);
            serve_limited(socket, policy, split, limit)?;
        }
        [] | ["--help"] => println!("goydpi-core [--lists DIR] --version | compare [--install-driver] | packet-check [--install-driver] | plan PLAN | selftest PLAN | check FILE | route FILE HOST [PLAN] | serve FILE PORT [direct|split:N,N|split:tls|split:sni|split:mid-sni|auto|packet|packet-sni|auto-packet] [--quic-pair] [--max-sessions N]"),
        _ => return Err("invalid arguments, see --help".into()),
    }
    Ok(())
}
