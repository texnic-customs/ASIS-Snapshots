//! Portable ASIS builds are fetched only from the public ASIS releases feed.
use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::time::Duration;

use serde_json::{json, Value};
use sha2::{Digest, Sha256};

const LATEST: &str = "https://api.github.com/repos/texnic-customs/ASIS/releases?per_page=100";
/// Файлы берутся только из релизов самого ASIS.
const DOWNLOADS: &str = "https://github.com/texnic-customs/ASIS/releases/download/";
pub const RELEASES_PAGE: &str = "https://github.com/texnic-customs/ASIS/releases";
const SETUP_SUFFIX: &str = "-Windows-x64.exe";
const USER_AGENT: &str = "ASIS-Windows";
const CHANGES: &str = include_str!("../CHANGES.md");
pub const VERSION: &str = env!("CARGO_PKG_VERSION");

#[derive(Clone, Debug, PartialEq)]
pub struct Release {
    pub version: String,
    pub notes: String,
    pub url: String,
    pub size: u64,
    /// SHA-256 файла из релиза (GitHub считает его сам), если он есть.
    pub sha256: Option<String>,
}

/// "v0.2.10" → [0, 2, 10]; всё после первой не-цифры в части отбрасывается.
fn parse_version(v: &str) -> Vec<u64> {
    v.trim().trim_start_matches(['v', 'V']).split('.').map(|p| p.chars().take_while(char::is_ascii_digit).collect::<String>().parse().unwrap_or(0)).collect()
}

pub fn newer(latest: &str, current: &str) -> bool {
    let (mut a, mut b) = (parse_version(latest), parse_version(current));
    let n = a.len().max(b.len());
    a.resize(n, 0);
    b.resize(n, 0);
    a > b
}

pub fn installed() -> bool { false }

fn agent() -> ureq::Agent {
    ureq::Agent::config_builder().timeout_connect(Some(Duration::from_secs(20))).build().into()
}

/// Последний релиз, если он новее запущенного ASIS.
pub fn check() -> Result<Option<Release>, String> {
    let mut response = agent()
        .get(LATEST)
        .header("User-Agent", USER_AGENT)
        .header("Accept", "application/vnd.github+json")
        .call()
        .map_err(|e| match e {
            ureq::Error::StatusCode(404) => "Релизов пока нет".to_string(),
            e => format!("Не удалось проверить обновления: {e}"),
        })?;
    let text = response.body_mut().read_to_string().map_err(|e| format!("Не удалось проверить обновления: {e}"))?;
    let release: Value = serde_json::from_str(&text).map_err(|e| format!("Не удалось проверить обновления: {e}"))?;
    windows_release(&release, VERSION)
}

fn windows_release(feed: &Value, current: &str) -> Result<Option<Release>, String> {
    let list = feed.as_array().ok_or("Неверный список выпусков ASIS")?;
    let mut latest = None;
    for item in list {
        if let Some(release) = parse_release(item, current)? {
            if latest.as_ref().is_none_or(|old: &Release| newer(&release.version, &old.version)) {
                latest = Some(release);
            }
        }
    }
    Ok(latest)
}

fn parse_release(release: &Value, current: &str) -> Result<Option<Release>, String> {
    if release["draft"].as_bool() == Some(true) || release["prerelease"].as_bool() == Some(true) {
        return Ok(None);
    }
    let version = release["tag_name"].as_str().and_then(|s| s.strip_prefix('v')).unwrap_or_default();
    if version.split('.').count() != 3 || !version.split('.').all(|s| !s.is_empty() && s.len() <= 6 && s.bytes().all(|b| b.is_ascii_digit())) || !newer(version, current) {
        return Ok(None);
    }
    let name = format!("ASIS-{version}{SETUP_SUFFIX}");
    let Some(asset) = release["assets"].as_array().into_iter().flatten().find(|asset| asset["name"] == name) else {
        return Ok(None); // Some releases are Android-only.
    };
    let url = format!("{DOWNLOADS}v{version}/{name}");
    if asset["browser_download_url"] != url || asset["state"] != "uploaded" {
        return Err("Не удалось проверить адрес обновления ASIS".into());
    }
    let size = asset["size"].as_u64().unwrap_or_default();
    let digest = asset["digest"].as_str().and_then(|s| s.strip_prefix("sha256:")).unwrap_or_default();
    if !(1_000_000..=250_000_000).contains(&size) || digest.len() != 64 || !digest.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("Отсутствует размер или контрольная сумма ASIS".into());
    }
    let version = version.to_owned();
    Ok(Some(Release {
        version,
        notes: release["body"].as_str().unwrap_or_default().trim().to_string(),
        url,
        size: asset["size"].as_u64().unwrap_or(0),
        sha256: asset["digest"].as_str().and_then(|digest| digest.strip_prefix("sha256:")).map(str::to_lowercase),
    }))
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// Скачивает установщик; `progress(скачано, всего)`.
fn fetch(release: &Release, dest: &Path, progress: &impl Fn(u64, u64)) -> Result<(), String> {
    let mut response = agent().get(&release.url).header("User-Agent", USER_AGENT).call().map_err(|e| format!("Не удалось скачать обновление: {e}"))?;
    let total = release.size;
    let part = dest.with_extension(format!("{}.part", std::process::id()));
    if part.exists() || dest.exists() { return Err("Файл обновления уже существует. Проверьте папку ASIS.".into()); }
    let result = (|| {
        let mut out = File::options().create_new(true).write(true).open(&part).map_err(|e| e.to_string())?;
        let mut body = response.body_mut().with_config().limit(total + 1).reader();
        let mut buffer = vec![0u8; 256 * 1024];
        let mut loaded = 0u64;
        let mut hash = Sha256::new();
        progress(0, total);
        loop {
            let n = body.read(&mut buffer).map_err(|e| format!("Загрузка прервалась: {e}"))?;
            if n == 0 {
                break;
            }
            out.write_all(&buffer[..n]).map_err(|e| e.to_string())?;
            hash.update(&buffer[..n]);
            loaded += n as u64;
            progress(loaded, total);
        }
        out.flush().map_err(|e| e.to_string())?;
        if total > 0 && loaded != total {
            return Err("Обновление скачалось не полностью".to_string());
        }
        if release.sha256.as_ref() != Some(&hex(&hash.finalize())) {
            return Err("Скачанный файл не совпал с релизом".to_string());
        }
        Ok(())
    })();
    if let Err(e) = result {
        let _ = fs::remove_file(&part);
        return Err(e);
    }
    fs::rename(&part, dest).map_err(|e| e.to_string())
}

/// Save a separate verified EXE. The running file is never overwritten.
pub fn install(release: &Release, progress: impl Fn(u64, u64)) -> Result<(), String> {
    let dir = std::env::current_exe().map_err(|e| e.to_string())?;
    let dest = dir.with_file_name(format!("ASIS-{}{SETUP_SUFFIX}", release.version));
    if dest.exists() {
        let data = fs::read(&dest).map_err(|e| e.to_string())?;
        if data.len() as u64 != release.size || release.sha256.as_ref() != Some(&hex(&Sha256::digest(&data))) {
            return Err("Файл с этим именем уже есть и отличается от выпуска".into());
        }
    } else {
        fetch(release, &dest, &progress)?;
    }
    std::process::Command::new(&dest).arg(format!("--asis-restart={}", std::process::id()))
        .spawn().map_err(|e| format!("Не удалось открыть новый ASIS: {e}"))?;
    Ok(())
}

pub fn cleanup() {}

/// Что хранится между запусками.
#[derive(Clone, Debug, PartialEq)]
pub struct State {
    pub auto: bool,
    /// Последняя версия, о которой пользователь уже знает: для «Что нового».
    pub seen: Option<String>,
    /// Версия, которую попросили не предлагать.
    pub skipped: Option<String>,
}

fn state_path() -> PathBuf {
    crate::api::data_dir().join("update.json")
}

pub fn load() -> State {
    let value: Value = fs::read(state_path()).ok().and_then(|bytes| serde_json::from_slice(&bytes).ok()).unwrap_or(Value::Null);
    State {
        auto: value["auto"].as_bool().unwrap_or(true),
        seen: value["seen"].as_str().map(str::to_string),
        skipped: value["skipped"].as_str().map(str::to_string),
    }
}

pub fn save(state: &State) {
    let value = json!({ "auto": state.auto, "seen": state.seen, "skipped": state.skipped });
    let _ = fs::create_dir_all(crate::api::data_dir());
    let _ = fs::write(state_path(), value.to_string());
}

/// Изменения версий из `CHANGES.md`, новые сверху: (версия, пункты).
fn changes() -> Vec<(String, Vec<String>)> {
    let mut versions: Vec<(String, Vec<String>)> = Vec::new();
    for line in CHANGES.lines() {
        let line = line.trim_end();
        if let Some(version) = line.strip_prefix("## ") {
            versions.push((version.trim().trim_start_matches(['v', 'V']).to_string(), Vec::new()));
        } else if let (Some(item), Some((_, items))) = (line.trim_start().strip_prefix("- "), versions.last_mut()) {
            items.push(item.trim().to_string());
        }
    }
    versions
}

/// Что нового с версии `since` до запущенной; пусто — показывать нечего.
pub fn news_since(since: &str) -> Vec<(String, Vec<String>)> {
    news_between(since, VERSION)
}

fn news_between(since: &str, current: &str) -> Vec<(String, Vec<String>)> {
    changes().into_iter().filter(|(version, items)| !items.is_empty() && newer(version, since) && !newer(version, current)).collect()
}

/// История выпусков ASIS для Windows, начиная с первого порта.
pub fn news_current() -> Vec<(String, Vec<String>)> {
    news_between("1.1.4", VERSION)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compares_versions() {
        assert!(newer("0.2.0", "0.1.0"));
        assert!(newer("v0.1.10", "0.1.9"));
        assert!(newer("1.0", "0.9.9"));
        assert!(!newer("0.1.0", "0.1.0"));
        assert!(!newer("0.1", "0.1.0"));
        assert!(!newer("0.0.9", "0.1.0"));
    }

    #[test]
    fn reads_release() {
        let release = json!({
            "tag_name": "v0.2.0",
            "body": "Новое",
            "assets": [
                { "name": "notes.txt", "browser_download_url": "https://github.com/texnic-customs/ASIS/releases/download/v0.2.0/notes.txt", "size": 1 },
                { "name": "ASIS-0.2.0-Windows-x64.exe", "browser_download_url": "https://github.com/texnic-customs/ASIS/releases/download/v0.2.0/ASIS-0.2.0-Windows-x64.exe", "size": 2000000, "state":"uploaded","digest": "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" }
            ]
        });
        let feed = json!([{"tag_name":"v3.0.0","assets":[{"name":"ASIS-3.0.0.apk"}]}, release]);
        assert_eq!(windows_release(&feed, "0.1.0").unwrap().unwrap().version, "0.2.0");
        assert!(windows_release(&feed,"0.2.0").unwrap().is_none());
        let found = parse_release(&release, "0.1.0").unwrap().unwrap();
        assert_eq!(found.version, "0.2.0");
        assert_eq!(found.size, 2000000);
        assert_eq!(found.sha256.as_deref(), Some("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"));
        assert_eq!(parse_release(&release, "0.2.0").unwrap(), None);
    }

    #[test]
    fn windows_120_is_a_verified_upgrade_from_119_with_its_own_notes() {
        let name = "ASIS-1.1.20-Windows-x64.exe";
        let url = format!("{DOWNLOADS}v1.1.20/{name}");
        let digest = "f1".repeat(32);
        let mut release = json!({
            "tag_name": "v1.1.20", "draft": false, "prerelease": false,
            "assets": [
                {"name":"ASIS-1.1.20.apk"},
                {"name":"ASIS-1.1.20-Watch.apk"},
                {"name":name, "browser_download_url":url, "size":30_000_000,
                 "state":"uploaded","digest":format!("sha256:{digest}")}
            ]
        });
        let win = parse_release(&release, "1.1.19").unwrap().unwrap();
        assert_eq!(win.version, "1.1.20");
        assert_eq!(win.url, url);
        assert_eq!(win.sha256, Some(digest));
        assert!(parse_release(&release, "1.1.20").unwrap().is_none());
        let news = news_between("1.1.19","1.1.20");
        assert_eq!(news.len(), 1);
        assert_eq!(news[0].0, "1.1.20");
        assert!(news[0].1.iter().any(|t| t.contains("DJ")));
        assert!(news[0].1.iter().any(|t| t.contains("MogText")));
        release["draft"] = json!(true);
        assert!(parse_release(&release, "1.1.19").unwrap().is_none());
        release["draft"] = json!(false);
        release["assets"][2]["digest"] = Value::Null;
        assert!(parse_release(&release, "1.1.19").is_err());
    }

    #[test]
    fn refuses_foreign_links() {
        let release = json!({ "tag_name": "v9.0.0", "assets": [{ "name": "ASIS-9.0.0-Windows-x64.exe", "browser_download_url": "https://example.com/x-Windows-x64.exe", "size": 1 }] });
        assert!(parse_release(&release, "0.1.0").is_err());
    }

    #[test]
    fn changes_are_listed() {
        let releases = news_current();
        assert_eq!(releases.first().unwrap().0, VERSION);
        assert!(releases.windows(2).all(|pair| newer(&pair[0].0, &pair[1].0)));
        assert!(releases.iter().any(|(version,_)| version=="1.1.5"));
        assert!(releases.iter().all(|(_,items)|items.iter().all(|item| !item.trim().is_empty())));
        assert!(changes().iter().any(|(version, items)| version == VERSION && !items.is_empty()), "в CHANGES.md нет пунктов для {VERSION}");
    }

    #[test]
    fn news_between_versions() {
        let all = changes();
        if let Some((oldest, _)) = all.last() {
            assert!(news_between(oldest, oldest).is_empty());
        }
        assert!(!news_between("0.0.0", VERSION).is_empty());
    }
}
