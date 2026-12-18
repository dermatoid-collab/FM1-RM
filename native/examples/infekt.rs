//! InfeKt: put the factory banks and waves of an unpacked installer folder in, then boot
use fm1droid::emu::BootOptions;
use fm1droid::infekt::{install, Job};
fn main() {
    let a: Vec<String> = std::env::args().collect();
    let pkg = std::fs::read(&a[1]).unwrap();
    let dir = std::path::Path::new(&a[2]);
    let mut jobs = vec![];
    for f in ["factory_InfeKt_A_001-128.syx", "factory_InfeKt_B_001-128.syx"] {
        jobs.push(Job::Bank { bank: None, slot: 0, file: std::fs::read(dir.join("banks").join(f)).unwrap() });
    }
    for w in std::fs::read_dir(&a[3]).unwrap() {
        let p = w.unwrap().path();
        let n = p.file_stem().unwrap().to_string_lossy().to_string();
        let (slot, name) = n.split_once('_').unwrap();
        jobs.push(Job::Wave { slot: slot.parse().unwrap(), name: name.into(), wav: std::fs::read(&p).unwrap() });
    }
    let t = std::time::Instant::now();
    let o = install(&pkg, None, &BootOptions { mhz: 240, flash_part: 0, jit: true, usb: false }, &jobs).unwrap();
    println!("{} in {:?}; save {} bytes", o.report, t.elapsed(), o.records.len());
    std::fs::write(&a[4], &o.records).unwrap();
}
