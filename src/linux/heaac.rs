//! HE-AAC/SBR needs the full AAC decoder. Stream only the supplied bytes to
//! FFmpeg, with network/file protocols disabled. Never pass a source URL or
//! cache audio in an unprotected temporary file.
use rodio::{source::SeekError, ChannelCount, SampleRate, Source};
use std::{
    io::{self, BufReader, Read, Seek, SeekFrom, Write},
    process::{Child, ChildStdout, Command, Stdio},
    sync::{Arc, Mutex},
    time::Duration,
};

struct Stream {
    decoder: Child,
    audio: BufReader<ChildStdout>,
}
impl Drop for Stream {
    fn drop(&mut self) {
        let _ = self.decoder.kill();
        let _ = self.decoder.wait();
    }
}
pub struct HeAac<R> {
    input: Arc<Mutex<R>>,
    stream: Option<Stream>,
}
impl<R: Read + Seek + Send + 'static> HeAac<R> {
    pub fn new(data: R, _len: u64) -> Result<Self, String> {
        let mut audio = Self {
            input: Arc::new(Mutex::new(data)),
            stream: None,
        };
        audio
            .open(Duration::ZERO)
            .map_err(|e| format!("HE-AAC требует FFmpeg ({e})"))?;
        Ok(audio)
    }
    fn open(&mut self, position: Duration) -> io::Result<()> {
        self.stream.take();
        let mut decoder = Command::new("/usr/bin/ffmpeg")
            .args([
                "-nostdin",
                "-loglevel",
                "error",
                "-protocol_whitelist",
                "pipe",
                "-f",
                "mov",
                "-i",
                "pipe:0",
                "-ss",
                &position.as_secs_f64().to_string(),
                "-map",
                "0:a:0",
                "-ac",
                "2",
                "-ar",
                "44100",
                "-f",
                "f32le",
                "pipe:1",
            ])
            .stdin(Stdio::piped())
            .stderr(Stdio::null())
            .stdout(Stdio::piped())
            .spawn()?;
        let mut destination = decoder.stdin.take().unwrap();
        let audio = BufReader::new(decoder.stdout.take().unwrap());
        self.stream = Some(Stream { decoder, audio });
        let source = self.input.clone();
        std::thread::Builder::new()
            .name("asis-aac".into())
            .spawn(move || {
                let Ok(mut data) = source.lock() else { return };
                if data.seek(SeekFrom::Start(0)).is_err() {
                    return;
                }
                let mut buf = [0; 32768];
                while let Ok(n) = data.read(&mut buf) {
                    if n == 0 || destination.write_all(&buf[..n]).is_err() {
                        break;
                    }
                }
            })?;
        Ok(())
    }
}
impl<R> Iterator for HeAac<R> {
    type Item = f32;
    fn next(&mut self) -> Option<f32> {
        let mut value = [0; 4];
        self.stream.as_mut()?.audio.read_exact(&mut value).ok()?;
        Some(f32::from_le_bytes(value))
    }
}
impl<R: Read + Seek + Send + 'static> Source for HeAac<R> {
    fn current_span_len(&self) -> Option<usize> {
        None
    }
    fn channels(&self) -> ChannelCount {
        ChannelCount::new(2).unwrap()
    }
    fn sample_rate(&self) -> SampleRate {
        SampleRate::new(44100).unwrap()
    }
    fn total_duration(&self) -> Option<Duration> {
        None
    }
    fn try_seek(&mut self, pos: Duration) -> Result<(), SeekError> {
        self.open(pos).map_err(|e| SeekError::Other(Arc::new(e)))
    }
}
