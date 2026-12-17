//! A single-producer, single-consumer ring of stereo frames (L and R i16 packed in a u32):
//! the emulator thread writes, the audio callback reads, neither ever blocks or allocates.

use std::sync::atomic::{AtomicU32, AtomicUsize, Ordering};

pub struct Ring {
    buf: Box<[AtomicU32]>,
    mask: usize,
    /// next slot to write (producer only)
    head: AtomicUsize,
    /// next slot to read (consumer only)
    tail: AtomicUsize,
}

impl Ring {
    /// A ring of `cap` frames (rounded up to a power of two).
    pub fn new(cap: usize) -> Ring {
        let cap = cap.next_power_of_two();
        Ring {
            buf: (0..cap).map(|_| AtomicU32::new(0)).collect(),
            mask: cap - 1,
            head: AtomicUsize::new(0),
            tail: AtomicUsize::new(0),
        }
    }

    pub fn capacity(&self) -> usize {
        self.mask + 1
    }

    /// Frames waiting to be read.
    pub fn len(&self) -> usize {
        self.head.load(Ordering::Acquire).wrapping_sub(self.tail.load(Ordering::Acquire))
    }

    /// Producer: append a frame; false when the ring is full (the frame is dropped).
    pub fn push(&self, l: i16, r: i16) -> bool {
        let head = self.head.load(Ordering::Relaxed);
        if head.wrapping_sub(self.tail.load(Ordering::Acquire)) > self.mask {
            return false;
        }
        self.buf[head & self.mask].store((l as u16 as u32) | ((r as u16 as u32) << 16), Ordering::Relaxed);
        self.head.store(head.wrapping_add(1), Ordering::Release);
        true
    }

    /// Consumer: the oldest frame, if any.
    pub fn pop(&self) -> Option<(i16, i16)> {
        let tail = self.tail.load(Ordering::Relaxed);
        if tail == self.head.load(Ordering::Acquire) {
            return None;
        }
        let v = self.buf[tail & self.mask].load(Ordering::Relaxed);
        self.tail.store(tail.wrapping_add(1), Ordering::Release);
        Some((v as u16 as i16, (v >> 16) as u16 as i16))
    }

    /// Consumer: drop everything queued.
    pub fn clear(&self) {
        self.tail.store(self.head.load(Ordering::Acquire), Ordering::Release);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fifo_and_full() {
        let r = Ring::new(4);
        assert_eq!(r.pop(), None);
        for i in 0..4 {
            assert!(r.push(i, -i));
        }
        assert!(!r.push(9, 9));
        assert_eq!(r.len(), 4);
        assert_eq!(r.pop(), Some((0, 0)));
        assert_eq!(r.pop(), Some((1, -1)));
        assert!(r.push(-32768, 32767));
        assert_eq!(r.pop(), Some((2, -2)));
        assert_eq!(r.pop(), Some((3, -3)));
        assert_eq!(r.pop(), Some((-32768, 32767)));
        assert_eq!(r.len(), 0);
    }
}
