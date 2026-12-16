//! Optional local DJ transitions. Never tempo-shift the signal. Prefer the
//! original producer's sequence in an album and the curated mix in a DJ set.
use crate::{api::Track, audio_profile::{self, AudioProfile}, crossfade::FadeWindow};
use rodio::{ChannelCount, SampleRate, Source, source::SeekError};
use std::{fs, sync::{Arc, atomic::{AtomicBool, Ordering}}, time::Duration};

pub fn enabled() -> bool {
    fs::read(crate::api::data_dir().join("dj-v1")).is_ok_and(|s| s == b"on")
}

pub fn save(enabled: bool) -> bool {
    let dir = crate::api::data_dir();
    fs::create_dir_all(&dir).and_then(|_| fs::write(dir.join("dj-v1"), if enabled { "on" } else { "off" })).is_ok()
}

fn tempo(estimated: Option<AudioProfile>, fallback: Option<f32>) -> Option<f32> {
    estimated.filter(|p| p.pulse >= 0.15).map(|p| p.tempo)
        .filter(|bpm| (60.0..=210.).contains(bpm))
        .or_else(|| fallback.filter(|bpm| (50.0..=220.).contains(bpm)))
}

fn length(bpm: Option<f32>, next: Option<f32>, profiles: Option<(AudioProfile, AudioProfile)>, limit: f32) -> f32 {
    let mixed = profiles.map_or(0.0, |(a, b)| a.distance(&b));
    let vocals = profiles.is_some_and(|(a,b)| a.vocal.unwrap_or(0.) > 0.64 && b.vocal.unwrap_or(0.) > 0.64);
    let far = mixed > 0.35 || vocals;
    let limit = limit.clamp(0.4, 6.0);
    let Some(bpm) = bpm else {
        return limit.min(if far { 0.75 } else if profiles.is_some() { 2.5 } else { 1.5 });
    };
    let delta = next.map_or(0.12, |n| {
        [0.5, 1.0, 2.0].iter().map(|f| (n * f / bpm - 1.0).abs()).fold(1.0, f32::min)
    });
    let count = if far || delta > 0.18 { 2 } else if delta < 0.055 && mixed < 0.20 { 8 } else { 4 };
    let beat = 60.0 / bpm;
    for beats in [8, 4, 2, 1] {
        let span = beat * beats as f32;
        if beats <= count && span <= limit { return span.max(0.4); }
    }
    limit.min(0.6)
}

// A local beta-binomial estimate of early skips. Three tempo-distance
// groups, each split by vocal overlap. No track IDs or timestamps on disk.
type Votes = [[u8; 2]; 6];
#[derive(Default)]
pub struct Learning {
    votes: Votes,
    trial: Option<(usize, f32, f32)>,
    confirmed: bool,
    sought: bool,
}

fn bucket(bpm: f32, next: Option<f32>, vocals: bool) -> usize {
    let delta = next.map_or(0.12, |n| {
        [0.5, 1.0, 2.0].iter().map(|f| (n * f / bpm - 1.0).abs()).fold(1.0, f32::min)
    });
    (if delta < 0.055 { 0 } else if delta <= 0.18 { 2 } else { 4 }) + usize::from(vocals)
}

fn context(current: &Track, next: &Track) -> (Option<f32>, Option<f32>, Option<(AudioProfile, AudioProfile)>) {
    let a = audio_profile::get(&current.id);
    let b = audio_profile::get(&next.id);
    (tempo(a, current.wave_params.map(|p| p.bpm)), tempo(b, next.wave_params.map(|p| p.bpm)), a.zip(b))
}

fn group(a: Option<f32>, b: Option<f32>, pair: Option<(AudioProfile, AudioProfile)>) -> Option<usize> {
    let vocal = pair.is_some_and(|(x, y)| x.vocal.unwrap_or(0.) > 0.64 && y.vocal.unwrap_or(0.) > 0.64);
    Some(bucket(a?, b, vocal))
}

impl Learning {
    pub fn load() -> Self {
        let path = crate::api::data_dir().join("dj-feedback-v1.json");
        let votes = fs::read(path).ok().and_then(|b| serde_json::from_slice::<Votes>(&b).ok())
            .filter(|v| v.iter().all(|p| u16::from(p[0]) + u16::from(p[1]) <= 32))
            .unwrap_or_default();
        Self { votes, ..Self::default() }
    }

    fn adjust(&self, class: usize, bpm: f32, span: f32) -> f32 {
        let [skips, finishes] = self.votes[class].map(f32::from);
        // Prior Beta(1,3) keeps the original plan until a pattern emerges.
        let posterior = (skips + 1.) / (skips + finishes + 4.);
        if skips < 3. || posterior <= 0.50 { return span; }
        let beat = 60. / bpm;
        let max_cut = if posterior > 0.65 { 2.0_f32 } else { 1.0 };
        let cut = (span * 0.5 / beat + 0.0001).floor().min(max_cut);
        let next = span - cut * beat;
        if next < 0.4 { span } else { next }
    }

    pub fn begin(&mut self, from: Option<&Track>, to: &Track, plan: Option<FadeWindow>) {
        let eligible = !self.sought;
        self.sought = false;
        self.confirmed = false;
        self.trial = from.zip(plan).filter(|(_, fade)| eligible && fade.fade_in.1 > fade.fade_in.0)
            .and_then(|(old, fade)| {
                let (a,b,profiles) = context(old, to);
                Some((group(a,b,profiles)?, fade.fade_in.0, to.duration.as_secs_f32()))
            });
    }

    pub fn confirm(&mut self, overlap: bool) {
        self.confirmed = overlap && self.trial.is_some();
        if !self.confirmed { self.trial = None; }
    }

    pub fn interrupt(&mut self) {
        self.trial = None;
        self.sought = true;
    }

    fn observe(&mut self, position: f32, skipped: bool) -> bool {
        let Some((class, intro, length)) = self.trial else { return false };
        if !self.confirmed || !position.is_finite() || length < 30. { return false; }
        let elapsed = position - intro;
        if skipped {
            if !(0.5..=12.0).contains(&elapsed) { return false; }
        } else if elapsed < (length - intro) * 0.90 {
            return false;
        }
        self.trial = None;
        let row = &mut self.votes[class];
        if row[0] + row[1] >= 32 {
            row[0] /= 2;
            row[1] /= 2;
        }
        row[usize::from(!skipped)] += 1;
        true
    }

    pub fn react(&mut self, position: f32, skipped: bool) {
        if self.observe(position, skipped) {
            if let Ok(bytes) = serde_json::to_vec(&self.votes) {
                let _ = fs::write(crate::api::data_dir().join("dj-feedback-v1.json"), bytes);
            }
        }
    }
}

pub fn plan(current: &Track, next: &Track, base: FadeWindow, album: bool, model: &Learning) -> FadeWindow {
    if album {
        // A zero length fade-in requests a handoff at actual decoded EOF.
        let end = current.duration.as_secs_f32();
        return FadeWindow { out: (end - 0.50, end), fade_in: (0.0, 0.0) };
    }
    let (current_bpm, next_bpm, profiles) = context(current, next);
    let limit = (base.out.1 - base.out.0).min(base.fade_in.1 - base.fade_in.0);
    let base_span = length(current_bpm, next_bpm, profiles, limit);
    let span = match (current_bpm, group(current_bpm, next_bpm, profiles)) {
        (Some(bpm), Some(class)) => model.adjust(class, bpm, base_span),
        _ => base_span,
    };
    FadeWindow {
        out: (base.out.1 - span, base.out.1),
        fade_in: (base.fade_in.0, base.fade_in.0 + span),
    }
}

// Use the previous deck's real end marker, not a timer based on rounded track
// durations. The new deck never consumes a sample before the handoff. No waits
// or locks in the audio callback. Seek, failed decoder or dropping the old
// deck all release the gate. A bound protects against bad duration metadata.
#[derive(Clone, Default)]
pub struct End(Arc<AtomicBool>);
pub struct Joined<S: Source> {
    source: S,
    previous: Option<End>,
    end: End,
    remaining: u32,
    silent: u16,
}

impl<S: Source> Joined<S> {
    pub fn new(source: S, previous: Option<End>, end: End) -> Self {
        let remaining = source.sample_rate().get().saturating_mul(4);
        Self { source, previous, end, remaining, silent: 0 }
    }
}
impl<S: Source> Drop for Joined<S> {
    fn drop(&mut self) { self.end.0.store(true, Ordering::Release); }
}
impl<S: Source> Iterator for Joined<S> {
    type Item = rodio::Sample;
    fn next(&mut self) -> Option<Self::Item> {
        if let Some(p) = &self.previous {
            if self.silent > 0 {
                self.silent -= 1;
                return Some(0.);
            }
            if self.remaining > 0 && !p.0.load(Ordering::Acquire) {
                self.remaining -= 1;
                self.silent = self.channels().get() - 1;
                return Some(0.);
            }
            self.previous = None;
        }
        let sample = self.source.next();
        if sample.is_none() { self.end.0.store(true, Ordering::Release); }
        sample
    }
}
impl<S: Source> Source for Joined<S> {
    fn current_span_len(&self) -> Option<usize> {
        if self.previous.is_some() { None } else { self.source.current_span_len() }
    }
    fn channels(&self) -> ChannelCount { self.source.channels() }
    fn sample_rate(&self) -> SampleRate { self.source.sample_rate() }
    fn total_duration(&self) -> Option<Duration> { self.source.total_duration() }
    fn try_seek(&mut self, pos: Duration) -> Result<(), SeekError> {
        self.source.try_seek(pos)?;
        self.previous = None;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn skips_reduce_only_similar_transitions_in_whole_beats_and_finishes_restore_them() {
        let mut model = Learning::default();
        let class = bucket(120., Some(60.), false);
        let other = bucket(120., Some(60.), true);
        for i in 0..6 {
            model.trial = Some((class, 0.5, 120.));
            model.confirm(true);
            assert!(model.observe(4., true));
            assert!(!model.observe(4., true));
            if i < 2 { assert_eq!(model.adjust(class, 120., 4.), 4.); }
            if i == 2 { assert_eq!(model.adjust(class, 120., 4.), 3.5); }
        }
        assert_eq!(model.adjust(class, 120., 4.), 3.);
        assert_eq!(model.adjust(class, 120., 1.), 0.5);
        assert_eq!(model.adjust(other, 120., 4.), 4.);
        for _ in 0..5 {
            model.trial = Some((class, 0.5, 120.));
            model.confirm(true);
            assert!(!model.observe(20., false));
            assert!(model.observe(111., false));
        }
        assert_eq!(model.adjust(class, 120., 4.), 4.);
    }

    #[test]
    fn manual_start_seek_failed_overlap_and_late_skips_are_neutral() {
        let mut model = Learning::default();
        model.confirm(true);
        assert!(!model.observe(4., true));
        model.trial = Some((1, 0., 60.));
        model.confirm(false);
        assert!(!model.observe(4., true));
        model.trial = Some((1, 0., 60.));
        model.confirm(true);
        assert!(!model.observe(14., true));
        model.interrupt();
        assert!(!model.observe(60., false));
        assert_eq!(model.votes, Votes::default());
    }
    #[test]
    fn compatible_half_tempo_keeps_bars_but_overlapping_vocals_shorten_them() {
        let a = AudioProfile { energy: 0.5, bass: 0.7, brightness: 0.3, tempo: 120., pulse: 0.4, mood: audio_profile::Mood::Active, vocal: Some(0.8), timbre: None };
        assert_eq!(length(Some(120.), Some(60.), None, 4.), 4.);
        assert_eq!(length(Some(120.), Some(60.), Some((a,a)), 4.), 1.);
        assert_eq!(length(Some(120.), Some(78.), None, 4.), 1.);
        assert_eq!(length(Some(120.), Some(120.), None, 1.2), 1.);
        assert_eq!(tempo(Some(a), None), Some(120.));
        assert_eq!(tempo(Some(AudioProfile {pulse: 0.01, ..a}), Some(130.)), Some(130.));
        assert_eq!(tempo(None, Some(f32::NAN)), None);
    }
    #[test]
    fn handoff_starts_on_a_full_stereo_frame_and_does_not_consume_first_note() {
        let source = || rodio::buffer::SamplesBuffer::new(ChannelCount::new(2).unwrap(), SampleRate::new(44100).unwrap(), vec![0.4, 0.5]);
        let end = End::default();
        let mut old = Joined::new(source(), None, end.clone());
        let mut next = Joined::new(source(), Some(end), End::default());
        assert_eq!(next.next(), Some(0.));
        assert_eq!(old.by_ref().collect::<Vec<_>>(), vec![0.4,0.5]);
        assert_eq!(next.next(), Some(0.));
        assert_eq!(next.collect::<Vec<_>>(), vec![0.4,0.5]);
    }
}
