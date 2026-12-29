//! InfeKt-FM1's sounds, put in as its own installer page puts them in on a real FM-1: over a USB
//! cable (fm1-soc's host at the other end), with the firmware's bank-upload handshake and its
//! wave writes, each answered by the firmware. The protocol is the page's (infekt-fm1.html,
//! InfeKt-FM1 1.26.0, firmware cleaner/fm1/app.c app_sysex, waves.c, patchx.c):
//!
//! - banks: `F0 7D 42 55 cmd args F7`. HELLO (1) → 0x41 version; ARM (2) bank, n>>7, n&7F → 0x42
//!   (args[1] 0: armed); each single `F0 00 20 33 01 dd 10 01 slot <256 bytes> cs F7` → 0x50 slot;
//!   each extension `F0 7D 49 58 01 00 slot n x.. cs F7` → 0x51 slot status; END (3) → 0x43
//!   (args[1..2] the singles saved, args[3] 3: the flash failed).
//! - waves: `F0 7D 56 46 cmd .. F7`. WRITE (0x10) slot, the 268-byte record 7-bit packed, its
//!   CRC-16 in three bytes → 0x50 cmd slot status.
//!
//! What goes in comes from files: .syx, .mid (Standard MIDI File with SysEx), raw 256-byte
//! patches; WAV single cycles for the waves. Each single gets a new checksum and the bank byte
//! the upload wants, as the page's buildSingle does.
use crate::emu::{self, BootOptions};
use fm1_soc::machine::Machine;

/// One thing to put in.
pub enum Job {
    /// singles (and their extensions) from `file`, into `bank` (0..5 = A..F) from `slot` on
    /// (0xFF: after the previous file's in the same bank);
    /// `bank` None: each single goes where its own bank byte says (a backup's or a factory
    /// bank's file: bank bytes 3..8 = A..F)
    Bank { bank: Option<u8>, slot: u8, file: Vec<u8> },
    /// a single-cycle WAV into wave slot `slot` (2..63) under `name`
    Wave { slot: u8, name: String, wav: Vec<u8> },
}

pub struct Outcome {
    /// the flash as it ended: the save records to boot with
    pub records: Vec<u8>,
    /// what went in, for people
    pub report: String,
}

/// A single: its 256 bytes, its own bank byte and program, and its extension (if any).
struct Single {
    data: Vec<u8>,
    bank: u8,
    prog: u8,
    ext: Option<Vec<u8>>,
}

// ------------------------------------------------------------------ files

/// The SysEx frames (F0 .. F7) of a .syx byte stream; realtime bytes inside are dropped.
fn frames_of_syx(b: &[u8]) -> Vec<Vec<u8>> {
    let mut out = Vec::new();
    let mut cur: Option<Vec<u8>> = None;
    for &c in b {
        if c == 0xF0 {
            cur = Some(vec![c]);
        } else if let Some(f) = cur.as_mut() {
            if c >= 0xF8 {
                continue;
            }
            if c & 0x80 != 0 && c != 0xF7 {
                cur = None; // (another status ends a frame)
                continue;
            }
            f.push(c);
            if c == 0xF7 {
                out.push(cur.take().unwrap());
            }
        }
    }
    out
}

fn varlen(b: &[u8], i: &mut usize) -> Option<usize> {
    let mut v = 0usize;
    for _ in 0..4 {
        let c = *b.get(*i)?;
        *i += 1;
        v = (v << 7) | (c & 0x7F) as usize;
        if c & 0x80 == 0 {
            return Some(v);
        }
    }
    None
}

/// The SysEx frames of a Standard MIDI File (its F0 events; a message split over F0 and F7
/// continuation events joined).
fn frames_of_mid(b: &[u8]) -> Vec<Vec<u8>> {
    let mut out = Vec::new();
    let mut i = 0;
    while i + 8 <= b.len() {
        let id = &b[i..i + 4];
        let n = u32::from_be_bytes([b[i + 4], b[i + 5], b[i + 6], b[i + 7]]) as usize;
        let body = &b[i + 8..(i + 8 + n).min(b.len())];
        i += 8 + n;
        if id != b"MTrk" {
            continue;
        }
        let (mut j, mut running, mut pending): (usize, u8, Option<Vec<u8>>) = (0, 0, None);
        while j < body.len() {
            if varlen(body, &mut j).is_none() {
                break;
            }
            let Some(&st) = body.get(j) else { break };
            match st {
                0xF0 | 0xF7 => {
                    j += 1;
                    let Some(len) = varlen(body, &mut j) else { break };
                    let data = &body[j..(j + len).min(body.len())];
                    j += len;
                    let mut f = if st == 0xF0 { vec![0xF0] } else { pending.take().unwrap_or_default() };
                    if st == 0xF7 && f.is_empty() {
                        continue; // (an escape, not a continuation)
                    }
                    f.extend_from_slice(data);
                    if f.last() == Some(&0xF7) {
                        out.push(f);
                    } else {
                        pending = Some(f);
                    }
                }
                0xFF => {
                    j += 2;
                    let Some(len) = varlen(body, &mut j) else { break };
                    j += len;
                }
                _ => {
                    let status = if st & 0x80 != 0 {
                        j += 1;
                        running = st;
                        st
                    } else {
                        running
                    };
                    j += match status & 0xF0 {
                        0xC0 | 0xD0 => 1,
                        0x80..=0xE0 => 2,
                        _ => break,
                    };
                }
            }
        }
    }
    out
}

fn sx_sum(f: &[u8]) -> u8 {
    (f[5..265].iter().map(|&x| x as u32).sum::<u32>() & 0x7F) as u8
}

fn is_ext(f: &[u8]) -> bool {
    f.len() >= 10 && f[..4] == [0xF0, 0x7D, 0x49, 0x58] && f[4] >= 1 && f.len() == 10 + f[7] as usize
}

/// The singles in a file: 267-byte singles, the bigger model's 524-byte ones (their first
/// block), raw 256-byte patches; an extension frame right after a single is its own.
/// A multi dump's repeated parts are kept once.
fn singles_of(file: &[u8]) -> Vec<Single> {
    let frames = if file.starts_with(b"MThd") {
        frames_of_mid(file)
    } else if !file.is_empty() && file[0] != 0xF0 && file.len() % 256 == 0 && file.iter().all(|&c| c < 0x80) {
        return file
            .chunks(256)
            .enumerate()
            .map(|(k, d)| Single { data: d.to_vec(), bank: 0, prog: k as u8, ext: None })
            .collect();
    } else {
        frames_of_syx(file)
    };
    let mut out: Vec<Single> = Vec::new();
    let mut seen = std::collections::HashSet::new();
    let multi = frames.iter().any(|f| f.len() > 9 && f[1..4] == [0x00, 0x20, 0x33] && f[6] == 0x11);
    for f in &frames {
        if is_ext(f) {
            if let Some(s) = out.last_mut() {
                if s.ext.is_none() {
                    s.ext = Some(f[8..8 + f[7] as usize].to_vec());
                }
            }
            continue;
        }
        let head = f.len() > 9 && f[..5] == [0xF0, 0x00, 0x20, 0x33, 0x01] && f[6] == 0x10 && *f.last().unwrap() == 0xF7;
        if !head || (f.len() != 267 && f.len() != 524) {
            continue;
        }
        let data = f[9..265].to_vec();
        if data.iter().any(|&c| c > 0x7F) {
            continue;
        }
        if multi && !seen.insert(data.clone()) {
            continue;
        }
        out.push(Single { data, bank: f[7], prog: f[8], ext: None });
    }
    out
}

/// A single for the upload: bank byte 1, program `slot`, a new checksum.
fn build_single(data: &[u8], slot: u8) -> Vec<u8> {
    let mut f = vec![0xF0, 0x00, 0x20, 0x33, 0x01, 0x00, 0x10, 0x01, slot & 0x7F];
    f.extend_from_slice(data);
    f.push(0);
    f.push(0xF7);
    f[265] = sx_sum(&f);
    f
}

fn build_ext(x: &[u8], slot: u8) -> Vec<u8> {
    let mut f = vec![0xF0, 0x7D, 0x49, 0x58, 0x01, 0x00, slot & 0x7F, x.len() as u8];
    f.extend(x.iter().map(|v| v & 0x7F));
    let s: u32 = f[4..].iter().map(|&v| v as u32).sum();
    f.push((s & 0x7F) as u8);
    f.push(0xF7);
    f
}

// ------------------------------------------------------------------ waves

/// A WAV's samples, mono (the channels' mean).
fn parse_wav(b: &[u8]) -> Result<Vec<f64>, String> {
    if b.len() < 12 || &b[..4] != b"RIFF" || &b[8..12] != b"WAVE" {
        return Err("non è un file WAV".into());
    }
    let (mut i, mut fmt, mut data) = (12usize, None, None);
    while i + 8 <= b.len() {
        let n = u32::from_le_bytes([b[i + 4], b[i + 5], b[i + 6], b[i + 7]]) as usize;
        let body = &b[i + 8..(i + 8 + n).min(b.len())];
        match &b[i..i + 4] {
            b"fmt " => fmt = Some(body),
            b"data" => data = Some(body),
            _ => {}
        }
        i += 8 + n + (n & 1);
    }
    let (fmt, data) = (fmt.ok_or("WAV senza fmt")?, data.ok_or("WAV senza dati")?);
    if fmt.len() < 16 {
        return Err("WAV: fmt corto".into());
    }
    let u16le = |o: usize| u16::from_le_bytes([fmt[o], fmt[o + 1]]);
    let mut tag = u16le(0);
    let ch = u16le(2).max(1) as usize;
    let bits = u16le(14) as usize;
    if tag == 0xFFFE && fmt.len() >= 26 {
        tag = u16le(24);
    }
    let w = bits / 8;
    if w == 0 {
        return Err("WAV: bit non validi".into());
    }
    let frames = data.len() / (w * ch);
    let rd = |o: usize| -> Option<f64> {
        let d = &data[o..o + w];
        Some(match (tag, bits) {
            (3, 32) => f32::from_le_bytes([d[0], d[1], d[2], d[3]]) as f64,
            (3, 64) => f64::from_le_bytes(d.try_into().ok()?),
            (1, 8) => (d[0] as f64 - 128.0) / 128.0,
            (1, 16) => i16::from_le_bytes([d[0], d[1]]) as f64 / 32768.0,
            (1, 24) => (((d[0] as i32) | (d[1] as i32) << 8 | (d[2] as i32) << 16) << 8 >> 8) as f64 / 8388608.0,
            (1, 32) => i32::from_le_bytes([d[0], d[1], d[2], d[3]]) as f64 / 2147483648.0,
            _ => return None,
        })
    };
    let mut x = Vec::with_capacity(frames);
    for k in 0..frames {
        let mut s = 0.0;
        for c in 0..ch {
            s += rd((k * ch + c) * w).ok_or_else(|| format!("WAV: formato {tag} a {bits} bit non supportato"))?;
        }
        x.push(s / ch as f64);
    }
    Ok(x)
}

fn synth(amp: &[f64; 64], phs: &[f64; 64], n: usize) -> Vec<f64> {
    (0..n)
        .map(|k| {
            let t = k as f64 / n as f64;
            (0..64).map(|h| amp[h] * (std::f64::consts::TAU * ((h + 1) as f64 * t + phs[h])).sin()).sum()
        })
        .collect()
}

/// A cycle → its first 64 harmonics (y = Σ a sin 2π(n t + phase)), the peak of their sum at 1.
fn harmonics(x0: &[f64]) -> Result<([f64; 64], [f64; 64]), String> {
    let n = x0.len();
    if n < 4 {
        return Err("ciclo troppo corto".into());
    }
    let mean = x0.iter().sum::<f64>() / n as f64;
    let x: Vec<f64> = x0.iter().map(|v| v - mean).collect();
    let (mut amp, mut phs) = ([0.0; 64], [0.0; 64]);
    let top = 64.min(n / 2 - usize::from(n % 2 == 0));
    for h in 1..=top {
        let (mut re, mut im) = (0.0, 0.0);
        for (k, v) in x.iter().enumerate() {
            let a = std::f64::consts::TAU * ((k * h) % n) as f64 / n as f64;
            re += v * a.cos();
            im -= v * a.sin();
        }
        amp[h - 1] = 2.0 * re.hypot(im) / n as f64;
        phs[h - 1] = ((im.atan2(re) / std::f64::consts::TAU + 0.25) % 1.0 + 1.0) % 1.0;
    }
    let pk = synth(&amp, &phs, 2048).iter().fold(0.0f64, |a, v| a.max(v.abs()));
    if pk <= 1e-12 {
        return Err("ciclo muto".into());
    }
    for a in amp.iter_mut() {
        *a /= pk;
    }
    Ok((amp, phs))
}

/// IEEE half precision of a non-negative finite value (round to nearest even).
fn half(v: f64) -> u16 {
    let f = (v as f32).to_bits();
    let exp = ((f >> 23) & 0xFF) as i32 - 127 + 15;
    let mant = f & 0x7F_FFFF;
    if v <= 0.0 {
        return 0;
    }
    if exp >= 31 {
        return 0x7BFF;
    }
    if exp <= 0 {
        // subnormal
        if exp < -10 {
            return 0;
        }
        let m = mant | 0x80_0000;
        let shift = (14 - exp) as u32;
        let mut h = m >> shift;
        let rem = m & ((1 << shift) - 1);
        let halfway = 1 << (shift - 1);
        if rem > halfway || (rem == halfway && h & 1 == 1) {
            h += 1;
        }
        return h as u16;
    }
    let mut h = ((exp as u32) << 10) | (mant >> 13);
    let rem = mant & 0x1FFF;
    if rem > 0x1000 || (rem == 0x1000 && h & 1 == 1) {
        h += 1;
    }
    h as u16
}

fn round_even(x: f64) -> f64 {
    let r = x.round();
    if (x - x.trunc()).abs() == 0.5 && r % 2.0 != 0.0 {
        r - x.signum()
    } else {
        r
    }
}

/// The 268-byte wave record: name 10, trim 1, flags 1, 64 × (half amplitude, u16 phase).
fn wave_record(amp: &[f64; 64], phs: &[f64; 64], name: &str) -> Vec<u8> {
    let mut r = vec![0u8; 12 + 64 * 4];
    let nm: String = name.chars().map(|c| if (' '..='~').contains(&c) { c } else { '_' }).take(10).collect();
    for (k, c) in format!("{nm:<10}").bytes().take(10).enumerate() {
        r[k] = c;
    }
    for h in 0..64 {
        let a = if amp[h].is_finite() && amp[h] > 0.0 { amp[h].min(60000.0) } else { 0.0 };
        let hv = half(a);
        let p = (round_even(((phs[h] % 1.0) + 1.0) % 1.0 * 65536.0) as u32 % 65536) as u16;
        r[12 + 4 * h..16 + 4 * h].copy_from_slice(&[hv as u8, (hv >> 8) as u8, p as u8, (p >> 8) as u8]);
    }
    r
}

fn crc16(b: &[u8]) -> u16 {
    let mut c: u16 = 0xFFFF;
    for &x in b {
        c ^= (x as u16) << 8;
        for _ in 0..8 {
            c = if c & 0x8000 != 0 { (c << 1) ^ 0x1021 } else { c << 1 };
        }
    }
    c
}

fn pack7(d: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    for g in d.chunks(7) {
        out.push(g.iter().enumerate().fold(0u8, |a, (k, b)| a | ((b >> 7) & 1) << k));
        out.extend(g.iter().map(|b| b & 0x7F));
    }
    out
}

fn wave_write(slot: u8, rec: &[u8]) -> Vec<u8> {
    let c = crc16(rec);
    let mut f = vec![0xF0, 0x7D, 0x56, 0x46, 0x10, slot];
    f.extend(pack7(rec));
    f.extend([((c >> 14) & 3) as u8, ((c >> 7) & 0x7F) as u8, (c & 0x7F) as u8, 0xF7]);
    f
}

// ------------------------------------------------------------------ the cable

struct Link {
    m: Machine,
}

impl Link {
    fn run_ms(&mut self, ms: u64) {
        let end = self.m.soc.periph.ms() + ms;
        while self.m.soc.periph.ms() < end && self.m.halted().is_none() {
            self.m.run(20_000);
            self.m.soc.periph.audio.clear();
            let _ = self.m.soc.usb.midi_take();
        }
    }

    /// Send `msg` and wait (emulated time) for the answer `want` takes.
    fn ask(&mut self, msg: &[u8], want: &dyn Fn(&[u8]) -> bool, ms: u64) -> Option<Vec<u8>> {
        self.m.soc.usb.midi_send(msg);
        let end = self.m.soc.periph.ms() + ms;
        while self.m.soc.periph.ms() < end && self.m.halted().is_none() {
            self.m.run(20_000);
            self.m.soc.periph.audio.clear();
            if let Some(r) = self.m.soc.usb.midi_take().into_iter().find(|r| want(r)) {
                return Some(r);
            }
        }
        None
    }
}

fn bu(cmd: u8, args: &[u8]) -> Vec<u8> {
    let mut v = vec![0xF0, 0x7D, 0x42, 0x55, cmd];
    v.extend(args.iter().map(|a| a & 0x7F));
    v.push(0xF7);
    v
}

fn reply(r: &[u8], head: [u8; 4], cmd: u8) -> Option<&[u8]> {
    (r.len() >= 6 && r[..4] == head && r[4] == cmd && *r.last().unwrap() == 0xF7).then(|| &r[5..r.len() - 1])
}

const BU: [u8; 4] = [0xF0, 0x7D, 0x42, 0x55];
const WV: [u8; 4] = [0xF0, 0x7D, 0x56, 0x46];
const LETTERS: &[u8] = b"ABCDEF";

/// Put `jobs` into the firmware `pkg` (with its save `saved`): returns the flash as it ended.
pub fn install(pkg: &[u8], saved: Option<&[u8]>, o: &BootOptions, jobs: &[Job]) -> Result<Outcome, String> {
    let mut m = emu::new_machine(pkg, saved, o)?;
    m.soc.usb_plug();
    let mut l = Link { m };
    // the cable in: up to 5 s for the firmware to come up as a USB-MIDI device
    for _ in 0..50 {
        l.run_ms(100);
        if l.m.soc.usb.product().is_some() {
            break;
        }
    }
    if l.m.soc.usb.product().is_none() {
        return Err("il firmware non risponde via USB (non è InfeKt?)".into());
    }
    let mut report = Vec::new();
    // up as a device is not yet listening: a first boot (no save) takes InfeKt 1.3x some 10 s
    // of setting its flash up before it answers, 1.2x under 2 s. Asked again each second, up to 30 s.
    let mut hello = None;
    for _ in 0..30 {
        hello = l.ask(&bu(0x01, &[]), &|r| reply(r, BU, 0x41).is_some(), 1000);
        if hello.is_some() || l.m.halted().is_some() {
            break;
        }
    }

    // ---- the banks
    let bank_jobs: Vec<_> = jobs.iter().filter_map(|j| match j {
        Job::Bank { bank, slot, file } => Some((*bank, *slot, file)),
        _ => None,
    }).collect();
    if !bank_jobs.is_empty() {
        let h = hello.clone().ok_or("InfeKt non risponde (serve InfeKt 1.05 o più recente)")?;
        let ver = reply(&h, BU, 0x41).and_then(|a| a.first().copied()).unwrap_or(0);
        let nbanks = if ver >= 3 { 6 } else { 3 };
        // where each single goes: bank -> slot -> single
        let mut plan: std::collections::BTreeMap<u8, std::collections::BTreeMap<u8, Single>> = Default::default();
        let mut next = [0u8; 8];
        for (bank, slot, file) in bank_jobs {
            let singles = singles_of(file);
            if singles.is_empty() {
                return Err("nel file non ci sono suoni (singles Virus/InfeKt)".into());
            }
            match bank {
                Some(b) => {
                    let b = b.min(7);
                    let mut s = if slot == 0xFF { next[b as usize] } else { slot };
                    for x in singles {
                        if s > 127 {
                            break;
                        }
                        plan.entry(b).or_default().insert(s, x);
                        s += 1;
                    }
                    next[b as usize] = s;
                }
                None => {
                    if singles.iter().any(|s| !(3..=8).contains(&s.bank)) {
                        return Err("il file non dice in quale banco vanno i suoni: scegli un banco".into());
                    }
                    for x in singles {
                        let (b, p) = (x.bank - 3, x.prog);
                        plan.entry(b).or_default().insert(p, x);
                    }
                }
            }
        }
        for (bank, slots) in plan {
            if bank as usize >= nbanks {
                return Err(format!("questo InfeKt non ha il banco {}", LETTERS[bank as usize] as char));
            }
            let n = slots.len();
            let armed = l.ask(&bu(0x02, &[bank, (n >> 7) as u8, n as u8]), &|r| reply(r, BU, 0x42).is_some(), 3000)
                .ok_or("InfeKt non ha risposto all'apertura del banco")?;
            if reply(&armed, BU, 0x42).and_then(|a| a.get(1).copied()) != Some(0) {
                return Err(format!("InfeKt ha rifiutato il banco {}", LETTERS[bank as usize] as char));
            }
            let mut failed = 0;
            for (&slot, s) in &slots {
                let f = build_single(&s.data, slot);
                let want = move |r: &[u8]| reply(r, BU, 0x50).and_then(|a| a.first().copied()) == Some(slot);
                if l.ask(&f, &want, 1500).is_none() && l.ask(&f, &want, 1500).is_none() {
                    failed += 1;
                }
            }
            for (&slot, s) in &slots {
                if let Some(x) = &s.ext {
                    let want = move |r: &[u8]| reply(r, BU, 0x51).and_then(|a| a.first().copied()) == Some(slot);
                    let _ = l.ask(&build_ext(x, slot), &want, 1500);
                }
            }
            let e = l.ask(&bu(0x03, &[]), &|r| reply(r, BU, 0x43).is_some(), 15000)
                .ok_or("InfeKt non ha confermato il salvataggio del banco")?;
            let a = reply(&e, BU, 0x43).unwrap_or(&[]);
            if a.get(3) == Some(&3) {
                return Err("InfeKt: scrittura nella flash non riuscita".into());
            }
            let saved = (*a.get(1).unwrap_or(&0) as usize) << 7 | *a.get(2).unwrap_or(&0) as usize;
            report.push(format!(
                "banco {}: {} suoni{}",
                LETTERS[bank as usize] as char,
                saved,
                if failed > 0 { format!(" ({failed} non accettati)") } else { String::new() }
            ));
        }
    }

    // ---- the waves
    let waves: Vec<_> = jobs.iter().filter_map(|j| match j {
        Job::Wave { slot, name, wav } => Some((*slot, name, wav)),
        _ => None,
    }).collect();
    if !waves.is_empty() {
        let _ = l.ask(&[0xF0, 0x7D, 0x56, 0x46, 0x01, 0xF7], &|r| reply(r, WV, 0x41).is_some(), 2000);
        let mut ok = 0;
        for (slot, name, wav) in &waves {
            if !(2..=63).contains(slot) {
                continue;
            }
            let (amp, phs) = harmonics(&parse_wav(wav)?)?;
            let f = wave_write(*slot, &wave_record(&amp, &phs, name));
            let s = *slot;
            let want = move |r: &[u8]| reply(r, WV, 0x50).is_some_and(|a| a.len() >= 3 && a[1] == s);
            if let Some(r) = l.ask(&f, &want, 3000) {
                if reply(&r, WV, 0x50).map(|a| a[2]) == Some(0) {
                    ok += 1;
                }
            }
        }
        report.push(format!("{ok} wavetable"));
    }

    l.run_ms(500);
    if let Some(h) = l.m.halted() {
        return Err(format!("il firmware si è fermato: {h}"));
    }
    Ok(Outcome { records: emu::records(&l.m), report: report.join(", ") })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn half_floats() {
        assert_eq!(half(1.0), 0x3C00);
        assert_eq!(half(0.5), 0x3800);
        assert_eq!(half(60000.0), 0x7B53);
        assert_eq!(half(0.0), 0);
        assert_eq!(half(1e-6), 0x0011);
    }

    #[test]
    fn a_sine_is_its_first_harmonic() {
        let x: Vec<f64> = (0..600).map(|k| (std::f64::consts::TAU * k as f64 / 600.0).sin()).collect();
        let (amp, phs) = harmonics(&x).unwrap();
        assert!((amp[0] - 1.0).abs() < 1e-9 && amp[1..].iter().all(|a| a.abs() < 1e-9));
        assert!((phs[0] - 0.0).abs() < 1e-9 || (phs[0] - 1.0).abs() < 1e-9);
    }

    #[test]
    fn singles_from_syx_with_their_extension() {
        let mut file = build_single(&[1u8; 256], 5);
        file[7] = 3; // bank A
        file.extend(build_ext(&[7, 8, 9], 5));
        let s = singles_of(&file);
        assert_eq!(s.len(), 1);
        assert_eq!((s[0].bank, s[0].prog), (3, 5));
        assert_eq!(s[0].ext.as_deref(), Some(&[7u8, 8, 9][..]));
    }

    #[test]
    fn singles_from_a_midi_file() {
        let single = build_single(&[2u8; 256], 0);
        let mut trk = vec![0x00, 0xF0];
        let body = &single[1..];
        let mut l = body.len();
        let mut v = vec![(l & 0x7F) as u8];
        l >>= 7;
        while l > 0 {
            v.insert(0, (l & 0x7F) as u8 | 0x80);
            l >>= 7;
        }
        trk.extend(v);
        trk.extend_from_slice(body);
        trk.extend([0x00, 0xFF, 0x2F, 0x00]);
        let mut mid = b"MThd\0\0\0\x06\0\0\0\x01\0\x60".to_vec();
        mid.extend(b"MTrk");
        mid.extend((trk.len() as u32).to_be_bytes());
        mid.extend(trk);
        assert_eq!(singles_of(&mid).len(), 1);
    }
}
