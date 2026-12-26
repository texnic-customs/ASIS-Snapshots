//! The local library is not Yandex's UGC catalogue or the shared download cache.
//! A record refers to one immutable generation owned by one ASIS account.
//! Never persist the imported file path, expose it as a URL, or modify the source.
use crate::{api::{self, Track}, manual_lyrics};
use image::{codecs::jpeg::JpegEncoder, DynamicImage, ImageDecoder, ImageFormat, ImageReader, Limits};
use ring::rand::{SecureRandom, SystemRandom};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashSet;
use std::fs::{self, File};
use std::io::{self, Cursor, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const PREFIX: &str = "asis-local-";
const MAX_AUDIO: u64 = 2 * 1024 * 1024 * 1024;
const MAX_PICTURE: u64 = 24 * 1024 * 1024;
const BAD_AUDIO: &str = "Не удалось прочитать песню. Выберите исправный MP3, FLAC, M4A или AAC до 2 ГБ.";
const BAD_IMAGE: &str = "Выберите обложку JPEG, PNG или WebP до 24 МБ и 24 мегапикселей.";
const MISSING: &str = "Песня не найдена в этом аккаунте.";
const STORAGE: &str = "Не удалось сохранить песню. Проверьте свободное место и доступ к папке ASIS.";
static MUTATION: Mutex<()> = Mutex::new(());

#[path = "song_import.rs"]
pub(crate) mod batch;

#[derive(Clone, Default)]
pub struct Draft {
    pub id: Option<String>,
    pub audio: Option<PathBuf>,
    pub title: String,
    pub artist: String,
    pub artist_id: String,
    pub cover: Option<Vec<u8>>,
    pub lyrics: String,
}

impl std::fmt::Debug for Draft {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("PersonalSongDraft")
    }
}

// Treat the entire namespace as private, even for broken entries in an old queue.
// Only fully validated IDs below can reach the filesystem.
pub fn is_local(id: &str) -> bool { id.starts_with(PREFIX) }

fn hex(s: &str, len: usize) -> bool {
    s.len() == len && s.bytes().all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

fn valid_id(id: &str) -> bool { id.strip_prefix(PREFIX).is_some_and(|s| hex(s, 32)) }

pub(crate) fn nonce() -> Result<String, String> {
    let mut bytes = [0; 16];
    SystemRandom::new().fill(&mut bytes).map_err(|_| STORAGE)?;
    Ok(bytes.iter().map(|b| format!("{b:02x}")).collect())
}

fn regular(path: &Path) -> bool {
    fs::symlink_metadata(path).is_ok_and(|m| m.is_file() && !reparse(&m))
}

#[cfg(windows)]
fn reparse(m: &fs::Metadata) -> bool {
    use std::os::windows::fs::MetadataExt;
    m.file_attributes() & 0x400 != 0
}

#[cfg(not(windows))]
fn reparse(m: &fs::Metadata) -> bool { m.is_symlink() }

fn directory(path: &Path) -> bool {
    fs::symlink_metadata(path).is_ok_and(|m| m.is_dir() && !reparse(&m))
}

fn ensure_dir(path: &Path) -> Result<(), String> {
    if !directory(path) && fs::create_dir(path).is_err() && !directory(path) {
        return Err(STORAGE.into());
    }
    Ok(())
}

fn library(root: &Path, uid: &str, create: bool) -> Option<PathBuf> {
    if uid.trim().is_empty() { return None; }
    let base = root.join("personal-songs");
    let owner = base.join(Sha256::digest(uid.as_bytes()).iter().map(|b| format!("{b:02x}")).collect::<String>());
    if create {
        fs::create_dir_all(root).ok()?;
        ensure_dir(&base).ok()?;
        ensure_dir(&owner).ok()?;
    }
    (directory(&base) && directory(&owner)).then_some(owner)
}

fn read_limited(path: &Path, limit: u64) -> Option<Vec<u8>> {
    if !regular(path) { return None; }
    let f = File::open(path).ok()?;
    if !(1..=limit).contains(&f.metadata().ok()?.len()) { return None; }
    let mut bytes = Vec::new();
    f.take(limit + 1).read_to_end(&mut bytes).ok()?;
    (bytes.len() as u64 <= limit).then_some(bytes)
}

fn store_bytes(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let mut f = File::create_new(path)?;
    f.write_all(bytes)?;
    f.sync_all()
}

fn extension(path: &Path) -> String {
    path.extension().and_then(|e| e.to_str()).unwrap_or_default().to_ascii_lowercase()
}

pub fn text(path: &Path) -> Result<String, String> {
    const BAD: &str = "Выберите файл TXT или LRC в UTF-8 или UTF-16 с меткой кодировки.";
    if !matches!(extension(path).as_str(), "txt" | "lrc") { return Err(BAD.into()); }
    let bytes = read_limited(path, 2 * manual_lyrics::MAX_BYTES as u64 + 2).ok_or(BAD)?;
    let raw = if bytes.starts_with(&[0xff, 0xfe]) || bytes.starts_with(&[0xfe, 0xff]) {
        if bytes.len() % 2 != 0 { return Err(BAD.into()); }
        let units: Vec<_> = bytes[2..].chunks_exact(2).map(|p| {
            if bytes[0] == 0xff { u16::from_le_bytes([p[0], p[1]]) }
            else { u16::from_be_bytes([p[0], p[1]]) }
        }).collect();
        String::from_utf16(&units).map_err(|_| BAD)?
    } else {
        String::from_utf8(bytes).map_err(|_| BAD)?
    };
    let raw = manual_lyrics::normalize(&raw)?;
    manual_lyrics::parse(&raw)?;
    Ok(raw)
}

fn decode(bytes: &[u8]) -> Result<DynamicImage, String> {
    let mut reader = ImageReader::new(Cursor::new(bytes)).with_guessed_format().map_err(|_| BAD_IMAGE)?;
    if !matches!(reader.format(), Some(ImageFormat::Jpeg | ImageFormat::Png | ImageFormat::WebP)) {
        return Err(BAD_IMAGE.into());
    }
    let mut limits = Limits::default();
    limits.max_image_width = Some(8192);
    limits.max_image_height = Some(8192);
    limits.max_alloc = Some(128 * 1024 * 1024);
    reader.limits(limits);
    let mut decoder = reader.into_decoder().map_err(|_| BAD_IMAGE)?;
    let (w, h) = decoder.dimensions();
    if !(1..=24_000_000).contains(&(u64::from(w) * u64::from(h))) || decoder.total_bytes() > 128 * 1024 * 1024 {
        return Err(BAD_IMAGE.into());
    }
    let orientation = decoder.orientation().ok();
    let mut image = DynamicImage::from_decoder(decoder).map_err(|_| BAD_IMAGE)?;
    if let Some(o) = orientation { image.apply_orientation(o); }
    Ok(image)
}

pub fn picture(path: &Path) -> Result<Vec<u8>, String> {
    let original = read_limited(path, MAX_PICTURE).ok_or(BAD_IMAGE)?;
    picture_bytes(&original)
}

pub(crate) fn picture_bytes(original: &[u8]) -> Result<Vec<u8>, String> {
    if original.len() as u64 > MAX_PICTURE { return Err(BAD_IMAGE.into()); }
    let mut img = decode(original)?;
    // Match the square player artwork and keep the original file untouched.
    let side = img.width().min(img.height());
    if img.width() != img.height() {
        img = img.crop_imm((img.width()-side)/2, (img.height()-side)/2, side, side);
    }
    if side > 1200 { img = img.thumbnail(1200, 1200); }
    // Re-encode pixels only. Embedded GPS, camera and file metadata stay outside ASIS.
    let mut jpeg = Vec::new();
    JpegEncoder::new_with_quality(&mut jpeg, 91).encode_image(&img.to_rgb8()).map_err(|_| BAD_IMAGE)?;
    Ok(jpeg)
}

fn label(s: &str) -> String {
    s.chars().filter(|c| !c.is_control() && !matches!(*c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
        .take(160).collect::<String>().trim().to_owned()
}

fn filename(artist: &str, title: &str, ext: &str) -> String {
    let clean = |s: &str| s.chars().map(|c| match c {
        '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' => '_',
        _ => c,
    }).take(28).collect::<String>();
    format!("{} - {}.{ext}", clean(artist), clean(title))
}

struct Audio {
    title: String, artist: String, duration: Duration, codec: &'static str, bytes: u64,
    bits: u32, rate: u32, cover: Option<Vec<u8>>, lyrics: String,
}

fn inspect(path: &Path) -> Result<Audio, String> {
    inspect_details(path, false)
}

fn inspect_details(path: &Path, with_assets: bool) -> Result<Audio, String> {
    use symphonia::core::{
        codecs::{CODEC_TYPE_AAC, CODEC_TYPE_FLAC, CODEC_TYPE_MP3},
        io::MediaSourceStream,
        meta::{Limit, MetadataOptions, MetadataRevision, StandardTagKey, StandardVisualKey, Value as TagValue},
        probe::Hint,
    };
    let ext = extension(path);
    if !regular(path) || !matches!(ext.as_str(), "mp3" | "m4a" | "aac" | "flac") { return Err(BAD_AUDIO.into()); }
    let f = File::open(path).map_err(|_| BAD_AUDIO)?;
    let bytes = f.metadata().map_err(|_| BAD_AUDIO)?.len();
    if !(1..=MAX_AUDIO).contains(&bytes) { return Err(BAD_AUDIO.into()); }
    let stream = MediaSourceStream::new(Box::new(f), Default::default());
    let opts = MetadataOptions {
        limit_metadata_bytes: Limit::Maximum(1024 * 1024),
        limit_visual_bytes: Limit::Maximum(if with_assets { MAX_PICTURE as usize } else { 256 * 1024 }),
    };
    let mut media = symphonia::default::get_probe().format(
        Hint::new().with_extension(&ext), stream, &Default::default(), &opts,
    ).map_err(|_| BAD_AUDIO)?;
    let track = media.format.default_track().ok_or(BAD_AUDIO)?;
    let id = track.id;
    let params = &track.codec_params;
    let codec = match (params.codec, ext.as_str()) {
        (CODEC_TYPE_AAC, "m4a") => "aac-mp4",
        (CODEC_TYPE_AAC, "aac") => "aac",
        (CODEC_TYPE_FLAC, "m4a") => "flac-mp4",
        (CODEC_TYPE_FLAC, "flac") => "flac",
        (CODEC_TYPE_MP3, "mp3") => "mp3",
        _ => return Err(BAD_AUDIO.into()),
    };
    let seconds = |frames: u64| match params.time_base {
        Some(tb) => frames as f64 * tb.numer as f64 / tb.denom as f64,
        None => frames as f64 / params.sample_rate.unwrap_or(0) as f64,
    };
    let length = params.n_frames.map(seconds);
    let time_base = params.time_base;
    let rate = params.sample_rate;
    let bits = params.bits_per_sample.unwrap_or_default();
    let mut decoder = symphonia::default::get_codecs().make(params, &Default::default()).map_err(|_| BAD_AUDIO)?;
    let mut valid = false;
    let mut end = 0;
    while let Ok(packet) = media.format.next_packet() {
        if packet.track_id() != id { continue; }
        if !valid {
            valid = decoder.decode(&packet).is_ok_and(|b| b.frames() > 0);
            if !valid { return Err(BAD_AUDIO.into()); }
        }
        if length.is_some_and(|s| s > 0.) { break; }
        end = end.max(packet.ts().saturating_add(packet.dur()));
    }
    let measured = match time_base {
        Some(tb) => end as f64 * tb.numer as f64 / tb.denom as f64,
        None => end as f64 / rate.unwrap_or(0) as f64,
    };
    let duration = length.filter(|s| *s > 0.).unwrap_or(measured);
    if !valid || !(0.001..86400.).contains(&duration) { return Err(BAD_AUDIO.into()); }
    let mut title = String::new();
    let mut artist = String::new();
    let mut album_artist = String::new();
    let mut lyrics = String::new();
    let mut cover = None;
    let mut fill = |rev: &MetadataRevision| {
        if with_assets && cover.is_none() {
            let visuals = rev.visuals();
            if let Some(pic) = visuals.iter().find(|p| p.usage == Some(StandardVisualKey::FrontCover)).or_else(|| visuals.first()) {
                cover = picture_bytes(&pic.data).ok();
            }
        }
        for tag in rev.tags() {
            if let TagValue::String(value) = &tag.value {
                match tag.std_key {
                    Some(StandardTagKey::TrackTitle) if title.is_empty() => title = label(value),
                    Some(StandardTagKey::Artist) if artist.is_empty() => artist = label(value),
                    Some(StandardTagKey::AlbumArtist) if album_artist.is_empty() => album_artist = label(value),
                    Some(StandardTagKey::Lyrics) if with_assets && lyrics.is_empty() => {
                        if let Ok(words) = manual_lyrics::normalize(value) {
                            if manual_lyrics::parse(&words).is_ok() { lyrics = words; }
                        }
                    }
                    _ => {}
                }
            }
        }
    };
    if let Some(log) = media.metadata.get() {
        if let Some(rev) = log.current() { fill(rev); }
    }
    if let Some(rev) = media.format.metadata().current() { fill(rev); }
    if artist.is_empty() { artist = album_artist; }
    if title.is_empty() {
        let stem = path.file_stem().and_then(|s| s.to_str()).unwrap_or_default();
        if let Some((name, song)) = stem.split_once(" - ") {
            if artist.is_empty() { artist = label(name); }
            title = label(song);
        } else { title = label(stem); }
    }
    Ok(Audio { title, artist, duration: Duration::from_secs_f64(duration), codec, bytes,
        bits, rate: rate.unwrap_or_default(), cover, lyrics })
}

pub fn probe(path: &Path) -> Result<(String, String, Duration), String> {
    let info = inspect(path)?;
    Ok((info.title, info.artist, info.duration))
}

struct Record {
    track: Track,
    codec: String,
    bytes: u64,
    bits: u32,
    rate: u32,
    modified: u64,
    revision: PathBuf,
    file: PathBuf,
}

fn credit_id(raw: &str) -> bool {
    raw.is_empty() || (raw.len() <= 19 && !raw.starts_with('0') && raw.bytes().all(|c| c.is_ascii_digit()))
}

fn record(dir: &Path) -> Option<Record> {
    let id = dir.file_name()?.to_str()?;
    if !valid_id(id) || !directory(dir) { return None; }
    let bytes = read_limited(&dir.join("song.json"), 16384)?;
    let v: Value = serde_json::from_slice(&bytes).ok()?;
    let generation = v["generation"].as_str()?;
    let artist_id = v["artist_id"].as_str()?;
    let ext = v["ext"].as_str()?;
    let codec = v["codec"].as_str()?;
    if !hex(generation, 16) || !credit_id(artist_id) ||
        !matches!((ext, codec), ("mp3","mp3") | ("flac","flac") | ("m4a","flac-mp4" | "aac-mp4") | ("aac","aac")) {
        return None;
    }
    let revision = dir.join(generation);
    if !directory(&revision) { return None; }
    let artist = label(v["artist"].as_str()?);
    let title = label(v["title"].as_str()?);
    let ms = v["duration"].as_u64()?;
    if title.is_empty() || artist.is_empty() || !(1..86_400_000).contains(&ms) { return None; }
    let file = revision.join(filename(&artist, &title, ext));
    let track = Track {
        id: id.into(), title, artists: artist.clone(),
        artist_list: vec![(artist, artist_id.into())],
        duration: Duration::from_millis(ms),
        cover: regular(&revision.join("cover.jpg")).then(|| id.to_owned()),
        ..Default::default()
    };
    Some(Record {
        track, revision, file, codec: codec.to_owned(),
        bytes: v["bytes"].as_u64()?,
        bits: v["bits"].as_u64().unwrap_or_default().min(64) as u32,
        rate: v["rate"].as_u64().unwrap_or_default().min(768_000) as u32,
        modified: v["modified"].as_u64()?,
    })
}

fn lookup(root: &Path, uid: &str, id: &str) -> Option<Record> {
    if !valid_id(id) { return None; }
    let item = record(&library(root, uid, false)?.join(id))?;
    regular(&item.file).then_some(item)
}

fn scan(root: &Path, uid: &str) -> (Vec<Track>, HashSet<String>) {
    let Some(dir) = library(root, uid, false) else { return Default::default(); };
    let Ok(items) = fs::read_dir(dir) else { return Default::default(); };
    let mut tracks: Vec<_> = items.flatten().filter_map(|p| record(&p.path()))
        .filter(|item| regular(&item.file)).collect();
    tracks.sort_unstable_by_key(|r| std::cmp::Reverse(r.modified));
    batch::prefer_quality(&mut tracks);
    let mut mp3 = HashSet::new();
    let rows = tracks.into_iter().map(|mut r| {
        if r.codec == "mp3" { mp3.insert(r.track.id.clone()); }
        r.track.lyrics = regular(&manual_lyrics::storage(root, uid, &r.track.id));
        r.track
    }).collect();
    (rows, mp3)
}

pub fn list_with_mp3(uid: &str) -> (Vec<Track>, HashSet<String>) { scan(&api::data_dir(), uid) }

pub fn audio_path(uid: &str, id: &str) -> Option<PathBuf> {
    lookup(&api::data_dir(), uid, id).map(|r| r.file)
}

fn playback_at(root: &Path, uid: &str, id: &str) -> Option<(PathBuf, String, api::Sound)> {
    let r = lookup(root, uid, id)?;
    let bitrate = (r.bytes as f64 * 8. / r.track.duration.as_secs_f64() / 1000.).round() as u64;
    let info = api::FileInfo {
        original: false, key: None, codec: r.codec, bitrate,
        url: String::new(), quality: String::new(),
    };
    let sound = info.sound();
    Some((r.file, info.codec, sound))
}

pub fn playback(uid: &str, id: &str) -> Option<(PathBuf, String, api::Sound)> {
    playback_at(&api::data_dir(), uid, id)
}

pub fn cover(uid: &str, uri: &str) -> Option<Vec<u8>> {
    let r = lookup(&api::data_dir(), uid, uri)?;
    read_limited(&r.revision.join("cover.jpg"), MAX_PICTURE)
}

fn open_at(root: &Path, uid: &str, id: &str) -> Result<Draft, String> {
    let item = lookup(root, uid, id).ok_or(MISSING)?;
    let file = manual_lyrics::storage(root, uid, id);
    let lyrics = if file.exists() { manual_lyrics::read(&file).ok_or("Не удалось открыть сохранённый текст")? }
        else { String::new() };
    Ok(Draft {
        id: Some(id.to_owned()), audio: Some(item.file),
        artist: item.track.artists, title: item.track.title,
        artist_id: item.track.artist_list[0].1.clone(),
        lyrics, cover: read_limited(&item.revision.join("cover.jpg"), MAX_PICTURE),
    })
}

pub fn open(uid: &str, id: &str) -> Result<Draft, String> {
    open_at(&api::data_dir(), uid, id)
}

fn copy_source(input: &Path, output: &Path) -> Result<(), String> {
    if !regular(input) { return Err(BAD_AUDIO.into()); }
    let src = File::open(input).map_err(|_| BAD_AUDIO)?;
    let len = src.metadata().map_err(|_| BAD_AUDIO)?.len();
    if !(1..=MAX_AUDIO).contains(&len) { return Err(BAD_AUDIO.into()); }
    let mut dest = File::create_new(output).map_err(|_| STORAGE)?;
    let copied = io::copy(&mut src.take(MAX_AUDIO + 1), &mut dest).map_err(|_| STORAGE)?;
    if copied != len { return Err("Исходный файл изменился. Выберите его заново.".into()); }
    dest.sync_all().map_err(|_| STORAGE.into())
}

// Only generated paths, never the picker source or arbitrary files from a directory.
fn discard(revision: &Path, file: &Path) {
    if !directory(revision) || file.parent() != Some(revision) { return; }
    let _ = fs::remove_file(file);
    let _ = fs::remove_file(revision.join("cover.jpg"));
    let _ = fs::remove_dir(revision);
}

fn store_words(path: &Path, raw: &str) -> io::Result<()> {
    if raw.trim().is_empty() { manual_lyrics::remove(path) }
    else { manual_lyrics::write(path, raw) }
}

fn save_at(root: &Path, uid: &str, draft: Draft) -> Result<Track, String> {
    save_checked_at(root, uid, draft, None)
}

fn save_checked_at(root: &Path, uid: &str, draft: Draft, expected: Option<[u8;32]>) -> Result<Track, String> {
    let _guard = MUTATION.lock().map_err(|_| STORAGE)?;
    let title = label(&draft.title);
    let artist = label(&draft.artist);
    let artist_id = draft.artist_id.trim();
    if title.is_empty() { return Err("Введите название песни".into()); }
    if artist.is_empty() { return Err("Укажите исполнителя".into()); }
    if !credit_id(artist_id) { return Err("Выберите исполнителя заново".into()); }
    let raw = manual_lyrics::normalize(&draft.lyrics)?;
    if !raw.trim().is_empty() { manual_lyrics::parse(&raw)?; }
    let audio = draft.audio.as_deref().ok_or("Выберите аудиофайл")?;
    let ext = extension(audio);
    if !matches!(ext.as_str(), "mp3" | "flac" | "m4a" | "aac") { return Err(BAD_AUDIO.into()); }
    let base = library(root, uid, true).ok_or(STORAGE)?;
    let (id, previous) = match draft.id {
        Some(id) => {
            let item = lookup(root, uid, &id).ok_or(MISSING)?;
            (id, Some(item))
        }
        None => (format!("{PREFIX}{}", nonce()?), None),
    };
    let dir = base.join(&id);
    let generation = nonce()?[..16].to_owned();
    let revision = dir.join(&generation);
    let file = revision.join(filename(&artist, &title, &ext));
    let words = manual_lyrics::storage(root, uid, &id);
    let before = if words.exists() { manual_lyrics::read(&words).ok_or("Не удалось открыть сохранённые слова")? }
        else { String::new() };
    let temp = dir.join(format!("{generation}.json"));
    if previous.is_none() { fs::create_dir(&dir).map_err(|_| STORAGE)?; }
    fs::create_dir(&revision).map_err(|_| STORAGE)?;
    let result = (|| -> Result<Track, String> {
        // Link only a copy already owned by this account. Never link the original import.
        let same = previous.as_ref().is_some_and(|p| p.file == audio);
        if !same || fs::hard_link(audio, &file).is_err() { copy_source(audio, &file)?; }
        if let Some(expected) = expected {
            if batch::fingerprint(&file, &Default::default()) != Some(expected) {
                return Err("Исходный файл изменился. Обновите список песен.".into());
            }
        }
        let info = inspect(&file)?;
        if let Some(bytes) = &draft.cover {
            if bytes.len() as u64 > MAX_PICTURE || image::guess_format(bytes).ok() != Some(ImageFormat::Jpeg) {
                return Err(BAD_IMAGE.into());
            }
            let img = decode(bytes)?;
            if img.width() > 1200 || img.height() > 1200 { return Err(BAD_IMAGE.into()); }
            store_bytes(&revision.join("cover.jpg"), bytes).map_err(|_| STORAGE)?;
        }
        let modified = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_millis() as u64;
        let row = json!({
            "title": title, "artist": artist, "artist_id": artist_id,
            "generation": generation, "ext": ext, "codec": info.codec,
            "bits": info.bits, "rate": info.rate,
            "duration": info.duration.as_millis() as u64, "bytes": info.bytes, "modified": modified,
        });
        store_bytes(&temp, row.to_string().as_bytes()).map_err(|_| STORAGE)?;
        if raw != before { store_words(&words, &raw).map_err(|_| STORAGE)?; }
        // The atomic index swap is the only point when readers see the new audio and picture.
        if fs::rename(&temp, dir.join("song.json")).is_err() {
            if raw != before { let _ = store_words(&words, &before); }
            return Err(STORAGE.into());
        }
        Ok(Track {
            id: id.clone(), artists: artist.clone(), artist_list: vec![(artist, artist_id.to_owned())],
            title, duration: info.duration, lyrics: !raw.trim().is_empty(),
            cover: draft.cover.as_ref().map(|_| id.clone()), ..Default::default()
        })
    })();
    if result.is_err() {
        let _ = fs::remove_file(&temp);
        discard(&revision, &file);
        if previous.is_none() { let _ = fs::remove_dir(&dir); }
    } else if let Some(old) = previous {
        discard(&old.revision, &old.file);
    }
    result
}

pub fn save(uid: &str, draft: Draft) -> Result<Track, String> {
    save_at(&api::data_dir(), uid, draft)
}

/// Verify the copied file against the exact MP3 previewed in the editor.
pub(crate) fn save_preview(uid: &str, draft: Draft, audio: &[u8]) -> Result<Track, String> {
    let hash = ring::digest::digest(&ring::digest::SHA256, audio);
    let expected: [u8; 32] = hash.as_ref().try_into().map_err(|_| BAD_AUDIO)?;
    save_checked_at(&api::data_dir(), uid, draft, Some(expected))
}

fn remove_at(root: &Path, uid: &str, id: &str) -> Result<(), String> {
    let _guard = MUTATION.lock().map_err(|_| STORAGE)?;
    if !valid_id(id) { return Err(MISSING.into()); }
    let dir = library(root, uid, false).ok_or(MISSING)?.join(id);
    let item = record(&dir).ok_or(MISSING)?;
    let words = manual_lyrics::storage(root, uid, id);
    let pending = dir.join(format!("{}.removed", nonce()?));
    let json = dir.join("song.json");
    fs::rename(&json, &pending).map_err(|_| STORAGE)?;
    if manual_lyrics::remove(&words).is_err() {
        let _ = fs::rename(&pending, &json);
        return Err(STORAGE.into());
    }
    discard(&item.revision, &item.file);
    let _ = fs::remove_file(pending);
    let _ = fs::remove_dir(dir);
    Ok(())
}

pub fn remove(uid: &str, id: &str) -> Result<(), String> {
    remove_at(&api::data_dir(), uid, id)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    fn list_at(root: &Path, uid: &str) -> Vec<Track> { scan(root, uid).0 }

    // One second of silence, 8 kHz, mono, generated locally.
    pub(crate) fn silence() -> Vec<u8> {
        let hex = concat!(
            "664c6143000000221000100000000b00000d01f400f000001f401ee0193671609c7d63cfe89b920ad313",
            "84000028200000007265666572656e6365206c6962464c414320312e342e3320323032333036323300000000",
            "fff8c4080004000000f854fff87408010f3f8000000048f3"
        );
        (0..hex.len()).step_by(2).map(|p| u8::from_str_radix(&hex[p..p + 2], 16).unwrap()).collect()
    }

    struct Temp(PathBuf);
    impl Temp {
        fn new() -> Temp {
            let path = std::env::temp_dir().join(format!("asis-song-{}", nonce().unwrap()));
            fs::create_dir(&path).unwrap();
            Temp(path)
        }

        fn draft(&self) -> Draft {
            let audio = self.0.join("Север - Звёзды.flac");
            fs::write(&audio, silence()).unwrap();
            Draft {
                audio: Some(audio),
                title: "Звёзды".into(), artist: "Север".into(), artist_id: "123".into(),
                lyrics: "[00:00.15]Свет".into(), ..Draft::default()
            }
        }
    }

    impl Drop for Temp {
        fn drop(&mut self) {
            // Only our own single-use fixture underneath the process test temp directory.
            if self.0.parent() == Some(std::env::temp_dir().as_path())
                && self.0.file_name().unwrap().to_string_lossy().starts_with("asis-song-") {
                let _ = fs::remove_dir_all(&self.0);
            }
        }
    }

    #[test]
    fn private_save_rejects_changed_source_before_commit() {
        let temp = Temp::new();
        let draft = temp.draft();
        assert!(save_checked_at(&temp.0, "alice", draft.clone(), Some([0;32])).is_err());
        assert!(list_at(&temp.0, "alice").is_empty());
        let expected = batch::fingerprint(draft.audio.as_deref().unwrap(), &Default::default());
        assert!(expected.is_some());
        assert!(save_checked_at(&temp.0, "alice", draft, expected).is_ok());
        assert_eq!(list_at(&temp.0, "alice").len(), 1);
    }

    #[test]
    fn imports_real_audio_links_selected_artist_and_keeps_source_private() {
        let temp = Temp::new();
        let data = temp.draft();
        let path = data.audio.clone().unwrap();
        let (title, artist, duration) = probe(&path).unwrap();
        assert_eq!((title, artist), (data.title.clone(), data.artist.clone()));
        assert_eq!(duration, Duration::from_secs(1));
        let item = save_at(&temp.0, "alice", data).unwrap();
        assert!(is_local(&item.id) && !item.ugc && item.lyrics);
        assert_eq!(item.artist_list, vec![("Север".into(), "123".into())]);
        assert_eq!(list_at(&temp.0, "alice"), [item.clone()]);
        let saved = open_at(&temp.0, "alice", &item.id).unwrap();
        let (file, codec, sound) = playback_at(&temp.0, "alice", &item.id).unwrap();
        assert_eq!(saved.audio.as_deref(), Some(file.as_path()));
        assert_eq!(codec, "flac");
        assert_eq!(sound.quality, "lossless");
        assert!(scan(&temp.0, "alice").1.is_empty());
        assert!(playback_at(&temp.0, "bob", &item.id).is_none());
        assert_eq!(saved.lyrics, "[00:00.15]Свет");
        assert_ne!(saved.audio.as_deref(), Some(path.as_path()));
        assert!(!format!("{saved:?}").contains("Север"));
        fs::write(&path, "original changed").unwrap();
        assert_eq!(fs::read(saved.audio.unwrap()).unwrap(), silence());
        assert!(list_at(&temp.0, "bob").is_empty());
        assert!(open_at(&temp.0, "bob", &item.id).is_err());
        assert!(remove_at(&temp.0, "bob", &item.id).is_err());
        remove_at(&temp.0, "alice", &item.id).unwrap();
        assert_eq!(fs::read_to_string(path).unwrap(), "original changed");
        assert!(!manual_lyrics::storage(&temp.0, "alice", &item.id).exists());
        assert!(list_at(&temp.0, "alice").is_empty());
    }

    #[test]
    fn mp3_is_probed_and_copied_without_reencoding_or_including_sidecar_text() {
        let temp = Temp::new();
        let mut data = temp.draft();
        // Twenty silent MPEG-1 Layer III frames, 128 kbit/s, 44.1 kHz.
        let mut frame = vec![0_u8; 417];
        frame[..4].copy_from_slice(&[0xff, 0xfb, 0x90, 0x00]);
        let bytes = frame.repeat(20);
        let path = temp.0.join("original.MP3");
        fs::write(&path, &bytes).unwrap();
        data.audio = Some(path);
        let saved = save_at(&temp.0, "owner", data).unwrap();
        let (tracks, mp3) = scan(&temp.0, "owner");
        assert_eq!(tracks.len(), 1);
        assert_eq!(mp3, HashSet::from([saved.id.clone()]));
        let (audio, codec, sound) = playback_at(&temp.0, "owner", &saved.id).unwrap();
        assert_eq!(codec, "mp3");
        assert_ne!(sound.quality, "lossless");
        assert_eq!(audio.file_name().unwrap(), "Север - Звёзды.mp3");
        assert!(api::personal::open_mp3(&audio).is_ok());
        assert_eq!(fs::read(audio).unwrap(), bytes);
    }

    #[test]
    fn editing_preserves_id_and_audio_and_updates_player_text_both_directions() {
        let temp = Temp::new();
        let old = save_at(&temp.0, "123", temp.draft()).unwrap();
        let words = manual_lyrics::storage(&temp.0, "123", &old.id);
        manual_lyrics::write(&words, "Правка из плеера").unwrap();
        let mut draft = open_at(&temp.0, "123", &old.id).unwrap();
        assert_eq!(draft.lyrics, "Правка из плеера");
        draft.lyrics = "Вторая правка".into();
        draft.artist = "Юг".into();
        draft.artist_id = "987".into();
        draft.title = "Небо".into();
        let new = save_at(&temp.0, "123", draft).unwrap();
        assert_eq!(new.id, old.id);
        assert_eq!(manual_lyrics::read(&words).unwrap(), "Вторая правка");
        assert_eq!(new.artist_list, vec![("Юг".into(), "987".into())]);
        let file = lookup(&temp.0, "123", &new.id).unwrap().file;
        assert_eq!(file.file_name().unwrap(), "Юг - Небо.flac");
        assert_eq!(fs::read(file).unwrap(), silence());
        assert_eq!(list_at(&temp.0, "123").len(), 1);
        let mut draft = open_at(&temp.0, "123", &new.id).unwrap();
        draft.lyrics.clear();
        assert!(!save_at(&temp.0, "123", draft).unwrap().lyrics);
        assert!(!words.exists());
    }

    #[test]
    fn invalid_replacement_cannot_damage_existing_record() {
        let temp = Temp::new();
        let old = save_at(&temp.0, "1", temp.draft()).unwrap();
        let mut bad = open_at(&temp.0, "1", &old.id).unwrap();
        bad.title = "Не сохранять".into();
        bad.lyrics = "Новый текст".into();
        let path = temp.0.join("bad.mp3");
        fs::write(&path, b"not music").unwrap();
        bad.audio = Some(path.clone());
        assert!(save_at(&temp.0, "1", bad.clone()).is_err());
        fs::write(&path, silence()).unwrap();
        assert!(save_at(&temp.0, "1", bad).is_err());
        assert_eq!(list_at(&temp.0, "1"), [old.clone()]);
        assert_eq!(open_at(&temp.0, "1", &old.id).unwrap().lyrics, "[00:00.15]Свет");
    }

    #[test]
    fn no_cross_account_edit_or_path_injection() {
        let temp = Temp::new();
        let mut data = temp.draft();
        data.artist = "..\\..\\A".into();
        data.title = "../B:?\r\nf".into();
        let current = save_at(&temp.0, "1", data).unwrap();
        let record = lookup(&temp.0, "1", &current.id).unwrap();
        assert_eq!(record.file.parent(), Some(record.revision.as_path()));
        let mut data = open_at(&temp.0, "1", &current.id).unwrap();
        assert!(save_at(&temp.0, "2", data.clone()).is_err());
        for invalid in ["", "123", "asis-local-../1", "asis-local-..\\x", "asis-local-A"] {
            data.id = Some(invalid.into());
            assert!(save_at(&temp.0, "1", data.clone()).is_err());
            assert!(remove_at(&temp.0, "1", invalid).is_err());
        }
        assert_eq!(list_at(&temp.0, "1"), [current]);
    }

    #[test]
    fn file_text_import_normalizes_bom_accepts_timed_lines_and_rejects_binary() {
        let temp = Temp::new();
        let path = temp.0.join("test.LRC");
        fs::write(&path, "\u{feff}[00:00.12]Вечер\r\n[00:05]Утро").unwrap();
        let imported = text(&path).unwrap();
        assert_eq!(imported, "[00:00.12]Вечер\n[00:05]Утро");
        assert!(manual_lyrics::parse(&imported).unwrap().synced());
        let utf16: Vec<u8> = "\u{feff}Утро".encode_utf16().flat_map(u16::to_le_bytes).collect();
        fs::write(&path, utf16).unwrap();
        assert_eq!(text(&path).unwrap(), "Утро");
        for bad in [vec![0, 0, 0], vec![0xff, 0xfe, 0x11], vec![b'x'; 98_305]] {
            fs::write(&path, bad).unwrap();
            assert!(text(&path).is_err());
        }
    }

    #[test]
    fn cover_is_scaled_sanitized_and_removable() {
        let temp = Temp::new();
        let path = temp.0.join("poster.png");
        DynamicImage::new_rgb8(2400, 1400).save(&path).unwrap();
        let jpeg = picture(&path).unwrap();
        let im = decode(&jpeg).unwrap();
        assert_eq!((im.width(), im.height()), (1200, 1200));
        let mut data = temp.draft();
        data.cover = Some(jpeg.clone());
        let song = save_at(&temp.0, "1", data).unwrap();
        assert_eq!(song.cover.as_ref(), Some(&song.id));
        let mut data = open_at(&temp.0, "1", &song.id).unwrap();
        assert_eq!(data.cover.take().unwrap(), jpeg);
        assert!(save_at(&temp.0, "1", data).unwrap().cover.is_none());
        fs::write(&path, "not a PNG").unwrap();
        assert!(picture(&path).is_err());
    }
}
