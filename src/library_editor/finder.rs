//! Import a local, untrusted Finder proposal. Never initiate a write from a file picker.
use super::*;
use serde_json::Value;
use std::io::Read;
use std::path::{Path, PathBuf};

const INVALID: &str = "Некорректный пакет ASIS Finder. Создайте пакет заново.";
const STALE: &str = "Издание или версия каталога изменились. Подготовьте новый пакет Finder.";

#[derive(Clone)]
pub(crate) struct Draft {
    song: String,
    release: String,
    album: String,
    credits: Vec<(String, String)>,
    ms: u64,
    hash: String,
    mode: Mode,
}

#[derive(Clone)]
enum Mode {
    Create(PathBuf, Arc<Checked>, Picture),
    Edit(String, u64),
}

fn regular(path: &Path) -> bool {
    path.symlink_metadata()
        .is_ok_and(|m| m.is_file() && !m.is_symlink())
}

fn bytes(path: &Path, max: u64) -> Result<Vec<u8>, String> {
    if !regular(path) {
        return Err(INVALID.into());
    }
    let mut data = Vec::new();
    std::fs::File::open(path)
        .and_then(|file| file.take(max + 1).read_to_end(&mut data))
        .map_err(|_| "Не удалось открыть файлы пакета Finder.")?;
    if data.is_empty() || data.len() as u64 > max {
        return Err(INVALID.into());
    }
    Ok(data)
}

fn valid_text(s: &str, max: usize) -> bool {
    s.trim() == s
        && s.encode_utf16().count() <= max
        && !s
            .chars()
            .any(|c| c.is_control() || matches!(c,'\u{2028}'..='\u{202e}'|'\u{2066}'..='\u{2069}'))
}

fn metadata(v: &Value) -> Result<Vec<(String, String)>, String> {
    let artists = library::read_credits(&v["artists"]).ok_or(INVALID)?;
    let song = v["song"].as_str().ok_or(INVALID)?;
    let release = v["release"].as_str().ok_or(INVALID)?;
    let id = v["external_id"].as_str().ok_or(INVALID)?;
    let album = v["album"].as_str().ok_or(INVALID)?;
    let mut names = std::collections::HashSet::new();
    if v["schema"] != "asis-finder/1"
        || !matches!(v["origin"].as_str(), Some("iTunes" | "MusicBrainz"))
        || !(1..=120).contains(&id.len())
        || !id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'.' | b'-'))
        || song.is_empty()
        || !valid_text(song, 160)
        || !valid_text(release, 180)
        || (album != "0" && !library::number(album, 9))
        || artists
            .iter()
            .any(|(n, i)| !valid_text(n, 80) || (i.is_empty() && !names.insert(n.to_lowercase())))
        || library::credit_title(&artists).encode_utf16().count() + song.encode_utf16().count()
            > 237
    {
        return Err(INVALID.into());
    }
    Ok(artists)
}

pub(super) fn read(path: &Path) -> Result<Draft, String> {
    let dir = path.parent().ok_or(INVALID)?;
    if path.file_name() != Some(std::ffi::OsStr::new("manifest.json"))
        || !dir
            .symlink_metadata()
            .is_ok_and(|m| m.is_dir() && !m.is_symlink())
    {
        return Err("Выберите manifest.json в папке пакета ASIS Finder.".into());
    }
    let v: Value = serde_json::from_slice(&bytes(path, 65536)?).map_err(|_| INVALID)?;
    let credits = metadata(&v)?;
    let ms = v["ms"]
        .as_u64()
        .filter(|x| (1000..43_200_000).contains(x))
        .ok_or(INVALID)?;
    let hash = v["sha256"]
        .as_str()
        .filter(|h| library::digest(h))
        .ok_or(INVALID)?;
    let cover = v["cover_sha256"].as_str().ok_or(INVALID)?;
    let track = v["track"].as_str().ok_or(INVALID)?;
    let version = v["version"].as_u64().ok_or(INVALID)?;
    let mode = match v["mode"].as_str() {
        Some("edit") if version > 0 && library::number(track, 10) && cover.is_empty() => {
            Mode::Edit(track.to_owned(), version)
        }
        Some("create") if track.is_empty() && version == 0 && library::digest(cover) => {
            let audio = dir.join("track.mp3");
            if !regular(&audio) {
                return Err(INVALID.into());
            }
            let file = library_mp3::read(&audio)?;
            if file.hash != hash || file.ms != ms {
                return Err("MP3 или длительность не совпадают с пакетом Finder.".into());
            }
            let jpg = bytes(&dir.join("cover.jpg"), 2_097_152)?;
            if jpg.len() < 128
                || library::checksum(&jpg) != cover
                || ::image::guess_format(&jpg).ok() != Some(::image::ImageFormat::Jpeg)
            {
                return Err("Обложка не совпадает с пакетом Finder.".into());
            }
            let reader = ::image::ImageReader::with_format(
                std::io::Cursor::new(&jpg),
                ::image::ImageFormat::Jpeg,
            );
            let (w, h) = reader.into_dimensions().map_err(|_| INVALID)?;
            if w.max(h) > 1200 || w.min(h) == 0 {
                return Err(INVALID.into());
            }
            // Verify the source bytes first, then strip camera, location and other metadata.
            let picture = Picture::from_jpeg(personal_song::picture_bytes(&jpg)?)?;
            Mode::Create(audio, Arc::new(file), picture)
        }
        _ => return Err(INVALID.into()),
    };
    Ok(Draft {
        song: v["song"].as_str().ok_or(INVALID)?.into(),
        release: v["release"].as_str().ok_or(INVALID)?.into(),
        album: v["album"].as_str().ok_or(INVALID)?.into(),
        credits,
        ms,
        hash: hash.into(),
        mode,
    })
}

impl Draft {
    pub(super) fn edit_version(&self) -> Option<u64> {
        match &self.mode {
            Mode::Edit(_, v) => Some(*v),
            _ => None,
        }
    }

    pub(super) fn editor(self) -> Result<Editor, String> {
        let mut e = Editor::default();
        match self.mode {
            Mode::Create(path, file, picture) => {
                e.creating = true;
                e.file = Some(file);
                e.source = Some(path);
                e.picture = Some(picture);
                // The external release title is a search suggestion, not a local album ID.
                e.new_fields[2] = if self.album == "0" {
                    self.release
                } else {
                    self.album
                };
                e.note =
                    "Проверьте участников. Выберите альбом из поиска или нажмите «Без альбома»."
                        .into();
            }
            Mode::Edit(id, version) => {
                let saved = library::at_version(&id, version)
                    .filter(|s| {
                        s.album == self.album
                            && s.pin.hash == self.hash
                            && s.ms.abs_diff(self.ms) <= 2500
                    })
                    .ok_or(STALE)?;
                let track = Track {
                    id,
                    title: saved.title,
                    artists: saved.artist,
                    artist_list: saved.artists,
                    album: (saved.album != "0").then_some(saved.album),
                    album_title: saved.release,
                    duration: Duration::from_millis(saved.ms),
                    cover: saved.cover,
                    ..Default::default()
                };
                Edition::new(&track).ok_or(STALE)?;
                e.select(track, Duration::ZERO);
                e.revision = version;
                e.begin_links()?;
                if !self.release.is_empty() && self.album != "0" {
                    e.new_fields[2] = self.release
                }
                e.note = "Проверьте участников и название. Аудиофайл останется прежним.".into();
            }
        }
        e.credits = self.credits;
        e.new_fields[0] = self.song;
        Ok(e)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn proposal() -> Value {
        json!({"schema":"asis-finder/1","origin":"MusicBrainz","external_id":"123-a",
               "release":"Название","song":"Песня","album":"0","artists":[{"name":"Соло","id":""}]})
    }

    #[test]
    fn credits_preserve_order_and_reject_ambiguous_names_or_ids() {
        let mut v = proposal();
        assert_eq!(metadata(&v).unwrap(), vec![("Соло".into(), String::new())]);
        v["artists"] = json!([{"name":"Первый","id":"123"},{"name":"Второй","id":"9"}]);
        let mut empty = v.clone();
        empty["artists"] = json!([]);
        assert!(metadata(&empty).is_err());
        assert_eq!(metadata(&v).unwrap()[1], ("Второй".into(), "9".into()));
        v["artists"][1]["id"] = json!("123");
        assert!(metadata(&v).is_err());
        v["artists"] = json!([{"name":"Гость","id":""},{"name":"ГОСТЬ","id":""}]);
        assert!(metadata(&v).is_err());
    }

    #[test]
    fn reject_invalid_catalog_fields_and_external_paths() {
        for (key, bad) in [
            ("schema", "asis-finder/0"),
            ("album", "01"),
            ("origin", "http"),
            ("external_id", "../track.mp3"),
            ("song", "\u{202e}Имя"),
            ("release", "альбом\nтекст"),
        ] {
            let mut v = proposal();
            v[key] = json!(bad);
            assert!(metadata(&v).is_err(), "{key}");
        }
        let mut v = proposal();
        v["song"] = json!("🎵".repeat(81));
        assert!(metadata(&v).is_err());
    }

    #[test]
    fn stale_edit_cannot_prepare_publication() {
        let draft = Draft {
            mode: Mode::Edit("1".into(), u64::MAX),
            hash: "a".repeat(64),
            ms: 60000,
            credits: metadata(&proposal()).unwrap(),
            song: "Песня".into(),
            release: String::new(),
            album: "0".into(),
        };
        assert!(draft.editor().is_err());
    }

    #[test]
    #[ignore = "requires the synthetic package exported by the companion"]
    fn finder_roundtrip_without_publish() {
        let folder = PathBuf::from(std::env::var_os("ASIS_FINDER_FIXTURE").unwrap());
        let draft = read(&folder.join("manifest.json")).unwrap();
        assert_eq!(draft.edit_version(), None);
        let mut editor = draft.editor().unwrap();
        assert!(
            editor.creating
                && !editor.rights
                && editor.confirm.is_none()
                && editor.selected.is_none()
        );
        assert_eq!(editor.credits.len(), 2);
        assert!(editor.picture.is_some() && editor.new_album.is_none());
        let file = editor.file.clone().unwrap();
        editor.new_fields[2].clear();
        editor.prepare(&file).unwrap();
        assert_eq!(editor.selected.as_ref().unwrap().artist_list[1].1, "222");
        assert!(!editor.can_publish());
    }
}
