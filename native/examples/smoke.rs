//! Host check: boot a package, run it for a few seconds of wall time with the app's own
//! emulation thread (paced by the wall clock: no audio device here), press a key, and write the
//! panel as the app draws it. `cargo run --release --example smoke -- PKG [SECONDS] [OUT.ppm]`
use fm1droid::emu::{BootOptions, Emu};
use fm1droid::ui::Ui;
use std::time::{Duration, Instant};

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let pkg = std::fs::read(&a[1]).expect("package");
    let secs: f64 = a.get(2).and_then(|s| s.parse().ok()).unwrap_or(3.0);
    let t0 = Instant::now();
    let e = Emu::boot(&pkg, None, &BootOptions { mhz: 240, flash_part: 0, jit: true, usb: false }).expect("boot");
    println!("booted in {:?}, board {:?}", t0.elapsed(), e.board);
    let mut ui = Ui::new();
    ui.set_board((e.board == fm1_soc::Board::Smk37) as u32);
    let mut out = Vec::new();
    let mut vel = None;
    let start = Instant::now();
    let mut pressed = false;
    while start.elapsed().as_secs_f64() < secs {
        std::thread::sleep(Duration::from_millis(100));
        if !pressed && start.elapsed().as_secs_f64() > secs / 2.0 {
            pressed = true;
            // a note key (FM-1 C4 area) held for the rest of the run
            let (x, y) = if ui.board == 1 { (700.0, 800.0) } else { (380.0, 740.0) };
            ui.down(1, x, y, &mut out, &mut vel);
            for act in out.drain(..) { e.send(act); }
        }
    }
    let rec;
    {
        let o = e.shared.out.lock().unwrap();
        println!("status: {}", o.status);
        println!("halted: {:?}", o.halted);
        println!("lcd rev {}, leds lit {}", o.lcd_rev, o.leds.iter().filter(|&&l| l > 0.0).count());
        ui.lcd.copy_from_slice(&o.lcd);
        ui.leds = o.leds;
        ui.pads = o.pads;
    }
    println!("audio started: {}, ring {}", e.shared.audio.started.load(std::sync::atomic::Ordering::Relaxed), e.shared.audio.ring.len());
    let (w, h) = (ui.width(), ui.height());
    let mut px = vec![0u32; w * h];
    ui.touch_dirty();
    ui.draw(&mut px);
    rec = e.stop();
    println!("save records: {} bytes", rec.len());
    if let Some(path) = a.get(3) {
        let mut f = format!("P6 {w} {h} 255\n").into_bytes();
        for p in px { f.extend_from_slice(&[(p & 255) as u8, (p >> 8 & 255) as u8, (p >> 16 & 255) as u8]); }
        std::fs::write(path, f).unwrap();
    }
}
