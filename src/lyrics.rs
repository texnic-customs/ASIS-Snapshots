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
    pub voice: bool,
    /// Искать и там, где у Яндекса есть свой синхронный текст.
    pub always: bool,
    pub lrclib: bool,
    pub netease: bool,
    /// Использовать только в отсутствие текста у всех остальных источников.
    pub mogtext: bool,
    /// NetEase раньше LRCLIB.
    pub netease_first: bool,
}

impl Default for Sources {
    fn default() -> Self {
        // Only query LRCLIB for missing timecodes. NetEase remains optional.
        Self { enabled: true, voice: true, always: false, lrclib: true, netease: false, mogtext: false, netease_first: false }
    }
}

const THROTTLED: &str = "Источник текста занят. Повторите поиск позже.";

fn unavailable<T>(status: u16) -> Result<Option<T>, String> {
    match status {
        404 => Ok(None),
        429 | 503 => Err(THROTTLED.into()),
        _ => Err("Источник текста недоступен".into()),
    }
}

fn get_text(url: &str, headers: &[(&str, &str)], limit: u64) -> Result<Option<String>, String> {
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
    response.body_mut().with_config().limit(limit).read_to_string().map(Some)
        .map_err(|_| "Не удалось прочитать ответ источника".into())
}

fn get(url: &str, headers: &[(&str, &str)]) -> Result<Option<Value>, String> {
    let Some(text) = get_text(url, headers, 4 * 1024 * 1024)? else { return Ok(None) };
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
    if artist.len() > 1024 { return Vec::new(); }
    let mut list = artist.replace([';', '&', '+', '/'], ",");
    for delim in [" feat. ", " feat ", " ft. ", " ft ", " x ", " × ", " featuring "] {
        while let Some(i) = list.to_ascii_lowercase().find(delim) {
            list.replace_range(i..i + delim.len(), ",");
        }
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

fn artist_key(name: &str) -> String {
    let key = words_key(name);
    match key.as_str() {
        "endshpil" | "endspiel" => "эндшпиль".to_owned(),
        _ => key,
    }
}

fn credit_keys(artists: &str) -> Vec<String> {
    credits(artists).into_iter().map(|s| artist_key(&s)).collect()
}

// Keep edition suffixes intact. Guest lists can be in either metadata field.
fn title_guests(title: &str) -> (&str, Vec<String>) {
    let lower = title.to_ascii_lowercase();
    for marker in ["feat. ", "feat ", "ft. ", "ft ", "featuring "] {
        let Some((i, _)) = lower.match_indices(marker).find(|(i, _)| {
            title[..*i].ends_with([' ', '(', '[', '（'])
        }) else { continue };
        let base = title[..i].trim_end_matches([' ', '(', '[', '（']);
        let guests = title[i + marker.len()..].trim_end_matches([' ', ')', ']', '）']);
        let guests = credit_keys(&guests.replace(" и ", ",").replace(" and ", ","));
        if !guests.is_empty() { return (base, guests); }
    }
    (title, Vec::new())
}

// Do not strip edition suffixes such as live, sped up or remix. Only move
// a feat. credit out of the title if it names a known collaborator.
fn credit_score(expected: &str, title: &str, artist: &str, candidate: &str) -> Option<usize> {
    if title.len() > 1024 || candidate.len() > 1024 { return None; }
    let mut known = credit_keys(expected);
    let mut got = credit_keys(artist);
    let (wanted, guests) = title_guests(title);
    let (base, returned) = title_guests(candidate);
    if known.is_empty() || got.is_empty() || wanted.trim().is_empty() || title_key(wanted) != title_key(base) { return None; }
    for guest in guests { if !known.contains(&guest) { known.push(guest); } }
    if returned.iter().any(|s| !known.contains(s)) { return None; }
    got.extend(returned);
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
    let grouped = phrases(Lyrics { lines, shared_version: None, source: "LRCLIB", view: None, authors: vec![] });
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

// Public release metadata only. The site has no duration and sometimes
// attributes the page to a guest. Match the local recording before lookup.
struct Recording {
    title: &'static str,
    artist: &'static str,
    millis: u64,
    slug: &'static str,
}

const SUSPENSE: &[Recording] = &[
    Recording { title:"Туча", artist:"Miyagi", millis:184615, slug:"miyagi-tucha" },
    Recording { title:"Promises", artist:"Miyagi, onna badvibes", millis:203077, slug:"miyagi-onna-badvibes-promises" },
    Recording { title:"Дорога", artist:"Miyagi, Mav-d, TumaniYO", millis:240000, slug:"miyagi-mav-d-tumaniyo-doroga" },
    Recording { title:"Zatoichi", artist:"Miyagi, PAPILLON", millis:237419, slug:"miyagi-papillon-zatoichi" },
    Recording { title:"Руины", artist:"Miyagi, Эндшпиль, TumaniYO", millis:192000, slug:"endshpil-ruiny" },
    Recording { title:"Бездна", artist:"Miyagi, Эндшпиль, Mav-d", millis:240000, slug:"miyagi-endshpil-mav-d-bezdna" },
    Recording { title:"Нутро", artist:"Miyagi, Ollane, TumaniYO", millis:259385, slug:"miyagi-ollane-tumaniyo-nutro" },
    Recording { title:"LaRusso", artist:"Miyagi, onna badvibes", millis:187846, slug:"miyagi-onna-badvibes-larusso" },
    Recording { title:"Плотный", artist:"Miyagi, Mav-d, Bufo", millis:183692, slug:"miyagi-mav-d-bufo-plotnyy" },
    Recording { title:"Donations", artist:"Miyagi, onna badvibes, badta", millis:195692, slug:"miyagi-onna-badvibes-badta-donations" },
    Recording { title:"Сети", artist:"Miyagi, даена, Hloy", millis:182769, slug:"miyagi-daena-hloy-seti" },
    Recording { title:"Stalker", artist:"Miyagi, KADI", millis:162231, slug:"miyagi-kadi-stalker" },
    Recording { title:"Костры", artist:"Miyagi, Castle", millis:241615, slug:"miyagi-castle-kostry" },
    Recording { title:"На дне", artist:"Miyagi, Эндшпиль", millis:215538, slug:"miyagi-endshpil-na-dne" },
    Recording { title:"15", artist:"Miyagi, Эндшпиль, MATRANG", millis:270923, slug:"miyagi-endshpil-matrang-15" },
    Recording { title:"Память", artist:"Miyagi", millis:167889, slug:"miyagi-pamyat" },
];

fn suspense(track: &Track) -> Option<&'static Recording> {
    let album = track.album_title.trim();
    if !album.is_empty() && !album.eq_ignore_ascii_case("SUSPENSE") { return None; }
    let (title, guests) = title_guests(&track.title);
    let mut keys = credit_keys(&credited(track));
    if !keys.iter().any(|k| k == "miyagi") { return None; }
    keys.extend(guests);
    let title = title.trim().to_lowercase();
    SUSPENSE.iter().find(|r| {
        if title != r.title.to_lowercase()
            || track.duration.abs_diff(Duration::from_millis(r.millis)) > Duration::from_secs(3) { return false; }
        let expected = credit_keys(r.artist);
        keys.iter().all(|k| expected.contains(k)) && (!album.is_empty() || expected.iter().all(|k| keys.contains(k)))
    })
}

fn catalogue_lrc(track: &Track, mut fetch: impl FnMut(&str) -> Result<Option<Value>, String>) -> Result<Option<String>, String> {
    if track.ugc || crate::personal_song::is_local(&track.id) { return Ok(None); }
    let artist = credited(track);
    if query_fields(&artist, &track.title).is_err() { return Ok(None); }
    let release = suspense(track);
    let (artist, title) = release.map_or((artist.as_str(), track.title.as_str()), |r| (r.artist, r.title));
    let selected = search_lrc(artist, title, track.duration, &mut fetch)?;
    if selected.is_some() || release.is_none() { return Ok(selected); }
    // The full-text index can find collaborations missed by artist_name.
    let url = format!("https://lrclib.net/api/search?q=Miyagi+{}", enc(title).replace("%20", "+"));
    let Some(Value::Array(hits)) = fetch(&url)? else { return Ok(None) };
    Ok(choose_lrc(artist, title, track.duration, &hits))
}

fn lrclib(track: &Track) -> Result<Option<Lyrics>, String> {
    Ok(catalogue_lrc(track, |url| get(url, &[LRCLIB_HEADER]))?.map(|s| external(&s, "LRCLIB")))
}

// Never use a URL from a page. For an unknown catalogue release, make at
// most one guess and only with unmodified, public metadata from Yandex.
fn slug_part(field: &str) -> Option<String> {
    let mut out = String::new();
    for c in field.to_lowercase().chars() {
        let part = match c {
            'а'=>"a", 'б'=>"b", 'в'=>"v", 'г'=>"g", 'д'=>"d", 'е'|'ё'=>"e", 'ж'=>"zh",
            'з'=>"z", 'и'=>"i", 'й'=>"y", 'к'=>"k", 'л'=>"l", 'м'=>"m", 'н'=>"n",
            'о'=>"o", 'п'=>"p", 'р'=>"r", 'с'=>"s", 'т'=>"t", 'у'=>"u", 'ф'=>"f",
            'х'=>"h", 'ц'=>"ts", 'ч'=>"ch", 'ш'=>"sh", 'щ'=>"sch", 'ы'=>"y",
            'ъ'|'ь'|'\''|'’'=>"", 'э'=>"e", 'ю'=>"yu", 'я'=>"ya",
            'a'..='z' | '0'..='9' => { out.push(c); continue; }
            ' '|'-'|','|'&'|'.'|'!'|'?'|'(' | ')' => {
                if !out.is_empty() && !out.ends_with('-') { out.push('-'); }
                continue;
            }
            _ => return None,
        };
        out.push_str(part);
    }
    if out.ends_with('-') { out.pop(); }
    (!out.is_empty() && out.len() <= 160).then_some(out)
}

fn mog_url(track: &Track) -> Option<String> {
    if track.ugc || track.remember || track.smart_preview || track.duration.is_zero()
        || crate::personal_song::is_local(&track.id) || catalogue_id(&track.id).is_none() {
        return None;
    }
    let artist = credited(track);
    query_fields(&artist, &track.title).ok()?;
    let slug = if let Some(record) = suspense(track) {
        record.slug.to_owned()
    } else {
        if track.album_title.trim().is_empty() || track.album_title.trim().eq_ignore_ascii_case("SUSPENSE")
            || track.unavailable || track.share_proof? != crate::sharing::public_fingerprint(track) {
            return None;
        }
        format!("{}-{}", slug_part(&artist)?, slug_part(&track.title)?)
    };
    Some(format!("https://mogtext.com/song/{slug}/"))
}

fn decode_pre(raw: &str) -> Option<String> {
    if raw.contains(['<','>']) { return None; }
    let mut result = String::with_capacity(raw.len());
    let mut tail = raw;
    while let Some((before, after)) = tail.split_once('&') {
        result.push_str(before);
        let Some(end) = after.bytes().take(12).position(|b| b == b';') else {
            result.push('&');
            tail = after;
            continue;
        };
        let code = &after[..end];
        let c = match code {
            "amp" => '&', "quot" => '"', "apos" => '\'', "lt" => '<', "gt" => '>',
            "nbsp" => ' ', "hellip" => '…', "ndash" => '–', "mdash" => '—',
            "laquo" => '«', "raquo" => '»', "rsquo" => '’', "lsquo" => '‘',
            "ldquo" => '“', "rdquo" => '”',
            _ if code.starts_with("#x") || code.starts_with("#X") => char::from_u32(u32::from_str_radix(&code[2..],16).ok()?)?,
            _ if code.starts_with('#') => char::from_u32(code[1..].parse().ok()?)?,
            _ => { result.push('&'); tail = after; continue; }
        };
        result.push(c);
        tail = &after[end+1..];
    }
    result.push_str(tail);
    Some(result)
}

// JSON-LD contains only a 500-character teaser. Use it for identity,
// never for song text. No script execution, links, cookies or web view.
fn mog_page(track: &Track, url: &str, page: &str) -> Option<Lyrics> {
    if page.len() > 1024 * 1024 { return None; }
    let record = suspense(track);
    let artist = credited(track);
    let expected = record.map_or(artist.as_str(), |r| r.artist);
    let album = record.map_or(track.album_title.trim(), |_| "SUSPENSE");
    let title = record.map_or(track.title.trim(), |r| r.title);
    let mut keys = credit_keys(expected);
    keys.sort();
    if keys.is_empty() { return None; }
    let verified = page.split(r#"<script type="application/ld+json">"#).skip(1).take(8).any(|script| {
        let Some((json,_)) = script.split_once("</script>") else { return false; };
        let Ok(Value::Array(items)) = serde_json::from_str::<Value>(json) else { return false; };
        items.iter().any(|o| {
            if o["@type"] != "MusicRecording" || o["url"] != url
                || !o["name"].as_str().is_some_and(|s| s.trim().to_lowercase() == title.to_lowercase())
                || !o["inAlbum"]["name"].as_str().is_some_and(|s| s.trim().to_lowercase() == album.to_lowercase()) {
                return false;
            }
            let mut found = credit_keys(o["byArtist"]["name"].as_str().unwrap_or_default());
            found.sort();
            found == keys
        })
    });
    if !verified { return None; }
    let (_, original) = page.split_once(r#"<pre class="lyrics-text" id="lyrics-pre-original""#)?;
    let (section, _) = original.split_once("</section>")?;
    let mut lyrics = String::new();
    for (i, part) in section.split(r#"<pre class="lyrics-text""#).enumerate() {
        let (attrs, rest) = part.split_once('>')?;
        if i > 0 && attrs.contains(" id=") { break; }
        let (pre, _) = rest.split_once("</pre>")?;
        let decoded = decode_pre(pre)?;
        if !lyrics.is_empty() { lyrics.push('\n'); }
        lyrics.push_str(decoded.trim());
    }
    if !suitable_text(&lyrics) || lyrics.contains(['\u{fffd}', '\u{202e}']) { return None; }
    let lines: Vec<Line> = lyrics.lines().map(str::trim).filter(|l| !l.is_empty())
        .map(|s| (None, s.to_owned())).collect();
    if lines.len() < 2 { return None; }
    Some(Lyrics { lines, shared_version: None, source:"MogText", authors:Vec::new(), view:None })
}

fn mogtext(track: &Track) -> Result<Option<Lyrics>, String> {
    let Some(url) = mog_url(track) else { return Ok(None); };
    let Some(page) = get_text(&url, &[], 1024 * 1024)? else { return Ok(None); };
    Ok(mog_page(track, &url, &page))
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
    Lyrics { lines, shared_version: None, authors: Vec::new(), view: None, source }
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
enum Provider { Yandex, Lrc, Net, Mog }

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
    if fallback.is_none() && sources.enabled && sources.mogtext {
        fallback = fetch(Mog)?;
    }
    if failed && fallback.is_none() { return Err("Не все источники текста ответили".into()); }
    Ok(fallback)
}

pub fn community(track: &Track) -> Option<String> {
    let edition = crate::studio_grant::library_api::Edition::new(track)?;
    Some(format!("https://asis-music.pages.dev/api/lyrics?track={}&album={}&duration={}",
        edition.id, edition.album, edition.duration))
}

use crate::studio_grant::library_api::{Edition, Revision};

fn cache_path(edition: &Edition) -> std::path::PathBuf {
    api::cache_dir().join("lyrics-community").join(format!(
        "{}-{}-{}.json", edition.id, edition.album, edition.duration
    ))
}

fn verified(value: &Value) -> Option<Revision> {
    use sha2::{Digest,Sha256};
    let version = value["version"].as_u64().filter(|v| *v > 0)?;
    let text = value["text"].as_str()?;
    let hash = Sha256::digest(text.as_bytes()).iter().map(|b|format!("{b:02x}")).collect::<String>();
    if value["digest"].as_str()? != hash { return None; }
    let text = crate::studio_grant::library_api::checked_text(text).ok()?;
    Some(Revision {version, text})
}

fn cached(path: &std::path::Path) -> Option<Revision> {
    use std::io::Read;
    let mut bytes=Vec::new();
    std::fs::File::open(path).ok()?.take(256*1024+1).read_to_end(&mut bytes).ok()?;
    if bytes.len()>256*1024 {return None;}
    verified(&serde_json::from_slice(&bytes).ok()?)
}

fn display_revision(revision: Revision) -> Option<Lyrics> {
    let mut text = crate::manual_lyrics::parse(&revision.text).ok()?;
    text.source = "ASIS";
    text.shared_version = Some(revision.version);
    Some(text)
}

pub fn offline_shared(track: &Track) -> Option<Lyrics> {
    let edition = Edition::new(track)?;
    display_revision(cached(&cache_path(&edition))?)
}

// Readers and administrators use the same verified public endpoint. A cache hit
// alone must never confirm a pending upload. A verified 404 retracts the copy.
pub(crate) fn public_read(edition: &Edition) -> Result<Option<Revision>, ()> {
    let url = format!("https://asis-music.pages.dev/api/lyrics?track={}&album={}&duration={}",
        edition.id, edition.album, edition.duration);
    let path = cache_path(edition);
    let agent: ureq::Agent = ureq::Agent::config_builder()
        .timeout_global(Some(Duration::from_secs(3))).https_only(true).max_redirects(0)
        .max_redirects_will_error(false).http_status_as_error(false).build().into();
    let mut response = agent.get(url).header("Cache-Control", "no-cache").call().map_err(|_| ())?;
    if response.status().as_u16() == 404 {
        let _ = crate::manual_lyrics::remove(&path);
        return Ok(None);
    }
    if !response.status().is_success() { return Err(()); }
    let bytes = response.body_mut().with_config().limit(256*1024).read_to_vec().map_err(|_| ())?;
    let value: Value = serde_json::from_slice(&bytes).map_err(|_| ())?;
    let revision = verified(&value).ok_or(())?;
    if let Some(previous)=cached(&path) {
        if revision.version < previous.version { return Err(()); }
        if revision.version == previous.version {
            return (revision.text == previous.text).then_some(Some(revision)).ok_or(());
        }
    }
    if let Ok(raw)=std::str::from_utf8(&bytes) {
        let _=crate::manual_lyrics::write(&path,raw);
    }
    Ok(Some(revision))
}

pub fn shared(track: &Track) -> Result<Option<Lyrics>, ()> {
    let edition = Edition::new(track).ok_or(())?;
    public_read(&edition)?.map(|revision| display_revision(revision).ok_or(())).transpose()
}

pub fn soundcloud(query: &str) -> Option<String> {
    let q = query.trim();
    (!q.is_empty() && q.len() <= 300 && !q.contains("://") && !q.contains('\\'))
        .then(|| format!("https://soundcloud.com/search/sounds?q={}",enc(q)))
}

pub fn find(track: &Track, mut sources: Sources, token: &str) -> Result<Option<Lyrics>, String> {
    if crate::personal_song::is_local(&track.id) { return Ok(None); }
    if track.ugc { sources.enabled = false; }
    if sources.enabled {
        if let Some(words) = shared(track).unwrap_or_else(|_|offline_shared(track)) { return Ok(Some(words)); }
    }
    lookup(sources, |service| match service {
        Provider::Yandex => match catalogue_id(&track.id) {
            Some(id) => api::lyrics(id, token),
            None => Ok(None),
        },
        Provider::Lrc => lrclib(track),
        Provider::Net => netease(track),
        Provider::Mog => mogtext(track),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn community_requires_matching_bytes_and_positive_revision() {
        use sha2::{Digest,Sha256};
        let text = "[00:00.500]Ветер в поле\n[00:02.500]Утро над рекой";
        let digest=Sha256::digest(text.as_bytes()).iter().map(|b|format!("{b:02x}")).collect::<String>();
        let mut reply=serde_json::json!({"version":4,"text":text,"digest":digest});
        let shown=display_revision(verified(&reply).unwrap()).unwrap();
        assert_eq!(shown.shared_version,Some(4));
        assert!(shown.synced());
        reply["version"]=0.into();
        assert!(verified(&reply).is_none());
        reply["version"]=4.into();
        reply["text"]="По дороге домой".into();
        assert!(verified(&reply).is_none());
    }

    fn minutes(id: u64, artist: &str, title: &str, seconds: u64) -> Value {
        serde_json::json!({
            "id": id, "artistName": artist, "trackName": title, "duration": seconds,
            "syncedLyrics": format!("[00:02.30]Условная строчка {id}\n[00:04.20]Вторая строчка"),
        })
    }

    #[test]
    fn community_uses_only_numeric_edition_and_no_private_uploads() {
        let mut t = Track {id:"42".into(),album:Some("7".into()),duration:Duration::from_secs(60),..Default::default()};
        assert_eq!(community(&t).unwrap(),"https://asis-music.pages.dev/api/lyrics?track=42&album=7&duration=60000");
        t.album=None;
        assert!(community(&t).unwrap().contains("&album=0&"));
        t.id=crate::library::NOW.into();
        assert!(community(&t).is_some());
        t.ugc=true;
        assert!(community(&t).is_none());
        t.ugc=false;
        t.album=Some("7&arg=1".into());
        assert!(community(&t).is_none());
        assert!(soundcloud("https://x/").is_none());
        assert!(soundcloud("A&B").unwrap().ends_with("A%26B"));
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
            Provider::Mog => panic!("MogText is off by default"),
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
        assert!(sources.enabled && sources.lrclib && !sources.netease && !sources.always && !sources.mogtext);
        let mut calls = Vec::new();
        let _ = lookup(sources, |service| { calls.push(service); Ok(None) }).unwrap();
        assert_eq!(calls, [Provider::Yandex, Provider::Lrc]);
    }

    fn release_track(i: usize) -> Track {
        let r = &SUSPENSE[i];
        Track { id:"12345".into(), artists:r.artist.into(), title:r.title.into(),
            album_title:"SUSPENSE".into(), duration:Duration::from_millis(r.millis), ..Track::default() }
    }

    #[test]
    fn album_query_finds_multi_guest_titles_without_adding_mogtext_or_sending_ids() {
        let track = release_track(5);
        let mut calls = vec![];
        let found = catalogue_lrc(&track, |url| {
            calls.push(url.to_owned());
            if url.contains("?q=") {
                assert_eq!(url, format!("https://lrclib.net/api/search?q=Miyagi+{}", enc("Бездна")));
                return Ok(Some(Value::Array(vec![
                    minutes(2, "Miyagi", "Бездна (feat. Endshpil & Someone)", 240),
                    minutes(42542835, "Miyagi", "Бездна (feat. Endshpil & Mav-d)", 240),
                ])));
            }
            Ok(None)
        }).unwrap().unwrap();
        assert!(found.contains("42542835"));
        assert!(calls.iter().all(|u| u.starts_with("https://lrclib.net/api/") && !u.contains("12345")));
        assert_eq!(calls.iter().filter(|u| u.contains("?q=")).count(), 1);
        assert_eq!(credit_score("Miyagi, Mav-d, TumaniYO", "Дорога", "Miyagi", "Дорога (Feat. Mav-d и TumaniYO)"), Some(3));
        assert_eq!(credit_score("Miyagi, PAPILLON", "Zatoichi", "Miyagi FEAT. PAPILLON", "Zatoichi"), Some(2));
        for mut t in [release_track(5), release_track(6)] {
            t.duration = Duration::from_secs(228);
            assert!(catalogue_lrc(&t, |url| { assert!(!url.contains("?q=")); Ok(None) }).unwrap().is_none());
        }
    }

    #[test]
    fn mogtext_is_an_opt_in_last_resort_even_with_external_priority() {
        for always in [false, true] {
            let sources = Sources { mogtext:true, netease:true, always, ..Default::default() };
            for existing in [Provider::Yandex, Provider::Net, Provider::Lrc, Provider::Mog] {
                let mut calls = Vec::new();
                let result = lookup(sources, |service| {
                    calls.push(service);
                    Ok((service == existing).then(|| external("Тестовая строка", "Проверка")))
                }).unwrap();
                assert!(result.is_some());
                assert_eq!(calls.contains(&Provider::Mog), existing == Provider::Mog);
                if existing == Provider::Mog { assert_eq!(calls.last(), Some(&Provider::Mog)); }
            }
            let _ = lookup(Sources { enabled:false, ..sources }, |service| {
                assert_eq!(service, Provider::Yandex);
                Ok(None)
            }).unwrap();
        }
    }

    #[test]
    fn only_a_public_recording_can_generate_one_fixed_origin_request() {
        for (i, r) in SUSPENSE.iter().enumerate() {
            let mut t = release_track(i);
            assert_eq!(mog_url(&t).unwrap(), format!("https://mogtext.com/song/{}/", r.slug));
            t.duration += Duration::from_millis(3000);
            assert!(mog_url(&t).is_some());
            t.duration += Duration::from_millis(1);
            assert!(mog_url(&t).is_none());
        }
        let mut t = release_track(4);
        t.ugc = true;
        assert!(mog_url(&t).is_none());
        t.ugc = false;
        t.id = "local:private".into();
        assert!(mog_url(&t).is_none());
        let mut public = Track { id:"12345".into(), artists:"Artist".into(), title:"Тест".into(),
            album_title:"Record".into(), duration:Duration::from_secs(100), ..Track::default() };
        assert!(mog_url(&public).is_none());
        public.share_proof = Some(crate::sharing::public_fingerprint(&public));
        assert_eq!(mog_url(&public).as_deref(), Some("https://mogtext.com/song/artist-test/"));
        public.title.push('!');
        assert!(mog_url(&public).is_none());
        public.title = "https://example.org".into();
        public.share_proof = Some(crate::sharing::public_fingerprint(&public));
        assert!(mog_url(&public).is_none());
    }

    #[test]
    fn mogtext_validates_identity_joins_original_parts_and_ignores_scripts_and_ads() {
        let t = release_track(4);
        let url = mog_url(&t).unwrap();
        let data = serde_json::json!([{"@type":"MusicRecording", "url":url, "name":"Руины",
            "byArtist":{"name":"Miyagi, Эндшпиль & TumaniYO"}, "inAlbum":{"name":"SUSPENSE"},
            "recordingOf":{"lyrics":{"text":"Не брать обрывок"}}}]);
        let page = format!(r#"<script type="application/ld+json">{data}</script>
            <section><pre class="lyrics-text" id="lyrics-pre-original" data-astro-cid-test>А &amp; Б
Первая &#x41f;</pre>
            <div>Реклама</div><script src="https://invalid"></script>
            <pre class="lyrics-text" data-astro-cid-test>Тест &#39;два&#39;</pre></section>
            <section><pre class="lyrics-text">Посторонний текст</pre></section>"#);
        let result = mog_page(&t, &url, &page).unwrap();
        assert_eq!(result.source, "MogText");
        assert_eq!(result.lines, vec![(None,"А & Б".into()),(None,"Первая П".into()),(None,"Тест 'два'".into())]);
        for bad in ["SUSPENSE", "Руины", "TumaniYO", "MusicRecording", "endshpil-ruiny", "lyrics-pre-original"] {
            assert!(mog_page(&t, &url, &page.replace(bad, "other")).is_none());
        }
        for bad in ["&#0;", "&#xD800;", "<iframe>", "<script>"] {
            assert!(mog_page(&t, &url, &page.replace("&amp;", bad)).is_none());
        }
        assert!(mog_page(&t, &url, &(page + &" ".repeat(1024*1024))).is_none());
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
