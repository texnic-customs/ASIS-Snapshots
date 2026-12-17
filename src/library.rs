//! Public catalogue. The server signs UTF-8 bytes with P-256. Never trust a URL in JSON.
use crate::audio_pin::Pin;
use ring::signature::{UnparsedPublicKey, ECDSA_P256_SHA256_FIXED};
use serde_json::Value;
use std::{
    collections::HashMap,
    sync::{LazyLock, RwLock},
    time::Duration,
};
pub const BASE: &str = "https://github.com/texnic-customs/ASIS-Library/releases/download/audio-1/";
const FEED: &str = "https://asis-music.pages.dev/api/library";
const RAW: &str = "https://raw.githubusercontent.com/texnic-customs/ASIS-Library/main/index.json";
#[derive(Clone)]
pub struct Item {
    pub album: String,
    pub ms: u64,
    pub url: String,
    pub pin: Pin,
}
#[derive(Default)]
struct Library {
    version: u64,
    tracks: HashMap<String, Item>,
}
fn parse(raw: &str) -> Option<Library> {
    if raw.len() > 2_000_000 {
        return None;
    }
    let envelope: Value = serde_json::from_str(raw).ok()?;
    let body = envelope["body"].as_str()?;
    let sig = envelope["sig"].as_str()?;
    if sig.len() != 128 || !sig.is_ascii() {
        return None;
    }
    let mut bytes = [0u8; 64];
    for (i, b) in bytes.iter_mut().enumerate() {
        *b = u8::from_str_radix(&sig[2 * i..2 * i + 2], 16).ok()?
    }
    UnparsedPublicKey::new(
        &ECDSA_P256_SHA256_FIXED,
        &include_bytes!("../assets/library210.pub")[26..],
    )
    .verify(body.as_bytes(), &bytes)
    .ok()?;
    let data: Value = serde_json::from_str(body).ok()?;
    let mut lib = Library {
        version: data["version"].as_u64()?,
        ..Default::default()
    };
    for row in data["tracks"].as_array()? {
        let id = row["id"].as_str()?;
        let album = row["album"].as_str()?;
        let hash = row["hash"].as_str()?;
        let ext = row["ext"].as_str()?;
        let bytes = row["bytes"].as_u64()?;
        let ms = row["ms"].as_u64()?;
        if ![id, album]
            .iter()
            .all(|s| s.parse::<u64>().is_ok_and(|n| n > 0 && n.to_string() == *s))
            || hash.len() != 64
            || !hash.bytes().all(|b| b.is_ascii_hexdigit())
            || !matches!(ext, "mp3" | "flac")
            || !(1024..=64 * 1024 * 1024).contains(&bytes)
            || !(1000..43200000).contains(&ms)
        {
            return None;
        }
        let entry = Item {
            album: album.into(),
            ms,
            url: format!("{BASE}{id}-{hash}.{ext}"),
            pin: Pin {
                id: id.into(),
                hash: hash.into(),
                bytes,
            },
        };
        if lib.tracks.insert(id.into(), entry).is_some() {
            return None;
        }
    }
    Some(lib)
}
static LIB: LazyLock<RwLock<Library>> = LazyLock::new(|| {
    RwLock::new(parse(include_str!("../assets/asis-library.json")).unwrap_or_default())
});
pub fn item(id: &str) -> Option<Item> {
    LIB.read().ok()?.tracks.get(id).cloned()
}
pub fn pin(url: &str) -> Option<Pin> {
    let id = url.strip_prefix(BASE)?.split_once('-')?.0;
    item(id).filter(|i| i.url == url).map(|i| i.pin)
}
fn accept(raw: &str) -> bool {
    let Some(next) = parse(raw) else { return false };
    let mut lock = LIB.write().unwrap();
    if next.version <= lock.version {
        return false;
    }
    *lock = next;
    crate::uncensor::library_changed();
    true
}
fn cache() -> std::path::PathBuf {
    crate::api::data_dir().join("library-v1.json")
}

pub(crate) fn refresh() -> Option<u64> {
    static FETCH: std::sync::Mutex<()> = std::sync::Mutex::new(());
    let _guard = FETCH.lock().ok()?;
    let client: ureq::Agent = ureq::Agent::config_builder()
        .https_only(true)
        .max_redirects(0)
        .timeout_global(Some(Duration::from_secs(8)))
        .build()
        .into();
    for uri in [FEED, RAW] {
        let Ok(mut res) = client.get(uri).call() else {
            continue;
        };
        let Ok(raw) = res
            .body_mut()
            .with_config()
            .limit(2_000_000)
            .read_to_string()
        else {
            continue;
        };
        let Some(lib) = parse(&raw) else { continue };
        if lib.version < LIB.read().ok()?.version {
            continue;
        }
        if accept(&raw) {
            let path = cache();
            let tmp = path.with_extension("download");
            if std::fs::write(&tmp, raw).is_ok() {
                let _ = std::fs::rename(tmp, &path);
            }
        }
        return Some(lib.version);
    }
    None
}
pub fn start() {
    if let Ok(data) = std::fs::read_to_string(cache()) {
        accept(&data);
    }
    std::thread::spawn(|| loop {
        refresh();
        std::thread::sleep(Duration::from_secs(60));
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn authentic_only() {
        let raw = include_str!("../assets/asis-library.json");
        let lib = parse(raw).unwrap();
        let e = &lib.tracks["143970958"];
        assert_eq!(e.album, "38638490");
        assert_eq!(e.ms, 117000);
        assert!(pin(&e.url).is_some());
        assert!(pin(&(e.url.clone() + "?x")).is_none());
        assert!(parse(&raw.replace("117000", "117001")).is_none());
        assert!(!accept(raw));
    }
}

// IDs above 9_000_000_000 are local to the ASIS catalogue, not Yandex tracks.
pub(crate) const NOW: &str = "9999211001";
fn metadata(id: &str, album: &str, ms: u64) -> Option<Value> {
    let (title, release, artists, year) = match (id, album) {
        (NOW, "26642964") => (
            "СЕЙЧАС",
            "IN MY DNA",
            serde_json::json!([{"id":10213190,"name":"NEWLIGHTCHILD"}]),
            2023,
        ),
        ("132069094", "41355581") => (
            "4 am in London",
            "4 am in London",
            serde_json::json!([{"id":4841426,"name":"T-Fest"}]),
            2024,
        ),
        ("118841478", "28026987") => (
            "na Circus",
            "Cristoforo Colombo",
            serde_json::json!([{"id":12666124,"name":"FRIENDLY THUG 52 NGG"},{"id":3246342,"name":"Скриптонит"}]),
            2023,
        ),
        _ => return None,
    };
    let mut value = serde_json::json!({"id":id,"title":title,"durationMs":ms,"year":year,"contentWarning":"explicit","artists":artists,
        "albums":[{"id":album.parse::<u64>().ok()?,"title":release}]});
    if id == "118841478" {
        value["coverUri"] =
            "music-avatars.music.yandex.net/get-music-content/17655650/fe410a6f.a.28026987-4/%%"
                .into();
    }
    Some(value)
}
pub(crate) fn song(id: &str) -> Option<Value> {
    let entry = item(id)?;
    if crate::uncensor::canonical_audio_url(id).as_deref() != Some(&entry.url) {
        return None;
    }
    metadata(id, &entry.album, entry.ms)
}
fn key(text: &str) -> String {
    text.to_lowercase()
        .chars()
        .filter(|c| c.is_alphanumeric())
        .collect()
}
fn match_ids(query: &str) -> impl Iterator<Item = &'static str> {
    let q = key(query);
    [(NOW,"сейчас newlightchild ньюлайтчайлд newlightchildсейчас сейчасnewlightchild ньюлайтчайлдсейчас"),
     ("132069094","4aminlondon 4утравлондоне четыреутравлондоне tfest4aminlondon tfest4утравлондоне"),
     ("118841478","nacircus нациркус насиркус friendlythug52nggnacircus скриптонитnacircus")]
        .into_iter().filter_map(move |(id,aliases)| (q==id||aliases.split_whitespace().any(|alias|alias==q)).then_some(id))
}
pub(crate) fn matches(query: &str) -> bool {
    match_ids(query).any(|id| song(id).is_some())
}
pub(crate) fn merge(query: &str, tracks: &mut Vec<crate::api::Track>) {
    for id in match_ids(query) {
        let Some(hit) = crate::api::catalog_track(id).filter(|_| song(id).is_some()) else {
            continue;
        };
        if tracks.iter().any(|t| {
            t.id != hit.id
                && key(&t.title) == key(&hit.title)
                && key(&t.artists) == key(&hit.artists)
        }) {
            continue;
        }
        let chosen = tracks
            .iter()
            .position(|t| t.id == id)
            .map(|i| tracks.remove(i))
            .unwrap_or(hit);
        tracks.insert(0, chosen);
    }
}
#[cfg(test)]
mod search_tests {
    use super::*;
    #[test]
    fn shared_metadata_requires_signed_album() {
        for (q, id) in [
            ("Сейчас", NOW),
            ("new light child", NOW),
            ("4 утра в Лондоне", "132069094"),
            ("na circus", "118841478"),
        ] {
            assert_eq!(match_ids(q).next(), Some(id));
            let e = item(id).unwrap();
            assert!(metadata(id, &e.album, e.ms).is_some());
            assert!(metadata(id, "13", e.ms).is_none());
            assert!(pin(&e.url).is_some());
        }
        assert_eq!(match_ids("nobody").count(), 0);
        assert!(!crate::sharing::public_track_id(NOW));
    }
}
