//! A mono phantom image in five calibrated positions. Original bypass preserves stereo.
use std::{io::{Read,Seek,SeekFrom,BufReader},fs::File,path::Path,sync::{Arc,atomic::{AtomicU8,Ordering}},time::Duration};
use rodio::{Source,ChannelCount,SampleRate,source::SeekError};

pub type Control = Arc<AtomicU8>;
const QUIET: f32 = 0.405041; // -7.85 dB
pub fn matrix(position: u8) -> [f32; 4] {
    let (a, b) = match position {
        1 => (1., 0.), 2 => (1., QUIET), 3 => (1., 1.), 4 => (QUIET, 1.), 5 => (0., 1.),
        _ => return [1.,0.,0.,1.],
    };
    [a*0.5,a*0.5,b*0.5,b*0.5]
}

pub struct Pan<S> {
    input: S, control: Control, current: u8, gains: [f32;4], target: [f32;4],
    remaining: u32, right: Option<f32>,
}
impl<S> Pan<S> {
    pub fn new(input: S, control: Control) -> Self {
        let current = control.load(Ordering::Relaxed);
        let gains = matrix(current);
        Self { input, control, current, gains, target: gains, remaining: 0, right: None }
    }
}
impl<S: Source> Iterator for Pan<S> {
    type Item = f32;
    fn next(&mut self) -> Option<f32> {
        if let Some(r) = self.right.take() { return Some(r); }
        let channels = self.input.channels().get();
        let left = self.input.next()?;
        if channels > 2 { return Some(left); }
        let right = if channels == 1 { left } else { self.input.next()? };
        let pos = self.control.load(Ordering::Relaxed);
        if self.current != pos {
            self.current = pos;
            self.target = matrix(pos);
            self.remaining = (self.input.sample_rate().get() / 80).max(1);
        }
        if self.remaining > 0 {
            for (gain, to) in self.gains.iter_mut().zip(self.target) {
                *gain += (to - *gain) / self.remaining as f32;
            }
            self.remaining -= 1;
        }
        let [a,b,c,d] = self.gains;
        self.right = Some(c*left + d*right);
        Some(a*left + b*right)
    }
}
impl<S: Source> Source for Pan<S> {
    fn channels(&self) -> ChannelCount { self.input.channels().max(ChannelCount::new(2).unwrap()) }
    fn sample_rate(&self) -> SampleRate { self.input.sample_rate() }
    fn current_span_len(&self) -> Option<usize> {
        self.input.current_span_len().map(|n| {
            let samples = if self.input.channels().get()==1 { n.saturating_mul(2) } else { n };
            samples.saturating_add(self.right.is_some() as usize)
        })
    }
    fn total_duration(&self) -> Option<Duration> { self.input.total_duration() }
    fn try_seek(&mut self, pos: Duration) -> Result<(),SeekError> { self.right = None; self.input.try_seek(pos) }
}

// Local reference reader for the user's PCM16 WAV set. Skip unknown RIFF chunks including LIST.
pub struct Pcm {
    file: BufReader<File>, rate: SampleRate, channels: ChannelCount, left: usize, duration: Duration,
}
impl Pcm {
    pub fn open(path:&Path) -> Result<Self,String> {
        Self::from_file(File::open(path).map_err(|_| "Файл недоступен")?)
    }
    pub fn from_file(file:File) -> Result<Self,String> {
        let mut f = BufReader::new(file);
        let bad = "Нужен файл WAV PCM 16 бит, моно или стерео";
        let mut buf = [0u8;16];
        f.read_exact(&mut buf[..12]).map_err(|_|bad)?;
        if &buf[..4]!=b"RIFF" || &buf[8..12]!=b"WAVE" { return Err(bad.into()); }
        let mut spec = None;
        for _ in 0..128 {
            f.read_exact(&mut buf[..8]).map_err(|_|bad)?;
            let size = u32::from_le_bytes(buf[4..8].try_into().unwrap()) as i64;
            let skip = size + size%2;
            match &buf[..4] {
                b"fmt " if size>=16 => {
                    f.read_exact(&mut buf).map_err(|_|bad)?;
                    let rate = u32::from_le_bytes(buf[4..8].try_into().unwrap());
                    let ch = u16::from_le_bytes([buf[2],buf[3]]);
                    if !matches!(&buf[..2], [1,0]) || buf[14..16]!=[16,0] || !(1..=2).contains(&ch) || !(8000..=384000).contains(&rate) {
                        return Err(bad.into());
                    }
                    spec=Some((ch, rate));
                    f.seek(SeekFrom::Current(skip-16)).map_err(|_|bad)?;
                }
                b"data" => {
                    let (ch,hz) = spec.ok_or(bad)?;
                    if size==0 || size%(2*ch as i64)!=0 {return Err(bad.into())}
                    let duration = Duration::from_secs_f64(size as f64 / (2.*ch as f64*hz as f64));
                    return Ok(Self {file:f,rate:SampleRate::new(hz).unwrap(),channels:ChannelCount::new(ch).unwrap(),left:size as usize/2,duration});
                }
                _ => { f.seek(SeekFrom::Current(skip)).map_err(|_|bad)?; }
            }
        }
        Err(bad.into())
    }
}
impl Iterator for Pcm {
    type Item=f32;
    fn next(&mut self)->Option<f32>{
        if self.left==0{return None;}
        let mut bytes=[0u8;2];
        self.file.read_exact(&mut bytes).ok()?;
        self.left-=1;
        Some(i16::from_le_bytes(bytes) as f32/32768.)
    }
}
impl Source for Pcm {
    fn channels(&self)->ChannelCount {self.channels}
    fn sample_rate(&self)->SampleRate {self.rate}
    fn current_span_len(&self)->Option<usize>{Some(self.left)}
    fn total_duration(&self)->Option<Duration>{Some(self.duration)}
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn stereo_preserved_and_five_positions() {
        for p in 0..6 {
            let source = rodio::buffer::SamplesBuffer::new(ChannelCount::new(2).unwrap(),SampleRate::new(44100).unwrap(),vec![0.4,0.8]);
            let samples:Vec<_>=Pan::new(source,Arc::new(AtomicU8::new(p))).collect();
            let (l,r)=[(0.4,0.8),(0.6,0.),(0.6,0.6*QUIET),(0.6,0.6),(0.6*QUIET,0.6),(0.,0.6)][p as usize];
            assert!((samples[0]-l).abs()<0.00001 && (samples[1]-r).abs()<0.00001);
        }
        assert!((20.*QUIET.log10()+7.85).abs()<0.01);
    }
    #[test] fn wav_references() {
        let Some(root) = std::env::var_os("ASIS_TEST_AUDIO") else { return; };
        let mut count=0;
        for path in std::fs::read_dir(root).unwrap().flatten().map(|e|e.path()) {
            if path.extension().unwrap_or_default().eq_ignore_ascii_case("wav") {
                let mut pcm=Pcm::open(&path).unwrap();
                assert!(pcm.next().is_some());
                count+=1;
            }
        }
        assert!(count>0);
    }
}
