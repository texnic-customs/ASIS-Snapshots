//! Match a local, offline speech pass against the *existing* song text. No
//! transcription is saved and only un-timed text is eligible for this pass.
use crate::{api::Lyrics, background, player::Recording, rhythm, ui, App, Message};
use iced::{widget::{button, text}, Element, Task};
use sha2::{Digest, Sha256};
use std::{
    fs,
    sync::{Arc, Mutex, atomic::{AtomicBool, AtomicU32, Ordering}},
};
#[path = "speech_native.rs"]
mod native;

type Marks = Vec<(usize, f32)>;
const NO_HIT: &str = "Мало совпадений с голосом. Можно поставить метки вручную";
const CHANGED: &str = "Трек изменился";
const MAX_SECS: f32 = 900.;
const HZ: u32 = 16_000;
const BLOCK: usize = 4_000;
static PASS: Mutex<()> = Mutex::new(());

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Language { Ru, En }
impl Language {
    fn choose(words: &Lyrics) -> Self {
        let mut ru = 0;
        let mut en = 0;
        for c in words.lines.iter().flat_map(|(_, l)| l.chars()) {
            match c {
                'А'..='я' | 'ё' | 'Ё' => ru += 1,
                _ if c.is_ascii_alphabetic() => en += 1,
                _ => {}
            }
        }
        if en > ru { Self::En } else { Self::Ru }
    }
}

fn digest(bytes: &[u8]) -> String {
    Sha256::digest(bytes).iter().map(|b| format!("{b:02x}")).collect()
}

fn normalize(text: &str) -> String {
    text.chars().filter(|c| c.is_alphanumeric()).flat_map(char::to_lowercase)
        .map(|c| if c == 'ё' { 'е' } else { c }).collect()
}

struct Word {
    token: String,
    at: f32,
    confidence: f32,
}

// Weighted sequence alignment. The two score rows and a byte per pair for
// traceback bound memory even for a long track. Prefer a run of nearby words
// to one common word or to a rerun of the chorus from another verse.
fn align(lines: &[String], heard: &[Word], duration: f32) -> Option<Marks> {
    let mut tokens = Vec::new();
    for (row, line) in lines.iter().enumerate() {
        let line = line.trim();
        if line.starts_with('[') && line.ends_with(']') { continue; }
        for (i, token) in line.split_whitespace().map(normalize).filter(|s| !s.is_empty()).enumerate() {
            if tokens.len() == 2400 { return None; }
            tokens.push((row, i, token));
        }
    }
    if tokens.is_empty() || heard.len() < 2 || heard.len() > 4500 { return None; }
    let stride = heard.len() + 1;
    let mut trace = vec![0_u8; (tokens.len() + 1) * stride];
    let mut prev = vec![0.0_f32; stride];
    let mut now = prev.clone();
    for (ti, (_, _, token)) in tokens.iter().enumerate() {
        for (wi, word) in heard.iter().enumerate() {
            let at = (ti + 1) * stride + wi + 1;
            let (mut value, mut direction) = if prev[wi + 1] > now[wi] {
                (prev[wi + 1], 1)
            } else {
                (now[wi], 2)
            };
            if *token == word.token {
                let score = prev[wi] + word.confidence * (token.chars().count().min(7) as f32)
                    + if trace[at - stride - 1] == 3 { 2.0 } else { 0.0 };
                if score > value { value = score; direction = 3; }
            }
            now[wi + 1] = value;
            trace[at] = direction;
        }
        std::mem::swap(&mut now, &mut prev);
    }
    let (mut a, mut b) = (tokens.len(), heard.len());
    let mut rows = vec![Vec::new(); lines.len()];
    while a != 0 && b != 0 {
        match trace[a * stride + b] {
            3 => {
                a -= 1;
                b -= 1;
                rows[tokens[a].0].push((tokens[a].1, &heard[b]));
            }
            1 => a -= 1,
            _ => b -= 1,
        }
    }
    let mut marks = vec![];
    for (row, mut hits) in rows.into_iter().enumerate() {
        hits.reverse();
        // A backing vocal or a swallowed opening consonant can produce a
        // low-confidence match long before the lead singer enters. Only
        // extrapolate from three consecutive strong words of the same line.
        if hits.first().is_some_and(|(_, w)| w.confidence < 0.65) {
            let Some(start)=hits.windows(3).position(|run| {
                run[0].0 <= 2 && run.iter().all(|(_,w)|w.confidence >= 0.75) &&
                    run.windows(2).all(|p|p[1].0 == p[0].0 + 1 &&
                        (0.08..=0.56).contains(&(p[1].1.at-p[0].1.at)))
            }) else { continue; };
            hits.drain(..start);
        }
        let Some(&(skip, first)) = hits.first() else { continue };
        let second = hits.get(1).filter(|(k, w)| {
            *k <= skip + 2 && w.at - first.at < 2.5
                && first.token.chars().count() + w.token.chars().count() >= 5
        });
        // Never set the start of the line to a lone match at its end.
        if skip > 2 || second.is_none() || first.confidence < 0.65 ||
            second.is_some_and(|(_, w)| w.confidence < 0.65 || w.at <= first.at) {
            continue;
        }
        let step = second.map_or(0.0, |(k, word)| ((word.at - first.at) / (k - skip) as f32).clamp(0.10, 0.44));
        // Fit each phrase to the local delivery rate. A long gap before a
        // new vocalist does not change timestamps in earlier sections.
        let mut steps = hits.windows(2).filter_map(|pair| {
            if pair.iter().any(|(_,w)|w.confidence < 0.65) { return None; }
            let dt = pair[1].1.at - pair[0].1.at;
            let rate = dt / (pair[1].0 - pair[0].0) as f32;
            (0.08..=0.56).contains(&rate).then_some(rate)
        }).collect::<Vec<_>>();
        steps.sort_by(f32::total_cmp);
        let step = steps.get(steps.len()/2).copied().unwrap_or(step);
        let at = (first.at - skip as f32 * step).max(row as f32 * 0.005);
        if at.is_finite() && at < duration && marks.last().is_none_or(|&(_, prev)| at > prev + 0.15) {
            marks.push((row, at));
        }
    }
    let need = lines.len().div_ceil(12).max(2).min(lines.len());
    (marks.len() >= need).then_some(marks)
}

// For streaming, the playback reader waits for further bytes while this
// separate decoder works ahead. Count output samples, not wall-clock time.
#[derive(Default)]
struct Mono {
    phase: u32,
    sum: f32,
    previous: f32,
    high_pass: f32,
}
impl Mono {
    fn frame(&mut self, mid: f32, rate: u32, pcm: &mut Vec<i16>) {
        // Weighted area resampling keeps exact time at 44.1 kHz too. A gentle
        // high pass on the centre channel suppresses bass before recognition.
        let mut remaining = HZ;
        while remaining != 0 {
            let piece = remaining.min(rate - self.phase);
            self.sum += mid * piece as f32;
            self.phase += piece;
            remaining -= piece;
            if self.phase == rate {
                let current = self.sum / rate as f32;
                self.high_pass = current - self.previous + 0.96 * self.high_pass;
                self.previous = current;
                pcm.push((self.high_pass.clamp(-1., 1.) * 32767.) as i16);
                self.sum = 0.;
                self.phase = 0;
            }
        }
    }
}

#[derive(Default)]
struct Progress {
    percent: AtomicU32,
    stop: AtomicBool,
}
fn cache_key(owner: &str, id: &str, duration: f32, bytes: u64, lines: &[String], pcm: &[i16]) -> String {
    let key = serde_json::to_vec(&(3, owner, id, duration.to_bits(), bytes, lines, pcm)).unwrap_or_default();
    digest(&key)
}
fn cache_write(path: &std::path::Path, marks: &Marks) {
    let Some(dir) = path.parent() else { return };
    let Ok(data) = serde_json::to_vec(marks) else { return };
    if fs::create_dir_all(dir).is_err() || fs::write(path, data).is_err() { return; }
    let Ok(entries) = fs::read_dir(dir) else { return };
    let mut entries: Vec<_> = entries.flatten().filter(|e| e.path().extension().is_some_and(|s| s == "json"))
        .filter_map(|e| Some((e.metadata().ok()?.modified().ok()?, e.path()))).collect();
    if entries.len() > 512 {
        entries.sort_unstable();
        let old = entries.len() - 512;
        for (_, path) in entries.into_iter().take(old) { let _ = fs::remove_file(path); }
    }
}

fn process(source: Recording, owner: String, id: String, duration: f32, lines: Vec<String>,
           lang: Language, progress: Arc<Progress>) -> Result<Marks, &'static str> {
    let _guard = PASS.lock().map_err(|_| NO_HIT)?;
    let cancelled = || !source.current() || progress.stop.load(Ordering::Acquire);
    if cancelled() { return Err(CHANGED); }
    let mut decoder = source.open().map_err(|_| "Не удалось открыть звук трека")?;
    let rate = decoder.sample_rate().get();
    let channels = decoder.channels().get();
    if !(8000..=384000).contains(&rate) || !(1..=16).contains(&channels) { return Err(NO_HIT); }
    let mut mono = Mono::default();
    let mut pcm = Vec::with_capacity(BLOCK + 2);
    let mut count = 0;
    let mut heard = vec![];
    let mut rec = None;
    let mut cache = None;
    while count < (MAX_SECS as usize + 1) * HZ as usize {
        pcm.clear();
        'batch: while pcm.len() < BLOCK {
            let mut mid = 0.;
            for _ in 0..channels {
                let Some(sample) = decoder.next() else { break 'batch };
                mid += sample;
            }
            mono.frame(mid / channels as f32, rate, &mut pcm);
        }
        if cancelled() { return Err(CHANGED); }
        if pcm.is_empty() { break; }
        if rec.is_none() {
            let key = cache_key(&owner, &id, duration, source.len, &lines, &pcm);
            let path = crate::api::data_dir().join("speech-v1").join("marks").join(format!("{key}.json"));
            if path.metadata().is_ok_and(|m| m.len() <= 65536) {
                if let Some(marks) = fs::read(&path).ok().and_then(|b| serde_json::from_slice::<Marks>(&b).ok()) {
                    if !marks.is_empty() && marks.iter().all(|&(i, t)| i < lines.len() && (0.0..duration).contains(&t))
                        && marks.windows(2).all(|p| p[0].0 < p[1].0 && p[0].1 < p[1].1) {
                        return Ok(marks);
                    }
                }
            }
            cache = Some(path);
            rec = Some(native::Recognizer::new(lang)?);
        }
        rec.as_mut().ok_or(NO_HIT)?.push(&pcm, &mut heard)?;
        count += pcm.len();
        progress.percent.store((count as f32 * 100. / (duration * HZ as f32)).min(99.) as u32, Ordering::Relaxed);
    }
    if cancelled() { return Err(CHANGED); }
    if !source.complete() || count == 0 || count > MAX_SECS as usize * HZ as usize
        || count as f32 / HZ as f32 + 3. < duration * 0.9 { return Err(NO_HIT); }
    rec.as_mut().ok_or(NO_HIT)?.finish(&mut heard)?;
    let marks = align(&lines, &heard, duration).ok_or(NO_HIT)?;
    if let Some(path) = cache { cache_write(&path, &marks); }
    Ok(marks)
}

#[derive(Clone, Debug)]
pub enum Action {
    Install(Language),
    Installed(Language, Result<(), &'static str>),
    Run,
    Done(u64, u64, u64, Result<Marks, &'static str>),
}

pub struct State {
    installed: [bool; 2],
    installing: bool,
    retry_after: [Option<std::time::Instant>; 2],
    lang: Option<Language>,
    pending: bool,
    progress: Option<Arc<Progress>>,
    serial: u64,
    current: (u64, u64),
    finished: bool,
}

impl State {
    pub fn load() -> Self {
        Self {
            installed: [native::installed(Language::Ru), native::installed(Language::En)],
            installing: false, retry_after: [None, None], lang: None, pending: false, progress: None, serial: 0, current: (0,0), finished: false,
        }
    }
    pub fn reset(&mut self) {
        self.stop();
        self.lang = None;
    }
    pub fn stop(&mut self) {
        self.serial = self.serial.wrapping_add(1);
        if let Some(p) = self.progress.take() { p.stop.store(true, Ordering::Release); }
        self.pending = false;
        self.finished = false;
    }
    fn needs_download(&self, lang: Language, online: bool, limited: bool, now: std::time::Instant) -> bool {
        online && !limited && !self.installing && !self.installed[lang as usize] &&
            self.retry_after[lang as usize].is_none_or(|at| now >= at)
    }

    pub fn busy(&self) -> bool { self.progress.is_some() || (self.installing && self.lang.is_some()) }

    pub fn control(&self) -> Option<Element<'static, Message>> {
        let lang = self.lang?;
        if self.finished { return None; }
        let (label, action) = if self.installing {
            ("Загружаем Vosk…".to_string(), None)
        } else if let Some(p) = &self.progress {
            (format!("По голосу · {} %", p.percent.load(Ordering::Relaxed)), None)
        } else if self.installed[lang as usize] {
            ("По голосу".to_string(), Some(Action::Run))
        } else {
            let label = match lang { Language::Ru => "Скачать Vosk RU · до 58 МБ", Language::En => "Скачать Vosk EN · до 53 МБ" };
            (label.to_string(), Some(Action::Install(lang)))
        };
        let control = button(text(label).size(14).font(ui::font_medium())).style(ui::chip(false))
            .padding([7, 13]).on_press_maybe(action.map(Message::Speech));
        Some(crate::hint(control, "Распознавание на компьютере для текстов без времени. После загрузки модели запускается автоматически при открытии текста.").into())
    }
}

impl App {
    pub fn speech_action(&mut self, action: Action) -> Task<Message> {
        match action {
            Action::Install(lang) if !self.offline && !self.speech.installing && self.speech.lang == Some(lang) => {
                self.speech.installing = true;
                return Task::perform(background(move || native::install(lang)), move |result| Message::Speech(Action::Installed(lang, result)));
            }
            Action::Installed(lang, result) => {
                self.speech.installing = false;
                if let Err(e) = result {
                    self.speech.retry_after[lang as usize] = Some(std::time::Instant::now() + std::time::Duration::from_secs(180));
                    if self.lyrics_visible() && self.speech.lang == Some(lang) {
                        return self.notify_quick(e.into());
                    }
                    return Task::none();
                }
                self.speech.retry_after[lang as usize] = None;
                self.speech.installed[lang as usize] = true;
                if self.speech.lang == Some(lang) { self.speech.pending = true; }
                return self.speech_task();
            }
            Action::Run if self.speech.progress.is_none() => self.speech.pending = true,
            Action::Done(serial, play, revision, result) if serial == self.speech.serial => {
                self.speech.progress = None;
                if self.play_id != play || self.manual.revision() != revision || self.manual.editing() {
                    self.speech.reset();
                    return Task::none();
                }
                let Some((id, Some(lyrics))) = &self.lyrics else { return Task::none() };
                if lyrics.synced() || self.current_track().is_none_or(|t| t.id != *id) { return Task::none(); }
                let status = match result {
                    Ok(marks) if self.lyrics_rhythm.as_mut().is_some_and(|g| g.use_voice(&marks)) => {
                        self.speech.finished = true;
                        self.lyrics_jump = None;
                        return Task::none();
                    }
                    Ok(_) => NO_HIT,
                    Err(message) => {
                        if let Some(lang) = self.speech.lang.filter(|_| message == native::INVALID) {
                            self.speech.installed[lang as usize] = false;
                            self.speech.retry_after[lang as usize] = Some(std::time::Instant::now() + std::time::Duration::from_secs(20));
                        }
                        message
                    }
                };
                if self.lyrics_visible() && status != CHANGED { return self.notify_quick(status.into()); }
            }
            _ => {}
        }
        Task::none()
    }

    pub fn speech_task(&mut self) -> Task<Message> {
        let current = (self.play_id, self.manual.revision());
        if self.speech.current != current {
            self.speech.reset();
            self.speech.current = current;
        }
        if self.manual.editing() || !self.lyrics_visible() || !self.lyrics_sources.voice { return Task::none(); }
        let Some((id, Some(lyrics))) = &self.lyrics else { return Task::none() };
        let Some(track) = self.current_track().filter(|t| t.id == *id) else { return Task::none() };
        let duration = track.duration.as_secs_f32();
        let bpm = track.wave_params.map(|p| p.bpm);
        if self.speech.lang.is_none() {
            if !(1.0..=MAX_SECS).contains(&duration) || lyrics.lines.len() > 800 || !rhythm::available(lyrics, duration) {
                return Task::none();
            }
            let lang = Language::choose(lyrics);
            self.speech.lang = Some(lang);
            self.speech.pending = self.speech.installed[lang as usize];
        }
        let Some(lang) = self.speech.lang else { return Task::none() };
        if !lyrics.synced() && self.speech.needs_download(
            lang, !self.offline, self.traffic.cap().is_some(), std::time::Instant::now()
        ) {
            return self.speech_action(Action::Install(lang));
        }
        if !self.speech.pending || self.speech.progress.is_some() || !self.speech.installed[lang as usize]
            || !self.active || self.starting || lyrics.synced() { return Task::none(); }
        let Some(source) = self.player.as_ref().and_then(|p| p.recording()) else { return Task::none() };
        let lines = lyrics.lines.iter().map(|(_, l)| l.clone()).collect();
        if self.lyrics_rhythm.is_none() { self.lyrics_rhythm = rhythm::Guide::new(lyrics, duration, bpm); }
        let progress = Arc::new(Progress::default());
        self.speech.pending = false;
        self.speech.progress = Some(progress.clone());
        let id = id.clone();
        let owner = self.uid.clone().unwrap_or_default();
        let (serial, play, revision) = (self.speech.serial, self.play_id, self.manual.revision());
        Task::perform(background(move || process(source, owner, id, duration, lines, lang, progress)),
            move |result| Message::Speech(Action::Done(serial, play, revision, result)))
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn auto_model_respects_network_cooldown_and_single_download() {
        let now=std::time::Instant::now();
        let mut state=super::State::load();
        let ru=super::Language::Ru;
        state.installed=[false,false];
        assert!(!state.needs_download(ru,false,false,now));
        assert!(!state.needs_download(ru,true,true,now));
        assert!(state.needs_download(ru,true,false,now));
        state.installing=true;
        state.reset();
        assert!(!state.needs_download(ru,true,false,now));
        state.installing=false;
        state.retry_after[0]=Some(now+std::time::Duration::from_secs(180));
        assert!(!state.needs_download(ru,true,false,now));
        assert!(state.needs_download(super::Language::En,true,false,now));
        assert!(state.needs_download(ru,true,false,now+std::time::Duration::from_secs(181)));
        state.installed[0]=true;
        assert!(!state.needs_download(ru,true,false,now+std::time::Duration::from_secs(181)));
    }
    use super::*;
    fn words(text: &str) -> Vec<Word> {
        text.split_whitespace().enumerate().map(|(i, s)| Word {
            token: normalize(s), at: 1.0 + i as f32 * 0.4, confidence: 0.95
        }).collect()
    }

    #[test]
    fn repeated_chorus_follows_timestamps_and_keeps_real_lines() {
        let rows = ["[Вступление]", "Моя весна", "Мы идём домой", "Моя весна"].map(String::from);
        let heard = words("моя весна мы идем домой моя весна");
        let marks = align(&rows, &heard, 60.).unwrap();
        assert_eq!(marks.len(), 3);
        assert_eq!(marks[0], (1, 1.));
        assert_eq!(marks[2], (3, 3.));
    }

    #[test]
    fn isolated_common_words_and_endings_cannot_shift_a_song() {
        let rows = ["Я встречаю это лето", "Мы прощаемся с зимой"].map(String::from);
        assert!(align(&rows, &words("я лето мы зимой"), 60.).is_none());
    }

    #[test]
    fn when_first_syllable_is_missing_estimate_from_next_two_words() {
        let rows = ["Ветер меняет дорогу", "Свет за окном"].map(String::from);
        let marks = align(&rows, &words("меняет дорогу свет за окном"), 60.).unwrap();
        assert!((marks[0].1 - 0.6).abs() < 0.01);
    }

    #[test]
    fn change_of_voice_keeps_local_tempo_and_rejects_lone_backing_word() {
        let rows=["Тихая дорога домой","Вдалеке", "Новый ритм этой строки","Темп снова меняется"].map(String::from);
        let mut heard=words("тихая дорога домой вдалеке ритм этой строки темп снова меняется");
        for (ix,word) in heard.iter_mut().enumerate().skip(4) { word.at=20.0+(ix-4) as f32 * 0.18; }
        let marks=align(&rows,&heard,32.).unwrap();
        assert_eq!(marks[0],(0,1.0));
        assert_eq!(marks[1].0,2);
        assert!((marks[1].1-19.82).abs()<0.005);
        assert_eq!(marks[2].0,3);
    }

    #[test]
    fn weak_opener_before_duet_does_not_drag_the_next_verse() {
        let rows=["Тихая дорога домой","Новый ритм этой строки","Темп снова меняется"].map(String::from);
        let mut heard=words("тихая дорога домой новый ритм этой строки темп снова меняется");
        heard[3].confidence=0.20;
        for (ix,word) in heard.iter_mut().enumerate().skip(4) { word.at=25.0+(ix-4) as f32 * 0.15; }
        let marks=align(&rows,&heard,32.).unwrap();
        assert_eq!(marks[1].0,1);
        assert!((marks[1].1-24.85).abs()<0.005);
        assert_eq!(marks[2].0,2);
    }

    #[test]
    fn downsampling_does_not_accumulate_timing_drift() {
        for rate in [8000, 44100, 48000, 96000] {
            let mut mono = Mono::default();
            let mut pcm = vec![];
            for _ in 0..rate * 3 { mono.frame(0.3, rate, &mut pcm); }
            assert_eq!(pcm.len(), 3 * HZ as usize);
            assert_eq!(pcm.last(), Some(&0));
        }
    }

    #[test]
    fn cached_timing_excludes_other_users_edits_and_replacements() {
        let key = |owner: &str, text: &str, pcm: i16| cache_key(owner, "42", 32., 123, &[text.into()], &[pcm]);
        let old = key("a", "verse", 1);
        assert_ne!(old, key("b", "verse", 1));
        assert_ne!(old, key("a", "edited", 1));
        assert_ne!(old, key("a", "verse", 2));
    }
}
