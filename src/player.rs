//! Воспроизведение. Файл качается во временный файл, а декодер читает его по мере загрузки:
//! звук начинается сразу, а в памяти трек не лежит.

use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::{self, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex, Weak};
use std::time::Duration;

use aes::cipher::{KeyIvInit, StreamCipher};
use rodio::mixer::MixerSource;
use rodio::source::SeekError;
use rodio::{ChannelCount, Decoder, DeviceSinkBuilder, MixerDeviceSink, SampleRate, Source};

use crate::api::{FileInfo, Track};
use crate::crossfade::{FadeOut, Faded};
use crate::equalizer::{EqSettings, Equalized, Shared};
use crate::stretch::{Clock, Speed, Stretched};
#[path = "read_ahead.rs"]
mod read_ahead;
#[path = "sq_check.rs"]
mod sq_check;
#[path = "stream_details.rs"]
mod stream_details;
pub use stream_details::StreamDetails;
use stream_details::Origin;

type Ctr128 = ctr::Ctr128BE<aes::Aes128>;
type Ctr256 = ctr::Ctr128BE<aes::Aes256>;

const WAIT: Duration = Duration::from_millis(20);
/// Столько ждём байтов от сервера, прежде чем считать связь оборванной.
const READ_TIMEOUT: Duration = Duration::from_secs(15);
/// Пауза между попытками продолжить загрузку или открыть устройство вывода; растёт до потолка.
const RETRY: Duration = Duration::from_secs(1);
const RETRY_MAX: Duration = Duration::from_secs(8);

enum Cipher {
    None,
    Aes128(Box<Ctr128>),
    Aes256(Box<Ctr256>),
}

impl Cipher {
    /// Файл с transport=encraw зашифрован AES-CTR с нулевым счётчиком.
    fn new(key: Option<&str>) -> Result<Self, String> {
        let Some(hex) = key else { return Ok(Cipher::None) };
        let bytes = (0..hex.len())
            .step_by(2)
            .map(|i| hex.get(i..i + 2).and_then(|h| u8::from_str_radix(h, 16).ok()))
            .collect::<Option<Vec<u8>>>()
            .ok_or("Неверный ключ файла")?;
        let iv = [0u8; 16];
        match bytes.len() {
            16 => Ok(Cipher::Aes128(Box::new(Ctr128::new_from_slices(&bytes, &iv).map_err(|e| e.to_string())?))),
            32 => Ok(Cipher::Aes256(Box::new(Ctr256::new_from_slices(&bytes, &iv).map_err(|e| e.to_string())?))),
            _ => Err("Неверный ключ файла".into()),
        }
    }

    fn apply(&mut self, buf: &mut [u8]) {
        match self {
            Cipher::None => {}
            Cipher::Aes128(c) => c.apply_keystream(buf),
            Cipher::Aes256(c) => c.apply_keystream(buf),
        }
    }
}

#[derive(Default)]
struct Progress {
    written: AtomicU64,
    /// Загрузка закончилась: успешно, с ошибкой или её отменили.
    finished: AtomicBool,
    cancelled: AtomicBool,
    gate: Mutex<()>,
    change: std::sync::Condvar,
}

impl Progress {
    fn wait_for_bytes(&self, pos: u64) {
        let guard = self.gate.lock().unwrap();
        drop(self.change.wait_while(guard, |_| {
            self.written.load(Ordering::Acquire) <= pos &&
                !self.finished.load(Ordering::Acquire) && !self.cancelled.load(Ordering::Acquire)
        }).unwrap());
    }

    fn wake(&self) {
        // Pair the state update with wait_while so even the first network packet
        // arriving between an empty read and a wait cannot be lost.
        let _guard = self.gate.lock().unwrap();
        self.change.notify_all();
    }

    fn cancel(&self) {
        self.cancelled.store(true, Ordering::Release);
        self.wake();
    }
}

/// Читает временный файл, ожидая байты, которые ещё не докачались.
struct Reader {
    file: File,
    pos: u64,
    len: u64,
    progress: Arc<Progress>,
}

impl symphonia::core::io::MediaSource for Reader {
    fn is_seekable(&self) -> bool { true }
    fn byte_len(&self) -> Option<u64> { Some(self.len) }
}

impl Read for Reader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            let written = self.progress.written.load(Ordering::Acquire);
            if self.progress.cancelled.load(Ordering::Acquire) {
                return Ok(0);
            }
            if written > self.pos {
                let max = buf.len().min((written - self.pos) as usize);
                let n = self.file.read(&mut buf[..max])?;
                self.pos += n as u64;
                return Ok(n);
            }
            if self.pos >= self.len || self.progress.finished.load(Ordering::Acquire) {
                return Ok(0);
            }
            self.progress.wait_for_bytes(self.pos);
        }
    }
}

impl Seek for Reader {
    fn seek(&mut self, from: SeekFrom) -> io::Result<u64> {
        let pos = match from {
            SeekFrom::Start(p) => p as i64,
            SeekFrom::Current(d) => self.pos as i64 + d,
            SeekFrom::End(d) => self.len as i64 + d,
        };
        let pos = u64::try_from(pos).map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
        self.pos = self.file.seek(SeekFrom::Start(pos))?;
        Ok(self.pos)
    }
}

pub fn hint(codec: &str) -> &'static str {
    match codec {
        "mp3" => "mp3",
        "flac" => "flac",
        "aac" | "he-aac" => "aac",
        _ => "m4a",
    }
}

fn agent() -> ureq::Agent {
    // A separate pool for the CDN. No API credentials or audio responses are cached.
    static CDN: std::sync::LazyLock<ureq::Agent> = std::sync::LazyLock::new(||
        ureq::Agent::config_builder().timeout_connect(Some(Duration::from_secs(20)))
            .timeout_per_read(Some(READ_TIMEOUT)).build().into());
    CDN.clone()
}

/// Тело файла с байта `from` и полная длина файла. Продолжение просится заголовком `Range`.
fn request(agent: &ureq::Agent, url: &str, from: u64) -> Result<(Box<dyn Read + Send>, u64), String> {
    // Свой файл из окна подмены: читается с диска так же, как из сети.
    if let Some(path) = url.strip_prefix(crate::uncensor::LOCAL) {
        let mut file = File::open(path).map_err(|e| format!("Не удалось открыть свой файл трека: {e}"))?;
        let len = file.metadata().map_err(|e| e.to_string())?.len();
        file.seek(SeekFrom::Start(from)).map_err(|e| e.to_string())?;
        return Ok((Box::new(file), len));
    }
    let mut req = agent.get(url);
    if from > 0 {
        req = req.header("Range", format!("bytes={from}-"));
    }
    let resp = req.call().map_err(|e| format!("Не удалось получить файл трека: {e}"))?;
    let header = |name: &str| resp.headers().get(name).and_then(|v| v.to_str().ok()).map(str::to_string);
    let len = if from > 0 {
        // Ответ 206 с `Content-Range: bytes 100-999/1000`; без него сервер прислал бы файл с начала.
        if resp.status() != 206 {
            return Err("Сервер не продолжил загрузку с места обрыва".into());
        }
        header("content-range").and_then(|v| {
            let (range, total) = v.strip_prefix("bytes ")?.split_once('/')?;
            let (start, end) = range.split_once('-')?;
            let total = total.parse::<u64>().ok()?;
            let end = end.parse::<u64>().ok()?;
            (start.parse::<u64>().ok()? == from && end >= from && end < total).then_some(total)
        })
    } else {
        header("content-length").and_then(|v| v.parse().ok())
    }
    .ok_or("Сервер не сообщил размер файла")?;
    Ok((Box::new(resp.into_body().into_with_config().limit(1024 * 1024 * 1024).reader()), len))
}

/// Перекачивает тело в файл, расшифровывая на ходу. Связь может оборваться посреди файла:
/// тогда загрузка продолжается с того же байта, пока не дойдёт до конца или её не отменят.
/// `written` растёт по мере записи. Вернёт ошибку, только если продолжить нельзя совсем.
fn pump(agent: &ureq::Agent, url: &str, mut body: Box<dyn Read>, len: u64, cipher: &mut Cipher, out: &mut File, progress: &Progress, mut retries: Option<u8>) -> Result<(), String> {
    let (written, cancelled) = (&progress.written, &progress.cancelled);
    let mut buf = vec![0u8; 64 * 1024];
    let mut retry = RETRY;
    loop {
        if cancelled.load(Ordering::Acquire) {
            return Ok(());
        }
        let done = written.load(Ordering::Acquire);
        match body.read(&mut buf) {
            Ok(0) if done >= len => return Ok(()),
            Ok(n) if n > 0 => {
                // Поток CTR непрерывный, поэтому кусок любой длины расшифровывается на месте.
                cipher.apply(&mut buf[..n]);
                out.write_all(&buf[..n]).map_err(|e| e.to_string())?;
                written.fetch_add(n as u64, Ordering::Release);
                progress.wake();
                retry = RETRY;
                continue;
            }
            // Тело кончилось раньше файла или чтение упало: связь оборвалась.
            _ => {}
        }
        // Ждём сеть и просим остаток файла, пока не выйдет или трек не сменят.
        loop {
            if cancelled.load(Ordering::Acquire) {
                return Ok(());
            }
            if let Some(left) = retries.as_mut() {
                if *left == 0 { return Err("Исчерпаны попытки загрузки трека".into()); }
                *left -= 1;
            }
            std::thread::sleep(retry);
            retry = (retry * 2).min(RETRY_MAX);
            match request(agent, url, done) {
                Ok((_, size)) if size != len => return Err("Размер файла изменился".into()),
                Ok((rest, _)) => {
                    body = Box::new(rest);
                    break;
                }
                Err(e) if e.starts_with("Сервер не продолжил") => return Err(e),
                Err(_) => {}
            }
        }
    }
}

/// Качает файл в фоне и возвращает его длину, когда известен ответ сервера.
fn download(info: &FileInfo, path: &Path, progress: Arc<Progress>) -> Result<u64, String> {
    if let Some(pin)=crate::audio_pin::lookup(&info.url) {
        let n=pin.fetch(&info.url,path,&progress.cancelled)?;
        progress.written.store(n, Ordering::Release);
        progress.finished.store(true, Ordering::Release);
        return Ok(n);
    }
    let mut cipher = Cipher::new(info.key.as_deref())?;
    let agent = agent();
    let (body, len) = request(&agent, &info.url, 0)?;
    let mut out = File::create(path).map_err(|e| e.to_string())?;
    let url = info.url.clone();
    std::thread::spawn(move || {
        let _ = pump(&agent, &url, Box::new(body) as Box<dyn Read>, len, &mut cipher, &mut out, &progress, None);
        progress.finished.store(true, Ordering::Release);
        progress.wake();
    });
    Ok(len)
}

/// Качает файл целиком и расшифровывает: так сохраняются скачанные треки. Блокирует поток.
pub fn save_file(info: &FileInfo, path: &Path) -> Result<u64, String> {
    if let Some(pin)=crate::audio_pin::lookup(&info.url) {
        return pin.fetch(&info.url,path,&AtomicBool::new(false));
    }
    let mut cipher = Cipher::new(info.key.as_deref())?;
    let agent = agent();
    let (body, len) = request(&agent, &info.url, 0)?;
    let mut out = File::create(path).map_err(|e| e.to_string())?;
    let progress = Progress::default();
    pump(&agent, &info.url, Box::new(body) as Box<dyn Read>, len, &mut cipher, &mut out, &progress, Some(3))?;
    let actual = progress.written.into_inner();
    if actual == 0 || actual != len { return Err("Файл трека загружен не полностью".into()); }
    out.flush().map_err(|e| e.to_string())?;
    Ok(actual)
}

/// Следующий трек, который уже начал качаться.
struct Prepared {
    key: String,
    origin: Origin,
    codec: String,
    sound: crate::api::Sound,
    path: PathBuf,
    progress: Arc<Progress>,
    len: u64,
}

impl Prepared {
    fn discard(self) {
        self.progress.cancel();
        let _ = std::fs::remove_file(self.path);
    }
}

/// При переходе каждый из двух треков сохраняет собственную поправку.
/// Общий регулятор меняется одновременно для обоих выводов.
struct PlaybackLevels {
    master: f32,
    normalize: bool,
    gains: [f32; 2],
}

impl Default for PlaybackLevels {
    fn default() -> Self {
        Self { master: 1.0, normalize: false, gains: [1.0; 2] }
    }
}

impl PlaybackLevels {
    fn select(&mut self, index: usize, original: bool, loudness: Option<(f32, f32)>) {
        self.gains[index] = loudness.filter(|_| original).map_or(1.0, crate::loudness_gain);
    }

    fn set(&mut self, volume: f32, normalize: bool, pure: bool) {
        self.master = volume.clamp(0.0, 1.0);
        self.normalize = normalize && !pure;
    }

    fn volume(&self, index: usize) -> f32 {
        if self.normalize { self.master * self.gains[index] } else { self.master }
    }
}

#[derive(Default)]
struct AlbumProbe {
    key: String,
    repeated: Option<(PathBuf, crate::dj::seam::Repeat)>,
    inside_tail: bool,
}

// A second independent reader follows the same progressive download. It cannot
// seek, pause or otherwise disturb the playback decoder.
#[derive(Clone)]
pub struct Recording {
    path: PathBuf,
    progress: Arc<Progress>,
    generation: u64,
    player_generation: Arc<AtomicU64>,
    pub len: u64,
    pub codec: String,
    pub channels: u16,
    pub rate: u32,
    pub verified: Option<String>,
    container: &'static str,
    bits: Option<u32>,
    duration: Option<Duration>,
    origin: &'static str,
    reported_kbps: Option<u64>,
    seam: Arc<Mutex<AlbumProbe>>,
}

impl Recording {
    pub fn current(&self) -> bool {
        self.generation == self.player_generation.load(Ordering::Acquire)
            && !self.progress.cancelled.load(Ordering::Acquire)
    }

    pub fn complete(&self) -> bool {
        self.progress.written.load(Ordering::Acquire) >= self.len
    }

    pub fn open(&self) -> Result<Box<dyn Source + Send>, String> {
        if !self.current() { return Err("Трек изменился".into()); }
        open_analysis(&self.path, self.progress.clone(), self.len, &self.codec)
    }
}

/// Устройство вывода и плеер. Клонируется в фоновые задачи.
#[derive(Clone)]
pub struct Player {
    /// Два вывода: на переходе старый трек доигрывает на одном, новый начинается на другом.
    outputs: Arc<[rodio::Player; 2]>,
    output_rate: SampleRate,
    output_channels: ChannelCount,
    /// Keep a late seek from touching a deck reused by the next song.
    deck_access: Arc<Mutex<()>>,
    // The device callback acknowledges seeks. Never wait for this gate from
    // stop, skip, close or other UI actions. Only decoder workers acquire it.
    decoder_access:Arc<Mutex<()>>,
    playback_levels: Arc<Mutex<PlaybackLevels>>,
    active: Arc<AtomicUsize>,
    /// Затухание играющего трека и нарастание следующего.
    fade_out: Arc<Mutex<Option<FadeOut>>>,
    pending_fade_out: Arc<Mutex<Option<(u64, FadeOut, (f32, f32))>>>,
    fade_in: Arc<Mutex<Option<((f32, f32), bool, f32)>>>,
    /// Загрузка и файл трека, который затихает после перехода.
    fading: Arc<Mutex<Option<(Option<Arc<Progress>>, Option<PathBuf>)>>>,
    current: Arc<Mutex<Option<Arc<Progress>>>>,
    /// Файл играющего трека, если он был подготовлен заранее.
    current_file: Arc<Mutex<Option<PathBuf>>>,
    prepared: Arc<Mutex<Option<Prepared>>>,
    preparing: Arc<Mutex<(u64, Option<(String, Arc<Progress>)>)>>,
    generation: Arc<AtomicU64>,
    /// Следующий трек откроется на паузе: его ещё надо перемотать или он и был на паузе.
    hold: Arc<AtomicBool>,
    /// Эквалайзер, через который идёт каждый трек.
    eq: Shared,
    /// Скорость и место играющего трека: при ускорении счётчик вывода отстаёт от трека.
    speed: Speed,
    reverb: crate::reverb::Amount,
    eight_d: crate::spatial::Shared,
    pub(crate) pan: crate::sq::Control,
    strict: Arc<AtomicBool>,
    reference: Arc<rodio::Player>,
    image_check: Arc<AtomicBool>,
    checked: Arc<Mutex<Option<(u64,String)>>>,
    recording: Arc<Mutex<Option<Recording>>>,
    ending: Arc<Mutex<Option<crate::dj::End>>>,
    clock: Arc<Mutex<Option<Clock>>>,
    _device: Arc<Mutex<Option<SendDevice>>>,
    reconnecting: Arc<AtomicBool>,
    output_fault: Arc<AtomicU32>,
    /// Сигнал, что устройство пропало и его надо открыть заново.
    device_lost: Sender<()>,
    play_request: Arc<Mutex<PlayIntent>>,
    levels: Arc<[AtomicU32; 3]>,
    spectrum: Arc<[AtomicU32; SPECTRUM_BANDS]>,
    want_levels: Arc<AtomicBool>,
    want_spectrum: Arc<AtomicBool>,
    boost: Arc<AtomicBool>,
}

/// Общий спектр микшера для подсветки клавиатуры и шкал плеера.
pub const SPECTRUM_BANDS: usize = 16;
const FFT_SIZE: usize = 1024;
const FFT_HOP: usize = 512;

/// Устройство только держим живым и из других потоков не трогаем.
struct SendDevice(#[allow(dead_code)] MixerDeviceSink);
unsafe impl Send for SendDevice {}
unsafe impl Sync for SendDevice {}

/// Громкость басов (до 250 Гц), середины (500 Гц — 2 кГц) и верхов (2—4 кГц) того, что
/// звучит, — те же полосы, что берёт оригинал для анимации. Фильтры простые, однополюсные:
/// анимации хватает.
struct Bands {
    /// Доля шага фильтра для частот среза 250, 500, 2000 и 4000 Гц.
    steps: [f32; 4],
    /// Доля шага сглаживания энергии.
    smooth: f32,
    filters: [f32; 4],
    energy: [f32; 3],
    /// Сумма каналов текущего кадра и сколько каналов уже пришло.
    frame: f32,
    channel: u16,
    channels: u16,
    frames: u32,
    out: Arc<[AtomicU32; 3]>,
}

/// Уровни обновляются примерно 90 раз в секунду, энергия сглаживается за 30 мс.
const BANDS_EVERY: u32 = 512;
const BANDS_SMOOTH: f32 = 0.03;

impl Bands {
    fn new(channels: ChannelCount, rate: SampleRate, out: Arc<[AtomicU32; 3]>) -> Self {
        let rate = rate.get() as f32;
        let step = |cut: f32| 1.0 - (-std::f32::consts::TAU * cut / rate).exp();
        let smooth = 1.0 - (-1.0 / (BANDS_SMOOTH * rate)).exp();
        Self { steps: [step(250.0), step(500.0), step(2000.0), step(4000.0)], smooth, filters: [0.0; 4], energy: [0.0; 3], frame: 0.0, channel: 0, channels: channels.get(), frames: 0, out }
    }

    fn push(&mut self, sample: f32) {
        self.frame += sample;
        self.channel += 1;
        if self.channel < self.channels {
            return;
        }
        let x = self.frame / self.channels as f32;
        (self.frame, self.channel) = (0.0, 0);
        for (filter, step) in self.filters.iter_mut().zip(self.steps) {
            *filter += step * (x - *filter);
        }
        let [low, from, to, top] = self.filters;
        let smooth = self.smooth;
        for (energy, band) in self.energy.iter_mut().zip([low, to - from, top - to]) {
            *energy += smooth * (band * band - *energy);
        }
        self.frames += 1;
        if self.frames >= BANDS_EVERY {
            self.frames = 0;
            for (out, energy) in self.out.iter().zip(self.energy) {
                out.store(energy.sqrt().to_bits(), Ordering::Relaxed);
            }
        }
    }
}

/// 16 полос, окно Ханна из 1024 отсчётов с шагом 512, один БПФ на оба канала.
struct Spectrum {
    channels: u16,
    channel: u16,
    frame: f32,
    side: f32,
    samples: [f32; FFT_SIZE],
    sides: [f32; FFT_SIZE],
    pos: usize,
    window: [f32; FFT_SIZE],
    re: [f32; FFT_SIZE],
    im: [f32; FFT_SIZE],
    band_ranges: [(usize, usize); SPECTRUM_BANDS],
    smoothed: [f32; SPECTRUM_BANDS],
    out: Arc<[AtomicU32; SPECTRUM_BANDS]>,
}

impl Spectrum {
    fn new(channels: ChannelCount, rate: SampleRate, out: Arc<[AtomicU32; SPECTRUM_BANDS]>) -> Self {
        let rate_f = rate.get().max(8000) as f32;
        let window = std::array::from_fn(|i| {
            let phase = std::f32::consts::TAU * i as f32 / (FFT_SIZE - 1) as f32;
            0.5 * (1.0 - phase.cos())
        });
        let f_min = 45.0_f32;
        let f_max = (rate_f * 0.45).min(14000.0).max(f_min * 2.0);
        let ratio = (f_max / f_min).powf(1.0 / SPECTRUM_BANDS as f32);
        let bin_hz = rate_f / FFT_SIZE as f32;
        let max_bin = FFT_SIZE / 2 - 1;
        let mut prev_end = 1usize;
        let mut band_ranges = [(1usize, 1usize); SPECTRUM_BANDS];
        for (band, slot) in band_ranges.iter_mut().enumerate() {
            let low_hz = f_min * ratio.powi(band as i32);
            let high_hz = f_min * ratio.powi(band as i32 + 1);
            let mut start = (low_hz / bin_hz).floor() as usize;
            let mut end = (high_hz / bin_hz).ceil() as usize;
            start = start.max(prev_end).min(max_bin);
            end = end.max(start).min(max_bin);
            *slot = (start, end);
            prev_end = (end + 1).min(max_bin);
        }
        Self {
            channels: channels.get().max(1),
            channel: 0,
            frame: 0.0,
            side: 0.0,
            samples: [0.0; FFT_SIZE],
            sides: [0.0; FFT_SIZE],
            pos: 0,
            window,
            re: [0.0; FFT_SIZE],
            im: [0.0; FFT_SIZE],
            band_ranges,
            smoothed: [0.0; SPECTRUM_BANDS],
            out,
        }
    }

    fn push(&mut self, sample: f32) {
        self.frame += sample;
        if self.channels == 2 { self.side += if self.channel == 0 { sample } else { -sample }; }
        self.channel += 1;
        if self.channel < self.channels {
            return;
        }
        let mono = self.frame / self.channels as f32;
        self.frame = 0.0;
        self.channel = 0;

        self.samples[self.pos] = mono;
        self.sides[self.pos] = self.side * 0.5;
        self.side = 0.;
        self.pos += 1;
        if self.pos < FFT_SIZE {
            return;
        }
        self.compute();
        self.samples.copy_within(FFT_HOP..FFT_SIZE, 0);
        self.sides.copy_within(FFT_HOP..FFT_SIZE, 0);
        self.pos = FFT_SIZE - FFT_HOP;
    }

    /// После перерыва первое окно FFT должно состоять только из новых сэмплов.
    fn suspend(&mut self) {
        if self.pos == 0 && self.channel == 0 {
            return;
        }
        self.pos = 0;
        self.channel = 0;
        self.frame = 0.0;
        self.side = 0.;
        self.smoothed.fill(0.0);
        for band in self.out.iter() {
            band.store(0, Ordering::Relaxed);
        }
    }

    fn compute(&mut self) {
        for i in 0..FFT_SIZE {
            self.re[i] = self.samples[i] * self.window[i];
            self.im[i] = self.sides[i] * self.window[i];
        }
        fft_in_place(&mut self.re, &mut self.im);

        let norm = FFT_SIZE as f32 * 0.25;
        const SMOOTH: f32 = 0.45;
        for (band, &(start, end)) in self.band_ranges.iter().enumerate() {
            let mut sum_sq = 0.0f32;
            for bin in start..=end {
                // Mid in the real component, side in the imaginary one.
                // Averaging mirror-bin powers cancels the cross term, so a
                // wide or antiphase stereo signal no longer looks silent.
                let power = |i: usize| self.re[i] * self.re[i] + self.im[i] * self.im[i];
                sum_sq += (power(bin) + power(FFT_SIZE - bin)) * 0.5;
            }
            // Суммарная энергия полосы по Парсевалю (без деления на число бинов, чтобы не давить верха).
            let tilt = 1.0 + (band as f32 / (SPECTRUM_BANDS - 1) as f32) * 0.8;
            let energy = sum_sq.sqrt() / norm * tilt;
            self.smoothed[band] += SMOOTH * (energy - self.smoothed[band]);
            self.out[band].store(self.smoothed[band].to_bits(), Ordering::Relaxed);
        }
    }
}

/// Итеративное БПФ Кули — Тьюки по основанию 2 на месте.
pub(crate) fn fft_in_place<const N: usize>(re: &mut [f32; N], im: &mut [f32; N]) {
    let mut j = 0usize;
    for i in 1..N {
        let mut bit = N >> 1;
        while j & bit != 0 {
            j ^= bit;
            bit >>= 1;
        }
        j ^= bit;
        if i < j {
            re.swap(i, j);
            im.swap(i, j);
        }
    }
    let mut len = 2usize;
    while len <= N {
        let half = len >> 1;
        let angle = -std::f32::consts::TAU / len as f32;
        let (w_step_im, w_step_re) = angle.sin_cos();
        let mut start = 0usize;
        while start < N {
            let (mut w_re, mut w_im) = (1.0f32, 0.0f32);
            for k in 0..half {
                let even = start + k;
                let odd = even + half;
                let t_re = w_re * re[odd] - w_im * im[odd];
                let t_im = w_re * im[odd] + w_im * re[odd];
                re[odd] = re[even] - t_re;
                im[odd] = im[even] - t_im;
                re[even] += t_re;
                im[even] += t_im;
                let next_re = w_re * w_step_re - w_im * w_step_im;
                w_im = w_re * w_step_im + w_im * w_step_re;
                w_re = next_re;
            }
            start += len;
        }
        len <<= 1;
    }
}

/// Звук плеера на пути к устройству. Оба вывода играют в свой микшер, а устройство только
/// забирает отсюда сэмплы: при смене устройства новое подхватывает тот же звук с того же места.
#[derive(Clone)]
struct Relay {
    boost: Arc<AtomicBool>,
    heartbeat: Arc<AtomicU64>,
    samples: u32,
    source: Arc<Mutex<(MixerSource, Bands, Spectrum)>>,
    channels: ChannelCount,
    rate: SampleRate,
    want_levels: Arc<AtomicBool>,
    want_spectrum: Arc<AtomicBool>,
}

impl Iterator for Relay {
    type Item = rodio::Sample;

    fn next(&mut self) -> Option<Self::Item> {
        self.samples = self.samples.wrapping_add(1);
        if self.samples % 1024 == 0 { self.heartbeat.fetch_add(1, Ordering::Relaxed); }
        let mut output = self.source.lock().unwrap();
        let (source, bands, spectrum) = &mut *output;
        // Пустой микшер кончается, а устройство выкинуло бы его навсегда: вместо конца тишина.
        let sample = source.next().unwrap_or(0.0);
        if self.want_levels.load(Ordering::Relaxed) {
            bands.push(sample);
        }
        if self.want_spectrum.load(Ordering::Relaxed) {
            spectrum.push(sample);
        } else {
            spectrum.suspend();
        }
        Some(sample)
    }
}

impl Source for Relay {
    fn current_span_len(&self) -> Option<usize> {
        None
    }

    fn channels(&self) -> ChannelCount {
        self.channels
    }

    fn sample_rate(&self) -> SampleRate {
        self.rate
    }

    fn total_duration(&self) -> Option<Duration> {
        None
    }
}

// A WASAPI callback can outlive a disconnected endpoint. Revoke its lease
// before closing the stream, so an old driver cannot consume the new track.
// Apply once at the final mix (DJ decks and SQ already summed). The normal path
// remains bit-for-bit unchanged. A new endpoint starts without boost.
struct LiveRelay { relay:Relay, live:Arc<AtomicBool>, amount: f32, step: f32 }
impl LiveRelay {
    fn new(relay:&Relay,live:Arc<AtomicBool>)->Self {
        relay.boost.store(false,Ordering::Release);
        let step = 1.0 / (0.08 * relay.rate.get() as f32 * relay.channels.get() as f32);
        Self {relay:relay.clone(),live,amount:0.,step}
    }
}

fn boost_sample(sample:f32,enabled:bool,amount:&mut f32,step:f32)->f32 {
    if !enabled && *amount == 0. {return sample;}
    *amount = (*amount + if enabled {step} else {-step}).clamp(0.,1.);
    if !sample.is_finite() {return 0.;}
    // Approx. +6 dB for quiet passages. Soft limiting above 0.8 full scale.
    let input=sample.abs();
    let excess=(input*2.-0.8).max(0.);
    let lifted=if excess==0. {input*2.} else {1.-0.04/(0.2+excess)};
    let dry=input.min(1.);
    (dry + *amount * (lifted-dry)).copysign(sample)
}

#[test]
fn boost_is_opt_in_ramped_and_bounded_on_summed_decks() {
    let mut amount=0.;
    assert_eq!(boost_sample(1.1,false,&mut amount,0.01),1.1);
    let mut last=0.1;
    for _ in 0..120 {
        let next=boost_sample(0.1,true,&mut amount,0.01);
        assert!(next>=last && next-last<0.00101);
        last=next;
    }
    assert_eq!(last,0.2);
    for mixed in [-2.,-1.,-0.8,0.,0.8,1.,2.,f32::NAN] {
        let result=boost_sample(mixed,true,&mut amount,0.01);
        assert!(result.is_finite() && result.abs()<=1.);
        if mixed==0. { assert_eq!(result,0.); }
    }
    for _ in 0..120 {boost_sample(0.1,false,&mut amount,0.01);}
    assert_eq!(amount,0.);
}
impl Iterator for LiveRelay {
    type Item=rodio::Sample;
    fn next(&mut self)->Option<Self::Item>{
        if !self.live.load(Ordering::Acquire){return None}
        let sample=self.relay.next()?;
        Some(boost_sample(sample,self.relay.boost.load(Ordering::Relaxed),&mut self.amount,self.step))
    }
}
impl Source for LiveRelay {
    fn current_span_len(&self)->Option<usize>{None}
    fn channels(&self)->ChannelCount{self.relay.channels}
    fn sample_rate(&self)->SampleRate{self.relay.rate}
    fn total_duration(&self)->Option<Duration>{None}
}
type Endpoint=(String,u16,u32);

// Driver callbacks run independently of playback ticks (a paused UI has none).
// Wake the application only on a route change instead of polling in the UI.
type RouteSender = iced::futures::channel::mpsc::UnboundedSender<()>;
static ROUTE_WAKE: Mutex<Option<RouteSender>> = Mutex::new(None);
pub fn route_events() -> iced::futures::channel::mpsc::UnboundedReceiver<()> {
    let (tx, rx) = iced::futures::channel::mpsc::unbounded();
    *ROUTE_WAKE.lock().unwrap() = Some(tx);
    rx
}
fn route_changed() {
    if let Some(tx) = ROUTE_WAKE.lock().unwrap().as_ref() { let _ = tx.unbounded_send(()); }
}

const OUTPUT_MISSING: u32 = 1;
const OUTPUT_BUSY: u32 = 2;
const OUTPUT_STALLED: u32 = 3;
const RECOVER_FOR: Duration = Duration::from_secs(10);

fn retry_wait(elapsed: Duration, failures:u32) -> Option<Duration> {
    let left = RECOVER_FOR.checked_sub(elapsed)?;
    (!left.is_zero()).then(|| left.min(Duration::from_millis((180u64 << failures.min(3)).min(1200))))
}

fn resume_after_idle(old:&Option<Endpoint>, new:&Option<Endpoint>) -> bool {
    new.is_some() && old != new
}

// Keep the last explicit decision separate from a temporary pause caused by the driver.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
enum PlayIntent { #[default] Follow, Resume, Pause }
impl PlayIntent {
    fn play(self, same:bool, was_playing:bool)->bool {
        self==Self::Resume || (self==Self::Follow && same && was_playing)
    }
}

// WASAPI and Bluetooth drivers can stall in open/configure. A late successful open
// must never acquire the mixer. Limit abandoned driver calls even after long sleep.
fn bounded_driver<T:Send+'static>(calls:&Arc<AtomicUsize>, wait:Duration, job:impl FnOnce()->T+Send+'static)->Option<T>{
    driver_call(calls, 3, wait, job)
}

fn driver_call<T:Send+'static>(calls:&Arc<AtomicUsize>, limit:usize, wait:Duration, job:impl FnOnce()->T+Send+'static)->Option<T>{
    calls.fetch_update(Ordering::AcqRel,Ordering::Acquire,|n|(n<limit).then_some(n+1)).ok()?;
    let count=calls.clone();
    let (tx,rx)=mpsc::sync_channel(0);
    std::thread::spawn(move||{
        struct Claim(Arc<AtomicUsize>);
        impl Drop for Claim {fn drop(&mut self){self.0.fetch_sub(1,Ordering::AcqRel);}}
        let _claim=Claim(count);
        let _=tx.send(job());
    });
    rx.recv_timeout(wait).ok()
}
// WASAPI uses a virtual "default" handle. During a Bluetooth handover its
// metadata, mix format and stream can otherwise belong to different endpoints.
#[cfg(windows)]
fn fresh_windows_id() -> Option<rodio::cpal::DeviceId> {
    use windows::Win32::Media::Audio::{eConsole, eMultimedia, eRender, IMMDeviceEnumerator, MMDeviceEnumerator};
    use windows::Win32::System::Com::{CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_ALL, COINIT_MULTITHREADED};
    // Called on a bounded worker, after CPAL tried its cached enumerator.
    // Only Windows playback defaults are eligible. Never pick an arbitrary
    // speaker, monitor or communications endpoint by enumeration order.
    unsafe {
        let initialized = CoInitializeEx(None, COINIT_MULTITHREADED).is_ok();
        let id = (|| {
            let devices: IMMDeviceEnumerator = CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL).ok()?;
            let device = devices.GetDefaultAudioEndpoint(eRender, eConsole)
                .or_else(|_| devices.GetDefaultAudioEndpoint(eRender, eMultimedia)).ok()?;
            let ptr = device.GetId().ok()?;
            let value = ptr.to_string().ok();
            CoTaskMemFree(Some(ptr.0.cast()));
            value.filter(|s| !s.is_empty()).map(|s| rodio::cpal::DeviceId::new(rodio::cpal::HostId::Wasapi, s))
        })();
        if initialized { CoUninitialize(); }
        id
    }
}

#[cfg(test)]
static SIMULATE_NO_SINK: AtomicBool = AtomicBool::new(false);

fn system_output(pin:bool)->Option<rodio::cpal::Device> {
    #[cfg(test)]
    if SIMULATE_NO_SINK.load(Ordering::Acquire) {return None}
    use rodio::cpal::traits::HostTrait;
    let host=rodio::cpal::default_host();
    let default=host.default_output_device();
    #[cfg(windows)]
    {
        use rodio::cpal::traits::DeviceTrait;
        if let Some(raw)=default {
            if !pin {return Some(raw)}
            if let Ok(id)=raw.id() {
                if let Some(fixed)=host.device_by_id(&id) {return Some(fixed)}
                // Some drivers expose the default stream before enumeration.
                return (raw.id().ok().as_ref()==Some(&id)).then_some(raw)
            }
        }
        host.device_by_id(&fresh_windows_id()?)
    }
    #[cfg(not(windows))]
    { let _=pin; default }
}

fn route_key(device:&rodio::cpal::Device)->Endpoint {
    use rodio::cpal::traits::DeviceTrait;
    let id=device.id().map(|id|id.to_string()).unwrap_or_else(|_|{
        format!("unnamed:{}",device.description().ok().map(|d|d.name().to_owned()).unwrap_or_default())
    });
    #[cfg(target_os="linux")]
    let id=crate::linux::audio::endpoint(id);
    // Format negotiation can temporarily fail while the route already exists.
    // (0,0) is for comparison only, never passed to the mixer.
    let (channels,rate)=device.default_output_config().map(|c|(c.channels(),c.sample_rate())).unwrap_or_default();
    (id,channels,rate)
}

fn output_id()->Option<Endpoint>{
    system_output(false).map(|d|route_key(&d))
}

fn same_route(a:&Endpoint,b:&Endpoint)->bool{
    a.0==b.0 && (a.1==0 || b.1==0 || (a.1,a.2)==(b.1,b.2))
}

#[derive(Clone,Copy)]
struct OutputKind { bluetooth:bool, headphones:bool }

fn open_device(lost:Sender<()>,live:Arc<AtomicBool>)->Result<(MixerDeviceSink,Endpoint,String,OutputKind),String>{
    use rodio::cpal::{traits::DeviceTrait,DeviceType};
    let raw=system_output(true).ok_or("Нет выхода")?;
    let description=raw.description().ok();
    let bluetooth=description.as_ref().is_some_and(|d|d.interface_type()==rodio::cpal::InterfaceType::Bluetooth);
    let headphones=description.as_ref().is_some_and(|d| matches!(d.device_type(),DeviceType::Headphones|DeviceType::Headset));
    let name=description.map(|d|d.name().to_owned()).unwrap_or_default();
    let endpoint=route_key(&raw);
    // A missing mix format must not prevent rodio from trying supported
    // configurations on this very device. Never retry through another sink.
    let builder=DeviceSinkBuilder::from_device(raw.clone())
        .unwrap_or_else(|_| DeviceSinkBuilder::default().with_device(raw));
    let mut device=builder.with_error_callback(move |_e:rodio::cpal::Error|{
            if live.swap(false,Ordering::AcqRel){let _=lost.send(());}
        }).open_sink_or_fallback().map_err(|e|e.to_string())?;
    device.log_on_drop(false);
    #[cfg(target_os="linux")]
    let (name,bluetooth)=if endpoint.0.starts_with("pulse:bluez_") {
        (crate::linux::audio::device_name(&endpoint.0).unwrap_or_else(||"Bluetooth".into()),true)
    }else{(name,bluetooth)};
    Ok((device,endpoint,name,OutputKind{bluetooth,headphones}))
}

fn probe_due(old:&Option<Endpoint>,next:&Option<Endpoint>,elapsed:Duration,workers:usize)->bool{
    // Stable endpoint IDs can outlive a Bluetooth profile negotiation or sleep.
    // Bound the *rate* of attempts, not the lifetime of the user's session.
    resume_after_idle(old,next) || (next.is_some() && workers<2 && elapsed>=Duration::from_secs(5))
}

fn watch_device(slot:Weak<Mutex<Option<SendDevice>>>, relay:Relay, lost:mpsc::Receiver<()>, signal:Sender<()>,
                decks:Weak<[rodio::Player;2]>, reconnecting:Arc<AtomicBool>,mut live:Arc<AtomicBool>,
                mut endpoint:Option<Endpoint>, play_request:Arc<Mutex<PlayIntent>>,pan:crate::sq::Control,
                image_check:Arc<AtomicBool>,fault:Arc<AtomicU32>){
    std::thread::spawn(move||{
        let mut last=0;
        let mut misses=0;
        let probes=Arc::new(AtomicUsize::new(0));
        let opens=Arc::new(AtomicUsize::new(0));
        loop {
            let event=lost.recv_timeout(Duration::from_millis(850));
            if slot.strong_count()==0{return}
            if matches!(event,Err(RecvTimeoutError::Timeout)){
                let now=relay.heartbeat.load(Ordering::Relaxed);
                misses=if last==now {misses+1}else{0};
                last=now;
                if endpoint.is_some() && misses<3 && live.load(Ordering::Acquire) {
                    let current=bounded_driver(&probes, Duration::from_millis(650),output_id);
                    match current {
                        None => continue, // A slow probe alone is not a disconnect.
                        Some(Some(ref id)) if endpoint.as_ref().is_some_and(|old|same_route(old,id)) => continue,
                        _ => {}
                    }
                }
            }
            let intent=play_request.lock().unwrap();
            reconnecting.store(true,Ordering::Release);
            crate::smart_wave::output(None,true);
            // Do not continue a cabin calibration tone on a different device.
            image_check.store(false, Ordering::Release);
            live.store(false,Ordering::Release);
            let Some(outputs)=decks.upgrade() else{return};
            let resume=outputs.each_ref().map(|deck|!deck.is_paused());
            for deck in outputs.iter(){deck.pause();}
            drop(outputs);
            drop(intent);
            route_changed();
            let retired=slot.upgrade().and_then(|s|s.lock().ok()?.take());
            // CPAL joins its rendering thread on Drop. Do not join on the UI
            // thread or hold the lock while a Bluetooth endpoint is draining.
            if let Some(old)=retired { std::thread::spawn(move||drop(old)); }
            while lost.try_recv().is_ok(){}
            let mut started=std::time::Instant::now();
            let mut attempts=0u32;
            let mut manually_requested=false;
            loop {
                if slot.strong_count()==0{return}
                // Discard callbacks from a previous failed candidate before issuing
                // a fresh lease. Never drain after attaching a new live device.
                while lost.try_recv().is_ok(){}
                live=Arc::new(AtomicBool::new(true));
                let callback=signal.clone();
                let lease=live.clone();
                // Reserve one worker for an explicit retry if two opens are stuck in the OS.
                let wait=Duration::from_secs(3).min(RECOVER_FOR.saturating_sub(started.elapsed()));
                let limit=if manually_requested {3} else {2};
                let opened=driver_call(&opens,limit,wait,move||{
                    let (device,id,name,bt)=open_device(callback,lease.clone()).ok()?;
                    // Wait for this sink to actually pull audio. Silent probe keeps
                    // the queue and playhead untouched until the driver is ready.
                    let ready=Arc::new(AtomicBool::new(false));
                    let flag=ready.clone();
                    let silence=rodio::source::Zero::new(device.config().channel_count(), device.config().sample_rate())
                        .take_duration(Duration::from_millis(35))
                        .periodic_access(Duration::from_millis(5),move |_|flag.store(true,Ordering::Release));
                    device.mixer().add(silence);
                    for _ in 0..50 {
                        if !lease.load(Ordering::Acquire){return None}
                        if ready.load(Ordering::Acquire){
                            // A second switch can finish while the first device is still opening.
                            if !output_id().as_ref().is_some_and(|now|same_route(now,&id)) || !lease.load(Ordering::Acquire){return None}
                            return Some((SendDevice(device),id,name,bt))
                        }
                        std::thread::sleep(Duration::from_millis(20));
                    }
                    None
                }).flatten();
                if let Some((device,id,name,kind))=opened{
                    let Some(slot)=slot.upgrade() else{return};
                    pan.output_named(&id.0,&name);
                    crate::smart_wave::output(kind.bluetooth.then_some((id.0.as_str(),name.as_str())),false);
                    device.0.mixer().add(LiveRelay::new(&relay,live.clone()));
                    *slot.lock().unwrap()=Some(device);
                    let same=endpoint.as_ref().is_some_and(|old|old.0==id.0);
                    endpoint=Some(id);
                    misses=0;
                    last=relay.heartbeat.load(Ordering::Relaxed);
                    let mut intent=play_request.lock().unwrap();
                    let play=std::mem::take(&mut *intent);
                    if let Some(outputs)=decks.upgrade(){
                        for (i,d) in outputs.iter().enumerate(){if play.play(same || kind.bluetooth || kind.headphones || manually_requested,resume[i]){d.play()} else if play==PlayIntent::Pause {d.pause()}}
                    }
                    reconnecting.store(false,Ordering::Release);
                    drop(intent);
                    route_changed();
                    break
                }
                live.store(false,Ordering::Release);
                if let Some(delay)=retry_wait(started.elapsed(),attempts) {
                    // A failed probe's own callback must not create a busy retry loop.
                    std::thread::sleep(delay);
                    attempts+=1;
                    continue
                }
                // Park after the bounded recovery window. Probe only for a newly
                // available endpoint. A click can restart immediately, even for
                // the same device, without losing the paused mixer or play intent.
                let initial=bounded_driver(&probes, Duration::from_millis(650),output_id);
                let cause=match &initial {
                    Some(None)=>OUTPUT_MISSING,
                    Some(Some(_)) if opens.load(Ordering::Acquire)==0 => OUTPUT_BUSY,
                    _=>OUTPUT_STALLED,
                };
                let mut last_seen=initial.flatten();
                let parked=std::time::Instant::now();
                while lost.try_recv().is_ok(){}
                fault.store(cause,Ordering::Release);
                route_changed();
                loop {
                    if slot.strong_count()==0{return}
                    let _=lost.recv_timeout(Duration::from_secs(2));
                    if fault.load(Ordering::Acquire)==0 {
                        manually_requested=true;
                        break
                    }
                    if let Some(next)=bounded_driver(&probes,Duration::from_millis(650),output_id) {
                        if probe_due(&last_seen,&next,parked.elapsed(),opens.load(Ordering::Acquire)) {
                            manually_requested=false;
                            break
                        }
                        last_seen=next;
                    }
                }
                fault.store(0,Ordering::Release);
                route_changed();
                attempts=0;
                started=std::time::Instant::now();
            }
        }
    });
}

/// Обёртка над декодером, которая пассивно снимает аудио-профиль трека при первом прослушивании.
struct ProfileTap<S: Source> {
    inner: S,
    track_id: String,
    analyzer: crate::audio_profile::StreamingAnalyzer,
    saved: bool,
}

impl<S: Source> ProfileTap<S> {
    fn new(inner: S, track_id: String) -> Self {
        let analyzer = crate::audio_profile::StreamingAnalyzer::new(
            inner.channels().get(),
            inner.sample_rate().get(),
        );
        Self { inner, track_id, analyzer, saved: false }
    }

    fn flush_if_ready(&mut self, force: bool) {
        if self.saved {
            return;
        }
        if self.analyzer.ready() || (force && self.analyzer.has_minimum()) {
            // A silent or side-only recording may have no profile. Do not
            // run a full analysis again on every sample after that point.
            self.saved = true;
            if let Some(profile) = self.analyzer.finalize() {
                crate::audio_profile::put(&self.track_id, profile);
            }
        }
    }
}

impl<S: Source> Iterator for ProfileTap<S> {
    type Item = rodio::Sample;

    fn next(&mut self) -> Option<Self::Item> {
        let sample = self.inner.next();
        match sample {
            Some(s) => {
                if !self.saved {
                    self.analyzer.push_sample(s);
                    if self.analyzer.ready() {
                        self.flush_if_ready(false);
                    }
                }
            }
            None => self.flush_if_ready(true),
        }
        sample
    }
}

impl<S: Source> Source for ProfileTap<S> {
    fn current_span_len(&self) -> Option<usize> {
        self.inner.current_span_len()
    }

    fn channels(&self) -> ChannelCount {
        self.inner.channels()
    }

    fn sample_rate(&self) -> SampleRate {
        self.inner.sample_rate()
    }

    fn total_duration(&self) -> Option<Duration> {
        self.inner.total_duration()
    }

    fn try_seek(&mut self, position: Duration) -> Result<(), SeekError> {
        self.inner.try_seek(position)
    }
}

impl<S: Source> Drop for ProfileTap<S> {
    fn drop(&mut self) {
        self.flush_if_ready(true);
    }
}

/// Скачивает (до ~6 МБ) и тихо анализирует профиль трека без вывода на звуковое устройство.
pub fn analyze_file_info(info: &FileInfo) -> Result<crate::audio_profile::AudioProfile, String> {
    if let Some(local_path) = info.url.strip_prefix(crate::uncensor::LOCAL) {
        let path = Path::new(local_path);
        let len = std::fs::metadata(path).map_err(|e| e.to_string())?.len();
        let progress = Arc::new(Progress::default());
        progress.written.store(len, Ordering::Release);
        progress.finished.store(true, Ordering::Release);
        return analyze_local_file(path, progress, len, &info.codec);
    }

    const MAX_ANALYZE_BYTES: u64 = 6 * 1024 * 1024;
    static ANALYZE_SEQ: AtomicU64 = AtomicU64::new(1);
    let seq = ANALYZE_SEQ.fetch_add(1, Ordering::Relaxed);
    let temp = std::env::temp_dir().join(format!("asis-windows-analyze-{}-{seq}.part", std::process::id()));
    struct Cleanup(PathBuf);
    impl Drop for Cleanup {
        fn drop(&mut self) {
            let _ = std::fs::remove_file(&self.0);
        }
    }
    let _cleanup = Cleanup(temp.clone());

    let mut cipher = Cipher::new(info.key.as_deref())?;
    let agent = agent();
    let (mut body, full_len) = request(&agent, &info.url, 0)?;
    let target = full_len.min(MAX_ANALYZE_BYTES);
    let mut out = File::create(&temp).map_err(|e| e.to_string())?;
    let mut written = 0u64;
    let mut buf = vec![0u8; 64 * 1024];
    while written < target {
        let max = ((target - written) as usize).min(buf.len());
        match body.read(&mut buf[..max]) {
            Ok(0) => break,
            Ok(n) => {
                cipher.apply(&mut buf[..n]);
                out.write_all(&buf[..n]).map_err(|e| e.to_string())?;
                written += n as u64;
            }
            Err(_) => break,
        }
    }
    drop(out);
    if written == 0 {
        return Err("Пустой аудиофайл для анализа".into());
    }
    let progress = Arc::new(Progress::default());
    progress.written.store(written, Ordering::Release);
    progress.finished.store(true, Ordering::Release);
    analyze_local_file(&temp, progress, written, &info.codec)
}

fn open_analysis(path: &Path, progress: Arc<Progress>, len: u64, codec: &str) -> Result<Box<dyn Source + Send>, String> {
    let reader = Reader { file: File::open(path).map_err(|e| e.to_string())?, pos: 0, len, progress };
    decode_source(reader, len, codec)
}

fn decode_source(reader: impl Read + Seek + Send + Sync + 'static, len: u64, codec: &str) -> Result<Box<dyn Source + Send>, String> {
    let decoder: Box<dyn Source + Send> = if codec.starts_with("he-aac") {
        Box::new(crate::heaac::HeAac::new(reader, len)?)
    } else {
        Box::new(
            Decoder::builder()
                .with_data(reader)
                .with_byte_len(len)
                .with_seekable(true)
                .with_hint(hint(codec))
                .build()
                .map_err(|e| format!("Не удалось разобрать аудио для анализа: {e}"))?,
        )
    };
    Ok(decoder)
}

// A bounded, decoded excerpt never occupies a deck, reports a play, or touches the queue.
pub fn calibration_excerpt(
    local: Option<(PathBuf, String)>, id: &str, token: Option<String>, stop: &AtomicBool,
    duration_ms: u64, cap: Option<u64>,
) -> Option<rodio::buffer::SamplesBuffer> {
    short_excerpt(local,id,token,stop,duration_ms,cap,None)
}

pub fn issue_excerpt(local:Option<(PathBuf,String)>,track:&crate::api::Track,
    token:Option<String>,stop:&AtomicBool,cap:Option<u64>,at:Duration)->Option<rodio::buffer::SamplesBuffer>{
    if !crate::sharing::public_track_id(&track.id) || track.ugc || at>track.duration || track.duration.is_zero(){return None}
    short_excerpt(local,&track.id,token,stop,track.duration.as_millis() as u64,cap,Some(at))
}

fn excerpt_at(mut source:impl Source,stop:&AtomicBool,at:Option<Duration>)->Option<rodio::buffer::SamplesBuffer>{
    if stop.load(Ordering::Acquire){return None}
    if let Some(at)=at{
        if source.total_duration().is_some_and(|len|at>len+Duration::from_secs(1)){return None}
        let start=at.saturating_sub(Duration::from_secs(4));
        if !start.is_zero(){source.try_seek(start).ok()?}
    }
    excerpt(source,stop)
}

fn short_excerpt(local:Option<(PathBuf,String)>,id:&str,token:Option<String>,stop:&AtomicBool,
    duration_ms:u64,cap:Option<u64>,at:Option<Duration>)->Option<rodio::buffer::SamplesBuffer>{
    if let Some((path, codec)) = local {
        if let Ok(file) = File::open(path) {
            if let Some(source) = file.metadata().ok().and_then(|m| decode_source(file, m.len(), &codec).ok()) {
                if let Some(audio)=excerpt_at(source,stop,at){return Some(audio)}
            }
        }
    }
    let token = token?;
    for quality in [crate::SMART_PREVIEW, crate::Quality::Normal.code()] {
        // A service trailer has an unrelated time origin and cannot be used for a report.
        if at.is_some() && quality==crate::SMART_PREVIEW{continue}
        if stop.load(Ordering::Relaxed) { return None; }
        let candidate = match cap {
            Some(max) => crate::traffic::select(id, duration_ms, &token, max, quality == crate::SMART_PREVIEW).ok().flatten(),
            None => crate::api::service_info(id, quality, &token, duration_ms).ok(),
        };
        let Some(info) = candidate else { continue };
        if stop.load(Ordering::Relaxed) { return None; }
        let Ok((mut body, length)) = request(&agent(), &info.url, 0) else { continue };
        let mut cipher = Cipher::new(info.key.as_deref()).ok()?;
        // Limit fallback traffic even if a provider only has a full track.
        // For random access keep the complete compressed seek table, with a firm
        // traffic/memory cap. Do not retry with a different recording on failure.
        let limit = if at.is_some(){
            if length>24*1024*1024{return None}
            length as usize
        }else{length.min(2 * 1024 * 1024) as usize};
        let mut bytes = vec![0; limit];
        let mut pos = 0;
        while pos < limit {
            if stop.load(Ordering::Relaxed) { return None; }
            let Ok(n) = body.read(&mut bytes[pos..]) else { break };
            if n == 0 { break; }
            cipher.apply(&mut bytes[pos..pos+n]);
            pos += n;
        }
        if at.is_some() && pos!=limit{return None}
        bytes.truncate(pos);
        if let Ok(source) = decode_source(io::Cursor::new(bytes), pos as u64, &info.codec) {
            if let Some(clip) = excerpt_at(source, stop,at) { return Some(clip); }
        }
    }
    None
}

pub(crate) fn excerpt(source: impl Source, stop: &AtomicBool) -> Option<rodio::buffer::SamplesBuffer> {
    let (channels, rate) = (source.channels(), source.sample_rate());
    let width = channels.get() as usize;
    let hz = rate.get() as usize;
    if width > 2 || hz > 192_000 { return None; }
    let mut samples = Vec::new();
    for (i, sample) in source.take(hz * width * 15).enumerate() {
        if i % 4096 == 0 && stop.load(Ordering::Relaxed) { return None; }
        samples.push(sample);
    }
    let frames = samples.len() / width;
    if frames < hz / 2 || frames == 0 { return None; }
    samples.truncate(frames * width);
    for (i, frame) in samples.chunks_exact_mut(width).enumerate() {
        let gain = (i as f32 / (hz as f32 * 0.06)).min((frames - 1 - i) as f32 / (hz as f32 * 0.45)).min(1.);
        frame.iter_mut().for_each(|s| *s *= gain);
    }
    Some(rodio::buffer::SamplesBuffer::new(channels, rate, samples))
}

#[cfg(test)]
#[test]
fn issue_excerpt_seeks_before_mark_and_never_plays_a_wrong_intro() {
    let data:Vec<_>=(0..8000*40).map(|i|if (8000*24..8000*25).contains(&i){0.25}else{0.}).collect();
    let source=rodio::buffer::SamplesBuffer::new(ChannelCount::new(1).unwrap(),SampleRate::new(8000).unwrap(),data);
    let at=Some(Duration::from_secs(24));
    let cancel=AtomicBool::new(false);
    let clip=excerpt_at(source.clone(),&cancel,at).unwrap().collect::<Vec<_>>();
    assert_eq!(clip.len(),8000*15);
    assert_eq!(clip[8000*2],0.);
    assert_eq!(clip[8000*4+10],0.25);
    assert!(excerpt_at(source.clone(),&cancel,Some(Duration::from_secs(73))).is_none());
    assert!(excerpt_at(source,&AtomicBool::new(true),at).is_none());
}

#[cfg(test)]
#[test]
fn calibration_excerpt_is_bounded_cancellable_and_fades_both_channels() {
    let audio = rodio::buffer::SamplesBuffer::new(ChannelCount::new(2).unwrap(), SampleRate::new(8000).unwrap(), vec![0.5; 16_000 * 20]);
    assert!(excerpt(audio.clone(),&AtomicBool::new(true)).is_none());
    let samples = excerpt(audio,&AtomicBool::new(false)).unwrap().collect::<Vec<_>>();
    assert_eq!(samples.len(), 16_000 * 15);
    assert_eq!(&samples[..2], &[0.,0.]);
    assert_eq!(&samples[16000..16002], &[0.5,0.5]);
    assert_eq!(&samples[samples.len()-2..], &[0.,0.]);
}

fn analyze_local_file(path: &Path, progress: Arc<Progress>, len: u64, codec: &str) -> Result<crate::audio_profile::AudioProfile, String> {
    let mut decoder = open_analysis(path, progress, len, codec)?;
    let channels = decoder.channels().get();
    let rate = decoder.sample_rate().get();
    let mut analyzer = crate::audio_profile::StreamingAnalyzer::new(channels, rate);
    let max_samples = (rate as usize) * (channels.max(1) as usize) * 75;
    for sample in decoder.by_ref().take(max_samples) {
        analyzer.push_sample(sample);
    }
    analyzer
        .finalize()
        .ok_or_else(|| "Недостаточно аудиоданных для анализа".to_string())
}

// rodio::Player::clear waits until the next render callback. That may never
// happen after a headset disconnects. Mark just the existing sources to skip.
fn discard_queue(out: &rodio::Player) {
    out.pause();
    for _ in 0..out.len() { out.skip_one(); }
}

impl Player {
    pub fn new() -> Result<Self, String> {
        let (signal, lost) = mpsc::channel();
        let live=Arc::new(AtomicBool::new(true));
        // Never call a Bluetooth driver synchronously on the GUI thread. If the
        // cold open is slow, retain an operable stereo mixer and let the watcher
        // finish the connection. A late initial sink has no access to the mixer.
        let callback=signal.clone();
        let lease=live.clone();
        let opened=bounded_driver(&Arc::default(),Duration::from_millis(120),move ||
            open_device(callback,lease).ok().map(|(sink,id,name,bt)|(SendDevice(sink),id,name,bt))
        ).flatten();
        if opened.is_none(){live.store(false,Ordering::Release);}
        // Do not lock the whole listening session to the hands-free mix format.
        let (channels,rate)=opened.as_ref().filter(|(d,_,_,_)|d.0.config().channel_count().get()==2 && d.0.config().sample_rate().get()>=44100).map(|(d,_,_,_)|(d.0.config().channel_count(),d.0.config().sample_rate()))
            .unwrap_or((ChannelCount::new(2).unwrap(),SampleRate::new(48000).unwrap()));
        let (mixer, source) = rodio::mixer::mixer(channels, rate);
        let relay = Relay {
            boost: Arc::default(), source: Arc::new(Mutex::new((source, Bands::new(channels, rate, Default::default()),
                Spectrum::new(channels, rate, Default::default())))),
            channels, rate, heartbeat: Arc::default(), samples: 0, want_levels: Arc::default(), want_spectrum: Arc::default(),
        };
        let endpoint=opened.as_ref().map(|(_,id,_,_)|id.clone());
        let label=opened.as_ref().map(|(_,_,name,_)|name.clone()).unwrap_or_default();
        crate::smart_wave::output(opened.as_ref().filter(|v|v.3.bluetooth).map(|v|(v.1.0.as_str(),label.as_str())),opened.is_none());
        let slot=Arc::new(Mutex::new(opened.map(|(device,_,_,_)|{
            device.0.mixer().add(LiveRelay::new(&relay,live.clone()));device
        })));
        let player = Self::connected(&mixer, &relay, slot.clone(), signal.clone());
        if let Some(id)=&endpoint{player.pan.output_named(&id.0,&label);}
        if endpoint.is_none(){player.reconnecting.store(true,Ordering::Release);let _=signal.send(());}
        watch_device(Arc::downgrade(&slot),relay,lost,signal.clone(),Arc::downgrade(&player.outputs),
            player.reconnecting.clone(),live,endpoint,player.play_request.clone(),player.pan.clone(),
            player.image_check.clone(),player.output_fault.clone());
        Ok(player)
    }

    fn connected(mixer: &rodio::mixer::Mixer, relay: &Relay, slot: Arc<Mutex<Option<SendDevice>>>, signal: Sender<()>) -> Self {
        // An empty rodio queue starts in mono at 48 kHz. A mixer attached at
        // that point can interpret the first stereo block as repeated mono
        // frames. Seed both queues in Pan's stereo layout at the mix rate
        // and consume one silent frame before handing them to the mixer.
        let outputs = std::array::from_fn(|_| {
            let (player, mut queue) = rodio::Player::new();
            player.append(rodio::source::Zero::new_samples(ChannelCount::new(2).unwrap(), relay.rate, 0));
            let _ = queue.nth(1);
            mixer.add(queue);
            player
        });
        let control = relay.source.lock().unwrap();
        let pan = crate::sq::Control::default();
        Self {
            outputs: Arc::new(outputs),
            output_rate: relay.rate,
            output_channels: relay.channels,
            deck_access: Arc::default(),
            decoder_access:Arc::default(),
            playback_levels: Arc::default(),
            active: Arc::default(),
            fade_out: Arc::default(),
            pending_fade_out: Arc::default(),
            fade_in: Arc::default(),
            fading: Arc::default(),
            current: Arc::default(),
            current_file: Arc::default(),
            prepared: Arc::default(),
            preparing: Arc::default(),
            generation: Arc::default(),
            hold: Arc::default(),
            eq: pan.eq.clone(),
            speed: Speed::default(),
            reverb: crate::reverb::Amount::default(),
            eight_d: crate::spatial::Shared::default(),
            pan, strict: Arc::default(), checked: Arc::default(),
            recording: Arc::default(),
            ending: Arc::default(),
            reference: Arc::new(rodio::Player::connect_new(mixer)),
            image_check: Arc::default(),
            clock: Arc::default(),
            _device: slot,
            reconnecting: Arc::default(),
            output_fault: Arc::default(),
            device_lost: signal,
            play_request: Arc::default(),
            levels: control.1.out.clone(),
            spectrum: control.2.out.clone(),
            want_levels: relay.want_levels.clone(),
            want_spectrum: relay.want_spectrum.clone(),
            boost: relay.boost.clone(),
        }
    }

    fn temp_path(generation: u64) -> PathBuf {
        std::env::temp_dir().join(format!("asis-windows-{}-{generation}.part", std::process::id()))
    }

    /// Вывод играющего трека.
    fn output(&self) -> &rodio::Player {
        &self.outputs[self.active.load(Ordering::Acquire)]
    }

    /// Убирает трек, который затихал после перехода, и его файл.
    fn clear_fading(&self) {
        discard_queue(&self.outputs[1 - self.active.load(Ordering::Acquire)]);
        if let Some((progress, file)) = self.fading.lock().unwrap().take() {
            if let Some(progress) = progress {
                progress.cancel();
            }
            if let Some(file) = file {
                let _ = std::fs::remove_file(file);
            }
        }
    }

    /// Останавливает текущий трек и отменяет его загрузку. Вернёт номер нового запуска.

    pub fn set_strict(&self, strict: bool) { self.strict.store(strict, Ordering::Release); }
    pub fn checked_label(&self,generation:u64)->Option<String>{
        self.checked.lock().unwrap().as_ref().filter(|(g,_)| *g==generation).map(|(_,s)|s.clone())
    }
    pub fn recording(&self) -> Option<Recording> {
        self.recording.lock().ok()?.as_ref().filter(|r| r.current()).cloned()
    }

    pub fn repeated_seam(&self) -> Option<f32> {
        self.recording()?.seam.lock().unwrap().repeated.as_ref().map(|(_,r)|r.seconds())
    }

    pub fn recording_duration(&self) -> Option<Duration> {
        self.recording.lock().ok()?.as_ref().filter(|r| r.current())?.duration
    }

    // Called on ticks. A change of queue, quality or source supersedes the
    // previous job. Both decoders are independent readers of complete files.
    pub fn probe_album(&self, key: &str, local: Option<(PathBuf, String)>) {
        let Some(old) = self.recording().filter(Recording::complete) else { return };
        let mut probe = old.seam.lock().unwrap();
        if probe.inside_tail || probe.key == key { return; }
        let (path, codec, ready) = if let Some((path, codec)) = local {
            (path, codec, None)
        } else {
            let slot = self.prepared.lock().unwrap();
            let Some(song) = slot.as_ref().filter(|s| s.key == key
                && s.len > 0 && s.progress.written.load(Ordering::Acquire) >= s.len) else { return };
            (song.path.clone(), song.codec.clone(), Some((song.progress.clone(), song.len)))
        };
        let key = key.to_owned();
        probe.key = key.clone();
        probe.repeated = None;
        drop(probe);
        std::thread::spawn(move || {
            let (progress, len) = if let Some(ready) = ready { ready } else {
                let Ok(meta) = path.metadata() else { return };
                let progress = Arc::new(Progress::default());
                progress.written.store(meta.len(), Ordering::Release);
                progress.finished.store(true, Ordering::Release);
                (progress, meta.len())
            };
            let Ok(mut a) = old.open() else { return };
            let Ok(mut b) = open_analysis(&path, progress.clone(), len, &codec) else { return };
            let Some(repeated) = crate::dj::seam::detect(&mut *a, &mut *b) else { return };
            let mut probe = old.seam.lock().unwrap();
            if old.current() && !progress.cancelled.load(Ordering::Acquire) && !probe.inside_tail && probe.key == key {
                probe.repeated = Some((path, repeated));
            }
        });
    }
    pub fn reference_playing(&self)->bool { !self.reference.empty() }
    pub fn play_excerpt(&self, audio: rodio::buffer::SamplesBuffer, volume: f32) {
        self.end_reference();
        self.reference_volume(volume);
        self.reference.append(audio);
        self.reference.play();
    }
    pub fn end_reference(&self) {
        self.image_check.store(false, Ordering::Release);
        if !self.reference.empty() { discard_queue(&self.reference); }
    }
    pub fn reference_volume(&self, volume:f32) { self.reference.set_volume(volume.clamp(0.,1.)); }
    pub fn play_reference(&self,path:&Path,volume:f32)->Result<(),String>{
        let file = File::open(path).map_err(|_|"Нет доступа к файлу")?;
        self.play_reference_file(file, path.extension().unwrap_or_default().eq_ignore_ascii_case("wav"), volume)
    }
    pub fn play_reference_file(&self,file:File,wav:bool,volume:f32)->Result<(),String>{
        let decoded: Box<dyn Source + Send> = if wav {
            Box::new(crate::sq::Pcm::from_file(file)?)
        } else {
            Box::new(Decoder::try_from(file).map_err(|_| "Не удалось открыть эталон")?)
        };
        self.end_reference();
        self.start_sq_reference(decoded, volume);
        Ok(())
    }
    fn start_sq_reference(&self, source: impl Source + Send + 'static, volume:f32) {
        self.boost.store(false, Ordering::Release);
        self.reference_volume(volume);
        self.reference.append(crate::sq::Pan::new(source, self.pan.clone()));
        self.reference.play();
    }

    pub fn play_image_check(&self, volume:f32) -> Result<(),String> {
        let _intent = self.play_request.lock().unwrap();
        if self.reconnecting() {
            return Err("Дождитесь подключения аудиовыхода".into());
        }
        self.end_reference();
        self.image_check.store(true, Ordering::Release);
        self.start_sq_reference(sq_check::Signal::new(self.image_check.clone()), volume);
        Ok(())
    }

    pub fn image_check_playing(&self) -> bool {
        self.image_check.load(Ordering::Acquire) && self.reference_playing()
    }

    pub fn image_check_label(&self) -> Option<&'static str> {
        self.image_check_playing().then(|| sq_check::label(self.reference.get_pos()))
    }

    pub fn stop(&self) -> u64 {
        *self.play_request.lock().unwrap()=PlayIntent::Pause;
        // Invalidate queued requests and unblock an active decoder before
        // waiting for an old seek to relinquish the audio output.
        let generation = self.generation.fetch_add(1, Ordering::AcqRel) + 1;
        if let Some(old) = self.current.lock().unwrap().take() {
            old.cancel();
        }
        let _access = self.deck_access.lock().unwrap();
        self.end_reference();
        self.clear_fading();
        *self.pending_fade_out.lock().unwrap() = None;
        self.fade_in.lock().unwrap().take();
        discard_queue(self.output());
        let _ = std::fs::remove_file(Self::temp_path(generation - 1));
        if let Some(file) = self.current_file.lock().unwrap().take() {
            let _ = std::fs::remove_file(file);
        }
        generation
    }

    /// Начинает переход: играющий трек затихает между `out` и там кончается, следующий
    /// запуск нарастает между `fade_in` на другом выводе. Вернёт номер нового запуска.
    pub fn crossfade(&self, out: (f32, f32), fade_in: (f32, f32), dj: bool, brake: f32) -> u64 {
        let _access = self.deck_access.lock().unwrap();
        self.clear_fading();
        let old_fade = self.fade_out.lock().unwrap().take();
        let generation = self.generation.load(Ordering::Acquire);
        let progress = self.current.lock().unwrap().take();
        let file = self.current_file.lock().unwrap().take().unwrap_or_else(|| Self::temp_path(generation));
        *self.fading.lock().unwrap() = Some((progress, Some(file)));
        self.active.fetch_xor(1, Ordering::AcqRel);
        discard_queue(self.output());
        *self.fade_in.lock().unwrap() = Some((fade_in, dj && fade_in.1 > fade_in.0, brake));
        self.hold.store(false, Ordering::Release);
        let new_gen = self.generation.fetch_add(1, Ordering::AcqRel) + 1;
        *self.pending_fade_out.lock().unwrap() = old_fade.map(|fade| (new_gen, fade, out));
        new_gen
    }

    /// Блокирует поток до начала звука, поэтому зовётся в фоне.
    pub fn play(&self, generation: u64, info: &FileInfo) -> Result<(), String> {
        self.play_for(generation, None, info)
    }

    // A previous metadata request may finish after a skip or source switch.
    // Do not let it replace the active cancellation token or start a download.
    fn attach_progress(&self, generation: u64, progress: &Arc<Progress>, temp: Option<&Path>) -> Result<(),String> {
        let mut current = self.current.lock().unwrap();
        if self.generation.load(Ordering::Acquire) != generation { return Err("Отменено".into()); }
        if let Some(path) = temp { *self.current_file.lock().unwrap() = Some(path.to_owned()); }
        *current = Some(progress.clone());
        Ok(())
    }

    pub fn play_for(&self, generation: u64, track: Option<&Track>, info: &FileInfo) -> Result<(), String> {
        let path = Self::temp_path(generation);
        let progress = Arc::new(Progress::default());
        self.attach_progress(generation,&progress,None)?;
        let len = download(info, &path, progress.clone())?;
        self.start(generation, track, Origin::stream(info), &path, progress, len, &info.codec)
    }

    /// Играет скачанный файл: он уже целиком на диске и после трека не удаляется.
    pub fn play_file(&self, generation: u64, path: &Path, codec: &str) -> Result<(), String> {
        self.play_file_for(generation, None, false, path, codec)
    }

    pub fn play_file_for(&self, generation: u64, track: Option<&Track>, original: bool, path: &Path, codec: &str) -> Result<(), String> {
        let len = std::fs::metadata(path).map_err(|_| "Скачанный файл пропал".to_string())?.len();
        let progress = Arc::new(Progress::default());
        progress.written.store(len, Ordering::Release);
        progress.finished.store(true, Ordering::Release);
        self.attach_progress(generation,&progress,None)?;
        self.start(generation, track, Origin::file(track, original), path, progress, len, codec)
    }

    pub fn invalidate_preload(&self) -> u64 {
        let mut state=self.preparing.lock().unwrap();
        state.0=state.0.wrapping_add(1);
        if let Some((_,progress))=state.1.take() {progress.cancel();}
        if let Some(old)=self.prepared.lock().unwrap().take() {old.discard();}
        state.0
    }

    pub fn reserve_preload(&self,key:&str) -> u64 {
        let request=self.invalidate_preload();
        let mut state=self.preparing.lock().unwrap();
        if state.0==request {
            state.1=Some((key.to_owned(),Arc::new(Progress::default())));
        }
        request
    }

    /// The reservation exists even while only metadata is loading. Manual
    /// "next" can wait on it instead of downloading a large replacement twice.
    pub fn preload(&self,request:u64,key:&str,resolve:impl FnOnce()->Option<FileInfo>) -> Result<(),String> {
        let progress={
            let state=self.preparing.lock().unwrap();
            if state.0!=request {return Err("Отменено".into());}
            state.1.as_ref().map(|(_,p)|p.clone()).ok_or("Отменено")?
        };
        let result=resolve().ok_or_else(||"Нет подходящего варианта".to_string()).and_then(|info|{
            if progress.cancelled.load(Ordering::Acquire) {return Err("Отменено".into());}
            let path=std::env::temp_dir().join(format!("asis-windows-{}-next-{request}-{key}.part",std::process::id()));
            let len=download(&info,&path,progress.clone())?;
            Ok(Prepared{key:key.to_owned(),origin:Origin::stream(&info),codec:info.codec.clone(),sound:info.sound(),path,progress,len})
        });
        let mut state=self.preparing.lock().unwrap();
        if state.0!=request {
            if let Ok(new)=result {new.discard();}
            return Err("Отменено".into());
        }
        state.1=None;
        if let Some(old)=self.prepared.lock().unwrap().replace(result?) {old.discard();}
        Ok(())
    }

    // Reuse the preloaded bytes, including streamed and personal files. No
    // second network request, no reading or decoding on the UI thread.
    pub fn profile_next(&self, id: &str, key: &str, duration: Duration, local: Option<(PathBuf, String)>) {
        if crate::dj::has_head(id) { return; }
        let (path, codec, len, progress) = if let Some((path, codec)) = local {
            let Ok(meta) = path.metadata() else { return };
            let progress = Arc::new(Progress::default());
            progress.written.store(meta.len(), Ordering::Release);
            progress.finished.store(true, Ordering::Release);
            (path, codec, meta.len(), progress)
        } else {
            let slot = self.prepared.lock().unwrap();
            let Some(song) = slot.as_ref().filter(|s| s.key == key) else { return };
            (song.path.clone(), song.codec.clone(), song.len, song.progress.clone())
        };
        if let Ok(mut source) = open_analysis(&path, progress.clone(), len, &codec) {
            crate::dj::analyze(id, &mut *source, duration, false);
        }
        if !progress.cancelled.load(Ordering::Acquire) && crate::audio_profile::get(id).is_none() {
            if let Ok(profile) = analyze_local_file(&path, progress.clone(), len, &codec) {
                if !progress.cancelled.load(Ordering::Acquire) { crate::audio_profile::put(id, profile); }
            }
        }
    }

    /// Запускает подготовленный файл. `None` — такого нет, файл надо запросить обычным путём.
    pub fn play_prepared(&self, generation: u64, key: &str) -> Option<Result<crate::api::Sound, String>> {
        self.play_prepared_for(generation, None, key)
    }

    pub fn play_prepared_for(&self, generation: u64, track: Option<&Track>, key: &str) -> Option<Result<crate::api::Sound, String>> {
        while self.preparing.lock().unwrap().1.as_ref().is_some_and(|(k,_)|k==key) {
            if self.generation.load(Ordering::Acquire)!=generation {return Some(Err("Отменено".into()));}
            std::thread::sleep(WAIT);
        }
        if self.generation.load(Ordering::Acquire)!=generation {return Some(Err("Отменено".into()));}
        let prepared = {
            let mut slot = self.prepared.lock().unwrap();
            if slot.as_ref().is_none_or(|p| p.key != key) {
                return None;
            }
            slot.take()?
        };
        if let Err(e) = self.attach_progress(generation,&prepared.progress,Some(&prepared.path)) {
            prepared.discard();
            return Some(Err(e));
        }
        Some(self.start(generation, track, prepared.origin, &prepared.path, prepared.progress, prepared.len, &prepared.codec).map(|()| prepared.sound))
    }

    fn start(&self, generation: u64, track: Option<&Track>, origin: Origin, path: &Path, progress: Arc<Progress>, len: u64, codec: &str) -> Result<(), String> {
        let open = || -> Result<Reader, String> {
            Ok(Reader { file: File::open(path).map_err(|e| e.to_string())?, pos: 0, len, progress: progress.clone() })
        };
        let probe = crate::hires::probe(open()?, false, false)?;
        let verified = probe.verified;
        if verified.is_none() && (self.strict.load(Ordering::Acquire) || crate::hires::flac(codec)) {
            progress.cancel();
            return Err(crate::hires::NO_FLAC.into());
        }
        let codec = verified.as_ref().map_or(codec, |v|v.codec);
        let reader = open()?;
        // HE-AAC целиком понимает только декодер Windows, остальное — symphonia внутри rodio.
        let mut decoder: Box<dyn Source + Send> = if codec.starts_with("he-aac") {
            Box::new(crate::heaac::HeAac::new(reader, len)?)
        } else {
            Box::new(
                Decoder::builder()
                    .with_data(reader)
                    .with_byte_len(len)
                    .with_seekable(true)
                    .with_hint(hint(codec))
                    .build()
                    .map_err(|e| format!("Не удалось прочитать файл трека: {e}"))?,
            )
        };
        // Пока декодер открывался, могли включить другой трек.
        let access = self.deck_access.lock().unwrap();
        if self.generation.load(Ordering::Acquire) != generation {
            let mut slot = self.pending_fade_out.lock().unwrap();
            if slot.as_ref().is_some_and(|(gen, _, _)| *gen == generation) {
                *slot = None;
            }
            return Ok(());
        }
        let incoming = *self.fade_in.lock().unwrap();
        let repeat = {
            let mut slot = self.recording.lock().unwrap();
            if self.generation.load(Ordering::Acquire) != generation { return Ok(()); }
            let repeat = slot.as_ref().filter(|old| old.generation.wrapping_add(1) == generation
                && incoming.is_some_and(|(span, _, _)| span == (0., 0.))
                && !old.progress.cancelled.load(Ordering::Acquire))
                .and_then(|old| old.seam.lock().unwrap().repeated.take())
                .filter(|(candidate, _)| candidate == path);
            *slot = Some(Recording {
                path: path.to_owned(), progress: progress.clone(), generation,
                player_generation: self.generation.clone(), len, codec: codec.to_owned(),
                channels: decoder.channels().get(), rate: decoder.sample_rate().get(),
                verified: verified.as_ref().map(|s| s.label.clone()),
                container: probe.container,
                bits: verified.as_ref().and_then(|s| s.bits),
                duration: verified.as_ref().and_then(|s| s.duration)
                    .or_else(|| decoder.total_duration().filter(|d| !d.is_zero()))
                    .or_else(|| track.map(|t| t.duration)),
                origin: origin.name,
                reported_kbps: origin.reported_kbps,
                seam: Arc::default(),
            });
            repeat
        };
        *self.checked.lock().unwrap() = verified.map(|s|(generation,s.label));
        let mut offset = incoming.map_or(0., |(w, _, _)| w.0).max(0.);
        drop(access);
        // Seek and prime the PCM queue on the startup thread. Preloading
        // compressed bytes alone does not protect the mixer from decode
        // bursts, disk writes or analysis on two decks at the same time.
        let seek_failed = offset >= 0.08 && decoder.try_seek(Duration::from_secs_f32(offset)).is_err();
        if seek_failed || offset < 0.08 { offset = 0.; }
        if let Some((_, repeat)) = repeat {
            if let Some(seconds) = repeat.consume(&mut *decoder) { offset = seconds; }
            else { decoder = decode_source(open()?, len, codec)?; }
        }
        let tapped: Box<dyn Source + Send> = match track.map(|t| t.id.as_str()).filter(|id| crate::audio_profile::get(id).is_none()) {
            Some(id) => Box::new(ProfileTap::new(decoder, id.to_string())),
            None => decoder,
        };
        let ready = read_ahead::ReadAhead::new(tapped, self.output_rate, incoming.is_some())?;
        self.enqueue(generation, track, origin.original, ready, offset, seek_failed)
    }

    fn enqueue(&self, generation: u64, track: Option<&Track>, original: bool,
        ready: impl Source + Send + 'static, offset: f32, seek_failed: bool) -> Result<(), String> {
        let _decoder = self.decoder_access.lock().unwrap();
        let _access = self.deck_access.lock().unwrap();
        if self.generation.load(Ordering::Acquire) != generation { return Ok(()); }
        // Keep the transition cancellable while the decoder is priming.
        let incoming = self.fade_in.lock().unwrap().take();
        let dj = incoming.is_some_and(|(_, dj, _)| dj);
        let brake = incoming.map_or(0., |(_, _, depth)| depth);
        let album_join = incoming.is_some_and(|(w, _, _)| w == (0., 0.));
        let pending_out = self.pending_fade_out.lock().unwrap().take()
            .filter(|(gen, _, _)| *gen == generation && !album_join && incoming.is_some());
        let fade_out = FadeOut::default();
        *self.fade_out.lock().unwrap() = Some(fade_out.clone());
        let deck = self.active.load(Ordering::Acquire);
        let output = &self.outputs[deck];
        {
            // Выбираем уровень до первого сэмпла, а не после ответа в UI.
            let mut levels = self.playback_levels.lock().unwrap();
            if self.generation.load(Ordering::Acquire) != generation { return Ok(()); }
            levels.select(deck, original, track.and_then(|t| t.loudness));
            output.set_volume(levels.volume(deck));
        }
        let clock = Clock::default();
        *self.clock.lock().unwrap() = Some(clock.clone());
        let mut faded = Faded::new(Equalized::new(ready, self.eq.clone()), None, fade_out)
            .with_dj(dj).starting_at(offset);
        if let Some((_, old_fade, _)) = &pending_out {
            faded = faded.following(old_fade.clone());
        }
        let stretched = Stretched::new(faded, self.speed.clone(), clock).starting_at(offset);
        let spatial = crate::spatial::Spatial::new(stretched, self.eight_d.clone());
        let end = crate::dj::End::default();
        let rendered = crate::sq::Pan::new(crate::reverb::Reverb::new(spatial, self.reverb.clone()), self.pan.clone());
        if self.generation.load(Ordering::Acquire) != generation { return Ok(()); }
        let mut previous = self.ending.lock().unwrap().replace(end.clone()).filter(|_| album_join);
        if let Some((_, old_fade, out)) = pending_out {
            previous = Some(old_fade.cue());
            let stop = if seek_failed { out.1.min(out.0 + 0.4) } else { out.1 };
            if dj { old_fade.arm_dj(out.0, stop, brake); }
            else { old_fade.arm(out.0, stop); }
        }
        let preserve_pause = incoming.is_some() && !self.outputs[1 - deck].empty() && self.outputs[1 - deck].is_paused();
        output.append(crate::dj::Joined::new(rendered, previous, end));
        let mut request=self.play_request.lock().unwrap();
        let pause=self.hold.swap(false, Ordering::AcqRel) || preserve_pause;
        *request=if self.reconnecting(){if pause {PlayIntent::Pause}else{PlayIntent::Resume}}else{PlayIntent::Follow};
        if pause || self.reconnecting() {
            output.pause();
        } else {
            output.play();
        }
        Ok(())
    }

    pub fn output_label(&self) -> String {
        if let Ok(guard)=self._device.try_lock(){
            if let Some(device)=guard.as_ref(){
                let channels=device.0.config().channel_count().get();
                let rate=device.0.config().sample_rate().get();
                let hint=if channels==1 || rate<32000 {" · Проверьте режим звонков и микрофон гарнитуры"} else {""};
                return format!("{rate} Гц · {channels} кан.{hint}")
            }
        }
        self.output_problem().unwrap_or("Подключаем выход…").into()
    }

    pub fn output_problem(&self)->Option<&'static str>{
        match self.output_fault.load(Ordering::Acquire) {
            OUTPUT_MISSING => Some("Ждём аудиовыход. Подключимся автоматически."),
            OUTPUT_BUSY => Some("Аудиовыход пока занят. Повторим подключение автоматически."),
            OUTPUT_STALLED => Some("Аудиодрайвер не отвечает. Пробуем подключиться снова."),
            _ => None,
        }
    }

    pub fn retry_output(&self) {
        if self.output_fault.swap(0,Ordering::AcqRel)!=0 {
            let _=self.device_lost.send(());
        }
    }

    pub fn reconnecting(&self) -> bool { self.reconnecting.load(Ordering::Acquire) }

    pub fn toggle_waiting(&self)->bool {
        let mut request=self.play_request.lock().unwrap();
        if !self.reconnecting(){return false}
        if self.output_problem().is_some() {
            *request=PlayIntent::Resume;
            self.retry_output();
            return true
        }
        *request=if *request==PlayIntent::Resume{PlayIntent::Pause}else{PlayIntent::Resume};
        // The watchdog already owns one live reconnect attempt. Do not enqueue
        // another disconnect for a newly opened sink.
        true
    }

    pub fn reopen_device(&self) {
        *self.play_request.lock().unwrap()=PlayIntent::Resume;
        let _ = self.device_lost.send(());
    }

    /// Громкость басов, середины и верхов того, что звучит сейчас, после громкости плеера.
    pub fn levels(&self) -> [f32; 3] {
        std::array::from_fn(|band| f32::from_bits(self.levels[band].load(Ordering::Relaxed)))
    }

    pub fn levels_handle(&self) -> Arc<[AtomicU32; 3]> {
        self.levels.clone()
    }

    pub fn spectrum_handle(&self) -> Arc<[AtomicU32; SPECTRUM_BANDS]> {
        self.spectrum.clone()
    }

    pub fn set_analysis(&self, levels: bool, spectrum: bool) {
        self.want_levels.store(levels, Ordering::Relaxed);
        self.want_spectrum.store(spectrum, Ordering::Relaxed);
    }

    pub fn hold_next(&self, hold: bool) {
        self.hold.store(hold, Ordering::Release);
    }

    /// Пауза останавливает и затихающий трек, чтобы переход продолжился с того же места.
    pub fn toggle(&self) {
        self.end_reference();
        let paused = self.is_paused();
        for output in self.outputs.iter() {
            if paused {
                output.play();
            } else {
                output.pause();
            }
        }
    }

    pub fn is_paused(&self) -> bool {
        if self.output_problem().is_some(){return true}
        if self.reconnecting(){return *self.play_request.lock().unwrap()!=PlayIntent::Resume;}
        // The freshly cleared deck is paused while its decoder opens.
        // Use the audible deck until both are attached to the mixer.
        let active = self.active.load(Ordering::Acquire);
        let next = &self.outputs[active];
        let old = &self.outputs[1 - active];
        if next.empty() && !old.empty() { old.is_paused() } else { next.is_paused() }
    }

    /// Трек после перехода ещё затихает.
    pub fn fading(&self) -> bool {
        !self.outputs[1 - self.active.load(Ordering::Acquire)].empty()
    }

    pub fn is_empty(&self) -> bool {
        self.output().empty()
    }

    pub fn position(&self) -> Duration {
        match self.clock.lock().unwrap().as_ref() {
            Some(clock) if !self.output().empty() => clock.get(),
            _ => self.output().get_pos(),
        }
    }

    /// Скорость слышна сразу, в том числе в играющем треке; высота голоса не меняется.
    pub fn set_speed(&self, speed: f32) {
        self.speed.set(speed);
    }

    /// Тон вместе со скоростью: быстрее — выше, медленнее — ниже.
    pub fn set_pitch(&self, pitch: bool) {
        self.speed.set_pitch(pitch);
    }

    /// Доля зала 0…1; слышна сразу, в том числе в играющем треке.
    pub fn set_reverb(&self, amount: f32) {
        self.reverb.set(amount);
    }

    /// Настройки 8D звука; слышны сразу, в том числе в играющем треке.
    pub fn set_eight_d(&self, settings: crate::spatial::EightDSettings) {
        self.eight_d.set(settings);
    }

    /// Новые настройки эквалайзера слышны сразу, в том числе в играющем треке.
    pub fn set_eq(&self, settings: EqSettings) {
        self.pan.base_eq(settings);
    }

    pub fn boosted(&self) -> bool { self.boost.load(Ordering::Acquire) }

    pub fn toggle_boost(&self) {
        if !self.reconnecting() && !self.reference_playing() {
            self.boost.fetch_xor(true, Ordering::AcqRel);
        }
    }

    pub fn set_volume(&self, volume: f32, normalize: bool, pure: bool) {
        if pure { self.boost.store(false, Ordering::Release); }
        let mut levels = self.playback_levels.lock().unwrap();
        levels.set(volume, normalize, pure);
        for (index, output) in self.outputs.iter().enumerate() {
            output.set_volume(levels.volume(index));
        }
    }

    pub fn active_volume(&self) -> f32 {
        self.output().volume()
    }

    pub fn cancel_transition(&self) {
        self.fade_in.lock().unwrap().take();
        self.pending_fade_out.lock().unwrap().take();
        if let Some(control) = self.fade_out.lock().unwrap().as_ref() { control.cancel_in(); }
        if self.fading() { self.clear_fading(); }
    }

    /// Ждёт, пока докачается нужное место, поэтому зовётся в фоне.
    pub fn seek(&self, generation: u64, position: Duration) -> Result<(), String> {
        let _decoder=self.decoder_access.lock().unwrap();
        let access = self.deck_access.lock().unwrap();
        if self.generation.load(Ordering::Acquire) != generation || self.output().empty() {
            return Ok(());
        }
        self.cancel_transition();
        if let Some(recording) = self.recording() {
            let mut probe = recording.seam.lock().unwrap();
            // Seeking into the duplicate means the listener might have
            // missed part of it. Earlier seeks still leave a complete outro.
            probe.inside_tail = !crate::dj::seam::full_tail(recording.duration, position);
            if probe.inside_tail {
                probe.key.clear();
                probe.repeated = None;
            }
        }
        let deck = self.output();
        drop(access);
        if self.reconnecting() {return Err("Устройство вывода переподключается".into());}
        if self.generation.load(Ordering::Acquire) != generation {return Ok(());}
        deck.try_seek(position).map_err(|e| format!("Не удалось перемотать: {e}"))
    }
}

impl Drop for Player {
    fn drop(&mut self) {
        // Последняя копия: убираем временный файл.
        if Arc::strong_count(&self.outputs) == 1 {
            self.stop();
            if let Some(prepared) = self.prepared.lock().unwrap().take() {
                prepared.discard();
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn driver_recovery_stops_and_reserves_a_manual_retry(){
        assert_eq!(retry_wait(Duration::ZERO,0),Some(Duration::from_millis(180)));
        assert_eq!(retry_wait(RECOVER_FOR-Duration::from_millis(2),99),Some(Duration::from_millis(2)));
        assert_eq!(retry_wait(RECOVER_FOR,99),None);
        let active=Arc::new(AtomicUsize::new(2));
        assert!(driver_call(&active,2,Duration::from_secs(1),||true).is_none());
        assert_eq!(driver_call(&active,3,Duration::from_secs(1),||true),Some(true));
        let buds=Some(("buds".to_owned(),2,48000));
        let desk=Some(("speakers".to_owned(),2,48000));
        assert!(!resume_after_idle(&buds,&buds));
        assert!(!resume_after_idle(&buds,&None));
        assert!(resume_after_idle(&None,&buds));
        assert!(resume_after_idle(&buds,&desk));
    }

    #[test]
    #[ignore = "requires a Windows playback endpoint"]
    fn reconnect_after_long_loss_silently() {
        // Run alone. Simulate an empty device list without touching Windows settings.
        struct Guard;
        impl Drop for Guard {
            fn drop(&mut self) {SIMULATE_NO_SINK.store(false,Ordering::Release);}
        }
        let _guard=Guard;
        let wait=|seconds,check:&dyn Fn()->bool| {
            let until=std::time::Instant::now()+Duration::from_secs(seconds);
            while !check() && std::time::Instant::now()<until {
                std::thread::sleep(Duration::from_millis(40));
            }
            assert!(check(),"audio route timed out after {seconds}s");
        };
        let p=Player::new().unwrap();
        wait(8,&||!p.reconnecting());
        p.output().append(rodio::source::SineWave::new(440.).amplify(0.0));
        p.output().play();
        wait(3,&||p.output().get_pos()>Duration::ZERO);
        for manual in [true,false] {
            SIMULATE_NO_SINK.store(true,Ordering::Release);
            p.device_lost.send(()).unwrap();
            wait(15,&||p.output_fault.load(Ordering::Acquire)==OUTPUT_MISSING);
            let held=p.output().get_pos();
            assert!(p.reconnecting());
            SIMULATE_NO_SINK.store(false,Ordering::Release);
            if manual {p.retry_output();}
            wait(8,&||!p.reconnecting() && p.output().get_pos()>held);
            assert!(p.output_problem().is_none());
        }
        p.toggle();
        assert!(p.is_paused());
        SIMULATE_NO_SINK.store(true,Ordering::Release);
        p.device_lost.send(()).unwrap();
        wait(3,&||p.reconnecting());
        SIMULATE_NO_SINK.store(false,Ordering::Release);
        wait(8,&||!p.reconnecting());
        assert!(p.is_paused());
        p.stop();
    }

    #[test]
    #[ignore = "requires a Windows playback endpoint"]
    fn reopen_real_device_silently() {
        let p=Player::new().unwrap();
        let deadline=std::time::Instant::now()+Duration::from_secs(8);
        while p.reconnecting() && std::time::Instant::now()<deadline {
            std::thread::sleep(Duration::from_millis(50));
        }
        assert!(p._device.lock().unwrap().is_some());
        eprintln!("{}",p.output_label());
        for _ in 0..10 {
            let weak=Arc::downgrade(&p.outputs);
            p.output().append(rodio::source::SineWave::new(440.).amplify(0.0));
            p.output().play();
            std::thread::sleep(Duration::from_millis(220));
            let before=p.output().get_pos();
            assert!(before>Duration::ZERO);
            p.reopen_device();
            let deadline=std::time::Instant::now()+Duration::from_secs(5);
            while std::time::Instant::now()<deadline && (*p.play_request.lock().unwrap()!=PlayIntent::Follow || p.reconnecting() || p.output().get_pos()<=before) {
                std::thread::sleep(Duration::from_millis(60));
            }
            assert_eq!(*p.play_request.lock().unwrap(), PlayIntent::Follow);
            assert!(!p.reconnecting());
            assert!(p.output().get_pos()>before);
            assert!(weak.upgrade().is_some());
            p.toggle();p.stop();
            std::thread::sleep(Duration::from_millis(120));
        }
    }

    #[test]
    fn clearing_a_disconnected_device_does_not_wait_for_render_callbacks() {
        let (output, _disconnected) = rodio::Player::new();
        output.append(rodio::source::SineWave::new(440.));
        let (tx, rx) = mpsc::channel();
        std::thread::spawn(move || {discard_queue(&output); let _ = tx.send(output.is_paused());});
        assert_eq!(rx.recv_timeout(Duration::from_secs(1)), Ok(true));
    }

    #[test]
    fn stop_during_unacknowledged_seek_does_not_block_the_window() {
        let rate=SampleRate::new(48000).unwrap();
        let channels=ChannelCount::new(2).unwrap();
        let (mixer,source)=rodio::mixer::mixer(channels,rate);
        let mut relay=Relay {
            boost: Arc::default(), source:Arc::new(Mutex::new((source,Bands::new(channels,rate,Default::default()),
                Spectrum::new(channels,rate,Default::default())))),
            channels,rate, heartbeat:Arc::default(),samples:0,want_levels:Arc::default(),want_spectrum:Arc::default(),
        };
        let player=Player::connected(&mixer,&relay,Default::default(),mpsc::channel().0);
        player.output().append(rodio::source::SineWave::new(440.));
        let seeking=player.clone();
        let work=std::thread::spawn(move ||seeking.seek(0,Duration::from_secs(2)));
        let wait=std::time::Instant::now();
        while player.decoder_access.try_lock().is_ok() {
            assert!(wait.elapsed()<Duration::from_secs(2));
            std::thread::yield_now();
        }
        let (tx,rx)=mpsc::channel();
        let stop=player.clone();
        std::thread::spawn(move ||{let _=tx.send(stop.stop());});
        assert_eq!(rx.recv_timeout(Duration::from_secs(1)),Ok(1));
        for _ in 0..8192 {let _=relay.next();}
        let _=work.join().unwrap();
    }

    #[test]
    fn first_stereo_block_is_not_replayed_as_mono_on_either_queue() {
        for hz in [44_100, 48_000] {
            let rate = SampleRate::new(hz).unwrap();
            let channels = ChannelCount::new(2).unwrap();
            let (mixer, source) = rodio::mixer::mixer(channels, rate);
            let mut relay = Relay {
                boost: Arc::default(), source: Arc::new(Mutex::new((source, Bands::new(channels, rate, Default::default()),
                    Spectrum::new(channels, rate, Default::default())))),
                channels, rate, heartbeat: Arc::default(), samples: 0, want_levels: Arc::default(), want_spectrum: Arc::default(),
            };
            let player = Player::connected(&mixer, &relay, Default::default(), mpsc::channel().0);
            let expected: Vec<_> = (1..=2048).flat_map(|i| {
                let x = i as f32 / 2048.;
                [x, -x]
            }).collect();
            for deck in 0..2 {
                player.active.store(deck, Ordering::Release);
                let pcm = rodio::buffer::SamplesBuffer::new(channels, rate, expected.clone());
                player.enqueue(0, None, false, pcm, 0., false).unwrap();
                let got: Vec<_> = relay.by_ref().take(8192).skip_while(|x| *x == 0.).collect();
                assert!(got.starts_with(&expected), "deck={deck}, hz={hz}");
                assert!(got[expected.len()..].iter().all(|x| *x == 0.));
            }
        }
    }

    // Render through both actual rodio queues, with no system audio device
    // or wall-clock sleeps. Left is identical and near full scale, right
    // distinguishes the two decks so a lost transition cannot pass.
    fn render_overlap(out: (f32, f32), intro: (f32, f32), seek_failed: bool,
                      old_seconds: f32, dj: bool) -> Vec<[f32; 2]> {
        let rate = SampleRate::new(48_000).unwrap();
        let channels = ChannelCount::new(2).unwrap();
        let (mixer, source) = rodio::mixer::mixer(channels, rate);
        let mut relay = Relay {
            boost: Arc::default(), source: Arc::new(Mutex::new((source, Bands::new(channels, rate, Default::default()),
                Spectrum::new(channels, rate, Default::default())))),
            channels, rate, heartbeat: Arc::default(), samples: 0, want_levels: Arc::default(), want_spectrum: Arc::default(),
        };
        let player = Player::connected(&mixer, &relay, Default::default(), mpsc::channel().0);
        let pcm = |seconds: f32, marker: f32| rodio::buffer::SamplesBuffer::new(
            channels, rate, [0.99, marker].repeat((48_000. * seconds) as usize));
        player.enqueue(0, None, false, pcm(old_seconds, -0.5), 0., false).unwrap();
        relay.by_ref().nth(48_000 - 1).unwrap();
        let generation = player.crossfade(out, intro, dj, 0.);
        let offset = if seek_failed { 0. } else { intro.0 };
        player.enqueue(generation, None, false, pcm(3., 0.5), offset, seek_failed).unwrap();
        let frames = (0..48_000 * 4).map(|_| [relay.next().unwrap(), relay.next().unwrap()]).collect();
        assert!(player.is_empty() && !player.fading());
        frames
    }

    #[test]
    fn plain_overlap_uses_one_pcm_window_even_when_provider_ramps_disagree() {
        for (out, intro, failed) in [
            ((0.75, 2.25), (0.5, 1.), false),
            ((0.75, 1.15), (0.3, 1.7), false),
            ((0.25, 0.75), (1., 5.), false),
            ((0.75, 2.25), (2., 4.), true),
        ] {
            let frames = render_overlap(out, intro, failed, 3., false);
            let overlap = &frames[..48_000 * 2];
            let peak_error = overlap.iter().map(|x| (x[0] - 0.99).abs()).fold(0., f32::max);
            assert!(peak_error < 0.001, "out={out:?}, in={intro:?}, peak error={peak_error}");
            if out.0 > 0.5 { assert!(frames[..9_600].iter().all(|x| x[1] == -0.5)); }
            assert!(overlap.iter().any(|x| x[1].abs() < 0.001));
            assert_eq!(overlap.last().unwrap()[1], 0.5);
        }
    }

    #[test]
    fn ended_deck_never_leaves_a_long_silent_intro_on_plain_or_dj_fade() {
        for dj in [false, true] {
            for old_seconds in [0.3, 0.9] {
                let frames = render_overlap((0.75, 2.75), (0.3, 2.3), false, old_seconds, dj);
                // Old source ended before startup, or disappeared 150 ms
                // into a two second overlap. Neither may suppress the intro.
                let dry = if old_seconds < 0.5 { 1_500 } else { 23_000 };
                assert!(frames[dry..48_000].iter().all(|x| *x == [0.99, 0.5]));
            }
        }
    }

    #[test]
    fn flac_album_bridge_primes_from_the_first_unheard_frame() {
        // Optional external fixture: 48 kHz stereo FLAC pair (20 s each)
        // with 96,197 identical varying frames at the cut.
        let Some(folder) = std::env::var_os("ASIS_TEST_DJ_SEAM").map(PathBuf::from) else { return };
        let rate = SampleRate::new(48_000).unwrap();
        let channels = ChannelCount::new(2).unwrap();
        let (mixer, source) = rodio::mixer::mixer(channels,rate);
        let mut relay = Relay {
            boost: Arc::default(), source: Arc::new(Mutex::new((source,Bands::new(channels,rate,Default::default()),
                Spectrum::new(channels,rate,Default::default())))),
            channels, rate, heartbeat: Arc::default(), samples: 0, want_levels: Arc::default(), want_spectrum: Arc::default()
        };
        let player = Player::connected(&mixer,&relay,Default::default(),mpsc::channel().0);
        let run = Arc::new(AtomicBool::new(true));
        let running = run.clone();
        let pump = std::thread::spawn(move || {
            while running.load(Ordering::Acquire) {
                for _ in 0..960 { let _ = relay.next(); }
                std::thread::sleep(Duration::from_millis(5));
            }
        });
        player.play_file(0,&folder.join("left.flac"),"flac").unwrap();
        let ticket = player.reserve_preload("album-next");
        let path = folder.join("right.flac");
        let file = crate::api::alternative_info(format!("{}{}",crate::uncensor::LOCAL,path.display()),"flac".into());
        player.preload(ticket,"album-next",||Some(file)).unwrap();
        let old = player.recording().unwrap();
        for _ in 0..200 {
            player.probe_album("album-next",None);
            if old.seam.lock().unwrap().repeated.is_some() { break; }
            std::thread::sleep(Duration::from_millis(10));
        }
        assert!(old.seam.lock().unwrap().repeated.is_some());
        player.seek(0,Duration::from_secs(12)).unwrap();
        let generation = player.crossfade((19.5,20.),(0.,0.),true,0.);
        player.play_prepared_for(generation,None,"album-next").unwrap().unwrap();
        let offset = player.position().as_secs_f32();
        assert!((offset - 96_197. / 48_000.).abs() < 0.00001,"offset {offset}");
        player.stop();
        drop(player);
        run.store(false,Ordering::Release);
        pump.join().unwrap();
    }

    #[test]
    fn preload_rejects_stale_source_and_decodes_only_the_matching_verified_flac() {
        let Some(folder) = std::env::var_os("ASIS_TEST_AUDIO") else { return; };
        let path = std::fs::read_dir(folder).unwrap().flatten().map(|f| f.path())
            .find(|p| p.extension().is_some_and(|ext| ext.eq_ignore_ascii_case("flac"))).unwrap();
        let rate = SampleRate::new(16_000).unwrap();
        let channels = ChannelCount::new(2).unwrap();
        let (mixer, source) = rodio::mixer::mixer(channels,rate);
        let mut relay = Relay {
            boost: Arc::default(), source: Arc::new(Mutex::new((source,Bands::new(channels,rate,Default::default()),
                Spectrum::new(channels,rate,Default::default())))),
            channels, rate, heartbeat: Arc::default(), samples: 0, want_levels: Arc::default(), want_spectrum: Arc::default()
        };
        let player = Player::connected(&mixer,&relay,Default::default(),mpsc::channel().0);
        let run = Arc::new(AtomicBool::new(true));
        let running = run.clone();
        let pump = std::thread::spawn(move || {
            while running.load(Ordering::Acquire) {
                for _ in 0..160 { let _ = relay.next(); }
                std::thread::sleep(Duration::from_millis(2));
            }
        });
        let obsolete=player.reserve_preload("old");
        let fresh=player.reserve_preload("new");
        assert!(player.preload(obsolete,"old",||panic!("stale request reached metadata")).is_err());
        let file=crate::api::alternative_info(format!("{}{}",crate::uncensor::LOCAL,path.display()),"flac".into());
        player.preload(fresh,"new",||Some(file)).unwrap();
        assert!(player.play_prepared_for(0,None,"old").is_none());
        player.set_strict(true);
        player.play_prepared_for(0,None,"new").unwrap().unwrap();
        assert!(player.checked_label(0).is_some());
        let details = player.stream_details().unwrap();
        assert!(details.verified_flac);
        assert_eq!(details.codec, "flac");
        assert_eq!(details.container, "FLAC");
        assert_eq!(details.decoder, "Symphonia");
        assert!(details.bits.is_some());
        assert_eq!(details.output_rate, 16_000);
        assert_eq!(details.output_channels, 2);
        assert_eq!(details.bytes, path.metadata().unwrap().len());
        assert_eq!(details.downloaded, details.bytes);
        assert_eq!(details.origin, "Файл на ПК");
        assert!(details.kbps.is_some());
        assert_eq!(details.reported_kbps, None);
        assert_eq!(details.spectrum, [0.; SPECTRUM_BANDS]);
        assert!(player.play_prepared_for(0,None,"new").is_none());
        player.stop();
        assert!(player.stream_details().is_none());
        assert!(player.attach_progress(0,&Arc::default(),None).is_err());
        drop(player);
        run.store(false,Ordering::Release);
        pump.join().unwrap();
    }

    #[test]
    fn seeking_paused_and_mid_overlap_rearms_the_current_deck_and_rejects_stale_requests() {
        use crate::dj::{End, Joined};
        use crate::crossfade::{FadeWindow, after_seek};
        let rate = SampleRate::new(16_000).unwrap();
        let channels = ChannelCount::new(2).unwrap();
        let (mixer, source) = rodio::mixer::mixer(channels,rate);
        let mut relay = Relay {
            boost: Arc::default(), source: Arc::new(Mutex::new((source,Bands::new(channels,rate,Default::default()),
                Spectrum::new(channels,rate,Default::default())))),
            channels, rate, heartbeat: Arc::default(), samples: 0, want_levels: Arc::default(), want_spectrum: Arc::default()
        };
        let run = Arc::new(AtomicBool::new(true));
        let running = run.clone();
        let player = Player::connected(&mixer,&relay,Default::default(),mpsc::channel().0);
        let pump = std::thread::spawn(move || {
            while running.load(Ordering::Acquire) {
                for _ in 0..160 { let _ = relay.next(); }
                std::thread::sleep(Duration::from_millis(2));
            }
        });
        let attach = |fade: Option<(f32,f32)>| {
            let samples = vec![0.2; 180 * 16_000 * 2];
            let pcm = rodio::buffer::SamplesBuffer::new(channels, rate, samples);
            let ready = read_ahead::ReadAhead::new(Box::new(pcm),rate,true).unwrap();
            let out = FadeOut::default();
            *player.fade_out.lock().unwrap() = Some(out.clone());
            let clock = Clock::default();
            *player.clock.lock().unwrap() = Some(clock.clone());
            let start = Faded::new(ready,fade,out).with_dj(true);
            let chain = Stretched::new(start, Speed::default(), clock);
            player.output().append(Joined::new(chain,None,End::default()));
        };
        attach(None);
        player.toggle();
        let plan = FadeWindow {out:(148.,180.),fade_in:(0.,32.)};
        let delay = Duration::from_secs(1);
        for pos in [140_u64,160,50,175] {
            player.seek(0,Duration::from_secs(pos)).unwrap();
            assert!(player.is_paused());
            let actual = player.position().as_secs_f32();
            assert!((actual-pos as f32).abs()<0.02, "wanted {pos}, got {actual}");
            let now = after_seek(plan,actual,180.,None,delay);
            assert_eq!(now.is_some(),pos >= 148);
        }
        player.toggle();
        let generation = player.crossfade((175.,180.),(0.,5.),true,0.);
        attach(Some((0.,5.)));
        player.output().play();
        assert!(player.fading());
        player.seek(0,Duration::from_secs(80)).unwrap();
        assert!(player.fading());
        assert!(player.position().as_secs_f32()<2.);
        player.seek(generation,Duration::from_secs(160)).unwrap();
        // discard_queue pauses immediately. Rodio consumes skip_one on the next callback.
        assert!(player.outputs[1-player.active.load(Ordering::Acquire)].is_paused());
        let deadline=std::time::Instant::now()+Duration::from_millis(250);
        while player.fading() && std::time::Instant::now()<deadline {
            std::thread::sleep(Duration::from_millis(2));
        }
        assert!(!player.fading());
        let pos = player.position().as_secs_f32();
        assert!((160.0..161.0).contains(&pos));
        let fresh = after_seek(plan,pos,180.,None,delay).unwrap();
        assert!((19.0..=20.).contains(&fresh.fade_in.1));
        drop(player);
        run.store(false,Ordering::Release);
        pump.join().unwrap();
    }

    #[test]
    fn default_signal_path_preserves_every_stereo_sample() {
        let samples: Vec<_> = (0..4800).flat_map(|i| {
            let v = (std::f32::consts::TAU * i as f32 / 48.0).sin() * 0.875;
            [v, -v]
        }).collect();
        let mut levels = PlaybackLevels::default();
        levels.select(0, true, Some((-8.0, -2.0)));
        let source = rodio::buffer::SamplesBuffer::new(
            ChannelCount::new(2).unwrap(), SampleRate::new(48_000).unwrap(), samples.clone(),
        );
        let chain = Equalized::new(source, Shared::default());
        let chain = Faded::new(chain, None, FadeOut::default());
        let chain = Stretched::new(chain, Speed::default(), Clock::default());
        let chain = crate::spatial::Spatial::new(chain, Default::default());
        let chain = crate::reverb::Reverb::new(chain, Default::default());
        let chain = crate::sq::Pan::new(chain, Default::default());
        let actual: Vec<_> = chain.amplify(levels.volume(0)).collect();
        assert_eq!(actual.len(), samples.len());
        assert!(actual.iter().zip(&samples).all(|(a, b)| a == b));
    }

    #[test]
    fn normalization_only_affects_its_own_original_deck_outside_pure_mode() {
        let mut levels = PlaybackLevels::default();
        let metadata = Some((-8.0, -2.0));
        levels.select(0, true, metadata);
        levels.select(1, false, metadata);
        levels.set(1.0, true, false);
        let gain = 10f32.powf(-6.0 / 20.0);
        assert!((levels.volume(0) - gain).abs() < 1e-6);
        assert_eq!(levels.volume(1), 1.0);
        levels.set(0.8, true, false);
        assert!((levels.volume(0) - 0.8 * gain).abs() < 1e-6);
        assert_eq!(levels.volume(1), 0.8);
        levels.set(0.8, true, true);
        assert_eq!([levels.volume(0), levels.volume(1)], [0.8; 2]);
        levels.set(0.0, false, false);
        assert_eq!([levels.volume(0), levels.volume(1)], [0.0; 2]);
        levels.select(0, true, None);
        levels.set(1.0, true, false);
        assert_eq!(levels.volume(0), 1.0);
    }

    #[test]
    fn growing_audio_wakes_on_new_bytes_eof_and_cancel() {
        for event in 0..3 {
            let progress = Arc::new(Progress::default());
            let (tx, rx) = mpsc::channel();
            let reader = progress.clone();
            let worker = std::thread::spawn(move || {
                reader.wait_for_bytes(0);
                tx.send(()).unwrap();
            });
            assert!(matches!(rx.recv_timeout(Duration::from_millis(10)), Err(RecvTimeoutError::Timeout)));
            match event {
                0 => { progress.written.store(512, Ordering::Release); progress.wake(); },
                1 => { progress.finished.store(true, Ordering::Release); progress.wake(); },
                _ => progress.cancel(),
            }
            rx.recv_timeout(Duration::from_secs(2)).unwrap();
            worker.join().unwrap();
            // The producer may also finish before a second reader goes to sleep.
            progress.wait_for_bytes(0);
        }
    }

    #[test]
    fn reader_waits_and_stops_on_cancel() {
        let path = std::env::temp_dir().join(format!("asis-windows-test-{}", std::process::id()));
        std::fs::write(&path, b"abcdef").unwrap();
        let progress = Arc::new(Progress::default());
        progress.written.store(3, Ordering::Release);
        let mut reader = Reader { file: File::open(&path).unwrap(), pos: 0, len: 6, progress: progress.clone() };
        let mut buf = [0u8; 6];
        assert_eq!(reader.read(&mut buf).unwrap(), 3);
        assert_eq!(&buf[..3], b"abc");
        progress.cancel();
        assert_eq!(reader.read(&mut buf).unwrap(), 0);
        drop(reader);
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn offline_stalled_transfer_gives_up_without_accepting_truncated_file() {
        use std::{io::BufRead, net::TcpListener};
        let listener=TcpListener::bind("127.0.0.1:0").unwrap();
        let url=format!("http://{}/stalled",listener.local_addr().unwrap());
        let server=std::thread::spawn(move || {
            for n in 0..4 {
                let (mut client,_)=listener.accept().unwrap();
                let mut lines=io::BufReader::new(client.try_clone().unwrap()).lines();
                let headers=lines.by_ref().map_while(Result::ok).take_while(|l|!l.is_empty()).collect::<Vec<_>>();
                if n==0 {
                    client.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\nabc").unwrap();
                } else {
                    assert!(headers.iter().any(|h|h.to_lowercase()=="range: bytes=3-"));
                    client.write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Length: 97\r\nContent-Range: bytes 3-99/100\r\nConnection: close\r\n\r\n").unwrap();
                }
            }
        });
        let path=std::env::temp_dir().join(format!("asis-stalled-{}",std::process::id()));
        let info=FileInfo{original:false,url,key:None,codec:"mp3".into(),bitrate:0,quality:String::new()};
        let result=save_file(&info,&path);
        let partial=std::fs::read(&path).unwrap();
        std::fs::remove_file(path).unwrap();
        assert!(result.is_err());
        assert_eq!(partial,b"abc");
        server.join().unwrap();
    }

    #[test]
    fn download_resumes_after_drop() {
        use std::io::BufRead;
        use std::net::TcpListener;
        let data: Vec<u8> = (0..1000u32).map(|i| (i * 7) as u8).collect();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/track", listener.local_addr().unwrap());
        let served = data.clone();
        let server = std::thread::spawn(move || {
            let mut ranges = Vec::new();
            // Первый ответ обрывается на 400-м байте, второй отдаёт остаток по `Range`.
            for cut in [Some(400), None] {
                let (mut stream, _) = listener.accept().unwrap();
                let mut lines = io::BufReader::new(stream.try_clone().unwrap()).lines();
                let range = lines.by_ref().map_while(|l| l.ok()).take_while(|l| !l.is_empty()).find_map(|l| l.to_ascii_lowercase().strip_prefix("range: bytes=").map(|r| r.trim_end_matches('-').parse::<usize>().unwrap()));
                ranges.push(range);
                let from = range.unwrap_or(0);
                let head = match range {
                    Some(_) => format!("HTTP/1.1 206 Partial Content
Content-Length: {}
Content-Range: bytes {from}-999/1000

", 1000 - from),
                    None => "HTTP/1.1 200 OK
Content-Length: 1000

".to_string(),
                };
                stream.write_all(head.as_bytes()).unwrap();
                stream.write_all(&served[from..cut.unwrap_or(1000)]).unwrap();
            }
            ranges
        });
        let path = std::env::temp_dir().join(format!("asis-windows-resume-{}", std::process::id()));
        let info = FileInfo { original: false, url, key: None, codec: "mp3".into(), bitrate: 0, quality: String::new() };
        assert_eq!(save_file(&info, &path).unwrap(), 1000);
        assert_eq!(std::fs::read(&path).unwrap(), data);
        assert_eq!(server.join().unwrap(), [None, Some(400)]);
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn ctr_roundtrip() {
        let key = "000102030405060708090a0b0c0d0e0f";
        let mut data = b"hello tune native".to_vec();
        let orig = data.clone();
        let mut a = Cipher::new(Some(key)).unwrap();
        a.apply(&mut data[..5]);
        a.apply(&mut data[5..]);
        assert_ne!(data, orig);
        Cipher::new(Some(key)).unwrap().apply(&mut data);
        assert_eq!(data, orig);
    }

    #[test]
    fn spectrum_detects_sine_band() {
        use std::num::NonZeroU16;
        use std::num::NonZeroU32;
        let out: Arc<[AtomicU32; SPECTRUM_BANDS]> = Arc::default();
        let rate = 44_100u32;
        let mut spec = Spectrum::new(NonZeroU16::new(1).unwrap(), NonZeroU32::new(rate).unwrap(), out.clone());
        for i in 0..(FFT_SIZE * 4) {
            let s = (std::f32::consts::TAU * 440.0 * i as f32 / rate as f32).sin();
            spec.push(s);
        }
        let bands: [f32; SPECTRUM_BANDS] = std::array::from_fn(|i| f32::from_bits(out[i].load(Ordering::Relaxed)));
        let peak_band = bands
            .iter()
            .enumerate()
            .max_by(|a, b| a.1.total_cmp(b.1))
            .map(|(i, _)| i)
            .unwrap();
        assert!((4..=8).contains(&peak_band), "440 Hz peaked at band {peak_band}: {bands:?}");
        assert!(bands[peak_band] > 0.3, "expected strong peak, got {}", bands[peak_band]);
        assert!(bands[0] < 0.05, "expected low band near zero, got {}", bands[0]);
        assert!(bands[SPECTRUM_BANDS - 1] < 0.05, "expected high band near zero, got {}", bands[SPECTRUM_BANDS - 1]);
    }

    #[test]
    fn stereo_spectrum_preserves_energy_for_opposite_polarity() {
        let render = |polarity: f32| {
            let out: Arc<[AtomicU32; SPECTRUM_BANDS]> = Arc::default();
            let mut analyzer = Spectrum::new(ChannelCount::new(2).unwrap(), SampleRate::new(48_000).unwrap(), out.clone());
            for i in 0..FFT_SIZE * 3 {
                let sample = (std::f32::consts::TAU * 750.0 * i as f32 / 48_000.0).sin();
                analyzer.push(sample);
                analyzer.push(sample * polarity);
            }
            out.iter().map(|b| f32::from_bits(b.load(Ordering::Relaxed))).fold(0., f32::max)
        };
        let center = render(1.);
        assert!(center > 0.3);
        assert!((render(-1.) - center).abs() < 0.0001);
        assert!((render(0.) / center - 0.5_f32.sqrt()).abs() < 0.001);
    }

    #[test]
    fn spectrum_drops_old_pcm_and_partial_stereo_frame_across_suspension() {
        let out: Arc<[AtomicU32; SPECTRUM_BANDS]> = Arc::default();
        let mut spec = Spectrum::new(ChannelCount::new(2).unwrap(), SampleRate::new(48_000).unwrap(), out.clone());
        for i in 0..FFT_SIZE {
            let s = (std::f32::consts::TAU * 750.0 * i as f32 / 48_000.0).sin();
            spec.push(s);
            spec.push(s);
        }
        assert!(out.iter().any(|b| f32::from_bits(b.load(Ordering::Relaxed)) > 0.1));
        spec.push(1.0);
        spec.suspend();
        assert_eq!((spec.pos, spec.channel, spec.frame), (0, 0, 0.0));
        assert!(out.iter().all(|b| b.load(Ordering::Relaxed) == 0));
        for _ in 0..2 * FFT_SIZE {
            spec.push(0.0);
        }
        assert!(out.iter().all(|b| b.load(Ordering::Relaxed) == 0));
    }

    #[test]
    fn spectrum_wideband_energy_not_crushed() {
        use std::num::{NonZeroU16, NonZeroU32};
        let out: Arc<[AtomicU32; SPECTRUM_BANDS]> = Arc::default();
        let rate = 44_100u32;
        let mut spec = Spectrum::new(NonZeroU16::new(1).unwrap(), NonZeroU32::new(rate).unwrap(), out.clone());
        for i in 0..(FFT_SIZE * 4) {
            let t = i as f32 / rate as f32;
            let s = 0.2 * (std::f32::consts::TAU * 90.0 * t).sin()
                + 0.2 * (std::f32::consts::TAU * 1000.0 * t).sin()
                + 0.2 * (std::f32::consts::TAU * 8000.0 * t).sin();
            spec.push(s);
        }
        let bands: [f32; SPECTRUM_BANDS] = std::array::from_fn(|i| f32::from_bits(out[i].load(Ordering::Relaxed)));
        let low = bands[1..=3].iter().copied().fold(0.0f32, f32::max);
        let mid = bands[7..=10].iter().copied().fold(0.0f32, f32::max);
        let high = bands[13..=15].iter().copied().fold(0.0f32, f32::max);
        assert!(low > 0.08 && mid > 0.08 && high > 0.08, "low={low} mid={mid} high={high}, bands={bands:?}");
    }
}


#[cfg(test)]
mod endpoint_regression {
    use super::*;
    #[test] fn route_same_id_can_become_available_after_every_retry_window() {
        let buds=Some(("buds".to_string(),2,48000));
        assert!(!probe_due(&buds,&buds,Duration::from_secs(2),0));
        for _ in 0..5 {assert!(probe_due(&buds,&buds,Duration::from_secs(6),0));}
        assert!(!probe_due(&buds,&buds,Duration::from_secs(30),2));
        assert!(!probe_due(&buds,&None,Duration::from_secs(30),0));
        assert!(probe_due(&None,&buds,Duration::ZERO,0));
    }
    #[test] fn route_unknown_format_is_not_a_missing_device() {
        let unknown=("bt".into(),0,0);
        let stereo=("bt".into(),2,48000);
        assert!(same_route(&stereo,&unknown));
        assert!(same_route(&unknown,&stereo));
        assert!(!same_route(&stereo,&("bt".into(),1,16000)));
        assert!(!same_route(&unknown,&("other".into(),0,0)));
    }
    #[test] fn route_never_spills_on_speakers_and_pause_wins() {
        for _ in 0..10 {
            assert!(PlayIntent::Follow.play(true,true));
            assert!(!PlayIntent::Follow.play(false,true));
            assert!(!PlayIntent::Follow.play(true,false));
            assert!(PlayIntent::Resume.play(false,false));
            assert!(!PlayIntent::Pause.play(true,true));
        }
    }
    #[test] fn late_driver_cannot_claim_sink() {
        let calls=Arc::new(AtomicUsize::new(0));
        let (tx,rx)=mpsc::channel::<u8>();
        assert_eq!(bounded_driver(&calls,Duration::from_millis(10),move||rx.recv().unwrap()),None);
        assert_eq!(bounded_driver(&calls,Duration::from_secs(1),||42),Some(42));
        tx.send(7).unwrap();
    }
}
