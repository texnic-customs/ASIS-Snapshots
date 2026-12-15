//! Optional private SQ library. Only GitHub's fixed API origin receives the user's token.
//! Downloads are limited to one selected asset; Windows removes the temporary file on close.
use crate::{ui, Message};
use iced::widget::{button, column, row, text, text_input};
use iced::{Alignment, Element, Length, Task};
use sha2::{Digest, Sha256};
use std::fs::File;
use std::io::{Read, Seek, Write};
use std::os::windows::fs::OpenOptionsExt;
use std::sync::{Arc, Mutex, atomic::{AtomicBool, AtomicU64, Ordering}};
use std::time::Duration;
use ureq::http::{header, HeaderValue, Uri};
use windows_sys::Win32::Storage::FileSystem::{FILE_ATTRIBUTE_TEMPORARY, FILE_FLAG_DELETE_ON_CLOSE};

const RELEASE: &str = "https://api.github.com/repos/texnic-customs/ASIS-SQ/releases";
const CATALOG_MAX: u64 = 512 * 1024;
const FILE_MAX: u64 = 192 * 1024 * 1024;
const CONNECT: &str = "Не удалось связаться с GitHub. Проверьте подключение и повторите.";
const ACCESS: &str = "Нет доступа. Нужен персональный токен для ASIS-SQ с правом Contents Read.";
const BAD_CATALOG: &str = "В выпуске нет подходящих файлов с контрольными суммами.";
const BAD_FILE: &str = "Проверка размера, SHA-256 или формата не пройдена. Запись не запущена.";
const FILE_ERROR: &str = "Не удалось создать или прочитать временный файл.";
const CANCELLED: &str = "Загрузка отменена";
type Result<T> = std::result::Result<T, &'static str>;

#[derive(Clone)]
pub struct Asset {
    id: u64,
    slot: u8,
    label: String,
    size: u64,
    hash: [u8;32],
    wav: bool,
}

fn parse_asset(v: &serde_json::Value) -> Option<Asset> {
    let name = v["name"].as_str()?;
    let (n, ext) = name.split_once('.')?;
    let slot = n.parse::<u8>().ok()?;
    if n.len() != 2 || !n.bytes().all(|b| b.is_ascii_digit()) ||
       !matches!((slot, ext), (1..=12, "wav") | (13..=15, "flac")) { return None; }
    let id = v["id"].as_u64().filter(|id| *id != 0)?;
    let size = v["size"].as_u64().filter(|n| (44..=FILE_MAX).contains(n))?;
    let hex = v["digest"].as_str()?.strip_prefix("sha256:")?;
    if hex.len() != 64 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) { return None; }
    let mut hash = [0;32];
    for (i,d) in hash.iter_mut().enumerate() {
        *d = u8::from_str_radix(&hex[2*i..2*i+2],16).ok()?;
    }
    let label: String = v["label"].as_str().map(str::trim).filter(|s| !s.is_empty()).unwrap_or(name)
        .chars().filter(|c| !c.is_control()).take(120).collect();
    Some(Asset { id, slot, label, size, hash, wav: ext == "wav" })
}

fn catalog(bytes: &[u8]) -> Result<Vec<Asset>> {
    let v: serde_json::Value = serde_json::from_slice(bytes).map_err(|_| BAD_CATALOG)?;
    let mut files: Vec<_> = v["assets"].as_array().ok_or(BAD_CATALOG)?.iter().filter_map(parse_asset).collect();
    files.sort_by_key(|a| a.slot);
    if files.is_empty() || files.len() > 15 || files.windows(2).any(|w| w[0].slot == w[1].slot)
        || files.iter().enumerate().any(|(i,f)| files[..i].iter().any(|g| g.id == f.id)) {
        return Err(BAD_CATALOG);
    }
    Ok(files)
}

fn valid_token(value: &str) -> bool {
    value.strip_prefix("github_pat_").is_some_and(|s| (20..=245).contains(&s.len()) &&
        s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_'))
}

fn client() -> ureq::Agent {
    ureq::Agent::config_builder()
        .https_only(true).max_redirects(0).max_redirects_will_error(false)
        .timeout_global(Some(Duration::from_secs(120)))
        .timeout_connect(Some(Duration::from_secs(12)))
        .timeout_per_read(Some(Duration::from_secs(15)))
        .user_agent("ASIS-Windows").http_status_as_error(false)
        .build().into()
}

// Parse exactly the URI passed to the HTTP stack. No userinfo, ports, suffix matches or HTTP.
fn delivery(location: &str) -> Result<Uri> {
    let url = location.parse::<Uri>().map_err(|_| CONNECT)?;
    if url.scheme_str() != Some("https") || !matches!(url.authority().map(|a| a.as_str()),
        Some("release-assets.githubusercontent.com" | "objects.githubusercontent.com")) {
        return Err(CONNECT);
    }
    Ok(url)
}

fn request(credential: &str, file: Option<&Asset>, job: &Job) -> Result<ureq::http::Response<ureq::Body>> {
    if !valid_token(credential) { return Err(ACCESS); }
    job.check()?;
    let url = file.map_or_else(|| format!("{RELEASE}/tags/sq-v1"), |f| format!("{RELEASE}/assets/{}", f.id));
    let accept = if file.is_some() { "application/octet-stream" } else { "application/vnd.github+json" };
    let agent = client();
    let mut auth = HeaderValue::from_str(&format!("Bearer {credential}")).map_err(|_| ACCESS)?;
    auth.set_sensitive(true);
    let mut response = agent.get(url).header(header::AUTHORIZATION, auth)
        .header(header::ACCEPT, accept).header(header::ACCEPT_ENCODING, "identity")
        .call().map_err(|_| CONNECT)?;
    job.check()?;
    if file.is_some() && response.status().is_redirection() {
        let target = delivery(response.headers().get(header::LOCATION).and_then(|v| v.to_str().ok()).ok_or(CONNECT)?)?;
        // A fresh client and request, deliberately without any Authorization or Referer.
        response = client().get(target).header(header::ACCEPT, accept)
            .header(header::ACCEPT_ENCODING, "identity").call().map_err(|_| CONNECT)?;
    }
    job.check()?;
    match response.status().as_u16() {
        200 => Ok(response),
        401 | 403 | 404 => Err(ACCESS),
        _ => Err(CONNECT),
    }
}

fn temp_file() -> Result<File> {
    use ring::rand::{SecureRandom, SystemRandom};
    let mut nonce = [0u8;16];
    SystemRandom::new().fill(&mut nonce).map_err(|_|FILE_ERROR)?;
    let path = std::env::temp_dir().join(format!("asis-{:032x}.tmp", u128::from_le_bytes(nonce)));
    std::fs::OpenOptions::new().create_new(true).write(true).read(true)
        .share_mode(0).custom_flags(FILE_ATTRIBUTE_TEMPORARY | FILE_FLAG_DELETE_ON_CLOSE)
        .open(path).map_err(|_| FILE_ERROR)
}

fn copy_checked(mut reader: impl Read, file: &Asset, job: &Job) -> Result<File> {
    job.check()?;
    let mut out = temp_file()?;
    let mut hash = Sha256::new();
    let mut size = 0u64;
    let mut block = [0u8;64*1024];
    loop {
        job.check()?;
        let n = reader.read(&mut block).map_err(|_| CONNECT)?;
        if n == 0 { break; }
        size += n as u64;
        if size > file.size { return Err(BAD_FILE); }
        out.write_all(&block[..n]).map_err(|_| FILE_ERROR)?;
        hash.update(&block[..n]);
        job.received.store(size, Ordering::Relaxed);
    }
    job.check()?;
    let actual: [u8;32] = hash.finalize().into();
    if size != file.size || actual != file.hash { return Err(BAD_FILE); }
    out.rewind().map_err(|_| FILE_ERROR)?;
    let verify = out.try_clone().map_err(|_| FILE_ERROR)?;
    if file.wav {
        let mut pcm = crate::sq::Pcm::from_file(verify).map_err(|_| BAD_FILE)?;
        pcm.next().ok_or(BAD_FILE)?;
    } else {
        let stream = crate::hires::inspect(verify, false, false).map_err(|_| BAD_FILE)?;
        if !stream.is_some_and(|v| v.codec == "flac") { return Err(BAD_FILE); }
    }
    out.rewind().map_err(|_| FILE_ERROR)?;
    job.check()?;
    Ok(out)
}

fn fetch(token: String, asset: Option<Asset>, job: &Job) -> Result<Reply> {
    let mut response = request(&token, asset.as_ref(), job)?;
    drop(token);
    let len = response.headers().get(header::CONTENT_LENGTH).and_then(|v| v.to_str().ok()?.parse::<u64>().ok());
    if let Some(file) = asset {
        if len.is_some_and(|n| n != file.size) { return Err(BAD_FILE); }
        let audio = copy_checked(response.body_mut().as_reader(), &file, job)?;
        return Ok(Reply::Audio(file, Arc::new(Mutex::new(Some(audio)))));
    }
    if len.is_some_and(|n| n > CATALOG_MAX) { return Err(BAD_CATALOG); }
    let mut bytes = vec![];
    response.body_mut().as_reader().take(CATALOG_MAX+1).read_to_end(&mut bytes).map_err(|_|CONNECT)?;
    job.check()?;
    if bytes.len() as u64 > CATALOG_MAX { return Err(BAD_CATALOG); }
    Ok(Reply::List(catalog(&bytes)?))
}

pub struct Job {
    cancelled: AtomicBool,
    received: AtomicU64,
    file: Option<Asset>,
    play_id: u64,
}
impl Job {
    fn new(file: Option<Asset>, play_id: u64) -> Self {
        Self { cancelled: AtomicBool::new(false), received: AtomicU64::new(0), file, play_id }
    }
    fn check(&self) -> Result<()> {
        if self.cancelled.load(Ordering::Acquire) { Err(CANCELLED) } else { Ok(()) }
    }
}

#[derive(Clone)]
pub enum Reply {
    List(Vec<Asset>),
    Audio(Asset, Arc<Mutex<Option<File>>>),
}
#[derive(Clone)]
pub enum Action {
    Open,
    Token(String),
    Index,
    Download(u64),
    Cancel,
    Close,
    Ready(Arc<Job>, Result<Reply>),
}

#[derive(Default)]
pub struct Online {
    open: bool,
    token: String,
    items: Vec<Asset>,
    job: Option<Arc<Job>>,
    note: &'static str,
    playing: Option<u64>,
}

fn msg(action: Action) -> Message { Message::Studio(crate::studio::Action::Online(action)) }

impl Drop for Online {
    fn drop(&mut self) { self.cancel(); }
}

impl Online {
    pub fn busy(&self) -> bool { self.job.is_some() }
    pub fn cancel(&mut self) {
        if let Some(job) = self.job.take() {
            job.cancelled.store(true, Ordering::Release);
            self.note = CANCELLED;
        }
    }
    pub fn stop(&mut self) {
        self.cancel();
        self.playing = None;
    }
    pub fn clear(&mut self) {
        self.stop();
        self.items.clear();
        self.token = String::new();
        self.open = false;
        self.note = "";
    }
    fn start(&mut self, file: Option<Asset>, play_id: u64) -> Task<Message> {
        if !valid_token(&self.token) { self.note = ACCESS; return Task::none(); }
        if self.busy() { return Task::none(); }
        self.note = "";
        let token = self.token.clone();
        let job = Arc::new(Job::new(file.clone(), play_id));
        self.job = Some(job.clone());
        let mark = job.clone();
        Task::perform(crate::background(move || fetch(token, file, &job)),
            move |result| msg(Action::Ready(mark.clone(), result)))
    }
    fn accept(&self, job: &Arc<Job>) -> bool {
        self.job.as_ref().is_some_and(|j| Arc::ptr_eq(j, job)) && job.check().is_ok()
    }
    pub fn view(&self, playing: bool) -> Element<'_, Message> {
        let pill = |label, on, action| button(text(label).size(14)).padding([9,14]).style(ui::chip(on)).on_press(msg(action));
        if !self.open {
            return pill("Эталоны онлайн", false, Action::Open).into();
        }
        let mut panel = column![
            row![
                text("Эталоны онлайн").font(ui::font_medium()).size(19).color(ui::c().text).width(Length::Fill),
                pill("Отключить", false, Action::Close),
            ].align_y(Alignment::Center),
        ].spacing(10);
        if self.items.is_empty() && !self.busy() {
            panel = panel.push(text("Укажите токен GitHub fine-grained с правом Contents Read только для texnic-customs/ASIS-SQ. Токен действует в ASIS до отключения или блокировки.").size(14).color(ui::c().muted))
                .push(row![
                    text_input("Токен GitHub", &self.token).secure(true).style(ui::input)
                        .on_input(|s| msg(Action::Token(s))).on_submit(msg(Action::Index)).padding(11).width(Length::Fill),
                    pill("Открыть список", true, Action::Index),
                ].align_y(Alignment::Center).spacing(10));
        } else if !self.items.is_empty() {
            panel = panel.push(text("Загружается только выбранная запись. После остановки временный файл удаляется.").size(13).color(ui::c().muted));
        }
        if !self.note.is_empty() {
            panel = panel.push(text(self.note).size(14).color(ui::c().accent));
        }
        if let Some(job) = &self.job {
            let status = match &job.file {
                None => "Открываем список…".to_string(),
                Some(a) => format!("{} · {}%", a.label, job.received.load(Ordering::Relaxed) * 100 / a.size),
            };
            panel = panel.push(row![
                text(status).width(Length::Fill).size(15).color(ui::c().text),
                pill("Отменить", false, Action::Cancel),
            ].spacing(9).align_y(Alignment::Center));
        } else {
            for file in &self.items {
                let active = playing && self.playing == Some(file.id);
                let label = format!("{} · {} · {:.1} МБ", file.label, if file.wav {"WAV"} else {"FLAC"}, file.size as f64 / 1048576.);
                let action = if active { Message::Studio(crate::studio::Action::Stop) } else { msg(Action::Download(file.id)) };
                panel = panel.push(button(text(label).size(15)).padding([10,14])
                    .width(Length::Fill).style(ui::chip(active)).on_press(action));
            }
        }
        panel.into()
    }
}

impl crate::App {
    // All online actions arrive through the role check in studio_action.
    pub fn online_action(&mut self, action: Action) -> Task<Message> {
        if !self.studio.unlocked() { return Task::none(); }
        let cloud = &mut self.studio.online;
        if !cloud.open && !matches!(&action, Action::Open) { return Task::none(); }
        match action {
            Action::Open => cloud.open = true,
            Action::Token(s) if cloud.items.is_empty() && !cloud.busy() => {
                let token = s.trim();
                cloud.token = if token.len() <= 256 { token.to_owned() } else { String::new() };
                cloud.note = "";
            }
            Action::Index if cloud.items.is_empty() => return cloud.start(None, self.play_id),
            Action::Download(id) => {
                if let Some(file) = cloud.items.iter().find(|f| f.id == id).cloned() {
                    if self.starting { return self.notify_quick("Дождитесь запуска трека".into()); }
                    if let Some(player) = &self.player { player.end_reference(); }
                    cloud.playing = None;
                    self.studio.playing = None;
                    return cloud.start(Some(file), self.play_id);
                }
            }
            Action::Close => {
                if cloud.playing.is_some() {
                    if let Some(player) = &self.player { player.end_reference(); }
                }
                cloud.clear();
            }
            Action::Cancel => cloud.cancel(),
            Action::Ready(job, result) if cloud.accept(&job) => {
                cloud.job = None;
                match result {
                    Err(e) => cloud.note = e,
                    Ok(Reply::List(items)) => cloud.items = items,
                    Ok(Reply::Audio(asset, handle)) => {
                        if self.play_id != job.play_id || self.starting {
                            cloud.note = "Трек изменился. Выберите эталон повторно.";
                            return Task::none();
                        }
                        let Some(file) = handle.lock().ok().and_then(|mut lock| lock.take()) else {
                            return Task::none();
                        };
                        if self.active && self.is_playing() { let _ = self.handle(Message::Toggle); }
                        if let Some(player) = &self.player {
                            if let Err(e) = player.play_reference_file(file, asset.wav, if self.muted {0.} else {self.volume}) {
                                return self.notify(e);
                            }
                            self.studio.online.playing = Some(asset.id);
                        }
                    }
                }
            }
            _ => {}
        }
        Task::none()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn item(name: &str, data: &[u8]) -> serde_json::Value {
        let hash: String = Sha256::digest(data).iter().map(|b| format!("{b:02x}")).collect();
        json!({"name":name,"id":5,"label":"Эталон","size":data.len(),"digest":format!("sha256:{hash}")})
    }

    #[test]
    fn restricts_names_ids_and_lengths() {
        let bytes = vec![0u8; 100];
        for bad in ["13.wav","00.wav","99.flac","01.WAV","4.wav","09.mp3","../02.wav","13.flac.exe"] {
            assert!(parse_asset(&item(bad, &bytes)).is_none());
        }
        let good = item("02.wav", &bytes);
        let mut bad = good.clone();
        bad["digest"] = json!("sha256:ABC");
        assert!(parse_asset(&bad).is_none());
        bad = good.clone();
        bad["size"]=json!(FILE_MAX+1);
        assert!(parse_asset(&bad).is_none());
        let mut flac = item("15.flac",&bytes);
        flac["id"] = json!(17);
        let release=json!({"assets":[flac,bad,good]});
        let items = catalog(release.to_string().as_bytes()).unwrap();
        assert_eq!(items.len(),2);
        assert_eq!(items[0].slot,2);
        assert!(items[0].wav && !items[1].wav);
    }

    #[test]
    fn fixed_origins_and_no_automatic_redirects() {
        let config = client();
        assert!(config.config().https_only());
        assert_eq!(config.config().max_redirects(), 0);
        for bad in ["http://objects.githubusercontent.com/x","https://objects.githubusercontent.com@invalid.example/x",
            "https://objects.githubusercontent.com.example/x","https://objects.githubusercontent.com:443/x",
            "//objects.githubusercontent.com/x","https://api.github.com/path","https://invalid.example/path"] {
            assert!(delivery(bad).is_err());
        }
        assert!(delivery("https://objects.githubusercontent.com/x").is_ok());
        assert!(delivery("https://release-assets.githubusercontent.com/a?b=c").is_ok());
        for token in ["abc","github_pat_","github_pat_input\ntext"] { assert!(!valid_token(token)); }
        let fake = format!("github_pat_{}", "z".repeat(75));
        assert!(valid_token(&fake));
        assert!(!format!("{:?}", msg(Action::Token(fake.clone()))).contains(&fake));
    }

    #[test]
    fn cancellation_and_disconnect_drop_authority() {
        let job=Arc::new(Job::new(None, 1));
        let mut online=Online::default();
        online.open=true;
        online.token="fixture".into();
        online.job=Some(job.clone());
        assert!(online.accept(&job));
        online.clear();
        assert!(online.token.is_empty() && !online.open && !online.accept(&job) && job.check().is_err());
        assert!(copy_checked(&[0u8;100][..], &parse_asset(&item("02.wav",&[0;100])).unwrap(), &job).is_err());
    }

    #[test]
    fn invalid_bytes_never_reach_playback() {
        let data = [1u8;128];
        let job = Job::new(None, 2);
        let file = parse_asset(&item("01.wav",&data)).unwrap();
        for n in [8,128,140] {
            assert!(copy_checked(&vec![2u8;n][..],&file,&job).is_err());
        }
        assert!(copy_checked(&data[..],&file,&job).is_err());
        let fake_flac = parse_asset(&item("13.flac",&data)).unwrap();
        assert!(copy_checked(&data[..],&fake_flac,&job).is_err());
    }

    #[test]
    fn verified_private_files_reopen_from_same_handle() {
        let Some(root)=std::env::var_os("ASIS_TEST_AUDIO") else { return; };
        for ext in ["wav","flac"] {
            let path=std::fs::read_dir(&root).unwrap().flatten().map(|e|e.path())
                .filter(|p|p.extension().is_some_and(|x|x.eq_ignore_ascii_case(ext)))
                .min_by_key(|p|std::fs::metadata(p).unwrap().len()).unwrap();
            let bytes=std::fs::read(path).unwrap();
            let name=if ext=="wav" {"01.wav"} else {"13.flac"};
            let file=parse_asset(&item(name,&bytes)).unwrap();
            let job=Job::new(Some(file.clone()), 1);
            let audio=copy_checked(&bytes[..],&file,&job).unwrap();
            assert_eq!(job.received.load(Ordering::Relaxed), bytes.len() as u64);
            if file.wav {
                assert!(crate::sq::Pcm::from_file(audio).unwrap().next().is_some());
            } else {
                assert!(rodio::Decoder::try_from(audio).unwrap().next().is_some());
            }
        }
    }
}
