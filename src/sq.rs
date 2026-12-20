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
    // Independent LC/RC steering amounts, negative left and positive right.
    pub shift: [i16; 2],
}
impl Adjustment {
    // 0x800 distinguishes stereo attenuation from legacy mono calibration points.
    pub fn balance(self) -> i16 {
        if self.position >= 0x800 { self.position as i16 - 0x800 - 100 } else { 0 }
    }
    fn with_balance(mut self, percent: i16) -> Self {
        self.position = if percent == 0 { 0 } else { (0x800 + 100 + percent) as u16 };
        self
    }
    pub const MAX_TRIM: u8 = 120;

    pub const MAX_SHIFT: i16 = 300;

    // Live, single atomic snapshot: position 12, delay 16, trims 8+8, shifts 10+10.
    // Persistent profiles are JSON. Legacy binary records keep their own layout.
    fn packed(self) -> u64 {
        self.position as u64
            | ((self.delay as u16 as u64) << 12)
            | ((self.trim[0] as u64) << 28)
            | ((self.trim[1] as u64) << 36)
            | ((self.shift[0] as u64 & 0x3ff) << 44)
            | ((self.shift[1] as u64 & 0x3ff) << 54)
    }
    fn valid(self) -> bool {
        (self.position <= 2001 || (0x800..=0x8c8).contains(&self.position)) && (-1000..=1000).contains(&self.delay)
            && self.shift.iter().all(|n| (-Self::MAX_SHIFT..=Self::MAX_SHIFT).contains(n))
            && self.trim.iter().all(|&n| n <= Self::MAX_TRIM)
    }
    fn unpack(v: u64) -> Self {
        let signed10 = |bits: u64| ((bits as i16) << 6) >> 6;
        let out = Self {
            position: (v & 0xfff) as u16,
            delay: (v >> 12) as i16,
            trim: [(v >> 28) as u8, (v >> 36) as u8],
            shift: [signed10(v >> 44), signed10(v >> 54)],
        };
        if out.valid() { out } else { Self::default() }
    }
    #[cfg(test)]
    fn record(self) -> [u8; 8] {
        let [a,b] = self.position.to_le_bytes();
        let [c,d] = self.delay.to_le_bytes();
        [a,b,c,d,self.trim[0],self.trim[1],b'S',b'2']
    }
    fn from_record(raw: &[u8]) -> Option<Self> {
        let trim = match raw {
            [_,_,_,_] => [0,0],
            [_,_,_,_,l,r,b'S',b'2'] => [*l,*r],
            _ => return None,
        };
        let scene = Self {
            position: u16::from_le_bytes([raw[0],raw[1]]),
            delay: i16::from_le_bytes([raw[2],raw[3]]),
            trim, shift: [0,0],
        };
        (scene.position <= 2001 && scene.valid()).then_some(scene)
    }
    pub fn slider(self) -> u16 {
        if self.position == 0 {
            1001
        } else {
            self.position
        }
    }
}
mod profiles;
mod images;
pub use profiles::{Command, SceneControl};
const QUIET: f32 = 0.405041;
pub fn matrix(position: u16) -> [f32; 4] {
    if (0x800..=0x8c8).contains(&position) {
        let percent = position as i16 - 0x800 - 100;
        let s = percent.abs() as f32 / 50.;
        let gain = if s <= 1. { 1. + (QUIET - 1.) * s } else { QUIET * (2. - s) };
        return if percent < 0 { [1.,0.,0.,gain] } else { [gain,0.,0.,1.] }
    }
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
    images: Box<images::Images>,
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
            images:Box::new(images::Images::new(rate)),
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
        let shift=if channels==2 && (next.position==0 || next.position>=0x800) { next.shift } else { [0, 0] };
        let [left,right] = self.images.apply([left,right],shift);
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
        self.images.clear();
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
    fn simultaneous_images_affect_only_selected_pan_in_separated_bands() {
        // Independent tones on all five panning positions at once. Project
        // the actual Pan output back onto each dry tone, not the internal mask.
        let weights=[(1.,0.), (1.,QUIET), (1.,1.), (QUIET,1.), (0.,1.)];
        let tone=|i:usize,k:usize| {
            let cycles=[3.25, 9.5, 17.25, 26.75, 39.5][k] * (i%2048) as f64/512.;
            (std::f64::consts::TAU*cycles).sin() as f32
        };
        let mut data=Vec::new();
        for i in 0..16384 {
            let (mut l,mut r)=(0.,0.);
            for (k,(a,b)) in weights.iter().enumerate() {
                let x=0.09*tone(i,k); l+=a*x; r+=b*x;
            }
            data.extend_from_slice(&[l,r]);
        }
        for shift in [[0,0],[60,0],[0,-60],[60,-60],[-60,60],[300,-300],[-300,300]] {
            let control=Control::default();
            let adj=Adjustment{shift,..Default::default()};
            assert_eq!(Adjustment::unpack(adj.packed()),adj);
            control.current.store(adj.packed(), Ordering::Release);
            let src=rodio::buffer::SamplesBuffer::new(
                ChannelCount::new(2).unwrap(), SampleRate::new(48000).unwrap(),data.clone());
            let out:Vec<_>=Pan::new(src,control).collect();
            if shift==[0,0] {assert_eq!(out,data);continue}
            let mut projection=[0.;5];
            for i in 8192..16384 {
                let j=i-512;
                let dl=out[2*i]-data[2*j];
                let dr=out[2*i+1]-data[2*j+1];
                assert!((dl+dr).abs()<1e-6);
                for (k,v) in projection.iter_mut().enumerate(){*v+=dr*tone(j,k);}
            }
            for (k,s) in [0,shift[0],0,shift[1],0].iter().enumerate(){
                let d=projection[k]/4096./0.09;
                let expected = match (*s,k) {
                    (300,1) => (1.-QUIET)*0.5,
                    (-300,3) => -(1.-QUIET)*0.5,
                    (-300,1) => -QUIET,
                    (300,3) => QUIET,
                    _ => 0.00075*(*s as f32)*(1.+QUIET),
                };
                assert!((d-expected).abs()<0.003,"{shift:?} k={k} d={d}");
            }
        }
    }

    #[test]
    fn image_shifts_preserve_mono_polarity_and_reset_restores_unity() {
        let mono:Vec<_>=(0..8192).flat_map(|i|{
            let sample=(i as f32*0.171).sin()*0.22;
            [sample,sample]
        }).collect();
        let c=Control::default();
        for shift in [[100,-100],[-100,100],[0,0]] {
            c.current.store(Adjustment{shift,..Default::default()}.packed(),Ordering::Release);
            let src=rodio::buffer::SamplesBuffer::new(
                ChannelCount::new(2).unwrap(),SampleRate::new(48000).unwrap(),mono.clone());
            let rendered:Vec<_>=Pan::new(src,c.clone()).collect();
            if shift==[0,0]{assert_eq!(rendered,mono);continue}
            for i in 4096..8192 {
                let expected=mono[(i-512)*2];
                for sample in &rendered[2*i..2*i+2] {
                    assert!((*sample-expected).abs()<0.0001);
                }
            }
        }
    }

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
                            shift: [0, 0],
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
    fn extended_shifts_do_not_overlap_position_delay_or_trim() {
        for n in -300..=300 {
            let a = Adjustment {position:2001, delay:-999, trim:[120,97], shift:[n,-n]};
            assert_eq!(Adjustment::unpack(a.packed()),a);
        }
        let a = Adjustment {shift:[301,0], ..Default::default()};
        assert_eq!(Adjustment::unpack(a.packed()),Adjustment::default());
    }
    #[test]
    fn old_scene_files_have_unity_levels_and_damaged_records_fail_closed() {
        let legacy = [0xf5, 0x01, 0xff, 0xff];
        let original = Adjustment {
            position: 501,
            delay: -1,
            trim: [0, 0],
            shift: [0, 0],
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
                        shift: [0, 0],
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
            position: 0,
            delay: -1,
            trim: [1, 63],
            shift: [0, 0],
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
        let path = b.route.lock().unwrap().bank_file().unwrap();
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
            shift: [0, 0],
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
