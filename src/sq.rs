//! SQ pan with five calibrated anchors and a fractional per-channel delay.
use rodio::{source::SeekError, ChannelCount, SampleRate, Source};
use std::{
    fs::File,
    io::{BufReader, Read, Seek, SeekFrom},
    path::Path,
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};

pub type Control = Arc<SceneControl>;
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
pub struct Adjustment {
    // 0 is untouched stereo. 1..=2001 covers L..R, with C at 1001.
    pub position: u16,
    pub delay: i16,
    // Independent output attenuation in tenths of a decibel. Zero means unity.
    pub trim: [u8; 2],
}
impl Adjustment {
    pub const MAX_TRIM: u8 = 120;

    fn packed(self) -> u64 {
        self.position as u64
            | ((self.delay as u16 as u64) << 16)
            | ((self.trim[0] as u64) << 32)
            | ((self.trim[1] as u64) << 40)
    }
    fn unpack(v: u64) -> Self {
        let out = Self {
            position: v as u16,
            delay: (v >> 16) as i16,
            trim: [(v >> 32) as u8, (v >> 40) as u8],
        };
        if out.position > 2001
            || !(-1000..=1000).contains(&out.delay)
            || out.trim.iter().any(|&n| n > Self::MAX_TRIM)
        {
            Self::default()
        } else {
            out
        }
    }
    fn record(self) -> [u8; 8] {
        let mut bytes = self.packed().to_le_bytes();
        bytes[6..].copy_from_slice(b"S2");
        bytes
    }
    fn from_record(raw: &[u8]) -> Option<Self> {
        // Four-byte records predate output trims. Do not rewrite until explicitly saved.
        let mut bytes = [0u8; 8];
        match raw.len() {
            4 => bytes[..4].copy_from_slice(raw),
            8 if &raw[6..] == b"S2" => bytes[..6].copy_from_slice(&raw[..6]),
            _ => return None,
        }
        let packed = u64::from_le_bytes(bytes);
        let scene = Self::unpack(packed);
        (scene.packed() == packed).then_some(scene)
    }
    pub fn slider(self) -> u16 {
        if self.position == 0 {
            1001
        } else {
            self.position
        }
    }
}
#[derive(Default)]
struct Route {
    user: Option<String>,
    output: Option<String>,
    epoch: u64,
    saved: Adjustment,
    #[cfg(test)]
    test_root: Option<std::path::PathBuf>,
}
impl Route {
    fn file(&self) -> Option<std::path::PathBuf> {
        let uid = self.user.as_deref()?;
        let id = self.output.as_deref()?;
        let hash = crate::library::checksum(format!("sq1\0{uid}\0{id}").as_bytes());
        #[cfg(test)]
        if let Some(root) = &self.test_root {
            return Some(root.join(format!("sq-{hash}.bin")));
        }
        Some(crate::api::data_dir().join(format!("sq-{hash}.bin")))
    }
}
#[derive(Default)]
pub struct SceneControl {
    current: AtomicU64,
    route: Mutex<Route>,
}
impl SceneControl {
    pub fn get(&self) -> Adjustment {
        Adjustment::unpack(self.current.load(Ordering::Acquire))
    }
    fn load(&self, route: &mut Route) {
        self.current.store(0, Ordering::Release);
        route.epoch = route.epoch.wrapping_add(1);
        route.saved = route
            .file()
            .and_then(|path| {
                let mut buf = [0; 8];
                let mut f = File::open(path).ok()?;
                let len = usize::try_from(f.metadata().ok()?.len()).ok()?;
                let data = buf.get_mut(..len)?;
                f.read_exact(data).ok()?;
                Adjustment::from_record(data)
            })
            .unwrap_or_default();
        self.current.store(route.saved.packed(), Ordering::Release);
    }
    pub fn bind(&self, user: Option<&str>) {
        let mut r = self.route.lock().unwrap();
        if r.user.as_deref() != user {
            r.user = user.map(str::to_owned);
            self.load(&mut r);
        }
    }
    pub fn output(&self, id: &str) {
        let mut r = self.route.lock().unwrap();
        if r.output.as_deref() != Some(id) {
            r.output = Some(id.to_owned());
            self.load(&mut r);
        }
    }
    pub fn status(&self) -> (u64, Adjustment, Adjustment) {
        let r = self.route.lock().unwrap();
        (r.epoch, self.get(), r.saved)
    }
    pub fn adjust(&self, epoch: u64, next: Adjustment, save: bool) -> bool {
        let mut r = self.route.lock().unwrap();
        if epoch != r.epoch || r.user.is_none() || next != Adjustment::unpack(next.packed()) {
            return false;
        }
        if save {
            let Some(path) = r.file() else { return false };
            let temp = path.with_extension("tmp");
            if std::fs::write(&temp, next.record())
                .and_then(|_| std::fs::rename(temp, path))
                .is_err()
            {
                return false;
            }
            r.saved = next;
        }
        self.current.store(next.packed(), Ordering::Release);
        true
    }
}
const QUIET: f32 = 0.405041;
pub fn matrix(position: u16) -> [f32; 4] {
    if !(1..=2001).contains(&position) {
        return [1., 0., 0., 1.];
    }
    let points = [(1., 0.), (1., QUIET), (1., 1.), (QUIET, 1.), (0., 1.)];
    let index = ((position - 1) / 500) as usize;
    let t = ((position - 1) % 500) as f32 / 500.;
    let (a, b) = points[index];
    let (x, y) = points[(index + 1).min(4)];
    let l = (a + (x - a) * t) * 0.5;
    let r = (b + (y - b) * t) * 0.5;
    [l, l, r, r]
}

// The table is initialized when a source is constructed. The audio thread
// reads only fixed gains and updates each ramp independently of pan and delay.
static LEVELS: std::sync::LazyLock<[f32; 121]> =
    std::sync::LazyLock::new(|| std::array::from_fn(|i| 10f32.powf(-(i as f32) / 200.0)));

#[derive(Clone, Copy)]
struct Level {
    value: f32,
    target: f32,
    left: u32,
}
impl Level {
    fn new(trim: u8) -> Self {
        let value = LEVELS[trim as usize];
        Self {
            value,
            target: value,
            left: 0,
        }
    }
    fn set(&mut self, trim: u8, frames: u32) {
        self.target = LEVELS[trim as usize];
        self.left = frames;
    }
    fn apply(&mut self, v: f32) -> f32 {
        if self.left != 0 {
            self.value += (self.target - self.value) / self.left as f32;
            self.left -= 1;
        }
        v * self.value
    }
}

pub struct Pan<S> {
    input: S,
    control: Control,
    current: Adjustment,
    gains: [f32; 4],
    levels: [Level; 2],
    target: [f32; 4],
    remaining: u32,
    right: Option<f32>,
    ring: Vec<[f32; 2]>,
    cursor: usize,
    delay: f32,
    rate: f32,
}
impl<S: Source> Pan<S> {
    pub fn new(input: S, control: Control) -> Self {
        let current = control.get();
        let gains = matrix(current.position);
        let rate = input.sample_rate().get() as f32;
        Self {
            input,
            control,
            current,
            gains,
            levels: current.trim.map(Level::new),
            target: gains,
            remaining: 0,
            right: None,
            ring: vec![[0.; 2]; (rate / 100.) as usize + 3],
            cursor: 0,
            delay: current.delay as f32,
            rate,
        }
    }
    fn delayed(&self, channel: usize, ticks: f32) -> f32 {
        let samples = ticks * self.rate / 100000.;
        let whole = samples as usize;
        let a = (self.cursor + self.ring.len() - whole) % self.ring.len();
        let b = if a == 0 { self.ring.len() - 1 } else { a - 1 };
        let now = self.ring[a][channel];
        now + (self.ring[b][channel] - now) * (samples - whole as f32)
    }
}
impl<S: Source> Iterator for Pan<S> {
    type Item = f32;
    fn next(&mut self) -> Option<f32> {
        if let Some(r) = self.right.take() {
            return Some(r);
        }
        let channels = self.input.channels().get();
        let left = self.input.next()?;
        if channels > 2 {
            return Some(left);
        }
        let right = if channels == 1 {
            left
        } else {
            self.input.next()?
        };
        let next = self.control.get();
        if self.current != next {
            let frames = (self.rate as u32 / 25).max(1);
            if self.current.position != next.position || self.current.delay != next.delay {
                self.target = matrix(next.position);
                self.remaining = frames;
            }
            for i in 0..2 {
                if self.current.trim[i] != next.trim[i] {
                    self.levels[i].set(next.trim[i], frames);
                }
            }
            self.current = next;
        }
        if self.remaining > 0 {
            for (gain, to) in self.gains.iter_mut().zip(self.target) {
                *gain += (to - *gain) / self.remaining as f32;
            }
            self.delay += (self.current.delay as f32 - self.delay) / self.remaining as f32;
            self.remaining -= 1;
        }
        let [a, b, c, d] = self.gains;
        let (mut l, mut r) = (a * left + b * right, c * left + d * right);
        self.ring[self.cursor] = [l, r];
        if self.delay < 0. {
            l = self.delayed(0, -self.delay)
        }
        if self.delay > 0. {
            r = self.delayed(1, self.delay)
        }
        self.cursor += 1;
        if self.cursor == self.ring.len() {
            self.cursor = 0;
        }
        self.right = Some(self.levels[1].apply(r));
        Some(self.levels[0].apply(l))
    }
}
impl<S: Source> Source for Pan<S> {
    fn channels(&self) -> ChannelCount {
        self.input.channels().max(ChannelCount::new(2).unwrap())
    }
    fn sample_rate(&self) -> SampleRate {
        self.input.sample_rate()
    }
    fn current_span_len(&self) -> Option<usize> {
        self.input.current_span_len().map(|n| {
            let samples = if self.input.channels().get() == 1 {
                n.saturating_mul(2)
            } else {
                n
            };
            samples.saturating_add(self.right.is_some() as usize)
        })
    }
    fn total_duration(&self) -> Option<Duration> {
        self.input.total_duration()
    }
    fn try_seek(&mut self, pos: Duration) -> Result<(), SeekError> {
        self.right = None;
        self.ring.fill([0.; 2]);
        self.cursor = 0;
        self.input.try_seek(pos)
    }
}

// Local reference reader for the user's PCM16 WAV set. Skip unknown RIFF chunks including LIST.
pub struct Pcm {
    file: BufReader<File>,
    rate: SampleRate,
    channels: ChannelCount,
    left: usize,
    duration: Duration,
}
impl Pcm {
    pub fn open(path: &Path) -> Result<Self, String> {
        Self::from_file(File::open(path).map_err(|_| "Файл недоступен")?)
    }
    pub fn from_file(file: File) -> Result<Self, String> {
        let mut f = BufReader::new(file);
        let bad = "Нужен файл WAV PCM 16 бит, моно или стерео";
        let mut buf = [0u8; 16];
        f.read_exact(&mut buf[..12]).map_err(|_| bad)?;
        if &buf[..4] != b"RIFF" || &buf[8..12] != b"WAVE" {
            return Err(bad.into());
        }
        let mut spec = None;
        for _ in 0..128 {
            f.read_exact(&mut buf[..8]).map_err(|_| bad)?;
            let size = u32::from_le_bytes(buf[4..8].try_into().unwrap()) as i64;
            let skip = size + size % 2;
            match &buf[..4] {
                b"fmt " if size >= 16 => {
                    f.read_exact(&mut buf).map_err(|_| bad)?;
                    let rate = u32::from_le_bytes(buf[4..8].try_into().unwrap());
                    let ch = u16::from_le_bytes([buf[2], buf[3]]);
                    if !matches!(&buf[..2], [1, 0])
                        || buf[14..16] != [16, 0]
                        || !(1..=2).contains(&ch)
                        || !(8000..=384000).contains(&rate)
                    {
                        return Err(bad.into());
                    }
                    spec = Some((ch, rate));
                    f.seek(SeekFrom::Current(skip - 16)).map_err(|_| bad)?;
                }
                b"data" => {
                    let (ch, hz) = spec.ok_or(bad)?;
                    if size == 0 || size % (2 * ch as i64) != 0 {
                        return Err(bad.into());
                    }
                    let duration =
                        Duration::from_secs_f64(size as f64 / (2. * ch as f64 * hz as f64));
                    return Ok(Self {
                        file: f,
                        rate: SampleRate::new(hz).unwrap(),
                        channels: ChannelCount::new(ch).unwrap(),
                        left: size as usize / 2,
                        duration,
                    });
                }
                _ => {
                    f.seek(SeekFrom::Current(skip)).map_err(|_| bad)?;
                }
            }
        }
        Err(bad.into())
    }
}
impl Iterator for Pcm {
    type Item = f32;
    fn next(&mut self) -> Option<f32> {
        if self.left == 0 {
            return None;
        }
        let mut bytes = [0u8; 2];
        self.file.read_exact(&mut bytes).ok()?;
        self.left -= 1;
        Some(i16::from_le_bytes(bytes) as f32 / 32768.)
    }
}
impl Source for Pcm {
    fn channels(&self) -> ChannelCount {
        self.channels
    }
    fn sample_rate(&self) -> SampleRate {
        self.rate
    }
    fn current_span_len(&self) -> Option<usize> {
        Some(self.left)
    }
    fn total_duration(&self) -> Option<Duration> {
        Some(self.duration)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn stereo_preserved_and_five_positions() {
        for p in 0..6 {
            let source = rodio::buffer::SamplesBuffer::new(
                ChannelCount::new(2).unwrap(),
                SampleRate::new(44100).unwrap(),
                vec![0.4, 0.8],
            );
            let control = Control::default();
            let position = if p == 0 { 0 } else { (p - 1) * 500 + 1 };
            control.current.store(position as u64, Ordering::Release);
            let samples: Vec<_> = Pan::new(source, control).collect();
            let (l, r) = [
                (0.4, 0.8),
                (0.6, 0.),
                (0.6, 0.6 * QUIET),
                (0.6, 0.6),
                (0.6 * QUIET, 0.6),
                (0., 0.6),
            ][p as usize];
            assert!((samples[0] - l).abs() < 0.00001 && (samples[1] - r).abs() < 0.00001);
        }
        assert!((20. * QUIET.log10() + 7.85).abs() < 0.01);
    }

    #[test]
    fn stereo_trims_have_no_crosstalk_or_time_shift() {
        for side in 0..2 {
            for n in 0..=120 {
                let mut trim = [0, 0];
                trim[side] = n;
                let control = Control::default();
                let value = Adjustment {
                    trim,
                    ..Default::default()
                };
                control.current.store(value.packed(), Ordering::Release);
                let input = vec![0.6, 0., 0., -0.4, 1., -1., 0., 0.];
                let source = rodio::buffer::SamplesBuffer::new(
                    ChannelCount::new(2).unwrap(),
                    SampleRate::new(48000).unwrap(),
                    input.clone(),
                );
                let out: Vec<_> = Pan::new(source, control).collect();
                assert_eq!(out.len(), input.len());
                let factor = 10f64.powf(-(n as f64) / 200.) as f32;
                for (i, (a, b)) in input.into_iter().zip(out).enumerate() {
                    if i % 2 == side {
                        assert!((b - a * factor).abs() < 0.000001);
                        assert!(b.abs() <= a.abs());
                    } else {
                        assert_eq!(a, b);
                    }
                }
            }
        }
    }
    #[test]
    fn output_trim_is_after_position_and_fractional_delay() {
        let input = vec![1., 0.5, 0., 0., 0., 0., 0., 0.];
        for position in [0, 1, 501, 755, 1001, 1501, 2001] {
            for delay in [-1, 1] {
                let render = |trim: [u8; 2]| {
                    let control = Control::default();
                    control.current.store(
                        Adjustment {
                            position,
                            delay,
                            trim,
                        }
                        .packed(),
                        Ordering::Release,
                    );
                    let input = rodio::buffer::SamplesBuffer::new(
                        ChannelCount::new(2).unwrap(),
                        SampleRate::new(44100).unwrap(),
                        input.clone(),
                    );
                    Pan::new(input, control).collect::<Vec<_>>()
                };
                let original = render([0, 0]);
                let adjusted = render([60, 120]);
                for (i, (a, b)) in original.iter().zip(adjusted).enumerate() {
                    let gain = if i % 2 == 0 { 0.5011872 } else { 0.25118864 };
                    assert!((b - a * gain).abs() < 0.000001);
                }
            }
        }
    }
    #[test]
    fn changing_one_trim_keeps_other_channel_and_pan_intact() {
        let input = rodio::buffer::SamplesBuffer::new(
            ChannelCount::new(2).unwrap(),
            SampleRate::new(48000).unwrap(),
            vec![1.; 12000],
        );
        let c = Control::default();
        let mut audio = Pan::new(input, c.clone());
        let mut prev = 1.;
        for step in 0..4800 {
            if [0, 240, 453, 810].contains(&step) {
                let n = match step {
                    240 => 10,
                    453 => 95,
                    _ => 120,
                };
                c.current.store(
                    Adjustment {
                        trim: [n, 0],
                        ..Default::default()
                    }
                    .packed(),
                    Ordering::Release,
                );
            }
            let l = audio.next().unwrap();
            assert!((l - prev).abs() < 0.001);
            assert_eq!(audio.next().unwrap(), 1.);
            prev = l;
        }
        assert!((prev - 0.25118864).abs() < 0.000001);
    }
    #[test]
    fn old_scene_files_have_unity_levels_and_damaged_records_fail_closed() {
        let legacy = [0xf5, 0x01, 0xff, 0xff];
        let original = Adjustment {
            position: 501,
            delay: -1,
            trim: [0, 0],
        };
        assert_eq!(Adjustment::from_record(&legacy), Some(original));
        let mut rec = original.record();
        rec[4] = 121;
        assert!(Adjustment::from_record(&rec).is_none());
        rec[4] = 1;
        rec[7] = 0;
        assert!(Adjustment::from_record(&rec).is_none());
        assert!(Adjustment::from_record(&rec[..6]).is_none());
        assert!(Adjustment::from_record(&[0xff; 4]).is_none());
    }
    #[test]
    fn fine_motion_and_delay_impulses() {
        let mut before = matrix(1);
        for p in 1..=2001 {
            let m = matrix(p);
            assert!(m[0] <= before[0] && m[2] >= before[2]);
            assert!((m[0] - before[0]).abs() < 0.001 && (m[2] - before[2]).abs() < 0.001);
            before = m;
        }
        for rate in [44100, 48000, 96000] {
            for delay in [-1000, -1, 1, 1000] {
                let control = Control::default();
                control.current.store(
                    Adjustment {
                        position: 0,
                        delay,
                        trim: [0, 0],
                    }
                    .packed(),
                    Ordering::Release,
                );
                let mut samples = vec![0.; (rate as usize / 100 + 4) * 2];
                samples[0] = 1.;
                samples[1] = 1.;
                let input = rodio::buffer::SamplesBuffer::new(
                    ChannelCount::new(2).unwrap(),
                    SampleRate::new(rate).unwrap(),
                    samples,
                );
                let out = Pan::new(input, control).collect::<Vec<_>>();
                let channel = (delay > 0) as usize;
                assert_eq!(out[1 - channel], 1.);
                let offset: f32 = out
                    .chunks_exact(2)
                    .enumerate()
                    .map(|(i, s)| i as f32 * s[channel])
                    .sum();
                assert!((offset - rate as f32 * delay.abs() as f32 / 100000.).abs() < 0.0001);
            }
        }
    }
    #[test]
    fn restart_restores_only_the_same_user_and_output() {
        let root = std::env::temp_dir().join(format!(
            "asis-sq-{}-{}",
            std::process::id(),
            crate::random_seed()
        ));
        std::fs::create_dir(&root).unwrap();
        let create = || {
            let control = Control::default();
            control.route.lock().unwrap().test_root = Some(root.clone());
            control.output("speaker");
            control.bind(Some("fixture"));
            control
        };
        let scene = Adjustment {
            position: 1002,
            delay: -1,
            trim: [1, 63],
        };
        let a = create();
        assert!(a.adjust(a.status().0, scene, true));
        drop(a);
        let b = create();
        assert_eq!(b.get(), scene);
        b.output("headset");
        assert_eq!(b.get(), Adjustment::default());
        b.output("speaker");
        assert_eq!(b.get(), scene);
        b.bind(Some("different"));
        assert_eq!(b.get(), Adjustment::default());
        b.bind(Some("fixture"));
        assert_eq!(b.get(), scene);
        assert!(b.adjust(b.status().0, Adjustment::default(), true));
        assert_eq!(create().get(), Adjustment::default());
        let path = b.route.lock().unwrap().file().unwrap();
        std::fs::remove_file(path).unwrap();
        std::fs::remove_dir(root).unwrap();
    }
    #[test]
    fn guarded_route_and_stale_edit() {
        let c = Control::default();
        c.output("mock-speaker");
        let next = Adjustment {
            position: 250,
            delay: -3,
            trim: [17, 0],
        };
        assert!(!c.adjust(c.status().0, next, false));
        c.bind(Some("fixture"));
        let old = c.status().0;
        assert!(c.adjust(old, next, false));
        assert_eq!(c.get(), next);
        c.output("mock-buds");
        assert!(!c.adjust(old, next, true));
        assert_eq!(c.get(), Adjustment::default());
        c.bind(None);
        assert!(!c.adjust(c.status().0, next, false));
    }
    #[test]
    fn wav_references() {
        let Some(root) = std::env::var_os("ASIS_TEST_AUDIO") else {
            return;
        };
        let mut count = 0;
        for path in std::fs::read_dir(root).unwrap().flatten().map(|e| e.path()) {
            if path
                .extension()
                .unwrap_or_default()
                .eq_ignore_ascii_case("wav")
            {
                let mut pcm = Pcm::open(&path).unwrap();
                assert!(pcm.next().is_some());
                count += 1;
            }
        }
        assert!(count > 0);
    }
}
