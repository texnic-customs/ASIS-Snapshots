//! Optional local DJ transitions. Never tempo-shift the signal. Prefer the
//! original producer's sequence in an album and the curated mix in a DJ set.
use crate::{api::Track, audio_profile::{self, AudioProfile}, crossfade::FadeWindow};
use rodio::{ChannelCount, SampleRate, Source, source::SeekError};
use std::{collections::HashMap, fs, sync::{Arc, LazyLock, Mutex, atomic::{AtomicBool, Ordering}}, time::Duration};

const OVERLAP: f32 = 15.0;
const WINDOW: f32 = 20.0;

#[derive(Clone, Copy)]
struct Edge {
    profile: Option<AudioProfile>,
    padding: f32,
}

#[derive(Default, Clone, Copy)]
struct Edges {
    head: Option<Edge>,
    tail: Option<Edge>,
}

// Local, bounded session cache. No PCM or raw file paths are retained.
static EDGES: LazyLock<Mutex<HashMap<String, Edges>>> = LazyLock::new(Default::default);

fn edges(id: &str) -> Edges {
    EDGES.lock().unwrap().get(id).copied().unwrap_or_default()
}

pub fn has_head(id: &str) -> bool { edges(id).head.is_some() }
pub fn has_tail(id: &str) -> bool { edges(id).tail.is_some() }

// Each independent decoder reads a bounded PCM window. Silence is measured
// on all channels so even a side-only signal cannot be mistaken for padding.
fn scan(source: &mut dyn Source, tail: bool) -> Option<Edge> {
    let rate = source.sample_rate().get();
    let channels = source.channels().get();
    let per_sec = rate as usize * channels as usize;
    let mut analyzer = audio_profile::StreamingAnalyzer::new(channels, rate);
    let mut first = usize::MAX;
    let mut last = 0;
    let mut n = 0;
    let mut active = 0;
    let block = (per_sec / 20).max(1);
    let mut power = 0.0;
    let limit = per_sec * (WINDOW as usize + usize::from(tail));
    while n < limit {
        let Some(sample) = source.next() else { break };
        if !sample.is_finite() { return None }
        analyzer.push_sample(sample);
        power += sample * sample;
        n += 1;
        if n % block == 0 {
            if power > block as f32 * 0.000004 {
                first = first.min(n - block);
                last = n;
                active += 1;
            }
            power = 0.;
        }
    }
    if n < per_sec * 8 || (tail && n == limit) { return None }
    let padding = if active == 0 { n as f32 / per_sec as f32 - 0.1 } else {
        let quiet = if tail { n - last } else { first };
        (quiet as f32 / per_sec as f32 - 0.1).max(0.)
    };
    Some(Edge { profile: analyzer.finalize(), padding })
}

pub fn analyze(id: &str, source: &mut dyn Source, duration: Duration, tail: bool) {
    if id.is_empty() || duration.as_secs() < 30 { return }
    if tail {
        let end = source.total_duration().unwrap_or(duration);
        if end.abs_diff(duration) > Duration::from_secs(2) { return }
        if source.try_seek(end.saturating_sub(Duration::from_secs_f32(WINDOW))).is_err() { return }
    }
    let Some(edge) = scan(source, tail) else { return };
    let mut cache = EDGES.lock().unwrap();
    if cache.len() >= 512 && !cache.contains_key(id) {
        if let Some(key) = cache.keys().next().cloned() { cache.remove(&key); }
    }
    let entry = cache.entry(id.to_owned()).or_default();
    if tail { entry.tail = Some(edge) } else { entry.head = Some(edge) }
}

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
    let limit = limit.clamp(0.4, OVERLAP);
    let Some(bpm) = bpm else {
        return limit.min(if far { 6.0 } else { OVERLAP });
    };
    let delta = next.map_or(0.12, |n| {
        [0.5, 1.0, 2.0].iter().map(|f| (n * f / bpm - 1.0).abs()).fold(1.0, f32::min)
    });
    let beat = 60.0 / bpm;
    let cap = if far || delta > 0.18 { (limit * 0.75).min(7.5) } else { limit };
    let beats = (cap / beat).floor() as u32;
    let beats = if beats >= 4 { beats & !1 } else { beats };
    if beats == 0 { cap } else { beats as f32 * beat }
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
    let a = edges(&current.id).tail.and_then(|e| e.profile).or_else(|| audio_profile::get(&current.id));
    let b = edges(&next.id).head.and_then(|e| e.profile).or_else(|| audio_profile::get(&next.id));
    (tempo(a, current.wave_params.map(|p| p.bpm)), tempo(b, next.wave_params.map(|p| p.bpm)), a.zip(b))
}

fn group(a: Option<f32>, b: Option<f32>, pair: Option<(AudioProfile, AudioProfile)>) -> Option<usize> {
    let vocal = pair.is_some_and(|(x, y)| x.vocal.unwrap_or(0.) > 0.64 && y.vocal.unwrap_or(0.) > 0.64);
    Some(bucket(a?, b, vocal))
}

// Keep preference ordering as the main signal. Only neighbouring suggestions
// in a new personal batch may trade places, once, for a substantially better join.
fn mismatch(prev: &Track, candidate: &Track) -> Option<f32> {
    if candidate.remember || candidate.smart_preview || candidate.ugc || candidate.unavailable
        || candidate.duration.as_secs() < 30 || prev.duration.as_secs() < 30 { return None }
    let (a, b, pair) = context(prev, candidate);
    let rhythm = a.zip(b).map(|(x, y)| {
        let diff = [0.5, 1., 2.].into_iter().map(|factor| (y * factor / x - 1.).abs()).fold(1., f32::min);
        (diff * 4.).min(1.)
    });
    let colour = pair.map(|(x, y)| {
        let vocals = x.vocal.unwrap_or_default().min(y.vocal.unwrap_or_default());
        (x.distance(&y) + (vocals - 0.60).max(0.)).min(1.)
    }).or_else(|| prev.wave_params.zip(candidate.wave_params).map(|(x,y)| (x.energy - y.energy).abs().min(1.)));
    match (rhythm, colour) {
        (Some(t), Some(c)) => Some(0.55 * t + 0.45 * c),
        (t, c) => t.or(c),
    }
}

pub fn rank(batch: &mut [Track], previous: Option<&Track>) {
    let mut at = usize::from(previous.is_none());
    while at + 1 < batch.len() {
        let Some(prev) = at.checked_sub(1).map(|i| &batch[i]).or(previous) else { break };
        let second = &batch[at + 1];
        let repeat = !prev.artists.is_empty() && prev.artists == second.artists;
        if !repeat && mismatch(prev, &batch[at]).zip(mismatch(prev, second)).is_some_and(|(x, y)| x > y + 0.24) {
            batch.swap(at, at + 1);
            at += 2;
        } else {
            at += 1;
        }
    }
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
    // Provider fades are often 0.4 s safety ramps. Use their end/start
    // anchors but reserve a musical overlap independently of those ramps.
    let tail = edges(&current.id).tail;
    let head = edges(&next.id).head;
    let end = tail.map_or(base.out.1, |e| current.duration.as_secs_f32() - e.padding);
    let start = head.map_or(base.fade_in.0, |e| e.padding);
    // Unknown or silent stretches must not turn into a long fade to silence.
    // Skip only measured padding and keep the mix inside the analysed music.
    let usable = |edge: Option<Edge>| edge.map_or(OVERLAP, |e| WINDOW - e.padding);
    let limit = (end * 0.22).min((next.duration.as_secs_f32() - start) * 0.22)
        .min(usable(tail)).min(usable(head)).clamp(2.5, OVERLAP);
    let base_span = length(current_bpm, next_bpm, profiles, limit).max(2.5);
    let span = match (current_bpm, group(current_bpm, next_bpm, profiles)) {
        (Some(bpm), Some(class)) => model.adjust(class, bpm, base_span),
        _ => base_span,
    }.max(2.0);
    FadeWindow {
        out: (end - span, end),
        fade_in: (start, start + span),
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
        assert_eq!(length(Some(120.), Some(60.), Some((a,a)), 4.), 3.);
        assert_eq!(length(Some(120.), Some(78.), None, 4.), 3.);
        assert_eq!(length(Some(120.), Some(60.), None, 8.), 8.);
        assert_eq!(length(None, None, None, 8.), 8.);
        assert_eq!(length(Some(120.), Some(120.), None, 15.), 15.);
        assert_eq!(length(None, None, None, 15.), 15.);
        assert_eq!(length(Some(120.), Some(120.), None, 1.2), 1.);
        assert_eq!(tempo(Some(a), None), Some(120.));
        assert_eq!(tempo(Some(AudioProfile {pulse: 0.01, ..a}), Some(130.)), Some(130.));
        assert_eq!(tempo(None, Some(f32::NAN)), None);
    }
    #[test]
    fn short_provider_ramps_do_not_hide_a_dj_transition_but_albums_stay_dry() {
        let track = Track { duration: Duration::from_secs(180), ..Track::default() };
        let base = FadeWindow { out: (177.6, 178.), fade_in: (0.25, 0.65) };
        let model = Learning::default();
        let transition = plan(&track, &track, base, false, &model);
        assert_eq!(transition.out.1 - transition.out.0, 15.);
        assert_eq!(transition.out.1, 178.);
        assert_eq!(transition.fade_in.0, 0.25);
        assert!(((transition.out.1-transition.out.0)-(transition.fade_in.1-transition.fade_in.0)).abs() < 0.001);
        assert_eq!(plan(&track, &track, base, true, &model).fade_in, (0.,0.));
        let short = Track { duration: Duration::from_secs(31), ..Track::default() };
        assert!(plan(&track, &short, base, false, &model).fade_in.1 < 8.);
    }

    #[test]
    fn new_wave_batch_swaps_only_adjacent_recommendations_for_a_clear_improvement() {
        let song = |id: &str, bpm| Track { id: id.into(), duration: Duration::from_secs(180),
            wave_params: Some(crate::api::WaveTrackParams { bpm, energy: 0.7, hue: None }), ..Track::default() };
        let initial = [song("dj-test-a", 120.), song("dj-test-b", 87.), song("dj-test-c", 121.)];
        let mut batch = initial.clone();
        rank(&mut batch, None);
        assert_eq!([&batch[0], &batch[1], &batch[2]], [&initial[0], &initial[2], &initial[1]]);
        let mut first = initial[1..].to_vec();
        first[0].ugc = true;
        rank(&mut first, Some(&initial[0]));
        assert!(first[0].ugc);
    }

    #[test]
    fn pcm_windows_measure_a_real_intro_and_a_different_outro_without_changing_the_playhead() {
        let rate = 11_025;
        let samples: Vec<_> = (0..rate * 60).map(|i| {
            let t = i as f32 / rate as f32;
            if !(2.0..57.0).contains(&t) { return 0.; }
            let hz = if t < 30. { 58. } else { 3500. };
            (std::f32::consts::TAU * hz * t).sin() * 0.65
        }).collect();
        let mut decoder = rodio::buffer::SamplesBuffer::new(ChannelCount::new(1).unwrap(), SampleRate::new(rate).unwrap(), samples);
        let id = "dj-test-pcm-window";
        analyze(id, &mut decoder, Duration::from_secs(60), false);
        analyze(id, &mut decoder, Duration::from_secs(60), true);
        let e = edges(id);
        let (head, tail) = (e.head.unwrap(), e.tail.unwrap());
        assert!((head.padding - 1.9).abs() < 0.1);
        assert!((tail.padding - 2.9).abs() < 0.1);
        assert!(head.profile.unwrap().bass > tail.profile.unwrap().bass);
        assert!(tail.profile.unwrap().brightness > head.profile.unwrap().brightness);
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
