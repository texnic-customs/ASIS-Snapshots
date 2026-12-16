//! Explicit MP3 imports into the user's own private playlist. Never change its visibility.
use super::{Playlist, create_playlist, get_fresh, id_text, parse_playlist, playlist_items, playlist_value, result};
use serde_json::Value;
use std::{fs::File, path::Path};

pub const TITLE: &str = "Моя музыка вне каталога";
const MAX_BYTES: u64 = 300 * 1024 * 1024;
const INVALID: &str = "Загрузка остановлена. Проверьте владельца и приватность плейлиста «Моя музыка вне каталога»";
const INVALID_FILE: &str = "Выберите доступные MP3-файлы размером до 300 МБ каждый";

fn number(value: &str) -> bool {
    (1..=18).contains(&value.len()) && !value.starts_with('0') && value.bytes().all(|b| b.is_ascii_digit())
}

fn valid(list: &Playlist, uid: &str) -> bool {
    list.owner == uid && list.title == TITLE && number(&list.kind) && list.kind != "3"
}

fn select(uid: &str, rows: &Value) -> Result<Option<Playlist>, String> {
    if !rows.is_array() && !rows["playlists"].is_array() && !rows["items"].is_array() {
        return Err("Не удалось проверить список плейлистов".into());
    }
    let mut candidate: Option<Playlist> = None;
    for row in playlist_items(rows) {
        if playlist_value(row)["title"].as_str() != Some(TITLE) { continue; }
        let list = parse_playlist(row, uid).ok_or(INVALID)?;
        if list.owner != uid { continue; }
        if !valid(&list, uid) { return Err(INVALID.into()); }
        if candidate.as_ref().is_some_and(|other| other.kind != list.kind) {
            return Err(format!("У вас несколько плейлистов «{TITLE}». Оставьте это название только у одного"));
        }
        candidate = Some(list);
    }
    Ok(candidate)
}

/// Check the live playlist, never a cached copy or a listing with a fallback owner.
fn verify(uid: &str, kind: &str, data: &Value) -> Result<(), String> {
    let live = parse_playlist(data, "").ok_or(INVALID)?;
    let value = playlist_value(data);
    let shared = ["collective", "collaborative", "isCollaborative"].iter().any(|&key| {
        value.get(key).is_some_and(|flag| flag.as_bool() != Some(false))
    });
    if !valid(&live, uid) || live.kind != kind || value["visibility"] != "private" || shared {
        return Err(INVALID.into());
    }
    Ok(())
}

pub fn destination(uid: &str, token: &str) -> Result<Playlist, String> {
    if !number(uid) { return Err(INVALID.into()); }
    let account = get_fresh("account/status", &[], token)?;
    if id_text(&result(&account)["account"]["uid"]).as_deref() != Some(uid) {
        return Err("Аккаунт изменился. Выберите файлы заново".into());
    }
    let response = get_fresh(&format!("users/{uid}/playlists/list"), &[], token)?;
    let list = match select(uid, result(&response))? {
        Some(list) => list,
        None => create_playlist(uid, TITLE, token)?,
    };
    if !valid(&list, uid) { return Err(INVALID.into()); }
    Ok(list)
}

pub(super) fn check_playlist(uid: &str, kind: &str, token: &str) -> Result<(), String> {
    if !number(uid) || !number(kind) || kind == "3" { return Err(INVALID.into()); }
    let details = get_fresh(&format!("users/{uid}/playlists/{kind}"), &[("rich-tracks", "false")], token)?;
    verify(uid, kind, result(&details))
}

pub fn open_mp3(path: &Path) -> Result<File, String> {
    use std::io::Seek;
    use symphonia::core::{codecs::CODEC_TYPE_MP3, io::MediaSourceStream, probe::Hint};
    if !path.extension().and_then(|ext| ext.to_str()).is_some_and(|ext| ext.eq_ignore_ascii_case("mp3"))
        || !path.symlink_metadata().is_ok_and(|m| m.is_file() && (1..=MAX_BYTES).contains(&m.len())) {
        return Err(INVALID_FILE.into());
    }
    let mut file = File::open(path).map_err(|_| INVALID_FILE)?;
    let reader = MediaSourceStream::new(Box::new(file.try_clone().map_err(|_| INVALID_FILE)?), Default::default());
    let mut probe = symphonia::default::get_probe().format(
        Hint::new().with_extension("mp3"), reader, &Default::default(), &Default::default()
    ).map_err(|_| INVALID_FILE)?;
    if !probe.format.default_track().is_some_and(|track| track.codec_params.codec == CODEC_TYPE_MP3)
        || probe.format.next_packet().is_err() {
        return Err(INVALID_FILE.into());
    }
    drop(probe);
    file.rewind().map_err(|_| INVALID_FILE)?;
    Ok(file)
}

pub(super) fn read_mp3(path: &Path) -> Result<Vec<u8>, String> {
    use std::io::Read;
    let mut bytes = Vec::new();
    open_mp3(path)?.take(MAX_BYTES + 1).read_to_end(&mut bytes).map_err(|_| INVALID_FILE)?;
    if bytes.is_empty() || bytes.len() as u64 > MAX_BYTES { return Err(INVALID_FILE.into()); }
    Ok(bytes)
}

pub(super) fn valid_target(url: &str, id: &str) -> bool {
    if url.len() > 4096 || id.len() != 36 || !id.bytes().enumerate().all(|(i, b)| {
        if matches!(i, 8 | 13 | 18 | 23) { b == b'-' } else { b.is_ascii_hexdigit() }
    }) { return false; }
    let Some((authority, key)) = url.strip_prefix("https://").and_then(|s| s.split_once("/upload-target/")) else { return false };
    let host = authority.strip_suffix(":443").unwrap_or(authority).to_ascii_lowercase();
    (host.ends_with(".music.yandex.ru") || host.ends_with(".music.yandex.net"))
        && host.len() <= 253 && host.split('.').all(|label| (1..=63).contains(&label.len())
            && !label.starts_with('-') && !label.ends_with('-')
            && label.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-'))
        && (1..=2048).contains(&key.len()) && !key.starts_with(['.', '~'])
        && key.bytes().all(|b| b.is_ascii_alphanumeric() || b"._~-".contains(&b))
}

pub(super) fn accepted(status: u16, bytes: &[u8]) -> bool {
    if !matches!(status, 200 | 201 | 202 | 204) { return false; }
    if bytes.is_empty() { return status != 200; }
    serde_json::from_slice::<Value>(bytes).is_ok_and(|value| {
        value["error"].is_null() && matches!(value["result"].as_str(), Some("OK" | "CREATED" | "ACCEPTED"))
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn select_one_owned_destination_and_reject_ambiguity_or_unknown_response() {
        let mine = json!({"kind":10,"title":TITLE});
        let other = json!({"kind":11,"title":TITLE,"owner":{"uid":99}});
        assert!(select("42", &json!([other])).unwrap().is_none());
        assert_eq!(select("42", &json!([other, mine, mine])).unwrap().unwrap().kind, "10");
        assert!(select("42", &json!([mine, {"kind":11,"title":TITLE}])).is_err());
        assert!(select("42", &json!([{"kind":3,"title":TITLE}])).is_err());
        assert!(select("42", &json!({"error":"offline"})).is_err());
    }

    #[test]
    fn only_exact_private_noncollaborative_playlist_is_eligible() {
        let list = json!({"kind":10, "owner":{"uid":42},"title":TITLE, "visibility":"private"});
        assert!(verify("42", "10", &json!({"playlist": list})).is_ok());
        for (key, value) in [
            ("kind",json!(11)), ("owner",json!({"uid":43})), ("owner", Value::Null), ("title",json!("other")),
            ("visibility",json!("public")), ("visibility",Value::Null), ("collective",json!(true)),
            ("collaborative",json!(true)), ("isCollaborative",json!("true"))
        ] {
            let mut modified = list.clone();
            modified[key] = value;
            assert!(verify("42", "10", &modified).is_err(), "{key}");
        }
    }

    #[test]
    fn signed_upload_requires_yandex_host_scoped_path_uuid_and_positive_reply() {
        let id = "11112222-3333-4444-5555-666677778888";
        let valid = "https://loader.music.yandex.ru/upload-target/abc~.2_0";
        assert!(valid_target(valid, id));
        assert!(!valid_target(valid, "42"));
        for url in ["http://up.music.yandex.ru/upload-target/a", "https://up.music.yandex.ru.evil/upload-target/a",
            "https://name@up.music.yandex.net/upload-target/a", "https://up.music.yandex.net/upload-target/../file",
            "https://up.music.yandex.net/upload-target/a?k=1","https://up.music.yandex.net:444/upload-target/a"] {
            assert!(!valid_target(url, id));
        }
        assert!(accepted(201, br#"{"result":"CREATED"}"#));
        assert!(!accepted(302, b""));
        assert!(!accepted(200, br#"{"error":"expired"}"#));
    }
}
