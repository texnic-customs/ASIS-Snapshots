//! Library credentials never enter an iced message, file picker or browser.
use super::*;
use crate::library_mp3::Checked;
use serde_json::Value;
use std::{
    io::Read,
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        Arc,
    },
};

#[derive(Clone)]
pub struct Edition {
    pub id: String,
    pub album: String,
    pub title: String,
    pub artist: String,
    pub song: String,
    pub artist_id:String,
    pub artists:String,
    pub disc:String,
    pub position:String,
    pub create:bool,
    pub release: String,
    pub cover: Option<String>,
    pub duration: u64,
}
fn number(s: &str, max: usize) -> bool {
    (1..=max).contains(&s.len()) && !s.starts_with('0') && s.bytes().all(|b| b.is_ascii_digit())
}
fn label(s: &str, limit: usize) -> String {
    let mut remaining = limit;
    s.trim()
        .chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .take_while(|c| {
            if c.len_utf16() > remaining {
                return false;
            }
            remaining -= c.len_utf16();
            true
        })
        .collect()
}
impl Edition {
    pub fn links(&mut self,rows:&[(String,String)],disc:&str,position:&str,edit:bool)->Result<(),String>{
        let rows=crate::library::credits(rows).ok_or("Укажите до 8 исполнителей без повторов. Неизвестные ID можно пропустить. Имя до 80 символов, все имена вместе до 180.")?;
        let ordinal=|s:&str,digits:usize|if s.trim().is_empty(){Some(if edit{"0".to_owned()}else{String::new()})}
            else if self.album!="0" && number(s.trim(),digits){Some(s.trim().to_owned())}else{None};
        self.disc=ordinal(disc,2).ok_or("Укажите диск от 1 до 99 или оставьте поле пустым.")?;
        self.position=ordinal(position,3).ok_or("Укажите номер трека от 1 до 999 или оставьте поле пустым.")?;
        let artist=crate::library::credit_title(&rows);
        let title=format!("{artist} · {}",self.song);
        if self.song.trim().is_empty() || title.encode_utf16().count()>240 {
            return Err("Проверьте название. Суммарная длина названия и исполнителей до 237 символов.".into())
        }
        self.artist=artist;
        self.artist_id=rows[0].1.clone();
        self.artists=crate::library::credit_json(&rows).to_string();
        self.title=title;
        Ok(())
    }
    fn matches_links(&self,item:&crate::library::Item)->bool{
        self.id==item.pin.id && self.album==item.album && self.song==item.title &&
        self.release==item.release && self.artist==item.artist &&
        self.artists==crate::library::credit_json(&item.artists).to_string() &&
        self.disc.parse::<usize>().is_ok_and(|v|item.disc==v) &&
        self.position.parse::<usize>().is_ok_and(|v|item.position==v)
    }
    pub fn new(t: &api::Track) -> Option<Self> {
        let album = t.album.as_deref().unwrap_or("0");
        if t.ugc
            || t.remember
            || t.smart_preview
            || !number(&t.id, 10)
            || (t.album.is_some() && !number(album, 9))
            || !(1000..43_200_000).contains(&t.duration.as_millis())
        {
            return None;
        }
        let title = format!("{} · {}", t.artists.trim(), t.title.trim())
            .chars()
            .map(|c| if c.is_control() { ' ' } else { c })
            .take(120)
            .collect();
        Some(Self {
            id: t.id.clone(),
            album: album.into(),
            duration: t.duration.as_millis() as u64,
            title,
            song: label(&t.title, 160),
            artist_id:t.artist_list.first().map(|a|a.1.clone()).filter(|id|number(id,10)).unwrap_or_default(),
            artists:String::new(),disc:String::new(),
            position:String::new(),create:false,
            artist: label(&t.artists, 180),
            release: if album == "0" {
                String::new()
            } else {
                label(&t.album_title, 180)
            },
            cover: t
                .cover
                .as_deref()
                .and_then(|s| crate::library::album_cover(album, s)),
        })
    }
}

pub enum Command {
    History,
    Revoke,
    Edit,
    Upload(Arc<Checked>),
}
pub struct Job {
    pub edition: Edition,
    pub version: u64,
    pub stamp: u64,
    pub command: Command,
    pub picture: Option<Arc<[u8]>>,
    pub progress: Arc<AtomicUsize>,
    pub cancelled: Arc<AtomicBool>,
}
#[derive(Clone)]
pub enum Reply {
    History(u64, Vec<String>),
    Published(u64, bool, bool),
    Edited(u64,bool),
    Revoked(u64, bool),
}
fn failure(code: u16) -> String {
    match code {
        401 | 403 => "Права администратора не подтверждены. Проверьте вход в ASIS.",
        409 => "Каталог изменился. Обновите историю и проверьте издание.",
        413 => "Максимум 48 МБ для MP3 и 2 МБ для обложки.",
        415 | 422 => "Проверьте обложку, формат, длительность и отметку.",
        429 => "Слишком много запросов. Попробуйте позже.",
        _ => "Сервер не подтвердил действие. Сначала обновите историю.",
    }
    .into()
}
fn auth(session: &str) -> Option<HeaderValue> {
    if session.len() != 64
        || !session
            .bytes()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
    {
        return None;
    }
    let key = Zeroizing::new(format!("Bearer {session}"));
    let mut h = HeaderValue::from_str(&key).ok()?;
    h.set_sensitive(true);
    Some(h)
}
struct Session(HeaderValue);
const NETWORK: &str = "Нет ответа сервера. Перед повтором обновите историю.";
fn json(response: Result<ureq::http::Response<ureq::Body>, ureq::Error>) -> Result<Value, String> {
    let mut response = response.map_err(|_| NETWORK)?;
    if response.status().as_u16() != 200 {
        return Err(failure(response.status().as_u16()));
    }
    let body = Zeroizing::new(
        response
            .body_mut()
            .with_config()
            .limit(150_000)
            .read_to_vec()
            .map_err(|_| NETWORK)?,
    );
    serde_json::from_slice(&body).map_err(|_| NETWORK.into())
}
impl Session {
    fn open(uid: &str, grant: &str) -> Result<Self, String> {
        let ticket = request(uid, grant)
            .ok_or("Сервер не подтвердил вход администратора. Проверьте сеть и доступ.")?;
        Self::redeem(ticket)
    }
    fn redeem(ticket: Ticket) -> Result<Self, String> {
        let body = Zeroizing::new(format!(r#"{{"ticket":"{}"}}"#, ticket.0.as_str()));
        let mut data = json(
            client()
                .post(format!("{ORIGIN}/api/redeem"))
                .header(header::ORIGIN, ORIGIN)
                .header(header::CONTENT_TYPE, "application/json")
                .send(body.as_str()),
        )?;
        let Value::String(raw) = data["session"].take() else {
            return Err(failure(403));
        };
        let secret = Zeroizing::new(raw);
        auth(&secret).map(Self).ok_or_else(|| failure(403))
    }
}
impl Drop for Session {
    fn drop(&mut self) {
        let _ = client()
            .post(format!("{ORIGIN}/api/end"))
            .header(header::ORIGIN, ORIGIN)
            .header(header::AUTHORIZATION, self.0.clone())
            .header(header::CONTENT_TYPE, "application/json")
            .send("{}");
    }
}

struct Sending<'a> {
    data: std::io::Chain<&'a [u8], &'a [u8]>,
    offset: usize,
    job: &'a Job,
}
impl Read for Sending<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.job.cancelled.load(Ordering::Acquire) {
            return Err(io::ErrorKind::ConnectionAborted.into());
        }
        let n = self.data.read(buf)?;
        self.offset += n;
        self.job.progress.store(self.offset, Ordering::Relaxed);
        Ok(n)
    }
}
fn library_size(bytes: u64) -> String {
    match bytes {
        0..=1023 => format!("{bytes} Б"),
        1024..=1_048_575 => format!("{:.1} КиБ",bytes as f64/1024.),
        _ => format!("{:.1} МиБ",bytes as f64/1_048_576.),
    }
}
fn history(v: Value, id: &str) -> Result<Reply, String> {
    let entries = v["history"].as_array().ok_or(NETWORK)?;
    let ver = entries
        .first()
        .and_then(|row| row["version"].as_u64())
        .filter(|n| *n > 0)
        .ok_or(NETWORK)?;
    let mut lines = Vec::new();
    if let Some(stats)=v["stats"].as_object(){
        let n=|key:&str|stats.get(key).and_then(|v|v.as_u64()).unwrap_or_default();
        lines.push(format!("Записей {} · текстов {} · с метками {}",n("tracks"),n("texts"),n("timed")));
        let count = |key:&str|stats.get(key).and_then(|v|v.as_u64());
        if let (Some(size),Some(shards))=(count("indexBytes"),count("shards")) {
            lines.push(format!("Индекс {} · дополнительных частей {shards}",library_size(size)));
        }
        if let (Some(versions),Some(mirrored))=(count("versions"),count("mirrored")) {
            let size=count("textBytes").map(|v|format!(" · тексты {}",library_size(v))).unwrap_or_default();
            lines.push(format!("Одобрено редакций {versions} · с копией на GitHub {mirrored}{size}"));
        }
        if let Some(parts)=stats.get("parts").and_then(|p|p.as_array()){
            for p in parts {
                let (Some(part),Some(used),Some(free))=(p["part"].as_u64(),p["count"].as_u64(),p["free"].as_u64()) else {continue;};
                let size=p["bytes"].as_u64().map(|v|format!(" · {}",library_size(v))).unwrap_or_default();
                lines.push(format!("audio-{part} · {used} из 1000 · свободно {free}{size}"));
                if let Some(pairs)=p["pairs"].as_u64().filter(|v|*v<=free/2) {
                    let single=if free > pairs*2 {format!(" · отдельных мест {}",free-pairs*2)} else {String::new()};
                    lines.push(format!("Резерв пар «трек + обложка» {pairs}{single}"));
                }
                if let (Some(audio),Some(covers))=(p["audio"].as_u64(),p["covers"].as_u64()) {
                    lines.push(format!("Звук {} · обложки {}",library_size(audio),library_size(covers)));
                }
                if let Some(older)=p["older"].as_u64() {
                    lines.push(format!("Вложений вне текущей версии {older}"));
                }
            }
        }
    }
    for h in entries
        .iter()
        .filter(|h| h["track"].as_str() == Some(id))
        .take(8)
    {
        let ts = api::timestamp(h["at"].as_u64().unwrap_or(0).saturating_mul(1000));
        let date = ts.get(..16).unwrap_or("").replace('T', " ");
        let action = if h["action"] == "publish" {
            "публикация"
        } else {
            "отзыв"
        };
        lines.push(format!(
            "#{} · {} · {} UTC · {action}",
            h["version"],
            h["actor"].as_str().unwrap_or("ASIS"),
            date
        ));
    }
    Ok(Reply::History(ver, lines))
}
pub fn run(uid: &str, grant: &str, job: Job) -> Result<Reply, String> {
    if job.cancelled.load(Ordering::Acquire) {
        return Err("Операция отменена".into());
    }
    let session = Session::open(uid, grant)?;
    if read_admin(uid, grant).is_none() {
        return Err(failure(403));
    }
    execute(&session, job)
}
/// Lyrics are posted separately so retrying the text never uploads the MP3 twice.
pub fn checked_text(raw: &str) -> Result<String, String> {
    let normalized = crate::manual_lyrics::normalize(raw)?;
    let words = normalized.trim();
    if !(3..=48_000).contains(&words.encode_utf16().count())
        || words.lines().count() > 800 || words.lines().any(|s| s.encode_utf16().count() > 600)
    {
        return Err("Для публикации нужно от 3 до 48 000 знаков, до 800 строк по 600 знаков.".into());
    }
    crate::manual_lyrics::validate_times(words)?;
    crate::manual_lyrics::parse(words)?;
    Ok(words.to_owned())
}

fn lyrics_request(edition: &Edition, raw: &str) -> Result<String, String> {
    let words = checked_text(raw)?;
    let lang = if words.chars().any(|c| matches!(c, 'А'..='я'|'ё'|'Ё')) { "ru" } else { "en" };
    let body = serde_json::json!({
        "track":edition.id, "album":edition.album, "duration":edition.duration,
        "text":words, "lang":lang, "rights":true
    }).to_string();
    if body.len() > 160_000 { return Err("Текст не помещается в одну публикацию".into()); }
    Ok(body)
}

#[derive(Clone)]
pub struct Revision {
    pub version: u64,
    pub text: String,
}

fn public_version(edition:&Edition) -> Result<Revision,String> {
    Ok(crate::lyrics::public_read(edition).map_err(|_|UNVERIFIED)?
        .unwrap_or(Revision {version:0,text:String::new()}))
}

fn revision(body:&Value) -> Option<Revision> {
    let version = body["version"].as_u64().filter(|v| *v > 0)?;
    let text = checked_text(body["text"].as_str()?).ok()?;
    Some(Revision {version,text})
}

pub fn issue_marks(uid:&str,grant:&str,action:&str,ids:&[u32],updated:Option<&str>) -> Result<std::collections::BTreeMap<u32,(u64,bool)>,String> {
    let mut payload=match (action,ids) {
        ("list",[])=>serde_json::json!({"action":"list"}),
        ("done"|"undo",[n]) if *n>0=>serde_json::json!({"action":action,"number":n}),
        ("clear",ids) if !ids.is_empty() && ids.iter().all(|n|*n>0)=>serde_json::json!({"action":"clear","numbers":ids}),
        _=>return Err("Проверьте номера заявок".into()),
    };
    if action=="done" {
        if let Some(stamp)=updated.filter(|s|s.len()==20) {payload["updated"]=serde_json::json!(stamp);}
    }
    let session=Session::open(uid,grant).map_err(|_|"Не удалось подтвердить сеанс. Проверьте сеть и вход администратора.")?;
    if read_admin(uid,grant).is_none(){ return Err(failure(403)); }
    let response=client().post(format!("{ORIGIN}/api/issue-status"))
        .header(header::ORIGIN,ORIGIN).header(header::AUTHORIZATION,session.0.clone())
        .header(header::CONTENT_TYPE,"application/json").send(payload.to_string().as_str())
        .map_err(|_| "Нет ответа от сервера обращений.")?;
    let code=response.status().as_u16();
    match code {
        200 => (),
        401 | 403 | 429 => return Err(failure(code)),
        404 | 409 => return Err("Обращение закрыто или изменилось. Обновите список.".into()),
        502..=504 => return Err("GitHub временно недоступен. Повторите позже.".into()),
        _ => return Err(format!("Сервер обращений вернул ошибку {code}. Повторите позже.")),
    }
    let body=json(Ok(response)).map_err(|_|"Некорректный ответ сервера обращений.")?;
    body["items"].as_array().ok_or("Не получен список отметок.")?.iter().map(|item|{
        let n=item["number"].as_u64().and_then(|v|u32::try_from(v).ok()).filter(|n|*n>0).ok_or(NETWORK)?;
        let at=item["doneAt"].as_u64().filter(|v|*v>0).ok_or(NETWORK)?;
        Ok((n,(at,item["dueNow"].as_bool().unwrap_or(false))))
    }).collect()
}

pub fn lyrics_history(uid:&str,grant:&str,edition:&Edition) -> Result<Vec<Revision>,String> {
    let session = Session::open(uid,grant)?;
    if read_admin(uid,grant).is_none() { return Err(failure(403)); }
    let body = serde_json::json!({"track":edition.id,"album":edition.album,"duration":edition.duration}).to_string();
    let mut response = client().post(format!("{ORIGIN}/api/library-lyrics-history"))
        .header(header::ORIGIN,ORIGIN).header(header::AUTHORIZATION,session.0.clone())
        .header(header::CONTENT_TYPE,"application/json").send(body.as_str()).map_err(|_| NETWORK)?;
    if response.status().as_u16()!=200 { return Err(failure(response.status().as_u16())); }
    let bytes = response.body_mut().with_config().limit(2*1024*1024).read_to_vec().map_err(|_| NETWORK)?;
    let data:Value = serde_json::from_slice(&bytes).map_err(|_| NETWORK)?;
    let mut records:Vec<_> = data["items"].as_array().ok_or(NETWORK)?.iter().take(10).filter_map(revision).collect();
    records.sort_by_key(|r| std::cmp::Reverse(r.version));
    Ok(records)
}

const UNVERIFIED:&str = "Не удалось проверить сохранение. Черновик остался на устройстве.";
const CONFLICT:&str = "Текст изменился на другом устройстве. Сохраните свою копию и сравните редакции в истории.";
static SAVING: std::sync::Mutex<()> = std::sync::Mutex::new(());

fn pending_path(uid:&str,edition:&Edition) -> PathBuf {
    let key = format!("{}|{}|{}",edition.id,edition.album,edition.duration);
    crate::manual_lyrics::storage(&api::data_dir(),uid,&key).with_extension("pending")
}
fn pending(path:&std::path::Path) -> Option<Value> {
    let mut buf=Vec::new();
    fs::File::open(path).ok()?.take(160_001).read_to_end(&mut buf).ok()?;
    (buf.len()<=160_000).then(|| serde_json::from_slice(&buf).ok()).flatten()
}

#[derive(Clone)]
pub struct Status {
    pub base: u64,
    pub draft: Option<String>,
    pub current: Revision,
    pub note: String,
}

pub fn reconcile(uid:&str,edition:&Edition) -> Result<Status,String> {
    let file=pending_path(uid,edition);
    let stored=pending(&file);
    let draft=stored.as_ref().and_then(|v| v["text"].as_str()).map(str::to_owned);
    let before=stored.as_ref().and_then(|v| v["baseVersion"].as_u64());
    let current=match public_version(edition) {
        Ok(v)=>v,
        Err(_) if draft.is_some()=>return Ok(Status {base:before.unwrap_or_default(),draft,current:Revision{version:0,text:String::new()},note:UNVERIFIED.to_owned()}),
        Err(e)=>return Err(e),
    };
    let confirmed = draft.as_deref()==Some(&current.text) && current.version>0 &&
        before.is_none_or(|v| current.version>=v);
    if confirmed {
        if let Ok(_guard)=SAVING.try_lock() {
            if pending(&file)==stored { let _=crate::manual_lyrics::remove(&file); }
        }
    }
    let base=if confirmed { current.version } else { before.unwrap_or(current.version) };
    let note=if confirmed { format!("Сохранено для всех · №{}",current.version) }
        else if draft.is_some() && base!=current.version { CONFLICT.into() }
        else if draft.is_some() {"Черновик не опубликован. Можно повторить.".into()}
        else if current.version==0 {"Общей версии пока нет".into()}
        else {format!("ASIS · Редакция №{}",current.version)};
    Ok(Status {base, draft:draft.filter(|_| !confirmed), current, note})
}

fn operation(uid:&str,version:u64,words:&str) -> String {
    use sha2::{Digest,Sha256};
    Sha256::digest(format!("{uid}|{version}|{words}").as_bytes()).iter().map(|b|format!("{b:02x}")).collect()
}

pub fn publish_revision(uid:&str,grant:&str,edition:&Edition,raw:&str,cancelled:&AtomicBool,
                        base:Option<u64>) -> Result<u64,String> {
    let _guard=SAVING.try_lock().map_err(|_| "Уже сохраняем текст. Дождитесь результата.")?;
    if cancelled.load(Ordering::Acquire) { return Err("Отменено".into()); }
    if read_admin(uid,grant).is_none() { return Err(failure(403)); }
    let request=lyrics_request(edition,raw)?;
    let mut body:Value=serde_json::from_str(&request).map_err(|_| NETWORK)?;
    let path=pending_path(uid,edition);
    let old=pending(&path);
    let same=old.as_ref().filter(|v| v["text"]==body["text"]);
    // A deliberate selection in the history takes priority over an old retry.
    let known=base.or_else(||same.and_then(|v| v["baseVersion"].as_u64()));
    let save=|text:&str| crate::manual_lyrics::write(&path,text).map_err(|_| "Не удалось сохранить черновик");
    if same.is_none() {
        body["baseVersion"]=known.into();
        save(&body.to_string())?;
    }
    let initial=public_version(edition)?;
    let expected=known.unwrap_or(initial.version);
    if initial.version>0 && initial.version >=expected && initial.text.trim()==raw.trim() {
        let _=crate::manual_lyrics::remove(&path);
        return Ok(initial.version);
    }
    if initial.version!=expected {return Err(CONFLICT.into());}
    body["baseVersion"]=expected.into();
    body["operationId"]=operation(uid,expected,&request).into();
    let payload=body.to_string();
    if payload.len()>160_000 { return Err("Сократите текст для публикации".into()); }
    save(&payload)?;
    let session=Session::open(uid,grant)?;
    if cancelled.load(Ordering::Acquire) || read_admin(uid,grant).is_none() { return Err(failure(403)); }
    let result=client().post(format!("{ORIGIN}/api/library-lyrics"))
        .header(header::ORIGIN,ORIGIN).header(header::AUTHORIZATION,session.0.clone())
        .header(header::CONTENT_TYPE,"application/json").send(payload.as_str());
    match result.as_ref().ok().map(|r|r.status().as_u16()) {
        Some(409)=>return Err(CONFLICT.into()),
        Some(413|415|400|422)=>return Err("Проверьте строки, длительность и издание песни.".into()),
        Some(code @ 400..=499)=>return Err(failure(code)),
        _=>{}
    }
    let acknowledged=json(result).ok().filter(|reply|reply["ok"]==true)
        .and_then(|reply|reply["version"].as_u64()).filter(|v|*v>0 && *v>=expected);
    let version=confirm_publication(&public_version(edition)?, expected, acknowledged, raw)?;
    let _=crate::manual_lyrics::remove(&path);
    Ok(version)
}
fn confirm_publication(visible:&Revision, expected:u64, acknowledged:Option<u64>, raw:&str) -> Result<u64,String> {
    if visible.version <= expected || acknowledged.is_some_and(|v|visible.version<v) {
        return Err(UNVERIFIED.into());
    }
    if visible.text.trim()!=raw.trim() {
        return Err((if visible.version>acknowledged.unwrap_or(expected) {CONFLICT} else {UNVERIFIED}).into());
    }
    Ok(visible.version)
}
fn upload_fields(job: &Job) -> Vec<(&'static str, &str)> {
    let e = &job.edition;
    let mut fields = vec![
        ("title", e.title.as_str()),
        ("song", e.song.as_str()),
        ("artist", e.artist.as_str()),
        ("release", e.release.as_str()),
    ];
    if e.create { fields.push(("create","1")); }
    fields.push(("artistId",e.artist_id.as_str()));
    fields.push(("artists",e.artists.as_str()));
    fields.push(("disc",e.disc.as_str()));
    fields.push(("position",e.position.as_str()));
    fields.retain(|(_, s)| !s.is_empty());
    if let Some(cover) = e.cover.as_deref().filter(|_| job.picture.is_none()) {
        fields.push(("cover", cover))
    }
    fields
}
fn confirmed(job: &Job, item: &crate::library::Item, file: &Checked) -> bool {
    let e = &job.edition;
    e.album == item.album
        && item.pin.id == e.id
        && item.pin.hash == file.hash
        && if let Some(bytes) = &job.picture {
            item.cover
                .as_deref()
                .and_then(crate::library::picture_hash)
                .is_some_and(|h| h == crate::library::checksum(bytes))
        } else {
            e.cover
                .as_deref()
                .is_none_or(|url| item.cover.as_deref() == Some(url))
        }
}
// A response can disappear after the server commits. Never send the file a second
// time on a timeout. Verify a newer, signed catalogue for this exact edition.
fn reconcile_upload(job: &Job, file: &Checked) -> Result<Reply, String> {
    let version = crate::library::refresh().filter(|v| *v > job.version).ok_or(NETWORK)?;
    let item = crate::library::at_version(&job.edition.id, version).ok_or(NETWORK)?;
    if !confirmed(job, &item, file) || (job.edition.create
        && (item.title != job.edition.song || item.artist != job.edition.artist)) {
        return Err(NETWORK.into());
    }
    Ok(Reply::Published(version, false, true))
}
fn execute(session: &Session, job: Job) -> Result<Reply, String> {
    let e = &job.edition;
    let file = match &job.command {
        Command::Upload(file) => {
            if file.ms.abs_diff(e.duration) > 2500
                || job.stamp > e.duration
                || job
                    .picture
                    .as_ref()
                    .is_some_and(|p| !(128..=2_097_152).contains(&p.len()))
                || (e.album == "0"
                    && job.picture.is_none()
                    && crate::library::item(&e.id).and_then(|i| i.cover).is_none())
            {
                return Err(failure(422));
            }
            Some(file)
        }
        _ => None,
    };
    if job.cancelled.load(Ordering::Acquire) {
        return Err("Операция отменена".into());
    }
    if matches!(job.command, Command::History) {
        let result = history(
            json(
                client()
                    .post(format!("{ORIGIN}/api/library-history"))
                    .header(header::AUTHORIZATION, session.0.clone())
                    .header(header::ORIGIN, ORIGIN)
                    .header(header::CONTENT_TYPE, "application/json")
                    .send("{}"),
            )?,
            &e.id,
        )?;
        crate::library::refresh();
        return Ok(result);
    }
    if job.version == 0 {
        return Err(failure(409));
    }
    let client: ureq::Agent = ureq::Agent::config_builder()
        .https_only(true)
        .max_redirects(0)
        .max_redirects_will_error(false)
        .http_status_as_error(false)
        .timeout_connect(Some(Duration::from_secs(10)))
        .timeout_global(Some(Duration::from_secs(150)))
        .build()
        .into();
    let editing=matches!(job.command,Command::Edit);
    let original=if editing {
        let previous=crate::library::at_version(&e.id,job.version).filter(|i|i.album==e.album && i.ms==e.duration)
            .ok_or_else(||failure(409))?;
        if job.picture.is_some() || e.create || e.artists.is_empty() || e.song.is_empty(){return Err(failure(422))}
        Some(previous)
    }else{None};
    let op = if editing {"edit"}else if file.is_some() { "upload" } else { "revoke" };
    let req = client
        .post(format!("{ORIGIN}/api/library-{op}"))
        .header(header::AUTHORIZATION, session.0.clone())
        .header(header::ORIGIN, ORIGIN)
        .query("track", e.id.as_str())
        .query("album", e.album.as_str())
        .query("duration", e.duration.to_string())
        .query("version", job.version.to_string())
        .query("rights", "1");
    let value = if editing {
        let mut req=req;
        for (k,v) in upload_fields(&job){
            if !matches!(k,"cover"|"create"){req=req.query(k,v);}
        }
        json(req.send_empty())?
    }else if let Some(f) = file {
        let prefix = job.picture.as_deref().unwrap_or_default();
        let mut req = req;
        for (k, v) in upload_fields(&job) {
            req = req.query(k, v);
        }
        let mut stream = Sending {
            data: prefix.chain(f.bytes.as_ref()),
            offset: 0,
            job: &job,
        };
        let response = json(
            req.query("stamp", job.stamp.to_string())
                .query("pictureBytes", prefix.len().to_string())
                .query("ms", f.ms.to_string())
                .header(header::CONTENT_TYPE, "application/octet-stream")
                .header(
                    header::CONTENT_LENGTH,
                    (f.bytes.len() + prefix.len()).to_string(),
                )
                .send(ureq::SendBody::from_reader(&mut stream)),
        );
        match response {
            Err(error) if error == NETWORK => return reconcile_upload(&job, f),
            other => other?,
        }
    } else {
        json(
            req.header(header::CONTENT_TYPE, "application/json")
                .send("{}"),
        )?
    };
    let version = value["version"]
        .as_u64()
        .filter(|n| *n >= job.version)
        .ok_or(NETWORK)?;
    let duplicate = (file.is_some() || editing) && value["duplicate"] == true;
    if value["ok"] != true || (!duplicate && version == job.version) {
        return Err(NETWORK.into());
    }
    let fresh = crate::library::refresh().is_some_and(|v| v >= version);
    if let Some(old)=original{
        let verified=fresh && crate::library::item(&e.id).is_some_and(|i|e.matches_links(&i)
            && old.pin.hash==i.pin.hash && old.cover==i.cover);
        return Ok(Reply::Edited(version,verified))
    }
    if let Some(f) = file {
        let confirmed =
            fresh && crate::library::item(&e.id).is_some_and(|i| confirmed(&job, &i, f));
        Ok(Reply::Published(version, duplicate, confirmed))
    } else {
        Ok(Reply::Revoked(version, fresh))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn storage_stats_show_odd_slot_and_hide_legacy_unknowns() {
        let mut reply=serde_json::json!({"history":[{"version":1}],"stats":{"tracks":2,"texts":1,"timed":1,
            "parts":[{"part":2,"count":997,"free":3,"bytes":1049088}]}});
        let Reply::History(_,old)=history(reply.clone(),"55").unwrap() else { panic!() };
        assert_eq!(old.len(),2);
        assert!(old[1].contains("свободно 3"));
        reply["stats"]["parts"][0]=serde_json::json!({"part":2,"count":997,"free":3,"bytes":1049088,
            "pairs":1,"audio":1048576,"covers":512,"older":4});
        for (k,v) in [("versions",7),("mirrored",6),("textBytes",2048),("indexBytes",512),("shards",3)] {
            reply["stats"][k]=v.into();
        }
        let Reply::History(_,lines)=history(reply,"55").unwrap() else {panic!()};
        let body=lines.join("\n");
        for expected in ["с копией на GitHub 6","дополнительных частей 3","отдельных мест 1",
            "вне текущей версии 4","Звук 1.0 МиБ","обложки 512 Б","тексты 2.0 КиБ"] {
            assert!(body.contains(expected),"{body}");
        }
    }
    #[test]
    fn metadata_edit_carries_all_participants_without_mutating_identity() {
        let t=api::Track{id:"77".into(),album:Some("88".into()),title:"День".into(),
            album_title:"Альбом".into(),duration:Duration::from_secs(60),..Default::default()};
        let mut e=Edition::new(&t).unwrap();
        let rows=vec![("Первый".to_owned(),"123".to_owned()),("Второй".to_owned(),"321".to_owned())];
        e.links(&rows,"2","17",true).unwrap();
        assert_eq!(e.artist,"Первый, Второй");
        assert_eq!(e.artist_id,"123");
        assert_eq!((e.disc.as_str(),e.position.as_str()),("2","17"));
        let v:Value=serde_json::from_str(&e.artists).unwrap();
        assert_eq!(v[1]["id"],"321");
        assert_eq!(v[1]["name"],"Второй");
        assert!(e.links(&rows,"100","17",true).is_err());
        assert!(e.links(&rows,"2","1000",true).is_err());
        assert!(e.links(&rows,"2","0",true).is_err());
        e.links(&rows,"","",true).unwrap();
        assert_eq!((e.disc.as_str(),e.position.as_str()),("0","0"));
        assert_eq!((e.id.as_str(),e.album.as_str()),("77","88"));
        let mut job=Job{edition:e,command:Command::Edit,version:42,stamp:0,picture:None,
            progress:Arc::default(),cancelled:Arc::default()};
        let fields=upload_fields(&job);
        assert!(fields.contains(&("disc","0")) && fields.contains(&("position","0")));
        assert!(fields.contains(&("artists",job.edition.artists.as_str())));
        job.edition.links(&rows,"","",false).unwrap();
        assert!(!upload_fields(&job).iter().any(|(key,_)|matches!(*key,"disc"|"position")));
        job.edition.album="0".into();
        assert!(job.edition.links(&rows,"2","5",true).is_err());
    }
    #[test]
    fn lost_response_resolves_only_after_matching_public_read() {
        let visible=Revision{version:7,text:"Куплет".into()};
        assert_eq!(confirm_publication(&visible,6,None,"Куплет"), Ok(7));
        assert_eq!(confirm_publication(&visible,6,Some(7),"Куплет"), Ok(7));
        assert_eq!(confirm_publication(&visible,6,Some(8),"Куплет"), Err(UNVERIFIED.into()));
        assert_eq!(confirm_publication(&visible,7,None,"Куплет"), Err(UNVERIFIED.into()));
        assert_eq!(confirm_publication(&visible,5,Some(6),"Другая строка"),Err(CONFLICT.into()));
    }
    #[test]
    fn lyric_publication_id_follows_account_base_and_exact_payload() {
        let id=operation("admin",4,"payload");
        assert_eq!(id.len(),64);
        assert_eq!(id,operation("admin",4,"payload"));
        assert_ne!(id,operation("admin",5,"payload"));
        assert_ne!(id,operation("other",4,"payload"));
        assert_ne!(id,operation("admin",4,"changed"));
    }

    #[test]
    fn standalone_library_song_keeps_exact_lyrics_and_unbound_album() {
        let single = api::Track { id: "9700000012".into(), duration: Duration::from_secs(123), ..Default::default() };
        let edition = Edition::new(&single).unwrap();
        let raw = "[00:02.500]Рассвет\n[00:04.625]Утро";
        let data: Value = serde_json::from_str(&lyrics_request(&edition, raw).unwrap()).unwrap();
        assert_eq!(data["track"], "9700000012");
        assert_eq!(data["album"], "0");
        assert_eq!(data["duration"], 123000);
        assert!(crate::lyrics::community(&single).unwrap().ends_with("?track=9700000012&album=0&duration=123000"));
        let lines = crate::manual_lyrics::parse(data["text"].as_str().unwrap()).unwrap().lines;
        assert_eq!(lines[0].0, Some(2.5));
        assert_eq!(lines[1].0, Some(4.625));
    }
    #[test]
    fn lyrics_are_bound_to_edition_and_do_not_leak_private_fields() {
        let single = api::Track { id: "123".into(), duration: Duration::from_secs(60), ..Default::default() };
        let edition = Edition::new(&single).unwrap();
        let data: Value = serde_json::from_str(&lyrics_request(&edition,"[00:02.30] Слова\r\nТекст").unwrap()).unwrap();
        assert_eq!(data["track"], "123");
        assert_eq!(data["album"], "0");
        assert_eq!(data["duration"], 60000);
        assert_eq!(data["text"], "[00:02.30] Слова\nТекст");
        assert_eq!(data["lang"], "ru");
        assert_eq!(data["rights"], true);
        assert_eq!(data.as_object().unwrap().len(), 6);
        assert!(checked_text(" \n\t ").is_err());
        assert!(checked_text(&"x".repeat(601)).is_err());
        assert!(checked_text(&"a\n".repeat(801)).is_err());
        assert!(checked_text(&"🌕".repeat(301)).is_err());
    }
    #[test]
    fn edition_is_bound_to_real_ids() {
        let mut t = api::Track {
            id: "123".into(),
            album: Some("9".into()),
            duration: Duration::from_secs(120),
            title: "Свет\n& ночь".into(),
            ..Default::default()
        };
        let e = Edition::new(&t).unwrap();
        assert_eq!(e.duration, 120000);
        assert!(!e.title.contains('\n'));
        for bad in ["01", "../1", "0", "-1", "9&track=5", "12345678901"] {
            t.id = bad.into();
            assert!(Edition::new(&t).is_none())
        }
        t.id = "123".into();
        t.album = None;
        assert_eq!(Edition::new(&t).unwrap().album, "0");
        t.album = Some("0".into());
        assert!(Edition::new(&t).is_none());
    }
    #[test]
    fn jpeg_prefix_is_separate_from_mp3_and_confirmed_by_hash() {
        let f = Arc::new(Checked {
            name: "hidden.mp3".into(),
            hash: "3".repeat(64),
            bytes: Arc::from(&b"ID3audio"[..]),
            ms: 22000,
            tagged: false,
        });
        let jpeg: Arc<[u8]> = Arc::from(&b"\xff\xd8sample\xff\xd9"[..]);
        let art = "music-avatars.music.yandex.net/get-music-content/123/img.a.77-1/%%";
        let track = api::Track {
            id: "77".into(),
            album: Some("77".into()),
            title: "День & ночь".into(),
            artists: "Артист".into(),
            album_title: "Альбом".into(),
            cover: Some(art.to_string()),
            duration: Duration::from_secs(22),
            ..Default::default()
        };
        let mut job = Job {
            edition: Edition::new(&track).unwrap(),
            version: 7,
            stamp: 0,
            command: Command::Upload(f.clone()),
            picture: Some(jpeg.clone()),
            progress: Arc::default(),
            cancelled: Arc::default(),
        };
        let fields = upload_fields(&job);
        assert!(
            fields.contains(&("song", "День & ночь")) && fields.contains(&("release", "Альбом"))
        );
        assert!(!fields.iter().any(|(k, _)| *k == "cover"));
        let mut reader = Sending {
            data: jpeg.as_ref().chain(f.bytes.as_ref()),
            offset: 0,
            job: &job,
        };
        let mut wire = Vec::new();
        reader.read_to_end(&mut wire).unwrap();
        assert_eq!(&wire[..jpeg.len()], jpeg.as_ref());
        assert_eq!(&wire[jpeg.len()..], f.bytes.as_ref());
        assert_eq!(job.progress.load(Ordering::Relaxed), wire.len());
        let mut item = crate::library::item(crate::library::NOW).unwrap();
        item.pin.id = "77".into();
        item.pin.hash = f.hash.clone();
        item.album = "77".into();
        assert!(!confirmed(&job, &item, &f));
        item.cover = Some(format!(
            "{}cover-{}.jpg",
            crate::library::BASE,
            crate::library::checksum(&jpeg)
        ));
        assert!(confirmed(&job, &item, &f));
        job.picture = None;
        assert!(upload_fields(&job).contains(&("cover", art)));
        assert!(!confirmed(&job, &item, &f));
        item.cover = Some(art.into());
        assert!(confirmed(&job, &item, &f));
    }
    #[test]
    fn session_is_scoped_and_redacted() {
        assert!(auth("bad").is_none());
        let secret = "cc".repeat(32);
        let h = auth(&secret).unwrap();
        assert!(h.is_sensitive());
        assert!(!format!("{h:?}").contains(&secret));
    }
    #[test]
    fn history_uses_global_version_and_filters_other_tracks() {
        let v = serde_json::json!({"history":[{"version":7,"track":"3"},{"version":4,"track":"1","actor":"owner","action":"publish","at":1234567890}]});
        let Reply::History(ver, lines) = history(v, "1").unwrap() else {
            panic!()
        };
        assert_eq!(ver, 7);
        assert_eq!(lines.len(), 1);
        assert!(lines[0].contains("owner"));
        assert!(history(serde_json::json!({"history":[]}), "1").is_err());
    }
}

#[cfg(test)]
#[test]
#[ignore = "requires a single short-lived ticket and an existing, signed MP3"]
fn live_duplicate_only() {
    fn session(env: &str) -> Session {
        let t = Zeroizing::new(std::env::var(env).unwrap());
        assert!(auth(&t).is_some());
        Session::redeem(Ticket(t)).unwrap()
    }
    let path = std::env::var_os("ASIS_MP3_FIXTURE").unwrap();
    let file = Arc::new(crate::library_mp3::read(std::path::Path::new(&path)).unwrap());
    let mut tracks = Vec::new();
    crate::library::merge("сейчас", &mut tracks);
    crate::library::merge("NEWLIGHTCHILD", &mut tracks);
    assert_eq!(tracks.len(), 1);
    let t = tracks.remove(0);
    assert_eq!(t.id, crate::library::NOW);
    assert_eq!(
        api::tracks_by_ids(&[t.id.clone()], "").unwrap()[0].title,
        "СЕЙЧАС"
    );
    let edition = Edition::new(&t).unwrap();
    let job = |command, version| Job {
        edition: edition.clone(),
        version,
        stamp: 0,
        command,
        picture: None,
        progress: Arc::default(),
        cancelled: Arc::default(),
    };
    let live = session("ASIS_TEST_HISTORY");
    let Reply::History(ver, rows) = execute(&live, job(Command::History, 0)).unwrap() else {
        panic!()
    };
    assert!(!rows.is_empty());
    assert_eq!(crate::library::refresh(), Some(ver));
    let current = crate::library::item(&edition.id).unwrap();
    assert_eq!(current.pin.hash, file.hash);
    assert_eq!(current.album, edition.album);
    // A matching MP3 can still change metadata. Never write from this diagnostic.
    let mut job = job(Command::Upload(file.clone()), ver);
    job.edition.artist.clear();
    job.edition.song.clear();
    job.edition.release.clear();
    job.edition.cover = None;
    let result = execute(&live, job).unwrap();
    assert!(matches!(result,Reply::Published(n,true,true) if n==ver));
}
