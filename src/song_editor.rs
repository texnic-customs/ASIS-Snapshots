//! Desktop editor for audio kept inside the active ASIS profile.
//! Disk work, artwork processing and catalogue lookups never run in view().
use super::*;
use crate::personal_song::{self as files, Draft};
use iced::widget::{text_editor,column};
use std::path::{Path, PathBuf};

#[path = "song_batch.rs"]
pub(crate) mod batch;

const LIBRARY_PAGE: usize = 36;

#[derive(Default)]
struct Browse {
    filter: String,
    page: usize,
    // Unfiltered pages address the source list directly. Recompute filtered
    // indexes on edits or refresh, never for individual animation frames.
    matches: Option<Vec<usize>>,
}

#[derive(Default)]
pub(super) struct State {
    owner: String,
    tracks: Vec<Track>,
    mp3: HashSet<String>,
    generation: u64,
    request: u64,
    form: Option<Form>,
    batch: batch::State,
    browse: Browse,
}

#[derive(Default)]
struct Form {
    draft: Draft,
    words: text_editor::Content,
    cover: Option<image::Handle>,
    duration: Duration,
    candidates: Vec<Card>,
    cloud: bool,
    dirty: bool,
    prompt: Option<Prompt>,
    waiting: Option<&'static str>,
    note: String,
}

enum Prompt {
    Discard,
    Remove,
    Lyrics(String),
}

#[derive(Clone, Copy)]
pub(super) enum Pick { Song, Cover, Text }

#[derive(Clone)]
pub(super) enum Action {
    Batch(Box<batch::Command>),
    BrowseFilter(String),
    BrowsePage(usize),
    New(Option<(String, String)>),
    Library,
    Loaded(String, u64, Vec<Track>, HashSet<String>),
    Open(String),
    Play(String),
    Upload(String),
    Title(String),
    Artist(String),
    Select(Card),
    Search,
    Lyrics(text_editor::Action),
    Online,
    Genius,
    Cloud,
    File(Pick),
    ClearCover,
    Save,
    Delete,
    Answer(bool),
    Done(u64, String, Result<Reply, String>),
}

// Keep paths, titles, draft words and artwork out of diagnostic messages.
impl std::fmt::Debug for Action {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result { f.write_str("SongEditor") }
}

#[derive(Clone)]
pub(super) enum Reply {
    Cancel,
    Opened(Draft, Duration),
    Audio(PathBuf, String, String, Duration),
    Image(Vec<u8>),
    Words(String),
    Artists(Vec<Card>),
    Saved(Track, Option<PathBuf>, bool),
    Removed(String),
    Send(PathBuf),
}

fn msg(action: Action) -> Message { Message::Song(Box::new(action)) }
pub(super) fn new(artist: Option<(String, String)>) -> Message { msg(Action::New(artist)) }
pub(super) fn edit(id: &str) -> Message { msg(Action::Open(id.into())) }
pub(super) fn upload(id: &str) -> Message { msg(Action::Upload(id.into())) }

fn mp3(path: &Path) -> bool {
    path.extension().is_some_and(|ext| ext.eq_ignore_ascii_case("mp3"))
}

fn pick_file(owner: Option<isize>, kind: Pick) -> Result<Reply, String> {
    let path = match kind {
        Pick::Song => pick::song(owner),
        Pick::Cover => pick::song_cover(owner),
        Pick::Text => pick::song_text(owner),
    };
    let Some(path) = path else { return Ok(Reply::Cancel) };
    match kind {
        Pick::Song => {
            let (title, artist, duration) = files::probe(&path)?;
            Ok(Reply::Audio(path, title, artist, duration))
        }
        Pick::Cover => files::picture(&path).map(Reply::Image),
        Pick::Text => files::text(&path).map(Reply::Words),
    }
}

pub(super) fn play_local(player: &Player, generation: u64, track: &Track, owner: Option<&str>, quality: Quality) -> Result<api::Sound,String> {
    let missing = "Не удалось открыть личную запись в этом профиле";
    let uid = owner.ok_or(missing)?;
    let (path, codec, mut sound) = files::playback(uid, &track.id).ok_or(missing)?;
    if quality == Quality::OnlyFlac && !hires::flac(&codec) { return Err(hires::NO_FLAC.into()); }
    player.play_file_for(generation, Some(track), false, &path, &codec)?;
    sound.label.push_str(" · на компьютере");
    Ok(sound)
}

fn belongs(track: &Track, id: &str) -> bool {
    !id.is_empty() && track.artist_list.iter().any(|(_, artist)| artist == id)
}

impl State {
    pub(super) fn mp3(&self, id: &str) -> bool { self.mp3.contains(id) }

    fn filter_library(&mut self, query: String) {
        let words = search_words(&query);
        let matches = (!words.is_empty()).then(|| self.tracks.iter().enumerate().filter_map(|(i,t)| {
            let hay = search_words(&format!("{} {}", t.artists, t.title)).join(" ");
            words.iter().all(|word| hay.contains(word)).then_some(i)
        }).collect());
        self.browse = Browse { filter:query, page:0, matches };
    }

    fn library_count(&self) -> usize {
        self.browse.matches.as_ref().map_or(self.tracks.len(),Vec::len)
    }

    fn library_page(&self) -> impl Iterator<Item=&Track> {
        let start = self.browse.page * LIBRARY_PAGE;
        (start..self.library_count().min(start+LIBRARY_PAGE)).filter_map(move |i| {
            let index = match self.browse.matches.as_ref() { Some(rows) => *rows.get(i)?, None => i };
            self.tracks.get(index)
        })
    }

    fn results<'a>(&'a self, query: &str) -> impl Iterator<Item=&'a Track> {
        let words = search_words(query);
        self.tracks.iter().filter(move |t| {
            if words.is_empty() { return false; }
            let hay = search_words(&format!("{} {}", t.artists, t.title)).join(" ");
            words.iter().all(|word| hay.contains(word))
        })
    }

    pub(super) fn matches(&self, query: &str) -> bool { self.results(query).next().is_some() }
    pub(super) fn merge_results(&self, query: &str, list: &mut Vec<Track>) {
        list.retain(|t| !files::is_local(&t.id));
        list.splice(0..0, self.results(query).cloned());
    }

    fn merge_artist(&self, id: &str, list: &mut Vec<Track>) {
        list.retain(|t| !files::is_local(&t.id));
        list.splice(0..0, self.tracks.iter().filter(|t| belongs(t, id)).cloned());
    }

    pub(super) fn attach_artist(&self, page: &mut Option<Artist>) {
        if let Some(page) = page {
            self.merge_artist(&page.id, &mut page.popular);
        }
    }

    pub(super) fn attach_all(&self, list: &Option<Playlist>, rows: &mut Vec<Track>) {
        if let Some(list) = list.as_ref().filter(|p| p.source == Source::Artist) {
            self.merge_artist(&list.kind, rows);
        }
    }

    fn work(&mut self, label: &'static str, task: impl FnOnce(&str) -> Result<Reply,String> + Send + 'static) -> Task<Message> {
        if let Some(form) = self.form.as_mut() {
            form.waiting = Some(label);
            form.note.clear();
        }
        self.request = self.request.wrapping_add(1);
        let seq = self.request;
        let owner = self.owner.clone();
        let reply_owner = owner.clone();
        Task::perform(background(move || task(&owner)), move |result| msg(Action::Done(seq, reply_owner.clone(), result)))
    }
}

impl Form {
    fn with_draft(mut draft: Draft, duration: Duration) -> Self {
        let cover = draft.cover.clone().map(image::Handle::from_bytes);
        let words = text_editor::Content::with_text(&std::mem::take(&mut draft.lyrics));
        Self { draft, duration, words, cover, ..Self::default() }
    }

    fn offer_words(&mut self, words: String) {
        if !self.words.text().trim().is_empty() {
            self.prompt = Some(Prompt::Lyrics(words));
        } else {
            self.words = text_editor::Content::with_text(&words);
            self.dirty = true;
        }
    }

    fn handle_artist(&mut self, name: String) {
        self.draft.artist = name.chars().take(160).collect();
        self.draft.artist_id.clear();
        self.candidates.clear();
        self.dirty = true;
    }

    fn attach_audio(&mut self, path: PathBuf, title: String, artist: String, duration: Duration) {
        if self.draft.title.trim().is_empty() { self.draft.title = title; }
        if self.draft.artist.trim().is_empty() { self.draft.artist = artist; }
        self.draft.audio = Some(path);
        self.duration = duration;
        self.cloud = false;
        self.dirty = true;
    }
}

impl App {
    fn library_covers(&self) -> Task<Message> {
        let jobs = self.songs.library_page().filter_map(|t|Some((t.id.clone(),t.cover.clone()?))).collect();
        self.fetch_cover_jobs(jobs,"100x100")
    }

    pub(super) fn load_songs(&mut self, owner: String) -> Task<Message> {
        if self.songs.owner != owner {
            self.songs = State { owner: owner.clone(), ..State::default() };
        }
        self.songs.generation = self.songs.generation.wrapping_add(1);
        let generation = self.songs.generation;
        let uid = owner.clone();
        Task::perform(background(move || {
            files::list_with_mp3(&uid)
        }), move |(rows, audio)| msg(Action::Loaded(owner.clone(), generation, rows, audio)))
    }

    fn update_songs(&mut self) {
        self.songs.attach_artist(&mut self.artist);
        self.songs.attach_all(&self.playlist, &mut self.playlist_tracks);
        if matches!(self.search_tab, SearchTab::All | SearchTab::Tracks) {
            self.songs.merge_results(&self.query, &mut self.results);
            self.found.tracks = self.results.clone();
        }
    }

    fn finish_editor(&mut self) {
        self.songs.batch = batch::State::default();
        self.dialog = None;
        self.songs.form = None;
        self.songs.request = self.songs.request.wrapping_add(1);
    }

    pub(super) fn close_song_form(&mut self) -> Task<Message> {
        if self.songs.batch.cancel_busy() { return Task::none(); }
        if let Some(form) = self.songs.form.as_mut() {
            if form.waiting.is_some() { return Task::none(); }
            if form.prompt.take().is_some() { return Task::none(); }
            if form.dirty {
                form.prompt = Some(Prompt::Discard);
                return Task::none();
            }
        }
        self.finish_editor();
        Task::none()
    }

    fn invalidate_song(&mut self, id: &str) {
        self.songs.generation = self.songs.generation.wrapping_add(1);
        self.songs.tracks.retain(|t| t.id != id);
        self.songs.mp3.remove(id);
        for key in [id.to_owned(), format!("{WAVE_BIG}{id}")] {
            self.covers.remove(&key);
            self.cover_failed.borrow_mut().remove(&key);
            self.requested.borrow_mut().remove(&key);
        }
        if self.current_track().is_some_and(|t| t.id == id) {
            self.manual.invalidate();
            self.lyrics = None;
            self.lyrics_loading = None;
            self.lyrics_rhythm = None;
        }
    }

    // Both the file picker and the editor must stop at confirmation. Avoid
    // re-entering the application's full message loop when a save completes.
    pub(super) fn confirm_personal_upload(&mut self, uid: String, paths: Vec<std::path::PathBuf>) -> Task<Message> {
        if paths.is_empty() || self.uid.as_ref() != Some(&uid) { return Task::none(); }
        self.menu = None;
        self.dialog_text.clear();
        self.dialog_artist.clear();
        self.dialog = Some(Dialog::PersonalUpload(uid, paths));
        Task::none()
    }

    fn song_reply(&mut self, result: Result<Reply,String>) -> Task<Message> {
        let Some(form) = self.songs.form.as_mut() else { return Task::none() };
        form.waiting = None;
        match result {
            Err(note) => form.note = note,
            Ok(Reply::Cancel) => {}
            Ok(Reply::Opened(draft, duration)) => *form = Form::with_draft(draft, duration),
            Ok(Reply::Audio(path, title, artist, duration)) => form.attach_audio(path,title,artist,duration),
            Ok(Reply::Image(bytes)) => {
                form.cover = Some(image::Handle::from_bytes(bytes.clone()));
                form.draft.cover = Some(bytes);
                form.dirty = true;
            }
            Ok(Reply::Words(words)) => form.offer_words(words),
            Ok(Reply::Artists(rows)) => {
                if rows.is_empty() { form.note = "Совпадений нет. Можно оставить введённое имя".into(); }
                form.candidates = rows;
                let jobs = form.candidates.iter().filter_map(|a| Some((format!("{ARTIST_COVER}{}",a.id),a.cover.clone()?))).collect();
                return self.fetch_cover_jobs(jobs, "100x100");
            }
            Ok(Reply::Saved(track, path, send)) => {
                self.invalidate_song(&track.id);
                if path.as_deref().is_some_and(mp3) { self.songs.mp3.insert(track.id.clone()); }
                for copy in self.queue.iter_mut().filter(|t| t.id == track.id) { *copy = track.clone(); }
                self.songs.tracks.insert(0, track);
                self.finish_editor();
                self.update_songs();
                self.session_key = None;
                if send {
                    if let Some(path) = path.filter(|p| mp3(p)) {
                        return self.confirm_personal_upload(self.songs.owner.clone(), vec![path]);
                    }
                    return self.notify("Песня сохранена. Для Яндекса нужен MP3".into());
                }
                return self.notify("Песня сохранена на компьютере".into());
            }
            Ok(Reply::Removed(id)) => {
                self.invalidate_song(&id);
                self.finish_editor();
                self.update_songs();
                return self.notify("Копия удалена с компьютера".into());
            }
            Ok(Reply::Send(path)) => {
                self.finish_editor();
                return self.confirm_personal_upload(self.songs.owner.clone(),vec![path]);
            }
        }
        Task::none()
    }
    pub(super) fn song_action(&mut self, action: Action) -> Task<Message> {
        let Some(owner) = self.uid.as_ref().filter(|uid| **uid == self.songs.owner).cloned() else { return Task::none() };
        match action {
            Action::Batch(action) => return self.batch_action(*action, owner),
            Action::BrowsePage(page) => {
                self.songs.browse.page = page.min(self.songs.library_count().saturating_sub(1)/LIBRARY_PAGE);
                return self.library_covers();
            }
            Action::BrowseFilter(query) => {
                self.songs.filter_library(query.chars().take(160).collect());
                return self.library_covers();
            }
            Action::Loaded(uid, generation, rows, mp3) => {
                if uid == owner && self.songs.generation == generation {
                    self.songs.tracks = rows;
                    self.songs.mp3 = mp3;
                    self.update_songs();
                    if self.dialog == Some(Dialog::Songs) && self.songs.form.is_none() {
                        self.songs.filter_library(self.songs.browse.filter.clone());
                        return self.library_covers();
                    }
                }
                return Task::none();
            }
            Action::Done(seq, uid, result) => {
                if owner != uid || seq != self.songs.request || self.dialog != Some(Dialog::Songs) { return Task::none(); }
                return self.song_reply(result);
            }
            Action::New(_) | Action::Open(_) | Action::Library | Action::Upload(_) => {
                if self.songs.batch.busy() { return Task::none(); }
                self.songs.batch = batch::State::default();
                self.menu = None;
                self.page_menu = None;
                self.dialog = Some(Dialog::Songs);
                self.songs.request = self.songs.request.wrapping_add(1);
                self.songs.form = Some(Form::default());
                match action {
                    Action::New(artist) => {
                        let (artist,artist_id) = artist.unwrap_or_default();
                        self.songs.form = Some(Form::with_draft(Draft { artist, artist_id, ..Draft::default() }, Duration::ZERO));
                    }
                    Action::Library => {
                        self.songs.form = None;
                        self.songs.browse = Browse::default();
                        return self.library_covers();
                    }
                    Action::Open(id) => {
                        let duration = self.songs.tracks.iter().find(|t| t.id == id).map_or(Duration::ZERO,|t| t.duration);
                        return self.songs.work("Открываем песню…",move |uid| {
                            files::open(uid,&id).map(|d| Reply::Opened(d,duration))
                        });
                    }
                    Action::Upload(id) => {
                        return self.songs.work("Проверяем MP3…",move |uid| {
                            let path = files::audio_path(uid,&id).filter(|p| mp3(p)).ok_or("Нужен сохранённый MP3")?;
                            Ok(Reply::Send(path))
                        });
                    }
                    _ => unreachable!(),
                }
                return Task::none();
            }
            Action::Play(id) => {
                let Some(i) = self.songs.tracks.iter().position(|t| t.id == id) else { return Task::none() };
                self.finish_editor();
                self.queue_from = QueueFrom::Unknown;
                return self.play_list(self.songs.tracks.clone(), "На компьютере".into(), i);
            }
            _ => {}
        }
        let Some(form) = self.songs.form.as_mut() else { return Task::none() };
        if self.dialog != Some(Dialog::Songs) || form.waiting.is_some() { return Task::none(); }
        if form.prompt.is_some() && !matches!(action,Action::Answer(_)) { return Task::none(); }
        match action {
            Action::Title(value) => { form.draft.title = value.chars().take(160).collect(); form.dirty = true; }
            Action::Artist(value) => form.handle_artist(value),
            Action::Select(card) => {
                form.handle_artist(card.title);
                form.draft.artist_id = card.id;
            }
            Action::Lyrics(edit) => {
                if edit.is_edit() { form.dirty = true; }
                form.words.perform(edit);
            }
            Action::Search => {
                let name = form.draft.artist.trim().to_owned();
                if name.is_empty() { form.note = "Введите имя исполнителя".into(); return Task::none(); }
                form.candidates.clear();
                let Some(token) = self.token().filter(|_| !self.offline) else { return Task::none() };
                return self.songs.work("Ищем исполнителя…", move |_| {
                    let mut artists = api::search_mixed(&name, "artist", None, 6, &token)?.artists;
                    artists.retain(|a| !a.id.is_empty() && a.id.bytes().all(|c| c.is_ascii_digit()));
                    artists.truncate(6);
                    Ok(Reply::Artists(artists))
                });
            }
            Action::Genius => {
                match lyrics::personal_genius(&form.draft.artist, &form.draft.title) {
                    Ok(url) => return Task::done(Message::OpenUrl(url)),
                    Err(e) => form.note = e,
                }
            }
            Action::Online => {
                let (artist, title, time) = (form.draft.artist.clone(), form.draft.title.clone(), form.duration);
                return self.songs.work("Проверяем название и длительность…", move |_| {
                    lyrics::personal_lrc(&artist,&title,time)?.map(Reply::Words)
                        .ok_or_else(|| "Точного совпадения нет. Можно открыть Genius или вставить слова вручную".into())
                });
            }
            Action::File(kind) => {
                let hwnd = self.hwnd;
                return self.songs.work("Обрабатываем файл…", move |_| pick_file(hwnd, kind));
            }
            Action::ClearCover => {
                form.draft.cover = None;
                form.cover = None;
                form.dirty = true;
            }
            Action::Cloud => form.cloud = !form.cloud,
            Action::Delete => {
                if self.queue.iter().any(|t| Some(&t.id) == form.draft.id.as_ref()) {
                    form.note = "Сначала переключитесь на другую очередь, чтобы удалить песню".into();
                } else {
                    form.prompt = Some(Prompt::Remove);
                }
            }
            Action::Answer(yes) => match form.prompt.take().filter(|_|yes) {
                Some(Prompt::Remove) => {
                    let Some(id) = form.draft.id.clone() else { return Task::none() };
                    return self.songs.work("Удаляем копию…",move |uid| files::remove(uid,&id).map(|_| Reply::Removed(id)));
                }
                Some(Prompt::Discard) => self.finish_editor(),
                Some(Prompt::Lyrics(words)) => {
                    form.words = text_editor::Content::with_text(&words);
                    form.dirty = true;
                }
                None => {}
            }
            Action::Save => {
                if form.draft.audio.is_none() { form.note = "Выберите аудиофайл".into(); return Task::none(); }
                let mut draft = form.draft.clone();
                draft.lyrics = form.words.text();
                let send = form.cloud && !self.offline && self.uploading == 0;
                return self.songs.work("Сохраняем на компьютере…", move |uid| {
                    let track = files::save(uid, draft)?;
                    let path = files::audio_path(uid, &track.id);
                    Ok(Reply::Saved(track,path,send))
                });
            }
            _ => {}
        }
        Task::none()
    }

    pub(super) fn add_song_button(&self) -> Element<'_,Message> {
        pill(ui::PLUS,"Добавить песню",self.uid.is_some().then_some(new(None)),false)
    }
    pub(super) fn songs_button(&self) -> Option<Element<'_,Message>> {
        let count = self.songs.tracks.len();
        (count>0).then(|| pill(ui::NOTES,format!("На ПК · {count}"),Some(msg(Action::Library)),false))
    }

    fn song_library(&self) -> Element<'_,Message> {
        let mut rows = column![].spacing(5);
        let count = self.songs.library_count();
        let query = &self.songs.browse.filter;
        let mut tools = row![
            text_input("Исполнитель или песня",query)
                .on_input(|s|msg(Action::BrowseFilter(s))).padding([8,14]).size(14).style(ui::input)
                .width(Length::Fill)
        ].spacing(6).align_y(Alignment::Center);
        if !query.is_empty() {
            tools = tools.push(icon_button(ui::CLOSE,msg(Action::BrowseFilter(String::new())),"Очистить поиск"));
        }
        let pages = count.div_ceil(LIBRARY_PAGE);
        if pages > 1 {
            let page = self.songs.browse.page;
            tools = tools.push(pill(ui::LEFT,"Назад",(page>0).then(||msg(Action::BrowsePage(page-1))),false))
                .push(text(format!("{} / {pages}",page+1)).size(13).color(ui::c().muted))
                .push(pill(ui::RIGHT,"Дальше",(page+1<pages).then(||msg(Action::BrowsePage(page+1))),false));
        }
        if count == 0 {
            rows = rows.push(text(if query.is_empty() {"Здесь появятся ваши песни"} else {"Ничего не найдено"})
                .size(15).color(ui::c().muted));
        }
        for track in self.songs.library_page() {
            let play = msg(Action::Play(track.id.clone()));
            let names = column![
                fit(&track.title).font(ui::font_medium()).size(16.0).color(ui::c().text),
                fit(&track.artists).size(14.0).color(ui::c().muted),
            ].width(Length::Fill).spacing(3);
            let line = row![
                self.cover(track,46.0), names, text(clock(track.duration)).size(13).color(ui::c().muted),
                ui::icon(ui::PLAY,17.0,ui::c().accent)
            ].spacing(12).align_y(Alignment::Center);
            rows = rows.push(row![
                button(line).width(Length::Fill).on_press(play).padding(7).style(ui::row),
                icon_button(ui::EDIT,edit(&track.id),"Изменить песню")
            ].align_y(Alignment::Center));
        }
        column![
            row![text("На компьютере").font(ui::font_headline()).size(22).color(ui::c().text),
                Space::new().width(Length::Fill),self.add_song_button(),
                icon_button(ui::CLOSE,Message::MenuClose,"Закрыть")].spacing(10).align_y(Alignment::Center),
            text("Перетащите музыку или целую папку из Проводника. Файлы останутся только на этом компьютере.").size(14).color(ui::c().muted),
            row![self.folder_button(),self.duplicate_button()].spacing(8).wrap(),
            tools,
            rows
        ].spacing(14).into()
    }
    pub(super) fn view_songs(&self) -> Element<'_,Message> {
        let alpha = self.dialog_fade.shown();
        let body = if let Some(batch) = self.view_song_batch() {
            batch
        } else if let Some(form) = self.songs.form.as_ref() {
            if let Some(prompt) = &form.prompt {
                let (title, hint, label) = match prompt {
                    Prompt::Remove => ("Удалить песню с компьютера?", "Удалятся копия в ASIS, её обложка и текст. Исходный файл и запись в Яндексе останутся.", "Удалить"),
                    Prompt::Lyrics(_) => ("Заменить текст песни?", "Новые слова заменят текст в редакторе. Изменения вступят в силу после сохранения.", "Заменить"),
                    Prompt::Discard => ("Закрыть без сохранения?", "Изменения в редакторе будут потеряны.", "Закрыть"),
                };
                column![
                    text(title).size(22).color(ui::c().text).font(ui::font_headline()),
                    text(hint).size(15).color(ui::c().muted),
                    row![Space::new().width(Length::Fill),
                        pill(ui::CLOSE,"Отмена",Some(msg(Action::Answer(false))),false),
                        pill(ui::CHECK,label,Some(msg(Action::Answer(true))),true)
                    ].spacing(8)
                ].spacing(16).into()
            } else {
                self.song_form(form)
            }
        } else { self.song_library() };
        let (width,height) = *WINDOW.lock().unwrap();
        let narrow = self.songs.form.as_ref().is_some_and(|f| f.prompt.is_some());
        let dialog_width = (width-40.0).clamp(280.0, if narrow {470.0} else {644.0});
        let contents = if self.songs.form.is_none() {
            Element::from(ui::scroll(body).style(ui::scroll_still))
        } else { body };
        let panel = container(contents)
            .padding(22).width(dialog_width).max_height((height-caption::HEIGHT-32.0).max(180.0))
            .style(ui::popover_faded(alpha));
        let window = reveal(panel).scale(0.97+alpha*0.03,0.5,0.5).shift(0.0, 9.0*(1.0-alpha));
        let dim = iced::Color::BLACK.scale_alpha(alpha*0.68);
        let inside = mouse_area(window).on_press(Message::DialogInput(String::new()));
        reveal(mouse_area(container(inside).center(Length::Fill).style(move |_|container::Style::default().background(dim)))
            .on_press(Message::MenuClose)).inert(!self.dialog_fade.live).into()
    }

    fn song_form<'a>(&'a self, form: &'a Form) -> Element<'a,Message> {
        let palette = ui::c();
        let height = WINDOW.lock().unwrap().1;
        let compact = height < 670.0;
        let d = &form.draft;
        let online = !self.offline;
        let editable = form.waiting.is_none();
        let from_pc = d.id.is_some();
        let title = if from_pc { "Изменить песню" } else { "Добавить песню" };
        let header = row![
            text(title).font(ui::font_headline()).size(23).color(palette.text),
            Space::new().width(Length::Fill),
            icon_button(ui::CLOSE, Message::MenuClose, "Закрыть")
        ].align_y(Alignment::Center);
        let art: Element<'a,Message> = if let Some(handle) = &form.cover {
            image(handle.clone()).width(106).height(106).content_fit(iced::ContentFit::Contain).border_radius(13).into()
        } else {
            container(ui::icon(ui::IMAGE,36.0,palette.accent)).center(106).style(ui::tile).into()
        };
        let picture = button(art).padding(0).style(ui::ghost).on_press(msg(Action::File(Pick::Cover)));
        let file = match d.audio.as_deref() {
            Some(path) => {
                let ext = path.extension().unwrap_or_default().to_string_lossy().to_uppercase();
                format!("{ext}  ·  {}",clock(form.duration))
            }
            None => "Выбрать аудио".to_string(),
        };
        let mut files = row![
            pill(ui::NOTES,file,Some(msg(Action::File(Pick::Song))),false),
            pill(ui::IMAGE,if form.cover.is_none() {"Обложка"} else {"Сменить обложку"},Some(msg(Action::File(Pick::Cover))),false)
        ].spacing(7).align_y(Alignment::Center);
        if form.cover.is_some() {
            files = files.push(icon_button(ui::CLOSE,msg(Action::ClearCover),"Убрать обложку"));
        }
        let title_input = text_input("Название песни",&d.title).on_input(|s|msg(Action::Title(s)))
            .size(16).padding([10,14]).style(ui::input_faded(1.0));
        let choices = column![files.wrap().vertical_spacing(4),title_input].spacing(12).width(Length::Fill);
        let top = row![picture,choices].align_y(Alignment::Center).spacing(16);
        let find = (online && !d.artist.trim().is_empty()).then_some(msg(Action::Search));
        let artist = text_input("Исполнитель",&d.artist).on_input(|s|msg(Action::Artist(s)))
            .on_submit_maybe(find.clone()).size(16).padding([10,14]).style(ui::input_faded(1.0));
        let performer = row![artist, pill(ui::SEARCH,"Найти артиста",find,false)].spacing(9).align_y(Alignment::Center);
        let caption = if !d.artist_id.is_empty() { "Песня появится на странице исполнителя в ASIS" }
            else if online { "Выберите артиста в поиске Яндекса или оставьте введённое имя" }
            else { "Без сети можно указать имя. Привязка к артисту доступна онлайн" };
        let mut name = column![performer,
            text(caption).size(13).color(if d.artist_id.is_empty(){palette.muted}else{palette.accent})
        ].spacing(6);
        for card in &form.candidates {
            let thumb: Element<'a,Message> = match self.covers.get(&format!("{ARTIST_COVER}{}",card.id)) {
                Some(handle) => image(handle.clone()).width(34).height(34).border_radius(17).into(),
                None => container(ui::icon(ui::ARTIST,20.0,palette.muted)).center(34).into(),
            };
            let line = row![thumb, text(&card.title).font(ui::font_medium()).size(15).color(palette.text),
                text(&card.subtitle).size(13).color(palette.muted),Space::new().width(Length::Fill),
                ui::icon(ui::PLUS,18.0,palette.accent)].spacing(9).align_y(Alignment::Center);
            name = name.push(button(line).style(ui::row).width(Length::Fill).on_press(msg(Action::Select(card.clone()))));
        }
        let query = online && !d.title.trim().is_empty() && !d.artist.trim().is_empty();
        let words_tool = row![
            text("Текст песни").size(17).font(ui::font_medium()).color(palette.text),
            Space::new().width(Length::Fill),
            pill(ui::NOTES,"TXT / LRC",Some(msg(Action::File(Pick::Text))),false),
            pill(ui::SEARCH,"LRCLIB",(query && d.audio.is_some()).then_some(msg(Action::Online)),false),
            pill(ui::LINK,"Genius",query.then_some(msg(Action::Genius)),false)
        ].align_y(Alignment::Center).spacing(6);
        let editor = text_editor(&form.words).on_action(|e|msg(Action::Lyrics(e)))
            .placeholder("Вставьте слова или выберите файл с текстом").font(ui::font_lyrics()).size(16)
            .padding(10).line_height(1.25).height(if compact { 100.0 } else { 140.0 })
            .style(|_,status|text_editor::Style {
                background:ui::c().control.into(),
                border:iced::Border {color: if matches!(status,text_editor::Status::Focused{..}){ui::c().accent}else{ui::c().control_hover},
                    width:1.0,radius:14.0.into()},
                value:ui::c().text,placeholder:ui::c().muted,selection:ui::c().accent.scale_alpha(0.35),
            });
        let lines = column![words_tool,container(editor).clip(true),
            text("При поиске текста сервис получит название песни и имя исполнителя.").color(palette.muted).size(12)
        ].spacing(6);
        let sendable = d.audio.as_deref().is_some_and(mp3) && online && self.uploading==0;
        let cloud = row![
            ui::icon(if form.cloud && sendable {ui::CHECK}else{ui::UPLOAD},17.0,if sendable {palette.accent} else {palette.muted}),
            text("Загрузить MP3 в Яндекс")
                .font(ui::font_medium()).size(14)
        ].spacing(8).align_y(Alignment::Center);
        let cloud = button(cloud).on_press_maybe(sendable.then_some(msg(Action::Cloud)))
            .padding([7,10]).style(ui::chip(form.cloud && sendable));
        let tip = if !online {"Нет сети. Песня сохранится на компьютере."}
            else if form.cloud && sendable {"Перед отправкой файла появится подтверждение. Отдельные обложка и текст останутся в ASIS."}
            else if self.uploading > 0 {"Дождитесь завершения текущей загрузки, чтобы отправить ещё один MP3."}
            else if d.audio.is_some() && !sendable {"Файл сохранится на ПК. В Яндекс можно отправить только MP3."}
            else {"Без отправки песня останется только на этом компьютере."};
        let footer = row![cloud, Space::new().width(Length::Fill)]
            .extend(from_pc.then(||icon_button(ui::DELETE,msg(Action::Delete),"Удалить копию с компьютера")))
            .push(pill(ui::CHECK,if from_pc {"Сохранить"}else{"Добавить"},editable.then_some(msg(Action::Save)),true))
            .align_y(Alignment::Center).spacing(8);
        let gap = if compact {10.0} else {14.0};
        let fields = column![top,name,lines].spacing(gap).padding(Padding::ZERO.right(12));
        let note = form.waiting.or_else(||(!form.note.is_empty()).then_some(form.note.as_str()));
        let body = column![header, container(ui::scroll(fields).style(ui::scroll_still))
            .max_height((height-caption::HEIGHT-224.0).max(144.0))]
            .push(column![footer,text(note.unwrap_or(tip)).size(13)
                .color(if note.is_some(){palette.accent} else {palette.muted})].spacing(7))
            .spacing(gap);
        reveal(body).inert(!editable).into()
    }
}

fn pill<'a>(icon: ui::Glyph, label: impl Into<String>, action: Option<Message>, accent: bool) -> Element<'a,Message> {
    let line = row![ui::icon(icon,16.0,if accent {ui::c().on_accent} else {ui::c().accent}),
        text(label.into()).font(ui::font_medium()).size(14)].spacing(7).align_y(Alignment::Center);
    shine(button(line).style(if accent {ui::accent} else {ui::secondary})
        .padding([9,13]).on_press_maybe(action),21.0)
}

fn icon_button<'a>(icon:ui::Glyph, action:Message,label:&'static str) -> Element<'a,Message> {
    hint(glow(button(container(ui::icon(icon,19.0,ui::c().muted)).center(32)).padding(0)
        .style(ui::ghost).on_press(action),16.0),label)
}


pub(super) fn queue_owner(uid: &str) -> String {
    use sha2::{Sha256, Digest};
    Sha256::digest(format!("ASIS:queue:{uid}").as_bytes()).iter().map(|b| format!("{b:02x}")).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    fn song() -> Track {
        Track { id:"asis-local-123".into(), title:"Тихая ночь".into(),
            artists:"Север".into(), artist_list:vec![("Север".into(),"112".into())], ..Default::default() }
    }
    #[test] fn local_browser_pages_then_searches_whole_library() {
        let tracks = (0..LIBRARY_PAGE+5).map(|i| Track {
            id:i.to_string(), title:format!("Трек {i}"), artists:"Север".into(), ..Default::default()
        }).collect();
        let mut library = State { tracks,..Default::default() };
        assert_eq!(library.library_page().count(),LIBRARY_PAGE);
        library.browse.page = 1;
        assert_eq!(library.library_page().count(),5);
        library.filter_library("40 север".into());
        assert_eq!(library.browse.page,0);
        assert_eq!(library.library_count(),1);
        assert_eq!(library.library_page().next().unwrap().id,"40");
        library.filter_library(String::new());
        assert_eq!(library.library_count(),LIBRARY_PAGE+5);
    }

    #[test] fn refresh_never_duplicates_or_attributes_by_name() {
        let state = State {tracks:vec![song()], ..State::default()};
        let mut rows = vec![Track {id:"1".into(), ..Default::default()}];
        state.merge_artist("112",&mut rows);
        state.merge_artist("112",&mut rows);
        assert_eq!(rows.len(),2);
        assert_eq!(rows[0].id,song().id);
        state.merge_artist("113",&mut rows);
        assert_eq!(rows.len(),1);
        assert_eq!(rows[0].id,"1");
        state.merge_results("СЕВЕР Ночь",&mut rows);
        state.merge_results("тихая",&mut rows);
        assert_eq!(rows.len(),2);
        state.merge_results("другой",&mut rows);
        assert_eq!(rows.len(),1);
        assert!(!state.matches(" "));
    }
    #[test] fn opening_audio_maintains_selected_artist_and_resets_upload() {
        let mut form=Form::with_draft(Draft { artist:"Север".into(),artist_id:"112".into(),..Default::default() },Duration::ZERO);
        form.cloud=true;
        form.attach_audio("Audio.MP3".into(),"Вечер".into(),"Неизвестен".into(),Duration::from_secs(57));
        assert_eq!(form.draft.artist_id,"112");
        assert_eq!(form.draft.artist,"Север");
        assert!(!form.cloud);
        assert!(form.draft.audio.as_deref().is_some_and(mp3));
        form.handle_artist("Другой".into());
        assert_eq!(form.draft.artist_id,"");
        assert!(!mp3(Path::new("mix.mp3.flac")));
    }
    #[test] fn importing_words_requires_confirmation_before_replacement() {
        let mut form=Form::default();
        form.offer_words("Первый текст".into());
        form.offer_words("Другой текст".into());
        assert_eq!(form.words.text().trim(),"Первый текст");
        assert!(matches!(form.prompt,Some(Prompt::Lyrics(_))));
    }
    #[test] fn personal_queue_is_scoped() {
        assert_ne!(queue_owner("101"),queue_owner("102"));
        assert_eq!(queue_owner("101").len(),64);
    }
}
