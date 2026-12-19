//! fm1droid: Joakim Eriksson's FM-1 / SMK-37 emulator (fm1-emu, MIT) on Android.
//!
//! The emulator crates are used unchanged; this crate adds the Android side: a JNI interface
//! for the Kotlin app (`it.fm1rm.Native`), AAudio output, the emulation thread and its pacing,
//! and the panel's touch input. The panel drawing is fm1-emu's own (`upstream/`).

#[path = "upstream/panel.rs"]
#[allow(dead_code)]
mod panel;
#[path = "upstream/panel_smk.rs"]
#[allow(dead_code)]
mod panel_smk;

pub mod audio;
pub mod emu;
pub mod infekt;
pub mod midi;
pub mod perf;
pub mod ring;
pub mod ui;
mod wheels;

use emu::{BootOptions, Cmd, Emu};
use fm1_soc::{Action, Board};
use jni::objects::{JByteArray, JClass, JObject};
use jni::sys::{jboolean, jbyteArray, jfloat, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::sync::Mutex;
use ui::Ui;

static EMU: Mutex<Option<Emu>> = Mutex::new(None);
static UI: Mutex<Option<Ui>> = Mutex::new(None);

fn with_ui<R>(f: impl FnOnce(&mut Ui) -> R) -> R {
    let mut g = UI.lock().unwrap();
    f(g.get_or_insert_with(Ui::new))
}

fn send(actions: Vec<Action>, velocity: Option<u32>) {
    if actions.is_empty() && velocity.is_none() {
        return;
    }
    if let Some(e) = EMU.lock().unwrap().as_ref() {
        let mut q = e.shared.cmds.lock().unwrap();
        // (the velocity before the key it is for)
        if let Some(us) = velocity {
            q.push(Cmd::Velocity(us));
        }
        q.extend(actions.into_iter().map(Cmd::Act));
    }
}

fn jstr(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

fn jbytes(env: &mut JNIEnv, b: &[u8]) -> jbyteArray {
    env.byte_array_from_slice(b).map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut())
}

/// Boot a package. Returns null, or why it failed. The previous machine is stopped first; its
/// save records are lost here (call `stop` before to keep them).
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_boot<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    pkg: JByteArray<'l>,
    saved: JByteArray<'l>,
    mhz: jint,
    flash_part: jint,
    jit: jboolean,
    usb: jboolean,
) -> jstring {
    let Ok(pkg) = env.convert_byte_array(&pkg) else { return jstr(&mut env, "cannot read the package") };
    let saved = if saved.is_null() { None } else { env.convert_byte_array(&saved).ok() };
    let mut g = EMU.lock().unwrap();
    if let Some(old) = g.take() {
        drop(old);
    }
    let o = BootOptions { mhz: mhz.clamp(10, 480) as u32, flash_part: flash_part as u32, jit: jit != 0, usb: usb != 0 };
    match Emu::boot(&pkg, saved.as_deref(), &o) {
        Ok(e) => {
            let board = (e.board == Board::Smk37) as u32;
            let pot = with_ui(|u| {
                u.set_board(board);
                u.pot()
            });
            // (the MASTER pot as the panel shows it)
            if board == 0 {
                e.send(Action::Adc { ch: 4, value: pot });
            }
            *g = Some(e);
            std::ptr::null_mut()
        }
        Err(why) => jstr(&mut env, &why),
    }
}

/// InfeKt-FM1's sounds into a firmware's flash (infekt.rs), on a machine of its own with a USB
/// cable: the running one should be stopped first. `jobs`: a list of
/// `1 bank(0..5, 0xFF = the file's own) slot len32 file` and `2 slot namelen name len32 wav`
/// (lengths big-endian). Returns `0 len16 report records` or `1 len16 error`.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_infektInstall<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    pkg: JByteArray<'l>,
    saved: JByteArray<'l>,
    jobs: JByteArray<'l>,
    mhz: jint,
    flash_part: jint,
    jit: jboolean,
) -> jbyteArray {
    let answer = |env: &mut JNIEnv, code: u8, text: &str, rest: &[u8]| {
        let t = text.as_bytes();
        let t = &t[..t.len().min(65535)];
        let mut out = vec![code, (t.len() >> 8) as u8, t.len() as u8];
        out.extend_from_slice(t);
        out.extend_from_slice(rest);
        jbytes(env, &out)
    };
    let (Ok(pkg), Ok(blob)) = (env.convert_byte_array(&pkg), env.convert_byte_array(&jobs)) else {
        return answer(&mut env, 1, "dati non leggibili", &[]);
    };
    let saved = if saved.is_null() { None } else { env.convert_byte_array(&saved).ok() };
    let Some(jobs) = parse_jobs(&blob) else { return answer(&mut env, 1, "richiesta non valida", &[]) };
    let o = BootOptions { mhz: mhz.clamp(10, 480) as u32, flash_part: flash_part as u32, jit: jit != 0, usb: false };
    let r = std::panic::catch_unwind(|| infekt::install(&pkg, saved.as_deref(), &o, &jobs));
    match r {
        Ok(Ok(out)) => answer(&mut env, 0, &out.report, &out.records),
        Ok(Err(why)) => answer(&mut env, 1, &why, &[]),
        Err(_) => answer(&mut env, 1, "errore interno dell'emulatore", &[]),
    }
}

fn parse_jobs(b: &[u8]) -> Option<Vec<infekt::Job>> {
    let mut i = 0;
    let mut jobs = Vec::new();
    let take = |i: &mut usize, n: usize| -> Option<&[u8]> {
        let s = b.get(*i..*i + n)?;
        *i += n;
        Some(s)
    };
    let len32 = |s: &[u8]| u32::from_be_bytes([s[0], s[1], s[2], s[3]]) as usize;
    while i < b.len() {
        let kind = take(&mut i, 1)?[0];
        match kind {
            1 => {
                let h = take(&mut i, 6)?.to_vec();
                let file = take(&mut i, len32(&h[2..6]))?.to_vec();
                jobs.push(infekt::Job::Bank { bank: (h[0] != 0xFF).then_some(h[0]), slot: h[1], file });
            }
            2 => {
                let slot = take(&mut i, 1)?[0];
                let nl = take(&mut i, 1)?[0] as usize;
                let name = String::from_utf8_lossy(take(&mut i, nl)?).into_owned();
                let l = len32(take(&mut i, 4)?);
                let wav = take(&mut i, l)?.to_vec();
                jobs.push(infekt::Job::Wave { slot, name, wav });
            }
            _ => return None,
        }
    }
    Some(jobs)
}

/// Stop the machine. Returns its save records (empty when the flash is as booted), or null
/// when none was running.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_stop<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>) -> jbyteArray {
    let e = EMU.lock().unwrap().take();
    with_ui(|u| {
        let mut v = Vec::new();
        u.release_all(&mut v);
    });
    match e {
        Some(e) => {
            let rec = e.stop();
            jbytes(&mut env, &rec)
        }
        None => std::ptr::null_mut(),
    }
}

/// The flash's save records when they changed since the last call (checked every 2 s by the
/// machine), else null.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_takeSave<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>) -> jbyteArray {
    let save = EMU.lock().unwrap().as_ref().and_then(|e| e.shared.out.lock().unwrap().save.take());
    match save {
        Some(s) => jbytes(&mut env, &s),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_running<'l>(_env: JNIEnv<'l>, _c: JClass<'l>) -> jboolean {
    if EMU.lock().unwrap().is_some() { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_board<'l>(_env: JNIEnv<'l>, _c: JClass<'l>) -> jint {
    with_ui(|u| u.board as jint)
}

#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_panelWidth<'l>(_env: JNIEnv<'l>, _c: JClass<'l>) -> jint {
    with_ui(|u| u.width() as jint)
}

#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_panelHeight<'l>(_env: JNIEnv<'l>, _c: JClass<'l>) -> jint {
    with_ui(|u| u.height() as jint)
}

#[cfg(target_os = "android")]
#[repr(C)]
#[derive(Default)]
struct BitmapInfo {
    width: u32,
    height: u32,
    stride: u32,
    format: i32,
    flags: u32,
}

#[cfg(target_os = "android")]
#[link(name = "jnigraphics")]
extern "C" {
    fn AndroidBitmap_getInfo(env: *mut jni::sys::JNIEnv, bitmap: jni::sys::jobject, info: *mut BitmapInfo) -> i32;
    fn AndroidBitmap_lockPixels(env: *mut jni::sys::JNIEnv, bitmap: jni::sys::jobject, addr: *mut *mut std::ffi::c_void) -> i32;
    fn AndroidBitmap_unlockPixels(env: *mut jni::sys::JNIEnv, bitmap: jni::sys::jobject) -> i32;
}

/// Draw the panel into `bitmap` (ARGB_8888, panelWidth x panelHeight) if anything changed.
/// Returns true when it drew.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_draw<'l>(env: JNIEnv<'l>, _c: JClass<'l>, bitmap: JObject<'l>) -> jboolean {
    // (a step button held repeats)
    let mut out = Vec::new();
    with_ui(|u| u.tick(&mut out));
    send(out, None);
    // the machine's latest LCD, LEDs and pads into the panel's state
    let published = EMU.lock().unwrap().as_ref().map(|e| e.shared.clone());
    let mut ui = UI.lock().unwrap();
    let u = ui.get_or_insert_with(Ui::new);
    if let Some(s) = published {
        let o = s.out.lock().unwrap();
        if o.lcd_rev != u.lcd_rev {
            u.lcd_rev = o.lcd_rev;
            u.lcd.copy_from_slice(&o.lcd);
            u.touch_dirty();
        }
        if o.leds != u.leds || o.pads != u.pads {
            u.leds = o.leds;
            u.pads = o.pads;
            u.touch_dirty();
        }
    }
    #[cfg(target_os = "android")]
    unsafe {
        let (w, h) = (u.width(), u.height());
        let raw = env.get_raw();
        // (the bitmap must be the panel's size: after a boot that changed the board, the view
        // makes a new one; until then nothing is drawn)
        let mut info = BitmapInfo::default();
        if AndroidBitmap_getInfo(raw, bitmap.as_raw(), &mut info) != 0
            || info.width as usize != w
            || info.height as usize != h
            || info.stride as usize != w * 4
            || info.format != 1
        {
            u.touch_dirty();
            return JNI_FALSE;
        }
        let n = w * h;
        let mut p = std::ptr::null_mut();
        if AndroidBitmap_lockPixels(raw, bitmap.as_raw(), &mut p) != 0 || p.is_null() {
            return JNI_FALSE;
        }
        let dst = std::slice::from_raw_parts_mut(p as *mut u32, n);
        let drew = u.draw(dst);
        AndroidBitmap_unlockPixels(raw, bitmap.as_raw());
        if drew { JNI_TRUE } else { JNI_FALSE }
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (env, bitmap);
        JNI_FALSE
    }
}

/// A touch at panel coordinates: action 0 down, 1 move, 2 up / cancel.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_touch<'l>(
    _env: JNIEnv<'l>,
    _c: JClass<'l>,
    action: jint,
    pointer: jint,
    x: jfloat,
    y: jfloat,
) {
    let mut out = Vec::new();
    let mut vel = None;
    with_ui(|u| match action {
        0 => u.down(pointer, x - u.origin_x(), y, &mut out, &mut vel),
        1 => u.moved(pointer, x - u.origin_x(), y, &mut out, &mut vel),
        _ => u.up(pointer, &mut out),
    });
    send(out, vel);
}

/// Bytes into the MIDI IN jack.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_midi<'l>(env: JNIEnv<'l>, _c: JClass<'l>, data: JByteArray<'l>, off: jint, len: jint) {
    let Ok(all) = env.convert_byte_array(&data) else { return };
    let (off, len) = (off.max(0) as usize, len.max(0) as usize);
    let Some(bytes) = all.get(off..(off + len).min(all.len())) else { return };
    send(bytes.iter().map(|&b| Action::Midi { b }).collect(), None);
}

/// The running machine's whole flash as save records, without stopping it (waits up to 3 s for
/// a flash write under way to end); null when none runs or it did not answer.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_records<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>) -> jbyteArray {
    let shared = match EMU.lock().unwrap().as_ref() {
        Some(e) => {
            e.shared.out.lock().unwrap().records = None;
            e.send_cmd(Cmd::Records);
            e.shared.clone()
        }
        None => return std::ptr::null_mut(),
    };
    for _ in 0..300 {
        std::thread::sleep(std::time::Duration::from_millis(10));
        if let Some(r) = shared.out.lock().unwrap().records.take() {
            return jbytes(&mut env, &r);
        }
    }
    std::ptr::null_mut()
}

/// MIDI from the computer over the USB cable (a machine booted with `usb`): a stream of
/// messages, as Web MIDI's send() takes them, each handed to the device whole.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_usbSend<'l>(env: JNIEnv<'l>, _c: JClass<'l>, data: JByteArray<'l>) {
    let Ok(bytes) = env.convert_byte_array(&data) else { return };
    if let Some(e) = EMU.lock().unwrap().as_ref() {
        for m in midi::split(&bytes) {
            e.send_cmd(Cmd::UsbMidi(m));
        }
    }
}

/// What the device sent the computer over the USB cable since the last call: each message as
/// its length (16 bits, big-endian) and its bytes; null when nothing came.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_usbTake<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>) -> jbyteArray {
    let msgs = EMU.lock().unwrap().as_ref().map(|e| std::mem::take(&mut e.shared.out.lock().unwrap().usb_in)).unwrap_or_default();
    if msgs.is_empty() {
        return std::ptr::null_mut();
    }
    let mut v = Vec::new();
    for m in msgs {
        v.extend_from_slice(&(m.len().min(0xffff) as u16).to_be_bytes());
        v.extend_from_slice(&m[..m.len().min(0xffff)]);
    }
    jbytes(&mut env, &v)
}

/// The name the firmware gives itself on the USB cable, once the computer has set it up; null before.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_usbProduct<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>) -> jstring {
    let p = EMU.lock().unwrap().as_ref().and_then(|e| e.shared.out.lock().unwrap().usb_product.clone());
    match p {
        Some(p) => jstr(&mut env, &p),
        None => std::ptr::null_mut(),
    }
}

/// The status line (speed, clock, buffer), and why the machine halted if it has.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_status<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>) -> jstring {
    let s = EMU.lock().unwrap().as_ref().map(|e| {
        let o = e.shared.out.lock().unwrap();
        match &o.halted {
            Some(h) => format!("HALTED: {h}"),
            None => o.status.clone(),
        }
    });
    jstr(&mut env, &s.unwrap_or_default())
}

#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_setTheme<'l>(_env: JNIEnv<'l>, _c: JClass<'l>, id: jint) {
    with_ui(|u| u.set_theme(id.max(0) as usize));
}

/// FM-1: the controller the mod slider sends (0..119; 1 the mod wheel).
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_setModCc<'l>(_env: JNIEnv<'l>, _c: JClass<'l>, cc: jint) {
    with_ui(|u| u.set_mod_cc(cc.clamp(0, 119) as u8));
}

/// How a finger turns the knobs: 0 auto (cap up / down, ring around), 1 up / down, 2 around.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_setKnobMode<'l>(_env: JNIEnv<'l>, _c: JClass<'l>, mode: jint) {
    with_ui(|u| u.set_knob_mode(mode.clamp(0, 2) as u8));
}

/// The FM-1's keyboard: 0 its own pill keys, 1 piano keys (as the SMK-37's), the same notes.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_setKeyStyle<'l>(_env: JNIEnv<'l>, _c: JClass<'l>, style: jint) {
    with_ui(|u| u.set_key_style(style.clamp(0, 1) as u8));
}

#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_themeCount<'l>(_env: JNIEnv<'l>, _c: JClass<'l>) -> jint {
    panel::THEMES.len() as jint
}

#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_themeName<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, id: jint) -> jstring {
    let id = (id.max(0) as usize).min(panel::THEMES.len() - 1);
    jstr(&mut env, panel::THEMES[id].1)
}

/// The app's output volume, 0..1000 (on top of the firmware's own MASTER).
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_setGain<'l>(_env: JNIEnv<'l>, _c: JClass<'l>, milli: jint) {
    if let Some(e) = EMU.lock().unwrap().as_ref() {
        e.shared.audio.gain.store(milli.clamp(0, 2000) as u32, std::sync::atomic::Ordering::Relaxed);
    }
}

/// The emulator's version, for the about box.
#[no_mangle]
pub extern "system" fn Java_it_fm1rm_Native_version<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>) -> jstring {
    jstr(&mut env, concat!("fm1droid ", env!("CARGO_PKG_VERSION"), " · fm1-emu 0.6.0"))
}
