//! Audio out through AAudio (Android 8+), straight from the NDK: a low-latency float stream at
//! the device's own rate, fed from the emulator's ring of 44.1 kHz frames with a cubic
//! (Catmull-Rom) resampler. The callback never blocks, locks or allocates.

use crate::ring::Ring;
use std::ffi::c_void;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::Arc;

#[allow(non_camel_case_types)]
type aaudio_result_t = i32;
#[repr(C)]
pub struct AAudioStreamBuilder {
    _p: [u8; 0],
}
#[repr(C)]
pub struct AAudioStream {
    _p: [u8; 0],
}
type DataCallback = extern "C" fn(*mut AAudioStream, *mut c_void, *mut c_void, i32) -> i32;
type ErrorCallback = extern "C" fn(*mut AAudioStream, *mut c_void, aaudio_result_t);

#[cfg(target_os = "android")]
#[link(name = "aaudio")]
extern "C" {
    fn AAudio_createStreamBuilder(builder: *mut *mut AAudioStreamBuilder) -> aaudio_result_t;
    fn AAudioStreamBuilder_setDirection(b: *mut AAudioStreamBuilder, d: i32);
    fn AAudioStreamBuilder_setFormat(b: *mut AAudioStreamBuilder, f: i32);
    fn AAudioStreamBuilder_setChannelCount(b: *mut AAudioStreamBuilder, n: i32);
    fn AAudioStreamBuilder_setSharingMode(b: *mut AAudioStreamBuilder, m: i32);
    fn AAudioStreamBuilder_setPerformanceMode(b: *mut AAudioStreamBuilder, m: i32);
    fn AAudioStreamBuilder_setDataCallback(b: *mut AAudioStreamBuilder, cb: DataCallback, user: *mut c_void);
    fn AAudioStreamBuilder_setErrorCallback(b: *mut AAudioStreamBuilder, cb: ErrorCallback, user: *mut c_void);
    fn AAudioStreamBuilder_openStream(b: *mut AAudioStreamBuilder, s: *mut *mut AAudioStream) -> aaudio_result_t;
    fn AAudioStreamBuilder_delete(b: *mut AAudioStreamBuilder) -> aaudio_result_t;
    fn AAudioStream_requestStart(s: *mut AAudioStream) -> aaudio_result_t;
    fn AAudioStream_requestStop(s: *mut AAudioStream) -> aaudio_result_t;
    fn AAudioStream_close(s: *mut AAudioStream) -> aaudio_result_t;
    fn AAudioStream_getSampleRate(s: *mut AAudioStream) -> i32;
    fn AAudioStream_getChannelCount(s: *mut AAudioStream) -> i32;
    fn AAudioStream_getFramesPerBurst(s: *mut AAudioStream) -> i32;
    fn AAudioStream_setBufferSizeInFrames(s: *mut AAudioStream, n: i32) -> aaudio_result_t;
    fn AAudioStream_getBufferSizeInFrames(s: *mut AAudioStream) -> i32;
}

const DIRECTION_OUTPUT: i32 = 0;
const FORMAT_PCM_FLOAT: i32 = 2;
const SHARING_EXCLUSIVE: i32 = 0;
const PERFORMANCE_LOW_LATENCY: i32 = 12;
const CALLBACK_CONTINUE: i32 = 0;

/// The emulated machine's audio rate (its I2S).
pub const SOURCE_HZ: f64 = 44_100.0;

/// What the emulator thread and the callback share.
pub struct Shared {
    pub ring: Ring,
    /// the firmware has made sound: an empty ring after that is an underrun
    pub started: AtomicBool,
    pub underruns: AtomicU64,
    /// the stream stopped working (headphones unplugged, device switched): reopen it
    pub dead: AtomicBool,
    /// output gain in 1/1000 (the app's volume, on top of the firmware's MASTER)
    pub gain: AtomicU32,
}

impl Shared {
    pub fn new(cap: usize) -> Shared {
        Shared {
            ring: Ring::new(cap),
            started: AtomicBool::new(false),
            underruns: AtomicU64::new(0),
            dead: AtomicBool::new(false),
            gain: AtomicU32::new(1000),
        }
    }
}

/// The callback's own state: only the callback touches it.
struct Cb {
    shared: Arc<Shared>,
    channels: usize,
    /// source frames per output frame
    step: f64,
    /// position between hist[1] and hist[2]
    pos: f64,
    /// the last four source frames (Catmull-Rom needs two either side)
    hist: [(f32, f32); 4],
}

impl Cb {
    fn next_source(&mut self) -> bool {
        let (f, ok) = match self.shared.ring.pop() {
            Some((l, r)) => ((l as f32 / 32768.0, r as f32 / 32768.0), true),
            None => ((0.0, 0.0), false),
        };
        self.hist = [self.hist[1], self.hist[2], self.hist[3], f];
        ok
    }
}

fn catmull(p0: f32, p1: f32, p2: f32, p3: f32, t: f32) -> f32 {
    let a = -0.5 * p0 + 1.5 * p1 - 1.5 * p2 + 0.5 * p3;
    let b = p0 - 2.5 * p1 + 2.0 * p2 - 0.5 * p3;
    let c = -0.5 * p0 + 0.5 * p2;
    ((a * t + b) * t + c) * t + p1
}

#[cfg_attr(not(target_os = "android"), allow(dead_code))]
extern "C" fn on_data(_s: *mut AAudioStream, user: *mut c_void, data: *mut c_void, frames: i32) -> i32 {
    // SAFETY: `user` is the Box<Cb> made in `Output::open`, alive until the stream is closed,
    // and only this callback uses it; `data` holds `frames * channels` floats.
    let cb = unsafe { &mut *(user as *mut Cb) };
    let out = unsafe { std::slice::from_raw_parts_mut(data as *mut f32, frames as usize * cb.channels) };
    let gain = cb.shared.gain.load(Ordering::Relaxed) as f32 / 1000.0;
    let mut starved = false;
    for frame in out.chunks_mut(cb.channels) {
        cb.pos += cb.step;
        while cb.pos >= 1.0 {
            cb.pos -= 1.0;
            if !cb.next_source() {
                starved = true;
            }
        }
        let t = cb.pos as f32;
        let h = &cb.hist;
        let l = catmull(h[0].0, h[1].0, h[2].0, h[3].0, t) * gain;
        let r = catmull(h[0].1, h[1].1, h[2].1, h[3].1, t) * gain;
        for (c, s) in frame.iter_mut().enumerate() {
            *s = if c % 2 == 0 { l } else { r };
        }
    }
    if starved && cb.shared.started.load(Ordering::Relaxed) {
        cb.shared.underruns.fetch_add(1, Ordering::Relaxed);
    }
    CALLBACK_CONTINUE
}

#[cfg_attr(not(target_os = "android"), allow(dead_code))]
extern "C" fn on_error(_s: *mut AAudioStream, user: *mut c_void, _err: aaudio_result_t) {
    // SAFETY: as on_data; only an atomic is touched (the callback may run at the same time).
    let cb = unsafe { &*(user as *const Cb) };
    cb.shared.dead.store(true, Ordering::Release);
}

/// An open, started output stream.
pub struct Output {
    stream: *mut AAudioStream,
    cb: *mut Cb,
    pub rate: i32,
    pub burst: i32,
}

// (the stream is only used from the thread that owns the Output)
unsafe impl Send for Output {}

#[cfg(not(target_os = "android"))]
impl Output {
    /// (no audio off Android: the machine paces itself by the wall clock)
    pub fn open(_shared: Arc<Shared>) -> Result<Output, String> {
        Err("no audio on this host".into())
    }
    pub fn buffer_frames(&self) -> i32 {
        0
    }
    pub fn grow(&self, _max: i32) {}
    pub fn shrink(&self) {}
}

#[cfg(not(target_os = "android"))]
impl Drop for Output {
    fn drop(&mut self) {}
}

#[cfg(target_os = "android")]
impl Output {
    pub fn open(shared: Arc<Shared>) -> Result<Output, String> {
        unsafe {
            let mut b = std::ptr::null_mut();
            let r = AAudio_createStreamBuilder(&mut b);
            if r != 0 {
                return Err(format!("AAudio builder: {r}"));
            }
            AAudioStreamBuilder_setDirection(b, DIRECTION_OUTPUT);
            AAudioStreamBuilder_setFormat(b, FORMAT_PCM_FLOAT);
            AAudioStreamBuilder_setChannelCount(b, 2);
            AAudioStreamBuilder_setSharingMode(b, SHARING_EXCLUSIVE);
            AAudioStreamBuilder_setPerformanceMode(b, PERFORMANCE_LOW_LATENCY);
            let cb = Box::into_raw(Box::new(Cb { shared, channels: 2, step: 1.0, pos: 0.0, hist: [(0.0, 0.0); 4] }));
            AAudioStreamBuilder_setDataCallback(b, on_data, cb as *mut c_void);
            AAudioStreamBuilder_setErrorCallback(b, on_error, cb as *mut c_void);
            let mut s = std::ptr::null_mut();
            let r = AAudioStreamBuilder_openStream(b, &mut s);
            AAudioStreamBuilder_delete(b);
            if r != 0 || s.is_null() {
                drop(Box::from_raw(cb));
                return Err(format!("AAudio open: {r}"));
            }
            let rate = AAudioStream_getSampleRate(s).max(8000);
            let channels = AAudioStream_getChannelCount(s).max(1) as usize;
            let burst = AAudioStream_getFramesPerBurst(s).max(32);
            // (set before the start: the callback reads them from then on)
            (*cb).channels = channels;
            (*cb).step = SOURCE_HZ / rate as f64;
            // two bursts: the usual low-latency choice
            AAudioStream_setBufferSizeInFrames(s, burst * 2);
            let r = AAudioStream_requestStart(s);
            if r != 0 {
                AAudioStream_close(s);
                drop(Box::from_raw(cb));
                return Err(format!("AAudio start: {r}"));
            }
            Ok(Output { stream: s, cb, rate, burst })
        }
    }

    /// The stream's buffer in frames (what it holds ahead of the speaker).
    pub fn buffer_frames(&self) -> i32 {
        unsafe { AAudioStream_getBufferSizeInFrames(self.stream) }
    }

    /// One burst less of buffering (after a calm stretch), down to the usual two.
    pub fn shrink(&self) {
        unsafe {
            let now = AAudioStream_getBufferSizeInFrames(self.stream);
            if now > self.burst * 2 {
                AAudioStream_setBufferSizeInFrames(self.stream, now - self.burst);
            }
        }
    }
    /// One more burst of buffering (after underruns), up to `max` bursts.
    pub fn grow(&self, max: i32) {
        unsafe {
            let now = AAudioStream_getBufferSizeInFrames(self.stream);
            if now < self.burst * max {
                AAudioStream_setBufferSizeInFrames(self.stream, now + self.burst);
            }
        }
    }
}

#[cfg(target_os = "android")]
impl Drop for Output {
    fn drop(&mut self) {
        unsafe {
            AAudioStream_requestStop(self.stream);
            // (close waits for a running callback to return: the Cb is free after it)
            AAudioStream_close(self.stream);
            drop(Box::from_raw(self.cb));
        }
    }
}
