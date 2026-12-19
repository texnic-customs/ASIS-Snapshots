//! Per-account, per-recording lyric overrides. No clipboard access before a user gesture.
use crate::{api, ui, App, Message};
use iced::widget::{button, column, container, operation, row, text, text_editor, Id};
use iced::{Alignment, Border, Element, Length, Task};
use sha2::{Digest, Sha256};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};
use std::sync::{Arc, atomic::{AtomicBool, Ordering}};
use crate::studio_grant::library_api::{self, Edition};
use crate::background;

const SOURCE: &str = "Мой текст";
const EDITOR: &str = "local-lyrics-editor";
pub(crate) const MAX_BYTES: usize = 96 * 1024;
const LIMIT: &str = "Слишком длинный текст. Оставьте до 1 500 строк и 96 КБ.";
const MISSING: &str = "В буфере нет текста. Можно ввести слова вручную или нажать Ctrl+V.";

pub(crate) fn storage(root: &Path, uid: &str, track: &str) -> PathBuf {
    let name = |s: &str| Sha256::digest(s.as_bytes()).iter().map(|b| format!("{b:02x}")).collect::<String>();
    root.join("lyrics-local").join(name(uid)).join(format!("{}.txt", name(track)))
}

fn path(uid: &str, track: &str) -> PathBuf {
    storage(&api::data_dir(), uid, track)
}

pub(crate) fn normalize(raw: &str) -> Result<String, &'static str> {
    if raw.len() > MAX_BYTES { return Err(LIMIT); }
    let raw = raw.trim_start_matches('\u{feff}').replace("\r\n", "\n").replace('\r', "\n");
    if raw.lines().count() > 1500 || raw.lines().any(|line| line.len() > 4096) { return Err(LIMIT); }
    if raw.chars().any(|c| c.is_control() && !matches!(c, '\n' | '\t')) {
        return Err("В тексте есть служебные символы. Вставьте обычный текст.");
    }
    Ok(raw)
}

pub(crate) fn validate_times(raw:&str)->Result<(),String>{
    let mut previous=None;
    for (i,row) in raw.lines().enumerate() {
        let mut line=row.trim_start();
        let mut last=None;
        while line.starts_with('[') && line.as_bytes().get(1).is_some_and(u8::is_ascii_digit) {
            let Some((m,rest))=line[1..].split_once(':') else {break};
            if !m.bytes().all(|b|b.is_ascii_digit()){break}
            let bad=||format!("Строка {} · проверьте метку и порядок строк",i+1);
            let (s,tail)=rest.split_once(']').ok_or_else(bad)?;
            let seconds=s.replace(',',".").parse::<f64>().map_err(|_|bad())?;
            if !(0.0..60.0).contains(&seconds) || m.len()>6 || !s.bytes().all(|b|b.is_ascii_digit() || matches!(b,b'.'|b',')) {return Err(bad());}
            let at=m.parse::<f64>().map_err(|_|bad())?*60.+seconds;
            if last.or(previous).is_some_and(|t|at<=t) {return Err(bad());}
            if last.is_none(){previous=Some(at);}
            last=Some(at);
            line=tail.trim_start();
        }
    }
    Ok(())
}

pub(crate) fn parse(raw: &str) -> Result<api::Lyrics, &'static str> {
    let mut lines = api::parse_lrc(raw);
    if !lines.iter().any(|(_, words)| !words.is_empty()) {
        return Err("Введите хотя бы одну строку.");
    }
    // Avoid invalid seek times even when the clipboard contains malformed LRC.
    for (time, _) in &mut lines {
        if time.is_some_and(|s| !s.is_finite() || !(0.0..86400.0).contains(&s)) { *time = None; }
    }
    let lyrics = api::Lyrics { lines, shared_version: None, source: SOURCE, authors: Vec::new(), view: None };
    // Keep an author's free-form line breaks and the editable file untouched.
    // Imported word-timed LRC is grouped only in the display copy.
    Ok(if lyrics.synced() { crate::lyrics::phrases(lyrics) } else { lyrics })
}

pub(crate) fn read(path: &Path) -> Option<String> {
    let mut raw = String::new();
    std::fs::File::open(path).ok()?.take((MAX_BYTES + 1) as u64).read_to_string(&mut raw).ok()?;
    normalize(&raw).ok()
}

pub(crate) fn import(path: &Path) -> Result<String, String> {
    let raw = read(path).ok_or("Выберите TXT или LRC в UTF-8 до 96 КБ.")?;
    validate_times(&raw)?;
    parse(&raw)?;
    Ok(raw)
}

fn editable(words: &api::Lyrics) -> String {
    words.lines.iter().map(|(time, line)| {
        if let Some(at) = time {
            let ms = (at*1000.).round() as u64;
            format!("[{:02}:{:02}.{:03}]{}", ms/60000, ms/1000%60, ms%1000, line)
        } else { line.clone() }
    }).collect::<Vec<_>>().join("\n")
}

// Serialize the compare-and-archive step with saves from both local editors.
static LOCAL_EDIT: std::sync::Mutex<()> = std::sync::Mutex::new(());

#[derive(Clone)]
pub(crate) struct Publication {
    uid: String,
    track: String,
    before: Option<String>,
    kept: bool,
}

impl Publication {
    pub(crate) fn snapshot(uid: &str, track: &str) -> Self {
        Self { uid: uid.to_owned(), track: track.to_owned(), before: read(&path(uid, track)), kept: false }
    }

    /// Called only on a server-confirmed success, including idempotent retries.
    pub(crate) fn confirmed(mut self) -> Self {
        self.kept = !archive_unchanged(&path(&self.uid, &self.track), self.before.as_deref());
        self
    }

    pub(crate) fn apply(&self, state: &mut State) -> &'static str {
        let active = state.active(Some(&self.uid), Some(&self.track));
        if self.kept || (active && state.saved.is_some() && self.before != state.saved) {
            return " Личная правка сохранена и по-прежнему видна только вам.";
        }
        if active {
            state.saved = None;
            state.refresh_soon();
        }
        if self.before.is_some() { " Личная версия заменена общей. Предыдущий текст сохранён в резервной копии." }
        else { "" }
    }
}

fn backup_path(file: &Path, contents: &str) -> PathBuf {
    let suffix: String = Sha256::digest(contents.as_bytes()).iter().take(12)
        .map(|b| format!("{b:02x}")).collect();
    file.with_extension(format!("{suffix}.bak"))
}

fn archive_unchanged(file: &Path, before: Option<&str>) -> bool {
    let _guard = LOCAL_EDIT.lock().unwrap_or_else(|e| e.into_inner());
    let Some(current) = read(file) else { return matches!(file.try_exists(), Ok(false)); };
    if before != Some(current.as_str()) { return false; }
    let backup = backup_path(file, &current);
    std::fs::rename(file, backup).is_ok()
}

pub(crate) fn write(path: &Path, raw: &str) -> io::Result<()> {
    let _guard = LOCAL_EDIT.lock().unwrap_or_else(|e| e.into_inner());
    std::fs::create_dir_all(path.parent().unwrap())?;
    let temp = path.with_extension(format!("{}.tmp", std::process::id()));
    let mut f = std::fs::OpenOptions::new().write(true).create_new(true).open(&temp)?;
    let result = f.write_all(raw.as_bytes()).and_then(|_| f.sync_all());
    drop(f);
    let result = result.and_then(|_| std::fs::rename(&temp, path));
    if result.is_err() { let _ = std::fs::remove_file(temp); }
    result
}

pub(crate) fn remove(path: &Path) -> io::Result<()> {
    let _guard = LOCAL_EDIT.lock().unwrap_or_else(|e| e.into_inner());
    match std::fs::remove_file(path) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        result => result,
    }
}

#[derive(Clone)]
pub struct Found {
    pub lyrics: Option<api::Lyrics>,
    pub raw: Option<String>,
}

impl std::fmt::Debug for Found {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result { f.write_str("Lyrics") }
}

pub fn find(uid: Option<&str>, track: &str, auto: impl FnOnce() -> Result<Option<api::Lyrics>, String>) -> Result<Found, String> {
    let custom = uid.map(|u| path(u, track));
    find_at(custom.as_deref(), auto)
}

fn find_at(custom: Option<&Path>, auto: impl FnOnce() -> Result<Option<api::Lyrics>, String>) -> Result<Found, String> {
    if let Some(raw) = custom.and_then(read) {
        if let Ok(lyrics) = parse(&raw) {
            return Ok(Found { lyrics: Some(lyrics), raw: Some(raw) });
        }
    }
    let lyrics = auto()?.map(crate::lyrics::phrases).filter(|l| l.lines.iter().any(|(_, words)| !words.trim().is_empty()));
    Ok(Found { lyrics, raw: None })
}

struct Draft {
    content: text_editor::Content,
    waiting: bool,
    note: &'static str,
    changed: bool,
    undo: Option<(String,text_editor::Cursor)>,
}

impl Draft {
    fn new(saved: Option<&str>) -> Self {
        Self {
            content: text_editor::Content::with_text(saved.unwrap_or("")),
            waiting: saved.is_none(),
            note: "", changed: false, undo: None,
        }
    }

    fn clipboard(&mut self, data: Option<String>) {
        if !self.waiting { return; }
        self.waiting = false;
        match data.as_deref().filter(|s| !s.trim().is_empty()).ok_or(MISSING).and_then(normalize) {
            Ok(raw) => self.content = text_editor::Content::with_text(&raw),
            Err(note) => self.note = note,
        }
    }

    fn line(&self) -> Option<(usize,Option<f32>,String)> {
        let i=self.content.cursor().position.line;
        let raw=self.content.text();
        let row=raw.lines().nth(i)?;
        if row.contains('<') && row.contains('>') { return None; }
        let mut lines=api::parse_lrc(row);
        lines.retain(|(_,words)| !words.trim().is_empty());
        if lines.len()!=1 {return None;}
        let (at,words)=lines.pop()?;
        (!words.trim().is_empty()).then_some((i,at,words))
    }
    fn restore(&mut self, value:&str, cursor:text_editor::Cursor) {
        self.content=text_editor::Content::with_text(value);
        self.content.move_to(cursor);
        self.changed=true;
        self.waiting=false;
    }
    fn mark(&mut self, position:f32, duration:f32, delta:Option<i32>) {
        let Some((i,old,words))=self.line() else {self.note="Выберите одну строку без словесных меток";return};
        let at=match delta {
            None=>position,
            Some(step)=>match old {
                Some(t)=>t+step as f32 * 0.001,
                None=>{ self.note="Сначала поставьте метку";return; }
            }
        };
        if !(0.0..duration).contains(&at) {self.note="Метка за пределами трека";return;}
        let ms=(at*1000.).round() as u64;
        let raw=self.content.text();
        let cursor=self.content.cursor();
        let mut rows:Vec<_>=raw.split('\n').map(str::to_owned).collect();
        rows[i]=format!("[{:02}:{:02}.{:03}]{}",ms/60000,ms/1000%60,ms%1000,words);
        self.undo=Some((raw,cursor));
        self.restore(&rows.join("\n"),cursor);
        self.note="Проверьте начало строки";
    }

    fn edit(&mut self, action: text_editor::Action) {
        if action.is_edit() {
            self.changed = true;
            self.waiting = false;
            self.note = "";
        }
        let action = if let text_editor::Action::Edit(text_editor::Edit::Paste(raw)) = action {
            match normalize(&raw) {
                Ok(data) => text_editor::Action::Edit(text_editor::Edit::Paste(data.into())),
                Err(note) => { self.note = note; return; }
            }
        } else { action };
        self.content.perform(action);
    }
}

#[derive(Default)]
pub struct State {
    uid: Option<String>,
    track: Option<String>,
    edition: Option<(Option<String>, Duration, bool)>,
    revision: u64,
    pub saved: Option<String>,
    pub failed: bool,
    draft: Option<Draft>,
    removing: bool,
    pub expanded: bool,
    review: bool,
    posting: Option<Arc<AtomicBool>>,
    next_check: Option<Instant>,
    details: String,
    base: Option<u64>,
    history: Vec<library_api::Revision>,
    since: Option<Instant>,
}

impl State {
    fn active(&self, uid: Option<&str>, track: Option<&str>) -> bool {
        self.uid.as_deref() == uid && self.track.as_deref() == track
    }

    fn bind(&mut self, uid: Option<String>, track: Option<String>) {
        self.uid = uid;
        self.track = track;
        self.invalidate();
    }

    pub fn invalidate(&mut self) {
        self.cancel();
        self.saved = None;
        self.failed = false;
        self.next_check = None;
    }

    pub fn refresh_soon(&mut self) { self.next_check = Some(Instant::now()); }
    pub fn checked(&mut self) { self.next_check = Some(Instant::now() + Duration::from_secs(10)); }

    pub fn revision(&self) -> u64 { self.revision }

    pub fn cancel(&mut self) -> bool {
        let had = self.draft.is_some() || self.removing || self.expanded || self.review;
        self.expanded = false;
        self.review = false;
        if let Some(flag) = self.posting.take() { flag.store(true, Ordering::Release); }
        self.draft = None;
        self.details.clear();
        self.history.clear();
        self.base = None;
        self.since = None;
        self.removing = false;
        self.revision = self.revision.wrapping_add(1);
        had
    }

    fn can_edit(&self) -> bool {
        self.uid.as_ref().is_some_and(|v| !v.is_empty()) && self.track.as_ref().is_some_and(|v| !v.is_empty())
    }

    fn accept(&self, rev: u64, uid: Option<&str>, track: Option<&str>) -> bool {
        self.can_edit() && self.revision == rev && self.active(uid, track)
    }

    fn message(&self, action: Action) -> Message { Message::ManualLyrics(self.revision, action) }
}

#[derive(Clone)]
pub enum Action {
    Retry,
    Menu,
    Import,
    Imported(Result<Option<String>, String>),
    Publish,
    Published(Result<(String, Publication, u64), String>),
    Status(Result<library_api::Status,String>),
    History,
    HistoryReady(Result<Vec<library_api::Revision>,String>),
    Restore(usize),
    Stamp(Option<i32>),
    Audition,
    UndoMark,
    Shared(Result<Option<api::Lyrics>, ()>),
    Open,
    Clipboard(Option<String>),
    Edit(text_editor::Action),
    Save,
    Cancel,
    AskRemove,
    Remove,
}

// Text, pasted fragments and individual key presses must never appear in traces.
impl std::fmt::Debug for Action {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result { f.write_str("ManualLyrics") }
}

impl App {
    fn clear_lyric_cache(&mut self) {
        self.lyrics = None;
        self.lyrics_loading = None;
        self.lyrics_rhythm = None;
        self.lyrics_due = None;
        self.lyrics_jump = None;
        self.lyrics_line = None;
        self.lyrics_seen = 0;
        self.lyrics_told = false;
        self.keyboard_lyrics = None;
        self.keyboard_last_sync = None;
    }

    pub fn sync_lyric_owner(&mut self) {
        let track = self.current_track().map(|t| t.id.as_str());
        let edition = self.current_track().map(|t| (t.album.clone(), t.duration, t.ugc));
        if self.manual.edition != edition || !self.manual.active(self.uid.as_deref(), track) {
            let track = track.map(str::to_owned);
            self.manual.edition = edition;
            self.manual.bind(self.uid.clone(), track);
            self.clear_lyric_cache();
        } else if !self.lyrics_visible() || self.lyrics_closing.is_some() {
            self.cancel_lyric_edit();
        }
    }

    pub fn cancel_lyric_edit(&mut self) -> bool {
        if self.manual.draft.is_some() || self.manual.posting.is_some() {
            self.manual.cancel();
            return true;
        }
        // Closing a small control bar must not invalidate an ongoing speech pass.
        let was_open = self.manual.expanded || self.manual.removing || self.manual.review;
        self.manual.expanded = false;
        self.manual.review = false;
        self.manual.removing = false;
        was_open
    }

    pub fn check_shared(&mut self) -> Task<Message> {
        if self.offline || !self.lyrics_sources.enabled ||
            (!self.lyrics_visible() && (!self.is_playing() || self.traffic.cap().is_some())) || self.lyrics_closing.is_some()
            || self.manual.editing() || self.manual.saved.is_some() || self.manual.posting.is_some()
            || (self.manual.expanded && self.lyrics_rhythm.as_ref().is_some_and(crate::rhythm::Guide::aligned))
            || self.manual.next_check.is_none_or(|t| t > Instant::now()) {
            return Task::none();
        }
        let Some(track) = self.current_track().filter(|t| crate::lyrics::community(t).is_some()).cloned()
            else { return Task::none() };
        self.manual.checked();
        let rev = self.manual.revision();
        Task::perform(background(move || crate::lyrics::shared(&track)), move |result| Message::ManualLyrics(rev, Action::Shared(result)))
    }

    pub fn manual_action(&mut self, rev: u64, action: Action) -> Task<Message> {
        let id = self.current_track().map(|t| t.id.as_str());
        if (!self.lyrics_visible() && !matches!(&action, Action::Shared(_))) || self.lyrics_closing.is_some() ||
            !self.manual.accept(rev, self.uid.as_deref(), id) {
            return Task::none();
        }
        let Some((id, words)) = self.lyrics.as_ref().filter(|(known, _)| Some(known.as_str()) == id) else {
            return Task::none();
        };
        if self.manual.posting.is_some() && !matches!(&action, Action::Published(_) | Action::Cancel | Action::Edit(_)) {
            return Task::none();
        }
        match action {
            Action::Menu if !self.manual.editing() => {
                let expanded = !self.manual.expanded;
                self.manual.expanded = expanded;
                self.manual.review = false;
                self.manual.removing = false;
            }
            Action::Import if self.manual.editing() => {
                let owner = self.hwnd;
                if let Some(d) = &mut self.manual.draft { d.waiting = false; }
                return Task::perform(background(move || {
                    crate::pick::song_text(owner).as_deref().map(import).transpose()
                }), move |v| Message::ManualLyrics(rev, Action::Imported(v)));
            }
            Action::Imported(result) if self.manual.editing() => match result {
                Ok(Some(raw)) => {
                    let mut imported=Draft::new(Some(&raw));
                    imported.changed=true;
                    self.manual.draft=Some(imported);
                }
                Err(msg) => return self.notify_quick(msg),
                _ => {}
            },
            Action::Shared(Ok(incoming)) if !self.manual.editing() && self.manual.saved.is_none() && self.lyrics_sources.enabled && !self.offline => {
                if incoming == *words { return Task::none(); }
                if self.manual.expanded && self.lyrics_rhythm.as_ref().is_some_and(crate::rhythm::Guide::aligned) {
                    return Task::none();
                }
                if let (Some(next), Some(old)) = (&incoming, words) {
                    if next.shared_version < old.shared_version { return Task::none(); }
                }
                if incoming.is_none() {
                    if words.as_ref().is_some_and(|w| w.source == "ASIS") {
                        self.manual.invalidate();
                        self.clear_lyric_cache();
                        return self.lyrics_sync();
                    }
                } else {
                    let id = id.clone();
                    self.lyrics_loading = Some(id.clone());
                    return self.handle(Message::LyricsLoaded(id, self.lyrics_sources, rev,
                        Ok(Found { lyrics: incoming, raw: None })));
                }
            }
            Action::Publish => {
                let (Some(grant), Some(uid), Some(edition)) = (
                    self.studio.admin_stamp(), self.uid.as_ref(), self.current_track().and_then(Edition::new)
                ) else { return Task::none() };
                if self.offline { return self.notify_quick("Для публикации подключитесь к сети".into()); }
                if self.manual.draft.is_some() && self.manual.base.is_none() {
                    return self.notify_quick("Не удалось сверить общую редакцию. Сохраните у себя и откройте редактор снова.".into());
                }
                let raw = if let Some(draft) = &self.manual.draft {
                    draft.content.text()
                } else if let Some(lyrics) = words.as_ref().filter(|w| self.manual.saved.is_some() || w.source == "ASIS") {
                    if self.lyrics_rhythm.as_ref().is_some_and(|g| g.aligned() && !g.checked_for(lyrics)) {
                        return self.notify_quick("Мало меток. Отметьте ещё несколько строк или сбросьте синхронизацию.".into());
                    }
                    self.lyrics_rhythm.as_ref().and_then(|g| g.for_publication(lyrics))
                        .unwrap_or_else(|| match &self.manual.saved {
                            Some(saved) if lyrics.source == SOURCE => saved.clone(),
                            _ => editable(lyrics),
                        })
                } else { return Task::none() };
                let raw = match library_api::checked_text(&raw) {
                    Ok(text) => text,
                    Err(note) => return self.notify_quick(note),
                };
                let (uid, grant) = (uid.clone(), grant.to_owned());
                let cancel = Arc::new(AtomicBool::new(false));
                let base = self.manual.base.or_else(||words.as_ref()?.shared_version).or(Some(0));
                self.manual.since = Some(Instant::now());
                self.manual.posting = Some(cancel.clone());
                return Task::perform(background(move || {
                    let local = Publication::snapshot(&uid, &edition.id);
                    library_api::publish_revision(&uid, &grant, &edition, &raw, &cancel, base)
                        .map(|version| (raw, local.confirmed(), version))
                }), move |r| Message::ManualLyrics(rev, Action::Published(r)));
            }
            Action::Published(result) if self.manual.posting.take().is_some() => {
                let (raw, local, version) = match result {
                    Ok(data) => data,
                    Err(note) => return self.notify(note),
                };
                let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_secs();
                let note = format!("Сохранено для всех · №{version} · {:02}:{:02} UTC.{}", now/3600%24, now/60%60, local.apply(&mut self.manual));
                if self.manual.draft.as_ref().is_some_and(|d| d.content.text().trim()!=raw.trim()) {
                    self.manual.base = Some(version);
                    self.manual.details = format!("{note} Остались новые правки.");
                    return Task::none();
                }
                if local.kept || self.manual.saved.is_some() {
                    self.manual.cancel();
                    self.clear_lyric_cache();
                    return Task::batch([self.lyrics_sync(), self.notify(note)]);
                }
                let Ok(mut lyrics) = parse(&raw) else { return Task::none() };
                let id = id.clone();
                lyrics.source = "ASIS";
                lyrics.shared_version = Some(version);
                self.manual.cancel();
                self.manual.checked();
                self.clear_lyric_cache();
                self.lyrics = Some((id, Some(lyrics)));
                return if local.before.is_some() { self.notify(note) } else { self.notify_quick(note) };
            }
            Action::Retry if words.is_none() && self.manual.draft.is_none() => {
                self.manual.invalidate();
                self.clear_lyric_cache();
                return self.lyrics_sync();
            }
            Action::Open if self.manual.draft.is_none() => {
                let source = words.as_ref().filter(|w| w.source == "ASIS" && self.studio.admin())
                    .map(editable).or_else(|| self.manual.saved.clone());
                self.manual.cancel();
                self.manual.base = words.as_ref().and_then(|w|w.shared_version);
                let rev = self.manual.revision;
                self.manual.draft = Some(Draft::new(source.as_deref()));
                let focus = operation::focus(Id::new(EDITOR));
                if let (Some(uid),Some(edition),true)=(self.uid.clone(),self.current_track().and_then(Edition::new), !self.offline && self.studio.admin_stamp().is_some()) {
                    self.manual.details=format!("Проверяем сохранение… · #{} · альбом {} · {} мс",edition.id,edition.album,edition.duration);
                    return Task::batch([focus,Task::perform(background(move || library_api::reconcile(&uid,&edition)),
                        move |status|Message::ManualLyrics(rev,Action::Status(status)))]);
                }
                if source.is_none() {
                    let paste = iced::clipboard::read().map(move |d| Message::ManualLyrics(rev, Action::Clipboard(d)));
                    return Task::batch([focus, paste]);
                }
                return focus;
            }
            Action::Status(result) if self.manual.editing() && self.studio.admin_stamp().is_some() => {
                match result {
                    Ok(info)=>{
                        if self.manual.draft.as_ref().is_some_and(|d| d.changed) &&
                            self.manual.base.is_some_and(|v|v != info.base) {
                            self.manual.details="Появилась другая редакция. Ваша правка сохранена в редакторе. Сравните с историей.".into();
                            return Task::none();
                        }
                        self.manual.base = Some(info.base);
                        if let Some(editor)=self.manual.draft.as_mut().filter(|d| !d.changed) {
                            let source=info.draft.or_else(||(self.manual.saved.is_none() && info.current.version>0).then_some(info.current.text));
                            if let Some(raw)=source {*editor=Draft::new(Some(&raw));}
                        }
                        self.manual.details=info.note;
                    }
                    Err(e)=>self.manual.details=e
                }
            }
            Action::History if self.manual.editing() => {
                let (Some(grant),Some(uid),Some(edition))=(self.studio.admin_stamp().map(str::to_owned),self.uid.clone(),self.current_track().and_then(Edition::new))
                    else {return Task::none()};
                if self.offline {return self.notify_quick("История доступна при подключении к сети".into());}
                self.manual.details="Загружаем историю…".into();
                return Task::perform(background(move || library_api::lyrics_history(&uid,&grant,&edition)),
                    move |response|Message::ManualLyrics(rev,Action::HistoryReady(response)));
            }
            Action::HistoryReady(result) if self.manual.editing() && self.studio.admin_stamp().is_some() => {
                match result {
                    Ok(records)=>{
                        self.manual.details=if records.is_empty() {"История пока пуста".into()} else {"Выберите редакцию. Вернуть свой текст можно кнопкой «Отменить».".into()};
                        self.manual.history=records;
                    }
                    Err(e)=>self.manual.details=e,
                }
            }
            Action::Restore(index) if self.manual.editing() && self.studio.admin_stamp().is_some() => {
                let Some(version)=self.manual.history.get(index) else {return Task::none()};
                if let Some(editor)=self.manual.draft.as_mut() {
                    let before=editor.content.text();
                    let cursor=editor.content.cursor();
                    editor.undo=Some((before.clone(),cursor));
                    editor.content=text_editor::Content::with_text(&version.text);
                    editor.changed=true;
                    self.manual.base=self.manual.history.first().map(|r| r.version);
                    self.manual.details=format!("Редакция №{} · {} изменённых строк. Сохраните для возврата.",version.version,
                        before.lines().zip(version.text.lines()).filter(|(a,b)|a!=b).count()+before.lines().count().abs_diff(version.text.lines().count()));
                }
            }
            Action::Stamp(delta) => {
                let position=self.player.as_ref().filter(|_| self.active).map_or(self.position,|p|p.position()).as_secs_f32();
                let duration=self.current_track().map_or(0.,|t|t.duration.as_secs_f32());
                if let Some(draft)=self.manual.draft.as_mut() { draft.mark(position,duration,delta); }
            }
            Action::UndoMark => {
                if let Some(draft)=self.manual.draft.as_mut() {
                    if let Some((text,cursor))=draft.undo.take(){ draft.restore(&text,cursor); draft.note="Правка отменена"; }
                }
            }
            Action::Audition => {
                let Some((_,Some(at),_))=self.manual.draft.as_ref().and_then(Draft::line)
                    else {return self.notify_quick("Выберите строку с меткой времени".into())};
                if self.current_track().is_some_and(|track| (0.0..track.duration.as_secs_f32()).contains(&at)) {
                    self.seeking=Some(at);
                    let seek=self.handle(Message::SeekDone);
                    if !self.is_playing() {return Task::batch([seek,self.handle(Message::Toggle)]);}
                    return seek;
                }
            }
            Action::Clipboard(data) => {
                if let Some(draft) = &mut self.manual.draft { draft.clipboard(data); }
            }
            Action::Edit(edit) => {
                if let Some(draft) = &mut self.manual.draft { draft.edit(edit); }
            }
            Action::Save => {
                let Some(draft) = &mut self.manual.draft else { return Task::none(); };
                let raw = match normalize(&draft.content.text()) {
                    Ok(raw) => raw,
                    Err(note) => { draft.note = note; return Task::none(); }
                };
                if let Err(message)=validate_times(&raw) {return self.notify_quick(message);}
                let parsed = match parse(&raw) {
                    Ok(words) => words,
                    Err(note) => { draft.note = note; return Task::none(); }
                };
                let Some(uid) = self.uid.as_deref() else { return Task::none(); };
                if write(&path(uid, id), &raw).is_err() {
                    draft.note = "Не удалось записать файл. Проверьте свободное место и повторите.";
                    return Task::none();
                }
                let id = id.clone();
                let reviewed_base = self.manual.base;
                self.manual.cancel();
                self.manual.base = reviewed_base;
                self.manual.saved = Some(raw);
                self.manual.review = self.studio.admin_stamp().is_some() && self.current_track().and_then(Edition::new).is_some();
                self.clear_lyric_cache();
                self.lyrics = Some((id, Some(parsed)));
                return self.notify_quick("Текст сохранён на этом компьютере".into());
            }
            Action::Cancel => { self.cancel_lyric_edit(); }
            Action::AskRemove if self.manual.saved.is_some() && self.manual.draft.is_none() => {
                self.manual.removing = true;
            }
            Action::Remove if self.manual.removing && self.manual.saved.is_some() => {
                let Some(uid) = self.uid.as_deref() else { return Task::none(); };
                if remove(&path(uid, id)).is_err() {
                    return self.notify("Не удалось убрать локальный текст.".into());
                }
                self.manual.invalidate();
                self.clear_lyric_cache();
                return self.lyrics_sync();
            }
            _ => {}
        }
        Task::none()
    }
}

impl State {
    fn button(&self, label: &'static str, action: Action, accent: bool) -> Element<'static, Message> {
        button(text(label).size(14).font(ui::font_medium())).padding([9, 17])
            .style(if accent { ui::accent } else { ui::secondary })
            .on_press(self.message(action)).into()
    }

    pub fn missing(&self, lrclib: bool, track: &crate::api::Track, position: std::time::Duration) -> Element<'_, Message> {
        let local = crate::personal_song::is_local(&track.id);
        let uploaded = track.ugc;
        let title = if self.failed { "Не удалось загрузить текст" } else { "Текст не найден" };
        let note = if local { "Добавьте слова в редакторе песни или вставьте их здесь." }
            else if uploaded { "Для личных загрузок ASIS не отправляет название песни в сторонние сервисы." }
            else if !lrclib { "LRCLIB выключен. Откройте «Настройки» → «Плеер» → «Текст песен» и включите поиск в LRCLIB по названию и исполнителю." }
            else if self.failed { "Не все источники ответили. Проверьте подключение и повторите поиск." }
            else { "Можно добавить слова или текст LRC с отметками времени." };
        let mut info = column![
            text(title).size(23).font(ui::font_headline()).color(ui::c().text),
            text(note).size(15).color(ui::c().muted).align_x(Alignment::Center),
        ].align_x(Alignment::Center).spacing(13);
        if self.can_edit() {
            let mut actions = row![].spacing(8);
            if !local { actions = actions.push(self.button("Повторить поиск", Action::Retry, true)); }
            info = info.push(actions.push(self.button("Вставить текст", Action::Open, local)).wrap().vertical_spacing(6))
                .push(text("Текст из буфера обмена можно проверить и изменить перед сохранением.")
                    .size(13).color(ui::c().muted).align_x(Alignment::Center));
        } else {
            info = info.push(text("Для сохранения текста войдите в аккаунт.").size(14).color(ui::c().muted));
        }
        if !local && !uploaded {
            let mut report = crate::sharing::Report::new(track, position);
            report.problem = crate::sharing::Problem::Missing;
            let mut help = row![button(text("Сообщить").size(14)).style(ui::secondary).padding([7,12])
                .on_press(Message::DialogOpen(crate::Dialog::TrackReport(report)))].spacing(8);
            if let Ok(url) = crate::lyrics::personal_genius(&track.artists,&track.title) {
                help = help.push(button(text("Genius ↗").size(14)).style(ui::secondary).padding([7,12]).on_press(Message::OpenUrl(url)));
            }
            info=info.push(text("Помогите найти текст для всех. Подтвердите отправку заявки на GitHub.").size(13)
                .color(ui::c().muted).align_x(Alignment::Center)).push(help.wrap());
        }
        ui::scroll(container(info).center_x(Length::Fill)).height(Length::Fill).into()
    }

    pub fn editing(&self) -> bool { self.draft.is_some() }

    pub fn editor(&self, admin: bool) -> Option<Element<'_, Message>> {
        let draft = self.draft.as_ref()?;
        let revision = self.revision;
        let editor = text_editor(&draft.content).id(EDITOR)
            .on_action(move |a| Message::ManualLyrics(revision, Action::Edit(a)))
            .placeholder("Введите текст или нажмите Ctrl+V")
            .font(ui::font_lyrics()).size(18).padding(18).height(Length::Fill)
            .style(|_, status| text_editor::Style {
                background: ui::c().control.into(),
                border: Border {
                    color: if matches!(status, text_editor::Status::Focused { .. }) { ui::c().accent } else { ui::c().control_hover },
                    width: 1.0, radius: 16.0.into(),
                },
                value: ui::c().text, placeholder: ui::c().muted, selection: ui::c().accent.scale_alpha(0.35),
            });
        let mut body = column![
            text("Текст песни").font(ui::font_headline()).size(21).color(ui::c().text),
            text(if admin {
                if self.saved.is_none() && self.base.is_some_and(|v|v>0) {
                    "Для всех · «Готово» опубликует правку. Сохраните у себя для личной копии."
                } else { "Для себя · Сохраняя у всех, вы подтверждаете право на публикацию текста." }
            } else { "Текст останется на этом компьютере в вашем профиле ASIS." })
                .size(14).color(ui::c().muted),
            editor,
        ].height(Length::Fill).spacing(11);
        if admin && !self.details.is_empty() {
            body=body.push(text(&self.details).size(13).color(ui::c().muted));
        }
        if admin && !self.history.is_empty() {
            let versions=self.history.iter().enumerate().fold(row![].spacing(6),|bar,(i,revision)| {
                bar.push(button(text(format!("№{}",revision.version)).size(13)).style(ui::secondary).on_press(self.message(Action::Restore(i))))
            });
            body=body.push(versions.wrap());
        }
        if !draft.note.is_empty() {
            body = body.push(text(draft.note).size(14).color(ui::c().accent));
        }
        if self.posting.is_some() {
            let status=if self.since.is_some_and(|t|t.elapsed()>Duration::from_secs(8)) { "Проверяем сохранение…" } else {"Сохраняем…"};
            body = body.push(row![text(status).size(14).color(ui::c().accent),self.button("Назад",Action::Cancel,false)].spacing(12));
        } else {
            let mut buttons = row![
                self.button("TXT / LRC", Action::Import, false),
                self.button("Отмена", Action::Cancel, false),
                self.button("Сохранить у себя", Action::Save, !admin),
            ].spacing(8);
            if admin {
                buttons=buttons.push(self.button("История",Action::History,false))
                    .push(self.button(if self.saved.is_none() && self.base.is_some_and(|v|v>0) {"Готово · Для всех"} else {"Сохранить у всех"}, Action::Publish, true));
            }
            let mut timing=row![
                self.button("Слушать строку",Action::Audition,false),
                self.button("Метка",Action::Stamp(None),false),
                self.button("-50 мс",Action::Stamp(Some(-50)),false),
                self.button("+50 мс",Action::Stamp(Some(50)),false)
            ].spacing(6);
            if draft.undo.is_some() {timing=timing.push(self.button("Отменить",Action::UndoMark,false));}
            body=body.push(timing.wrap());
            body = body.push(buttons.wrap().vertical_spacing(6));
        }
        Some(container(container(body).max_width(780)).height(Length::Fill).center_x(Length::Fill).into())
    }

    pub fn show_review(&self) -> bool { self.review || self.posting.is_some() }

    pub fn menu(&self) -> Element<'static, Message> {
        crate::hint(button(ui::icon(ui::MORE, 19.0, ui::c().text)).padding(7).style(ui::ghost)
            .on_press(self.message(Action::Menu)), "Текст и синхронизация").into()
    }

    pub fn controls(&self, admin: bool, busy: bool, aligned: bool, shared: Option<u64>, checked: bool) -> Element<'_, Message> {
        if self.posting.is_some() {
            return text("Сохраняем текст для всех…").size(14).color(ui::c().accent).into();
        }
        let buttons = if self.removing {
            row![
                text("Убрать личный текст с компьютера?").size(14).color(ui::c().text),
                self.button("Отмена", Action::Cancel, false),
                self.button("Убрать текст", Action::Remove, true),
            ]
        } else {
            let mut bar = row![].spacing(8);
            if self.expanded {
                bar = bar.push(self.button(if self.saved.is_some() || admin { "Изменить" } else { "Вставить текст" }, Action::Open, false));
                if self.saved.is_some() { bar = bar.push(self.button("Убрать", Action::AskRemove, false)); }
            }
            if admin {
                let note = if busy && !aligned { "Сверяем слова с голосом…" }
                    else if aligned { "Проверьте строки и время" } else { "Текст без меток" };
                bar = bar.push(text(note).size(13).color(ui::c().muted));
                if self.saved.is_some() {
                    bar = bar.push(text("Общая версия заменит личную").size(13).color(ui::c().muted));
                }
                if let Some(version) = shared {
                    bar = bar.push(text(format!("ASIS · №{version}")).size(13).color(ui::c().muted));
                    if checked {
                        bar = bar.push(crate::hint(self.button("Готово · Для всех", Action::Publish, true),
                            "Опубликовать проверенные метки. Сдвиг устройства останется личным."));
                    }
                } else if !busy || aligned {
                    bar = bar.push(crate::hint(self.button("Сохранить у всех", Action::Publish, true),
                        "Подтверждаю право на публикацию текста для всех слушателей ASIS"));
                }
            }
            bar.push(self.button(if admin && shared.is_some() && checked {"Закрыть без публикации"} else {"Готово"}, Action::Cancel, false))
        };
        container(buttons.spacing(9).align_y(Alignment::Center).wrap().vertical_spacing(6)).center_x(Length::Fill).into()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn repeated_cues_sorted_and_bad_rows_identified(){
        let raw="[00:01.123][00:10.456]Припев\n[00:04,20]Куплет";
        assert!(validate_times(raw).is_ok());
        let rows=api::parse_lrc(raw);
        assert_eq!(rows.len(),3);
        assert_eq!(rows[1],(Some(4.2),"Куплет".into()));
        assert!(validate_times("[00:01.00]A\n[00:66]B").unwrap_err().contains("Строка 2"));
        assert!(validate_times("[00:02.500]A\n[00:01.100]B").is_err());
    }

    #[test]
    fn cursor_timing_is_precise_and_bounded() {
        let mut d=Draft::new(Some("[00:00.500]Лес\n[00:02.500]Поле"));
        d.mark(1.,4.,Some(-50));
        assert!(d.content.text().starts_with("[00:00.450]Лес"));
        assert!(d.content.text().contains("[00:02.500]Поле"));
        d.mark(4.5,4.,None);
        assert!(d.content.text().starts_with("[00:00.450]Лес"));
        let (raw,cursor)=d.undo.take().unwrap();
        d.restore(&raw,cursor);
        assert!(d.content.text().starts_with("[00:00.500]Лес"));
    }

    #[test]
    fn publication_archives_only_the_unchanged_private_copy() {
        let root = std::env::temp_dir().join(format!("asis-publication-{}", std::process::id()));
        let path = storage(&root, "admin", "123");
        write(&path, "Личный текст").unwrap();
        let before = read(&path);
        write(&path, "Новая правка").unwrap();
        assert!(!archive_unchanged(&path, before.as_deref()));
        assert!(!archive_unchanged(&path, None));
        assert_eq!(read(&path).as_deref(), Some("Новая правка"));
        let mut state = State::default();
        state.bind(Some("admin".into()), Some("123".into()));
        state.saved = read(&path);
        let mut published = Publication { uid: "admin".into(), track: "123".into(), before, kept: true };
        published.apply(&mut state);
        assert_eq!(state.saved.as_deref(), Some("Новая правка"));
        published.before = state.saved.clone();
        assert!(archive_unchanged(&path, published.before.as_deref()));
        published.kept = false;
        published.apply(&mut state);
        assert!(state.saved.is_none());
        assert!(state.next_check.is_some());
        let reload = find_at(Some(&path), || Ok(Some(parse("[00:02.30]Подтверждённая строка").unwrap()))).unwrap();
        assert!(reload.raw.is_none() && reload.lyrics.unwrap().synced());
        let backup = backup_path(&path, "Новая правка");
        assert_eq!(read(&backup).as_deref(), Some("Новая правка"));
        remove(&backup).unwrap();
    }

    #[test]
    fn switching_track_rejects_late_publication_and_closes_review() {
        let mut state = State::default();
        state.bind(Some("user".into()), Some("song".into()));
        let rev = state.revision();
        let cancel = Arc::new(AtomicBool::new(false));
        state.review = true;
        state.posting = Some(cancel.clone());
        assert!(state.show_review());
        state.bind(Some("user".into()), Some("other".into()));
        assert!(cancel.load(Ordering::Acquire));
        assert!(!state.show_review());
        assert!(!state.accept(rev, Some("user"), Some("song")));
        assert!(!state.accept(rev, Some("user"), Some("other")));
    }

    #[test]
    fn raw_manual_breaks_are_not_modified_but_auto_words_are_grouped() {
        let raw = "Утро\nДождь\nВесна";
        assert_eq!(parse(raw).unwrap().lines.len(), 3);
        let automatic = find_at(None, || Ok(Some(parse(raw).unwrap()))).unwrap();
        assert_eq!(automatic.lyrics.unwrap().lines[0].1, "Утро Дождь Весна");
        let mut state = State::default();
        state.bind(Some("user".into()), Some("song".into()));
        state.failed = true;
        let old = state.revision();
        state.invalidate();
        assert!(!state.failed && !state.accept(old, Some("user"), Some("song")));
    }

    #[test]
    fn isolates_records_and_accounts_and_restores_auto() {
        let root = std::env::temp_dir().join(format!("asis-test-lyrics-{}", std::process::id()));
        let path = storage(&root, "A:../", "1:123");
        let account = storage(&root, "B", "1:123");
        let song = storage(&root, "A:../", "1:124");
        assert!(path.starts_with(&root) && path != account && path != song);
        assert!(read(&path).is_none());
        let draft = Draft::new(Some("пример"));
        drop(draft);
        assert!(read(&path).is_none());
        write(&path, "Первая строка").unwrap();
        assert!(read(&account).is_none() && read(&song).is_none());
        write(&path, "[00:02.30]Новая строка").unwrap();
        let data = find_at(Some(&path), || panic!("unexpected lookup")).unwrap();
        let lyrics = data.lyrics.unwrap();
        assert!(lyrics.view.is_none() && lyrics.synced());
        assert_eq!(lyrics.lines[0].1, "Новая строка");
        remove(&path).unwrap();
        let found = find_at(Some(&path), || Ok(Some(parse("Автоматически").unwrap()))).unwrap();
        assert!(found.raw.is_none());
        assert_eq!(found.lyrics.unwrap().lines[0].1,"Автоматически");
    }

    #[test]
    fn ignores_clipboard_after_typing_or_cancellation_or_change() {
        let mut state = State::default();
        state.bind(Some("user".into()), Some("song".into()));
        let rev = state.revision();
        assert!(state.accept(rev, Some("user"), Some("song")));
        assert!(!state.accept(rev, Some("other"), Some("song")));
        assert!(!state.accept(rev, Some("user"), Some("different")));
        let mut draft = Draft::new(None);
        draft.edit(text_editor::Action::Edit(text_editor::Edit::Insert('я')));
        draft.clipboard(Some("Прежний текст".into()));
        assert_eq!(draft.content.text(), "я");
        state.draft=Some(draft);
        assert!(state.cancel());
        assert!(!state.accept(rev, Some("user"), Some("song")));
        let rev = state.revision();
        state.bind(Some("user".into()), Some("another".into()));
        state.bind(Some("user".into()), Some("song".into()));
        assert!(!state.accept(rev, Some("user"), Some("song")));
    }

    #[test]
    fn preview_lrc_and_empty_clipboard() {
        let mut draft = Draft::new(None);
        draft.clipboard(Some("\u{feff}тест\r\nвторая\rпоследняя".into()));
        assert_eq!(normalize(&draft.content.text()).unwrap(), "тест\nвторая\nпоследняя");
        assert!(parse("  \n\t ").is_err() && normalize(&"a".repeat(MAX_BYTES+1)).is_err());
        let mut empty = Draft::new(None);
        empty.clipboard(None);
        assert!(empty.content.is_empty() && !empty.note.is_empty());
        assert!(!parse("[NaN:00.1]x").unwrap().synced());
        assert!(!format!("{:?}",Action::Clipboard(Some("секрет".into()))).contains("секрет"));
    }
}
