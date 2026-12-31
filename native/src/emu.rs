//! The running machine: fm1-emu's `Machine` on a thread of its own, with the native JIT.
//!
//! Pacing: while the firmware makes sound, the audio device's clock paces the emulation (it
//! runs until the ring holds `target` frames, then sleeps); while it is silent (booting, or a
//! firmware that stops its audio DMA) the wall clock does. The UI thread reads what the thread
//! publishes (LCD, LEDs, pads, status) and sends input through a queue.

use crate::audio::{self, Output};
use crate::perf;
use fm1_soc::{machine, Action, Board};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

/// What the UI sees of the machine.
pub struct Published {
    pub lcd: Vec<u16>,
    pub lcd_rev: u32,
    pub leds: [f32; 41],
    pub pads: [u32; 16],
    pub status: String,
    pub halted: Option<String>,
    /// changed flash sectors as save records, when the flash changed since the last take
    pub save: Option<Vec<u8>>,
    /// the USB cable (BootOptions::usb): the name the firmware gives itself once a computer
    /// has set it up, and the MIDI messages it sent the computer, not yet taken
    pub usb_product: Option<String>,
    pub usb_in: Vec<Vec<u8>>,
    /// the whole flash's save records, asked for with Cmd::Records
    pub records: Option<Vec<u8>>,
}

/// The most MIDI messages from the device kept for the UI (a page not reading them drops the oldest).
const USB_IN_MAX: usize = 4096;

/// Input for the machine, applied in order.
/** Emulated ms between two readings of the LEDs. */
const LED_MS: u64 = 16;

pub enum Cmd {
    Act(Action),
    /// SMK-37: the next keys' velocity (µs between a key's two contacts)
    Velocity(u32),
    /// One complete MIDI message from the computer over the USB cable.
    UsbMidi(Vec<u8>),
    /// The save records now (once the flash is not mid-write): Published::records.
    Records,
}

pub struct Shared {
    pub cmds: Mutex<Vec<Cmd>>,
    pub out: Mutex<Published>,
    pub running: AtomicBool,
    pub audio: Arc<audio::Shared>,
}

pub struct Emu {
    pub shared: Arc<Shared>,
    pub board: Board,
    thread: Option<JoinHandle<Vec<u8>>>,
}

pub struct BootOptions {
    pub mhz: u32,
    pub flash_part: u32,
    pub jit: bool,
    /// a USB cable to a computer, plugged in at power-on (for a web editor: lib.rs usbSend)
    pub usb: bool,
}

/// Save records: each changed sector as its little-endian flash offset and its 4 KiB (the
/// format of the emulator's web page, so saves move between the two).
pub fn records(m: &machine::Machine) -> Vec<u8> {
    let mut v = Vec::new();
    for (at, data) in m.changed_sectors() {
        v.extend_from_slice(&at.to_le_bytes());
        v.extend_from_slice(&data);
    }
    v
}

pub fn parse_records(bytes: &[u8]) -> Result<Vec<(u32, &[u8])>, String> {
    const RECORD: usize = 4096 + 4;
    if bytes.len() % RECORD != 0 {
        return Err("not a flash save".into());
    }
    Ok(bytes.chunks_exact(RECORD).map(|r| (u32::from_le_bytes(r[..4].try_into().unwrap()), &r[4..])).collect())
}

/// The package's extra regions (UFW entries of type 102, as fm1-base's and ReBorn-1's packages
/// carry: data its update loader writes outside the app area, ReBorn-1's drum samples), as
/// (flash address, whole sectors). The emulator boots the app without the loader, so these are
/// laid into the flash here, as an install would (felucca-bsp / ReBorn-1 loader/ldr_core.c
/// `ldr_region`: whole sectors in 0xE5000..0xFC000). The container's masking is fm1-soc's fwsc.rs.
pub fn extra_regions(file: &[u8]) -> Vec<(u32, Vec<u8>)> {
    const XRES: u16 = 102;
    const LO: usize = 0xE5000;
    const HI: usize = 0xFC000;
    fn unmask(buf: &mut [u8], mut key: u16) {
        for b in buf {
            *b ^= key as u8;
            key = (key << 1) ^ if key & 0x8000 != 0 { 0x1021 } else { 0 };
        }
    }
    fn crc16(buf: &[u8]) -> u16 {
        let mut crc = 0u16;
        for &b in buf {
            crc ^= (b as u16) << 8;
            for _ in 0..8 {
                crc = if crc & 0x8000 != 0 { (crc << 1) ^ 0x1021 } else { crc << 1 };
            }
        }
        crc
    }
    let u16le = |b: &[u8], o: usize| u16::from_le_bytes([b[o], b[o + 1]]);
    let u32le = |b: &[u8], o: usize| u32::from_le_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]]) as usize;
    let blocks = fm1_soc::fwsc::container(file).0;
    if blocks < 20 || file.len() < blocks * 0x30 {
        return Vec::new();
    }
    let mut stream = Vec::with_capacity(file.len());
    for i in 0..blocks {
        stream.extend_from_slice(&file[i * 0x30..i * 0x30 + 0x2f]);
    }
    unmask(&mut stream[..0x40], 0xffff);
    if crc16(&stream[2..0x40]) != u16le(&stream, 0) {
        return Vec::new();
    }
    let n = u16le(&stream, 8) as usize;
    let mut entries = Vec::new();
    for k in 0..n {
        let at = 0x40 + k * 0x50;
        if at + 0x50 > stream.len() {
            break;
        }
        let mut e = stream[at..at + 0x50].to_vec();
        unmask(&mut e, 0xffff);
        entries.push(e);
    }
    stream.extend_from_slice(&file[blocks * 0x30..]);
    let mut out = Vec::new();
    for e in entries.iter().filter(|e| u16le(e, 0) == XRES) {
        let (off, len, at) = (u32le(e, 8), u32le(e, 12), u32le(e, 0x14));
        let ok = off != 0 && len != 0 && (len | at) & 0xfff == 0 && (LO..HI).contains(&at) && len <= HI - at;
        if let (true, Some(d)) = (ok, stream.get(off..off + len)) {
            out.push((at as u32, d.to_vec()));
        }
    }
    out
}

/// A machine for a firmware package (.fwsc) with its saved flash sectors over it.
pub fn new_machine(pkg: &[u8], saved: Option<&[u8]>, o: &BootOptions) -> Result<machine::Machine, String> {
    let opts = machine::Options {
        mhz: o.mhz as u64,
        jit: o.jit,
        flash_part: if o.flash_part == 1 { fm1_soc::FlashPart::Uc25hq80 } else { fm1_soc::FlashPart::P25q80 },
        // as the web page and the plugin boot, so their saves and ours are the same
        sfc: false,
        ..Default::default()
    };
    let mut m = machine::Machine::from_package(pkg, None, &opts)?;
    // what the package's own loader would have written outside the app (before the save, which
    // may hold the firmware's own changes there)
    for (at, data) in extra_regions(pkg) {
        let sectors: Vec<(u32, &[u8])> = data.chunks_exact(4096).enumerate().map(|(i, c)| (at + (i * 4096) as u32, c)).collect();
        let _ = m.restore_sectors(&sectors);
    }
    if let Some(bytes) = saved.filter(|b| !b.is_empty()) {
        // a save that does not fit this firmware is left out, not fatal
        if let Ok(sectors) = parse_records(bytes) {
            let _ = m.restore_sectors(&sectors);
        }
    }
    if o.usb {
        m.soc.usb_plug();
    }
    Ok(m)
}

impl Emu {
    /// Boot a firmware package (.fwsc) with its saved flash sectors over it, and start running.
    pub fn boot(pkg: &[u8], saved: Option<&[u8]>, o: &BootOptions) -> Result<Emu, String> {
        let m = new_machine(pkg, saved, o)?;
        Self::start(m)
    }

    fn start(m: machine::Machine) -> Result<Emu, String> {
        let board = m.soc.board;
        let shared = Arc::new(Shared {
            cmds: Mutex::new(Vec::new()),
            out: Mutex::new(Published {
                lcd: vec![0; 240 * 240],
                lcd_rev: 0,
                leds: [0.0; 41],
                pads: [0; 16],
                status: String::new(),
                halted: None,
                save: None,
                usb_product: None,
                usb_in: Vec::new(),
                records: None,
            }),
            running: AtomicBool::new(true),
            audio: Arc::new(audio::Shared::new(16384)),
        });
        let s = shared.clone();
        let thread = std::thread::Builder::new()
            .name("fm1-emu".into())
            .stack_size(8 << 20)
            .spawn(move || run(m, s))
            .map_err(|e| e.to_string())?;
        Ok(Emu { shared, board, thread: Some(thread) })
    }

    pub fn send(&self, a: Action) {
        self.shared.cmds.lock().unwrap().push(Cmd::Act(a));
    }

    pub fn send_cmd(&self, c: Cmd) {
        self.shared.cmds.lock().unwrap().push(c);
    }

    /// Stop the machine; returns its save records (the flash as it ended).
    pub fn stop(mut self) -> Vec<u8> {
        self.shared.running.store(false, Ordering::Release);
        self.thread.take().and_then(|t| t.join().ok()).unwrap_or_default()
    }
}

impl Drop for Emu {
    fn drop(&mut self) {
        self.shared.running.store(false, Ordering::Release);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

fn raise_priority() {
    // (THREAD_PRIORITY_URGENT_AUDIO; an app may take it for its own threads)
    unsafe {
        let tid = libc::gettid();
        libc::setpriority(libc::PRIO_PROCESS, tid as libc::id_t, -19);
    }
}

/// The audio ring's fill target (44.1 kHz frames): where it starts and stays (~17 ms), the most
/// it may grow to after underruns (~93 ms), and its steps.
const TARGET_MIN: usize = 768;
const TARGET_MAX: usize = 4096;
const TARGET_UP: usize = 256;
const TARGET_DOWN: usize = 64;
/// After an underrun the target rises at most once in this time (one stall starves many
/// callbacks in a row: it is one underrun, not ten)...
const RAISE_EVERY: Duration = Duration::from_millis(250);
/// ...and comes back down one step each time this goes by without one.
const LOWER_AFTER: Duration = Duration::from_secs(4);

/// How far the emulation may run ahead of the wall clock while it is silent (ms).
const WALL_LEAD_MS: f64 = 8.0;
/// A run chunk: cpu0 instructions (as the web page's).
const CHUNK: u32 = 20_000;

fn run(mut m: machine::Machine, s: Arc<Shared>) -> Vec<u8> {
    raise_priority();
    let fast = perf::fast_cores_only();
    let mut hint = perf::Hint::for_this_thread();
    let audio = s.audio.clone();
    let mut out = Output::open(audio.clone()).ok();
    let hz = m.soc.periph.hz as f64;
    let emu_ms = |m: &machine::Machine| m.soc.periph.cycles as f64 * 1000.0 / hz;

    // the ring's fill target: raised on underruns, lowered again while there are none
    let mut target: usize = TARGET_MIN;
    let mut seen_underruns = 0u64;
    let mut last_raise = Instant::now().checked_sub(RAISE_EVERY).unwrap_or_else(Instant::now);
    let mut calm_since = Instant::now();
    let started = Instant::now();
    // the wall clock's offset to the emulated one (re-anchored whenever audio paces)
    let mut anchor = 0.0f64;
    let mut last_sound_ms = f64::NEG_INFINITY;
    let mut last_pub = Instant::now();
    // the LEDs are read in emulated time, every LED_MS of it, as fm1-live does: read on the
    // wall clock they would come out dark whenever the machine waited for the audio between
    // two reads (no time run, no LED lit), and blink
    let mut leds = [0.0f32; 41];
    let mut led_ms = 0u64;
    let mut last_save_check = Instant::now();
    let mut saved_rev = m.soc.flash.revision;
    let (mut speed_ms, mut speed_t) = (0.0f64, Instant::now());
    let mut speed = 0.0f64;
    // wall time spent running the machine (the rest is sleep): how much of a core it needs
    let (mut busy, mut load) = (Duration::ZERO, 0.0f64);
    let mut lcd_rev = u32::MAX;
    let mut want_records = false;

    while s.running.load(Ordering::Acquire) {
        if let Ok(mut q) = s.cmds.try_lock() {
            for c in q.drain(..) {
                match c {
                    Cmd::Act(a) => m.soc.periph.apply(&a),
                    Cmd::Velocity(us) => m.soc.periph.smk_vel_us = us,
                    Cmd::UsbMidi(msg) => m.soc.usb.midi_send(&msg),
                    Cmd::Records => want_records = true,
                }
            }
        }
        if audio.dead.swap(false, Ordering::AcqRel) {
            drop(out.take());
            out = Output::open(audio.clone()).ok();
        }
        let u = audio.underruns.load(Ordering::Relaxed);
        if u != seen_underruns {
            seen_underruns = u;
            calm_since = Instant::now();
            if last_raise.elapsed() >= RAISE_EVERY {
                last_raise = Instant::now();
                target = (target + TARGET_UP).min(TARGET_MAX);
                if let Some(o) = &out {
                    o.grow(4);
                }
            }
        } else if calm_since.elapsed() >= LOWER_AFTER {
            calm_since = Instant::now();
            target = target.saturating_sub(TARGET_DOWN).max(TARGET_MIN);
            if let Some(o) = &out {
                o.shrink();
            }
        }

        let now_ms = emu_ms(&m);
        let wall = started.elapsed().as_secs_f64() * 1000.0;
        let sounding = now_ms - last_sound_ms < 50.0;
        let run_now = if m.halted().is_some() {
            false
        } else if sounding && out.is_some() {
            anchor = wall - now_ms;
            audio.ring.len() < target
        } else {
            // silent: by the wall clock; never more than 150 ms behind it (a slow stretch is
            // not made up for later with a sprint)
            let behind = (wall - anchor) - now_ms;
            if behind > 150.0 {
                anchor += behind - 150.0;
            }
            now_ms < wall - anchor + WALL_LEAD_MS
        };

        if run_now {
            let t_run = Instant::now();
            let ran = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| m.run(CHUNK)));
            if let Err(p) = ran {
                let why = p.downcast_ref::<String>().cloned().or_else(|| p.downcast_ref::<&str>().map(|s| s.to_string()));
                m.halt(format!("emulator panic: {}", why.unwrap_or_default()));
            }
            let a = std::mem::take(&mut m.soc.periph.audio);
            if !a.is_empty() {
                last_sound_ms = emu_ms(&m);
                audio.started.store(true, Ordering::Relaxed);
                for f in a.chunks_exact(2) {
                    audio.ring.push(f[0], f[1]);
                }
            }
            // (give the buffer back: it keeps its capacity)
            let mut a = a;
            a.clear();
            m.soc.periph.audio = a;
            let worked = t_run.elapsed();
            busy += worked;
            hint.worked(worked);
        } else {
            hint.worked(Duration::ZERO);
            std::thread::sleep(Duration::from_micros(700));
        }

        if last_pub.elapsed() >= Duration::from_millis(8) {
            last_pub = Instant::now();
            let now_ms = m.soc.periph.ms();
            if now_ms >= led_ms + LED_MS || now_ms < led_ms {
                led_ms = now_ms;
                leds = if m.soc.board == Board::Smk37 {
                    let mut l = [0.0; 41];
                    l[..fm1_soc::smk::NLED].copy_from_slice(&m.soc.periph.smk.led_take());
                    l
                } else {
                    m.soc.periph.led_shown()
                };
            }
            let t = speed_t.elapsed().as_secs_f64();
            if t >= 1.0 {
                let e = emu_ms(&m);
                speed = (e - speed_ms) / 1000.0 / t;
                speed_ms = e;
                load = busy.as_secs_f64() / t;
                busy = Duration::ZERO;
                speed_t = Instant::now();
            }
            let mut save = None;
            if last_save_check.elapsed() >= Duration::from_secs(2) {
                last_save_check = Instant::now();
                if m.soc.flash.revision != saved_rev && !m.soc.flash.busy() {
                    saved_rev = m.soc.flash.revision;
                    save = Some(records(&m));
                }
            }
            let mut o = s.out.lock().unwrap();
            if m.soc.lcd.revision != lcd_rev {
                lcd_rev = m.soc.lcd.revision;
                o.lcd.copy_from_slice(&m.soc.lcd.fb[..240 * 240]);
                o.lcd_rev = lcd_rev;
            }
            o.leds = leds;
            o.pads = m.soc.periph.smk.pads;
            o.halted = m.halted().map(|h| h.to_string());
            o.status = format!(
                "{:.2}x · CPU {:.0}% · {} MHz · buffer {:.0} ms · {} underruns{}{}{}",
                speed,
                load * 100.0,
                (hz / 1e6) as u32,
                // (what is queued ahead of the speaker: the ring, then the device's buffer)
                out.as_ref().map_or(0.0, |o| {
                    audio.ring.len() as f64 / 44.1 + o.buffer_frames() as f64 * 1000.0 / o.rate as f64
                }),
                seen_underruns,
                if out.is_none() { " · NO AUDIO" } else { "" },
                if hint.active() { " · hint" } else { "" },
                fast.map_or(String::new(), |n| format!(" · {n} fast cores"))
            );
            if save.is_some() {
                o.save = save;
            }
            if want_records && !m.soc.flash.busy() {
                want_records = false;
                o.records = Some(records(&m));
            }
            if o.usb_product.is_none() {
                o.usb_product = m.soc.usb.product().map(str::to_string);
            }
            let msgs = m.soc.usb.midi_take();
            if !msgs.is_empty() {
                o.usb_in.extend(msgs);
                let n = o.usb_in.len();
                if n > USB_IN_MAX {
                    o.usb_in.drain(..n - USB_IN_MAX);
                }
            }
        }
    }
    drop(out);
    records(&m)
}
