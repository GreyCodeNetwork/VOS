//! The rootless engine's GPU server: guest gfxstream-vk connects to it
//! over kumquat's socket, and it renders through the host's Vulkan.
//!
//! Usage: vine_kumquat GPU_SOCKET GRALLOC_SOCKET [AHB_SOCKET]
//!
//! The guest's gralloc allocates its buffers on GRALLOC_SOCKET (see the
//! wayondroid patch to the kumquat server). AHB_SOCKET, an abstract
//! SOCK_SEQPACKET name, hands the app a resource's AHardwareBuffer so it
//! can show guest frames without copying them: the app sends a u32
//! resource id, gets a u32 status (0: ok) and then the buffer, in
//! AHardwareBuffer_sendHandleToUnixSocket's format.

use std::ffi::CStr;
use std::os::raw::c_int;

use kumquat_virtio::kumquat::KumquatBuilder;
use kumquat_virtio::kumquat_gpu::{KumquatGpu, EXPORT_BORROWED, REFUSED_FORMATS};

// Needs /dev/udmabuf, which apps may not open; FATAL when it fails
const FEATURES: &str = "VulkanAllocateHostVisibleAsUdmabuf:disabled";

#[repr(C)]
struct NativeHandle {
    version: c_int,
    num_fds: c_int,
    num_ints: c_int,
    data: [c_int; 0],
}

type GetNativeHandle = unsafe extern "C" fn(*const libc::c_void) -> *const NativeHandle;
type SendHandle = unsafe extern "C" fn(*const libc::c_void, c_int) -> c_int;
type Release = unsafe extern "C" fn(*mut libc::c_void);

extern "C" {
    // libgfxstream_backend (gfxstream patch 02): a ColorBuffer's AHB, acquired
    fn tawc_gfxstream_lookup_ahb(handle: u32) -> *mut libc::c_void;
}

fn nativewindow(name: &CStr) -> *mut libc::c_void {
    static LIB: std::sync::OnceLock<usize> = std::sync::OnceLock::new();
    let lib = *LIB.get_or_init(|| unsafe {
        let lib = libc::dlopen(c"libnativewindow.so".as_ptr(), libc::RTLD_NOW);
        if lib.is_null() {
            eprintln!("vine_kumquat: dlopen libnativewindow.so: {}", CStr::from_ptr(libc::dlerror()).to_string_lossy());
        }
        lib as usize
    });
    if lib == 0 {
        return std::ptr::null_mut();
    }
    unsafe { libc::dlsym(lib as *mut libc::c_void, name.as_ptr()) }
}

fn get_native_handle() -> Option<GetNativeHandle> {
    let sym = nativewindow(c"AHardwareBuffer_getNativeHandle");
    (!sym.is_null()).then(|| unsafe { std::mem::transmute::<*mut libc::c_void, GetNativeHandle>(sym) })
}

/// nestbox: which of a buffer's files is its memory. The first one on Adreno; Mali phones put a
/// read-only one with the allocator's own notes ("gralloc_extra") in front, which the guest can't
/// map. So: the first that can be written and is big enough. None: the first, as always.
fn memory_fd(fds: &[c_int], size: i64) -> usize {
    fds.iter()
        .position(|&fd| unsafe {
            let flags = libc::fcntl(fd, libc::F_GETFL);
            flags >= 0
                && flags & libc::O_ACCMODE == libc::O_RDWR
                && libc::lseek(fd, 0, libc::SEEK_END) >= size
                && !std::fs::read_to_string(format!("/proc/self/fdinfo/{fd}")).is_ok_and(|i| i.contains("gralloc_extra"))
        })
        .unwrap_or(0)
}

/// Bytes of a buffer made for plain memory (AHARDWAREBUFFER_FORMAT_BLOB: its width); 1 if not known
fn blob_size(ahb: i64) -> i64 {
    type Describe = unsafe extern "C" fn(*const libc::c_void, *mut [u32; 10]);
    static DESCRIBE: std::sync::OnceLock<usize> = std::sync::OnceLock::new();
    let f = *DESCRIBE.get_or_init(|| nativewindow(c"AHardwareBuffer_describe") as usize);
    let mut desc = [0u32; 10]; // width, height, layers, format, usage (64 bits), stride, reserved
    if f != 0 {
        unsafe { std::mem::transmute::<usize, Describe>(f)(ahb as *const libc::c_void, &mut desc) };
    }
    if desc[3] == 0x21 { desc[0] as i64 } else { 1 }
}

/// Host-visible memory is an AHB; the guest maps its gralloc dmabuf.
fn ahb_export(ahb: i64) -> Result<i32, ()> {
    static TOLD: std::sync::Once = std::sync::Once::new();
    let get = get_native_handle().ok_or(())?;
    let nh = unsafe { get(ahb as *const libc::c_void) };
    let dup = if nh.is_null() || unsafe { (*nh).num_fds } < 1 {
        -1
    } else {
        let fds = unsafe { std::slice::from_raw_parts((*nh).data.as_ptr(), (*nh).num_fds as usize) };
        let i = memory_fd(fds, blob_size(ahb));
        TOLD.call_once(|| eprintln!("vine_kumquat: buffers have {} files, memory is file {}", fds.len(), i));
        unsafe { libc::dup(fds[i]) }
    };
    // nestbox: device memory's AHB comes with a reference, now ours. Kept,
    // it held every block of memory an app ever mapped.
    if !EXPORT_BORROWED.load(std::sync::atomic::Ordering::Relaxed) {
        let release = nativewindow(c"AHardwareBuffer_release");
        if !release.is_null() {
            unsafe { std::mem::transmute::<*mut libc::c_void, Release>(release)(ahb as *mut libc::c_void) };
        }
    }
    if dup < 0 { Err(()) } else { Ok(dup) }
}

/// nestbox: the buffer formats of the guest's gralloc (gralloc_gpu.c), as virgl numbers. The first
/// one, RGBA, no phone can do without.
const FORMATS: [u32; 6] = [67, 134, 7, 8, 94, 64];

/// Some drivers can't share an image of every format (R8 on Mali-G615), and gfxstream ends the whole
/// server over it. So the server asks for one of each in a second process, `--formats`, which may
/// die: what it didn't get is refused, and Android draws with another format.
fn try_formats(from: usize) {
    unsafe { libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL) };
    for sig in CRASHES {
        unsafe { libc::signal(sig, libc::SIG_DFL) };
    }
    let Ok(mut gpu) = KumquatGpu::new("gfxstream-vulkan".into(), FEATURES.into()) else { return };
    for format in &FORMATS[from..] {
        if gpu.gralloc_try(*format).is_ok() {
            println!("{format}");
        } else {
            println!("-{format}");
        }
    }
}

fn refused_formats() -> Vec<u32> {
    let mut refused = Vec::new();
    let mut from = 0;
    while from < FORMATS.len() {
        let Ok(exe) = std::env::current_exe() else { return Vec::new() };
        let Ok(mut child) = std::process::Command::new(exe)
            .args(["--formats", &from.to_string()])
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::null())
            .spawn()
        else {
            return Vec::new();
        };
        // A driver that hangs is no reason to keep the guest waiting
        let end = std::time::Instant::now() + std::time::Duration::from_secs(5);
        let done = loop {
            match child.try_wait() {
                Ok(Some(_)) => break true,
                Ok(None) if std::time::Instant::now() < end => std::thread::sleep(std::time::Duration::from_millis(20)),
                _ => break false,
            }
        };
        if !done {
            let _ = child.kill();
            let _ = child.wait();
            eprintln!("vine_kumquat: no answer about buffer formats");
            return refused;
        }
        let mut out = String::new();
        if let Some(mut o) = child.stdout.take() {
            let _ = std::io::Read::read_to_string(&mut o, &mut out);
        }
        let answers: Vec<&str> = out.split_whitespace().collect();
        refused.extend(answers.iter().filter_map(|a| a.strip_prefix('-')?.parse::<u32>().ok()));
        from += answers.len();
        if from < FORMATS.len() {
            refused.push(FORMATS[from]); // it died here
            from += 1;
        }
        if refused.contains(&FORMATS[0]) {
            return Vec::new(); // not about formats: the server itself will tell
        }
    }
    refused
}

/// Answers one app connection on the AHB socket until it closes
fn serve_ahb(fd: c_int, send: SendHandle, release: Release) {
    loop {
        let mut id = [0u8; 4];
        let n = unsafe { libc::recv(fd, id.as_mut_ptr().cast(), 4, 0) };
        if n != 4 {
            break;
        }
        let ahb = unsafe { tawc_gfxstream_lookup_ahb(u32::from_le_bytes(id)) };
        let status: u32 = if ahb.is_null() { 1 } else { 0 };
        let sent = unsafe { libc::send(fd, status.to_le_bytes().as_ptr().cast(), 4, libc::MSG_NOSIGNAL) } == 4
            && (ahb.is_null() || unsafe { send(ahb, fd) } == 0);
        if !ahb.is_null() {
            unsafe { release(ahb) };
        }
        if !sent {
            break;
        }
    }
    unsafe { libc::close(fd) };
}

fn listen_ahb(name: &str) {
    let send = nativewindow(c"AHardwareBuffer_sendHandleToUnixSocket");
    let release = nativewindow(c"AHardwareBuffer_release");
    if send.is_null() || release.is_null() {
        eprintln!("vine_kumquat: no AHardwareBuffer socket API, frames go through the CPU");
        return;
    }
    let send = unsafe { std::mem::transmute::<*mut libc::c_void, SendHandle>(send) };
    let release = unsafe { std::mem::transmute::<*mut libc::c_void, Release>(release) };
    let fd = unsafe { libc::socket(libc::AF_UNIX, libc::SOCK_SEQPACKET | libc::SOCK_CLOEXEC, 0) };
    let mut sa: libc::sockaddr_un = unsafe { std::mem::zeroed() };
    sa.sun_family = libc::AF_UNIX as libc::sa_family_t;
    let bytes = name.as_bytes();
    if fd < 0 || bytes.len() + 1 > sa.sun_path.len() {
        eprintln!("vine_kumquat: cannot make the AHB socket");
        return;
    }
    // Abstract: a leading NUL, no terminator
    for (i, b) in bytes.iter().enumerate() {
        sa.sun_path[i + 1] = *b as libc::c_char;
    }
    let len = (std::mem::size_of::<libc::sa_family_t>() + 1 + bytes.len()) as libc::socklen_t;
    if unsafe { libc::bind(fd, (&sa as *const libc::sockaddr_un).cast(), len) } != 0
        || unsafe { libc::listen(fd, 4) } != 0
    {
        eprintln!("vine_kumquat: AHB socket {}: {}", name, std::io::Error::last_os_error());
        unsafe { libc::close(fd) };
        return;
    }
    std::thread::spawn(move || loop {
        let c = unsafe { libc::accept4(fd, std::ptr::null_mut(), std::ptr::null_mut(), libc::SOCK_CLOEXEC) };
        if c >= 0 {
            std::thread::spawn(move || serve_ahb(c, send, release));
        } else if std::io::Error::last_os_error().raw_os_error() != Some(libc::EINTR) {
            eprintln!("vine_kumquat: AHB socket accept: {}", std::io::Error::last_os_error());
            return;
        }
    });
}

/// kumquat and rutabaga log through `log`; send it to our log file
struct StderrLog;

impl log::Log for StderrLog {
    fn enabled(&self, m: &log::Metadata) -> bool {
        m.level() <= log::Level::Warn
    }
    fn log(&self, r: &log::Record) {
        if self.enabled(r.metadata()) {
            eprintln!("vine_kumquat: {} {}", r.level(), r.args());
        }
    }
    fn flush(&self) {}
}

static LOGGER: StderrLog = StderrLog;

/// On asymmetric big.LITTLE/dynamIQ SoCs, keep GPU worker threads off slow efficiency cores.
fn pin_performance_cpus() {
    let mut freqs: Vec<(usize, u64)> = Vec::new();
    for cpu in 0..64 {
        let path = format!("/sys/devices/system/cpu/cpu{}/cpufreq/cpuinfo_max_freq", cpu);
        if let Ok(s) = std::fs::read_to_string(&path) {
            if let Ok(khz) = s.trim().parse::<u64>() {
                freqs.push((cpu, khz));
            }
        }
    }
    if freqs.len() < 4 {
        return;
    }
    let min_khz = freqs.iter().map(|&(_, k)| k).min().unwrap_or(0);
    let max_khz = freqs.iter().map(|&(_, k)| k).max().unwrap_or(0);
    if max_khz <= min_khz {
        return;
    }
    let fast: Vec<usize> = freqs
        .iter()
        .filter(|&&(_, k)| k > min_khz)
        .map(|&(c, _)| c)
        .collect();
    if fast.len() < 3 {
        return;
    }
    unsafe {
        let mut set: libc::cpu_set_t = std::mem::zeroed();
        libc::CPU_ZERO(&mut set);
        for cpu in fast {
            libc::CPU_SET(cpu, &mut set);
        }
        let _ = libc::sched_setaffinity(0, std::mem::size_of::<libc::cpu_set_t>(), &set);
    }
}

/// nestbox: a crash writes where it happened to the log. An app's child gets no tombstone.
extern "C" fn on_crash(sig: c_int, info: *mut libc::siginfo_t, ctx: *mut libc::c_void) {
    // A second fault, in here, ends the process with what is written so far
    unsafe { libc::signal(sig, libc::SIG_DFL) };
    let m = unsafe { &(*(ctx as *const libc::ucontext_t)).uc_mcontext };
    let mut name = [0u8; 17];
    unsafe { libc::prctl(libc::PR_GET_NAME, name.as_mut_ptr()) };
    let name = CStr::from_bytes_until_nul(&name).unwrap_or(c"?").to_string_lossy();
    eprintln!("vine_kumquat: crash, signal {} at {:#x}, thread {}", sig, unsafe { (*info).si_addr() } as usize, name);
    let frame = |pc: usize| {
        let mut d: libc::Dl_info = unsafe { std::mem::zeroed() };
        if unsafe { libc::dladdr(pc as *const libc::c_void, &mut d) } == 0 || d.dli_fname.is_null() {
            return eprintln!("  {:#x}", pc);
        }
        let file = unsafe { CStr::from_ptr(d.dli_fname) }.to_string_lossy();
        let sym = if d.dli_sname.is_null() { "".into() } else { unsafe { CStr::from_ptr(d.dli_sname) }.to_string_lossy() };
        eprintln!("  {}+{:#x} {}", file.rsplit('/').next().unwrap_or(""), pc - d.dli_fbase as usize, sym);
    };
    const ADDR: usize = (1 << 48) - 1; // without a pointer signature
    frame(m.pc as usize);
    frame(m.regs[30] as usize & ADDR);
    let (mut fp, top) = (m.regs[29] as usize, m.sp as usize + (1 << 20));
    let mut low = m.sp as usize;
    for _ in 0..40 {
        if fp < low || fp >= top || fp % 8 != 0 {
            break;
        }
        let [next, lr] = unsafe { *(fp as *const [usize; 2]) };
        frame(lr & ADDR);
        low = fp + 16;
        fp = next;
    }
    unsafe { libc::raise(sig) };
}

/// nestbox: gfxstream blocks every signal in its threads, and the kernel ends a process that faults with
/// the fault's signal blocked, without a word. Exported (build_gpu_server.sh), so its library calls this one.
#[no_mangle]
pub unsafe extern "C" fn pthread_sigmask(how: c_int, set: *const libc::sigset_t, old: *mut libc::sigset_t) -> c_int {
    type Real = unsafe extern "C" fn(c_int, *const libc::sigset_t, *mut libc::sigset_t) -> c_int;
    static REAL: std::sync::OnceLock<usize> = std::sync::OnceLock::new();
    let real = *REAL.get_or_init(|| libc::dlsym(libc::RTLD_NEXT, c"pthread_sigmask".as_ptr()) as usize);
    let real = std::mem::transmute::<usize, Real>(real);
    if set.is_null() || how == libc::SIG_UNBLOCK {
        return real(how, set, old);
    }
    let mut kept = *set;
    for sig in CRASHES {
        libc::sigdelset(&mut kept, sig);
    }
    real(how, &kept, old)
}

const CRASHES: [c_int; 5] = [libc::SIGSEGV, libc::SIGBUS, libc::SIGABRT, libc::SIGILL, libc::SIGTRAP];

fn catch_crashes() {
    let mut sa: libc::sigaction = unsafe { std::mem::zeroed() };
    sa.sa_sigaction = on_crash as *const () as usize;
    sa.sa_flags = libc::SA_SIGINFO | libc::SA_ONSTACK;
    for sig in CRASHES {
        unsafe { libc::sigaction(sig, &sa, std::ptr::null_mut()) };
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() == 3 && args[1] == "--formats" {
        try_formats(args[2].parse().unwrap_or(0).min(FORMATS.len()));
        // Not through exit handlers: the renderer's threads still run
        unsafe { libc::_exit(0) };
    }
    std::thread::spawn(|| {
        let refused = refused_formats();
        if !refused.is_empty() {
            eprintln!("vine_kumquat: this GPU can't share buffer formats {:?}, the guest uses others", refused);
        }
        let _ = REFUSED_FORMATS.set(refused);
    });
    catch_crashes();
    let _ = log::set_logger(&LOGGER).map(|()| log::set_max_level(log::LevelFilter::Warn));
    // Match guest RenderThread (-10) / RenderEngine (-8) priority so CFS does not starve the GPU server.
    unsafe {
        libc::setpriority(libc::PRIO_PROCESS, 0, -10);
    }
    pin_performance_cpus();
    if args.len() != 3 && args.len() != 4 {
        eprintln!("usage: vine_kumquat GPU_SOCKET GRALLOC_SOCKET [AHB_SOCKET]");
        std::process::exit(2);
    }
    let socket = args[1].clone();
    let _ = kumquat_virtio::rutabaga_gfx::set_ahb_export_callback(ahb_export);
    let _ = std::fs::remove_file(&socket);
    let mut kumquat = match KumquatBuilder::new()
        .set_capset_names("gfxstream-vulkan".into())
        .set_renderer_features(FEATURES.into())
        .set_gpu_socket(Some(socket.clone()))
        .set_gralloc_socket(Some(args[2].clone()))
        .build()
    {
        Ok(k) => k,
        Err(e) => {
            eprintln!("vine_kumquat: {:?}", e);
            std::process::exit(1);
        }
    };
    if let Some(name) = args.get(3).filter(|n| !n.is_empty()) {
        listen_ahb(name);
    }
    eprintln!("vine_kumquat: listening on {}", socket);
    loop {
        if let Err(e) = kumquat.run() {
            eprintln!("vine_kumquat: {:?}", e);
            std::process::exit(1);
        }
    }
}
