use goydpi_core::{serve_with, Policy, Split};
use std::{env, fs, net::TcpListener};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<_> = env::args().skip(1).collect();
    let load = |file: &str| Policy::parse(&fs::read_to_string(file)?);
    match args.iter().map(String::as_str).collect::<Vec<_>>().as_slice() {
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
        ["route", file, host] => {
            println!("{}", if load(file)?.blocked(host)? { "BLOCK" } else { "DIRECT" });
        }
        ["serve", file, port] | ["serve", file, port, _] => {
            let split = args.get(3).map(String::as_str).unwrap_or("direct").parse()?;
            let policy = load(file)?;
            let socket = TcpListener::bind(("127.0.0.1", port.parse::<u16>()?))?;
            println!("SOCKS5 {}", socket.local_addr()?);
            serve_with(socket, policy, split)?;
        }
        [] | ["--help"] => println!("goydpi-core --version | plan PLAN | selftest PLAN | check FILE | route FILE HOST | serve FILE PORT [direct|split:N,N]"),
        _ => return Err("invalid arguments, see --help".into()),
    }
    Ok(())
}
