//! Local DJ transitions, including adjacent releases in album order.
use crate::{api::Track, audio_profile::{self, AudioProfile}, crossfade::FadeWindow};
use rodio::{ChannelCount, SampleRate, Source, source::SeekError};
use std::{collections::HashMap, fs, sync::{Arc, LazyLock, Mutex, atomic::{AtomicBool, Ordering}}, time::Duration};

const OVERLAP: f32 = 40.0;
const WINDOW: f32 = 45.0;
const ENVELOPE_HZ: usize = 200;

#[path = "dj_seam.rs"]
pub mod seam;

// A beat is a time in the untrimmed file. Keeping phase as well as tempo
// avoids aligning a kick on one deck with the gap between kicks on the other.
#[derive(Clone, Copy, Debug)]
struct Grid {
    period: f32,
    phase: f32,
}

fn beat_grid(rms: &[f32], offset: f32) -> Option<Grid> {
    let peak = rms.iter().copied().fold(0., f32::max);
    if peak < 0.004 { return None; }
    // Only keep distinct attacks. Do not silently assume a tempo for a pad,
    // applause, hiss or a vocal passage without a stable pulse.
    let mut attacks: Vec<(f32, f32)> = Vec::new();
    for (i, frame) in rms.windows(3).enumerate() {
        let weight = (frame[2] - frame[0].max(frame[1]) * 1.1).max(0.);
        if weight < peak * 0.055 { continue; }
        let at = (i + 2) as f32;
        if let Some(last) = attacks.last_mut().filter(|last| at - last.0 < 8.) {
            if last.1 < weight { *last = (at, weight); }
        } else { attacks.push((at, weight)); }
    }
    if attacks.len() < 8 { return None; }
    // Fit the strongest periodic train at 5 ms resolution, refining the
    // period below one frame so phase does not drift across 16 bars.
    let total: f32 = attacks.iter().map(|p| p.1).sum();
    let mut best = (0., 0., 0.);
    let mut bins = [0.0f32; ENVELOPE_HZ + 1];
    for step in 660..=ENVELOPE_HZ * 10 {
        let period = step as f32 / 10.;
        let lag = period.ceil() as usize;
        bins[..lag].fill(0.);
        for &(at, weight) in &attacks { bins[(at % period) as usize] += weight; }
        let prior = 1. - (period / 100.).ln().abs() * 0.25;
        for i in 0..lag {
            let strength: f32 = (i+lag-4..=i+lag+4).map(|k| bins[k % lag]).sum();
            let score = strength * prior;
            if score > best.0 { best = (score, period, i as f32); }
        }
    }
    let (_, mut period, mut phase) = best;
    if period == 0. { return None; }
    for tol in [0.20, 0.10, 0.06] {
        let (mut w, mut x, mut y, mut xx, mut xy) = (0., 0., 0., 0., 0.);
        let mut count = 0;
        for &(at, weight) in &attacks {
            let index = ((at - phase) / period).round();
            if (at - (phase + index * period)).abs() > tol * period { continue; }
            w += weight;
            x += weight * index;
            y += weight * at;
            xx += weight * index * index;
            xy += weight * index * at;
            count += 1;
        }
        if count < 8 || w < total * 0.30 || w * xx - x * x <= 0.0 { return None; }
        period = (w * xy - x * y) / (w * xx - x * x);
        phase = (y - period * x) / w;
        if !(65.0..=201.).contains(&period) { return None; }
    }
    Some(Grid { phase: offset + phase / ENVELOPE_HZ as f32, period: period / ENVELOPE_HZ as f32 })
}

#[derive(Clone, Copy)]
struct Edge {
    profile: Option<AudioProfile>,
    padding: f32,
    grid: Option<Grid>,
    rms_db: f32,
    active: f32,
    seconds: f32,
    file_end: f32,
    cue: Option<f32>,
    tonic: Option<u8>,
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

pub fn after_seek(current: &Track, window: FadeWindow, position: f32, elapsed: Duration) -> Option<FadeWindow> {
    let tail = edges(&current.id).tail;
    let beat = tail.and_then(|e| e.grid).map(|g| g.period)
        .or_else(|| tempo(tail.and_then(|e| e.profile), current.wave_params.map(|p| p.bpm)).map(|bpm| 60. / bpm));
    let end = tail.map_or(current.duration.as_secs_f32(), |e| e.file_end);
    crate::crossfade::after_seek(window, position, end, beat, elapsed)
}

// Each independent decoder reads a bounded PCM window. Silence is measured
// on all channels so even a side-only signal cannot be mistaken for padding.
// Inspect a few decimated mono windows off the playback thread. The strongest
// pitch class is only used to shorten a risky overlap, never to transpose audio.
fn tonic(samples: &[f32], rate: f32) -> Option<u8> {
    let n = (rate * 0.32) as usize;
    if n < 128 { return None; }
    let mut power = [0f32;12];
    for frame in samples.chunks_exact(n).step_by(5) {
        for note in 0..36 {
            let freq = 110. * 2f32.powf(note as f32/12.);
            let coeff = 2. * (std::f32::consts::TAU * freq / rate).cos();
            let (mut a,mut b)=(0.,0.);
            for &sample in frame {
                (a,b)=(sample + coeff*a-b,a);
            }
            power[note%12] += (a*a+b*b-coeff*a*b).max(0.).sqrt();
        }
    }
    let (i,&v) = power.iter().enumerate().max_by(|a,b| a.1.total_cmp(b.1))?;
    (v > power.iter().sum::<f32>() * 0.17).then_some(i as u8)
}

// Find a quiet boundary between complete bars before a distinct downbeat.
// Never cut an intro or tail just because a tempo estimate exists.
fn cue(envelope: &[f32], grid: Grid, origin: f32, tail: bool) -> Option<f32> {
    let span = envelope.len() as f32 / ENVELOPE_HZ as f32;
    let mut best = 0.0;
    let mut choice = None;
    for beat in -2..160 {
        let t=grid.phase + grid.period * beat as f32 - origin;
        let skip=if tail {span-t} else {t};
        if !(1.25..=8.).contains(&skip) || t<0.80 || t+0.18>=span {continue;}
        let i=(t*ENVELOPE_HZ as f32) as usize;
        let quiet=envelope[i-40..i-5].iter().sum::<f32>()/35.;
        let hit=envelope[i..i+30].iter().sum::<f32>()/30.;
        if quiet > hit * 0.35 || hit < 0.03 { continue; }
        // A regular kick with the usual silence before it is not a new phrase.
        let prior=&envelope[i-(ENVELOPE_HZ*3/4)..i-5];
        let peak=prior.iter().copied().fold(0.0f32,f32::max);
        if peak>hit*0.85 {continue;}
        let score=(hit-quiet)/(1.+skip*0.09);
        if score>best {best=score; choice=Some(t+origin);}
    }
    choice
}

fn scan(source: &mut dyn Source, tail: bool, offset: f32, seconds: f32) -> Option<Edge> {
    let rate = source.sample_rate().get();
    let channels = source.channels().get();
    let per_sec = rate as usize * channels as usize;
    let stride=(rate as usize/4000).max(1);
    let mut mono=Vec::with_capacity((seconds*4400.) as usize);
    let mut sum=0.;
    let mut analyzer = audio_profile::StreamingAnalyzer::new(channels, rate);
    let mut n = 0;
    let mut envelope = Vec::with_capacity((seconds as usize + 2) * ENVELOPE_HZ);
    let mut block_start = 0;
    let mut power = 0.0;
    let limit = (per_sec as f32 * (seconds + if tail { 1. } else { 0. })) as usize;
    while n < limit {
        let Some(sample) = source.next() else { break };
        if !sample.is_finite() { return None }
        analyzer.push_sample(sample);
        power += sample * sample;
        sum += sample;
        if (n+1) % (stride * channels as usize)==0 {
            mono.push(sum/(stride*channels as usize) as f32);
            sum=0.;
        }
        n += 1;
        if n * ENVELOPE_HZ >= per_sec * (envelope.len() + 1) {
            envelope.push((power / (n - block_start) as f32).sqrt());
            block_start = n;
            power = 0.;
        }
    }
    if n < per_sec * 8 || (tail && n == limit) { return None }
    let threshold = (envelope.iter().copied().fold(0., f32::max) * 0.012).max(0.002);
    let sustained = |window: &[f32]| window.iter().filter(|&&v| v >= threshold).count() >= 6;
    let quiet = if tail { envelope.windows(10).rev().position(sustained) }
        else { envelope.windows(10).position(sustained) };
    let padding = (quiet.unwrap_or_default() as f32 / ENVELOPE_HZ as f32 - 0.08).max(0.);
    let active = envelope.iter().filter(|&&v| v >= threshold).count();
    let power = envelope.iter().map(|v| v * v).sum::<f32>() / active.max(1) as f32;
    let grid = beat_grid(&envelope, offset);
    let profile=analyzer.finalize();
    let cue=grid.filter(|_|profile.and_then(|p|p.vocal).is_some_and(|v|v<0.48))
        .and_then(|g|cue(&envelope,g,offset,tail));
    Some(Edge { profile, padding, grid, cue, tonic:tonic(&mono,rate as f32/stride as f32),
        active: active as f32 / envelope.len().max(1) as f32,
        rms_db: 10. * power.max(1e-10).log10(), seconds: n as f32 / per_sec as f32,
        file_end: offset + n as f32 / per_sec as f32 })
}

pub fn analyze(id: &str, source: &mut dyn Source, duration: Duration, tail: bool) {
    if id.is_empty() || duration.as_secs() < 30 { return }
    let window = (duration.as_secs_f32() / 3.).min(WINDOW);
    let mut offset = 0.;
    if tail {
        let end = source.total_duration().unwrap_or(duration);
        if end.abs_diff(duration) > Duration::from_secs(2) { return }
        offset = (end.as_secs_f32() - window).max(0.);
        if source.try_seek(Duration::from_secs_f32(offset)).is_err() { return }
    }
    let Some(edge) = scan(source, tail, offset, window) else { return };
    let mut cache = EDGES.lock().unwrap();
    if cache.len() >= 512 && !cache.contains_key(id) {
        if let Some(key) = cache.keys().next().cloned() { cache.remove(&key); }
    }
    let entry = cache.entry(id.to_owned()).or_default();
    if tail { entry.tail = Some(edge) } else { entry.head = Some(edge) }
}

pub fn enabled() -> bool {
    fs::read(crate::api::data_dir().join("dj-v1")).map_or(true, |s| s == b"on")
}

pub fn fade_seconds() -> u8 {
    fs::read(crate::api::data_dir().join("cross-seconds")).ok()
        .and_then(|b| b.first().copied()).filter(|n| *n <= 30).unwrap_or_default()
}

pub fn save_seconds(n: u8) -> bool {
    let dir = crate::api::data_dir();
    fs::create_dir_all(&dir).and_then(|_| fs::write(dir.join("cross-seconds"), [n.min(30)])).is_ok()
}

pub fn plain(a: &Track, b: &Track, seconds: u8) -> Option<FadeWindow> {
    if a.remember || b.remember || a.smart_preview || b.smart_preview { return None; }
    let end = a.duration.as_secs_f32();
    let short = end.min(b.duration.as_secs_f32());
    let desired = if seconds == 0 { (short / 30.).clamp(2., 8.) } else { seconds as f32 };
    let span = desired.min(short / 4.);
    (span >= 0.5).then_some(FadeWindow { out: (end - span, end), fade_in: (0., span) })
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
    let far = mixed > 0.35 || vocals || profiles.is_some_and(|(a,b)| (a.energy - b.energy).abs() > 0.38);
    let limit = limit.clamp(0.4, OVERLAP);
    let Some(bpm) = bpm else {
        return limit.min(if far { 6.0 } else { 12.0 });
    };
    let delta = next.map_or(0.12, |n| {
        [0.5, 1.0, 2.0].iter().map(|f| (n * f / bpm - 1.0).abs()).fold(1.0, f32::min)
    });
    let beat = 60.0 / bpm;
    // Even a modest tempo mismatch accumulates over 16 bars. Keep drift at
    // the crossover small; avoid forcing a long double-vocal or a train wreck.
    let cap = if next.is_none() && !far { limit.min(12.) }
        else if far || delta > 0.10 { (limit * 0.75).min(6.) }
        else { limit.min((0.14 / delta.max(0.001)).clamp(7., OVERLAP)) };
    let beats = (cap / beat + 1e-5).floor() as u32;
    // Prefer 16-, 12-, 8- or 4-bar phrases in 4/4. Short handoffs keep
    // the whole bar (or a pair of beats when less than two bars fit).
    let beats = if beats >= 16 { beats.min(64) / 16 * 16 }
        else if beats >= 8 { beats / 4 * 4 } else if beats >= 4 { beats & !1 } else { beats };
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
    let describe = |edge: Option<Edge>, track: &Track| {
        let profile = edge.and_then(|e| e.profile).or_else(|| audio_profile::get(&track.id));
        let bpm = edge.and_then(|e| e.grid).map(|g| 60. / g.period)
            .or_else(|| tempo(profile, track.wave_params.map(|p| p.bpm)));
        (bpm, profile)
    };
    let (a, left) = describe(edges(&current.id).tail, current);
    let (b, right) = describe(edges(&next.id).head, next);
    (a, b, left.zip(right))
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
        let max_cut = if span >= 16. * beat { 4.0 } else if posterior > 0.65 { 2.0_f32 } else { 1.0 };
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

/// Align the closest two measured pulses near the centre of the overlap.
/// Refine the outgoing cue once the incoming musical phrase is selected.
fn align_end(end: f32, start: f32, span: f32, a: Grid, b: Grid) -> f32 {
    let x = end - span * 0.5;
    let y = start + span * 0.5;
    let beat = |at: f32, g: Grid| g.phase + ((at - g.phase) / g.period).round() * g.period;
    let period = a.period.min(b.period);
    let err = (beat(y,b) - y - (beat(x,a) - x)).rem_euclid(period);
    if err < period - 0.008 { end - err } else { end }
}

// A brief tape release is reserved for a move to a slower, instrumental
// groove. Never shift the incoming deck or the user's global speed control.
pub fn brake(current: &Track, next: &Track) -> f32 {
    let Some((a,b)) = edges(&current.id).tail.zip(edges(&next.id).head) else { return 0. };
    let Some((x,y)) = a.grid.zip(b.grid) else { return 0. };
    let change = 1. - x.period / y.period;
    if (0.025..=0.16).contains(&change)
        && a.profile.and_then(|p| p.vocal).is_some_and(|v| v < 0.45)
        && a.active > 0.50 { change.min(0.055) } else { 0. }
}

pub fn same_album(current: &Track, next: &Track) -> bool {
    current.album.as_ref().is_some_and(|id| !id.is_empty()) && current.album == next.album
}

// Only delay speculative network requests on a capped connection. Allow
// time for the maximum possible DJ overlap plus 20 s to prime the decoder.
pub fn preload_due(duration: Duration, position: Duration, album: bool) -> bool {
    let remaining = duration.saturating_sub(position).as_secs_f32();
    remaining <= 20. + if album { 0. } else { OVERLAP.min(duration.as_secs_f32() / 3.) }
}

// An album intro or interlude can be much shorter than the minimum safe
// crossfade length. No overlap is needed for a handoff at decoded EOF.
pub fn album_handoff(current: &Track, next: &Track, decoded: Option<Duration>) -> Option<FadeWindow> {
    let length = decoded.filter(|d| !d.is_zero()).unwrap_or(current.duration);
    if current.remember || next.remember || current.smart_preview || next.smart_preview
        || length.as_secs() < 1 || next.duration.as_secs() < 1 { return None; }
    let end = length.as_secs_f32();
    Some(FadeWindow { out: (end - 0.50, end), fade_in: (0., 0.) })
}

pub fn short_join(a:&Track,b:&Track,decoded:Option<Duration>) -> Option<FadeWindow> {
    let end=album_handoff(a,b,decoded)?.out.1;
    // Keep an attack intact by limiting shared audio to a de-click window.
    Some(FadeWindow {out:(end-0.065,end),fade_in:(0.,0.065)})
}

// In a shuffled queue or radio station only protect a same-album join
// when the actual pulse, level and timbre all continue across the cut.
fn continuous(a: Edge, b: Edge) -> bool {
    let Some((x,y)) = a.grid.zip(b.grid) else { return false };
    let Some((p,q)) = a.profile.zip(b.profile) else { return false };
    if a.padding > 0. || b.padding > 0. || a.active.min(b.active) < 0.65
        || (a.rms_db - b.rms_db).abs() > 3. || p.distance(&q) > 0.09
        || (x.period / y.period - 1.).abs() > 0.005 { return false; }
    let phase = (a.file_end - x.phase) / x.period + y.phase / y.period;
    (phase - phase.round()).abs() * x.period <= 0.018
}

pub fn plan(current: &Track, next: &Track, base: FadeWindow, model: &Learning) -> FadeWindow {
    let (current_bpm, next_bpm, profiles) = context(current, next);
    // Provider fades are often 0.4 s safety ramps. Use their end/start
    // anchors but reserve a musical overlap independently of those ramps.
    let tail = edges(&current.id).tail;
    let head = edges(&next.id).head;
    if same_album(current, next) && tail.zip(head).is_some_and(|(a,b)| continuous(a,b)) {
        return short_join(current, next, tail.map(|e| Duration::from_secs_f32(e.file_end))).unwrap_or(base);
    }
    let mut end = tail.map_or(base.out.1, |e| e.file_end - e.padding);
    let mut start = head.map_or(base.fade_in.0, |e| e.padding);
    if let Some((a,b))=tail.zip(head) {
        if let Some(out)=a.cue.filter(|&t|t >= end*0.90 && t<end) {end=out;}
        if let Some(intro)=b.cue.filter(|&t|t>start && t<=next.duration.as_secs_f32()*0.10) {
            start=(intro-0.09).max(start);
        }
    }
    // Unknown or silent stretches must not turn into a long fade to silence.
    // Skip only measured padding and keep the mix inside the analysed music.
    let usable = |edge: Option<Edge>| edge.map_or(OVERLAP, |e| {
        let cap = if e.active < 0.15 { 2.5 } else if e.active < 0.50 { 8.0 } else { OVERLAP };
        (e.seconds - e.padding).min(cap)
    });
    let bound = |seconds: f32| if seconds < 60. { seconds * 0.22 } else { seconds / 3. };
    let mut limit = bound(end).min(bound(next.duration.as_secs_f32() - start))
        .min(usable(tail)).min(usable(head)).clamp(2.5, OVERLAP);
    let grids = tail.and_then(|e| e.grid).zip(head.and_then(|e| e.grid));
    if grids.is_none() {
        // Coarse metadata cannot anchor a long rhythmic transition safely.
        limit = limit.min(16.);
    }
    if tail.zip(head).is_some_and(|(a,b)| (a.rms_db - b.rms_db).abs() > 9.) {
        limit = limit.min(7.5);
    }
    if let Some((a,b))=tail.and_then(|e|e.tonic).zip(head.and_then(|e|e.tonic)) {
        if matches!(a.abs_diff(b),1|6|11) {limit=limit.min(4.);}
    }
    // A strong entry after a lull suits a single-bar bass exchange, not a
    // long blend. Avoid using this for sung intros or uncertain beat grids.
    if let Some((a,b))=tail.zip(head) {
        if let Some((x,y)) = grids.filter(|_|b.cue.is_some() && b.rms_db-a.rms_db>2.5) {
            let beat=x.period.min(y.period);
            let span=(4.*beat).min(limit);
            let drop=b.cue.unwrap();
            if drop>=span && drop - span>=b.padding {
                start=drop-span;
                end=align_end(end,start,span,x,y);
                return FadeWindow {out:(end-span,end),fade_in:(start,drop)};
            }
        }
    }
    let base_span = length(current_bpm, next_bpm, profiles, limit).max(2.5);
    let span = match (current_bpm, group(current_bpm, next_bpm, profiles)) {
        (Some(bpm), Some(class)) => model.adjust(class, bpm, base_span),
        _ => base_span,
    }.max(2.0);
    if let Some((a,b)) = grids {
        end = align_end(end, start, span, a, b);
    }
    FadeWindow {
        out: (end - span, end),
        fade_in: (start, start + span),
    }
}

// Use the previous deck's real end marker, not a timer based on rounded track
// durations. The new deck never consumes a sample before the handoff. No waits
// or locks in the audio callback. Seek, failed decoder or dropping the old
// deck all release the gate. A bound protects against bad duration metadata.
#[derive(Default)]
struct Gate {
    waiting_for_input: AtomicBool,
    released: AtomicBool,
}

#[derive(Clone, Default)]
pub struct End(Arc<Gate>);
impl End {
    pub fn release(&self) { self.0.released.store(true, Ordering::Release); }
    pub fn wait_for_input(&self) { self.0.waiting_for_input.store(true, Ordering::Release); }
    pub fn waiting_for_input(&self) -> bool { self.0.waiting_for_input.load(Ordering::Acquire) }
}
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
    fn drop(&mut self) { self.end.release(); }
}
impl<S: Source> Iterator for Joined<S> {
    type Item = rodio::Sample;
    fn next(&mut self) -> Option<Self::Item> {
        if let Some(p) = &self.previous {
            if self.silent > 0 {
                self.silent -= 1;
                return Some(0.);
            }
            // Rodio may still be playing silence queued before append().
            // Acknowledge the first real poll before the old deck fades.
            if p.waiting_for_input() { p.0.waiting_for_input.store(false, Ordering::Release); }
            if self.remaining > 0 && !p.0.released.load(Ordering::Acquire) {
                self.remaining -= 1;
                self.silent = self.channels().get() - 1;
                return Some(0.);
            }
            self.previous = None;
        }
        let sample = self.source.next();
        if sample.is_none() { self.end.release(); }
        sample
    }
}
impl<S: Source> Source for Joined<S> {
    fn current_span_len(&self) -> Option<usize> {
        if self.previous.is_some() { Some(256 * self.channels().get() as usize) } else { self.source.current_span_len() }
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
    fn plain_fades_use_the_requested_seconds_and_never_skip_an_intro() {
        let a = Track {duration:Duration::from_secs(180),..Default::default()};
        let mut b = a.clone();
        assert_eq!(plain(&a,&b,0).unwrap().fade_in, (0.,6.));
        assert_eq!(plain(&a,&b,13).unwrap().out, (167.,180.));
        b.duration=Duration::from_secs(4);
        assert_eq!(plain(&a,&b,13).unwrap().fade_in,(0.,1.));
        b.remember=true;
        assert!(plain(&a,&b,13).is_none());
    }
    #[test]
    fn interludes_keep_the_authored_cut_but_previews_and_podcasts_never_join() {
        let track = Track { duration: Duration::from_secs(155), album: Some("dj-seam".into()), ..Track::default() };
        let mut intro = Track { duration: Duration::from_secs(5), ..track.clone() };
        assert!(same_album(&intro, &track));
        let join = album_handoff(&intro,&track,None).unwrap();
        assert_eq!(join.out, (4.5, 5.));
        assert_eq!(join.fade_in, (0.,0.));
        let replacement = album_handoff(&track,&intro,Some(Duration::from_secs(158))).unwrap();
        assert_eq!(replacement.fade_in, (0.,0.));
        assert_eq!(replacement.out, (157.5, 158.));
        intro.remember=true;
        assert!(album_handoff(&track,&intro,None).is_none());
        intro.remember=false;
        intro.smart_preview=true;
        assert!(album_handoff(&intro,&track,None).is_none());
        intro.album=None;
        assert!(!same_album(&intro, &intro));
    }

    #[test]
    fn capped_preloading_defers_speculation_but_leaves_the_whole_dj_window() {
        let duration = Duration::from_secs(180);
        assert!(!preload_due(duration,Duration::ZERO,false));
        assert!(!preload_due(duration,Duration::from_secs(119),false));
        assert!(preload_due(duration,Duration::from_secs(120),false));
        assert!(!preload_due(duration,Duration::from_secs(159),true));
        assert!(preload_due(duration,Duration::from_secs(160),true));
        assert!(preload_due(duration,Duration::from_secs(190),true));
        assert!(preload_due(Duration::from_secs(9),Duration::ZERO,true));
    }

    #[test]
    fn aligned_album_beats_in_radio_are_protected_only_when_the_sound_also_continues() {
        let profile = AudioProfile { energy: 0.6, bass: 0.7, brightness: 0.35, tempo: 120., pulse: 0.65,
            mood: audio_profile::Mood::Active, vocal: None, timbre: None };
        let edge = Edge { profile: Some(profile), padding: 0., grid: Some(Grid { period: 0.5, phase: 0.13 }),
            rms_db: -13., active: 0.84, file_end: 175., seconds: 45., cue:None, tonic:None };
        assert!(continuous(edge,edge));
        assert!(!continuous(edge,Edge { rms_db: -18., ..edge }));
        assert!(!continuous(edge,Edge { padding: 0.2, ..edge }));
        assert!(!continuous(edge,Edge { grid: None, ..edge }));
        assert!(!continuous(edge,Edge { grid: Some(Grid { period: 0.5, phase: 0.20 }), ..edge }));
        assert!(!continuous(edge,Edge { profile: Some(AudioProfile { bass: 0.1, ..profile }), ..edge }));
    }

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
        assert_eq!(length(Some(120.), Some(120.), None, 15.), 8.);
        assert_eq!(length(None, None, None, 15.), 12.);
        assert_eq!(length(Some(120.), Some(120.), None, 40.), 32.);
        assert_eq!(length(Some(96.), Some(96.), None, 40.), 40.);
        assert!(length(Some(120.), Some(120.), Some((a,a)), 40.) <= 6.);
        assert!(length(Some(120.), Some(124.), None, 40.) <= 7.);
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
        let transition = plan(&track, &track, base, &model);
        assert_eq!(transition.out.1 - transition.out.0, 12.);
        assert_eq!(transition.out.1, 178.);
        assert_eq!(transition.fade_in.0, 0.25);
        assert!(((transition.out.1-transition.out.0)-(transition.fade_in.1-transition.fade_in.0)).abs() < 0.001);
        assert_eq!(album_handoff(&track, &track, None).unwrap().fade_in, (0.,0.));
        let short = Track { duration: Duration::from_secs(31), ..Track::default() };
        assert!(plan(&track, &short, base, &model).fade_in.1 < 8.);
    }

    #[test]
    fn measured_pulses_match_phase_and_schedule_a_long_mix_only_for_stable_edges() {
        let rate = 8000;
        let song = |id: &str, tail: bool, offset: f32, bpm: f32| {
            let samples: Vec<_> = (0..rate*150).map(|i| {
                let t = i as f32 / rate as f32;
                let beat = (t - offset).rem_euclid(60. / bpm);
                let kick = if beat < 0.10 { 0.75 } else { 0. };
                (std::f32::consts::TAU * 70. * t).sin() * (kick + 0.09)
            }).collect();
            let mut decoder = rodio::buffer::SamplesBuffer::new(ChannelCount::new(1).unwrap(), SampleRate::new(rate).unwrap(), samples);
            let duration = Duration::from_secs(150);
            analyze(id, &mut decoder, duration, tail);
            Track { id: id.into(), duration, ..Track::default() }
        };
        let a = song("test-out-124", true, 0.341, 124.);
        let b = song("test-in-124", false, 0.038, 124.);
        let tail = edges(&a.id).tail.unwrap();
        let head = edges(&b.id).head.unwrap();
        for e in [tail, head] {
            let g = e.grid.unwrap();
            assert!((60. / g.period - 124.).abs() < 0.12, "{g:?}");
        }
        let base = FadeWindow { out: (149.6, 150.), fade_in: (0., 0.4) };
        let mix = plan(&a, &b, base, &Learning::default());
        assert!((30.8..31.1).contains(&(mix.out.1 - mix.out.0)), "{mix:?}");
        let phase = (mix.out.0 - mix.fade_in.0 + 0.038 - 0.341) * 124. / 60.;
        assert!((phase - phase.round()).abs() < 0.025, "{mix:?} {phase}");
        assert_eq!(brake(&a,&b),0.);
        let c = song("test-in-114", false, 0.10, 114.);
        assert!((0.02..=0.055).contains(&brake(&a,&c)));
        assert!(plan(&a,&c,base,&Learning::default()).fade_in.1 < 8.);
        assert!(beat_grid(&vec![0.01; 8_000], 0.).is_none());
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

// Manual Next only uses existing measurements. Do not block a button press
// on network analysis, and do not infer a safe cut from tempo alone.
pub fn quick(current:&Track,next:&Track,position:f32)->Option<FadeWindow>{
    if current.remember || current.smart_preview || next.remember || next.smart_preview {return None}
    let tail=edges(&current.id).tail;
    let head=edges(&next.id).head;
    let describe=|edge:Option<Edge>,t:&Track|edge.and_then(|e|e.grid).map(|g|60./g.period)
        .or_else(||tempo(edge.and_then(|e|e.profile),t.wave_params.map(|p|p.bpm)));
    let (a,b)=(describe(tail,current),describe(head,next));
    let pair=tail.and_then(|e|e.profile).zip(head.and_then(|e|e.profile));
    let overlap=pair.is_some_and(|(x,y)|x.vocal.unwrap_or(0.)>0.58 && y.vocal.unwrap_or(0.)>0.58);
    let span=if overlap {0.55}else{quick_length(a,b)};
    quick_window(position,current.duration.as_secs_f32(),next.duration.as_secs_f32(),span,
        tail.and_then(|e|e.grid),head)
}

fn quick_window(position:f32,end:f32,next:f32,span:f32,outgoing:Option<Grid>,head:Option<Edge>)->Option<FadeWindow>{
    if !position.is_finite() || position<0. || !end.is_finite() || !next.is_finite() {return None}
    let mut start=0.;
    if let Some(e)=head {
        if e.profile.and_then(|p|p.vocal).is_some_and(|v|v<0.48) {
            // Only a measured quiet boundary ahead of an instrumental downbeat.
            let cap=(next*0.08).min(2.5);
            start=e.padding.clamp(0.,cap.max(0.));
            if let Some(cue)=e.cue.filter(|&c|c>start+0.09 && c<=cap){start=cue-0.09;}
            if start<0.08 || !start.is_finite(){start=0.;}
        }
    }
    let valid=|g:&Grid|g.phase.is_finite() && (0.25..=1.25).contains(&g.period);
    let a=outgoing.filter(valid);
    let b=head.and_then(|e|e.grid).filter(valid);
    let wait=match (a,b) {
        (Some(a),Some(b))=>{
            let period=a.period.min(b.period);
            let ratio=a.period.max(b.period)/period;
            if (ratio-1.).abs()<0.08 || (ratio-2.).abs()<0.12 {
                // Align both clocks near the middle of the fade. An offset outside
                // the latency budget is skipped, never rounded into a false beat.
                let last=position+span+0.13;
                let aligned=align_end(last,start,span,a,b)-span-position;
                if (-0.001..=0.131).contains(&aligned){aligned.clamp(0.,0.13)}else{0.}
            }else{0.}
        }
        _=>0.,
    };
    let span=span.min(end-position-wait-0.09).min((next-start)/3.);
    if span<0.5{return None}
    Some(FadeWindow{out:(position+wait,position+wait+span),fade_in:(start,start+span)})
}
fn quick_length(a:Option<f32>,b:Option<f32>)->f32{
    match (a,b){
        (Some(a),Some(b)) if (60.0..=210.0).contains(&a) && (a-b).abs()<a*0.08=>(120./a).clamp(0.60,1.45),
        _=>0.75
    }
}
#[test]
fn manual_fade_is_short_and_preserves_a_vocal_intro(){
    assert_eq!(quick_length(None,None),0.75);
    assert_eq!(quick_length(Some(120.),Some(121.)),1.);
    assert_eq!(quick_length(Some(120.),Some(174.)),0.75);
    let mut head=Edge{profile:Some(AudioProfile{energy:0.65,bass:0.6,brightness:0.3,tempo:120.,pulse:0.4,
        mood:audio_profile::Mood::Active,vocal:Some(0.85),timbre:None}),padding:0.15,
        grid:Some(Grid{period:0.5,phase:0.04}),rms_db:-11.,active:0.75,seconds:18.,file_end:18.,cue:Some(2.),tonic:None};
    let beat=Some(Grid{period:0.5,phase:0.14});
    let protected=quick_window(8.,22.,60.,0.55,beat,Some(head)).unwrap();
    assert_eq!(protected.fade_in,(0.,0.55));
    assert!((protected.out.0-8.10).abs()<0.001);
    head.profile.as_mut().unwrap().vocal=Some(0.1);
    let drop=quick_window(8.,22.,60.,1.,beat,Some(head)).unwrap();
    assert!((drop.fade_in.0-1.91).abs()<0.001);
    assert!(drop.out.0>=8. && drop.out.0<=8.13);
    head.profile=None;
    head.grid=Some(Grid{period:0.7,phase:0.1});
    let unknown=quick_window(8.,22.,60.,1.,beat,Some(head)).unwrap();
    assert_eq!(unknown.fade_in.0,0.);
    assert_eq!(unknown.out.0,8.);
    assert!(quick_window(8.,8.35,60.,1.,beat,Some(head)).is_none());
    assert!(quick_window(8.,22.,1.,1.,beat,Some(head)).is_none());
}
