//! Capture-timed media primitives, ported from `media/timestamp_packets.py`,
//! `media/capture_clock.py`, `media/audio_timeline.py` and
//! `media/audio_buffer.py`. Pure code: no I/O, no clocks.
//!
//! Timestamps are microseconds from the client's capture origin. Python uses
//! arbitrary-precision integers; the arithmetic here is done in `u128`, which
//! cannot overflow for a `u64` timestamp.

pub const SAMPLE_RATE: u64 = 24000;
pub const MAX_PCM_CHUNK: usize = 48000;
pub const MAX_VIDEO_PAYLOAD: usize = 2 * 1024 * 1024 - 12;
pub const MAX_GAP_US: u64 = 2_000_000;
pub const AUDIO_BUFFER_BYTES: usize = 480_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Tag {
    Video,
    Audio,
}

/// `parse_packet`: `VID2`/`PCM2` + u64 big-endian capture microseconds + payload.
pub fn parse_packet(packet: &[u8]) -> Result<(Tag, u64, &[u8]), &'static str> {
    if packet.len() < 13 {
        return Err("Truncated packet");
    }
    let timestamp = u64::from_be_bytes(packet[4..12].try_into().expect("8 bytes"));
    let payload = &packet[12..];
    match &packet[..4] {
        b"VID2" => {
            if payload.len() > MAX_VIDEO_PAYLOAD || !payload.starts_with(b"\xff\xd8") {
                return Err("Invalid video packet");
            }
            Ok((Tag::Video, timestamp, payload))
        }
        b"PCM2" => {
            if payload.len() > MAX_PCM_CHUNK || !payload.len().is_multiple_of(2) {
                return Err("Invalid audio packet");
            }
            Ok((Tag::Audio, timestamp, payload))
        }
        _ => Err("Unknown media packet"),
    }
}

/// `CaptureClock`: maps capture timestamps onto a constant-rate slot timeline
/// without compressing gaps; gaps over 2 s and backwards steps are refused.
#[derive(Debug)]
pub struct CaptureClock {
    fps: u32,
    last_us: Option<u64>,
    last_slot: i128,
}

impl CaptureClock {
    pub fn new(fps: u32) -> Self {
        assert!((1..=30).contains(&fps), "fps validated by the caller");
        Self {
            fps,
            last_us: None,
            last_slot: -1,
        }
    }

    /// Number of output slots this timestamp completes (0 = drop the frame).
    pub fn advance(&mut self, timestamp_us: u64) -> Result<u64, &'static str> {
        match self.last_us {
            None if timestamp_us > MAX_GAP_US => return Err("Initial capture gap too large"),
            Some(last) if timestamp_us < last || timestamp_us - last > MAX_GAP_US => {
                return Err("Capture discontinuity")
            }
            _ => {}
        }
        let slot = (u128::from(timestamp_us) * u128::from(self.fps) / 1_000_000) as i128;
        let count = slot - self.last_slot;
        self.last_us = Some(timestamp_us);
        self.last_slot = slot;
        Ok(count as u64)
    }
}

/// `audio_sample_offset`: absolute 24 kHz sample index of a timestamp.
pub fn audio_sample_offset(timestamp_us: u64) -> u128 {
    u128::from(timestamp_us) * u128::from(SAMPLE_RATE) / 1_000_000
}

/// `VideoPacer`: repeats the previous frame to fill skipped slots.
#[derive(Debug)]
pub struct VideoPacer<T: Clone> {
    clock: CaptureClock,
    previous: Option<T>,
}

impl<T: Clone> VideoPacer<T> {
    pub fn new(fps: u32) -> Self {
        Self {
            clock: CaptureClock::new(fps),
            previous: None,
        }
    }

    pub fn frames(&mut self, timestamp_us: u64, frame: T) -> Result<Vec<T>, &'static str> {
        let count = self.clock.advance(timestamp_us)?;
        if count == 0 {
            // Python returns early: the dropped frame does not become `previous`.
            return Ok(Vec::new());
        }
        let filler = self.previous.clone().unwrap_or_else(|| frame.clone());
        let mut out = vec![filler; (count - 1) as usize];
        out.push(frame.clone());
        self.previous = Some(frame);
        Ok(out)
    }
}

/// One piece of a split PCM chunk: (segment index, sample offset in segment, bytes).
pub type Piece = (u128, u128, Vec<u8>);

/// `split_pcm`: splits a 24 kHz mono s16le chunk at segment boundaries.
pub fn split_pcm(
    timestamp_us: u64,
    pcm: &[u8],
    segment_seconds: u32,
) -> Result<Vec<Piece>, &'static str> {
    if !(1..=600).contains(&segment_seconds) {
        return Err("Invalid segment duration");
    }
    if pcm.is_empty() || !pcm.len().is_multiple_of(2) || pcm.len() > MAX_PCM_CHUNK {
        return Err("Invalid PCM chunk");
    }
    let mut position = audio_sample_offset(timestamp_us);
    let segment_samples = u128::from(segment_seconds) * u128::from(SAMPLE_RATE);
    let mut cursor = 0usize;
    let mut parts = Vec::new();
    while cursor < pcm.len() {
        let (index, offset) = (position / segment_samples, position % segment_samples);
        let count = (segment_samples - offset).min(((pcm.len() - cursor) / 2) as u128) as usize;
        parts.push((index, offset, pcm[cursor..cursor + count * 2].to_vec()));
        position += count as u128;
        cursor += count * 2;
    }
    Ok(parts)
}

/// `AudioBuffer`: bounded staging of timestamped audio until the video
/// timeline reaches it.
#[derive(Debug)]
pub struct AudioBuffer {
    segment_seconds: u32,
    max_bytes: usize,
    pending: Vec<Piece>,
    pub size: usize,
    pub late_samples: u128,
}

impl AudioBuffer {
    pub fn new(segment_seconds: u32) -> Self {
        Self::with_limit(segment_seconds, AUDIO_BUFFER_BYTES)
    }

    pub fn with_limit(segment_seconds: u32, max_bytes: usize) -> Self {
        Self {
            segment_seconds,
            max_bytes,
            pending: Vec::new(),
            size: 0,
            late_samples: 0,
        }
    }

    pub fn push(
        &mut self,
        timestamp_us: u64,
        pcm: &[u8],
        current_segment: usize,
    ) -> Result<(), &'static str> {
        let current = current_segment as u128;
        let parts = split_pcm(timestamp_us, pcm, self.segment_seconds)?;
        let mut accepted = Vec::new();
        let mut late = 0u128;
        for (index, offset, data) in parts {
            if index < current {
                late += (data.len() / 2) as u128;
            } else if index > current + 1 {
                // Python raises here, after counting earlier late pieces.
                self.late_samples += late;
                return Err("Audio too far ahead");
            } else {
                accepted.push((index, offset, data));
            }
        }
        self.late_samples += late;
        let added: usize = accepted.iter().map(|p| p.2.len()).sum();
        if self.size + added > self.max_bytes {
            return Err("Audio buffer full");
        }
        self.pending.extend(accepted);
        self.size += added;
        Ok(())
    }

    /// Returns `(offset, pcm)` pieces of segment `index` before `through_samples`,
    /// sorted by offset (stable, as Python's `sorted`).
    pub fn drain(&mut self, index: usize, through_samples: u128) -> Vec<(u128, Vec<u8>)> {
        let index = index as u128;
        let mut ready = Vec::new();
        let mut remaining = Vec::new();
        for (segment, offset, data) in std::mem::take(&mut self.pending) {
            if segment < index {
                self.late_samples += (data.len() / 2) as u128;
            } else if segment == index && offset < through_samples {
                let count = ((data.len() / 2) as u128).min(through_samples - offset) as usize;
                if count * 2 < data.len() {
                    remaining.push((segment, offset + count as u128, data[count * 2..].to_vec()));
                }
                let mut data = data;
                data.truncate(count * 2);
                ready.push((offset, data));
            } else {
                remaining.push((segment, offset, data));
            }
        }
        self.size = remaining.iter().map(|p| p.2.len()).sum();
        self.pending = remaining;
        ready.sort_by_key(|p| p.0);
        ready
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet(tag: &[u8; 4], ts: u64, payload: &[u8]) -> Vec<u8> {
        let mut p = tag.to_vec();
        p.extend_from_slice(&ts.to_be_bytes());
        p.extend_from_slice(payload);
        p
    }

    #[test]
    fn packets_match_python() {
        let p = packet(b"PCM2", 12345, &[0; 20]);
        assert_eq!(parse_packet(&p), Ok((Tag::Audio, 12345, &[0u8; 20][..])));
        let mut odd = p.clone();
        odd.push(b'x');
        let mut bad = p.clone();
        bad[..4].copy_from_slice(b"BAD!");
        for invalid in [&b""[..], &odd, &bad, &p[..12]] {
            assert!(parse_packet(invalid).is_err());
        }
        assert!(parse_packet(&packet(b"VID2", 0, b"\xff\xd8\xff")).is_ok());
        assert!(parse_packet(&packet(b"VID2", 0, b"\xff\xd9")).is_err());
        let big = [&b"\xff\xd8"[..], &vec![0; MAX_VIDEO_PAYLOAD - 1]].concat();
        assert!(parse_packet(&packet(b"VID2", 0, &big)).is_err());
        assert!(parse_packet(&packet(b"VID2", 0, &big[..MAX_VIDEO_PAYLOAD])).is_ok());
        assert!(parse_packet(&packet(b"PCM2", 0, &[0; 48000])).is_ok());
        assert!(parse_packet(&packet(b"PCM2", 0, &[0; 48002])).is_err());
        assert_eq!(
            parse_packet(&packet(b"PCM2", u64::MAX, &[0, 0])).unwrap().1,
            u64::MAX
        );
    }

    #[test]
    fn clock_pacing_and_discontinuity() {
        let mut c = CaptureClock::new(10);
        assert_eq!(c.advance(0), Ok(1));
        assert_eq!(c.advance(50000), Ok(0));
        assert_eq!(c.advance(300000), Ok(3));
        assert_eq!(audio_sample_offset(300000), 7200);
        let mut c = CaptureClock::new(10);
        c.advance(100000).unwrap();
        assert!(c.advance(99999).is_err());
        assert!(c.advance(3000000).is_err());
        assert!(CaptureClock::new(10).advance(2_000_001).is_err());
        assert_eq!(CaptureClock::new(10).advance(2_000_000), Ok(21));
        // No overflow at the top of the range.
        assert_eq!(
            audio_sample_offset(u64::MAX),
            u128::from(u64::MAX) * 24000 / 1_000_000
        );
    }

    #[test]
    fn pacer_matches_python() {
        let mut p = VideoPacer::new(10);
        assert_eq!(p.frames(0, "a"), Ok(vec!["a"]));
        assert_eq!(p.frames(50000, "b"), Ok(vec![]));
        assert_eq!(p.frames(300000, "c"), Ok(vec!["a", "a", "c"]));
        assert_eq!(p.frames(400000, "d"), Ok(vec!["d"]));
        assert!(p.frames(0, "e").is_err());
    }

    #[test]
    fn split_matches_python() {
        let pcm: Vec<u8> = (0..20).collect();
        let parts = split_pcm(999750, &pcm, 1).unwrap();
        assert_eq!(
            parts,
            vec![(0, 23994, pcm[..12].to_vec()), (1, 0, pcm[12..].to_vec())]
        );
        assert_eq!(
            split_pcm(1000000, b"ab", 1).unwrap(),
            vec![(1, 0, b"ab".to_vec())]
        );
        for pcm in [&b""[..], b"x", &[0; 48002]] {
            assert!(split_pcm(0, pcm, 1).is_err());
        }
        assert!(split_pcm(0, b"ab", 0).is_err());
        assert!(split_pcm(0, b"ab", 601).is_err());
    }

    #[test]
    fn buffer_matches_python() {
        let data: Vec<u8> = (0..20).collect();
        let mut b = AudioBuffer::new(1);
        b.push(999750, &data, 0).unwrap();
        assert_eq!(b.drain(0, 24000), vec![(23994, data[..12].to_vec())]);
        assert_eq!(b.drain(1, 24000), vec![(0, data[12..].to_vec())]);
        assert_eq!(b.size, 0);

        let mut b = AudioBuffer::with_limit(1, 4);
        assert_eq!(b.push(0, b"abcdef", 0), Err("Audio buffer full"));
        assert_eq!(b.push(3000000, b"ab", 0), Err("Audio too far ahead"));
        b.push(0, b"ab", 1).unwrap();
        assert_eq!(b.late_samples, 1);

        let mut b = AudioBuffer::new(1);
        b.push(0, b"abcdefgh", 0).unwrap();
        assert_eq!(b.drain(0, 2), vec![(0, b"abcd".to_vec())]);
        assert_eq!(b.size, 4);
        assert_eq!(b.drain(0, 4), vec![(2, b"efgh".to_vec())]);

        // Pieces of an earlier segment are dropped and counted as late.
        let mut b = AudioBuffer::new(1);
        b.push(0, b"abcd", 0).unwrap();
        assert!(b.drain(1, 10).is_empty());
        assert_eq!((b.late_samples, b.size), (2, 0));

        // Drain output is sorted by offset.
        let mut b = AudioBuffer::new(1);
        b.push(1000, b"cd", 0).unwrap();
        b.push(0, b"ab", 0).unwrap();
        assert_eq!(
            b.drain(0, 100),
            vec![(0, b"ab".to_vec()), (24, b"cd".to_vec())]
        );
    }
}
