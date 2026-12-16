//! Синхронный текст песен не только от Яндекса, как у Tune Client: из LRCLIB (открытая база)
//! и NetEase Cloud Music (много синхронных текстов, в том числе русских).
//!
//! Поиск отдаёт и чужие треки с похожим названием, поэтому берётся только совпадение по
//! названию, исполнителю и длительности. Синхронный текст лучше простого: простой берём, только
//! если синхронного не нашлось нигде.

use std::time::Duration;

use serde_json::Value;

use crate::api::{self, Lyrics, Track};

const UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)";

/// Откуда брать текст, как во вкладке «Плеер» у Tune Client.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Sources {
    /// Искать в LRCLIB и NetEase, когда у Яндекса нет синхронного текста.
    pub enabled: bool,
    /// Искать и там, где у Яндекса есть свой синхронный текст.
    pub always: bool,
    pub lrclib: bool,
    pub netease: bool,
    /// NetEase раньше LRCLIB.
    pub netease_first: bool,
}

impl Default for Sources {
    fn default() -> Self {
        // Only query LRCLIB for missing timecodes. NetEase remains optional.
        Self { enabled: true, always: false, lrclib: true, netease: false, netease_first: false }
    }
}

const THROTTLED: &str = "Источник текста занят. Повторите поиск позже.";

fn unavailable(status: u16) -> Result<Option<Value>, String> {
    match status {
        404 => Ok(None),
        429 | 503 => Err(THROTTLED.into()),
        _ => Err("Источник текста недоступен".into()),
    }
}

fn get(url: &str, headers: &[(&str, &str)]) -> Result<Option<Value>, String> {
    let agent: ureq::Agent = ureq::Agent::config_builder().timeout_global(Some(Duration::from_secs(10)))
        .https_only(true).max_redirects(0).max_redirects_will_error(false).http_status_as_error(false).build().into();
    let mut request = agent.get(url).header("User-Agent", UA);
    for (name, value) in headers {
        request = request.header(*name, *value);
    }
    let mut response = request.call().map_err(|_| "Источник текста не отвечает")?;
    if !response.status().is_success() {
        return unavailable(response.status().as_u16());
    }
    let text = response.body_mut().with_config().limit(4 * 1024 * 1024).read_to_string().map_err(|e| e.to_string())?;
    serde_json::from_str(&text).map(Some).map_err(|_| "Не удалось прочитать ответ источника".into())
}

fn enc(s: &str) -> String {
    s.bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => (b as char).to_string(),
            _ => format!("%{b:02X}"),
        })
        .collect()
}

/// Для сравнения названий: без регистра, «ё», скобок с пометками и знаков.
pub fn norm(s: &str) -> String {
    let mut out = String::new();
    let mut depth = 0;
    for c in s.to_lowercase().replace('ё', "е").chars() {
        match c {
            '(' | '[' | '（' => depth += 1,
            ')' | ']' | '）' => depth = (depth - 1).max(0),
            _ if depth > 0 => {}
            c if c.is_alphanumeric() => out.push(c),
            _ => {}
        }
    }
    out
}

/// Строки с авторами, что NetEase и LRCLIB ставят в начало текста: «作词 : …», «Lyrics by …».
pub fn is_credit(line: &str) -> bool {
    let t = line.trim();
    let head: String = t.chars().take_while(|&c| c != ':' && c != '：').collect();
    if head.len() == t.len() || head.chars().count() > 24 {
        return false;
    }
    let h = head.trim().to_lowercase();
    h.chars().any(|c| ('\u{4e00}'..='\u{9fff}').contains(&c))
        || [
            "lyrics", "lyricist", "composer", "composed", "written", "producer", "produced", "arranger", "arranged", "mixing", "mixed",
            "mastering", "текст", "слова", "музыка", "автор", "аранжировка", "сведение", "мастеринг",
        ]
        .iter()
        .any(|w| h.starts_with(w))
}

/// Тот же ли это трек: название, хоть один исполнитель и длительность в пределах 6 секунд.
fn same_track(track: &Track, title: &str, artist: &str, seconds: u64) -> bool {
    let duration = track.duration.as_secs();
    let title = title.trim_end_matches(" (Remastered)");
    credit_score(&credited(track), &track.title, artist, title).is_some()
        && (duration == 0 || seconds == 0 || seconds.abs_diff(duration) <= 6)
}

fn credited(track: &Track) -> String {
    let names = track.artist_list.iter().map(|(name, _)| name.trim()).filter(|n| !n.is_empty()).collect::<Vec<_>>();
    if names.is_empty() { track.artists.clone() } else { names.join(", ") }
}

fn credits(artist: &str) -> Vec<String> {
    let mut list = artist.replace([';', '&', '+', '/'], ",");
    for delim in [" feat. ", " feat ", " ft. ", " ft ", " x ", " X ", " × ", " Feat. "] {
        list = list.replace(delim, ",");
    }
    let mut artists = Vec::new();
    for name in list.split(',').map(str::trim).filter(|s| !s.is_empty()) {
        let key = words_key(name);
        if !key.is_empty() && !artists.iter().any(|a: &String| words_key(a) == key) { artists.push(name.to_string()); }
    }
    artists
}

fn title_key(title: &str) -> String {
    words_key(title).split_whitespace().map(|s| if s == "пять" { "5" } else { s }).collect::<Vec<_>>().join(" ")
}

// Do not strip edition suffixes such as live, sped up or remix. Only move
// a feat. credit out of the title if it names a known collaborator.
fn credit_score(expected: &str, title: &str, artist: &str, candidate: &str) -> Option<usize> {
    let known = credits(expected).into_iter().map(|s| words_key(&s)).collect::<Vec<_>>();
    let mut got = credits(artist).into_iter().map(|s| words_key(&s)).collect::<Vec<_>>();
    if known.is_empty() || got.is_empty() || title.trim().is_empty() { return None; }
    let want = title_key(title);
    let key = title_key(candidate);
    if key != want {
        let (base, guest) = key.split_once(" feat ").or_else(|| key.split_once(" ft "))?;
        if base != want || !known.iter().any(|s| s == guest) { return None; }
        got.push(guest.into());
    }
    // A lone artist credit is common for collaborative releases. Prefer
    // both names, reject unrelated joint releases and substring lookalikes.
    if known.len() > 1 && got.iter().any(|s| !known.contains(s)) { return None; }
    let shared = known.iter().filter(|s| got.contains(s)).count();
    (shared > 0).then_some(shared)
}

// Query at most the first two credited artists. Keep the alternative number
// spelling bounded to a separate leading word, never 15, 50, 5ive etc.
fn queries(artist: &str, title: &str) -> Vec<(String, String)> {
    if query_fields(artist, title).is_err() { return Vec::new(); }
    let mut names = credits(artist);
    names.truncate(2);
    let mut titles = vec![title.trim().to_owned()];
    if let Some((head, rest)) = title.trim().split_once(char::is_whitespace) {
        let alt = match head.to_lowercase().as_str() { "5" => Some("Пять"), "пять" => Some("5"), _ => None };
        if let Some(prefix) = alt {
            if rest.chars().any(|c| matches!(c, 'А'..='я' | 'ё' | 'Ё')) { titles.push(format!("{prefix} {rest}")); }
        }
    }
    titles.into_iter().flat_map(|t| names.clone().into_iter().map(move |a| (a, t.clone()))).collect()
}

// Сверяем длительность локально. Разницы в несколько секунд достаточно, чтобы
// подсветка шла на целую фразу позже или раньше, хотя слова песни совпадают.
const TIMING_TOLERANCE: f64 = 1.5;
const LRCLIB_HEADER: (&str, &str) =
    ("Lrclib-Client", concat!("ASIS ", env!("CARGO_PKG_VERSION"), " (https://github.com/texnic-customs/ASIS)"));

fn query_fields<'a>(artist: &'a str, title: &'a str) -> Result<(&'a str, &'a str), String> {
    let (artist, title) = (artist.trim(), title.trim());
    for field in [artist, title] {
        let private_number = field.split(|c: char| !c.is_ascii_digit())
            .any(|part| part.len() >= 10 || (part.len() == 9 && part.starts_with(['8', '9'])));
        if field.chars().count() > 160 || !field.chars().any(char::is_alphanumeric)
            || field.contains(['/', '\\']) || field.chars().any(char::is_control) || private_number {
            return Err("Для поиска укажите исполнителя и название песни без путей к файлам и номеров аккаунтов.".into());
        }
    }
    Ok((artist, title))
}

pub fn personal_genius(artist: &str, title: &str) -> Result<String, String> {
    let (artist, title) = query_fields(artist, title)?;
    Ok(format!("https://genius.com/search?q={}", enc(&format!("{artist} {title}"))))
}

// Внешний поиск в редакторе запускает только отдельное действие пользователя.
// Никакие пути к записям, теги альбома, длительность и аккаунт не отправляются.
pub fn personal_lrc(artist: &str, title: &str, duration: Duration) -> Result<Option<String>, String> {
    let (artist, title) = query_fields(artist, title)?;
    Ok(search_lrc(artist, title, duration, |url| get(url, &[LRCLIB_HEADER]))?.map(editor_words))
}

// Only touch automatically imported, untimed fragments. The editor keeps
// the original timestamped LRC and displays its grouped copy in the player.
fn editor_words(raw: String) -> String {
    let lines = api::parse_lrc(&raw);
    if lines.iter().any(|(t, _)| t.is_some()) { return raw; }
    let before = lines.len();
    let grouped = phrases(Lyrics { lines, source: "LRCLIB", view: None, authors: vec![] });
    if grouped.lines.len() == before { return raw; }
    grouped.lines.into_iter().map(|(_, words)| words).collect::<Vec<_>>().join("\n")
}

fn words_key(name: &str) -> String {
    name.to_lowercase().replace('ё', "е").split(|c: char| !c.is_alphanumeric())
        .filter(|s| !s.is_empty()).collect::<Vec<_>>().join(" ")
}

fn suitable_text(raw: &str) -> bool {
    !raw.trim().is_empty() && raw.len() <= 96 * 1024 && raw.lines().count() <= 1500
        && raw.lines().all(|l| l.len() <= 4096)
        && !raw.chars().any(|c| c.is_control() && !matches!(c, '\r' | '\n' | '\t'))
}

fn choose_lrc(artist: &str, title: &str, duration: Duration, hits: &[Value]) -> Option<String> {
    let mut matched = Vec::new();
    for hit in hits.iter().take(100) {
        if hit["instrumental"].as_bool() == Some(true) { continue; }
        let Some(score) = credit_score(artist, title, hit["artistName"].as_str().unwrap_or_default(),
            hit["trackName"].as_str().unwrap_or_default()) else { continue };
        let difference = hit["duration"].as_f64().filter(|s| *s > 0.0 && !duration.is_zero())
            .map(|s| (duration.as_secs_f64() - s).abs());
        if difference.is_some_and(|d| d > 6.0) { continue; }
        matched.push((difference.unwrap_or(f64::INFINITY), score, hit));
    }
    matched.sort_by(|a, b| a.0.total_cmp(&b.0).then(b.1.cmp(&a.1)));
    let mut plain = None;
    for (delta, _, hit) in matched {
        let timed = hit["syncedLyrics"].as_str().filter(|raw| suitable_text(raw));
        if delta <= TIMING_TOLERANCE {
            if let Some(raw) = timed {
                let lines = api::parse_lrc(raw);
                let mut times = lines.iter().filter_map(|(t, s)| (!s.is_empty()).then_some(*t).flatten()).peekable();
                let mut prev = 0.0;
                if times.peek().is_some() && times.all(|t| {
                    let valid = t >= prev && t < duration.as_secs_f32();
                    prev = t;
                    valid
                }) {
                    return Some(raw.to_string());
                }
            }
        }
        if plain.is_none() {
            let Some(raw) = hit["plainLyrics"].as_str().filter(|raw| suitable_text(raw)).or(timed) else { continue };
            let text = api::parse_lrc(raw).into_iter().map(|(_, words)| words).collect::<Vec<_>>().join("\n");
            if !text.trim().is_empty() { plain = Some(text); }
        }
    }
    plain
}

fn compact_hit(artist: &str, requested: &str, title: &str, duration: Duration, hit: &Value) -> Option<String> {
    let returned = credits(hit["artistName"].as_str()?);
    let known = credits(artist);
    if !returned.iter().any(|a| words_key(a) == words_key(requested))
        || returned.iter().any(|a| !known.iter().any(|b| words_key(a) == words_key(b))) {
        return None;
    }
    let timed = hit["syncedLyrics"].as_str()?;
    let delta = (hit["duration"].as_f64()? - duration.as_secs_f64()).abs();
    if duration.is_zero() || delta > TIMING_TOLERANCE { return None; }
    let raw = choose_lrc(artist, title, duration, std::slice::from_ref(hit))?;
    if raw != timed || !api::parse_lrc(&raw).iter().any(|(t,s)| t.is_some() && !s.is_empty() && !is_credit(s)) { return None; }
    Some(raw)
}

fn search_lrc(artist: &str, title: &str, duration: Duration,
              mut fetch: impl FnMut(&str) -> Result<Option<Value>, String>) -> Result<Option<String>, String> {
    let variants = queries(artist, title);
    let start = std::time::Instant::now();
    // The small response is a single object. A full search can be hundreds
    // of KiB for a common title and may stall on some HTTP/1.1 connections.
    // Only the two public names are sent. Duration stays on the computer.
    if !duration.is_zero() {
        for (name, variant) in &variants {
            if start.elapsed() >= Duration::from_secs(8) { break; }
            let url = format!("https://lrclib.net/api/get?track_name={}&artist_name={}", enc(variant), enc(name));
            match fetch(&url) {
                Ok(Some(item)) => {
                    if let Some(raw) = compact_hit(artist, name, title, duration, &item) { return Ok(Some(raw)); }
                }
                Ok(None) => {}
                Err(e) if e == THROTTLED => return Err(e),
                Err(_) => break,
            }
        }
    }
    let mut candidates = Vec::new();
    let mut failed = false;
    let start = std::time::Instant::now();
    let all = credits(artist).len();
    for (name, variant) in variants {
        if start.elapsed() >= Duration::from_secs(10) { break; }
        let url = format!("https://lrclib.net/api/search?track_name={}&artist_name={}", enc(&variant), enc(&name));
        match fetch(&url) {
            Ok(Some(Value::Array(hits))) => {
                let complete = hits.iter().take(24).any(|hit| {
                    credit_score(artist, title, hit["artistName"].as_str().unwrap_or_default(),
                        hit["trackName"].as_str().unwrap_or_default()) == Some(all)
                        && hit["duration"].as_f64().is_some_and(|s| (s - duration.as_secs_f64()).abs() <= 0.5)
                        && choose_lrc(artist, title, duration, std::slice::from_ref(hit))
                            .is_some_and(|s| api::parse_lrc(&s).iter().any(|(t, _)| t.is_some()))
                });
                candidates.extend(hits.into_iter().take(24));
                if complete { break; }
            }
            Ok(None) => {}
            Err(e) if e == THROTTLED => return match choose_lrc(artist, title, duration, &candidates) {
                Some(raw) => Ok(Some(raw)),
                None => Err(e),
            },
            _ => { failed = true; break; }
        }
    }
    let selected = choose_lrc(artist, title, duration, &candidates);
    if failed && selected.is_none() { return Err("Не удалось получить ответ LRCLIB. Попробуйте позже.".into()); }
    Ok(selected)
}

/// Текст из LRCLIB. Сначала точное совпадение, затем поиск по каждому исполнителю.
fn lrclib(track: &Track) -> Result<Option<Lyrics>, String> {
    if track.ugc || crate::personal_song::is_local(&track.id) { return Ok(None); }
    let artist = credited(track);
    Ok(search_lrc(&artist, &track.title, track.duration, |url| get(url, &[LRCLIB_HEADER]))?
        .map(|s| external(&s, "LRCLIB")))
}

/// Синхронный текст из NetEase, если там именно этот трек.
fn netease(track: &Track) -> Result<Option<Lyrics>, String> {
    let mut fallback = None;
    let start = std::time::Instant::now();
    for (artist, title) in queries(&credited(track), &track.title) {
        if start.elapsed() >= Duration::from_secs(10) { break; }
        match netease_query(track, &artist, &title) {
            Ok(Some(found)) if found.synced() => return Ok(Some(found)),
            Ok(found) => fallback = fallback.or(found),
            Err(error) if fallback.is_none() => return Err(error),
            Err(_) => break,
        }
    }
    Ok(fallback)
}

fn netease_query(track: &Track, artist: &str, title: &str) -> Result<Option<Lyrics>, String> {
    let headers = [("Referer", "https://music.163.com/")];
    let query = format!("{artist} {title}");
    let Some(found) = get(&format!("https://music.163.com/api/search/get?s={}&type=1&limit=10", enc(query.trim())), &headers)? else { return Ok(None) };
    let songs = found["result"]["songs"].as_array().cloned().unwrap_or_default();
    let mut plain = None;
    for song in songs.iter().filter(|song| {
        let artist = song["artists"].as_array().into_iter().flatten().filter_map(|a| a["name"].as_str()).collect::<Vec<_>>().join(", ");
        // «Miyagi & Andy Panda» у NetEase — один исполнитель, у Яндекса — два.
        !artist.is_empty() && same_track(track, song["name"].as_str().unwrap_or_default(), &artist, song["duration"].as_u64().unwrap_or(0) / 1000)
    }).take(3)
    {
        let Some(id) = song["id"].as_u64() else { continue };
        let Some(lyric) = get(&format!("https://music.163.com/api/song/lyric?id={id}&lv=1"), &headers)? else { continue };
        let lrc = lyric["lrc"]["lyric"].as_str().unwrap_or_default();
        // Хотя бы несколько строк со временем — иначе это пустышка или «纯音乐».
        if lrc.lines().filter(|l| l.starts_with('[') && l.len() > 11).count() >= 4 {
            let mut found = external(lrc, "NetEase");
            let ms = song["duration"].as_u64().unwrap_or_default();
            if ms > 0 && !track.duration.is_zero()
                && (track.duration.as_secs_f64() - ms as f64 / 1000.0).abs() <= TIMING_TOLERANCE {
                return Ok(Some(found));
            }
            if plain.is_none() {
                found.lines.retain(|(_, s)| !s.is_empty());
                for (time, _) in &mut found.lines { *time = None; }
                plain = Some(found);
            }
        }
    }
    Ok(plain)
}

/// Текст из чужой базы: без строк с авторами; отчёта о просмотре Яндексу у него нет.
fn external(text: &str, source: &'static str) -> Lyrics {
    let lines = api::parse_lrc(text).into_iter().filter(|(_, words)| !is_credit(words)).collect();
    Lyrics { lines, authors: Vec::new(), view: None, source }
}

type Line = (Option<f32>, String);

// Enhanced LRC sometimes carries a timestamp in front of *each* word,
// even on providers whose other tracks use a single timestamp per line.
fn inline_words(line: &mut Line) {
    if !line.1.contains('<') { return; }
    let mut rest = line.1.as_str();
    let mut clean = String::new();
    let mut changed = false;
    while let Some((before, after)) = rest.split_once('<') {
        let Some((stamp, tail)) = after.split_once('>') else { break };
        let time = stamp.split_once(':').and_then(|(m,s)| {
            let secs = s.parse::<f32>().ok()?;
            let minutes = m.parse::<u16>().ok()?;
            (minutes < 1440 && (0.0..60.0).contains(&secs)).then_some(minutes as f32 * 60. + secs)
        });
        clean.push_str(before);
        if let Some(time) = time {
            if line.0.is_none() && clean.trim().is_empty() { line.0 = Some(time); }
            if clean.ends_with(char::is_alphanumeric) && tail.starts_with(char::is_alphanumeric) { clean.push(' '); }
            changed = true;
        } else {
            clean.push('<');
            clean.push_str(stamp);
            clean.push('>');
        }
        rest = tail;
    }
    if changed {
        clean.push_str(rest);
        line.1 = clean.trim().to_owned();
    }
}

fn single(row: &Line) -> bool {
    !row.1.starts_with('[') && row.1.split_whitespace().count() == 1
}

// Preserve normal lines, section titles, long rests and the first real onset.
// Group consecutive isolated words before Vosk, calibration and cache lookup
// so that every consumer sees exactly the same line numbers.
pub fn phrases(mut lyrics: Lyrics) -> Lyrics {
    for line in &mut lyrics.lines { inline_words(line); }
    let input = &lyrics.lines;
    let mut out: Vec<Line> = Vec::with_capacity(input.len());
    let mut i = 0;
    while i < input.len() {
        if !single(&input[i]) {
            out.push(input[i].clone());
            i += 1;
            continue;
        }
        let mut end = i + 1;
        while end < input.len() && single(&input[end]) {
            if let (Some(a), Some(b)) = (input[end-1].0, input[end].0) {
                if !(0.0..=1.35).contains(&(b-a)) { break; }
            }
            end += 1;
        }
        if end - i < 3 {
            out.extend_from_slice(&input[i..end]);
            i = end;
            continue;
        }
        while i < end {
            let begin = i;
            let mut line = String::new();
            let mut chars = 0;
            while i < end {
                let word = &input[i].1;
                let punct = word.starts_with([',', '.', ';', ':', '!', '?', '…']);
                let width = word.chars().count();
                let elapsed = input[begin].0.zip(input[i].0).map_or(0., |(a,b)| b-a);
                if i - begin >= 3 && end - i > 1 && !punct &&
                    (i - begin >= 7 || chars + width > 43 || elapsed >= 3.8 ||
                    line.ends_with(['.', '!', '?', '…', ';']) || (i-begin >= 5 && line.ends_with(','))) { break; }
                if !line.is_empty() && !punct { line.push(' '); }
                line.push_str(word);
                chars += width + 1;
                i += 1;
            }
            let time = input[begin..i].iter().find_map(|r| r.0);
            out.push((time, line));
        }
    }
    lyrics.lines = out;
    lyrics
}

// Если в уже найденном LRC пропущены строки, берём текст целиком только
// при однозначном совпадении в обе стороны. Повтор припева не угадываем.
fn combine(plain: Option<&Lyrics>, timed: Lyrics) -> Lyrics {
    let Some(plain) = plain.filter(|l| !l.synced() && l.lines.len() <= 1500) else { return timed; };
    let key = |s: &str| s.to_lowercase().replace('ё', "е").chars().filter(|c| c.is_alphanumeric()).collect::<String>();
    let full: Vec<_> = plain.lines.iter().map(|(_, v)| key(v)).collect();
    let cues: Vec<_> = timed.lines.iter().filter(|(_, s)| !s.is_empty()).map(|(t, s)| (*t, key(s))).collect();
    if cues.len() < 3 || cues.len() >= full.len() || cues.len() * 4 < full.len() * 3
        || cues.iter().any(|(t, s)| s.is_empty() || t.is_none_or(|v| !v.is_finite() || v < 0.0))
        || cues.windows(2).any(|p| p[0].0 >= p[1].0) {
        return timed;
    }
    let mut left = 0;
    let mut indices = Vec::new();
    for (_, words) in &cues {
        let Some(delta) = full[left..].iter().position(|v| v == words) else { return timed; };
        left += delta;
        indices.push(left);
        left += 1;
    }
    let mut right = full.len();
    for ((_, words), &i) in cues.iter().zip(&indices).rev() {
        if full[..right].iter().rposition(|v| v == words) != Some(i) { return timed; }
        right = i;
    }
    if indices[0] != 0 || indices.last() != Some(&(full.len() - 1))
        || timed.lines.iter().skip(1).any(|(_, words)| words.is_empty()) { return timed; }
    let mut merged = plain.clone();
    for ((stamp, _), i) in cues.into_iter().zip(indices) { merged.lines[i].0 = stamp; }
    if let Some(first) = timed.lines.first().filter(|(_, s)| s.is_empty()) {
        merged.lines.insert(0, first.clone());
    }
    merged.source = match (plain.source, timed.source) {
        ("Яндекс Музыка", "NetEase") => "Яндекс Музыка · метки NetEase",
        ("Яндекс Музыка", "LRCLIB") => "Яндекс Музыка · метки LRCLIB",
        ("LRCLIB", "NetEase") => "LRCLIB · метки NetEase",
        ("NetEase", "LRCLIB") => "NetEase · метки LRCLIB",
        _ => return timed,
    };
    merged
}

/// A cached track or a track from another device can omit the lyrics flag.
/// A real catalogue id, rather than that hint, determines whether to ask.
fn catalogue_id(id: &str) -> Option<&str> {
    let id = id.split(':').next()?;
    (!id.is_empty() && id.bytes().all(|c| c.is_ascii_digit()) && !crate::uncensor::is_synthetic_track_id(id)).then_some(id)
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Provider { Yandex, Lrc, Net }

fn lookup(sources: Sources, mut fetch: impl FnMut(Provider) -> Result<Option<Lyrics>, String>) -> Result<Option<Lyrics>, String> {
    use Provider::*;
    let (a,b) = if sources.netease_first { (Net, Lrc) } else { (Lrc, Net) };
    let order = if sources.always { [a,b,Yandex] } else { [Yandex,a,b] };
    let mut fallback = None;
    let mut failed = false;
    for service in order {
        if service != Yandex && (!sources.enabled || (service == Lrc && !sources.lrclib) || (service == Net && !sources.netease)) { continue; }
        match fetch(service) {
            Ok(Some(found)) if found.lines.iter().any(|(_, words)| !words.trim().is_empty()) => {
                if found.synced() { return Ok(Some(combine(fallback.as_ref(), found))); }
                if service == Yandex || fallback.is_none() { fallback = Some(found); }
            }
            Ok(_) => {}
            Err(error) if error == api::NEED_LOGIN => return Err(error),
            Err(error) if error == THROTTLED => return fallback.map(Some).ok_or(error),
            Err(_) => failed = true,
        }
    }
    if failed && fallback.is_none() { return Err("Не все источники текста ответили".into()); }
    Ok(fallback)
}

pub fn find(track: &Track, mut sources: Sources, token: &str) -> Result<Option<Lyrics>, String> {
    if crate::personal_song::is_local(&track.id) { return Ok(None); }
    if track.ugc { sources.enabled = false; }
    lookup(sources, |service| match service {
        Provider::Yandex => match catalogue_id(&track.id) {
            Some(id) => api::lyrics(id, token),
            None => Ok(None),
        },
        Provider::Lrc => lrclib(track),
        Provider::Net => netease(track),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn minutes(id: u64, artist: &str, title: &str, seconds: u64) -> Value {
        serde_json::json!({
            "id": id, "artistName": artist, "trackName": title, "duration": seconds,
            "syncedLyrics": format!("[00:02.30]Условная строчка {id}\n[00:04.20]Вторая строчка"),
        })
    }

    #[test]
    fn compact_object_returns_immediately_without_search_or_additional_fields() {
        let mut calls = vec![];
        let title = "5 минут назад";
        let selected = search_lrc("PHARAOH, Boulevard Depo", title, Duration::from_secs(222), |url| {
            calls.push(url.to_owned());
            Ok(Some(minutes(6731078, "PHARAOH", title, 222)))
        }).unwrap().unwrap();
        assert!(selected.contains("6731078"));
        assert_eq!(calls, [format!("https://lrclib.net/api/get?track_name={}&artist_name=PHARAOH", enc(title))]);
    }

    #[test]
    fn compact_miss_wrong_timing_or_artist_and_plain_only_continue_to_full_search() {
        let mut plain = edition(100);
        plain["syncedLyrics"] = Value::Null;
        let mut wrong_artist = edition(100);
        wrong_artist["artistName"] = "Другой".into();
        for item in [None, Some(edition(97)), Some(edition(139)), Some(plain), Some(wrong_artist)] {
            let mut calls = 0;
            let selected = search_lrc("Дождь", "Ночь и день", Duration::from_secs(100), |url| {
                calls += 1;
                if url.contains("/api/get?") {
                    if item.is_none() { return unavailable(404); }
                    return Ok(item.clone());
                }
                assert!(url.contains("/api/search?"));
                Ok(Some(Value::Array(vec![edition(100)])))
            }).unwrap().unwrap();
            assert!(selected.starts_with("[00:02.30]"));
            assert_eq!(calls, 2);
        }
    }

    #[test]
    fn rate_limit_or_service_unavailable_stops_all_follow_up_requests() {
        for status in [429, 503] {
            let mut calls = 0;
            let sources = Sources { enabled: true, always: true, ..Default::default() };
            let result = lookup(sources, |service| {
                assert_eq!(service, Provider::Lrc);
                let raw = search_lrc("PHARAOH, Boulevard Depo", "5 минут назад", Duration::from_secs(222), |_| {
                    calls += 1;
                    unavailable(status)
                })?;
                Ok(raw.map(|s| external(&s, "LRCLIB")))
            });
            assert_eq!(result.unwrap_err(), THROTTLED);
            assert_eq!(calls, 1);
        }
    }

    #[test]
    fn five_minutes_chooses_full_credits_and_right_recording_in_either_order() {
        // Real catalogue metadata, with synthetic lyrics instead of song text.
        let hits = vec![
            minutes(32065603, "PHARAOH", "5 Минут Назад", 139),
            minutes(6731078, "PHARAOH", "5 минут назад", 222),
            minutes(6064302, "Pharaoh & Boulevard Depo", "5 минут назад", 222),
        ];
        let length = Duration::from_millis(222350);
        for artist in ["PHARAOH, Boulevard Depo", "Boulevard Depo & PHARAOH"] {
            for title in ["Пять минут назад", "5 Минут Назад"] {
                let picked = choose_lrc(artist, title, length, &hits).unwrap();
                assert!(picked.contains("6064302"));
                assert!(choose_lrc(artist, title, length, &hits[..1]).is_none());
                let second = [minutes(11573391, "Boulevard Depo", "5 минут назад", 222)];
                assert!(choose_lrc(artist, title, length, &second).unwrap().contains("11573391"));
                let dual = [minutes(42047067, "PHARAOH, Boulevard Depo", "5 минут назад", 222)];
                assert!(choose_lrc(artist, title, length, &dual).unwrap().contains("42047067"));
            }
        }
    }

    #[test]
    fn both_credited_artists_and_number_spellings_are_queried_without_paths_or_ids() {
        let list = queries("Boulevard Depo, PHARAOH", "Пять минут назад");
        assert_eq!(list.len(), 4);
        assert_eq!(list[3], ("PHARAOH".to_owned(), "5 минут назад".to_owned()));
        assert_eq!(queries("PHARAOH", "5 минут назад")[1].1, "Пять минут назад");
        assert_eq!(queries("PHARAOH", "15 минут назад").len(), 1);
        assert!(queries("PHARAOH, 89123456789", "Пять минут назад").is_empty());
        assert!(queries("Boulevard Depo", "C:\\Аудио\\5 минут назад.mp3").is_empty());
        let track = Track { title: "5 минут назад".into(), artist_list: vec![
            ("PHARAOH".into(), "999".into()), ("Boulevard Depo".into(), "888".into())], ..Track::default() };
        assert_eq!(credited(&track), "PHARAOH, Boulevard Depo");
    }

    #[test]
    fn similar_name_different_artist_remix_or_wrong_guest_is_not_the_song() {
        let artist = "PHARAOH, Boulevard Depo";
        let title = "5 минут назад";
        for (credit, song) in [
            ("PHARAOH2", title), ("Boulevard", title), ("PHARAOH & Nobody", title),
            ("PHARAOH", "15 минут назад"), ("PHARAOH", "5 минут назад (Remix)"),
            ("PHARAOH", "Пять минут назад (feat. Nobody)"), ("", title),
        ] {
            assert!(credit_score(artist, title, credit, song).is_none());
        }
        assert_eq!(credit_score(artist, title, "PHARAOH", "Пять минут назад (feat. Boulevard Depo)"), Some(2));
    }

    #[test]
    fn word_cues_keep_first_onsets_sections_and_long_rests() {
        let track = external("[00:05.00]Слышишь\n[00:05.20]голос\n[00:05.56]моря?\n[00:08.00]Город\n[00:08.20]вновь\n[00:08.45]уснул", "LRCLIB");
        let rows = phrases(track).lines;
        assert_eq!(rows, vec![(Some(0.), String::new()), (Some(5.), "Слышишь голос моря?".into()), (Some(8.), "Город вновь уснул".into())]);
        let lyrics = external("[Куплет]\nСегодня\nутром\nшёл\nдождь.\nУже готовая строка\n[Припев]", "LRCLIB");
        let result = phrases(lyrics);
        assert_eq!(result.lines.len(), 4);
        assert_eq!(result.lines[1].1, "Сегодня утром шёл дождь.");
        assert_eq!(result.lines[2].1, "Уже готовая строка");
        assert_eq!(phrases(result.clone()), result);
    }

    #[test]
    fn mixed_partial_words_and_inline_tags_never_turn_into_rapid_single_words() {
        let mixed = external("[00:01.00]Свет\nв\n[00:01.45]окне\n[00:03.00]Новая строка", "NetEase");
        assert_eq!(phrases(mixed).lines, vec![(Some(1.), "Свет в окне".into()), (Some(3.), "Новая строка".into())]);
        let enhanced = external("<00:02.30>Ветер<00:02.56>и<00:03.00>листья<00:04.25>\n<припев>", "LRCLIB");
        assert_eq!(phrases(enhanced).lines, vec![(Some(2.3), "Ветер и листья".into()), (None, "<припев>".into())]);
    }

    #[test]
    fn real_short_chorus_and_author_line_breaks_survive() {
        assert_eq!(editor_words("Позвони\nмне\nзавтра".into()), "Позвони мне завтра");
        let timed = "[00:01]Жду\n[00:01.2]тебя\n[00:01.5]здесь";
        assert_eq!(editor_words(timed.into()), timed);
        let lines = external("[00:01]Раз\n[00:03]Два\n[00:05]Три\n[00:08]Готовая строка", "LRCLIB");
        assert_eq!(phrases(lines.clone()), lines);
        let plain = external("один\nдва\nтри\nчетыре\nпять\nшесть\nсемь\nвосемь\nдевять", "LRCLIB");
        let rows = phrases(plain).lines;
        assert!(rows.len() > 1 && rows.iter().all(|(_, l)| l.split_whitespace().count() > 1));
    }

    #[test]
    fn no_negative_search_cache_and_failures_can_fall_back_without_forcing_external_opt_in() {
        assert_eq!(catalogue_id("123:765"), Some("123"));
        assert_eq!(catalogue_id("local:song"), None);
        let mut calls = Vec::new();
        let first = lookup(Sources { enabled: false, ..Default::default() }, |service| {
            calls.push(service);
            Err("timeout".into())
        });
        assert!(first.is_err());
        assert_eq!(calls, [Provider::Yandex]);
        let retried = lookup(Sources::default(), |_| Ok(Some(external("Теперь ответ есть", "Яндекс Музыка")))).unwrap();
        assert!(retried.is_some());
        let enabled = Sources { enabled: true, ..Default::default() };
        let found = lookup(enabled, |provider| match provider {
            Provider::Yandex => Err("offline".into()),
            Provider::Lrc => Ok(Some(external("Обычный текст", "LRCLIB"))),
            Provider::Net => Err("timeout".into()),
        }).unwrap().unwrap();
        assert_eq!(found.source, "LRCLIB");
    }

    fn edition(duration: u64) -> Value {
        serde_json::json!({
            "trackName": "Ночь и день",
            "artistName": "Дождь",
            "duration": duration,
            "syncedLyrics": "[00:02.30]Первая\n[00:04.20]Вторая",
            "plainLyrics": "Первая\nВторая"
        })
    }

    fn picked(s: f64, hits: &[Value]) -> Option<String> {
        choose_lrc("Дождь", "Ночь и День", Duration::from_secs_f64(s), hits)
    }

    #[test]
    fn personal_search_never_sends_paths_identifiers_or_query_injections() {
        for field in ["", "  ", "7654321098", "usr-891011123", "C:\\Аудио\\Мой трек", "file:///audio/song", "A\tB"] {
            assert!(personal_genius("Дождь", field).is_err());
            assert!(personal_genius(field, "Свет").is_err());
        }
        assert_eq!(personal_genius(" A&B ", " Test ?# ").unwrap(),
            "https://genius.com/search?q=A%26B%20Test%20%3F%23");
    }

    #[test]
    fn editor_selects_the_closest_matching_recording_not_the_first_lrc() {
        let mut near = edition(99);
        near["syncedLyrics"] = "[00:03.70]Первая\n[00:05.60]Вторая".into();
        let exact = edition(100);
        assert_eq!(picked(100.0, &[near, exact]).as_deref(), Some("[00:02.30]Первая\n[00:04.20]Вторая"));
        assert!(picked(100.0, &[edition(115)]).is_none());
    }

    #[test]
    fn no_mistimed_highlight_if_a_different_cut_has_the_same_words() {
        assert!(picked(101.5, &[edition(100)]).unwrap().starts_with("[00:02.30]"));
        for seconds in [101.51, 104.0, 0.0] {
            assert_eq!(picked(seconds, &[edition(100)]).as_deref(), Some("Первая\nВторая"));
        }
        let mut unknown = edition(0);
        unknown["plainLyrics"] = Value::Null;
        assert_eq!(picked(100.0, &[unknown]).as_deref(), Some("Первая\nВторая"));
        for bad in ["[00:05]Первая\n[00:02]Вторая", "[00:00]Первая\n[03:00]Вторая", "[00:NaN]Первая"] {
            let mut invalid = edition(100);
            invalid["syncedLyrics"] = bad.into();
            assert_eq!(picked(100.0, &[invalid]).as_deref(), Some("Первая\nВторая"));
        }
    }

    #[test]
    fn reject_other_editions_unrelated_artists_and_instrumentals() {
        let mut hit = edition(100);
        hit["trackName"] = "Ночь и день (live)".into();
        assert!(picked(100.0, &[hit]).is_none());
        let mut hit = edition(100);
        hit["artistName"] = "Дождь123".into();
        assert!(picked(100.0, std::slice::from_ref(&hit)).is_none());
        hit["artistName"] = "Ветер, Дождь".into();
        assert!(picked(100.0, std::slice::from_ref(&hit)).is_some());
        hit["instrumental"] = true.into();
        assert!(picked(100.0, &[hit]).is_none());
    }

    #[test]
    fn missing_yandex_timing_uses_only_lrclib_by_default() {
        let sources = Sources::default();
        assert!(sources.enabled && sources.lrclib && !sources.netease && !sources.always);
        let mut calls = Vec::new();
        let _ = lookup(sources, |service| { calls.push(service); Ok(None) }).unwrap();
        assert_eq!(calls, [Provider::Yandex, Provider::Lrc]);
    }

    #[test]
    fn existing_timecodes_are_kept_when_the_provider_omitted_a_phrase() {
        let raw = external("Первая\nВторая\nТретья\nФинал", "Яндекс Музыка");
        let lrc = external("[00:01.00]Первая!\n[00:03.00]Третья\n[00:04.00]Финал", "LRCLIB");
        let result = combine(Some(&raw), lrc.clone());
        assert_eq!(result.lines[1], (None, "Вторая".into()));
        assert_eq!(result.lines[2].0, Some(3.0));
        let ambiguous = external("Первая\nТретья\nТретья\nФинал", "Яндекс Музыка");
        assert_eq!(combine(Some(&ambiguous), lrc.clone()), lrc);
    }

    #[test]
    fn normalizes_titles() {
        assert_eq!(norm("Мотылёк (Remastered)"), "мотылек");
        assert_eq!(norm("I Got Love!"), "igotlove");
    }

    #[test]
    fn detects_credits() {
        assert!(is_credit(" 作词 : Макс Корж"));
        assert!(is_credit("Lyrics by: Someone"));
        assert!(is_credit("Текст: Автор"));
        assert!(!is_credit("Ну, что ты братишка притих... Обида залита в груди"));
    }

    #[test]
    fn same_track_by_title_artist_and_length() {
        let track = Track { title: "Мотылёк".into(), artists: "Miyagi, Andy Panda".into(), artist_list: vec![("Miyagi".into(), "1".into()), ("Andy Panda".into(), "2".into())], duration: Duration::from_secs(200), ..Track::default() };
        assert!(same_track(&track, "Мотылек (Remastered)", "Miyagi & Andy Panda", 203));
        assert!(!same_track(&track, "Мотылёк", "Кто-то ещё", 200));
        assert!(!same_track(&track, "Мотылёк", "Miyagi", 230));
    }

    #[test]
    fn external_drops_credits() {
        let lyrics = external("[00:01.00]作词 : Кто-то\n[00:05.00]Первая строка\n[00:09.00]Вторая", "NetEase");
        assert_eq!(lyrics.lines.len(), 2);
        assert_eq!(lyrics.source, "NetEase");
    }
}
