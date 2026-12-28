//! Windows x64 only. WinDivert 2.2 ABI. Never install a driver or search PATH.
use std::{ffi::CString, io, net::TcpStream, os::windows::ffi::OsStrExt, sync::OnceLock, thread};

#[link(name = "kernel32")]
extern "system" {
    fn LoadLibraryExW(path: *const u16, file: usize, flags: u32) -> usize;
    fn GetProcAddress(module: usize, name: *const u8) -> usize;
}

#[repr(C, align(8))]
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
fn open(filter: &str) -> io::Result<isize> {
    let filter = CString::new(filter)?;
    // NETWORK layer, NO_INSTALL. Filter storage lives through the call.
    let h = unsafe { (api()?.open)(filter.as_ptr(), 0, 0, 0x10) };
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

fn relay(api: &Api, h: isize) {
    let mut buffer = vec![0u8; 65575];
    let mut changed = false;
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
            let ok = unsafe {
                (api.send)(
                    h,
                    data.as_ptr(),
                    data.len() as u32,
                    std::ptr::null_mut(),
                    address,
                )
            };
            if ok == 0 {
                eprintln!("WinDivert send: {}", io::Error::last_os_error());
            }
            ok != 0
        };
        if !changed {
            if let Some([mut first, mut rest]) = crate::packet::segment(raw) {
                let mut a = Address(addr.0);
                let mut b = Address(addr.0);
                let valid = |data: &mut [u8], address: &mut Address| unsafe {
                    (api.checksums)(data.as_mut_ptr(), data.len() as u32, address, 0) != 0
                };
                if valid(&mut first, &mut a)
                    && valid(&mut rest, &mut b)
                    && send(&rest, &b)
                    && send(&first, &a)
                {
                    changed = true;
                    // Stop diverting application data after the first ClientHello.
                    // Recv still drains packets already queued by the driver.
                    unsafe {
                        (api.shutdown)(h, 1);
                    }
                    eprintln!("packet: reordered ClientHello");
                    continue;
                }
            }
        }
        send(raw, &addr);
    }
}

pub fn attach(stream: &TcpStream) -> io::Result<Box<dyn Send>> {
    let src = stream.local_addr()?;
    let dst = stream.peer_addr()?;
    let api = api()?;
    let h=open(&format!("outbound and ip and tcp and ip.SrcAddr == {} and ip.DstAddr == {} and tcp.SrcPort == {} and tcp.DstPort == {} and tcp.PayloadLength > 0",src.ip(),dst.ip(),src.port(),dst.port()))?;
    let mut guard = Guard(api, h, None);
    guard.2 = Some(thread::Builder::new().spawn(move || relay(api, h))?);
    Ok(Box::new(guard))
}
