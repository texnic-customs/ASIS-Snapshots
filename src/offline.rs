//! Скачанные треки: файлы в папке приложения и список с их сведениями. Скачанный трек играет
//! с диска, без сети; его обложка лежит рядом, чтобы список выглядел так же и без интернета.

use std::fs;
use std::path::PathBuf;
use std::sync::Mutex;

use serde_json::{json, Value};

use crate::api::{self, FileInfo, Profile, Sound, Track};
use crate::session;

const INDEX: &str = "index.json";
/// Отчёты о прослушивании, которые не ушли без сети. Старые выкидываются сверх предела.
const PLAYS: &str = "plays.json";
const PLAYS_LIMIT: usize = 500;
/// Аккаунт и лайки с прошлого запуска: без сети приложение открывается с ними.
const ACCOUNT: &str = "account.json";
/// Отзывы волне, которые не ушли без сети: сессия, затравки и сам отзыв.
const FEEDBACKS: &str = "feedbacks.json";
/// Файл отчётов меняют сразу несколько потоков.
static PLAYS_LOCK: Mutex<()> = Mutex::new(());
/// Обложка скачанного трека: того же размера, что в строках списков.
const COVER_SIZE: &str = "200x200";

#[derive(Clone, Debug)]
pub struct Saved {
    pub track: Track,
    pub codec: String,
    pub bitrate: u64,
    pub quality: String,
    pub bytes: u64,
    pub source_url: Option<String>,
    pub original: bool,
    pub audio_rev: Option<String>,
    pub audio_duration_ms: Option<u64>,
}

impl Saved {
    pub fn path(&self) -> PathBuf {
        dir().join(format!("{}.{}", safe(&self.track.id), safe(&self.codec)))
    }

    /// Подпись качества, как у трека из сети.
    pub fn sound(&self) -> Sound {
        FileInfo { original: self.original, url: String::new(), key: None, codec: self.codec.clone(), bitrate: self.bitrate, quality: self.quality.clone() }.sound()
    }
}

pub fn dir() -> PathBuf {
    api::data_dir().join("downloads")
}

/// Имя файла только из букв, цифр и дефиса: номер трека бывает вида `123:456`.
fn safe(text: &str) -> String {
    text.chars().map(|c| if c.is_ascii_alphanumeric() { c } else { '-' }).collect()
}

fn cover_path(id: &str) -> PathBuf {
    dir().join(format!("{}.jpg", safe(id)))
}

fn value(saved: &Saved) -> Value {
    let mut obj = json!({
        "track": session::track_value(&saved.track),
        "codec": saved.codec,
        "bitrate": saved.bitrate,
        "quality": saved.quality,
        "bytes": saved.bytes,
        "original": saved.original,
    });
    if let Some(url) = &saved.source_url {
        obj["source_url"] = Value::String(url.clone());
    }
    if let Some(rev) = &saved.audio_rev {
        obj["audio_rev"] = Value::String(rev.clone());
    }
    if let Some(dur) = saved.audio_duration_ms {
        obj["audio_duration_ms"] = json!(dur);
    }
    obj
}

fn from(v: &Value) -> Option<Saved> {
    Some(Saved {
        track: session::track_from(&v["track"])?,
        codec: v["codec"].as_str()?.to_string(),
        bitrate: v["bitrate"].as_u64().unwrap_or(0),
        quality: v["quality"].as_str().unwrap_or_default().to_string(),
        bytes: v["bytes"].as_u64().unwrap_or(0),
        source_url: v["source_url"].as_str().map(str::to_string),
        // Старые загрузки не отмечали происхождение звука. При сомнении
        // не используем измерения от другой версии трека с таким же ID.
        original: v["original"].as_bool().unwrap_or(false),
        audio_rev: v["audio_rev"].as_str().map(str::to_string),
        audio_duration_ms: v["audio_duration_ms"].as_u64().filter(|&d| d > 0),
    })
}

const RECENT: &str = "recent.jsonl";

fn complete(path: &std::path::Path, expected: u64) -> bool {
    fs::metadata(path).is_ok_and(|m| m.is_file() && m.len() > 0 && (expected == 0 || m.len() == expected))
}

impl Saved {
    pub fn intact(&self) -> bool { complete(&self.path(), self.bytes) }
}

fn read_index(root: &std::path::Path) -> Vec<Saved> {
    let mut list = Vec::new();
    if let Ok(bytes) = fs::read(root.join(RECENT)) {
        // A crash mid-write must not invalidate earlier records.
        list.extend(bytes.split(|b|*b == b'\n').rev()
            .filter_map(|line|serde_json::from_slice::<Value>(line).ok())
            .filter_map(|v|from(&v)));
    }
    if let Some(Value::Array(rows)) = fs::read(root.join(INDEX)).ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok()) {
        list.extend(rows.iter().filter_map(from));
    }
    let mut ids = std::collections::HashSet::new();
    list.retain(|s|complete(&root.join(format!("{}.{}", safe(&s.track.id),safe(&s.codec))), s.bytes)
        && ids.insert(s.track.id.clone()));
    list
}

pub fn load() -> Vec<Saved> { read_index(&dir()) }

fn snapshot(root: &std::path::Path, list: &[Saved]) -> std::io::Result<()> {
    fs::create_dir_all(root)?;
    let draft = root.join(format!("{INDEX}.tmp"));
    let mut out = std::io::BufWriter::new(fs::File::create(&draft)?);
    use std::io::Write;
    out.write_all(b"[")?;
    for (i,s) in list.iter().enumerate() {
        if i!=0 { out.write_all(b",")?; }
        serde_json::to_writer(&mut out,&value(s))?;
    }
    out.write_all(b"]")?;
    out.flush()?;
    out.get_ref().sync_all()?;
    drop(out);
    fs::rename(draft, root.join(INDEX))?;
    match fs::remove_file(root.join(RECENT)) {
        Err(e) if e.kind()!=std::io::ErrorKind::NotFound => Err(e),
        _=>Ok(())
    }
}

pub fn save(list: &[Saved]) -> std::io::Result<()> { snapshot(&dir(),list) }

fn journal(root: &std::path::Path, saved: &Saved) -> std::io::Result<()> {
    use std::io::Write;
    let mut out = fs::OpenOptions::new().create(true).append(true).open(root.join(RECENT))?;
    writeln!(out, "\n{}", value(saved))?;
    out.sync_data()
}

// Only commit the result of the active job. Dropping a late event after
// clearing a queue, stopping a job or logging out discards its temporary file.
#[derive(Debug)]
pub struct Staged {
    part: PathBuf,
    saved: Saved,
    cover: Option<Vec<u8>>,
}
impl Drop for Staged {
    fn drop(&mut self) { let _ = fs::remove_file(&self.part); }
}
impl Staged {
    pub fn commit(&self) -> Result<Saved,String> {
        if !complete(&self.part,self.saved.bytes) { return Err("Неполный файл трека".into()); }
        let target = self.saved.path();
        fs::rename(&self.part, &target).map_err(|_|"Не удалось сохранить файл трека")?;
        journal(&dir(), &self.saved).map_err(|_|"Не удалось записать список скачанного")?;
        if let Some(picture) = &self.cover {
            let _ = fs::write(cover_path(&self.saved.track.id), picture);
        }
        Ok(self.saved.clone())
    }
}

/// Качает трек целиком в выбранном качестве вместе с обложкой. Блокирует поток.
pub fn download(track: &Track, quality: &str, token: &str) -> Result<std::sync::Arc<Staged>, String> {
    fs::create_dir_all(dir()).map_err(|_| "Не удалось создать папку для скачанного".to_string())?;
    let refreshed = crate::uncensor::refresh_track_metadata(track);
    let info = api::file_info(&refreshed.id, quality, token)?;
    let source_url = (!info.original).then(||info.url.clone());
    let pin = source_url.as_deref().and_then(crate::audio_pin::lookup);
    let audio_rev = pin.as_ref().map(|p|p.hash.to_owned()).or_else(||source_url.as_ref().and_then(|_|crate::uncensor::canonical_audio_rev(&refreshed.id)));
    let audio_duration_ms = source_url.as_ref().and_then(|_|crate::uncensor::canonical_audio_duration_ms(&refreshed.id))
        .or_else(|| Some(refreshed.duration.as_millis() as u64).filter(|&d| d > 0));
    let mut saved = Saved {
        track: Track { batch: None, ..refreshed.clone() },
        codec: info.codec.clone(),
        bitrate: pin.as_ref().and_then(|p|crate::traffic::average(p.bytes,audio_duration_ms?)).unwrap_or(info.bitrate),
        quality: info.quality.clone(),
        bytes: 0,
        original: info.original,
        source_url,
        audio_rev,
        audio_duration_ms,
    };
    static JOB: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let seq = JOB.fetch_add(1,std::sync::atomic::Ordering::Relaxed);
    let part = dir().join(format!("{}-{}-{seq}.part",safe(&refreshed.id),std::process::id()));
    let bytes = match crate::player::save_file(&info, &part) {
        Ok(bytes) => bytes,
        Err(e) => {
            let _ = fs::remove_file(&part);
            return Err(e);
        }
    };
    match crate::hires::inspect_file(&part, true, false) {
        Ok(Some(stream)) => {
            saved.codec = stream.codec.into();
            saved.quality = "lossless".into();
        }
        Ok(None) if quality != "flac-only" && !crate::hires::flac(&info.codec) => {}
        problem => {
            let _ = fs::remove_file(&part);
            return Err(problem.err().unwrap_or_else(|| crate::hires::NO_FLAC.into()));
        }
    }
    let cover = refreshed.cover.as_deref().and_then(|uri| api::cover(uri, COVER_SIZE));
    Ok(std::sync::Arc::new(Staged { part, saved: Saved { bytes, ..saved }, cover }))
}

pub fn remove(saved: &Saved) {
    let _ = fs::remove_file(saved.path());
    let _ = fs::remove_file(cover_path(&saved.track.id));
}

/// Номер трека, а не ключ другой обложки.
pub fn is_track(id: &str) -> bool {
    !id.is_empty() && id.chars().all(|c| c.is_ascii_digit() || c == ':')
}

/// Обложка с диска: у скачанного трека — рядом с файлом, у закреплённого и аватарки — среди
/// сохранённых обложек.
pub fn cover(id: &str) -> Option<Vec<u8>> {
    if is_track(id) {
        return fs::read(cover_path(id)).ok();
    }
    fs::read(api::cache_dir().join("covers").join(format!("{}.jpg", safe(id)))).ok()
}

/// Сохраняет обложку, которая нужна и без сети: закреплённого и аватарки.
pub fn keep_cover(id: &str, bytes: &[u8]) {
    let dir = api::cache_dir().join("covers");
    if fs::create_dir_all(&dir).is_ok() {
        let _ = fs::write(dir.join(format!("{}.jpg", safe(id))), bytes);
    }
}

fn read_json(name: &str) -> Option<Value> {
    serde_json::from_slice(&fs::read(api::data_dir().join(name)).ok()?).ok()
}

fn write_json(name: &str, value: &Value) {
    let dir = api::data_dir();
    if fs::create_dir_all(&dir).is_err() {
        return;
    }
    let draft = dir.join(format!("{name}.tmp"));
    if fs::write(&draft, value.to_string()).is_ok() {
        let _ = fs::rename(&draft, dir.join(name));
    }
}

/// Откладывает отчёты, которые не ушли без сети.
pub fn keep_plays(reports: Vec<Value>) {
    let _guard = PLAYS_LOCK.lock().unwrap();
    let mut list = read_json(PLAYS).and_then(|v| v.as_array().cloned()).unwrap_or_default();
    list.extend(reports);
    let extra = list.len().saturating_sub(PLAYS_LIMIT);
    list.drain(..extra);
    write_json(PLAYS, &Value::Array(list));
}

/// Откладывает отзыв волне, который не ушёл без сети.
pub fn keep_feedback(session: &str, seeds: &[String], feedback: Value) {
    let _guard = PLAYS_LOCK.lock().unwrap();
    let mut list = read_json(FEEDBACKS).and_then(|v| v.as_array().cloned()).unwrap_or_default();
    list.push(serde_json::json!({ "session": session, "seeds": seeds, "feedback": feedback }));
    let extra = list.len().saturating_sub(PLAYS_LIMIT);
    list.drain(..extra);
    write_json(FEEDBACKS, &Value::Array(list));
}

/// Отзывы по сессиям в порядке, в каком они случились.
fn group_feedbacks(list: &[Value]) -> Vec<(String, Vec<String>, Vec<Value>)> {
    let mut sessions: Vec<(String, Vec<String>, Vec<Value>)> = Vec::new();
    for item in list {
        let Some(session) = item["session"].as_str() else { continue };
        let seeds = item["seeds"].as_array().into_iter().flatten().filter_map(|seed| seed.as_str().map(str::to_string)).collect();
        match sessions.iter_mut().find(|(known, _, _)| known == session) {
            Some((_, _, feedbacks)) => feedbacks.push(item["feedback"].clone()),
            None => sessions.push((session.to_string(), seeds, vec![item["feedback"].clone()])),
        }
    }
    sessions
}

fn flush_feedbacks(token: &str) {
    let list = {
        let _guard = PLAYS_LOCK.lock().unwrap();
        let list = read_json(FEEDBACKS).and_then(|v| v.as_array().cloned()).unwrap_or_default();
        if !list.is_empty() {
            let _ = fs::remove_file(api::data_dir().join(FEEDBACKS));
        }
        list
    };
    if list.is_empty() {
        return;
    }
    if let Err(e) = api::wave_feedbacks(&group_feedbacks(&list), token) {
        if api::network_error(&e) {
            let _guard = PLAYS_LOCK.lock().unwrap();
            let mut kept = read_json(FEEDBACKS).and_then(|v| v.as_array().cloned()).unwrap_or_default();
            kept.splice(0..0, list);
            write_json(FEEDBACKS, &Value::Array(kept));
        } else {
            eprintln!("отложенные отзывы волне не приняты: {e}");
        }
    }
}

/// Отправляет отложенные отчёты в фоне. Не дошли из-за сети — останутся до следующего раза;
/// Яндекс отказал — выкидываются, иначе застрянут навсегда.
pub fn flush_plays(token: String) {
    std::thread::spawn(move || {
        flush_feedbacks(&token);
        let list = {
            let _guard = PLAYS_LOCK.lock().unwrap();
            let list = read_json(PLAYS).and_then(|v| v.as_array().cloned()).unwrap_or_default();
            if !list.is_empty() {
                let _ = fs::remove_file(api::data_dir().join(PLAYS));
            }
            list
        };
        if list.is_empty() {
            return;
        }
        if let Err(e) = api::plays(list.clone(), &token) {
            if api::network_error(&e) {
                keep_plays(list);
            } else {
                eprintln!("отложенные отчёты не приняты: {e}");
            }
        }
    });
}

/// Сколько отчётов ждут отправки.
pub fn plays_waiting() -> usize {
    read_json(PLAYS).and_then(|v| v.as_array().map(Vec::len)).unwrap_or(0)
}

pub fn save_account(profile: &Profile, liked: &[String], disliked: &[String]) {
    let value = json!({
        "uid": profile.uid, "name": profile.name, "plus": profile.plus, "login": profile.login, "email": profile.email,
        "avatar": profile.avatar, "plusUntil": profile.plus_until, "family": profile.family,
        "liked": liked, "disliked": disliked,
    });
    write_json(ACCOUNT, &value);
}

pub fn load_account() -> Option<(Profile, Vec<String>, Vec<String>)> {
    let v = read_json(ACCOUNT)?;
    let text = |key: &str| v[key].as_str().unwrap_or_default().to_string();
    let ids = |key: &str| v[key].as_array().into_iter().flatten().filter_map(|id| id.as_str().map(str::to_string)).collect::<Vec<_>>();
    let profile = Profile {
        uid: v["uid"].as_str()?.to_string(),
        name: text("name"),
        plus: v["plus"].as_bool().unwrap_or(false),
        login: text("login"),
        email: text("email"),
        avatar: v["avatar"].as_str().map(str::to_string),
        plus_until: v["plusUntil"].as_str().map(str::to_string),
        family: v["family"].as_bool().unwrap_or(false),
    };
    Some((profile, ids("liked"), ids("disliked")))
}

/// Размер словами: «12,4 МБ», «1,2 ГБ».
pub fn size_label(bytes: u64) -> String {
    let mb = bytes as f64 / 1_048_576.0;
    let text = if mb >= 1024.0 { format!("{:.1} ГБ", mb / 1024.0) } else { format!("{mb:.1} МБ") };
    text.replace('.', ",")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn feedbacks_group_by_session() {
        let item = |session: &str, kind: &str| serde_json::json!({"session": session, "seeds": ["user:onyourwave"], "feedback": {"event": {"type": kind}}});
        let groups = group_feedbacks(&[item("a", "trackStarted"), item("b", "radioStarted"), item("a", "skip")]);
        assert_eq!(groups.len(), 2);
        assert_eq!((groups[0].0.as_str(), groups[0].2.len(), groups[0].1.as_slice()), ("a", 2, ["user:onyourwave".to_string()].as_slice()));
        assert_eq!(groups[0].2[1]["event"]["type"], "skip");
    }

    #[test]
    fn downloaded_sources_preserve_provenance_and_legacy_files_are_unverified() {
        let track = Track { id: "42".into(), title: "Song".into(), artists: "Artist".into(), ..Track::default() };
        let mut raw = json!({"track": session::track_value(&track), "codec": "flac"});
        assert!(!from(&raw).unwrap().original);
        for original in [true, false] {
            raw["original"] = json!(original);
            let saved = from(&raw).unwrap();
            assert_eq!(from(&value(&saved)).unwrap().original, original);
        }
    }

    #[test]
    fn names_and_sizes_read_well() {
        assert_eq!(safe("123:456"), "123-456");
        assert_eq!(size_label(13_002_342), "12,4 МБ");
        assert_eq!(size_label(1_288_490_189), "1,2 ГБ");
        assert!(is_track("123:456") && !is_track("pin:album:5") && !is_track(""));
    }
}

#[cfg(test)]
mod recovery_tests {
    use super::*;
    #[test]
    fn offline_recovery_accepts_only_complete_unique_files() {
        let root = std::env::temp_dir().join(format!("asis-offline-{}-{:?}",std::process::id(),std::thread::current().id()));
        fs::create_dir(&root).unwrap();
        struct Cleanup(PathBuf);
        impl Drop for Cleanup { fn drop(&mut self) { let _=fs::remove_dir_all(&self.0); } }
        let _dir = Cleanup(root.clone());
        let make = |id:&str|Saved {
            track:api::parse_track(&json!({"id":id,"title":"Test","available":true})).unwrap(),
            codec:"mp3".into(), bitrate:320, quality:"high".into(), bytes:4, original:true,
            source_url:None, audio_rev:None, audio_duration_ms:None,
        };
        let one=make("100");
        snapshot(&root,&[one.clone(),make("102"),make("103"),make("104")]).unwrap();
        fs::write(root.join("100.mp3"),[1;4]).unwrap();
        fs::write(root.join("101.mp3"),[1;4]).unwrap();
        fs::write(root.join("102.mp3"),[1;2]).unwrap();
        fs::write(root.join("103.mp3"),[]).unwrap();
        journal(&root,&one).unwrap();
        journal(&root,&make("101")).unwrap();
        use std::io::Write;
        fs::OpenOptions::new().append(true).open(root.join(RECENT)).unwrap().write_all(b"{").unwrap();
        let recovered=read_index(&root);
        assert_eq!(recovered.iter().map(|t|t.track.id.as_str()).collect::<Vec<_>>(),["101","100"]);
        snapshot(&root,&recovered).unwrap();
        assert!(!root.join(RECENT).exists());
        assert_eq!(read_index(&root).len(),2);
    }
}
