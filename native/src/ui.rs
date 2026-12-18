//! The front panel on the phone: fm1-emu's own panel drawing (FM-1 and SMK-37) and its touch
//! handling, ported from the web page's pointer code: every finger on its own, keys held while
//! touched (sliding across keys plays a glissando), knobs turned by dragging up / down, MASTER
//! as a pot, the SMK-37's pads, faders and wheels.

use crate::{panel, panel_smk};
use fm1_soc::smk::{ANALOG_MOD, ANALOG_PITCH, MOD_REST, PITCH_REST};
use fm1_soc::Action;
use std::collections::HashMap;
use std::time::{Duration, Instant};

/// A step button held: it steps again after this, then every STEP_EVERY.
const STEP_FIRST: Duration = Duration::from_millis(450);
const STEP_EVERY: Duration = Duration::from_millis(110);
/// `Ptr::grab` of the step buttons: STEP_GRAB + index into panel::STEPS.
const STEP_GRAB: i32 = 500;
/// `Ptr::grab` of the FM-1's HOLD button.
const HOLD_GRAB: i32 = 510;
/// `Ptr::grab` of the FM-1 screen: swiped up / down it turns PRESETS, left / right SELECT.
const LCD_GRAB: i32 = 600;
/// Panel pixels of swipe on the screen before its direction is chosen, and per click.
const LCD_LOCK: f32 = 14.0;
const LCD_PER_PRESET: f32 = 48.0;
const LCD_PER_SELECT: f32 = 36.0;
const LCD_PER_KNOB: f32 = 12.0;
/// The screen's bottom band (from this far down its 480 panel pixels), in four columns: an
/// up / down swipe there turns KNOB1..4, whose parameters most firmwares show there.
const LCD_KNOB_BAND: f32 = 300.0;
/// ENCS index of KNOB1 (KNOB2..4 follow).
const ENC_KNOB1: i32 = 3;
/// ENCS indices of SELECT and PRESETS.
const ENC_SELECT: i32 = 0;
const ENC_PRESETS: i32 = 1;

const NKEY: i32 = 37;
/// Panel pixels of drag per encoder click (the page's 12, a little finer for a finger).
const DRAG_PER_CLICK: f32 = 10.0;

#[derive(Clone, Copy)]
struct Ptr {
    grab: i32,
    last_x: f32,
    last_y: f32,
    acc: f32,
    held: i32,
    /// the screen: where the finger went down, and the swipe's direction once chosen
    /// (0 not yet, 1 up / down, 2 left / right)
    start: (f32, f32),
    axis: u8,
}

pub struct Ui {
    pub board: u32,
    theme: usize,
    base: Vec<u32>,
    buf: Vec<u32>,
    pub lcd: Vec<u16>,
    pub lcd_rev: u32,
    pub leds: [f32; 41],
    pub pads: [u32; 16],
    holds: [u8; 64],
    down: [bool; 64],
    enc_clicks: [i32; 8],
    turning: [u32; 9],
    pot: u16,
    analog: [u16; 23],
    pointers: HashMap<i32, Ptr>,
    /// the FM-1's step buttons held, and when each steps next
    steps: [Option<Instant>; 2],
    /// FM-1 HOLD: on, and the note keys it keeps held (each once in `holds`)
    hold: bool,
    latched: Vec<i32>,
    /// something changed since the last draw
    dirty: bool,
}

impl Ui {
    pub fn new() -> Ui {
        let mut u = Ui {
            board: 0,
            theme: 0,
            base: Vec::new(),
            buf: Vec::new(),
            lcd: vec![0; 240 * 240],
            lcd_rev: u32::MAX,
            leds: [0.0; 41],
            pads: [0; 16],
            holds: [0; 64],
            down: [false; 64],
            enc_clicks: [0; 8],
            turning: [0; 9],
            pot: 900,
            analog: [0; 23],
            pointers: HashMap::new(),
            steps: [None; 2],
            hold: false,
            latched: Vec::new(),
            dirty: true,
        };
        u.set_board(0);
        u
    }

    pub fn set_board(&mut self, b: u32) {
        self.board = b;
        self.base = Vec::new();
        self.holds = [0; 64];
        self.down = [false; 64];
        self.pointers.clear();
        self.steps = [None; 2];
        self.hold = false;
        self.latched.clear();
        self.analog = [0; 23];
        self.analog[ANALOG_PITCH as usize] = PITCH_REST;
        self.analog[ANALOG_MOD as usize] = MOD_REST;
        self.dirty = true;
    }

    pub fn set_theme(&mut self, id: usize) {
        let id = id.min(panel::THEMES.len() - 1);
        if id != self.theme {
            self.theme = id;
            self.base = Vec::new();
            self.dirty = true;
        }
    }

    /// The FM-1's keyboard: 0 its pills, 1 piano keys (panel::set_key_style).
    pub fn set_key_style(&mut self, style: u8) {
        if style != panel::key_style() {
            panel::set_key_style(style);
            self.base = Vec::new();
            self.dirty = true;
        }
    }

    pub fn pot(&self) -> u16 {
        self.pot
    }

    pub fn width(&self) -> usize {
        if self.board == 1 { panel_smk::W } else { panel::W }
    }

    pub fn height(&self) -> usize {
        if self.board == 1 { panel_smk::H } else { panel::H }
    }

    pub fn touch_dirty(&mut self) {
        self.dirty = true;
    }

    /// Draw the panel into `dst` (width x height pixels, RGBA bytes as an Android ARGB_8888
    /// bitmap holds them). False: nothing changed, `dst` untouched.
    pub fn draw(&mut self, dst: &mut [u32]) -> bool {
        let glowing = self.turning.iter().any(|&t| t > 0);
        if !self.dirty && !glowing {
            return false;
        }
        self.dirty = false;
        let smk = self.board == 1;
        let theme = &panel::THEMES[self.theme].2;
        if self.base.is_empty() {
            self.base = if smk { panel_smk::base() } else { panel::base(theme) };
            self.buf = vec![0; self.base.len()];
        }
        if smk {
            let a = &self.analog;
            let st = panel_smk::State {
                lcd: &self.lcd,
                enc_clicks: &self.enc_clicks,
                turning: &std::array::from_fn(|i| self.turning[i]),
                down: &self.down,
                leds: &std::array::from_fn(|k| self.leds[k]),
                pads: &self.pads,
                pad_force: &std::array::from_fn(|p| a[p]),
                faders: &std::array::from_fn(|f| a[16 + f]),
                pitch: a[ANALOG_PITCH as usize],
                modw: a[ANALOG_MOD as usize],
            };
            panel_smk::draw(&mut self.buf, &self.base, &st);
        } else {
            let st = panel::State {
                lcd: &self.lcd,
                enc_clicks: &std::array::from_fn(|i| self.enc_clicks[i]),
                pot: self.pot,
                down: &std::array::from_fn(|i| self.down[i]),
                leds: &self.leds,
                turning: &std::array::from_fn(|i| self.turning[i]),
                steps: &std::array::from_fn(|i| self.steps[i].is_some()),
                hold: self.hold,
            };
            panel::draw(&mut self.buf, &self.base, &st, theme);
        }
        for t in self.turning.iter_mut() {
            *t = t.saturating_sub(1);
        }
        let n = dst.len().min(self.buf.len());
        for (d, &p) in dst[..n].iter_mut().zip(&self.buf[..n]) {
            // 0x00RRGGBB -> bytes R, G, B, A (little-endian u32 0xAABBGGRR)
            *d = 0xff00_0000 | (p & 0x00ff00) | ((p >> 16) & 0xff) | ((p & 0xff) << 16);
        }
        true
    }

    // ------------------------------------------------------------------ input

    fn hit(&self, x: f32, y: f32) -> (i32, f32) {
        if self.board == 1 {
            return match panel_smk::hit(x, y) {
                Some(panel_smk::Ctl::Enc(i)) => (i as i32, 0.0),
                Some(panel_smk::Ctl::Btn(id)) => (100 + id as i32, 0.0),
                Some(panel_smk::Ctl::Key(id, f)) => (100 + id as i32, f),
                Some(panel_smk::Ctl::Pad(p)) => (200 + p as i32, 0.0),
                Some(panel_smk::Ctl::Fader(f)) => (300 + f as i32, 0.0),
                Some(panel_smk::Ctl::Pitch) => (400, 0.0),
                Some(panel_smk::Ctl::Mod) => (401, 0.0),
                None => (-1, 0.0),
            };
        }
        match panel::hit(x, y) {
            Some(panel::Ctl::Enc(i)) => (i as i32, 0.0),
            Some(panel::Ctl::Pot) => (7, 0.0),
            Some(panel::Ctl::Btn(id)) | Some(panel::Ctl::Key(id)) => (100 + id as i32, 0.0),
            Some(panel::Ctl::Step(i)) => (STEP_GRAB + i as i32, 0.0),
            Some(panel::Ctl::Lcd) => (LCD_GRAB, 0.0),
            Some(panel::Ctl::Hold) => (HOLD_GRAB, 0.0),
            None => (-1, 0.0),
        }
    }

    fn enc_id(&self, i: i32) -> u8 {
        if self.board == 1 {
            i as u8
        } else {
            panel::ENCS.get(i as usize).map_or(0, |e| e.1)
        }
    }

    fn set_key(&mut self, id: i32, on: bool, out: &mut Vec<Action>) {
        if self.down[id as usize] == on {
            return;
        }
        self.down[id as usize] = on;
        self.dirty = true;
        out.push(Action::Key { id: id as u8, down: on });
    }

    fn press(&mut self, id: i32, out: &mut Vec<Action>) {
        let h = &mut self.holds[id as usize];
        *h += 1;
        if *h == 1 {
            self.set_key(id, true, out);
        }
    }

    fn unpress(&mut self, id: i32, out: &mut Vec<Action>) {
        let h = &mut self.holds[id as usize];
        if *h > 0 {
            *h -= 1;
            if *h == 0 {
                self.set_key(id, false, out);
            }
        }
    }

    fn turn(&mut self, i: i32, clicks: i32, out: &mut Vec<Action>) {
        self.enc_clicks[i as usize] += clicks;
        self.turning[i as usize] = 10;
        self.dirty = true;
        out.push(Action::Enc { enc: self.enc_id(i), clicks });
    }

    pub fn set_pot(&mut self, v: f32, out: &mut Vec<Action>) {
        let v = v.round().clamp(0.0, 1023.0) as u16;
        if v == self.pot {
            return;
        }
        self.pot = v;
        self.turning[7] = 10;
        self.dirty = true;
        out.push(Action::Adc { ch: 4, value: v });
    }

    fn set_analog(&mut self, i: usize, v: f32, out: &mut Vec<Action>) {
        let v = v.round().clamp(0.0, 1023.0) as u16;
        if self.analog[i] == v {
            return;
        }
        self.analog[i] = v;
        self.dirty = true;
        out.push(Action::Adc { ch: i as u8, value: v });
    }

    /// SMK-37: the next keys' velocity from how far down the key was hit (0 soft .. 1 hard),
    /// as the time between a key's two contacts (80 ms .. 2 ms).
    fn velocity(&mut self, f: f32) -> u32 {
        let f = f.clamp(0.0, 1.0) as f64;
        (80000f64.ln() + (2000f64.ln() - 80000f64.ln()) * f).exp().round() as u32
    }

    fn slide(&mut self, grab: i32, y: f32, out: &mut Vec<Action>) {
        if grab < 300 {
            self.set_analog((grab - 200) as usize, 700.0, out);
        } else if grab < 400 {
            let v = panel_smk::fader_value((grab - 300) as usize, y) as f32;
            self.set_analog((16 + grab - 300) as usize, v, out);
        } else {
            let pitch = grab == 400;
            let v = panel_smk::wheel_value(pitch, y) as f32;
            self.set_analog(if pitch { 20 } else { 21 }, v, out);
        }
    }

    /// A finger down at panel coordinates. Returns the SMK-37 velocity to set first, if any.
    pub fn down(&mut self, id: i32, x: f32, y: f32, out: &mut Vec<Action>, vel: &mut Option<u32>) {
        let (grab, hy) = self.hit(x, y);
        let mut p = Ptr { grab, last_x: x, last_y: y, acc: 0.0, held: -1, start: (x, y), axis: 0 };
        if (100..200).contains(&grab) {
            p.held = grab - 100;
            if self.board == 1 && p.held < NKEY {
                *vel = Some(self.velocity(hy));
            }
            // HOLD: a new chord (no finger on a note key) lets the held one go first
            if self.hold && Self::note_key(p.held) && !self.finger_on_note() {
                self.release_latched(out);
            }
            self.press(p.held, out);
        } else if self.board == 1 && grab >= 200 {
            self.slide(grab, y, out);
        } else if self.board == 0 && grab == HOLD_GRAB {
            self.hold = !self.hold;
            if !self.hold {
                self.release_latched(out);
            }
            self.dirty = true;
        } else if self.board == 0 && (STEP_GRAB..STEP_GRAB + 2).contains(&grab) {
            let i = (grab - STEP_GRAB) as usize;
            self.step(i, out);
            self.steps[i] = Some(Instant::now() + STEP_FIRST);
            self.dirty = true;
        }
        self.pointers.insert(id, p);
    }

    pub fn moved(&mut self, id: i32, x: f32, y: f32, out: &mut Vec<Action>, vel: &mut Option<u32>) {
        let Some(mut p) = self.pointers.get(&id).copied() else { return };
        if p.grab < 0 {
            return;
        }
        let keys = if self.board == 1 { (0, NKEY) } else { (14, 41) };
        if (100..200).contains(&p.grab) && p.held >= keys.0 && p.held < keys.1 {
            let (h, hy) = self.hit(x, y);
            if h >= 100 + keys.0 && h < 100 + keys.1 && h - 100 != p.held {
                self.let_go(p.held, out);
                p.held = h - 100;
                if self.board == 1 {
                    *vel = Some(self.velocity(hy));
                }
                self.press(p.held, out);
            }
        } else if self.board == 0 && p.grab == LCD_GRAB {
            self.swipe(&mut p, x, y, out);
        } else if self.board == 1 && p.grab >= 300 {
            self.slide(p.grab, y, out);
        } else if p.grab >= 0 && p.grab < if self.board == 1 { 8 } else { 7 } {
            p.acc += p.last_y - y;
            while p.acc >= DRAG_PER_CLICK {
                p.acc -= DRAG_PER_CLICK;
                self.turn(p.grab, 1, out);
            }
            while p.acc <= -DRAG_PER_CLICK {
                p.acc += DRAG_PER_CLICK;
                self.turn(p.grab, -1, out);
            }
        } else if self.board == 0 && p.grab == 7 {
            let v = self.pot as f32 + (p.last_y - y) * 4.0;
            self.set_pot(v, out);
        }
        p.last_x = x;
        p.last_y = y;
        self.pointers.insert(id, p);
    }

    /// A finger swiping the FM-1's screen: once it has gone LCD_LOCK one way, up / down turns
    /// PRESETS (up: next) and left / right turns SELECT (right: next), one click per step; up /
    /// down in the bottom band turns the KNOB under the finger instead.
    fn swipe(&mut self, p: &mut Ptr, x: f32, y: f32, out: &mut Vec<Action>) {
        if p.axis == 0 {
            let (dx, dy) = (x - p.start.0, y - p.start.1);
            if dx.abs().max(dy.abs()) < LCD_LOCK {
                return;
            }
            p.axis = if dy.abs() >= dx.abs() { 1 } else { 2 };
            p.last_x = p.start.0;
            p.last_y = p.start.1;
        }
        let (enc, per) = if p.axis == 1 {
            p.acc += p.last_y - y;
            let (lx, ly) = (p.start.0 - panel::LCD_X as f32, p.start.1 - panel::LCD_Y as f32);
            if ly >= LCD_KNOB_BAND {
                (ENC_KNOB1 + ((lx / 120.0) as i32).clamp(0, 3), LCD_PER_KNOB)
            } else {
                (ENC_PRESETS, LCD_PER_PRESET)
            }
        } else {
            p.acc += x - p.last_x;
            (ENC_SELECT, LCD_PER_SELECT)
        };
        while p.acc >= per {
            p.acc -= per;
            self.turn(enc, 1, out);
        }
        while p.acc <= -per {
            p.acc += per;
            self.turn(enc, -1, out);
        }
    }

    /// FM-1 note keys (matrix 14..40): what HOLD keeps.
    fn note_key(id: i32) -> bool {
        (14..41).contains(&id)
    }

    fn finger_on_note(&self) -> bool {
        self.pointers.values().any(|p| p.held >= 0 && Self::note_key(p.held))
    }

    /// A finger leaves key `id`: let it go, or with HOLD on (an FM-1 note key) keep it held.
    fn let_go(&mut self, id: i32, out: &mut Vec<Action>) {
        if self.board == 0 && self.hold && Self::note_key(id) {
            if self.latched.contains(&id) {
                self.unpress(id, out); // (held twice: by HOLD already, and by this finger)
            } else {
                self.latched.push(id);
            }
        } else {
            self.unpress(id, out);
        }
    }

    fn release_latched(&mut self, out: &mut Vec<Action>) {
        for id in std::mem::take(&mut self.latched) {
            self.unpress(id, out);
        }
    }

    /// One click of a step button's encoder.
    fn step(&mut self, i: usize, out: &mut Vec<Action>) {
        let (_, enc, clicks, ..) = panel::STEPS[i];
        self.turn(enc as i32, clicks, out);
    }

    /// Time passing (every frame): a held step button repeats.
    pub fn tick(&mut self, out: &mut Vec<Action>) {
        let now = Instant::now();
        for i in 0..self.steps.len() {
            if let Some(due) = self.steps[i] {
                if now >= due {
                    self.step(i, out);
                    self.steps[i] = Some(now + STEP_EVERY);
                }
            }
        }
    }

    pub fn up(&mut self, id: i32, out: &mut Vec<Action>) {
        let Some(p) = self.pointers.remove(&id) else { return };
        if self.board == 0 && (STEP_GRAB..STEP_GRAB + 2).contains(&p.grab) {
            self.steps[(p.grab - STEP_GRAB) as usize] = None;
            self.dirty = true;
        }
        if p.held >= 0 {
            self.let_go(p.held, out);
        }
        if self.board == 1 && (200..216).contains(&p.grab) {
            self.set_analog((p.grab - 200) as usize, 0.0, out);
        }
        if self.board == 1 && p.grab == 400 {
            self.set_analog(ANALOG_PITCH as usize, PITCH_REST as f32, out);
        }
    }

    /// Every finger lifted (the app went to the background).
    pub fn release_all(&mut self, out: &mut Vec<Action>) {
        let ids: Vec<i32> = self.pointers.keys().copied().collect();
        for id in ids {
            self.up(id, out);
        }
        self.release_latched(out);
        self.hold = false;
        self.dirty = true;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn encs(out: &[Action]) -> Vec<(u8, i32)> {
        out.iter().filter_map(|a| match a { Action::Enc { enc, clicks } => Some((*enc, *clicks)), _ => None }).collect()
    }

    #[test]
    fn screen_swipes_turn_presets_and_select() {
        let (mut u, mut out, mut vel) = (Ui::new(), Vec::new(), None);
        let (cx, cy) = ((panel::LCD_X + 240) as f32, (panel::LCD_Y + 240) as f32);
        // a tap: nothing
        u.down(1, cx, cy, &mut out, &mut vel);
        u.moved(1, cx + 5.0, cy - 5.0, &mut out, &mut vel);
        u.up(1, &mut out);
        assert!(out.is_empty());
        // up 100: PRESETS (matrix encoder 6) +2, sideways wobble ignored
        u.down(2, cx, cy, &mut out, &mut vel);
        for k in 1..=10 {
            u.moved(2, cx + (k % 2) as f32 * 8.0, cy - 10.0 * k as f32, &mut out, &mut vel);
        }
        u.up(2, &mut out);
        assert_eq!(encs(&out), vec![(6, 1), (6, 1)]);
        out.clear();
        // left 80: SELECT (matrix encoder 0) -2
        u.down(3, cx, cy, &mut out, &mut vel);
        u.moved(3, cx - 80.0, cy + 6.0, &mut out, &mut vel);
        u.up(3, &mut out);
        assert_eq!(encs(&out), vec![(0, -1), (0, -1)]);
        out.clear();
        // the bottom band, third column, up 40: KNOB3 (matrix encoder 4) +3 (12 a click, counted from the touch)
        let (kx, ky) = ((panel::LCD_X + 300) as f32, (panel::LCD_Y + 420) as f32);
        u.down(4, kx, ky, &mut out, &mut vel);
        u.moved(4, kx, ky - 40.0, &mut out, &mut vel);
        u.up(4, &mut out);
        assert_eq!(encs(&out), vec![(4, 1), (4, 1), (4, 1)]);
    }

    /// (the keyboard style is the panel's, process-wide: tests that touch keys take turns)
    static KEYS: std::sync::Mutex<()> = std::sync::Mutex::new(());

    #[test]
    fn piano_keys_play_the_same_notes() {
        let _g = KEYS.lock().unwrap_or_else(|e| e.into_inner());
        let keys = |out: &[Action]| -> Vec<(u8, bool)> {
            out.iter().filter_map(|a| match a { Action::Key { id, down } => Some((*id, *down)), _ => None }).collect()
        };
        let (mut u, mut out, mut vel) = (Ui::new(), Vec::new(), None);
        u.set_key_style(1);
        let ks = panel::keys();
        assert_eq!(ks.len(), 27);
        // every key, touched in its middle (a white one low, below the blacks), is its own note
        for &(id, x, y, w, h, black) in &ks {
            let ty = if black { y + h / 2 } else { y + h * 85 / 100 };
            u.down(9, (x + w / 2) as f32, ty as f32, &mut out, &mut vel);
            u.up(9, &mut out);
            assert_eq!(keys(&out), vec![(id, true), (id, false)], "key {id}");
            out.clear();
        }
        u.set_key_style(0);
        assert_eq!(panel::key_style(), 0);
    }

    #[test]
    fn hold_keeps_a_chord_until_the_next() {
        let _g = KEYS.lock().unwrap_or_else(|e| e.into_inner());
        let keys = |out: &[Action]| -> Vec<(u8, bool)> {
            out.iter().filter_map(|a| match a { Action::Key { id, down } => Some((*id, *down)), _ => None }).collect()
        };
        let (mut u, mut out, mut vel) = (Ui::new(), Vec::new(), None);
        let at = |id: u8| {
            let k = panel::keys().into_iter().find(|k| k.0 == id).unwrap();
            ((k.1 + k.3 / 2) as f32, (k.2 + k.4 / 2) as f32)
        };
        let (hx, hy, hw, hh) = panel::HOLD;
        let hold = ((hx + hw / 2) as f32, (hy + hh / 2) as f32);
        u.down(1, hold.0, hold.1, &mut out, &mut vel);
        u.up(1, &mut out);
        // a chord of two keys, both let go: still held
        let (a, b, c) = (at(14), at(18), at(21));
        u.down(2, a.0, a.1, &mut out, &mut vel);
        u.down(3, b.0, b.1, &mut out, &mut vel);
        u.up(2, &mut out);
        u.up(3, &mut out);
        assert_eq!(keys(&out), vec![(14, true), (18, true)]);
        out.clear();
        // the next chord lets them go first
        u.down(4, c.0, c.1, &mut out, &mut vel);
        u.up(4, &mut out);
        assert_eq!(keys(&out), vec![(14, false), (18, false), (21, true)]);
        out.clear();
        // HOLD off: the held key goes
        u.down(5, hold.0, hold.1, &mut out, &mut vel);
        u.up(5, &mut out);
        assert_eq!(keys(&out), vec![(21, false)]);
    }
}
