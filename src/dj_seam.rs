//! A few album masters include the very same audio on both sides of
//! a cut. Match decoded samples, not a title, BPM or similar drum beat.
//! Run once on a worker against two local files. Retain no PCM.
use rodio::Source;
use std::hash::{DefaultHasher, Hasher};
use std::time::Duration;

const MAX_SECONDS: usize = 6;

pub fn full_tail(duration: Option<Duration>, position: Duration) -> bool {
    duration.is_some_and(|end| end.saturating_sub(position).as_secs() >= MAX_SECONDS as u64 + 2)
}

#[derive(Clone, Copy, Debug)]
pub struct Repeat {
    frames: usize,
    channels: usize,
    rate: usize,
    fingerprint: u64,
}

fn fingerprint(samples: impl Iterator<Item = f32>) -> u64 {
    let mut hash = DefaultHasher::new();
    for sample in samples { hash.write_u32(sample.to_bits()); }
    hash.finish()
}

// Longest suffix of the first file equal to a prefix of the second.
// Linear time even for silence or repeated beats. Compare every channel.
fn match_frames(tail: &[f32], head: &[f32], channels: usize, rate: usize) -> Option<Repeat> {
    let count = head.len() / channels;
    if count == 0 || tail.len() % channels != 0 || head.len() % channels != 0 { return None; }
    let mut prefix = vec![0u32; count];
    let advance = |mut at: usize, frame: &[f32], prefix: &[u32]| {
        while at != 0 && (at == count || &head[at * channels..(at+1) * channels] != frame) {
            at = prefix[at - 1] as usize;
        }
        at + usize::from(&head[at * channels..(at+1) * channels] == frame)
    };
    for (i, frame) in head.chunks_exact(channels).enumerate().skip(1) {
        prefix[i] = advance(prefix[i-1] as usize, frame, &prefix) as u32;
    }
    let frames = tail.chunks_exact(channels).fold(0, |at, frame| advance(at, frame, &prefix));
    // At the analysis limit we cannot prove the true start of a repeat.
    // A second long match means a periodic loop, so keep the original cut.
    if frames < 3 * rate / 2 || frames >= count || prefix[frames-1] as usize > rate / 4 {
        return None;
    }
    let samples = &head[..frames * channels];
    let mut quietest = f32::MAX;
    let mut loudest: f32 = 0.;
    let mut active = 0;
    let chunk = rate * channels / 20;
    for block in samples.chunks_exact(chunk) {
        let energy = block.iter().map(|x| x*x).sum::<f32>() / chunk as f32;
        if !energy.is_finite() { return None; }
        quietest = quietest.min(energy);
        loudest = loudest.max(energy);
        active += usize::from(energy > 0.000025);
    }
    if active * 4 < samples.len() / chunk * 3 || loudest < quietest * 1.5 { return None; }
    Some(Repeat { frames, channels, rate, fingerprint: fingerprint(samples.iter().copied()) })
}

pub fn detect(old: &mut dyn Source, new: &mut dyn Source) -> Option<Repeat> {
    let rate = old.sample_rate().get() as usize;
    let channels = old.channels().get() as usize;
    if !(8000..=96000).contains(&rate) || channels > 2
        || old.sample_rate() != new.sample_rate() || old.channels() != new.channels() { return None; }
    let end = old.total_duration()?;
    let shorter = end.min(new.total_duration()?);
    // Never consume an interlude or a large part of a short recording.
    let limit = MAX_SECONDS.min(shorter.as_secs() as usize / 5);
    if limit < 2 { return None; }
    let samples = rate * channels;
    old.try_seek(end.checked_sub(Duration::from_millis(limit as u64 * 1000 + 200))?).ok()?;
    let bound = (limit + 1) * samples;
    let tail: Vec<_> = old.take(bound).collect();
    if tail.len() == bound || tail.len() < limit * samples { return None; }
    let head: Vec<_> = new.take(limit * samples).collect();
    if head.len() != limit * samples { return None; }
    match_frames(&tail, &head, channels, rate)
}

impl Repeat {
    pub fn seconds(self) -> f32 { self.frames as f32 / self.rate as f32 }

    // Seek positions in compressed files need not be sample-accurate.
    // Consume on the decoder startup worker and verify the actual input.
    // On mismatch the caller must reopen from zero, preserving all notes.
    pub fn consume(self, input: &mut dyn Source) -> Option<f32> {
        if input.channels().get() as usize != self.channels || input.sample_rate().get() as usize != self.rate {
            return None;
        }
        let hash = fingerprint(input.take(self.frames * self.channels));
        (hash == self.fingerprint).then_some(self.frames as f32 / self.rate as f32)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rodio::{ChannelCount, SampleRate, buffer::SamplesBuffer};

    fn stereo(rate: u32, samples: Vec<f32>) -> SamplesBuffer {
        SamplesBuffer::new(ChannelCount::new(2).unwrap(), SampleRate::new(rate).unwrap(), samples)
    }

    fn programme(rate: usize) -> Vec<f32> {
        let mut state = 17u32;
        (0..rate * 2 * 40).map(|i| {
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            let level = if (i / (rate / 2)) % 2 == 0 { 0.6 } else { 0.1 };
            (state as i32 as f32 / i32::MAX as f32) * level
        }).collect()
    }

    #[test]
    fn seeking_near_the_end_preserves_the_next_intro() {
        let duration = Some(Duration::from_secs(180));
        assert!(full_tail(duration, Duration::from_secs(140)));
        assert!(!full_tail(duration, Duration::from_secs(177)));
        assert!(!full_tail(None, Duration::from_secs(140)));
    }

    #[test]
    fn exact_repeat_preserves_every_original_stereo_frame_including_the_first_new_one() {
        let rate = 8000;
        let all = programme(rate);
        let cut = 2 * 20 * rate;
        let frames = 2 * rate + 197; // not rounded to a packet, beat or millisecond
        let mut left = stereo(rate as u32, all[..cut].to_vec());
        let mut right = stereo(rate as u32, all[cut - frames * 2..].to_vec());
        let found = detect(&mut left, &mut right).unwrap();
        assert_eq!(found.frames, frames);
        let mut live = stereo(rate as u32, all[cut - frames * 2..].to_vec());
        assert_eq!(found.consume(&mut live), Some(frames as f32 / rate as f32));
        assert_eq!(live.collect::<Vec<_>>(), all[cut..]);
        let mut edited = all[cut - frames * 2..].to_vec();
        edited[533] *= -1.;
        assert_eq!(found.consume(&mut stereo(rate as u32, edited)), None);
    }

    #[test]
    fn a_changed_right_channel_or_natural_seam_must_never_cut_a_note() {
        let rate = 8000;
        let all = programme(rate);
        let cut = 2 * 20 * rate;
        let mut left = stereo(rate as u32, all[..cut].to_vec());
        let mut right = stereo(rate as u32, all[cut..].to_vec());
        assert!(detect(&mut left, &mut right).is_none());
        let mut changed = all[cut - 4 * rate..].to_vec();
        changed[19] += 0.02;
        let mut edited = stereo(rate as u32, changed);
        assert!(detect(&mut left, &mut edited).is_none());
        let mut wrong_rate = stereo(44100, all[cut..].to_vec());
        assert!(detect(&mut left, &mut wrong_rate).is_none());
    }

    #[test]
    fn ignores_loops_padding_short_and_ambiguous_matches() {
        let rate = 8000;
        let all = programme(rate);
        let step = rate / 4;
        let flat = vec![0.; rate * 6];
        let looped = all[..step].repeat(24);
        for sample in [flat, looped] {
            assert!(match_frames(&sample[..rate * 4], &sample, 2, rate).is_none());
        }
        assert!(match_frames(&all[..rate * 2], &all, 2, rate).is_none());
        assert!(match_frames(&all, &all, 2, rate).is_none());
        assert!(match_frames(&all[..rate * 6 + 1], &all, 2, rate).is_none());
    }
}
