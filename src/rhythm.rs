//! Временные метки для обычного текста. Исходные строки, LRC и отчёты
//! провайдеров не меняются. Оценка живёт только в окне текста текущей песни.

use crate::api::Lyrics;

#[derive(Clone, Copy, Debug)]
pub enum Action {
    Start,
    Earlier,
    Later,
    Stop,
}

pub struct Guide {
    starts: Vec<f32>,
    duration: f32,
    offset: f32,
    next_profile_check: Option<f32>,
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

// Те же веса для слогов, концов фраз и пауз, что в Android-клиенте.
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
    total
}

impl Guide {
    pub fn new(lyrics: &Lyrics, duration: f32, bpm: Option<f32>) -> Option<Self> {
        if !available(lyrics, duration) {
            return None;
        }
        let weights: Vec<_> = lyrics.lines.iter().map(|(_, line)| weight(line)).collect();
        let edge = (duration as f64 * 0.065).min(9.0);
        let unit = (duration as f64 - 1.8 * edge) / weights.iter().sum::<f64>();
        let mut cursor = edge;
        let mut starts = Vec::with_capacity(weights.len());
        for (i, w) in weights.into_iter().enumerate() {
            let earliest = starts.last().copied().unwrap_or(-0.001_f32) + 0.001;
            let latest = duration - 0.001 * (lyrics.lines.len() - i) as f32;
            starts.push((cursor as f32).max(earliest).min(latest));
            cursor += w * unit;
        }
        let mut guide = Self { starts, duration, offset: 0.0, next_profile_check: Some(0.0) };
        if let Some(bpm) = bpm {
            guide.align(bpm, -1.0);
        }
        Some(guide)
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

    pub fn label(&self) -> String {
        if self.offset == 0.0 {
            "Примерно".to_owned()
        } else {
            format!("Примерно · {:+.1} с", self.offset).replace('.', ",")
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
            lines: lines.iter().map(|s| (None, s.to_string())).collect(),
            authors: vec![],
            source: "ASIS",
            view: None,
        }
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
