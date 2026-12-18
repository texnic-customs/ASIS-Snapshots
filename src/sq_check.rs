//! Built-in reference for checking L, LC, C, RC and R before applying the live SQ profile.
use rodio::{ChannelCount, SampleRate, Source};
use std::sync::{Arc, atomic::{AtomicBool, Ordering}};
use std::time::Duration;

const RATE: usize = 48_000;
const STEP: usize = RATE * 2;
const SOUND: usize = STEP - RATE * 35 / 100;
const FADE: usize = RATE * 15 / 100;
const TITLES: [&str; 5] = [
    "L · Левое зеркало",
    "LC · Перед водителем",
    "C · Центр торпеды",
    "RC · Перед пассажиром",
    "R · Правое зеркало",
];
const FRAMES: usize = STEP * TITLES.len();

fn point(frame: usize) -> Option<usize> {
    (frame < FRAMES && frame % STEP < SOUND).then_some(frame / STEP)
}

pub(super) fn label(played: Duration) -> &'static str {
    // Use the reference player's media clock. A stalled output must not advance the label.
    let frame = played.as_micros().min(10_000_000) * RATE as u128 / 1_000_000;
    point(frame as usize).map_or("Пауза", |i| TITLES[i])
}

pub(super) struct Signal {
    running: Arc<AtomicBool>,
    period: [f32; 100],
    gains: [[f32; 2]; 5],
    frame: usize,
    right: Option<f32>,
}

impl Signal {
    pub(super) fn new(running: Arc<AtomicBool>) -> Self {
        // Same 480 Hz fundamental, harmonics and 7.85 dB offset as SqGenerator on Android.
        let period = std::array::from_fn(|i| {
            let a = i as f64 * (std::f64::consts::TAU / 100.);
            (0.44 * a.sin() + 0.21 * (2.*a).sin() + 0.10 * (3.*a).sin() + 0.05 * (5.*a).sin()) as f32
        });
        let ratio = 10f64.powf(-7.85 / 20.) as f32;
        let dominant = 1. / (1. + ratio * ratio).sqrt();
        let quiet = dominant * ratio;
        let centre = 1. / 2f32.sqrt();
        Self {
            running, period, frame: 0, right: None,
            gains: [[1., 0.], [dominant, quiet], [centre, centre], [quiet, dominant], [0., 1.]],
        }
    }

    fn stereo(&self, frame: usize) -> [f32; 2] {
        let Some(i) = point(frame) else { return [0.; 2] };
        let local = frame % STEP;
        let t = local.min(SOUND - 1 - local).min(FADE) as f32 / FADE as f32;
        let envelope = t*t*(3. - 2.*t);
        let sample = self.period[local % self.period.len()] * 0.05 * envelope;
        self.gains[i].map(|weight| weight * sample)
    }
}

impl Iterator for Signal {
    type Item = f32;
    fn next(&mut self) -> Option<f32> {
        if let Some(right) = self.right.take() { return Some(right) }
        if self.frame >= FRAMES || !self.running.load(Ordering::Acquire) { return None }
        let [left, right] = self.stereo(self.frame);
        self.right = Some(right);
        self.frame += 1;
        Some(left)
    }
}

impl Source for Signal {
    fn channels(&self) -> ChannelCount { ChannelCount::new(2).unwrap() }
    fn sample_rate(&self) -> SampleRate { SampleRate::new(RATE as u32).unwrap() }
    fn current_span_len(&self) -> Option<usize> {
        Some((FRAMES - self.frame) * 2 + usize::from(self.right.is_some()))
    }
    fn total_duration(&self) -> Option<Duration> { Some(Duration::from_secs((FRAMES / RATE) as u64)) }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn five_positions_have_equal_power_quiet_edges_and_silent_gaps() {
        let mut signal = Signal::new(Arc::new(AtomicBool::new(true)));
        assert_eq!(signal.total_duration(), Some(Duration::from_secs(10)));
        let mut powers = [[0f64; 2]; 5];
        for (i, energy) in powers.iter_mut().enumerate() {
            let start = (i * 2000) as u64;
            assert_eq!(label(Duration::from_millis(start)), TITLES[i]);
            assert_eq!(label(Duration::from_millis(start + 1649)), TITLES[i]);
            assert_eq!(label(Duration::from_millis(start + 1650)), "Пауза");
            assert_eq!(label(Duration::from_millis(start + 1999)), "Пауза");
            for frame in 0..STEP {
                for channel in energy.iter_mut() {
                    let sample = signal.next().unwrap();
                    assert!(sample.abs() <= 0.04);
                    if frame == 0 || frame >= SOUND - 1 { assert_eq!(sample, 0.) }
                    if frame < 100 || frame >= SOUND - 100 { assert!(sample.abs() < 0.00003) }
                    *channel += f64::from(sample).powi(2);
                }
            }
        }
        assert_eq!(signal.next(), None);
        assert_eq!(powers[0][1], 0.);
        assert_eq!(powers[4][0], 0.);
        assert!(powers[0][0] > 1.);
        for [l, r] in powers {
            assert!((l+r-powers[0][0]).abs() < 1e-5);
        }
        for (i, expected_db) in [(1, 7.85), (2, 0.), (3, -7.85)] {
            let db = 10. * (powers[i][0] / powers[i][1]).log10();
            assert!((db-expected_db).abs() < 0.0001);
        }
    }

    #[test]
    fn disconnect_ends_check_at_a_stereo_boundary() {
        let running = Arc::new(AtomicBool::new(true));
        let mut signal = Signal::new(running.clone());
        assert!(signal.next().is_some());
        running.store(false, Ordering::Release);
        assert_eq!(signal.next(), Some(0.));
        assert_eq!(signal.next(), None);
    }
}
