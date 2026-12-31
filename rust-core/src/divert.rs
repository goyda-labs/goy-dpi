//! Windows x64 only. WinDivert 2.2 ABI. Only the opt-in diagnostic can start the driver.
use goydpi_core::packet::Position;
use std::{ffi::CString, io, net::TcpStream, os::windows::ffi::OsStrExt, sync::OnceLock, thread};

#[link(name = "kernel32")]
extern "system" {
    fn LoadLibraryExW(path: *const u16, file: usize, flags: u32) -> usize;
    fn GetProcAddress(module: usize, name: *const u8) -> usize;
}

#[repr(C, align(8))]
#[derive(Clone, Copy)]
struct Address([u8; 80]);
type OpenFn = unsafe extern "C" fn(*const i8, i32, i16, u64) -> isize;
type RecvFn = unsafe extern "C" fn(isize, *mut u8, u32, *mut u32, *mut Address) -> i32;
type SendFn = unsafe extern "C" fn(isize, *const u8, u32, *mut u32, *const Address) -> i32;
type ChecksumsFn = unsafe extern "C" fn(*mut u8, u32, *mut Address, u64) -> i32;
type ShutdownFn = unsafe extern "C" fn(isize, i32) -> i32;
type CloseFn = unsafe extern "C" fn(isize) -> i32;
struct Api {
    open: OpenFn,
    recv: RecvFn,
    send: SendFn,
    checksums: ChecksumsFn,
    shutdown: ShutdownFn,
    close: CloseFn,
}

fn load() -> io::Result<Api> {
    let dll = std::env::current_exe()?.with_file_name("WinDivert.dll");
    let path: Vec<_> = dll.as_os_str().encode_wide().chain([0]).collect();
    // SAFETY: absolute NUL-terminated path. Only the DLL directory and System32
    // are searched for dependencies. The module stays loaded for process life.
    let module = unsafe { LoadLibraryExW(path.as_ptr(), 0, 0x900) };
    if module == 0 {
        return Err(io::Error::last_os_error());
    }
    macro_rules! symbol {
        ($ty:ty, $name:literal) => {{
            let addr = unsafe { GetProcAddress(module, concat!($name, "\0").as_ptr()) };
            if addr == 0 {
                return Err(io::Error::last_os_error());
            }
            // SAFETY: names and signatures match windivert.h v2.2 on x64.
            unsafe { std::mem::transmute::<usize, $ty>(addr) }
        }};
    }
    Ok(Api {
        open: symbol!(OpenFn, "WinDivertOpen"),
        recv: symbol!(RecvFn, "WinDivertRecv"),
        send: symbol!(SendFn, "WinDivertSend"),
        checksums: symbol!(ChecksumsFn, "WinDivertHelperCalcChecksums"),
        shutdown: symbol!(ShutdownFn, "WinDivertShutdown"),
        close: symbol!(CloseFn, "WinDivertClose"),
    })
}

static API: OnceLock<io::Result<Api>> = OnceLock::new();
fn api() -> io::Result<&'static Api> {
    API.get_or_init(load)
        .as_ref()
        .map_err(|e| io::Error::new(e.kind(), e.to_string()))
}
const NO_INSTALL: u64 = 0x10;
fn open(filter: &str) -> io::Result<isize> {
    open_flags(filter, NO_INSTALL)
}
fn open_flags(filter: &str, flags: u64) -> io::Result<isize> {
    let filter = CString::new(filter)?;
    // NETWORK layer. Filter storage lives through the call.
    let h = unsafe { (api()?.open)(filter.as_ptr(), 0, 0, flags) };
    if h == -1 {
        Err(io::Error::last_os_error())
    } else {
        Ok(h)
    }
}
pub fn check() -> io::Result<()> {
    let h = open("false")?;
    unsafe {
        (api()?.close)(h);
    }
    Ok(())
}

struct Guard(&'static Api, isize, Option<thread::JoinHandle<()>>);
impl Drop for Guard {
    fn drop(&mut self) {
        // Stop new captures and drain queued data before closing the handle.
        unsafe {
            (self.0.shutdown)(self.1, 1);
        }
        if let Some(worker) = self.2.take() {
            let _ = worker.join();
        }
        unsafe {
            (self.0.close)(self.1);
        }
    }
}

fn relay(api: &Api, h: isize, position: Position, result: std::sync::mpsc::Sender<()>) {
    let mut buffer = vec![0u8; 65575];
    let mut draining = false;
    loop {
        let mut addr = Address([0; 80]);
        let mut len = 0;
        // SAFETY: buffers match the WinDivert 2 ABI. Guard keeps h alive.
        if unsafe {
            (api.recv)(
                h,
                buffer.as_mut_ptr(),
                buffer.len() as u32,
                &mut len,
                &mut addr,
            )
        } == 0
        {
            let error = io::Error::last_os_error();
            if error.raw_os_error() != Some(232) {
                eprintln!("WinDivert receive: {error}");
            }
            break;
        }
        let raw = &buffer[..len as usize];
        let send = |data: &[u8], address: &Address| {
            let mut written = 0;
            let ok =
                unsafe { (api.send)(h, data.as_ptr(), data.len() as u32, &mut written, address) };
            if ok == 0 {
                eprintln!("WinDivert send: {}", io::Error::last_os_error());
            }
            ok != 0 && written as usize == data.len()
        };
        if draining {
            send(raw, &addr);
            continue;
        }
        let prepare = |data: &mut [u8], address: &mut Address| unsafe {
            (api.checksums)(data.as_mut_ptr(), data.len() as u32, address, 0) != 0
        };
        use goydpi_core::packet::{deliver_at, Outcome};
        match deliver_at(raw, addr, position, prepare, send) {
            Outcome::Reordered => {
                let _ = result.send(());
                eprintln!("packet: reordered ClientHello {position:?}");
            }
            Outcome::Recovered => {
                eprintln!("packet: original forwarded after preparation or send error")
            }
            Outcome::Failed => eprintln!("packet: incomplete send"),
            Outcome::Unchanged => {}
        }
        // Only inspect the first payload, then drain packets already queued.
        draining = true;
        unsafe {
            (api.shutdown)(h, 1);
        }
    }
}

pub fn attach(
    stream: &TcpStream,
    receipt: std::sync::mpsc::Sender<()>,
) -> io::Result<Box<dyn Send>> {
    attach_at(stream, receipt, Position::FirstByte)
}

pub fn attach_sni(
    stream: &TcpStream,
    receipt: std::sync::mpsc::Sender<()>,
) -> io::Result<Box<dyn Send>> {
    attach_at(stream, receipt, Position::MidSni)
}

fn attach_at(
    stream: &TcpStream,
    receipt: std::sync::mpsc::Sender<()>,
    position: Position,
) -> io::Result<Box<dyn Send>> {
    let src = stream.local_addr()?;
    let dst = stream.peer_addr()?;
    let api = api()?;
    let h=open(&format!("outbound and ip and tcp and ip.SrcAddr == {} and ip.DstAddr == {} and tcp.SrcPort == {} and tcp.DstPort == {} and tcp.PayloadLength > 0",src.ip(),dst.ip(),src.port(),dst.port()))?;
    let mut guard = Guard(api, h, None);
    guard.2 = Some(thread::Builder::new().spawn(move || relay(api, h, position, receipt))?);
    Ok(Box::new(guard))
}

// Keep a non-capturing handle open until the last diagnostic session closes.
pub struct Driver {
    api: &'static Api,
    handle: isize,
    pub started: bool,
}
impl Drop for Driver {
    fn drop(&mut self) {
        unsafe {
            (self.api.close)(self.handle);
        }
    }
}

fn acquire(install: bool) -> io::Result<Driver> {
    let api = api()?;
    let (handle, started) = match open("false") {
        Ok(h) => (h, false),
        // ERROR_SERVICE_DOES_NOT_EXIST is the only reason to allow setup.
        Err(e) if install && e.raw_os_error() == Some(1060) => {
            let sys = std::env::current_exe()?.with_file_name("WinDivert64.sys");
            if !sys.is_file() {
                return Err(io::Error::new(
                    io::ErrorKind::NotFound,
                    "missing WinDivert64.sys beside executable",
                ));
            }
            (open_flags("false", 0)?, true)
        }
        Err(e) => return Err(e),
    };
    Ok(Driver {
        api,
        handle,
        started,
    })
}

/// Check a single loopback connection without changing adapter settings or
/// sending application traffic outside the machine.
pub fn selftest(install: bool) -> io::Result<Driver> {
    use std::{
        io::{Read, Write},
        net::TcpListener,
        sync::mpsc,
        time::Duration,
    };
    let driver = acquire(install)
        .map_err(|e| io::Error::new(e.kind(), format!("WinDivert open failed: {e}")))?;
    println!(
        "PASS WinDivert {}",
        if driver.started {
            "started on demand"
        } else {
            "already running"
        }
    );
    for position in [Position::FirstByte, Position::MidSni] {
        let listener = TcpListener::bind("127.0.0.1:0")?;
        let timeout = Duration::from_secs(5);
        let mut sender = TcpStream::connect_timeout(&listener.local_addr()?, timeout)?;
        let (mut receiver, _) = listener.accept()?;
        receiver.set_read_timeout(Some(timeout))?;
        sender.set_write_timeout(Some(timeout))?;
        let (tx, rx) = mpsc::channel();
        let _guard = attach_at(&sender, tx, position)?;
        println!("PASS loopback filter");
        let data = fixture();
        sender.write_all(&data)?;
        rx.recv_timeout(timeout)
            .map_err(|_| io::Error::other("no confirmed packet pair on loopback"))?;
        println!("PASS both segment sends");
        let mut received = [0u8; 128];
        receiver.read_exact(&mut received)?;
        if received != data {
            return Err(io::Error::other("loopback payload mismatch"));
        }
        println!("PASS TCP reassembly (128 bytes)");
    }
    Ok(driver)
}

fn fixture() -> [u8; 128] {
    // TLS-shaped synthetic record. No actual TLS session or credentials.
    let mut data = [0u8; 128];
    data[..9].copy_from_slice(&[22, 3, 1, 0, 123, 1, 0, 0, 119]);
    data[9..11].copy_from_slice(&[3, 3]);
    // Cipher suites, null compression, SNI and padding to 128 bytes.
    data[43..61].copy_from_slice(&[0, 0, 2, 0x13, 1, 1, 0, 0, 76, 0, 0, 0, 16, 0, 14, 0, 0, 11]);
    data[61..72].copy_from_slice(b"example.org");
    data[72..76].copy_from_slice(&[0, 21, 0, 52]);
    data
}

/// Exercise the complete two-stage path while the diagnostic driver is open.
/// Both origin connections and the SOCKS client are restricted to loopback.
pub fn check_torst() -> io::Result<()> {
    use goydpi_core::{api::Server, Policy, ServeConfig};
    use std::{
        io::{Read, Write},
        net::TcpListener,
        time::{Duration, Instant},
    };

    let config =
        ServeConfig::parse("0", &["disorder:1/torst/tlsrec:1+s"]).map_err(io::Error::other)?;
    let server = Server::start(config, Policy::default().with_verified_packet_hook(attach))?;
    let origin = TcpListener::bind("127.0.0.1:0")?;
    origin.set_nonblocking(true)?;
    let wait = Duration::from_secs(5);
    let accept = || -> io::Result<TcpStream> {
        let start = Instant::now();
        loop {
            match origin.accept() {
                Ok((s, _)) => {
                    s.set_nonblocking(false)?;
                    s.set_read_timeout(Some(wait))?;
                    s.set_write_timeout(Some(wait))?;
                    return Ok(s);
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock && start.elapsed() < wait => {
                    thread::sleep(Duration::from_millis(5));
                }
                Err(e) => return Err(e),
            }
        }
    };
    let mut client = TcpStream::connect(("127.0.0.1", server.port()))?;
    client.set_read_timeout(Some(wait))?;
    client.set_write_timeout(Some(wait))?;
    client.write_all(&[5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1])?;
    client.write_all(&origin.local_addr()?.port().to_be_bytes())?;
    let mut reply = [0; 12];
    client.read_exact(&mut reply)?;
    if reply[..4] != [5, 0, 5, 0] {
        return Err(io::Error::other("SOCKS negotiation failed"));
    }
    let data = fixture();
    client.write_all(&data)?;
    let mut first = accept()?;
    let mut got = [0; 128];
    first.read_exact(&mut got)?;
    if data != got {
        return Err(io::Error::other("initial handshake mismatch"));
    }
    socket2::SockRef::from(&first).set_linger(Some(Duration::ZERO))?;
    drop(first);
    let mut second = accept()?;
    let mut records = [0; 133];
    second.read_exact(&mut records)?;
    if records[..5] != [22, 3, 1, 0, 57]
        || records[5..62] != data[5..62]
        || records[62..67] != [22, 3, 1, 0, 66]
        || records[67..] != data[62..]
    {
        return Err(io::Error::other("fallback record mismatch"));
    }
    second.write_all(b"ok")?;
    let mut response = [0; 2];
    client.read_exact(&mut response)?;
    if response != *b"ok" {
        return Err(io::Error::other("fallback response mismatch"));
    }
    println!("PASS disorder:1 + torst reset + tlsrec:1+s (same SOCKS tunnel)");
    Ok(())
}
