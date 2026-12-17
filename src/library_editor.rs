//! Native Windows publishing flow. The target is the selected edition, never the
//! now-playing track at the time a file/network operation completes.
use super::*;
use crate::library_mp3::{self, Checked};
use crate::studio_grant::library_api::{self, Command, Edition, Job, Reply};
use iced::widget::column;
use std::sync::atomic::{AtomicBool, AtomicUsize};

#[derive(Clone)]
pub(super) enum Action {
    Open(Option<Track>),
    Query(String),
    Search,
    Select(Track),
    Change,
    File,
    Picture,
    ClearPicture,
    Time(String),
    Preview,
    Rights,
    History,
    Ask(bool),
    Confirm,
    Cancel,
    Done(u64, Result<Outcome, String>),
}
#[derive(Clone)]
pub(super) enum Outcome {
    Found(Vec<Track>),
    File(Option<Arc<Checked>>),
    Audio(rodio::buffer::SamplesBuffer),
    Remote(Reply, Option<api::Card>),
    Picture(Option<Picture>),
}
impl std::fmt::Debug for Action {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("LibraryEditor")
    }
}
fn msg(a: Action) -> Message {
    Message::Library(Box::new(a))
}
pub(super) fn open(t: Option<Track>) -> Message {
    msg(Action::Open(t))
}

#[derive(Clone, Copy, PartialEq)]
enum Busy {
    Search,
    File,
    Picture,
    Preview,
    History,
    Publish,
    Revoke,
}
#[derive(Clone)]
pub(super) struct Picture {
    bytes: Arc<[u8]>,
    preview: image::Handle,
    hash: String,
}
impl Picture {
    fn read(path: &std::path::Path) -> Result<Self, String> {
        let bytes = personal_song::picture(path)?;
        if !(128..=2_097_152).contains(&bytes.len()) {
            return Err("После обработки обложка больше 2 МБ. Выберите другую.".into());
        }
        let preview = decoded(&bytes).ok_or("Не удалось открыть обложку")?;
        Ok(Self {
            preview,
            hash: library::checksum(&bytes),
            bytes: bytes.into(),
        })
    }
}
#[derive(Default)]
pub struct Editor {
    owner: String,
    grant: String,
    query: String,
    found: Vec<Track>,
    selected: Option<Track>,
    file: Option<Arc<Checked>>,
    picture: Option<Picture>,
    album_art: Option<String>,
    use_album: bool,
    stamp: String,
    rights: bool,
    confirm: Option<bool>,
    revision: u64,
    history: Vec<String>,
    note: String,
    serial: u64,
    busy: Option<Busy>,
    progress: Arc<AtomicUsize>,
    cancelled: Arc<AtomicBool>,
    preview: bool,
}
impl Drop for Editor {
    fn drop(&mut self) {
        self.cancelled.store(true, Ordering::Release)
    }
}
fn stamp_ms(raw: &str) -> Option<u64> {
    let s = raw.trim().replace(',', ".");
    let (min, seconds) = match s.split_once(':') {
        Some((a, b)) if !a.is_empty() && a.bytes().all(|c| c.is_ascii_digit()) => {
            (a.parse::<u64>().ok()?, b)
        }
        Some(_) => return None,
        None => (0, s.as_str()),
    };
    if !seconds.bytes().all(|c| c.is_ascii_digit() || c == b'.') {
        return None;
    }
    let secs = seconds.parse::<f64>().ok()?;
    if !secs.is_finite() || secs >= 43200. || min >= 720 || (s.contains(':') && secs >= 60.) {
        return None;
    }
    Some(min * 60_000 + (secs * 1000.).round() as u64)
}
fn find(q: &str, token: &str) -> Result<Vec<Track>, String> {
    let by_id = if q.bytes().all(|b| b.is_ascii_digit()) {
        Some(q.to_owned())
    } else if let Some(api::Link::Track(id)) = api::parse_link(q) {
        Some(id)
    } else {
        None
    };
    let mut tracks = if let Some(id) = by_id {
        if id.len() > 10 || id.starts_with('0') || !id.bytes().all(|b| b.is_ascii_digit()) {
            return Err("Проверьте ID трека".into());
        }
        let album = q
            .split_once("/album/")
            .and_then(|(_, tail)| tail.split_once("/track/").map(|p| p.0));
        api::tracks_by_ids(std::slice::from_ref(&id), token).map(|items| {
            items
                .into_iter()
                .filter(|t| t.id == id && album.is_none_or(|a| t.album.as_deref() == Some(a)))
                .collect()
        })
    } else {
        api::search(q, token)
    }
    .map_err(|_| "Не удалось загрузить треки. Проверьте соединение и аккаунт.")?;
    library::merge(q, &mut tracks);
    Ok(tracks
        .into_iter()
        .filter(|t| Edition::new(t).is_some())
        .take(40)
        .collect())
}
impl Editor {
    pub fn posting(&self) -> bool {
        matches!(self.busy, Some(Busy::Publish | Busy::Revoke))
    }
    fn select(&mut self, track: Track, at: Duration) {
        self.album_art = Edition::new(&track).and_then(|e| e.cover);
        self.use_album = false;
        self.picture = None;
        self.selected = Some(track);
        self.file = None;
        self.rights = false;
        self.confirm = None;
        self.revision = 0;
        self.history.clear();
        self.note.clear();
        self.stamp = clock(at);
    }
    fn work(
        &mut self,
        kind: Busy,
        work: impl FnOnce() -> Result<Outcome, String> + Send + 'static,
    ) -> Task<Message> {
        self.serial = random_seed();
        let serial = self.serial;
        self.busy = Some(kind);
        self.note.clear();
        Task::perform(background(work), move |r| msg(Action::Done(serial, r)))
    }
    fn current_art(&self) -> Option<String> {
        let t = self.selected.as_ref()?;
        let existing = library::item(&t.id)
            .filter(|i| i.album == t.album.as_deref().unwrap_or("0"))
            .and_then(|i| i.cover);
        if !self.use_album
            && existing
                .as_deref()
                .and_then(library::picture_hash)
                .is_some()
        {
            return existing;
        }
        self.album_art.clone().or(existing)
    }
    fn can_publish(&self) -> bool {
        let Some(ed) = self.selected.as_ref().and_then(Edition::new) else {
            return false;
        };
        let art = self.current_art();
        self.rights
            && (ed.album != "0"
                || self.picture.is_some()
                || art.as_deref().and_then(library::picture_hash).is_some())
            && self.revision > 0
            && self
                .file
                .as_ref()
                .is_some_and(|f| f.ms.abs_diff(ed.duration) <= 2500)
            && stamp_ms(&self.stamp).is_some_and(|s| s <= ed.duration)
            && library::item(&ed.id).is_none_or(|item| {
                item.album == ed.album
                    && (self.file.as_ref().is_some_and(|f| f.hash != item.pin.hash)
                        || self.picture.as_ref().map_or_else(
                            || art != item.cover,
                            |p| {
                                item.cover.as_deref().and_then(library::picture_hash)
                                    != Some(p.hash.as_str())
                            },
                        )
                        || (!ed.release.is_empty() && ed.release != item.release))
            })
    }
    fn can_revoke(&self) -> bool {
        self.revision > 0
            && self
                .selected
                .as_ref()
                .and_then(Edition::new)
                .is_some_and(|e| library::item(&e.id).is_some_and(|i| i.album == e.album))
    }
    fn remote(&mut self, action: Busy, token: Option<String>) -> Task<Message> {
        let Some(mut edition) = self.selected.as_ref().and_then(Edition::new) else {
            return Task::none();
        };
        let command = match action {
            Busy::History => Command::History,
            Busy::Publish if self.can_publish() => {
                Command::Upload(self.file.as_ref().unwrap().clone())
            }
            Busy::Revoke if self.can_revoke() => Command::Revoke,
            _ => return Task::none(),
        };
        self.progress.store(0, Ordering::Relaxed);
        let lookup = action == Busy::History
            && edition.album != "0"
            && (self.album_art.is_none() || edition.release.is_empty());
        let album = edition.album.clone();
        edition.cover = self
            .current_art()
            .and_then(|url| library::album_cover(&album, &url));
        let job = Job {
            picture: self.picture.as_ref().map(|p| p.bytes.clone()),
            edition,
            version: self.revision,
            stamp: stamp_ms(&self.stamp).unwrap_or_default(),
            command,
            progress: self.progress.clone(),
            cancelled: self.cancelled.clone(),
        };
        let (uid, grant) = (self.owner.clone(), self.grant.clone());
        self.work(action, move || {
            let reply = library_api::run(&uid, &grant, job)?;
            let card = token.filter(|_| lookup).and_then(|token| {
                api::albums_by_ids(std::slice::from_ref(&album), &token)
                    .ok()?
                    .into_iter()
                    .map(|p| p.0)
                    .find(|card| card.id == album)
            });
            Ok(Outcome::Remote(reply, card))
        })
    }
    fn status(&self) -> String {
        match self.busy {
            None => self.note.clone(),
            Some(Busy::Search) => "Ищем в Яндекс Музыке…".into(),
            Some(Busy::History) => "Проверяем библиотеку…".into(),
            Some(Busy::File) => "Выберите MP3. ASIS проверит звук и длительность.".into(),
            Some(Busy::Picture) => "Готовим обложку…".into(),
            Some(Busy::Preview) => "Готовим фрагмент…".into(),
            Some(Busy::Revoke) => "Возвращаем предыдущую версию…".into(),
            Some(Busy::Publish) => {
                let bytes = self.file.as_ref().map_or(1, |f| f.bytes.len().max(1))
                    + self.picture.as_ref().map_or(0, |p| p.bytes.len());
                let done = self.progress.load(Ordering::Relaxed);
                if done >= bytes {
                    "Файл отправлен. Ждём подтверждения GitHub…".into()
                } else {
                    format!("Публикация · {}%", done * 100 / bytes)
                }
            }
        }
    }
}

impl App {
    pub(super) fn close_library(&mut self) -> Task<Message> {
        if let Some(e) = self.studio.editor.as_mut() {
            if e.posting() {
                return Task::none();
            }
            if e.confirm.take().is_some() {
                return Task::none();
            }
            if e.preview {
                if let Some(p) = &self.player {
                    p.end_reference()
                }
            }
        }
        self.studio.editor = None;
        self.dialog = None;
        Task::none()
    }
    pub(super) fn library_action(&mut self, a: Action) -> Task<Message> {
        let (Some(uid), Some(grant)) = (self.uid.as_ref(), self.studio.admin_stamp()) else {
            return Task::none();
        };
        if let Action::Open(t) = a {
            if self.dialog.is_some() {
                return Task::none();
            }
            let mut editor = Editor::default();
            editor.owner = uid.clone();
            editor.grant = grant.to_owned();
            self.studio.editor = Some(editor);
            self.menu = None;
            self.page_menu = None;
            self.pin_menu = None;
            self.dialog = Some(Dialog::Library);
            if let Some(t) = t {
                return self.library_action(Action::Select(t));
            }
            return operation::focus(Id::new("library-query"));
        }
        if self.dialog != Some(Dialog::Library) {
            return Task::none();
        }
        let token = self.token();
        let current = self.current_track().map(|t| (&t.id, &t.album));
        let offset = match &a {
            Action::Select(t) if current == Some((&t.id, &t.album)) => {
                self.position.min(t.duration)
            }
            _ => Duration::ZERO,
        };
        let Some(e) = self.studio.editor.as_ref() else {
            return Task::none();
        };
        if e.owner != *uid || e.grant != grant {
            return Task::none();
        }
        if e.busy.is_some() && !matches!(a, Action::Done(..)) {
            return Task::none();
        }
        if e.confirm.is_some() && !matches!(a, Action::Confirm | Action::Cancel) {
            return Task::none();
        }
        let e = self.studio.editor.as_mut().unwrap();
        if e.preview
            && matches!(
                a,
                Action::Select(_)
                    | Action::Picture
                    | Action::ClearPicture
                    | Action::File
                    | Action::Change
                    | Action::Ask(_)
                    | Action::Time(_)
            )
        {
            if let Some(p) = &self.player {
                p.end_reference()
            }
            e.preview = false;
        }
        match a {
            Action::Query(s) => {
                e.query = s.chars().take(400).collect();
                e.found.clear();
                e.note.clear();
            }
            Action::Search => {
                let Some(token) = token else {
                    return Task::none();
                };
                let q = e.query.trim().to_string();
                if q.is_empty() {
                    return Task::none();
                }
                e.found.clear();
                return e.work(Busy::Search, move || find(&q, &token).map(Outcome::Found));
            }
            Action::Select(track) => {
                if Edition::new(&track).is_none() {
                    return Task::none();
                }
                e.select(track, offset);
                return e.remote(Busy::History, token);
            }
            Action::Change => {
                e.selected = None;
                e.picture = None;
                e.album_art = None;
                e.use_album = false;
                e.rights = false;
                e.file = None;
                e.note.clear();
                e.revision = 0;
                return operation::focus(Id::new("library-query"));
            }
            Action::Picture if e.selected.is_some() => {
                let hwnd = self.hwnd;
                e.rights = false;
                return e.work(Busy::Picture, move || {
                    pick::song_cover(hwnd)
                        .as_deref()
                        .map(Picture::read)
                        .transpose()
                        .map(Outcome::Picture)
                });
            }
            Action::ClearPicture if e.selected.is_some() => {
                if e.picture.take().is_none() {
                    e.use_album = !e.use_album;
                }
                e.rights = false;
                e.note.clear();
            }
            Action::File if e.selected.is_some() => {
                let hwnd = self.hwnd;
                e.rights = false;
                return e.work(Busy::File, move || {
                    let selected = pick::library_mp3(hwnd);
                    selected
                        .as_deref()
                        .map(library_mp3::read)
                        .transpose()
                        .map(|f| Outcome::File(f.map(Arc::new)))
                });
            }
            Action::Time(s) => {
                e.stamp = s.chars().take(14).collect();
                e.rights = false;
            }
            Action::Preview => {
                if e.preview && self.player.as_ref().is_some_and(Player::reference_playing) {
                    self.player.as_ref().unwrap().end_reference();
                    e.preview = false;
                    return Task::none();
                }
                let Some(file) = e.file.clone() else {
                    return Task::none();
                };
                let Some(stamp) = stamp_ms(&e.stamp).filter(|s| *s <= file.ms) else {
                    e.note = "Проверьте отметку в файле".into();
                    return Task::none();
                };
                return e.work(Busy::Preview, move || {
                    library_mp3::preview(&file, stamp).map(Outcome::Audio)
                });
            }
            Action::Rights if e.file.is_some() => e.rights = !e.rights,
            Action::History => return e.remote(Busy::History, token),
            Action::Ask(add) if if add { e.can_publish() } else { e.can_revoke() } => {
                e.note.clear();
                e.confirm = Some(add)
            }
            Action::Cancel => e.confirm = None,
            Action::Confirm => {
                if let Some(add) = e.confirm.take() {
                    return e.remote(if add { Busy::Publish } else { Busy::Revoke }, token);
                }
            }
            Action::Done(id, result) if e.serial == id && e.busy.is_some() => {
                let kind = e.busy.take().unwrap();
                match result {
                    Err(err) => {
                        if matches!(kind, Busy::Publish | Busy::History | Busy::Revoke) {
                            e.revision = 0;
                            e.rights = false;
                        }
                        e.note = err;
                    }
                    Ok(Outcome::Found(list)) => {
                        if list.is_empty() {
                            e.note="Нет подходящего издания. Проверьте запрос или вставьте ссылку на трек.".into()
                        }
                        e.found = list;
                        let jobs = e
                            .found
                            .iter()
                            .filter_map(|t| Some((t.id.clone(), t.cover.clone()?)))
                            .collect();
                        return self.fetch_cover_jobs(jobs, "200x200");
                    }
                    Ok(Outcome::Picture(p)) => {
                        if let Some(p) = p {
                            e.picture = Some(p);
                            e.rights = false;
                        }
                    }
                    Ok(Outcome::File(Some(file))) => {
                        e.file = Some(file);
                        e.rights = false;
                        if e.revision == 0 {
                            e.note = "Обновите историю перед публикацией.".into()
                        }
                    }
                    Ok(Outcome::File(None)) => {}
                    Ok(Outcome::Audio(audio)) => {
                        if self.starting || self.player.is_none() {
                            e.note = "Дождитесь подключения плеера".into();
                            return Task::none();
                        }
                        e.preview = true;
                        self.studio.online.stop();
                        self.studio.playing = None;
                        if self.active && self.is_playing() {
                            let _ = self.handle(Message::Toggle);
                        }
                        if let Some(p) = &self.player {
                            p.play_excerpt(audio, if self.muted { 0. } else { self.volume });
                        }
                    }
                    Ok(Outcome::Remote(reply, card)) => {
                        if let (Some(t), Some(card)) = (&mut e.selected, card) {
                            if t.album.as_ref() == Some(&card.id) {
                                if !card.title.is_empty() {
                                    t.album_title = card.title;
                                }
                                if let Some(art) = card
                                    .cover
                                    .and_then(|uri| library::album_cover(&card.id, &uri))
                                {
                                    e.album_art = Some(art)
                                }
                            }
                        }
                        e.rights = false;
                        match reply {
                            Reply::History(version, list) => {
                                e.revision = version;
                                e.history = list;
                            }
                            Reply::Published(version, duplicate, checked) => {
                                e.revision = 0;
                                e.history.clear();
                                e.note = if !checked {
                                    format!("Сервер принял файл · №{version}. Обновите историю для сверки каталога.")
                                } else if duplicate {
                                    "Этот MP3 уже есть в библиотеке.".into()
                                } else {
                                    format!("Опубликовано · каталог №{version}. Запись доступна со следующего запуска трека.")
                                };
                            }
                            Reply::Revoked(version, checked) => {
                                e.revision = 0;
                                e.history.clear();
                                e.note = if checked {
                                    format!("Замена отозвана · каталог №{version}")
                                } else {
                                    "Сервер принял отзыв. Обновите историю.".into()
                                };
                            }
                        }
                        if let Some(t) = &e.selected {
                            let mut jobs = Vec::new();
                            if let Some(art) = e.current_art() {
                                jobs.push((format!("library-preview:{art}"), art));
                            }
                            if let Some(art) = &e.album_art {
                                jobs.push((format!("library-preview:{art}"), art.clone()));
                            }
                            if kind != Busy::History {
                                self.covers.remove(&t.id);
                                self.covers.remove(&format!("{WAVE_BIG}{}", t.id));
                                self.search_cache.clear();
                            }
                            if let Some(art) = e.current_art().or_else(|| t.cover.clone()) {
                                jobs.push((t.id.clone(), art));
                            }
                            return self.fetch_cover_jobs(jobs, "300x300");
                        }
                    }
                }
            }
            _ => {}
        }
        Task::none()
    }
}

fn pill<'a>(name: &'static str, a: Action, enabled: bool, accent: bool) -> Element<'a, Message> {
    let b = button(text(name).size(14).font(ui::font_medium()))
        .padding([10, 15])
        .on_press_maybe(enabled.then(|| msg(a)));
    if accent && enabled {
        b.style(ui::accent).into()
    } else {
        b.style(ui::secondary).into()
    }
}
impl App {
    fn edition_tile<'a>(&'a self, t: &'a Track, select: bool) -> Element<'a, Message> {
        let colors = ui::c();
        let album = if t.album.is_none() {
            "Без альбома"
        } else if t.album_title.is_empty() {
            "Альбом"
        } else {
            t.album_title.as_str()
        };
        let lines = column![
            text(&t.title)
                .font(ui::font_medium())
                .size(17)
                .color(colors.text),
            text(format!("{} · {}", t.artists, album))
                .size(14)
                .color(colors.muted),
            text(format!(
                "{}   ·   Трек {}{}",
                clock(t.duration),
                t.id,
                t.album
                    .as_ref()
                    .map(|id| format!("   ·   Альбом {id}"))
                    .unwrap_or_default()
            ))
            .size(12)
            .color(colors.muted)
        ]
        .width(Length::Fill)
        .spacing(3);
        let line = row![self.cover(t, 58.), lines]
            .spacing(12)
            .align_y(Alignment::Center);
        if select {
            button(line.push(ui::icon(ui::PLUS, 18., colors.accent)))
                .padding(9)
                .width(Length::Fill)
                .on_press(msg(Action::Select(t.clone())))
                .style(ui::row)
                .into()
        } else {
            line.into()
        }
    }

    pub(super) fn view_library(&self) -> Element<'_, Message> {
        let Some(e) = self.studio.editor.as_ref().filter(|_| self.studio.admin()) else {
            return Space::new().into();
        };
        let alpha = self.dialog_fade.shown();
        let (width, height) = *WINDOW.lock().unwrap();
        let colors = ui::c();
        let idle = e.busy.is_none();
        let header = row![
            ui::icon(ui::UPLOAD, 23., colors.accent),
            text("Библиотека ASIS")
                .size(23)
                .font(ui::font_headline())
                .color(colors.text)
                .width(Length::Fill),
            button(ui::icon(ui::CLOSE, 20., colors.muted))
                .padding(7)
                .style(ui::ghost)
                .on_press_maybe((!e.posting()).then_some(Message::MenuClose))
        ]
        .spacing(12)
        .align_y(Alignment::Center);
        let mut body = column![].spacing(12);
        if let Some(t) = e.selected.as_ref() {
            body = body.push(self.edition_tile(t, false));
            if e.confirm != Some(false) {
                let art = e.current_art();
                let custom = art.as_deref().and_then(library::picture_hash).is_some();
                let handle = e.picture.as_ref().map(|p| p.preview.clone()).or_else(|| {
                    art.as_ref()
                        .and_then(|uri| self.covers.get(&format!("library-preview:{uri}")).cloned())
                });
                let label = if e.picture.is_some() {
                    "Своя обложка · будет опубликована с MP3"
                } else if custom {
                    "Обложка из библиотеки ASIS"
                } else if art.is_some() {
                    "Обложка альбома"
                } else if t.album.is_none() {
                    "Без альбома нужна своя обложка"
                } else {
                    "Обложка не найдена. Выберите изображение."
                };
                let mut info = column![text(label).size(14).color(colors.muted)]
                    .width(Length::Fill)
                    .spacing(6);
                if e.confirm.is_none() {
                    let mut controls = row![pill(
                        if e.picture.is_some() {
                            "Другая обложка"
                        } else {
                            "Выбрать обложку"
                        },
                        Action::Picture,
                        idle,
                        false
                    )]
                    .spacing(6);
                    if e.picture.is_some() {
                        controls = controls.push(pill("Убрать", Action::ClearPicture, idle, false));
                    } else if custom && e.album_art.is_some() {
                        controls =
                            controls.push(pill("Из альбома", Action::ClearPicture, idle, false));
                    } else if e.use_album {
                        controls =
                            controls.push(pill("Из библиотеки", Action::ClearPicture, idle, false));
                    }
                    info = info.push(controls.wrap().vertical_spacing(6));
                }
                let mut art_row = row![].align_y(Alignment::Center).spacing(10);
                if let Some(h) = handle {
                    art_row = art_row.push(image(h).width(78).height(78).border_radius(8));
                }
                body = body.push(art_row.push(info));
            }
            if let Some(add) = e.confirm {
                let title = if add {
                    "Опубликовать запись для всех?"
                } else {
                    "Отозвать замену?"
                };
                body = body.push(
                    text(title)
                        .font(ui::font_headline())
                        .size(20)
                        .color(colors.text),
                );
                if add {
                    if let Some(f) = e.file.as_ref() {
                        body = body.push(
                            text(format!(
                                "{} · MP3 · {}",
                                f.name,
                                clock(Duration::from_millis(f.ms))
                            ))
                            .color(colors.accent),
                        );
                    }
                    body=body.push(text("MP3 с тегами и выбранная обложка будут доступны всем на GitHub. Отзыв меняет каталог, но не удаляет ранее скачанные копии.").size(14).color(colors.muted));
                } else {
                    body = body.push(
                        text("В каталог вернётся предыдущая версия или исходная запись сервиса.")
                            .size(14)
                            .color(colors.muted),
                    );
                }
                body = body.push(
                    row![
                        pill("Назад", Action::Cancel, true, false),
                        pill(
                            if add {
                                "Опубликовать для всех"
                            } else {
                                "Отозвать замену"
                            },
                            Action::Confirm,
                            true,
                            true
                        )
                    ]
                    .spacing(8)
                    .wrap(),
                );
            } else {
                let item = library::item(&t.id);
                let matched = item
                    .as_ref()
                    .is_some_and(|i| i.album == t.album.as_deref().unwrap_or("0"));
                let mut controls = row![
                    pill("Сменить трек", Action::Change, idle, false),
                    pill(
                        if e.file.is_some() {
                            "Другой MP3"
                        } else {
                            "Выбрать MP3"
                        },
                        Action::File,
                        idle,
                        e.file.is_none()
                    )
                ]
                .spacing(8);
                if matched {
                    controls = controls.push(pill(
                        "Отозвать",
                        Action::Ask(false),
                        idle && e.can_revoke(),
                        false,
                    ));
                }
                body = body.push(controls.wrap().vertical_spacing(6));
                if let Some(i) = item.as_ref() {
                    let note = if !matched {
                        "Для этого ID уже выбрано другое издание."
                    } else if e.file.as_ref().is_some_and(|f| f.hash == i.pin.hash) {
                        "Этот MP3 уже в библиотеке. Обложку можно изменить."
                    } else {
                        "В библиотеке уже есть версия этой песни."
                    };
                    body = body.push(text(note).size(14).color(colors.accent));
                }
                if let Some(f) = e.file.as_ref() {
                    let ms = t.duration.as_millis() as u64;
                    let diff = f.ms.abs_diff(ms);
                    let details = format!(
                        "MP3   ·   {:.2} МБ   ·   {}   ·   разница {:.2} с",
                        f.bytes.len() as f64 / 1048576.,
                        clock(Duration::from_millis(f.ms)),
                        diff as f64 / 1000.
                    );
                    body = body.push(
                        column![
                            text(&f.name)
                                .size(16)
                                .color(colors.text)
                                .font(ui::font_medium()),
                            text(details).size(14).color(if diff > 2500 {
                                colors.accent
                            } else {
                                colors.muted
                            })
                        ]
                        .spacing(4),
                    );
                    if diff > 2500 {
                        body = body.push(
                            text("Разница больше 2,5 с. Проверьте издание и выберите другой файл.")
                                .size(14)
                                .color(colors.accent),
                        );
                    }
                    let playing =
                        e.preview && self.player.as_ref().is_some_and(Player::reference_playing);
                    let position = stamp_ms(&e.stamp).is_some_and(|s| s <= ms && s <= f.ms);
                    let input = text_input("0:00", &e.stamp)
                        .style(ui::input)
                        .size(14)
                        .width(90)
                        .padding(9)
                        .on_input_maybe(idle.then_some(|s| msg(Action::Time(s))));
                    body = body.push(
                        row![
                            text("Момент").size(14).color(colors.muted),
                            input,
                            pill(
                                if playing {
                                    "Остановить"
                                } else {
                                    "Слушать MP3 · 15 с"
                                },
                                Action::Preview,
                                idle && position,
                                false
                            )
                        ]
                        .align_y(Alignment::Center)
                        .spacing(9)
                        .wrap()
                        .vertical_spacing(6),
                    );
                    if !position {
                        body = body.push(
                            text("Укажите время в пределах записи, например 1:12.")
                                .size(13)
                                .color(colors.accent),
                        )
                    }
                    if f.tagged {
                        body=body.push(text("В файле есть теги. Перед отправкой проверьте, нет ли в них личных данных.").size(13).color(colors.muted))
                    }
                    let check = row![
                        text(if e.rights { "✓" } else { "○" })
                            .size(21)
                            .color(colors.accent),
                        text("Могу опубликовать запись и обложку для всех")
                            .size(14)
                            .color(colors.text)
                    ]
                    .spacing(10)
                    .align_y(Alignment::Center);
                    body = body
                        .push(
                            button(check)
                                .padding([6, 4])
                                .style(ui::row)
                                .on_press_maybe(idle.then(|| msg(Action::Rights))),
                        )
                        .push(pill(
                            "Опубликовать для всех",
                            Action::Ask(true),
                            idle && position && e.can_publish(),
                            true,
                        ));
                } else {
                    body = body.push(
                        text("Выберите MP3 до 48 МБ. ASIS сверит длительность с этим изданием.")
                            .size(14)
                            .color(colors.muted),
                    );
                }
                let version = if e.revision > 0 {
                    format!("Каталог №{}", e.revision)
                } else {
                    String::new()
                };
                body = body.push(
                    row![
                        pill("Обновить историю", Action::History, idle, false),
                        text(version).size(13).color(colors.muted)
                    ]
                    .spacing(10)
                    .align_y(Alignment::Center),
                );
                for line in &e.history {
                    body = body.push(text(line).size(13).color(colors.muted))
                }
            }
        } else {
            body = body
                .push(
                    text("Выберите запись, к которой нужно привязать MP3")
                        .color(colors.muted)
                        .size(15),
                )
                .push(
                    row![
                        text_input("Трек, исполнитель, ID или ссылка", &e.query)
                            .id(Id::new("library-query"))
                            .on_input_maybe(idle.then_some(|s| msg(Action::Query(s))))
                            .on_submit(msg(Action::Search))
                            .style(ui::input)
                            .size(15)
                            .padding(11),
                        pill(
                            "Найти",
                            Action::Search,
                            idle && !e.query.trim().is_empty(),
                            true
                        )
                    ]
                    .spacing(10),
                );
            let current = self.current_track().filter(|t| Edition::new(t).is_some());
            if e.found.is_empty() && e.query.is_empty() {
                if let Some(t) = current {
                    body = body
                        .push(text("Сейчас играет").size(14).color(colors.accent))
                        .push(self.edition_tile(t, true))
                }
                let queue: Vec<_> = self
                    .queue
                    .iter()
                    .filter(|t| {
                        Edition::new(t).is_some() && current.is_none_or(|now| now.id != t.id)
                    })
                    .take(8)
                    .collect();
                if !queue.is_empty() {
                    body = body.push(text("Из очереди").size(14).color(colors.muted))
                }
                for t in queue {
                    body = body.push(self.edition_tile(t, true))
                }
            } else {
                for t in &e.found {
                    body = body.push(self.edition_tile(t, true))
                }
            }
        }
        let mut layout = column![
            header,
            container(ui::scroll(body.padding(Padding::ZERO.right(12))).style(ui::scroll_still))
                .max_height((height - caption::HEIGHT - 236.).clamp(128., 580.))
        ]
        .spacing(14);
        let status = e.status();
        if !status.is_empty() {
            layout = layout.push(text(status).size(14).color(colors.accent))
        }
        let panel = container(layout)
            .padding(22)
            .width((width - 40.).clamp(285., 670.))
            .style(ui::popover_faded(alpha));
        let card = reveal(panel)
            .scale(0.97 + alpha * 0.03, 0.5, 0.5)
            .shift(0., 9. * (1. - alpha));
        let dim = iced::Color::BLACK.scale_alpha(alpha * 0.68);
        let inside = mouse_area(card).on_press(Message::DialogInput(String::new()));
        reveal(
            mouse_area(
                container(inside)
                    .center(Length::Fill)
                    .style(move |_| container::Style::default().background(dim)),
            )
            .on_press(Message::MenuClose),
        )
        .inert(!self.dialog_fade.live)
        .into()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn sample() -> Track {
        Track {
            id: "12345".into(),
            album: Some("88".into()),
            duration: Duration::from_secs(60),
            ..Default::default()
        }
    }
    #[test]
    fn artwork_consent_and_same_mp3() {
        let mut e = Editor::default();
        let picture = Picture::read(std::path::Path::new("assets/tune.png")).unwrap();
        assert!(picture.bytes.starts_with(&[255, 216]) && picture.bytes.ends_with(&[255, 217]));
        assert!(Picture::read(std::path::Path::new("Cargo.toml")).is_err());
        let audio = |ms, hash| {
            Arc::new(Checked {
                name: "test".into(),
                bytes: Arc::from([0; 1024]),
                hash,
                ms,
                tagged: false,
            })
        };
        e.select(
            Track {
                album: None,
                ..sample()
            },
            Duration::ZERO,
        );
        e.revision = 1;
        e.file = Some(audio(60000, "file".into()));
        e.rights = true;
        assert!(!e.can_publish());
        e.picture = Some(picture.clone());
        assert!(e.can_publish());
        let t = api::catalog_track(library::NOW).unwrap();
        let item = library::item(&t.id).unwrap();
        e.select(t, Duration::ZERO);
        assert!(e.picture.is_none() && !e.rights);
        assert!(e.current_art().is_some());
        e.file = Some(audio(item.ms, item.pin.hash));
        e.revision = 4;
        e.rights = true;
        e.picture = Some(picture);
        assert!(e.can_publish());
    }
    #[test]
    fn stamp_boundaries() {
        assert_eq!(stamp_ms("1:12,34"), Some(72340));
        assert_eq!(stamp_ms("19"), Some(19000));
        for bad in ["NaN", "1:60", "-4", "99:99", "1:2:3", "", "1e35"] {
            assert_eq!(stamp_ms(bad), None)
        }
    }
    #[test]
    fn edition_change_forgets_consent_and_bytes() {
        let mut e = Editor::default();
        e.select(sample(), Duration::from_secs(19));
        let file = |ms| {
            Arc::new(Checked {
                name: "private".into(),
                bytes: Arc::from([0; 1024]),
                hash: String::new(),
                ms,
                tagged: false,
            })
        };
        e.file = Some(file(62000));
        assert!(!e.can_publish());
        e.rights = true;
        assert!(!e.can_publish());
        e.revision = 1;
        assert!(e.can_publish());
        e.file = Some(file(62501));
        assert!(!e.can_publish());
        e.file = Some(file(62000));
        e.stamp = "1:01".into();
        assert!(!e.can_publish());
        e.select(
            Track {
                id: "23456".into(),
                ..sample()
            },
            Duration::ZERO,
        );
        assert!(!e.can_publish() && !e.rights && e.file.is_none() && e.revision == 0);
        assert!(!format!("{:?}", msg(Action::Query("private".into()))).contains("private"));
    }
}
