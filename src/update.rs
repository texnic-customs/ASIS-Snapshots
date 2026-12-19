//! Portable ASIS builds are fetched only from the public ASIS releases feed.
use std::collections::BTreeMap;
use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::Duration;

use serde_json::{json, Value};
use sha2::{Digest, Sha256};

const LATEST: &str = "https://api.github.com/repos/texnic-customs/ASIS/releases?per_page=100";
/// Файлы берутся только из релизов самого ASIS.
const DOWNLOADS: &str = "https://github.com/texnic-customs/ASIS/releases/download/";
pub const RELEASES_PAGE: &str = "https://github.com/texnic-customs/ASIS/releases";
#[cfg(target_os="linux")]
pub use linux_update::linux_suffix;
#[cfg(target_os="linux")]
#[path="linux/update.rs"]
mod linux_update;
#[cfg(target_os="linux")]
pub use linux_update::install;
const SETUP_SUFFIX: &str = "-Windows-x64.exe";
const USER_AGENT: &str = if cfg!(windows) { "ASIS-Windows" } else { "ASIS-Linux" };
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
    // Reuse the normal check, including checks that don't find a newer Windows build.
    let counts = count_downloads(&release);
    if let Ok(mut slot) = DOWNLOAD_COUNTS.lock() {
        *slot = counts;
    }
    #[cfg(windows)]
    { windows_release(&release, VERSION) }
    #[cfg(target_os="linux")]
    { desktop_release(&release,VERSION,linux_suffix()) }
}

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub(crate) struct DownloadTotal {
    pub known: Option<u64>,
    pub partial: bool,
}

impl DownloadTotal {
    fn add(&mut self, count: Option<u64>) -> Option<()> {
        if let Some(n) = count {
            self.known = Some(self.known.unwrap_or_default().checked_add(n)?);
        } else {
            self.partial = true;
        }
        Some(())
    }
}

#[derive(Clone, Copy, Debug, Default)]
pub(crate) struct PlatformDownloads {
    pub total: DownloadTotal,
    pub latest: Option<([u32; 3], Option<u64>)>,
}

#[derive(Clone, Copy, Debug, Default)]
pub(crate) struct DownloadCounts {
    pub releases: usize,
    pub platforms: [PlatformDownloads; 4],
    pub linux_files: [DownloadTotal; 8],
    pub linux_latest_partial: bool,
    pub total: DownloadTotal,
}

pub(crate) const LINUX_PACKAGES: [&str; 8] = [
    "x64.AppImage","arm64.AppImage","x64.deb","arm64.deb",
    "x64.rpm","arm64.rpm","x64.tar.gz","arm64.tar.gz",
];

static DOWNLOAD_COUNTS: Mutex<Option<DownloadCounts>> = Mutex::new(None);

pub(crate) fn download_counts() -> Option<DownloadCounts> {
    // Copy the small summary before building any UI. No network or disk access.
    *DOWNLOAD_COUNTS.lock().ok()?
}

fn stable_version(tag: &str) -> Option<(&str, [u32; 3])> {
    let version = tag.strip_prefix('v')?;
    let mut parts = version.split('.');
    let mut key = [0; 3];
    for n in &mut key {
        let part = parts.next()?;
        if part.len() > 6 || !part.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        *n = part.parse().ok()?;
    }
    parts.next().is_none().then_some((version, key))
}

fn count_downloads(feed: &Value) -> Option<DownloadCounts> {
    // No slot means no file for this platform. A slot with Null means an unknown count.
    let mut releases = BTreeMap::<[u32; 3], [Option<&Value>; 11]>::new();
    for item in feed.as_array()? {
        if item["draft"] == true || item["prerelease"] == true { continue; }
        let Some((version, key)) = item["tag_name"].as_str().and_then(stable_version) else { continue };
        let counts = releases.entry(key).or_default();
        let names = [
            format!("ASIS-{version}.apk"),
            format!("ASIS-{version}{SETUP_SUFFIX}"),
            format!("ASIS-Watch-{version}.apk"),
        ];
        let linux_names=LINUX_PACKAGES.map(|file|format!("ASIS-{version}-Linux-{file}"));
        for asset in item["assets"].as_array().into_iter().flatten() {
            if asset["state"] != "uploaded" { continue; }
            let Some(i) = names.iter().chain(&linux_names).position(|name| asset["name"] == name.as_str()) else { continue };
            if counts[i].and_then(Value::as_u64).is_none() {
                counts[i] = Some(&asset["download_count"]);
            }
        }
    }
    let mut summary = DownloadCounts::default();
    for (version, counts) in releases.into_iter().rev().take(20) {
        summary.releases += 1;
        let mut linux=DownloadTotal::default();
        for (sum, slot) in summary.linux_files.iter_mut().zip(&counts[3..]) {
            let Some(count) = slot else { continue; };
            sum.add(count.as_u64())?;
            linux.add(count.as_u64())?;
        }
        if linux.known.is_some() || linux.partial {
            let platform=&mut summary.platforms[3];
            if platform.latest.is_none() { summary.linux_latest_partial = linux.partial; }
            platform.latest.get_or_insert((version,linux.known));
            platform.total.add(linux.known)?;
            summary.total.add(linux.known)?;
            platform.total.partial |= linux.partial;
            summary.total.partial |= linux.partial;
        }
        for (platform, slot) in summary.platforms[..3].iter_mut().zip(counts) {
            let Some(value) = slot else { continue };
            let count = value.as_u64();
            platform.latest.get_or_insert((version, count));
            platform.total.add(count)?;
            summary.total.add(count)?;
        }
    }
    summary.total.known.map(|_| summary)
}

#[cfg(any(test,windows))]
fn windows_release(feed:&Value,current:&str)->Result<Option<Release>,String>{ desktop_release(feed,current,SETUP_SUFFIX) }
fn desktop_release(feed: &Value, current: &str, suffix:&str) -> Result<Option<Release>, String> {
    let list = feed.as_array().ok_or("Неверный список выпусков ASIS")?;
    if !list.iter().any(|r|r["draft"]!=true && r["prerelease"]!=true && r["assets"].as_array().is_some_and(|a| a.iter().any(|x|x["name"].as_str().is_some_and(|n|n.ends_with(suffix))))) {
        return Err("В списке выпусков нет сборки для вашей системы. Повторите проверку позже.".into());
    }
    let mut latest = None;
    for item in list {
        if let Some(release) = parse_for(item, current, suffix)? {
            if latest.as_ref().is_none_or(|old: &Release| newer(&release.version, &old.version)) {
                latest = Some(release);
            }
        }
    }
    Ok(latest)
}

#[cfg(test)]
fn parse_release(release: &Value, current: &str) -> Result<Option<Release>, String> { parse_for(release,current,SETUP_SUFFIX) }
fn parse_for(release:&Value,current:&str,suffix:&str)->Result<Option<Release>,String>{
    if release["draft"].as_bool() == Some(true) || release["prerelease"].as_bool() == Some(true) {
        return Ok(None);
    }
    let version = release["tag_name"].as_str().and_then(|s| s.strip_prefix('v')).unwrap_or_default();
    if version.split('.').count() != 3 || !version.split('.').all(|s| !s.is_empty() && s.len() <= 6 && s.bytes().all(|b| b.is_ascii_digit())) || !newer(version, current) {
        return Ok(None);
    }
    let name = format!("ASIS-{version}{suffix}");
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
#[cfg(windows)]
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

#[cfg(target_os="linux")]
pub fn stable_enabled()->bool {false}
#[cfg(target_os="linux")]
pub fn stable_copy()->std::io::Result<PathBuf>{std::env::current_exe()}
#[cfg(windows)]
fn stable_dir()->PathBuf {crate::api::data_dir().join("pinned")}
#[cfg(windows)]
pub fn stable_enabled()->bool {stable_dir().join("version").is_file()}
#[cfg(windows)]
pub fn stable_copy()->std::io::Result<PathBuf>{
    let dir=stable_dir();
    fs::create_dir_all(&dir)?;
    let dest=dir.join("ASIS.exe");
    let source=std::env::current_exe()?;
    if source==dest{return Ok(dest)}
    if dest.exists(){
        let version=fs::read_to_string(dir.join("version"))?;
        if !newer(VERSION,version.trim()){return Ok(dest)}
    }
    let tmp=dir.join(format!("ASIS-{}.tmp",std::process::id()));
    let mut out=fs::OpenOptions::new().create_new(true).write(true).open(&tmp)?;
    let result=(||{
        let mut file=File::open(source)?;
        std::io::copy(&mut file,&mut out)?;
        out.sync_all()?;drop(out);
        fs::rename(&tmp,&dest)?;
        fs::write(dir.join("version"),VERSION)?;
        Ok(dest)
    })();
    if result.is_err(){let _=fs::remove_file(tmp);}
    result
}

/// Что хранится между запусками.
#[derive(Clone, Debug, PartialEq)]
pub struct State {
    pub auto: bool,
    /// Последняя версия, о которой пользователь уже знает: для «Что нового».
    pub seen: Option<String>,
    /// Версия, которую попросили не предлагать.
    pub skipped: Option<String>,
}

#[cfg(any(windows, test))]
impl State {
    /// Only a release returned by the platform-specific feed validator may be offered.
    pub fn caption_release<'a>(&self, found: Option<&'a Release>, dismissed: Option<&str>) -> Option<&'a Release> {
        found.filter(|r| self.auto && self.skipped.as_deref() != Some(r.version.as_str())
            && dismissed != Some(r.version.as_str()))
    }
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

    fn build(name: &str, count: Value) -> Value {
        json!({"name":name, "state":"uploaded", "download_count":count})
    }

    #[test]
    fn download_counts_keep_platform_versions_independent() {
        let stats = count_downloads(&json!([
            {"tag_name":"v2.0.9", "assets":[
                build("ASIS-2.0.9.apk",json!(5)),
                build("ASIS-2.0.9-Windows-x64.exe",json!(11))]},
            {"tag_name":"v2.0.10", "assets":[build("ASIS-2.0.10.apk",json!(0))]},
            {"tag_name":"v2.0.0", "assets":[build("ASIS-Watch-2.0.0.apk",json!(3))]}
        ])).unwrap();
        let [android, windows, watch,_linux] = stats.platforms;
        assert_eq!(android.latest, Some(([2, 0, 10], Some(0))));
        assert_eq!(android.total.known, Some(5));
        assert_eq!(windows.latest, Some(([2, 0, 9], Some(11))));
        assert_eq!(watch.latest, Some(([2, 0, 0], Some(3))));
        assert_eq!(stats.total, DownloadTotal { known: Some(19), partial: false });
    }

    #[test]
    fn download_counts_deduplicate_files_and_releases_and_reject_unrelated_assets() {
        let stats = count_downloads(&json!([
            {"tag_name":"v2.0.1", "assets":[
                build("ASIS-2.0.1.apk",Value::Null),
                build("ASIS-2.0.1.apk",json!(5)),
                build("ASIS-2.0.1.apk",json!(6)),
                build("ASIS-2.0.1-Windows-x64.zip",json!(50)),
                build("ASIS-2.0.1-SHA256.txt",json!(50)),
                build("ASIS-2.0.0-Windows-x64.exe",json!(50)),
                build("ASIS-2.0.1-Watch.apk",json!(50)),
                {"name":"ASIS-Watch-2.0.1.apk","state":"starter","download_count":90}]},
            {"tag_name":"v2.0.1","assets":[build("ASIS-2.0.1.apk",json!(5))]}
        ])).unwrap();
        assert_eq!(stats.releases, 1);
        assert_eq!(stats.total, DownloadTotal { known: Some(5), partial: false });
        assert!(stats.platforms[1].latest.is_none() && stats.platforms[2].latest.is_none());
    }

    #[test]
    fn unknown_counts_are_not_zero_or_an_older_version() {
        let absent = json!({"tag_name":"v2.0.1","assets":[
            {"name":"ASIS-2.0.1.apk", "state":"uploaded"},
            build("ASIS-Watch-2.0.1.apk",json!(-1)),
            build("ASIS-2.0.1-Windows-x64.exe",json!("4"))]});
        assert!(count_downloads(&json!([absent])).is_none());
        assert!(count_downloads(&json!([])).is_none());
        let zero = json!({"tag_name":"v2.0.0","assets":[build("ASIS-2.0.0.apk",json!(0))]});
        assert_eq!(count_downloads(&json!([zero])).unwrap().total, DownloadTotal { known: Some(0), partial: false });
        let stats = count_downloads(&json!([absent,zero])).unwrap();
        assert_eq!(stats.platforms[0].latest, Some(([2, 0, 1], None)));
        assert_eq!(stats.platforms[0].total, DownloadTotal { known: Some(0), partial: true });
        assert_eq!(stats.platforms[1].total.known, None);
        assert_eq!(stats.total, DownloadTotal { known: Some(0), partial: true });
    }

    #[test]
    fn download_counts_use_twenty_newest_unique_stable_versions() {
        let mut items = vec![
            json!({"tag_name":"v5.0.0","draft":true,"assets":[build("ASIS-5.0.0.apk",json!(100))]}),
            json!({"tag_name":"v4.0.0","prerelease":true,"assets":[build("ASIS-4.0.0.apk",json!(100))]}),
            json!({"tag_name":"v3.0.0-beta","assets":[build("ASIS-3.0.0-beta.apk",json!(100))]}),
            json!({"tag_name":"2.2.2","assets":[build("ASIS-2.2.2.apk",json!(100))]}),
        ];
        for n in 1..=21 {
            items.push(json!({"tag_name":format!("v2.0.{n}"),
                "assets":[build(&format!("ASIS-2.0.{n}.apk"),json!(n))]}));
        }
        let stats = count_downloads(&Value::Array(items)).unwrap();
        assert_eq!(stats.releases, 20);
        assert_eq!(stats.total.known, Some(230));
        assert_eq!(stats.platforms[0].latest, Some(([2, 0, 21], Some(21))));
    }

    #[test]
    fn separated_linux_assets_share_a_single_platform_counter(){
        let stats=count_downloads(&json!([{"tag_name":"v2.2.0","assets":[
            build("ASIS-2.2.0-Linux-x64.deb",json!(6)), build("ASIS-2.2.0-Linux-x64.deb",json!(6)),
            build("ASIS-2.2.0-Linux-arm64.rpm",json!(9)),build("ASIS-2.2.0-Linux.json",json!(90)),
            build("ASIS-2.2.0-Linux-x64.AppImage",json!(4)),build("ASIS-2.2.0-Linux-riscv64.deb",json!(200))]}])).unwrap();
        assert_eq!(stats.platforms[3].total.known,Some(19));
        assert_eq!(stats.total.known,Some(19));
        assert_eq!(stats.linux_files[0].known,Some(4));
        assert_eq!(stats.linux_files[2].known,Some(6));
        assert_eq!(stats.linux_files[5].known,Some(9));
        assert_eq!(stats.linux_files.iter().filter_map(|s|s.known).sum::<u64>(),19);
    }

    #[test]
    fn missing_linux_counter_is_partial_and_does_not_hide_other_architecture(){
        let stats=count_downloads(&json!([{"tag_name":"v2.2.0","assets":[
            build("ASIS-2.2.0-Linux-arm64.deb",json!(null)),build("ASIS-2.2.0-Linux-x64.deb",json!(3))]}])).unwrap();
        assert!(stats.linux_files[3].partial && stats.linux_latest_partial && stats.total.partial);
        assert_eq!(stats.total.known,Some(3));
    }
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
    fn caption_only_offers_compatible_updates_and_dismissal_is_per_launch() {
        let feed = json!([
            {"tag_name":"v3.0.0","assets":[{"name":"ASIS-3.0.0.apk"}]},
            {"tag_name":"v2.4.0","prerelease":true,"assets":[]},
            {"tag_name":"v2.3.1","assets":[{
                "name":"ASIS-2.3.1-Windows-x64.exe","state":"uploaded","size":3000000,
                "browser_download_url":format!("{DOWNLOADS}v2.3.1/ASIS-2.3.1-Windows-x64.exe"),
                "digest":format!("sha256:{}", "a".repeat(64))
            }]}
        ]);
        let mut settings = State { auto:true, seen:None, skipped:None };
        let found = windows_release(&feed,"2.3.0").unwrap();
        let same = windows_release(&feed,"2.3.1").unwrap();
        assert!(settings.caption_release(same.as_ref(),None).is_none());
        assert_eq!(settings.caption_release(found.as_ref(),None).unwrap().version,"2.3.1");
        assert!(settings.caption_release(found.as_ref(),Some("2.3.1")).is_none());
        assert!(settings.caption_release(found.as_ref(),Some("2.3.0")).is_some());
        assert!(settings.caption_release(found.as_ref(),None).is_some());
        settings.skipped = Some("2.3.1".into());
        assert!(settings.caption_release(found.as_ref(),None).is_none());
        settings.skipped = None;
        settings.auto = false;
        assert!(settings.caption_release(found.as_ref(),None).is_none());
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
