//! FM1-RM: the FM-1's pitch and mod wheels, two drums beside the keyboard, as tall as it, in a
//! strip left of the panel. They play into the MIDI IN jack (no CPU cost: the firmware reads it as a cable would
//! bring it): pitch bend on channel 1, springing back to the centre on release; the mod slider a
//! control change, CC 1 unless another is chosen, staying where it is left.
//!
//! The strip is drawn here and the original panel (panel.rs) beside it, unchanged: `Ui` keeps
//! the panel's own coordinates, the strip being left of x = 0 (negative x).

use crate::panel::{self, mix, rrect, text, Theme, AMBER, ROOM};

/// The strip's width, panel pixels; the whole canvas.
pub const STRIP: usize = 150;
pub const W: usize = panel::W + STRIP;
pub const H: usize = panel::H;

/// The tray the wheels sit in: beside the keyboard, as tall as its tray (panel.rs: 562..798).
const TRAY: (f32, f32, f32, f32) = (30.0, 562.0, 116.0, 236.0);
/// The wheels' centre x (pitch, mod), their slot's width, and the drum's top and bottom.
const CX: [f32; 2] = [TRAY.0 + 31.0, TRAY.0 + 85.0];
const WW: f32 = 40.0;
const TOP: f32 = TRAY.1 + 16.0;
const BOT: f32 = TRAY.1 + TRAY.3 - 16.0;
/// How far the drum turns (degrees) from rest to a full bend, or across the mod's range.
const SWEEP: f32 = 50.0;
/// Drag, panel pixels, for a full bend (up or down) and for the mod wheel's whole range: the
/// drum's surface follows the finger.
pub const PITCH_SPAN: f32 = (BOT - TOP) / 2.0 * SWEEP * std::f32::consts::PI / 180.0;
pub const MOD_SPAN: f32 = 2.0 * PITCH_SPAN;

/// The wheel under (x, y) in the panel's coordinates (the strip at negative x): 0 pitch, 1 mod.
pub fn hit(x: f32, y: f32) -> Option<usize> {
    let sx = x + STRIP as f32;
    if sx < 0.0 || sx >= STRIP as f32 || y < TRAY.1 - 30.0 || y > TRAY.1 + TRAY.3 + 10.0 {
        return None;
    }
    Some(if sx < (CX[0] + CX[1]) / 2.0 { 0 } else { 1 })
}

/// The strip's parts that never change, on a canvas W wide: body, the wheels' tray and slots,
/// their names above. `cc` is the mod wheel's controller, shown by its name.
pub fn base(theme: &Theme, cc: u8) -> Vec<u32> {
    panel::canvas(W);
    let mut b = vec![ROOM; W * H];
    rrect(&mut b, 14.0, 14.0, (W - 28) as f32, (H - 28) as f32, 30.0, theme.body_top, theme.body_bot);
    // the tray, as the keyboard's
    rrect(&mut b, TRAY.0, TRAY.1, TRAY.2, TRAY.3, 22.0, 0x2f2f33, 0x27272a);
    text(&mut b, CX[0], TRAY.1 - 46.0, "PITCH", 2, theme.silk);
    text(&mut b, CX[1], TRAY.1 - 46.0, "MOD", 2, theme.silk);
    text(&mut b, CX[1], TRAY.1 - 24.0, &format!("CC{cc}"), 1, mix(theme.silk, theme.body_top, 0.35));
    for &cx in CX.iter() {
        // the slot the drum turns in, sunk
        rrect(&mut b, cx - WW / 2.0 - 4.0, TOP - 6.0, WW + 8.0, BOT - TOP + 12.0, 8.0, 0x050506, 0x0c0c0e);
    }
    // the pitch wheel's centre: a notch beside it
    let cy = (TOP + BOT) / 2.0;
    let n = mix(theme.silk, 0x2f2f33, 0.3);
    rrect(&mut b, CX[0] - WW / 2.0 - 12.0, cy - 1.0, 6.0, 2.0, 1.0, n, n);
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

/// The wheels as they are: pitch -1..1, mod 0..1, each lit while a finger holds it. A drum in
/// its slot, shaded as a cylinder, its ribs turning with it, and a line on it where it stands.
pub fn draw(buf: &mut [u32], _theme: &Theme, pitch: f32, modv: f32, held: [bool; 2]) {
    panel::canvas(W);
    let (cy, r) = ((TOP + BOT) / 2.0, (BOT - TOP) / 2.0);
    for i in 0..2 {
        let cx = CX[i];
        // the drum's turn, degrees (up: positive): pitch about the centre, mod from the bottom
        let turn = if i == 0 { pitch.clamp(-1.0, 1.0) * SWEEP } else { (modv.clamp(0.0, 1.0) * 2.0 - 1.0) * SWEEP };
        let t = turn.to_radians();
        for py in TOP as i32..BOT as i32 {
            let v = ((py as f32 + 0.5 - cy) / r).clamp(-0.999, 0.999);
            let th = v.asin(); // where on the drum this row is (up: negative)
            let face = th.cos();
            // ribs every 9 degrees of the drum, carried round with it
            let rib = ((th + t) * 40.0).sin();
            let ridge = (rib * 0.5 + 0.5).powf(5.0);
            let light = (face * 0.9 - v * 0.2).clamp(0.0, 1.0);
            let base = mix(0x111114, mix(0x3b3e44, 0x6a6e76, ridge), light);
            for px in (cx - WW / 2.0) as i32..(cx + WW / 2.0) as i32 {
                // the drum's edges, rounded off
                let e = ((px as f32 + 0.5 - (cx - WW / 2.0)).min(cx + WW / 2.0 - px as f32 - 0.5) / 6.0).clamp(0.0, 1.0);
                panel::put(buf, px, py, mix(0x0b0b0d, base, 0.35 + 0.65 * e), 1.0);
            }
        }
        // the line on the drum: where it stands (at the centre of the slot when at rest)
        let at = -t; // the line sits at drum angle 0, so it shows at -turn
        if at.abs() < 1.45 {
            let ly = cy + r * at.sin();
            let lit = if held[i] { 1.0 } else if turn.abs() > 0.5 && i == 0 || i == 1 && modv > 0.004 { 0.85 } else { 0.0 };
            let c = mix(0xd8d6d0, AMBER, lit);
            let thick = (3.5 * at.cos()).max(1.0);
            rrect(buf, cx - WW / 2.0 + 5.0, ly - thick / 2.0, WW - 10.0, thick, thick / 2.0, c, c);
        }
    }
}
