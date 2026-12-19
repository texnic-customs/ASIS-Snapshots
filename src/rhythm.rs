//! Временные метки для обычного текста. Исходные строки, LRC и отчёты
//! провайдеров не меняются. Оценка живёт только в окне текста текущей песни.

use crate::api::Lyrics;

#[derive(Clone, Copy, Debug)]
pub enum Action {
    Start,
    Earlier,
    Later,
    Mark(usize),
    Stop,
}

pub struct Guide {
    starts: Vec<f32>,
    base: Vec<f32>,
    marks: Vec<(usize, f32)>,
    voice: Vec<usize>,
    duration: f32,
    offset: f32,
    next_profile_check: Option<f32>,
}

pub fn visual_line(words:&Lyrics, row:Option<usize>, next:Option<f32>, position:f32, speed:f32,
                   time:impl Fn(usize) -> Option<f32>) -> (Option<usize>,Option<f32>) {
    let (Some(i), Some(at)) = (row, next) else { return (row,next) };
    if !position.is_finite() || !speed.is_finite() || speed <= 0. || !at.is_finite()
        || i >= words.lines.len() { return (row,next); }
    let Some(start) = time(i) else { return (row,next) };
    if !start.is_finite() || position < start || time(i+1) != Some(at) || heading(&words.lines[i].1) ||
       words.lines.get(i+1).is_none_or(|line| heading(&line.1)) { return (row,next); }
    let syllables = words.lines[i].1.to_lowercase().chars().filter(|c| "аеёиоуыэюяaeiouy".contains(*c)).count();
    let room = (at - start - (syllables as f32 * 0.16).max(0.76)) / 3.;
    let lead = room.clamp(0., (0.15 * speed).clamp(0.1,0.2));
    if position >= at - lead { (Some(i+1),time(i+2)) } else { (row,Some(at-lead)) }
}

fn heading(line: &str) -> bool {
    let line = line.trim();
    line.is_empty() || (line.starts_with('[') && line.ends_with(']'))
}

pub fn available(lyrics: &Lyrics, duration: f32) -> bool {
    duration.is_finite()
        && duration >= 1.0
        && duration >= lyrics.lines.len() as f32 * 0.001
        && !lyrics.synced()
        && lyrics.lines.iter().any(|(_, s)| !heading(s) && s.chars().any(char::is_alphanumeric))
}

// Слоги, окончания фраз и паузы.
fn weight(line: &str) -> f64 {
    if heading(line) {
        return 3.0;
    }
    let mut total = 0.8;
    for word in line.split_whitespace() {
        let letters = word.chars().filter(|c| c.is_alphanumeric()).count();
        if letters == 0 {
            continue;
        }
        let vowels = word.chars().filter(|c| "аеёиоуыэюяaeiouy".contains(c.to_lowercase().next().unwrap_or(*c))).count();
        total += if vowels == 0 { 0.65 + 0.22 * letters as f64 } else { 0.55 + 0.72 * vowels as f64 };
        total += match word.chars().last() {
            Some('.' | '!' | '?' | '…') => 1.2,
            Some(',' | ':' | ';') => 0.6,
            _ => 0.0,
        };
    }
    // У длинной строки обычно плотнее произношение. Ограничиваем влияние
    // длины на накопленный сдвиг следующих куплетов.
    0.55 * total.min(26.0) + 0.45 * (total.min(36.0) * 7.0).sqrt()
}

// Внутри интервала учитываем исходную длительность каждой фразы. Снаружи
// сохраняем ближайший сдвиг, сжимая только часть, которая вышла бы за трек.
fn remap(base: &[f32], marks: &[(usize, f32)], duration: f32) -> Option<Vec<f32>> {
    let &(first, start) = marks.first()?;
    let &(last, end) = marks.last()?;
    if last >= base.len() || start < 0.0 || end >= duration
        || marks.windows(2).any(|p| p[0].0 >= p[1].0 || p[0].1 >= p[1].1) {
        return None;
    }
    let mut result = Vec::with_capacity(base.len());
    let mut k = 0;
    for (i, &t) in base.iter().enumerate() {
        while k < marks.len() && marks[k].0 < i { k += 1; }
        let value = if k < marks.len() && marks[k].0 == i {
            marks[k].1
        } else if i < first {
            start - (base[first] - t) * (start / base[first]).min(1.0)
        } else if i > last {
            end + (t - base[last]) * ((duration - end) / (duration - base[last])).min(1.0)
        } else {
            let (left, a) = marks[k - 1];
            let (right, b) = marks[k];
            a + (b - a) * ((t - base[left]) / (base[right] - base[left]))
        };
        if !value.is_finite() || value >= duration || result.last().is_some_and(|&prev| prev >= value) {
            return None;
        }
        result.push(value.max(0.0));
    }
    Some(result)
}

impl Guide {
    pub fn new(lyrics: &Lyrics, duration: f32, bpm: Option<f32>) -> Option<Self> {
        if !available(lyrics, duration) {
            return None;
        }
        let weights: Vec<_> = lyrics.lines.iter().map(|(_, line)| weight(line)).collect();
        let edge = (duration as f64 * 0.065).min(9.0);
        // Вступление уже заложено в edge. Если перед первой строкой стоят
        // [Интро] или [Куплет 1], они занимают это вступление, иначе каждая
        // такая подпись добавляла к нему ещё одну паузу.
        let intro = lyrics.lines.iter().take_while(|(_, line)| heading(line)).count();
        let unit = (duration as f64 - 1.8 * edge) / weights[intro..].iter().sum::<f64>();
        let mut cursor = edge;
        let mut starts = Vec::with_capacity(weights.len());
        for (i, w) in weights.into_iter().enumerate() {
            let earliest = starts.last().copied().unwrap_or(-0.001_f32) + 0.001;
            let latest = duration - 0.001 * (lyrics.lines.len() - i) as f32;
            let start = if i < intro {
                edge * i as f64 / intro as f64
            } else {
                let at = cursor;
                cursor += w * unit;
                at
            };
            starts.push((start as f32).max(earliest).min(latest));
        }
        let mut guide = Self { starts, duration, offset: 0.0, next_profile_check: Some(0.0), base: vec![], marks: vec![], voice: vec![] };
        if let Some(bpm) = bpm {
            guide.align(bpm, -1.0);
        }
        Some(guide)
    }

    /// Используем уже полученные метки. Пропуски заполняются только между
    /// проверенными точками и на краях, весь исходный LRC остаётся доступен.
    pub fn from_sync(lyrics: &Lyrics, duration: f32) -> Option<Self> {
        let mut plain = lyrics.clone();
        let mut real = Vec::new();
        for (index, (time, _)) in plain.lines.iter_mut().enumerate() {
            if let Some(t) = time.take().filter(|v| v.is_finite() && (0.0..duration).contains(v)) {
                if real.last().is_none_or(|&(_, prev)| prev < t) {
                    real.push((index, t));
                }
            }
        }
        let mut guide = Self::new(&plain, duration, None)?;
        guide.starts = remap(&guide.starts, &real, duration)?;
        guide.next_profile_check = None;
        Some(guide)
    }

    // Voice recognition only refines estimated timings. A calibration made
    // during the background pass retains its original anchors and offset.
    pub fn use_voice(&mut self, points: &[(usize, f32)]) -> bool {
        let estimate = if self.base.is_empty() { &self.starts } else { &self.base };
        let Some(aligned) = remap(estimate, points, self.duration) else { return false };
        if self.marks.is_empty() {
            self.starts = aligned;
        } else {
            let Some(calibrated) = remap(&aligned, &self.marks, self.duration) else { return false };
            self.base = aligned;
            self.starts = calibrated;
        }
        self.voice = points.iter().map(|p| p.0).collect();
        self.next_profile_check = None;
        true
    }

    pub fn mark(&mut self, index: usize, time: f32) -> bool {
        if !time.is_finite() || !(0.0..self.duration).contains(&time) || index >= self.starts.len() {
            return false;
        }
        let mut marks = self.marks.clone();
        match marks.binary_search_by_key(&index, |m| m.0) {
            Ok(i) => marks[i].1 = time,
            Err(i) => marks.insert(i, (index, time)),
        }
        let base = if self.base.is_empty() { &self.starts } else { &self.base };
        let Some(updated) = remap(base, &marks, self.duration) else { return false; };
        if self.base.is_empty() { self.base = self.starts.clone(); }
        self.starts = updated;
        self.marks = marks;
        self.offset = 0.0;
        self.next_profile_check = None;
        true
    }

    // Не сдвигаем уже показанные строки, если анализатор закончил позже.
    // Ближайшая доля уточняет оценку максимум на 135 мс в пределах соседних строк.
    fn align(&mut self, bpm: f32, after: f32) {
        if !(60.0..=200.0).contains(&bpm) {
            return;
        }
        let beat = 60.0 / bpm;
        let mut previous = 0.0;
        for i in 0..self.starts.len() {
            let start = self.starts[i];
            let next = self.starts.get(i + 1).copied().unwrap_or(self.duration);
            if start + self.offset > after {
                let limit = (0.24 * (start - previous).min(next - start)).clamp(0.0, 0.135);
                self.starts[i] += ((start / beat).round() * beat - start).clamp(-limit, limit);
            }
            previous = start;
        }
        self.next_profile_check = None;
    }

    // Если Волна не передала BPM, используем готовый профиль. ProfileTap
    // может закончить расчёт во время проигрывания. Новый анализ не запускаем.
    pub fn use_profile(&mut self, id: &str, position: f32) {
        let Some(check) = self.next_profile_check else { return };
        if position < check {
            return;
        }
        self.next_profile_check = Some(position + 10.0);
        if let Some(profile) = crate::audio_profile::get(id).filter(|p| p.pulse >= 0.15) {
            self.align(profile.tempo, if check == 0.0 { -1.0 } else { position + 0.2 });
        }
    }

    pub fn shift(&mut self, later: bool) {
        let limit = 60.0_f32.min(self.duration.floor() * 0.5);
        self.offset = (self.offset + if later { 0.5 } else { -0.5 }).clamp(-limit, limit);
    }

    /// Publish only timings the admin could actually check. An uncalibrated
    /// rhythm estimate must never masquerade as an aligned recording.
    pub fn aligned(&self) -> bool { !self.voice.is_empty() || !self.marks.is_empty() }

    pub fn checked_for(&self, lyrics: &Lyrics) -> bool {
        if self.starts.len() != lyrics.lines.len() || !self.aligned() { return false; }
        if lyrics.synced() { return true; }
        // A manual correction of a recognized word counts once. An intro or
        // a section title cannot turn a sparse estimate into a verified LRC.
        let mut total = 0;
        let mut checked = 0;
        for (i, (_, words)) in lyrics.lines.iter().enumerate() {
            if heading(words) { continue; }
            total += 1;
            if self.voice.binary_search(&i).is_ok() || self.marks.binary_search_by_key(&i, |m| m.0).is_ok() {
                checked += 1;
            }
        }
        total > 0 && checked >= total.min(2) && checked * 2 >= total
    }

    pub fn for_publication(&self, lyrics: &Lyrics) -> Option<String> {
        if !self.checked_for(lyrics) { return None; }
        let mut lines = Vec::with_capacity(self.starts.len());
        for (i, (_, words)) in lyrics.lines.iter().enumerate() {
            if words.trim().is_empty() { continue; }
            let ms = (self.starts.get(i)? * 1000.0).round() as u64;
            lines.push(format!("[{:02}:{:02}.{:03}]{}", ms / 60_000, (ms / 1000) % 60, ms % 1000, words));
        }
        Some(lines.join("\n"))
    }

    pub fn label(&self) -> String {
        let title = if !self.marks.is_empty() { format!("Меток {}", self.marks.len()) }
            else if !self.voice.is_empty() { format!("По голосу · {}", self.voice.len()) }
            else { "Примерно".to_string() };
        if self.offset == 0.0 {
            title
        } else {
            format!("{title} · {:+.1} с", self.offset).replace('.', ",")
        }
    }

    pub fn line_at(&self, position: f32) -> Option<usize> {
        self.starts.partition_point(|&start| start + self.offset <= position).checked_sub(1)
    }

    pub fn seek(&self, index: usize) -> Option<f32> {
        let at = self.starts.get(index)? + self.offset;
        (at >= 0.0 && at < self.duration).then_some(at)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn plain(lines: &[&str]) -> Lyrics {
        Lyrics {
            shared_version: None,
            lines: lines.iter().map(|s| (None, s.to_string())).collect(),
            authors: vec![],
            source: "ASIS",
            view: None,
        }
    }

    #[test]
    fn publish_checked_marks_without_device_delay() {
        let words = plain(&["Первая строка песни", "Вторая строка песни", "Третья строка песни"]);
        let mut guide = Guide::new(&words, 32., None).unwrap();
        assert_eq!(guide.for_publication(&words), None);
        assert!(guide.use_voice(&[(0, 1.25), (1, 8.0), (2, 20.25)]));
        guide.shift(true);
        assert!(guide.aligned());
        let published = guide.for_publication(&words).unwrap();
        let replay = crate::manual_lyrics::parse(&published).unwrap();
        assert!(replay.synced());
        assert_eq!(replay.lines.len(), words.lines.len());
        for (i, (time, line)) in replay.lines.iter().enumerate() {
            assert_eq!(line, &words.lines[i].1);
            assert_eq!(*time, guide.seek(i).map(|t|t-0.5));
        }
    }

    #[test]
    fn sparse_voice_and_manual_marks_on_same_line_are_not_enough() {
        let words = plain(&["[Куплет]", "раз", "два", "три", "четыре"]);
        let mut guide = Guide::new(&words, 32., None).unwrap();
        assert!(guide.use_voice(&[(0, 0.1), (1, 4.)]));
        assert!(guide.mark(1, 4.1));
        assert!(guide.for_publication(&words).is_none());
        assert!(guide.mark(3, 18.));
        assert!(guide.for_publication(&words).is_some());
    }

    #[test]
    fn visual_lead_is_limited_to_the_silent_gap() {
        let mut words=plain(&["Да", "Один", "Два"]);
        let cue=|i:usize| [0.0,2.0,3.0].get(i).copied();
        assert_eq!(visual_line(&words,Some(0),Some(2.),1.90,f32::NAN,cue).0,Some(0));
        assert_eq!(visual_line(&words,Some(0),Some(2.),1.79,2.,cue).0,Some(0));
        assert_eq!(visual_line(&words,Some(0),Some(2.),1.81,2.,cue).0,Some(1));
        assert_eq!(visual_line(&words,Some(0),Some(2.),1.89,0.5,cue).0,Some(0));
        assert_eq!(visual_line(&words,Some(0),Some(2.),1.90,1.,cue).0,Some(1));
        words.lines[0].1="Слишком много слогов на одну быструю строчку".into();
        assert_eq!(visual_line(&words,Some(0),Some(2.),1.99,1.,cue).0,Some(0));
    }

    #[test]
    fn background_speech_respects_manual_calibration_during_analysis() {
        let mut guide = Guide::new(&plain(&["один", "два", "три", "четыре"]), 32., None).unwrap();
        assert!(guide.mark(1, 9.0));
        guide.shift(true);
        assert!(guide.use_voice(&[(0, 1.0), (1, 8.0), (3, 24.0)]));
        assert_eq!(guide.seek(1), Some(9.5));
        assert!(guide.seek(2).unwrap() > 9.5);
        assert!(!guide.use_voice(&[(1, 9.0), (2, 8.0)]));
        assert_eq!(guide.seek(1), Some(9.5));
    }

    #[test]
    fn rejects_lrc_mixed_text_and_missing_input() {
        let mut source = plain(&["Первая", "Вторая"]);
        source.lines[1].0 = Some(1.0);
        assert!(Guide::new(&source, 100.0, None).is_none());
        source.lines[0].0 = Some(0.0);
        assert!(Guide::new(&source, 100.0, Some(120.0)).is_none());
        assert!(!available(&plain(&["[Интро]", "", "♪"]), 60.0));
        assert!(!available(&plain(&["Слова"]), f32::NAN));
        assert!(!available(&plain(&["Слова"]), 0.0));
    }

    #[test]
    fn existing_partial_timestamps_anchor_missing_words() {
        let mut words = plain(&["Раз", "Два", "Три", "Раз"]);
        words.lines[0].0 = Some(3.0);
        words.lines[2].0 = Some(7.0);
        words.lines[3].0 = Some(21.0);
        let guide = Guide::from_sync(&words, 28.0).unwrap();
        assert_eq!(guide.seek(0), Some(3.0));
        assert!((guide.seek(1).unwrap() - 5.0).abs() < 0.001);
        assert_eq!(guide.seek(2), Some(7.0));
        assert_eq!(guide.seek(3), Some(21.0));
        assert_eq!(words.lines[1].0, None);
    }

    #[test]
    fn leading_section_titles_do_not_delay_the_first_verse_or_later_phrases() {
        let lyrics = plain(&["[Интро]", "[Куплет 1]", "Весна", "Пришла", "Пора"]);
        let mut guide = Guide::new(&lyrics, 105.0, None).unwrap();
        let plain_guide = Guide::new(&plain(&["Весна", "Пришла", "Пора"]), 105.0, None).unwrap();
        assert_eq!(&guide.starts[2..], plain_guide.starts.as_slice());
        assert!(guide.starts.windows(2).all(|p| p[0] < p[1]));
        assert!(guide.mark(2, 1.3));
        assert_eq!(guide.line_at(1.3), Some(2));
        assert_eq!(guide.seek(2), Some(1.3));
    }

    #[test]
    fn genuine_markers_take_priority_over_estimated_intro() {
        let mut lyrics = plain(&["[Вступление]", "Первая", "Вторая", "Третья"]);
        lyrics.lines[1].0 = Some(2.0);
        lyrics.lines[3].0 = Some(8.0);
        let guide = Guide::from_sync(&lyrics, 120.0).unwrap();
        assert_eq!(guide.seek(1), Some(2.0));
        assert_eq!(guide.seek(3), Some(8.0));
        assert_ne!(guide.line_at(1.99), Some(1));
        assert_eq!(guide.line_at(2.0), Some(1));
    }

    #[test]
    fn user_anchors_correct_drift_and_keep_the_same_time_on_click() {
        let mut guide = Guide::new(&plain(&["Раз"; 10]), 60.0, None).unwrap();
        assert!(guide.mark(5, 28.0));
        assert!(guide.mark(1, 8.0));
        assert!((guide.seek(3).unwrap() - 18.0).abs() < 0.001);
        assert!(guide.mark(5, 32.0));
        assert!((guide.seek(3).unwrap() - 20.0).abs() < 0.001);
        assert_eq!(guide.line_at(32.0), Some(5));
        assert_eq!(guide.seek(1), Some(8.0));
        let before = guide.starts.clone();
        assert!(!guide.mark(3, 35.0));
        assert!(!guide.mark(3, f32::NAN));
        assert_eq!(guide.starts, before);
        assert!(guide.mark(8, 59.0));
        assert!(guide.starts.windows(2).all(|p| p[0] < p[1]));
        assert!(guide.seek(9).unwrap() < 60.0);
    }

    #[test]
    fn syllables_and_pauses_keep_the_original_text() {
        let lyrics = plain(&["Я", "Мы улетаем далеко!", "Я", "Я"]);
        let guide = Guide::new(&lyrics, 120.0, None).unwrap();
        assert!(weight("Пауза!") > weight("Пауза,") && weight("Пауза,") > weight("Пауза"));
        assert!(guide.starts[2] - guide.starts[1] > guide.starts[1] - guide.starts[0]);
        assert!(!lyrics.synced());
        assert_eq!(guide.line_at(0.0), None);
        assert_eq!(guide.line_at(119.0), Some(3));
    }

    #[test]
    fn beat_grid_is_bounded_even_for_dense_lyrics() {
        let lyrics = plain(&["Текст"; 250]);
        let basic = Guide::new(&lyrics, 30.0, Some(f32::NAN)).unwrap();
        let grid = Guide::new(&lyrics, 30.0, Some(120.0)).unwrap();
        assert_ne!(grid.starts, basic.starts);
        assert!(grid.starts.iter().zip(&basic.starts).all(|(a, b)| (a - b).abs() <= 0.136 && (0.0..30.0).contains(a)));
        assert!(grid.starts.windows(2).all(|p| p[0] < p[1]));
    }

    #[test]
    fn shift_and_seek_use_the_same_clock() {
        let mut guide = Guide::new(&plain(&["Раз", "Два", "Три"]), 75.0, None).unwrap();
        let at = guide.seek(1).unwrap();
        guide.shift(true);
        assert_eq!(guide.seek(1), Some(at + 0.5));
        assert_eq!(guide.line_at(at), Some(0));
        assert_eq!(guide.line_at(at + 0.5), Some(1));
        guide.shift(false);
        guide.align(95.0, at + 0.2);
        assert_eq!(guide.seek(1), Some(at));
        for _ in 0..200 {
            guide.shift(false);
        }
        assert_eq!(guide.seek(0), None);
    }
}
