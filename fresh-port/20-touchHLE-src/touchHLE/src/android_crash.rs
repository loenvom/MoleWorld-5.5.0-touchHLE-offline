//! Android 诊断：原生崩溃信号处理 + 运行时信息（线程栈大小 / 页大小）。
//!
//! 只在 Android 编译。信号处理函数里只用原始 libc 调用（write/open/read/close/sigaction/kill）
//! 和栈上缓冲区，避免 Rust 分配/格式化/加锁，尽量满足异步信号安全。
//! 崩溃信息写到应用外部文件目录的 `crash_native.txt`，Java 侧 `CrashLogManager`
//! 会在下次启动时把它复制到「下载/MoleWorldLogs/」，方便用户不用 adb 就能取到。

use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};

static CRASH_FD: AtomicI32 = AtomicI32::new(-1);
static HANDLER_ACTIVE: AtomicBool = AtomicBool::new(false);

const SIGNALS: [libc::c_int; 5] = [
    libc::SIGSEGV,
    libc::SIGABRT,
    libc::SIGILL,
    libc::SIGBUS,
    libc::SIGFPE,
];

// 安装前的处理函数，用于链式调用（ART / bionic 可能给 SIGSEGV 等装过处理器）。
static mut OLD_HANDLER: [usize; 5] = [0; 5];
static mut OLD_FLAGS: [libc::c_int; 5] = [0; 5];

extern "C" {
    fn pthread_getattr_np(thread: libc::pthread_t, attr: *mut libc::pthread_attr_t) -> libc::c_int;
    fn pthread_attr_getstack(
        attr: *const libc::pthread_attr_t,
        stackaddr: *mut *mut libc::c_void,
        stacksize: *mut libc::size_t,
    ) -> libc::c_int;
}

fn crash_file_path() -> Option<std::path::PathBuf> {
    let base = crate::paths::user_data_base_path().into_owned();
    if std::fs::create_dir_all(&base).is_ok() {
        let path = base.join("crash_native.txt");
        if std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&path)
            .is_ok()
        {
            return Some(path);
        }
    }
    let fallback = std::env::temp_dir().join("crash_native.txt");
    let _ = std::fs::create_dir_all(std::env::temp_dir());
    Some(fallback)
}

/// 安装 SIGSEGV/SIGABRT/SIGILL/SIGBUS/SIGFPE 处理器。应在 SDL_main 最前面调用。
pub fn install() {
    let path = crash_file_path();
    if let Some(p) = path.as_ref() {
        if let Ok(cpath) = std::ffi::CString::new(p.to_string_lossy().as_bytes()) {
            let fd = unsafe {
                libc::open(
                    cpath.as_ptr(),
                    libc::O_WRONLY | libc::O_CREAT | libc::O_APPEND | libc::O_CLOEXEC,
                    0o644,
                )
            };
            if fd >= 0 {
                CRASH_FD.store(fd, Ordering::Release);
            }
        }
    }

    static mut ALT_STACK: [u8; 256 * 1024] = [0; 256 * 1024];
    unsafe {
        let ss = libc::stack_t {
            ss_sp: std::ptr::addr_of_mut!(ALT_STACK).cast(),
            ss_flags: 0,
            ss_size: 256 * 1024,
        };
        libc::sigaltstack(&ss, std::ptr::null_mut());

        let mut sa: libc::sigaction = std::mem::zeroed();
        sa.sa_sigaction = crash_handler as usize;
        sa.sa_flags = libc::SA_SIGINFO | libc::SA_ONSTACK;
        libc::sigemptyset(&mut sa.sa_mask);

        for (i, sig) in SIGNALS.iter().enumerate() {
            let mut old: libc::sigaction = std::mem::zeroed();
            if libc::sigaction(*sig, &sa, &mut old) == 0 {
                OLD_HANDLER[i] = old.sa_sigaction;
                OLD_FLAGS[i] = old.sa_flags;
            }
        }
    }

    if let Some(p) = path {
        log!("[安卓诊断] 原生崩溃处理器已安装，信号日志写入 {:?}", p);
    }
}

/// 记录 SDLThread 的实际栈大小和系统页大小，确认 Java 层 16MB 栈是否真的生效。
pub fn log_runtime_info() {
    let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
    let mut attr: libc::pthread_attr_t = unsafe { std::mem::zeroed() };
    let rc = unsafe { pthread_getattr_np(libc::pthread_self(), &mut attr) };
    if rc == 0 {
        let mut base: *mut libc::c_void = std::ptr::null_mut();
        let mut size: libc::size_t = 0;
        let rc2 = unsafe { pthread_attr_getstack(&attr, &mut base, &mut size) };
        unsafe { libc::pthread_attr_destroy(&mut attr) };
        if rc2 == 0 {
            log!(
                "[安卓诊断] 当前线程栈: base={:?} size={} KiB ({} MiB), page_size={}",
                base,
                size / 1024,
                size / (1024 * 1024),
                page
            );
        } else {
            log!(
                "[安卓诊断] pthread_attr_getstack 失败 rc={}, page_size={}",
                rc2,
                page
            );
        }
    } else {
        log!(
            "[安卓诊断] pthread_getattr_np 失败 rc={}, page_size={}",
            rc,
            page
        );
    }
}

fn signal_name(sig: libc::c_int) -> &'static [u8] {
    match sig {
        libc::SIGSEGV => b"SIGSEGV",
        libc::SIGABRT => b"SIGABRT",
        libc::SIGILL => b"SIGILL",
        libc::SIGBUS => b"SIGBUS",
        libc::SIGFPE => b"SIGFPE",
        _ => b"SIG?",
    }
}

unsafe fn w_bytes(fd: libc::c_int, mut buf: &[u8]) {
    while !buf.is_empty() {
        let n = libc::write(fd, buf.as_ptr().cast(), buf.len());
        if n <= 0 {
            break;
        }
        buf = &buf[n as usize..];
    }
}

unsafe fn w_str(fd: libc::c_int, s: &[u8]) {
    w_bytes(fd, s);
}

unsafe fn w_u64(fd: libc::c_int, mut v: u64) {
    let mut buf = [0u8; 20];
    let mut i = buf.len();
    if v == 0 {
        w_str(fd, b"0");
        return;
    }
    while v > 0 {
        i -= 1;
        buf[i] = b'0' + (v % 10) as u8;
        v /= 10;
    }
    w_bytes(fd, &buf[i..]);
}

unsafe fn w_hex(fd: libc::c_int, v: u64) {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut buf = [0u8; 16];
    let mut i = buf.len();
    let mut x = v;
    loop {
        i -= 1;
        buf[i] = HEX[(x & 0xf) as usize];
        x >>= 4;
        if x == 0 || i == 0 {
            break;
        }
    }
    w_bytes(fd, &buf[i..]);
}

unsafe fn dump_file(fd: libc::c_int, path: &[u8], max_bytes: usize) {
    let pfd = libc::open(path.as_ptr().cast(), libc::O_RDONLY | libc::O_CLOEXEC);
    if pfd < 0 {
        return;
    }
    let mut buf = [0u8; 4096];
    let mut total = 0usize;
    loop {
        let n = libc::read(pfd, buf.as_mut_ptr().cast(), buf.len());
        if n <= 0 {
            break;
        }
        let n = n as usize;
        let take = if total + n > max_bytes {
            max_bytes - total
        } else {
            n
        };
        if take > 0 {
            w_bytes(fd, &buf[..take]);
            total += take;
        }
        if total >= max_bytes {
            break;
        }
    }
    libc::close(pfd);
}

struct TraceState {
    fd: libc::c_int,
    count: i32,
}

type UnwindTraceFn = extern "C" fn(*mut libc::c_void, *mut libc::c_void) -> libc::c_int;
extern "C" {
    fn _Unwind_Backtrace(trace: UnwindTraceFn, arg: *mut libc::c_void) -> libc::c_int;
    fn _Unwind_GetIP(ctx: *mut libc::c_void) -> usize;
    fn _Unwind_GetCFA(ctx: *mut libc::c_void) -> usize;
}

extern "C" fn unwind_trace(ctx: *mut libc::c_void, arg: *mut libc::c_void) -> libc::c_int {
    if arg.is_null() {
        return 5;
    }
    let st = unsafe { &mut *(arg as *mut TraceState) };
    let ip = unsafe { _Unwind_GetIP(ctx) };
    let cfa = unsafe { _Unwind_GetCFA(ctx) };
    unsafe {
        w_str(st.fd, b"  #");
        w_u64(st.fd, st.count as u64);
        w_str(st.fd, b" pc=0x");
        w_hex(st.fd, ip as u64);
        w_str(st.fd, b" cfa=0x");
        w_hex(st.fd, cfa as u64);
        w_str(st.fd, b"\n");
    }
    st.count += 1;
    if st.count >= 64 {
        5 // _URC_END_OF_STACK
    } else {
        0 // _URC_NO_REASON -> continue
    }
}

extern "C" fn crash_handler(
    sig: libc::c_int,
    info: *mut libc::siginfo_t,
    uctx: *mut libc::c_void,
) {
    // 重入保护：如果处理函数自己又崩了，直接恢复默认处理并让进程退出。
    if HANDLER_ACTIVE.swap(true, Ordering::AcqRel) {
        unsafe {
            let mut dfl: libc::sigaction = std::mem::zeroed();
            dfl.sa_sigaction = libc::SIG_DFL as usize;
            libc::sigaction(sig, &dfl, std::ptr::null_mut());
            libc::kill(libc::getpid(), sig);
            libc::_exit(128 + sig);
        }
    }

    let fd = CRASH_FD.load(Ordering::Acquire);
    if fd >= 0 {
        unsafe {
            w_str(fd, b"\n===== NATIVE CRASH =====\n");
            w_str(fd, b"signal=");
            w_u64(fd, sig as u64);
            w_str(fd, b" ");
            w_str(fd, signal_name(sig));
            w_str(fd, b" tid=");
            w_u64(fd, libc::syscall(libc::SYS_gettid) as u64);
            w_str(fd, b" pid=");
            w_u64(fd, libc::getpid() as u64);
            w_str(fd, b" time=");
            w_u64(fd, libc::time(std::ptr::null_mut()) as u64);
            w_str(fd, b"\n");

            if !info.is_null() {
                let si_code = (*info).si_code;
                w_str(fd, b"si_code=");
                w_u64(fd, si_code as u64);
                // bionic 的 siginfo_t 在 si_signo/si_errno/si_code/4字节填充之后是 union，
                // 对 SIGSEGV/SIGBUS/SIGILL/SIGFPE，偏移 16 处就是 fault address（64 位）。
                let addr = *((info as *const u8).add(16) as *const usize);
                w_str(fd, b" fault_addr=0x");
                w_hex(fd, addr as u64);
                w_str(fd, b"\n");
            }

            if !uctx.is_null() {
                let uc = &*(uctx as *const libc::ucontext_t);
                let mc = &uc.uc_mcontext;
                w_str(fd, b"fault_address=0x");
                w_hex(fd, mc.fault_address as u64);
                w_str(fd, b"\n");
                for (i, r) in mc.regs.iter().enumerate() {
                    w_str(fd, b"x");
                    w_u64(fd, i as u64);
                    w_str(fd, b"=0x");
                    w_hex(fd, *r as u64);
                    if i % 4 == 3 {
                        w_str(fd, b"\n");
                    } else {
                        w_str(fd, b" ");
                    }
                }
                w_str(fd, b"\nsp=0x");
                w_hex(fd, mc.sp as u64);
                w_str(fd, b" pc=0x");
                w_hex(fd, mc.pc as u64);
                w_str(fd, b" pstate=0x");
                w_hex(fd, mc.pstate as u64);
                w_str(fd, b"\n");
            }

            w_str(fd, b"--- backtrace (pc cfa) ---\n");
            let mut st = TraceState { fd, count: 0 };
            _Unwind_Backtrace(unwind_trace, (&mut st as *mut TraceState).cast());

            w_str(fd, b"--- /proc/self/maps ---\n");
            dump_file(fd, b"/proc/self/maps\0", 512 * 1024);
            w_str(fd, b"===== END NATIVE CRASH =====\n");
        }
    }

    // 链式调用安装前的处理器（可能是 ART/bionic 的）；没有就恢复默认并重新发信号，
    // 让系统照常产生 tombstone / 崩溃记录。
    let mut old_handler = 0usize;
    let mut old_flags = 0i32;
    unsafe {
        for (i, s) in SIGNALS.iter().enumerate() {
            if *s == sig {
                old_handler = OLD_HANDLER[i];
                old_flags = OLD_FLAGS[i];
                break;
            }
        }
    }
    if old_handler != 0
        && old_handler != libc::SIG_DFL as usize
        && old_handler != libc::SIG_IGN as usize
    {
        let pc_before = if uctx.is_null() {
            0
        } else {
            unsafe { (*(uctx as *const libc::ucontext_t)).uc_mcontext.pc }
        };
        unsafe {
            if old_flags & libc::SA_SIGINFO != 0 {
                let f: extern "C" fn(libc::c_int, *mut libc::siginfo_t, *mut libc::c_void) =
                    std::mem::transmute(old_handler);
                f(sig, info, uctx);
            } else {
                let f: extern "C" fn(libc::c_int) = std::mem::transmute(old_handler);
                f(sig);
            }
        }
        let pc_after = if uctx.is_null() {
            0
        } else {
            unsafe { (*(uctx as *const libc::ucontext_t)).uc_mcontext.pc }
        };
        if pc_after != pc_before {
            // 旧处理器修好了现场（例如 ART 处理了隐式空指针检查），下次崩溃还能继续记录。
            HANDLER_ACTIVE.store(false, Ordering::Release);
        }
        return;
    }

    unsafe {
        let mut dfl: libc::sigaction = std::mem::zeroed();
        dfl.sa_sigaction = libc::SIG_DFL as usize;
        libc::sigaction(sig, &dfl, std::ptr::null_mut());
        let mut set: libc::sigset_t = std::mem::zeroed();
        libc::sigemptyset(&mut set);
        libc::sigaddset(&mut set, sig);
        libc::sigprocmask(libc::SIG_UNBLOCK, &set, std::ptr::null_mut());
        libc::kill(libc::getpid(), sig);
        libc::_exit(128 + sig);
    }
}
