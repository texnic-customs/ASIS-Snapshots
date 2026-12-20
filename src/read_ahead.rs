//! Bounded PCM lookahead for each deck. Decoding, profile analysis and
//! reading the growing file stay outside the real-time mixer.
use rodio::{ChannelCount, SampleRate, Source, source::SeekError};
use std::sync::mpsc::{self, Receiver, SyncSender, TryRecvError};
use std::time::Duration;

type Chunk = Vec<f32>;
type Seek = (Duration, SyncSender<Chunk>, SyncSender<Result<Chunk, SeekError>>);

// Decoder packets and WSOLA spans are not song boundaries. Resample from a
// continuous stream before mixing, otherwise a 44.1 -> 48 kHz converter can
// reset fractional phase at every packet on both decks. Rebuild on seek.
struct Stream<'a>(&'a mut dyn Source);
impl Iterator for Stream<'_> {
    type Item = f32;
    fn next(&mut self) -> Option<f32> { self.0.next() }
}
impl Source for Stream<'_> {
    fn current_span_len(&self) -> Option<usize> { None }
    fn channels(&self) -> ChannelCount { self.0.channels() }
    fn sample_rate(&self) -> SampleRate { self.0.sample_rate() }
    fn total_duration(&self) -> Option<Duration> { self.0.total_duration() }
}

pub(super) struct ReadAhead {
    channels: ChannelCount,
    rate: SampleRate,
    duration: Option<Duration>,
    seek: mpsc::Sender<Seek>,
    chunks: Receiver<Chunk>,
    chunk: Chunk,
    next: usize,
    last: Vec<f32>,
    // A very slow or interrupted network stream must never block the other
    // deck. Keep complete frames during an underrun, and ramp back in.
    missing_channel: usize,
    recovery: f32,
    finished: bool,
}

fn queue() -> (SyncSender<Chunk>, Receiver<Chunk>) { mpsc::sync_channel(48) }

fn read(input: &mut dyn Source, count: usize) -> Chunk {
    let mut samples = Vec::with_capacity(count);
    samples.extend(input.take(count));
    samples.truncate(samples.len() / input.channels().get() as usize * input.channels().get() as usize);
    samples
}

impl ReadAhead {
    pub(super) fn new(mut source: Box<dyn Source + Send>, rate: SampleRate, overlap: bool) -> Result<Self, String> {
        let channels = source.channels();
        let duration = source.total_duration();
        let ch = channels.get() as usize;
        let size = (rate.get() as usize / 20).clamp(128, 8192) * ch;
        let (mut output, chunks) = queue();
        let (seek, commands) = mpsc::channel::<Seek>();
        let (mut result, prime) = mpsc::sync_channel(1);
        std::thread::Builder::new().name("asis-pcm".into()).spawn(move || {
            let mut initial = true;
            let mut seek_result = Ok(());
            loop {
                let mut stream = rodio::source::UniformSourceIterator::new(Stream(&mut *source), channels, rate);
                // Start after four 50 ms blocks on a direct play. The worker keeps
                // filling the same queue. For a DJ handoff still prime the full
                // 600 ms to avoid a hiccup on either deck during an overlap.
                let blocks = if !initial { 2 } else if overlap { 12 } else { 4 };
                let ready = seek_result.map(|_| read(&mut stream, size * blocks));
                if result.send(ready).is_err() { return; }
                initial = false;
                // A zero length block marks true EOF. Bounded backpressure
                // also stops a paused deck consuming an entire song.
                loop {
                    let samples = read(&mut stream, size);
                    let eof = samples.is_empty();
                    if output.send(samples).is_err() || eof { break; }
                }
                drop(stream);
                // A seek disconnects the old output, including a blocked
                // send. A dropped player disconnects both channels.
                let Ok((pos, sender, reply)) = commands.recv() else { return };
                output = sender;
                result = reply;
                seek_result = source.try_seek(pos);
            }
        }).map_err(|e| e.to_string())?;
        let chunk = prime.recv().ok().and_then(Result::ok).filter(|c| !c.is_empty())
            .ok_or_else(|| "Не удалось прочитать начало записи".to_string())?;
        Ok(Self {
            channels, rate, duration, seek, chunks, chunk, next: 0,
            last: vec![0.;ch], missing_channel: 0, recovery: 1., finished: false,
        })
    }
}

impl Iterator for ReadAhead {
    type Item = f32;
    fn next(&mut self) -> Option<f32> {
        if self.finished { return None; }
        let channels = self.channels.get() as usize;
        if self.next >= self.chunk.len() {
            if self.missing_channel == 0 {
                match self.chunks.try_recv() {
                    Ok(block) if !block.is_empty() => {
                        self.chunk = block;
                        self.next = 0;
                    }
                    Ok(_) | Err(TryRecvError::Disconnected) => {
                        self.finished = true;
                        return None;
                    }
                    Err(TryRecvError::Empty) => self.recovery = 0.,
                }
            }
            if self.next >= self.chunk.len() {
                let c = self.missing_channel;
                self.missing_channel = (c + 1) % channels;
                self.last[c] *= 0.96;
                return Some(self.last[c]);
            }
        }
        let c = self.next % channels;
        let mut sample = self.chunk[self.next];
        self.next += 1;
        if self.recovery < 1. {
            sample = self.last[c] + self.recovery * (sample - self.last[c]);
            if c + 1 == channels { self.recovery = (self.recovery + 0.01).min(1.); }
        }
        self.last[c] = sample;
        Some(sample)
    }
}

impl Source for ReadAhead {
    fn current_span_len(&self) -> Option<usize> { None }
    fn channels(&self) -> ChannelCount { self.channels }
    fn sample_rate(&self) -> SampleRate { self.rate }
    fn total_duration(&self) -> Option<Duration> { self.duration }

    fn try_seek(&mut self, pos: Duration) -> Result<(), SeekError> {
        let unavailable = |_| SeekError::NotSupported { underlying_source: "PCM worker" };
        let (reply, result) = mpsc::sync_channel(1);
        let (sender, receiver) = queue();
        self.seek.send((pos, sender, reply)).map_err(unavailable)?;
        self.chunks = receiver;
        self.chunk = result.recv().map_err(|_| SeekError::NotSupported { underlying_source: "PCM worker" })??;
        self.next = 0;
        self.finished = self.chunk.is_empty();
        self.recovery = 1.;
        self.last.fill(0.);
        self.missing_channel = 0;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn two_rates_32_second_mix_has_no_gaps_or_sample_jumps_at_either_boundary() {
        use crate::{dj::{Joined, End}, crossfade::{Faded,FadeOut}};
        let output = SampleRate::new(48000).unwrap();
        let channels = ChannelCount::new(2).unwrap();
        let song = |hz: f32, channel: usize, rate: u32| {
            let pcm: Vec<_> = (0..35 * rate).flat_map(|i| {
                let mut frame = [0.;2];
                frame[channel] = (i as f64 * std::f64::consts::TAU * hz as f64 / rate as f64).sin() as f32 * 0.4;
                frame
            }).collect();
            let source = rodio::buffer::SamplesBuffer::new(channels, SampleRate::new(rate).unwrap(), pcm);
            ReadAhead::new(Box::new(source), output, true).unwrap()
        };
        let (mixer, mut stream) = rodio::mixer::mixer(channels, output);
        let old = FadeOut::default();
        old.arm_dj(1.,33.,0.04);
        mixer.add(Joined::new(Faded::new(song(220.,0,44_100),None,old.clone()),None,End::default()));
        mixer.add(Joined::new(Faded::new(song(880.,1,48_000),Some((0.,32.)),FadeOut::default()).with_dj(true),
            Some(old.cue()),End::default()));
        let mut min_rms = 1.0_f32;
        let mut max_step = 0.0_f32;
        let mut last = [0.0;2];
        // The real sink consumes one block every 20 ms. An unbounded loop
        // drained the 2.4 s queue in less than a scheduler quantum in release
        // mode. Keep 8x real-time pressure and never catch up in bursts.
        let mut next=std::time::Instant::now();
        for i in 0..34*50 {
            if i%10==0 {
                std::thread::sleep(next.saturating_duration_since(std::time::Instant::now()));
                next=std::time::Instant::now()+Duration::from_millis(25);
            }
            let mut energy = [0.;2];
            for _ in 0..960 {
                for c in 0..2 {
                    let y = stream.next().unwrap();
                    assert!(y.is_finite());
                    max_step = max_step.max((last[c] - y).abs());
                    last[c] = y;
                    energy[c] += y*y;
                }
            }
            let rms = ((energy[0]+energy[1])/960.).sqrt();
            min_rms = min_rms.min(rms);
            if i < 50 { assert_eq!(energy[1],0.); }
            if (16*50..18*50).contains(&i) { assert!(energy.iter().all(|v| *v > 8.)); }
            if i > 33*50 { assert_eq!(energy[0],0.); }
        }
        eprintln!("DJ 44100/48000, 1700 windows of 20 ms, min RMS={min_rms:.4}, max step={max_step:.4}");
        assert!(min_rms > 0.14);
        assert!(max_step < 0.052);
    }

    #[test]
    fn direct_start_primes_200_ms_and_overlap_keeps_600_ms_at_all_rates() {
        for rate in [8000, 44100, 48000, 96000] {
            for (overlap, ms) in [(false, 200), (true, 600)] {
                let hz = SampleRate::new(rate).unwrap();
                let pcm = rodio::buffer::SamplesBuffer::new(ChannelCount::new(2).unwrap(), hz,
                    vec![0.5; rate as usize * 2]);
                let ready = ReadAhead::new(Box::new(pcm), hz, overlap).unwrap();
                assert_eq!(ready.chunk.len(), rate as usize * 2 * ms / 1000);
                assert!(ready.chunk.iter().all(|v| *v == 0.5));
            }
        }
    }

    #[test]
    fn prefetch_is_bit_exact_and_seek_replaces_buffered_frames() {
        let frames: Vec<_> = (0..32_000).flat_map(|i| [i as f32, -(i as f32)]).collect();
        let pcm = rodio::buffer::SamplesBuffer::new(ChannelCount::new(2).unwrap(),SampleRate::new(8000).unwrap(),frames.clone());
        let mut source = ReadAhead::new(Box::new(pcm), SampleRate::new(8000).unwrap(), false).unwrap();
        // The test consumes faster than real time. Stage complete decoder blocks to avoid an artificial underrun.
        let (sender, buffered) = queue();
        let mut ready = source.chunk.len();
        while ready < 5000 {
            let block = source.chunks.recv_timeout(Duration::from_secs(2)).unwrap();
            assert!(!block.is_empty());
            ready += block.len();
            sender.try_send(block).unwrap();
        }
        source.chunks = buffered;
        assert_eq!(source.by_ref().take(5000).collect::<Vec<_>>(), frames[..5000]);
        source.try_seek(Duration::from_secs(3)).unwrap();
        assert_eq!(source.by_ref().take(1500).collect::<Vec<_>>(), frames[48_000..49_500]);
        source.try_seek(Duration::from_secs(1)).unwrap();
        assert_eq!(source.by_ref().take(1500).collect::<Vec<_>>(), frames[16_000..17_500]);
    }
}
