//! Keeping the emulation thread fast on a phone.
//!
//! The thread runs in short bursts (fill the audio ring, sleep, again): to the kernel it looks
//! like light work, so the CPU clock is lowered and a burst can then take longer than the audio
//! it has to make, and the audio breaks up. Two remedies:
//!
//! - the Performance Hint API (Android 13+, NDK `APerformanceHint_*`): every window of
//!   `WINDOW` the thread reports how long it ran, against a target of half the window. Running
//!   longer than that asks for a higher clock (or a faster core), so the thread keeps headroom;
//! - the thread's affinity: only the fastest cores (those within 3/4 of the top clock), so it is
//!   never left on a slow core.
//!
//! Both are looked up at run time (minSdk is 26): without them nothing changes.
use std::time::{Duration, Instant};

/// How often the thread's work is reported.
const WINDOW: Duration = Duration::from_millis(5);
/// The work asked for in a window: at most half of it.
const TARGET: Duration = Duration::from_micros(2500);

pub struct Hint {
    #[cfg(target_os = "android")]
    session: *mut std::ffi::c_void,
    #[cfg(target_os = "android")]
    report: Option<unsafe extern "C" fn(*mut std::ffi::c_void, i64) -> i32>,
    #[cfg(target_os = "android")]
    close: Option<unsafe extern "C" fn(*mut std::ffi::c_void)>,
    window_start: Instant,
    busy: Duration,
}

impl Hint {
    /// For the calling thread.
    pub fn for_this_thread() -> Hint {
        #[cfg(target_os = "android")]
        unsafe {
            type GetManager = unsafe extern "C" fn() -> *mut std::ffi::c_void;
            type Create = unsafe extern "C" fn(*mut std::ffi::c_void, *const i32, usize, i64) -> *mut std::ffi::c_void;
            let lib = libc::dlopen(c"libandroid.so".as_ptr(), libc::RTLD_NOW);
            let sym = |name: &std::ffi::CStr| if lib.is_null() { std::ptr::null_mut() } else { libc::dlsym(lib, name.as_ptr()) };
            let get = sym(c"APerformanceHint_getManager");
            let create = sym(c"APerformanceHint_createSession");
            let report = sym(c"APerformanceHint_reportActualWorkDuration");
            let close = sym(c"APerformanceHint_closeSession");
            let mut session = std::ptr::null_mut();
            if !get.is_null() && !create.is_null() && !report.is_null() && !close.is_null() {
                let get: GetManager = std::mem::transmute(get);
                let create: Create = std::mem::transmute(create);
                let mgr = get();
                if !mgr.is_null() {
                    let tid = libc::gettid();
                    session = create(mgr, &tid, 1, TARGET.as_nanos() as i64);
                }
            }
            Hint {
                report: if session.is_null() { None } else { Some(std::mem::transmute(report)) },
                close: if session.is_null() { None } else { Some(std::mem::transmute(close)) },
                session,
                window_start: Instant::now(),
                busy: Duration::ZERO,
            }
        }
        #[cfg(not(target_os = "android"))]
        Hint { window_start: Instant::now(), busy: Duration::ZERO }
    }

    /// Whether the system took the hint session.
    pub fn active(&self) -> bool {
        #[cfg(target_os = "android")]
        return !self.session.is_null();
        #[cfg(not(target_os = "android"))]
        false
    }

    /// The thread worked for `d`; every WINDOW the window's sum goes to the system.
    pub fn worked(&mut self, d: Duration) {
        self.busy += d;
        if self.window_start.elapsed() < WINDOW {
            return;
        }
        #[cfg(target_os = "android")]
        if let Some(report) = self.report {
            // SAFETY: a live session from createSession, used on its own thread only.
            unsafe {
                report(self.session, self.busy.as_nanos().max(1) as i64);
            }
        }
        self.busy = Duration::ZERO;
        self.window_start = Instant::now();
    }
}

impl Drop for Hint {
    fn drop(&mut self) {
        #[cfg(target_os = "android")]
        if let Some(close) = self.close {
            // SAFETY: as in `worked`; the session is not used after this.
            unsafe { close(self.session) }
        }
    }
}

/// Keep the calling thread on the fastest cores (cpufreq's cpuinfo_max_freq within 3/4 of the
/// top one). Returns how many cores it may use, or None when it was left as it was.
pub fn fast_cores_only() -> Option<usize> {
    let n = std::thread::available_parallelism().map(|n| n.get()).unwrap_or(1).max(1);
    let max: Vec<(usize, u64)> = (0..n.max(16))
        .filter_map(|c| {
            let f = std::fs::read_to_string(format!("/sys/devices/system/cpu/cpu{c}/cpufreq/cpuinfo_max_freq")).ok()?;
            Some((c, f.trim().parse().ok()?))
        })
        .collect();
    let top = max.iter().map(|x| x.1).max()?;
    let fast: Vec<usize> = max.iter().filter(|x| x.1 * 4 >= top * 3).map(|x| x.0).collect();
    if fast.is_empty() || fast.len() == max.len() {
        return None;
    }
    #[cfg(any(target_os = "android", target_os = "linux"))]
    unsafe {
        let mut set: libc::cpu_set_t = std::mem::zeroed();
        for &c in &fast {
            libc::CPU_SET(c, &mut set);
        }
        if libc::sched_setaffinity(0, std::mem::size_of::<libc::cpu_set_t>(), &set) != 0 {
            return None;
        }
    }
    Some(fast.len())
}
