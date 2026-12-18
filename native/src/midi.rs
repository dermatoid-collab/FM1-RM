//! A stream of MIDI bytes cut into whole messages (Web MIDI's send() may hold several, and the
//! emulated USB cable takes one at a time). Running status is filled in; stray data is dropped.

/// Data bytes after a channel status (0x80..0xEF) or a system common one.
fn data_len(status: u8) -> usize {
    match status {
        0x80..=0xBF | 0xE0..=0xEF => 2,
        0xC0..=0xDF => 1,
        0xF1 | 0xF3 => 1,
        0xF2 => 2,
        _ => 0,
    }
}

pub fn split(bytes: &[u8]) -> Vec<Vec<u8>> {
    let mut out = Vec::new();
    let mut i = 0;
    let mut running: Option<u8> = None;
    while i < bytes.len() {
        let b = bytes[i];
        if b == 0xF0 {
            // SysEx: up to its F7 (or the end: what came is sent, the device sorts it out)
            let end = bytes[i + 1..].iter().position(|&x| x == 0xF7).map_or(bytes.len(), |p| i + 2 + p);
            out.push(bytes[i..end].to_vec());
            i = end;
            running = None;
        } else if b >= 0xF8 {
            out.push(vec![b]);
            i += 1;
        } else if b >= 0x80 {
            let n = data_len(b);
            let end = (i + 1 + n).min(bytes.len());
            out.push(bytes[i..end].to_vec());
            running = (b < 0xF0).then_some(b);
            i = end;
        } else if let Some(st) = running {
            let n = data_len(st);
            let end = (i + n).min(bytes.len());
            let mut m = vec![st];
            m.extend_from_slice(&bytes[i..end]);
            out.push(m);
            i = end;
        } else {
            i += 1;
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::split;

    #[test]
    fn cuts_messages() {
        let s = [0x90, 60, 100, 62, 90, 0xF0, 1, 2, 0xF7, 0xFE, 0xC0, 5, 0xB0, 7, 100];
        assert_eq!(
            split(&s),
            vec![vec![0x90, 60, 100], vec![0x90, 62, 90], vec![0xF0, 1, 2, 0xF7], vec![0xFE], vec![0xC0, 5], vec![0xB0, 7, 100]]
        );
    }
}
