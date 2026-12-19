//! FM1-RM: the FM-1's pitch and mod wheels, as two vertical sliders in a strip left of the
//! panel. They play into the MIDI IN jack (no CPU cost: the firmware reads it as a cable would
//! bring it): pitch bend on channel 1, springing back to the centre on release; the mod slider a
//! control change, CC 1 unless another is chosen, staying where it is left.
//!
//! The strip is drawn here and the original panel (panel.rs) beside it, unchanged: `Ui` keeps
//! the panel's own coordinates, the strip being left of x = 0 (negative x).

use crate::panel::{self, mix, rrect, text, Theme, AMBER, ROOM};

/// The strip's width, panel pixels; the whole canvas.
pub const STRIP: usize = 196;
pub const W: usize = panel::W + STRIP;
pub const H: usize = panel::H;

/// The tray the sliders sit in (strip coordinates: x from the canvas' left edge).
const TRAY: (f32, f32, f32, f32) = (34.0, 34.0, 148.0, 764.0);
/// The sliders' centre x (pitch, mod), and their groove's top and bottom.
const CX: [f32; 2] = [TRAY.0 + 37.0, TRAY.0 + 111.0];
const TOP: f32 = 112.0;
const BOT: f32 = 772.0;
/// The thumb (cap) the finger drags.
const THUMB: (f32, f32) = (62.0, 38.0);
/// Drag, panel pixels, for a full bend (up or down) and for the mod slider's whole range.
pub const PITCH_SPAN: f32 = 240.0;
pub const MOD_SPAN: f32 = 420.0;

/// The slider under (x, y) in the panel's coordinates (the strip at negative x): 0 pitch, 1 mod.
pub fn hit(x: f32, y: f32) -> Option<usize> {
    let sx = x + STRIP as f32;
    if sx < 0.0 || sx >= STRIP as f32 || y < TRAY.1 || y > TRAY.1 + TRAY.3 {
        return None;
    }
    Some(if sx < (CX[0] + CX[1]) / 2.0 { 0 } else { 1 })
}

/// Where a slider's thumb sits: pitch -1..1 about the centre, mod 0..1 up from the bottom.
fn thumb_y(i: usize, v: f32) -> f32 {
    if i == 0 {
        (TOP + BOT) / 2.0 - v.clamp(-1.0, 1.0) * (BOT - TOP) / 2.0
    } else {
        BOT - v.clamp(0.0, 1.0) * (BOT - TOP)
    }
}

/// The strip's parts that never change, on a canvas W wide: body, tray, labels, scales. `cc` is
/// the mod slider's controller, shown under its name.
pub fn base(theme: &Theme, cc: u8) -> Vec<u32> {
    panel::canvas(W);
    let mut b = vec![ROOM; W * H];
    rrect(&mut b, 14.0, 14.0, (W - 28) as f32, (H - 28) as f32, 30.0, theme.body_top, theme.body_bot);
    rrect(&mut b, TRAY.0, TRAY.1, TRAY.2, TRAY.3, 18.0, theme.tray, theme.tray);
    let ink = 0xc4c2bc;
    let dim = mix(theme.tray, 0xffffff, 0.3);
    text(&mut b, CX[0], 50.0, "PITCH", 2, ink);
    text(&mut b, CX[1], 50.0, "MOD", 2, ink);
    text(&mut b, CX[1], 76.0, &format!("CC {cc}"), 1, dim);
    text(&mut b, CX[0], 76.0, "BEND", 1, dim);
    for (i, &cx) in CX.iter().enumerate() {
        // the groove, sunk
        rrect(&mut b, cx - 5.0, TOP - 6.0, 10.0, BOT - TOP + 12.0, 5.0, 0x060607, 0x101012);
        // the scale: a tick every eighth, the rest (pitch: the centre, mod: the bottom) longer
        for k in 0..=8 {
            let y = TOP + (BOT - TOP) * k as f32 / 8.0;
            let rest = if i == 0 { k == 4 } else { k == 8 };
            let l = if rest { 14.0 } else { 7.0 };
            let c = if rest { mix(dim, ink, 0.5) } else { dim };
            rrect(&mut b, cx - 13.0 - l, y - 1.0, l, 2.0, 1.0, c, c);
            rrect(&mut b, cx + 13.0, y - 1.0, l, 2.0, 1.0, c, c);
        }
    }
    b
}

/// Lay the original panel's frame (`inner`, panel::W wide) over the strip's canvas, right of the
/// strip: all but its room around the body and its left corners (the strip's body goes on there).
pub fn blit(dst: &mut [u32], inner: &[u32]) {
    // the body's left corners: 30 px round, from 14 px in; their anti-aliased rim stays out
    let c = 44.0;
    let rim = |x: usize, y: usize| {
        let (fx, fy) = (x as f32 + 0.5, y as f32 + 0.5);
        let cy = if fy < c { c } else if fy > (H as f32 - c) { H as f32 - c } else { return false };
        fx < c && (fx - c).hypot(fy - cy) > 28.5
    };
    for y in 0..H {
        let row = &inner[y * panel::W..(y + 1) * panel::W];
        let out = &mut dst[y * W + STRIP..(y + 1) * W];
        for (x, (&p, d)) in row.iter().zip(out.iter_mut()).enumerate() {
            if p != ROOM && x >= 14 && !rim(x, y) {
                *d = p;
            }
        }
    }
}

/// The sliders as they are: pitch -1..1, mod 0..1, each lit while a finger holds it.
pub fn draw(buf: &mut [u32], theme: &Theme, pitch: f32, modv: f32, held: [bool; 2]) {
    panel::canvas(W);
    for i in 0..2 {
        let cx = CX[i];
        let ty = thumb_y(i, if i == 0 { pitch } else { modv });
        // how far it is from rest, lit in amber along the groove
        let rest = if i == 0 { (TOP + BOT) / 2.0 } else { BOT };
        let (a, z) = (ty.min(rest), ty.max(rest));
        if z - a >= 1.0 {
            let glow = if held[i] { 0.95 } else { 0.7 };
            let c = mix(0x101012, AMBER, glow);
            rrect(buf, cx - 3.0, a, 6.0, z - a, 3.0, c, c);
        }
        // the thumb: shadow, cap, and its line (amber while held or away from rest)
        let (w, h) = THUMB;
        rrect(buf, cx - w / 2.0 + 1.0, ty - h / 2.0 + 4.0, w, h, 9.0, 0x161618, 0x161618);
        rrect(buf, cx - w / 2.0, ty - h / 2.0, w, h, 9.0, mix(theme.btn_top, 0xffffff, 0.06), theme.btn_bot);
        let away = (ty - rest).abs() > 0.5;
        let line = if held[i] { 0xffd28a } else if away { AMBER } else { theme.btn_ink };
        rrect(buf, cx - w / 2.0 + 10.0, ty - 2.0, w - 20.0, 4.0, 2.0, line, line);
    }
}
