//! Плавный переход между треками по точкам, которые присылает Яндекс: новый трек нарастает
//! от `inStart` до `inStop`, старый затихает от `outStart` до `outStop` и там кончается.

use std::f32::consts::FRAC_PI_2;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use rodio::source::SeekError;
use rodio::{ChannelCount, Sample, SampleRate, Source};

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct FadeMarks {
    pub in_start: f32,
    pub in_stop: f32,
    pub out_start: f32,
    pub out_stop: f32,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct FadeWindow {
    pub out: (f32, f32),
    pub fade_in: (f32, f32),
}

pub fn plan(
    current_dur: f32,
    current_fade: Option<FadeMarks>,
    current_mix: Option<FadeMarks>,
    current_skip: bool,
    next_dur: f32,
    next_fade: Option<FadeMarks>,
    next_mix: Option<FadeMarks>,
    next_skip: bool,
    mix: bool,
) -> Option<FadeWindow> {
    if current_skip || next_skip || !current_dur.is_finite() || current_dur < 30.0 {
        return None;
    }
    if next_dur.is_finite() && next_dur > 0.0 && next_dur < 30.0 {
        return None;
    }

    if mix {
        if let Some(marked) = current_mix.or(current_fade) {
            let incoming = next_mix.or(next_fade);
            let out_end = marked.out_stop.clamp(0.0, current_dur);
            let out_start = marked.out_start.clamp(0.0, out_end);
            if out_end - out_start < 0.3 || out_start < current_dur * 0.5 {
                return None;
            }
            let raw_in_start = incoming.map_or(0.0, |f| f.in_start.max(0.0));
            let in_start = if raw_in_start < 0.08 { 0.0 } else { raw_in_start };
            if next_dur.is_finite() && next_dur > 0.0 && in_start >= next_dur {
                return None;
            }
            let out_span = out_end - out_start;
            let in_span = incoming
                .map(|f| f.in_stop - f.in_start)
                .filter(|&span| span >= 0.4)
                .map_or(out_span, |span| span.min(out_span.max(12.0)));
            return Some(FadeWindow { out: (out_start, out_end), fade_in: (in_start, in_start + in_span) });
        }
    }

    let out_end = current_fade
        .map(|f| f.out_stop)
        .filter(|&stop| stop >= current_dur * 0.5)
        .map_or(current_dur, |stop| stop.min(current_dur));
    let raw_out = current_fade.map_or(4.0, |f| (out_end - f.out_start).max(0.0));
    let base_out = raw_out.clamp(0.4, 6.0);
    let clamped_in_start = next_fade.map_or(0.0, |f| f.in_start.clamp(0.0, 2.5));
    let in_start = if clamped_in_start < 0.08 || (next_dur.is_finite() && next_dur > 0.0 && clamped_in_start >= next_dur * 0.15) {
        0.0
    } else {
        clamped_in_start
    };
    let raw_in = next_fade.map(|f| (f.in_stop - f.in_start).max(0.0));
    let (out_span, in_span) = match raw_in {
        Some(in_len) => {
            let out_s = base_out.min((in_len + 1.2).max(1.5));
            let in_s = in_len.clamp(out_s.min(0.5), (out_s + 1.0).min(6.0));
            (out_s, in_s)
        }
        None => {
            let out_s = base_out.min(4.0);
            (out_s, out_s)
        }
    };
    let out_start = (out_end - out_span).max(0.0);
    if out_end - out_start < 0.3 || out_start < current_dur * 0.5 {
        return None;
    }
    Some(FadeWindow { out: (out_start, out_end), fade_in: (in_start, in_start + in_span) })
}

fn anchor_out(out: (f32, f32), position: f32) -> (f32, f32) {
    let start = position.max(out.0);
    (start, out.1.max(start + 0.045))
}

// Give the decoder time to prime both plain and DJ transitions. The mixer
// holds the incoming PCM until the outgoing deck reaches the cue.
pub fn due(plan: FadeWindow, position: f32) -> bool {
    let lead = if plan.fade_in.1 > plan.fade_in.0 { 0.35 } else { 0.0 };
    position + lead >= plan.out.0 && position < plan.out.1 - 0.05
}

// Serialise asynchronous seeks for one playback generation. Submitting a
// second slider release or a hotkey replaces just the waiting destination.
#[derive(Default)]
pub struct Seeks {
    pending: bool,
    waiting: Option<Duration>,
    settled: Option<Instant>,
}

impl Seeks {
    pub fn pending(&self) -> bool { self.pending }

    pub fn submit(&mut self, destination: Duration) -> bool {
        if self.pending {
            self.waiting = Some(destination);
            return false;
        }
        self.pending = true;
        true
    }

    pub fn complete(&mut self, success: bool) -> Option<Duration> {
        if let Some(next) = self.waiting.take() { return Some(next); }
        self.pending = false;
        self.settled = success.then(Instant::now);
        None
    }

    pub fn elapsed(&self) -> Option<Duration> {
        self.settled.filter(|_| !self.pending).map(|t| t.elapsed())
    }
}

const MIN_REMAINING: f32 = 0.50;

/// Re-plan using the decoded playhead after the last seek, including seeks
/// inside the original overlap and beyond a trimmed outro. Never skip any
/// of the incoming music. Leave sub-half-second tails to normal EOF.
pub fn after_seek(plan: FadeWindow, position: f32, duration: f32, beat: Option<f32>, elapsed: Duration) -> Option<FadeWindow> {
    if !position.is_finite() || !duration.is_finite() || position < 0. { return None; }
    let remaining = duration - position;
    if remaining < MIN_REMAINING || (remaining > 1. && elapsed < Duration::from_millis(140)) {
        return None;
    }
    let available = (plan.out.1 - plan.out.0).min(plan.fade_in.1 - plan.fade_in.0);
    if available <= 0. { return None; }
    let planned_end = plan.out.1.min(duration);
    let end = if planned_end - position < MIN_REMAINING {
        // The user explicitly landed in padding or after the provider's end
        // marker. Hand off promptly rather than staying in dead air.
        duration.min(position + 0.8)
    } else { planned_end };
    let mut span = available.min(end - position);
    if let Some(period) = beat.filter(|b| (0.25..=1.1).contains(b)) {
        if span >= 2. && span < available - 0.01 {
            span = (((span / period) + 1e-5).floor() * period).min(span);
        }
    }
    let new = FadeWindow { out: (end - span, end), fade_in: (plan.fade_in.0, plan.fade_in.0 + span) };
    due(new, position).then_some(new)
}

/// Затухание играющего трека. Пока его не включили, трек играет до конца как обычно.
#[derive(Default)]
struct Envelope {
    window: AtomicU64,
    sweep: AtomicBool,
    cancel_in: AtomicBool,
    brake: AtomicU32,
    cue: crate::dj::End,
    // Published by the outgoing PCM source before opening the cue. A zero
    // span at an open cue means the old recording has already ended.
    span: AtomicU32,
}

#[derive(Clone, Default)]
pub struct FadeOut(Arc<Envelope>);

impl FadeOut {
    pub fn cue(&self) -> crate::dj::End { self.0.cue.clone() }

    fn begin(&self, window: (f32, f32), position: f32) -> (f32, f32) {
        let actual = anchor_out(window, position);
        self.0.span.store((actual.1 - actual.0).to_bits(), Ordering::Release);
        self.0.cue.release();
        actual
    }

    fn finish(&self) {
        self.0.span.store(0, Ordering::Release);
        self.0.cue.release();
    }

    pub fn arm_dj(&self, start: f32, stop: f32, brake: f32) {
        let amount = if stop - start >= 4. { brake.clamp(0., 0.055) } else { 0. };
        self.0.brake.store(amount.to_bits(), Ordering::Relaxed);
        self.arm_mix(start, stop, true);
    }

    /// Начало и конец затухания в секундах от начала трека.
    pub fn arm(&self, start: f32, stop: f32) {
        self.arm_mix(start, stop, false);
    }

    pub fn arm_mix(&self, start: f32, stop: f32, sweep: bool) {
        self.0.sweep.store(sweep, Ordering::Relaxed);
        // Старший бит отмечает, что затухание включено: точки всегда неотрицательные.
        self.0.window.store(1 << 63 | (start.max(0.0).to_bits() as u64) << 32 | stop.max(0.0).to_bits() as u64, Ordering::Release);
    }

    pub fn cancel_in(&self) {
        self.0.cancel_in.store(true, Ordering::Release);
    }

    fn get(&self) -> Option<(f32, f32)> {
        let bits = self.0.window.load(Ordering::Acquire);
        (bits != 0).then(|| (f32::from_bits((bits >> 32) as u32 & 0x7fff_ffff), f32::from_bits(bits as u32)))
    }
}

/// Доля пути от `start` до `stop`, от 0 до 1.
fn part(position: f32, (start, stop): (f32, f32)) -> f32 {
    if stop <= start {
        return if position >= start { 1.0 } else { 0.0 };
    }
    ((position - start) / (stop - start)).clamp(0.0, 1.0)
}

/// Громкость по плавной S-кривой: в начале и в конце окна она меняется медленно, без рывка,
/// а громкости двух треков в сумме дают единицу. С равной мощностью два громких места
/// складывались в перегруз посередине перехода — так он звучал резко.
pub fn gain(position: f32, fade_in: Option<(f32, f32)>, fade_out: Option<(f32, f32)>) -> f32 {
    let rise = fade_in.map_or(1.0, |range| (part(position, range) * FRAC_PI_2).sin().powi(2));
    let fall = fade_out.map_or(1.0, |range| (part(position, range) * FRAC_PI_2).cos().powi(2));
    rise * fall
}

// Incoming highs gradually open while the outgoing bass is handed to
// the new deck. Keep one state per channel, and no allocations on playback.
#[derive(Default)]
struct Sweep {
    low: [f32; 8],
    alpha: f32,
    wet: f32,
    incoming: bool,
    budget: f32,
    knee: f32,
}

impl Sweep {
    fn update(&mut self, incoming: bool, t: f32, rate: u32) -> f32 {
        self.incoming = incoming;
        let smooth = |x: f32| x * x * (3. - 2. * x);
        // Keep the dominant deck clear while there is only a hint of the
        // other one. Exchange bass and open the new top near the crossover.
        let (hz, wet) = if incoming {
            (300. * 54.0_f32.powf(smooth(t)), ((0.82 - t) * 2.8).clamp(0., 1.))
        } else {
            (24. * 32.0_f32.powf(smooth(t)), ((t - 0.2) * 3.).clamp(0., 1.))
        };
        self.wet = smooth(wet);
        self.alpha = 1. - (-std::f32::consts::TAU * hz / rate as f32).exp();
        // Near-constant power for unrelated signals. Reserve the crest
        // budget per deck so even correlated full-scale kicks can sum safely.
        let (rise, fall) = (smooth(t) * FRAC_PI_2).sin_cos();
        let gain = if incoming { rise } else { fall.max(0.) };
        self.budget = gain / (rise + fall.max(0.));
        self.knee = self.budget * (1. - 0.18 * rise * fall.max(0.) * 2.);
        gain * (1. - 0.12 * rise * fall.max(0.))
    }

    fn protect(&self, sample: f32) -> f32 {
        let excess = sample.abs() - self.knee;
        if excess <= 0. { return sample; }
        let width = self.budget - self.knee;
        (self.knee + width * (excess / (width + excess))).copysign(sample)
    }

    fn apply(&mut self, channel: u16, sample: f32) -> f32 {
        let Some(low) = self.low.get_mut(channel as usize) else { return sample; };
        *low += self.alpha * (sample - *low);
        if self.incoming { sample + (*low - sample) * self.wet } else { sample - *low * self.wet }
    }
}

// Short, frame-coherent varispeed release. Only the fading deck consumes
// audio more slowly; both envelopes and the incoming clock keep real time.
#[derive(Default)]
struct Release {
    last: [f32; 8],
    next: [f32; 8],
    ready: bool,
    fraction: f32,
}

impl Release {
    fn read(&mut self, source: &mut impl Source, rate: f32) -> Option<()> {
        let channels = source.channels().get() as usize;
        if !self.ready {
            for x in &mut self.last[..channels] { *x = source.next()?; }
            self.ready = true;
        } else {
            self.fraction += rate;
            if self.fraction < 1. { return Some(()); }
            self.fraction -= 1.;
            self.last = self.next;
        }
        for x in &mut self.next[..channels] { *x = source.next()?; }
        Some(())
    }

    fn sample(&self, c: usize) -> f32 {
        self.last[c] + (self.next[c] - self.last[c]) * self.fraction
    }
}

pub struct Faded<S: Source> {
    source: S,
    fade_in: Option<(f32, f32)>,
    fade_out: FadeOut,
    /// Сыгранные кадры с последней перемотки и место, с которого начали считать.
    frames: u64,
    offset: f32,
    channel: u16,
    gain: f32,
    incoming_dj: bool,
    sweep: Sweep,
    dj_active: bool,
    previous: Option<FadeOut>,
    active_out: Option<(f32, f32)>,
    release: Release,
}

impl<S: Source> Faded<S> {
    pub fn new(source: S, fade_in: Option<(f32, f32)>, fade_out: FadeOut) -> Self {
        Self { source, fade_in, fade_out, frames: 0, offset: 0.0, channel: 0, gain: 1.0,
            incoming_dj: false, sweep: Sweep::default(), dj_active: false, previous: None, active_out: None, release: Release::default() }
    }

    pub fn with_dj(mut self, enabled: bool) -> Self {
        self.incoming_dj = enabled;
        self
    }

    pub fn following(mut self, old: FadeOut) -> Self {
        old.0.cue.wait_for_input();
        self.previous = Some(old);
        self
    }

    fn sync_rise(&mut self, position: f32) {
        let Some(old) = &self.previous else { return };
        let span = f32::from_bits(old.0.span.load(Ordering::Acquire));
        if self.frames == 0 {
            // Both gain curves must use exactly the same span, even after
            // slow startup or a failed seek to a nonzero intro marker.
            self.fade_in = (span > 0.).then_some((position, position + span));
        } else if span == 0. {
            // Unexpected EOF mid-fade. Finish from the current gain within
            // 20 ms, without a step or another long fade up from silence.
            if let Some(window) = self.fade_in.filter(|w| w.1 - position > 0.020) {
                let t = part(position, window);
                self.fade_in = Some((position - t * 0.020, position + (1. - t) * 0.020));
            }
        }
        if span == 0. { self.previous = None; }
    }

    pub fn starting_at(mut self, seconds: f32) -> Self {
        self.offset = seconds;
        self
    }

    fn place(&self) -> f32 {
        self.offset + self.frames as f32 / self.source.sample_rate().get() as f32
    }
}

impl<S: Source> Drop for Faded<S> {
    fn drop(&mut self) { self.fade_out.finish(); }
}

impl<S: Source> Iterator for Faded<S> {
    type Item = Sample;

    fn next(&mut self) -> Option<Sample> {
        // Громкость считается раз на кадр, чтобы каналы шли вместе.
        if self.channel == 0 {
            let position = self.place();
            if self.active_out.is_none() {
                if let Some(window) = self.fade_out.get().filter(|w| position >= w.0 && !self.fade_out.0.cue.waiting_for_input()) {
                    self.active_out = Some(self.fade_out.begin(window, position));
                }
            }
            let fade_out = self.active_out;
            if fade_out.is_some_and(|(_, stop)| position >= stop) {
                self.fade_out.finish();
                return None;
            }
            self.sync_rise(position);
            if self.fade_in.is_some_and(|(_, end)| position >= end || self.fade_out.0.cancel_in.load(Ordering::Acquire)) {
                self.fade_in = None;
                self.previous = None;
                self.sweep = Sweep::default();
            }
            self.dj_active = false;
            if let Some(window) = fade_out.filter(|_| self.fade_out.0.sweep.load(Ordering::Relaxed)) {
                self.dj_active = true;
                self.gain = self.sweep.update(false, part(position, window), self.source.sample_rate().get());
                let depth = f32::from_bits(self.fade_out.0.brake.load(Ordering::Relaxed));
                let tail = ((window.1 - window.0) * 0.30).min(2.);
                let remaining = window.1 - position;
                if depth > 0. && window.1 - window.0 >= 4. && remaining < tail && self.source.channels().get() <= 8 {
                    let x = 1. - remaining / tail;
                    self.release.read(&mut self.source, 1. - depth * x * x * (3. - 2. * x))?;
                }
            } else if let Some(window) = self.fade_in.filter(|_| self.incoming_dj) {
                self.dj_active = true;
                self.gain = self.sweep.update(true, part(position, window), self.source.sample_rate().get());
            } else {
                self.gain = gain(position, self.fade_in, fade_out);
            }
        }
        let mut sample = if self.release.ready { self.release.sample(self.channel as usize) }
            else if let Some(sample) = self.source.next() { sample }
            else { self.fade_out.finish(); return None; };
        if self.sweep.wet > 0. { sample = self.sweep.apply(self.channel, sample); }
        self.channel += 1;
        if self.channel >= self.source.channels().get() {
            self.channel = 0;
            self.frames += 1;
        }
        let y = sample * self.gain;
        Some(if self.dj_active { self.sweep.protect(y) } else { y })
    }
}

impl<S: Source> Source for Faded<S> {
    fn current_span_len(&self) -> Option<usize> {
        self.source.current_span_len()
    }

    fn channels(&self) -> ChannelCount {
        self.source.channels()
    }

    fn sample_rate(&self) -> SampleRate {
        self.source.sample_rate()
    }

    fn total_duration(&self) -> Option<Duration> {
        self.source.total_duration()
    }

    fn try_seek(&mut self, position: Duration) -> Result<(), SeekError> {
        self.source.try_seek(position)?;
        self.offset = position.as_secs_f32();
        self.frames = 0;
        self.channel = 0;
        self.previous = None;
        self.active_out = None;
        self.sweep = Sweep::default();
        self.release = Release::default();
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn seeking_does_not_skip_an_active_window_or_start_the_next_song_too_soon() {
        let plan = FadeWindow { out: (148.,180.), fade_in: (0.25,32.25) };
        let check = |pos| after_seek(plan,pos,180.,Some(0.5),Duration::from_secs(1));
        assert_eq!(check(140.),None);
        assert_eq!(check(147.70),Some(plan));
        for remaining in [32.,20.,5.,1.,0.5] {
            let pos = 180. - remaining;
            let mix = check(pos).unwrap();
            assert_eq!(mix.out,(pos,180.));
            assert_eq!(mix.fade_in,(0.25,remaining + 0.25));
        }
        assert_eq!(check(179.51),None);
        assert_eq!(check(180.),None);
        // Moving back before the cue restores the full plan.
        assert_eq!(check(60.),None);
        assert_eq!(check(148.),Some(plan));
        assert_eq!(check(161.27).unwrap().out,(161.5,180.));
        assert_eq!(after_seek(plan,175.,180.,None,Duration::from_millis(100)),None);
        assert_eq!(after_seek(plan,175.,180.,None,Duration::from_millis(140)).unwrap().out,(175.,180.));
        assert!(after_seek(plan,179.,180.,None,Duration::ZERO).is_some());
        assert_eq!(after_seek(FadeWindow { fade_in: (0.,0.), ..plan },175.,180.,None,Duration::from_secs(1)),None);
    }

    #[test]
    fn seeking_beyond_provider_end_uses_the_actual_tail_without_losing_incoming_audio() {
        let plan = FadeWindow { out: (143.,175.), fade_in: (0.15,32.15) };
        let landed = after_seek(plan,177.,180.,Some(0.5),Duration::from_secs(1)).unwrap();
        assert_eq!(landed.out,(177.,177.8));
        assert!(close(landed.fade_in.0,0.15) && close(landed.fade_in.1,0.95));
        assert_eq!(after_seek(plan,177.,177.35,None,Duration::from_secs(1)), None);
        assert_eq!(after_seek(plan,f32::NAN,180.,None,Duration::ZERO), None);
    }

    #[test]
    fn fast_seeks_collapse_to_last_destination_and_delay_scheduling_until_it_lands() {
        let mut seeks = Seeks::default();
        assert!(seeks.submit(Duration::from_secs(160)));
        assert!(!seeks.submit(Duration::from_secs(175)));
        assert!(!seeks.submit(Duration::from_secs(35)));
        assert_eq!(seeks.complete(true),Some(Duration::from_secs(35)));
        assert!(seeks.pending());
        assert!(seeks.elapsed().is_none());
        assert_eq!(seeks.complete(true),None);
        assert!(!seeks.pending());
        assert!(seeks.elapsed().is_some());
        assert!(seeks.submit(Duration::from_secs(120)));
        assert!(seeks.elapsed().is_none());
        assert_eq!(seeks.complete(false),None);
        assert!(!seeks.pending());
        assert!(seeks.elapsed().is_none());
    }

    #[test]
    fn dj_hands_over_the_bass_and_opens_incoming_treble() {
        let response = |incoming: bool, t: f32, hz: f32| {
            let mut s = Sweep::default();
            s.update(incoming, t, 48_000);
            let mut power = 0.;
            for frame in 0..9600 {
                let x = (std::f32::consts::TAU * hz * frame as f32 / 48000.).sin();
                let y = s.apply(0, x);
                assert_eq!(s.apply(1, 0.), 0.);
                if frame >= 4800 { power += y * y; }
            }
            (power / 4800.0_f32).sqrt()
        };
        assert!(response(false, 0.75, 50.) < response(false, 0.75, 4000.) * 0.25);
        assert!(response(true, 0.25, 8000.) < response(true, 0.25, 100.) * 0.25);
        assert!((response(true, 1., 8000.) - 0.5_f32.sqrt()).abs() < 0.001);
        let mut a = Sweep::default();
        let mut b = Sweep::default();
        for i in 0..=100 {
            let t = i as f32 / 100.;
            let left = a.update(true, t, 44100);
            let right = b.update(false, t, 44100);
            let power = left * left + right * right;
            assert!((0.88..=1.001).contains(&power));
            assert!(a.protect(left) + b.protect(right) <= 1.0001);
            assert!(a.protect(left * -1.5) + b.protect(right * -1.5) >= -1.0001);
        }
    }

    #[test]
    fn prepared_deck_waits_for_pcm_cue_and_brake_is_local_to_the_outgoing_tail() {
        use crate::dj::{End, Joined};
        let plan = FadeWindow { out: (1., 33.), fade_in: (0., 32.) };
        assert!(!due(plan,0.6));
        assert!(due(plan,0.7));
        assert!(!due(FadeWindow { fade_in: (0.,0.), ..plan },0.7));
        let pcm = || rodio::buffer::SamplesBuffer::new(
            ChannelCount::new(2).unwrap(), SampleRate::new(8_000).unwrap(),
            (0..(34 * 8000)).flat_map(|i| [0.4 * (i as f32 * std::f32::consts::TAU / 20.).sin(), 0.0]).collect::<Vec<_>>());
        let fall = FadeOut::default();
        let mut incoming = Joined::new(Faded::new(pcm(), Some((0.,32.)), FadeOut::default()).with_dj(true), Some(fall.cue()), End::default());
        let mut outgoing = Faded::new(pcm(),None,fall.clone());
        let control = FadeOut::default();
        let mut dry = Faded::new(pcm(),None,control.clone());
        fall.arm_dj(1.,33.,0.055);
        control.arm_dj(1.,33.,0.);
        let mut zeroes = [0;2];
        let mut last = [0.;2];
        let mut incoming_ref = Faded::new(pcm(), Some((0.,32.)), FadeOut::default()).with_dj(true);
        for i in 0..33 * 8000 {
            let x = outgoing.next().unwrap();
            let y = dry.next().unwrap();
            let z = incoming.next().unwrap();
            if i < 8000 {
                assert_eq!(z,0.);
            } else {
                assert_eq!(z,incoming_ref.next().unwrap());
                assert_eq!(incoming_ref.next(),Some(0.));
            }
            if i < 31 * 8000 { assert_eq!(x,y); }
            else {
                for (j,t) in [x,y].into_iter().enumerate() {
                    if last[j] <= 0. && t > 0. { zeroes[j] += 1; }
                    last[j] = t;
                }
            }
            assert_eq!(incoming.next(),Some(0.));
            assert_eq!(outgoing.next(),Some(0.));
            assert_eq!(dry.next(),Some(0.));
        }
        assert_eq!(outgoing.next(),None);
        assert!(zeroes[0] < zeroes[1] - 10, "{zeroes:?}");
        assert!(incoming.next().is_some());
    }

    #[test]
    fn both_players_pause_and_resume_together_and_cancelling_restores_dry_pcm() {
        use crate::dj::{End, Joined};
        let channels = ChannelCount::new(2).unwrap();
        let rate = SampleRate::new(44_100).unwrap();
        let (mixer, mut mix) = rodio::mixer::mixer(channels, rate);
        let a = rodio::Player::connect_new(&mixer);
        let b = rodio::Player::connect_new(&mixer);
        let signal = |c: usize| {
            let samples: Vec<_> = (0..44_100*6).flat_map(|i| {
                let mut frame = [0.,0.];
                frame[c] = (i as f32 * std::f32::consts::TAU / 32.).sin() * 0.4;
                frame
            }).collect();
            rodio::buffer::SamplesBuffer::new(channels, rate, samples)
        };
        let fall = FadeOut::default();
        let rise = FadeOut::default();
        fall.arm_dj(0.35,4.35,0.);
        a.append(Joined::new(Faded::new(signal(0),None,fall.clone()),None,End::default()));
        b.append(Joined::new(Faded::new(signal(1),Some((0.,4.)),rise.clone()).with_dj(true),Some(fall.cue()),End::default()));
        let mut read = |frames: usize| -> [f32;2] {
            let mut sum = [0.;2];
            for _ in 0..frames { for channel in &mut sum { *channel += mix.next().unwrap().abs(); } }
            sum.map(|s| s / frames as f32)
        };
        // Rodio starts the empty queues in mono for one device block.
        // Verify channel separation after the first layout negotiation.
        read(1024);
        assert_eq!(read(6976)[1],0.);
        read(90000);
        let levels = read(2200);
        assert!(levels.iter().all(|v| *v > 0.09), "{levels:?}");
        a.pause(); b.pause();
        read(4410);
        assert_eq!(read(22050),[0.,0.]);
        a.play(); b.play();
        read(4410);
        let resumed = read(2200);
        assert!(resumed.iter().zip(levels).all(|(a,b)| (a-b).abs() < 0.04));
        a.stop(); rise.cancel_in();
        read(4410);
        let dry = read(2200);
        assert_eq!(dry[0],0.);
        assert!((dry[1] - 0.254).abs() < 0.01);
    }

    #[test]
    fn dj_retimes_late_decoding_and_can_cancel_a_running_fade() {
        assert_eq!(anchor_out((115.,120.),117.5), (117.5,120.));
        assert_eq!(anchor_out((115.,120.),119.875), (119.875,120.));
        let control = FadeOut::default();
        let data = vec![0.4, -0.5, 0.25, -0.75];
        let pcm = rodio::buffer::SamplesBuffer::new(ChannelCount::new(2).unwrap(), SampleRate::new(44100).unwrap(), data);
        let mut next = Faded::new(pcm, Some((0.,4.)), control.clone()).with_dj(true);
        assert_eq!(next.next(), Some(0.));
        assert_eq!(next.next(), Some(0.));
        control.cancel_in();
        assert_eq!(next.collect::<Vec<_>>(), vec![0.25, -0.75]);
    }

    #[test]
    fn two_decks_actually_overlap_in_the_rodio_mixer_and_the_next_track_returns_to_dry() {
        use crate::dj::{End, Joined};
        let channels = ChannelCount::new(2).unwrap();
        let rate = SampleRate::new(16000).unwrap();
        let signal = |channel: usize, hz: f32| {
            let mut data = vec![0.; 3 * 16_000 * 2];
            for frame in 0_usize..(16_000 * 3) {
                data[frame * 2 + channel] = (std::f32::consts::TAU * hz * frame as f32 / 16000.).sin() * 0.6;
            }
            rodio::buffer::SamplesBuffer::new(channels, rate, data)
        };
        let (mixer, mut mix) = rodio::mixer::mixer(channels, rate);
        let fall = FadeOut::default();
        fall.arm_mix(0., 2., true);
        let old = Faded::new(signal(0_usize, 3000.), None, fall);
        let new = Faded::new(signal(1_usize, 100.), Some((0., 2.)), FadeOut::default()).with_dj(true);
        mixer.add(Joined::new(old, None, End::default()));
        mixer.add(Joined::new(new, None, End::default()));
        let samples: Vec<_> = mix.by_ref().take(3*16_000*2).collect();
        assert_eq!(samples.len(), 3*16_000*2);
        let mean = |start: usize, channel: usize| {
            samples[(2*start)..(2*start+3200)].chunks_exact(2).map(|p| p[channel].abs()).sum::<f32>() / 1600.
        };
        assert!(mean(0, 0) > 0.30 && mean(0, 1) < 0.025);
        assert!(mean(15200, 0) > 0.14 && mean(15200, 1) > 0.14);
        assert_eq!(mean(36000, 0), 0.);
        assert!(mean(36000, 1) > 0.35);
    }

    #[test]
    fn gain_follows_points() {
        assert_eq!(gain(5.0, None, None), 1.0);
        assert_eq!(gain(0.0, Some((0.0, 1.5)), None), 0.0);
        assert!((gain(1.5, Some((0.0, 1.5)), None) - 1.0).abs() < 1e-6);
        assert!((gain(118.2, None, Some((118.2, 123.2))) - 1.0).abs() < 1e-6);
        assert!(gain(123.2, None, Some((118.2, 123.2))).abs() < 1e-6);
        // Посередине оба трека звучат вполовину: вместе — как один.
        let middle = gain(0.75, Some((0.0, 1.5)), None);
        assert!((middle - 0.5).abs() < 1e-4, "{middle}");
        assert!((gain(0.3, Some((0.0, 1.5)), None) + gain(0.3, None, Some((0.0, 1.5))) - 1.0).abs() < 1e-4);
    }

    #[test]
    fn fade_out_point_survives_packing() {
        let fade = FadeOut::default();
        assert_eq!(fade.get(), None);
        fade.arm(118.2, 123.2);
        assert_eq!(fade.get(), Some((118.2, 123.2)));
        fade.arm(0.0, 0.0);
        assert_eq!(fade.get(), Some((0.0, 0.0)));
    }

    #[test]
    fn source_rises_and_ends_after_fade_out() {
        let fade = FadeOut::default();
        let sine = rodio::source::SineWave::new(441.0).take_duration(Duration::from_secs(3));
        let mut faded = Faded::new(sine, Some((0.0, 1.0)), fade.clone());
        let rate = faded.sample_rate().get() as f32;
        let first: Vec<f32> = faded.by_ref().take((rate * 0.1) as usize).collect();
        assert!(first.iter().all(|x| x.abs() <= 0.16), "первые 0,1 с ещё тихие");
        fade.arm(1.5, 2.0);
        let rest = faded.count() as f32;
        // Источник кончился на точке конца затухания, а не через 3 секунды.
        assert!((rest / rate - 1.9).abs() < 0.01, "{}", rest / rate);
    }

    fn close(a: f32, b: f32) -> bool {
        (a - b).abs() < 1e-4
    }

    fn assert_window(w: Option<FadeWindow>, out: (f32, f32), fade_in: (f32, f32)) {
        let w = w.expect("expected FadeWindow");
        assert!(
            close(w.out.0, out.0) && close(w.out.1, out.1) && close(w.fade_in.0, fade_in.0) && close(w.fade_in.1, fade_in.1),
            "got {w:?}, expected out={out:?} fade_in={fade_in:?}"
        );
    }

    #[test]
    fn plan_skips_short_and_spoken_and_uses_four_seconds_unmarked() {
        assert_eq!(plan(25.0, None, None, false, 180.0, None, None, false, false), None);
        assert_eq!(plan(180.0, None, None, true, 180.0, None, None, false, false), None);
        assert_eq!(plan(180.0, None, None, false, 20.0, None, None, false, false), None);
        assert_eq!(plan(180.0, None, None, false, 180.0, None, None, true, false), None);
        assert_window(plan(180.0, None, None, false, 200.0, None, None, false, false), (176.0, 180.0), (0.0, 4.0));
    }

    #[test]
    fn plan_matches_musical_endings_and_intros() {
        let cold_out = Some(FadeMarks { in_start: 0.0, in_stop: 0.2, out_start: 178.6, out_stop: 179.0 });
        let cold_in = Some(FadeMarks { in_start: 0.5, in_stop: 0.7, out_start: 196.0, out_stop: 200.0 });
        assert_window(plan(180.0, cold_out, None, false, 200.0, cold_in, None, false, false), (178.6, 179.0), (0.5, 0.9));

        let long_out = Some(FadeMarks { in_start: 0.0, in_stop: 0.5, out_start: 160.0, out_stop: 174.0 });
        assert_window(plan(180.0, long_out, None, false, 200.0, cold_in, None, false, false), (172.5, 174.0), (0.5, 1.0));

        let slow_in = Some(FadeMarks { in_start: 0.3, in_stop: 4.3, out_start: 196.0, out_stop: 200.0 });
        assert_window(plan(180.0, cold_out, None, false, 200.0, slow_in, None, false, false), (178.6, 179.0), (0.3, 1.7));

        let long_in = Some(FadeMarks { in_start: 0.2, in_stop: 8.2, out_start: 196.0, out_stop: 200.0 });
        assert_window(plan(180.0, long_out, None, false, 200.0, long_in, None, false, false), (168.0, 174.0), (0.2, 6.2));
    }

    #[test]
    fn plan_respects_mix_wave_and_anchor_out_advances_late_handoff() {
        let mix_a = Some(FadeMarks { in_start: 0.0, in_stop: 5.0, out_start: 185.0, out_stop: 195.0 });
        let mix_b = Some(FadeMarks { in_start: 3.0, in_stop: 11.0, out_start: 195.0, out_stop: 205.0 });
        assert_window(plan(200.0, None, mix_a, false, 210.0, None, mix_b, false, true), (185.0, 195.0), (3.0, 11.0));

        let mix_b_short = Some(FadeMarks { in_start: 2.0, in_stop: 2.3, out_start: 195.0, out_stop: 205.0 });
        assert_window(plan(200.0, None, mix_a, false, 210.0, None, mix_b_short, false, true), (185.0, 195.0), (2.0, 12.0));

        let (start, stop) = anchor_out((176.0, 180.0), 177.25);
        assert!(close(start, 177.25) && close(stop, 180.0));
        let (late_start, late_stop) = anchor_out((178.6, 179.0), 178.9);
        assert!(close(late_start, 178.9) && close(late_stop, 179.0));
    }
}
