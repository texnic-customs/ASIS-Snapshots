//! Native Windows publishing flow. The target is the selected edition, never the
//! now-playing track at the time a file/network operation completes.
use super::*;
mod finder;
use crate::library_mp3::{self, Checked};
use crate::studio_grant::library_api::{self, Command, Edition, Job, Reply};
use iced::widget::{column, text_editor};
use std::sync::atomic::{AtomicBool, AtomicUsize};

#[derive(Clone)]
pub(super) enum Action {
    Open(Option<Track>),
    Create(Option<api::Card>,Vec<(String,String)>),
    NewField(usize,String),
    Lookup(Option<usize>),
    ArtistField(usize,bool,String),
    AddArtist,
    RemoveArtist(usize),
    Disc(String),
    EditLinks(bool),
    PublishLinks,
    Attach(bool,Option<api::Card>),
    BackToSearch,
    Query(String),
    Search,
    Select(Track),
    Change,
    File,
    ImportFinder,
    Prepare,
    Details,
    SavePrivate,
    Picture,
    ClearPicture,
    AddWords,
    ImportWords,
    WordRevisions,
    RestoreWords(usize),
    UndoWords,
    EditWords(text_editor::Action),
    OnlyWords,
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
    Finder(Option<Box<finder::Draft>>),
    Found(Vec<Track>),
    Cards(bool,Vec<api::Card>),
    File(Option<(Arc<Checked>, std::path::PathBuf, String, String)>),
    PrivateSaved,
    Audio(rodio::buffer::SamplesBuffer),
    Remote(Reply, Option<api::Card>, Option<Result<manual_lyrics::Publication, String>>),
    WordsFile(Option<(String,u64,String)>),
    WordRevisions(Vec<library_api::Revision>),
    WordsPublished(manual_lyrics::Publication),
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
pub(super) fn create(album:&api::Album)->Message {
    let names=library::credit_title(&album.artists);
    msg(Action::Create(Some(api::Card{id:album.id.clone(),title:album.title.clone(),subtitle:names,cover:album.cover.clone()}),album.artists.clone()))
}
pub(super) fn open(t: Option<Track>) -> Message {
    msg(Action::Open(t))
}
pub(super) fn add() -> Message {
    msg(Action::Create(None, Vec::new()))
}

#[derive(Clone, Copy, PartialEq)]
enum Busy {
    Search,
    File,
    Finder,
    WordsFile,
    PublishingWords,
    Picture,
    Preview,
    History,
    Publish,
    Private,
    Edit,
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
        Self::from_jpeg(personal_song::picture(path)?)
    }
    fn from_jpeg(bytes: Vec<u8>) -> Result<Self, String> {
        if !(128..=2_097_152).contains(&bytes.len()) {
            return Err("После обработки обложка больше 2 МБ. Выберите другую.".into());
        }
        let preview = decoded(&bytes,"orig").ok_or("Не удалось открыть обложку")?;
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
    creating: bool,
    new_fields: [String;4],
    new_album: Option<api::Card>,
    credits:Vec<(String,String)>,
    disc:String,
    edit_version:Option<u64>,
    artist_row:usize,
    cards:Vec<api::Card>,
    cards_artist:bool,
    found: Vec<Track>,
    selected: Option<Track>,
    file: Option<Arc<Checked>>,
    source: Option<std::path::PathBuf>,
    details: bool,
    duplicate: Option<(String, bool)>,
    draft_id: Option<String>,
    picture: Option<Picture>,
    album_art: Option<String>,
    use_album: bool,
    stamp: String,
    words: Option<text_editor::Content>,
    words_base: Option<u64>,
    words_revisions: Vec<library_api::Revision>,
    words_undo: Option<(String, Option<u64>)>,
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
    crate::song_match::merge(q, &mut tracks,None);
    Ok(tracks
        .into_iter()
        .filter(|t| Edition::new(t).is_some())
        .take(40)
        .collect())
}
impl Editor {
    fn fill_metadata(&mut self, title: String, artist: String) {
        if self.new_fields[0].trim().is_empty() {
            self.new_fields[0] = title;
        }
        // A selected album's credits and manual corrections take precedence over ID3.
        if let Some((name, id)) = self.credits.first_mut() {
            if name.trim().is_empty() && id.is_empty() {
                *name = artist;
            }
        }
    }

    fn personal_draft(&self) -> Result<personal_song::Draft, String> {
        let rows = library::credits(&self.credits).ok_or("Укажите исполнителя")?;
        let title = self.new_fields[0].trim();
        if title.is_empty() { return Err("Введите название песни".into()) }
        Ok(personal_song::Draft {
            id: None,
            title: title.into(),
            artist: library::credit_title(&rows),
            artist_id: rows[0].1.clone(),
            audio: self.source.clone(),
            cover: self.picture.as_ref().map(|p| p.bytes.to_vec()),
            lyrics: self.words.as_ref().map(|w| w.text()).unwrap_or_default(),
        })
    }

    fn prepare(&mut self, file: &Checked) -> Result<(), String> {
        let id = self.draft_id.get_or_insert_with(|| {
            let key = library::checksum(format!("{}-{}", file.hash, random_seed()).as_bytes());
            (9700000000u64 + u64::from_str_radix(&key[..8], 16).unwrap_or_default() % 100000000).to_string()
        });
        let track = Track {
            id: id.clone(),
            title: self.new_fields[0].trim().to_owned(),
            artists: library::credit_title(&self.credits),
            artist_list: self.credits.clone(),
            duration: Duration::from_millis(file.ms),
            album: self.new_album.as_ref().map(|a| a.id.clone()),
            album_title: self.new_fields[2].clone(),
            cover: self.new_album.as_ref().and_then(|a| a.cover.clone()),
            ..Default::default()
        };
        let edition = Edition::new(&track).ok_or("Проверьте данные альбома и трека")?;
        self.album_art = edition.cover;
        self.selected = Some(track);
        self.cards.clear();
        self.stamp = clock(Duration::ZERO);
        self.rights = false;
        self.duplicate = None;
        Ok(())
    }

    fn refresh_duplicate(&mut self) {
        if self.creating {
            if let (Some(t), Some(f)) = (&self.selected, &self.file) {
                self.duplicate = library::duplicate(&t.title, &t.artists, &f.hash);
            }
        }
    }

    pub fn posting(&self) -> bool {
        matches!(self.busy, Some(Busy::Publish | Busy::Private | Busy::Edit | Busy::Revoke | Busy::PublishingWords))
    }
    fn select(&mut self, track: Track, at: Duration) {
        self.edit_version=None;
        self.cards.clear();
        self.album_art = Edition::new(&track).and_then(|e| e.cover);
        self.use_album = false;
        self.picture = None;
        self.selected = Some(track);
        self.words = None;
        self.words_base = None;
        self.words_undo = None;
        self.words_revisions.clear();
        self.file = None;
        self.source = None;
        self.duplicate = None;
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
    fn text_for_edition(&self) -> Result<Option<String>, String> {
        let Some(input) = &self.words else { return Ok(None); };
        let raw = input.text();
        if raw.trim().is_empty() { return Ok(None); }
        library_api::checked_text(&raw).map(Some)
    }

    fn send_words(&mut self) -> Task<Message> {
        let Some(edition) = self.selected.as_ref().and_then(Edition::new) else { return Task::none() };
        let Ok(Some(words)) = self.text_for_edition() else { return Task::none() };
        if !self.rights { return Task::none(); }
        let (uid, grant, cancel) = (self.owner.clone(), self.grant.clone(), self.cancelled.clone());
        let local = manual_lyrics::Publication::snapshot(&uid, &edition.id);
        let base = self.words_base.unwrap_or_default();
        self.work(Busy::PublishingWords, move || {
            library_api::publish_revision(&uid, &grant, &edition, &words, &cancel, Some(base))?;
            Ok(Outcome::WordsPublished(local.confirmed()))
        })
    }

    fn can_publish(&self) -> bool {
        let Some(ed) = self.selected.as_ref().and_then(Edition::new) else {
            return false;
        };
        let art = self.current_art();
        self.rights
            && (!self.creating || (!self.duplicate.as_ref().is_some_and(|(_, same)| *same)
                && library::item(&ed.id).is_none()))
            && self.text_for_edition().is_ok()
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
        !self.creating && self.revision > 0
            && self
                .selected
                .as_ref()
                .and_then(Edition::new)
                .is_some_and(|e| library::item(&e.id).is_some_and(|i| i.album == e.album))
    }
    fn begin_links(&mut self)->Result<(),String>{
        let t=self.selected.as_ref().ok_or("Сначала выберите запись")?;
        let entry=library::at_version(&t.id,self.revision)
            .filter(|v|t.album.as_deref().unwrap_or("0")==v.album)
            .ok_or("Обновите историю для сверки версии каталога")?;
        self.credits=if !entry.artists.is_empty(){entry.artists}
            else if !t.artist_list.is_empty(){t.artist_list.clone()}
            else{vec![(entry.artist,entry.artist_id)]};
        self.new_fields[0]=if entry.title.is_empty(){t.title.clone()}else{entry.title};
        self.new_fields[2]=if entry.release.is_empty(){t.album_title.clone()}else{entry.release};
        self.new_fields[3]=if entry.position>0{entry.position.to_string()}else{String::new()};
        self.disc=if entry.disc>0{entry.disc.to_string()}else{String::new()};
        self.cards.clear();self.note.clear();self.rights=false;
        self.edit_version=Some(self.revision);
        Ok(())
    }
    fn edit_links(&self,edition:&mut Edition)->Result<(),String>{
        let saved=library::at_version(&edition.id,self.revision)
            .filter(|i|i.album==edition.album && self.edit_version==Some(self.revision))
            .ok_or("Каталог изменился. Вернитесь к записи и обновите историю.")?;
        edition.duration=saved.ms;
        edition.song=self.new_fields[0].trim().to_owned();
        if edition.song.chars().any(|c|c.is_control()) || edition.song.encode_utf16().count()>160{
            return Err("Проверьте название трека, максимум 160 символов.".into())
        }
        edition.release=if edition.album=="0"{String::new()}else{self.new_fields[2].clone()};
        edition.links(&self.credits,&self.disc,&self.new_fields[3],true)
    }
    fn remote(&mut self, action: Busy, token: Option<String>) -> Task<Message> {
        let Some(mut edition) = self.selected.as_ref().and_then(Edition::new) else {
            return Task::none();
        };
        if self.creating && action==Busy::Publish {
            if let Err(note)=edition.links(&self.credits,&self.disc,&self.new_fields[3],false){
                self.note=note;return Task::none()
            }
            edition.create=true;
        }else if action==Busy::Publish {
            if let Some(item)=library::item(&edition.id).filter(|i|!i.artists.is_empty() && i.album==edition.album){
                // Replacing an MP3 must retain the existing disc, slot and participant IDs.
                edition.song=item.title;
                let disc=if item.disc>0{item.disc.to_string()}else{String::new()};
                let pos=if item.position>0{item.position.to_string()}else{String::new()};
                if let Err(note)=edition.links(&item.artists,&disc,&pos,false){self.note=note;return Task::none()}
            }
        }
        let command = match action {
            Busy::History => Command::History,
            Busy::Edit if self.edit_version.is_some() && self.rights && self.can_revoke() => {
                if let Err(note)=self.edit_links(&mut edition){self.note=note;return Task::none()}
                Command::Edit
            }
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
        let words = if action == Busy::Publish {
            match self.text_for_edition() {
                Ok(words) => words.map(|w| (edition.clone(), w, self.cancelled.clone(),
                    manual_lyrics::Publication::snapshot(&self.owner, &edition.id))),
                Err(err) => { self.note = err; return Task::none(); }
            }
        } else { None };
        let words_base = self.words_base.unwrap_or_default();
        let job = Job {
            picture: self.picture.as_ref().filter(|_|action==Busy::Publish).map(|p| p.bytes.clone()),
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
            // Audio first. A text error must not discard the successful upload.
            let words = words.map(|(edition, text, cancelled, local)|
                library_api::publish_revision(&uid, &grant, &edition, &text, &cancelled, Some(words_base)).map(|_| local.confirmed()));
            Ok(Outcome::Remote(reply, card, words))
        })
    }
    fn status(&self) -> String {
        match self.busy {
            None => self.note.clone(),
            Some(Busy::WordsFile) => "Проверяем текст и редакцию…".into(),
            Some(Busy::PublishingWords) => "Сохраняем текст для всех…".into(),
            Some(Busy::Search) => "Ищем в Яндекс Музыке…".into(),
            Some(Busy::History) => "Проверяем библиотеку…".into(),
            Some(Busy::Finder) => "Выберите manifest.json. ASIS проверит пакет Finder.".into(),
            Some(Busy::File) => "Выберите MP3. ASIS проверит звук и длительность.".into(),
            Some(Busy::Picture) => "Готовим обложку…".into(),
            Some(Busy::Preview) => "Готовим фрагмент…".into(),
            Some(Busy::Private) => "Сохраняем на компьютере…".into(),
            Some(Busy::Revoke) => "Возвращаем предыдущую версию…".into(),
            Some(Busy::Edit) => "Сохраняем участников и проверяем каталог…".into(),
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
    pub(super) fn open_issue_edition(&mut self, track: Track, moment: Duration) -> Task<Message> {
        let task = self.library_action(Action::Open(Some(track)));
        if let Some(editor) = self.studio.editor.as_mut() { editor.stamp=format!("{:.3}",moment.as_secs_f32()); }
        task
    }

    pub(super) fn library_action(&mut self, a: Action) -> Task<Message> {
        let (Some(uid), Some(grant)) = (self.uid.as_ref(), self.studio.admin_stamp()) else {
            return Task::none();
        };
        if let Action::Create(album,artists)=a {
            if self.dialog.is_some() && self.dialog!=Some(Dialog::Library){return Task::none()}
            if self.studio.editor.as_ref().is_some_and(|e|e.busy.is_some()){return Task::none()}
            let mut editor=Editor::default();
            editor.owner=uid.clone();
            editor.grant=grant.to_owned();
            editor.creating=true;
            editor.credits=if artists.is_empty(){vec![Default::default()]}else{artists};
            editor.new_fields[2]=album.as_ref().map(|a|a.title.clone()).unwrap_or_default();
            editor.new_album=album;
            self.studio.editor=Some(editor);
            self.menu=None;
            self.page_menu=None;
            self.dialog=Some(Dialog::Library);
            return self.library_action(Action::File);
        }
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
                    | Action::SavePrivate
                    | Action::Change
                    | Action::EditLinks(_)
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
            Action::EditLinks(true) if e.can_revoke()=>{
                if let Err(note)=e.begin_links(){e.note=note;}
            }
            Action::EditLinks(false)=>{
                e.edit_version=None;e.cards.clear();e.rights=false;e.note.clear();
            }
            Action::PublishLinks if e.edit_version.is_some()=>return e.remote(Busy::Edit,token),
            Action::ArtistField(i,is_id,value)=>{
                if let Some((name,id))=e.credits.get_mut(i){
                    if is_id {*id=value.chars().take(11).collect()}
                    else{*name=value.chars().take(81).collect();id.clear();}
                    e.rights=false;e.cards.clear();e.note.clear();
                }
            }
            Action::AddArtist if e.credits.len()<8=>{
                e.credits.push(Default::default());e.cards.clear();e.rights=false;
            }
            Action::RemoveArtist(i) if e.credits.len()>1 && i<e.credits.len()=>{
                e.credits.remove(i);e.cards.clear();e.rights=false;
            }
            Action::Disc(value)=>{e.disc=value.chars().take(3).collect();e.rights=false;}
            Action::NewField(index,value) if index<4=>{
                e.new_fields[index]=value.chars().take(if index==3{4}else{160}).collect();
                e.rights=false;
                if index==2 {e.new_album=None}
                if index==1 || index==2 {e.cards.clear()}
            }
            Action::BackToSearch => {
                let mut editor = Editor::default();
                editor.owner = e.owner.clone();
                editor.grant = e.grant.clone();
                *e = editor;
                return operation::focus(Id::new("library-query"));
            }
            Action::Details => e.details = !e.details,
            Action::Attach(artist,item)=>{
                if artist {
                    if let (Some(c),Some(row))=(item,e.credits.get_mut(e.artist_row)){*row=(c.title,c.id);}
                }else{
                    e.new_fields[2]=item.as_ref().map(|c|c.title.clone()).unwrap_or_default();
                    if item.is_none(){e.new_fields[3].clear();e.disc.clear()}
                    e.new_album=item;
                }
                e.cards.clear();e.note.clear();e.rights=false;
            }
            Action::Lookup(row)=>{
                let Some(token)=token else{return Task::none()};
                let artist=row.is_some();
                e.artist_row=row.unwrap_or(0);
                let q=if artist{e.credits.get(e.artist_row).map(|v|v.0.trim().to_owned()).unwrap_or_default()}
                    else{e.new_fields[2].trim().to_owned()};
                if q.is_empty(){e.note="Введите имя или название".into();return Task::none()}
                return e.work(Busy::Search,move||{
                    let id=q.split("/album/").last().unwrap_or("").split(&['/','?','#'][..]).next().unwrap_or("");
                    let cards=if artist {
                        api::search_mixed(&q,"artist",None,24,&token)?.artists
                    } else if !id.is_empty()&&id.bytes().all(|b|b.is_ascii_digit()){
                        api::albums_by_ids(&[id.to_owned()],&token)?.into_iter().map(|x|x.0).collect()
                    } else {api::search_albums(&q,&token)?.into_iter().map(|x|x.0).collect()};
                    Ok(Outcome::Cards(artist,cards))
                })
            }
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
                if e.creating {
                    e.selected = None;
                    e.rights = false;
                    e.revision = 0;
                    e.history.clear();
                    e.note.clear();
                    return operation::focus(Id::new("new-song"));
                }
                e.selected = None;
                e.words = None;
                e.picture = None;
                e.album_art = None;
                e.use_album = false;
                e.rights = false;
                e.file = None;
                e.source = None;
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
            Action::Prepare if e.creating && e.selected.is_none() => {
                let Some(file) = e.file.clone() else { return Task::none() };
                    let Some(artists)=library::credits(&e.credits)else{
                        e.note="Нужно от 1 до 8 исполнителей без повторов. Неизвестные ID можно пропустить. Имя до 80 символов, все имена вместе до 180.".into();return Task::none()
                    };
                    let title=e.new_fields[0].trim();
                    if title.is_empty() || title.encode_utf16().count()>160 || title.encode_utf16().count()+library::credit_title(&artists).encode_utf16().count()>237 {
                        e.note="Проверьте название песни, максимум 160 символов и 237 вместе с исполнителями".into(); return Task::none()
                    }
                    if !e.new_fields[2].trim().is_empty() && e.new_album.is_none(){
                        e.note="Выберите альбом из списка или нажмите «Без альбома»".into(); return Task::none()
                    }
                    for (s,max) in [(&e.disc,2),(&e.new_fields[3],3)]{
                        if !s.trim().is_empty() && (e.new_album.is_none() || s.trim().starts_with('0') ||
                            s.trim().len()>max || !s.trim().bytes().all(|b|b.is_ascii_digit())){
                            e.note="Укажите диск от 1 до 99 и номер от 1 до 999 или оставьте поля пустыми.".into();return Task::none()
                        }
                    }
                if let Err(note) = e.prepare(&file) {
                    e.note = note;
                    return Task::none();
                }
                return e.remote(Busy::History, token);
            }
            Action::SavePrivate if e.creating => {
                let Some(file) = e.file.clone() else { return Task::none() };
                let draft = match e.personal_draft() {
                    Ok(draft) => draft,
                    Err(note) => { e.note = note; return Task::none() }
                };
                let owner = e.owner.clone();
                return e.work(Busy::Private, move || {
                    personal_song::save_preview(&owner, draft, &file.bytes)?;
                    Ok(Outcome::PrivateSaved)
                });
            }
            Action::ImportFinder if e.selected.is_none() && !e.creating => {
                let hwnd = self.hwnd;
                return e.work(Busy::Finder, move || {
                    let Some(path) = pick::finder_manifest(hwnd) else {return Ok(Outcome::Finder(None))};
                    let draft = finder::read(&path)?;
                    if let Some(version) = draft.edit_version() {
                        if library::refresh() != Some(version) {
                            return Err("Не удалось подтвердить версию каталога. Обновите пакет в Finder.".into());
                        }
                    }
                    Ok(Outcome::Finder(Some(Box::new(draft))))
                });
            }
            Action::File if e.selected.is_some() || e.creating => {
                let hwnd = self.hwnd;
                e.rights = false;
                let tags = e.creating;
                return e.work(Busy::File, move || {
                    let Some(path) = pick::library_mp3(hwnd) else { return Ok(Outcome::File(None)) };
                    let file = Arc::new(library_mp3::read(&path)?);
                    let (title, artist, _) = if tags { personal_song::probe(&path).unwrap_or_default() }
                        else { Default::default() };
                    Ok(Outcome::File(Some((file, path, title, artist))))
                });
            }
            Action::AddWords if e.selected.is_some() => {
                let Some(edition) = e.selected.as_ref().and_then(Edition::new) else { return Task::none(); };
                let uid = e.owner.clone();
                let create = e.creating;
                return e.work(Busy::WordsFile, move || {
                    if create { return Ok(Outcome::WordsFile(Some((String::new(),0,String::new())))); }
                    let state = library_api::reconcile(&uid,&edition)?;
                    Ok(Outcome::WordsFile(Some((state.draft.unwrap_or(state.current.text),state.base,state.note))))
                });
            }
            Action::WordRevisions if !e.creating => {
                let Some(edition) = e.selected.as_ref().and_then(Edition::new) else { return Task::none(); };
                let (uid,grant)=(e.owner.clone(),e.grant.clone());
                return e.work(Busy::WordsFile,move || library_api::lyrics_history(&uid,&grant,&edition).map(Outcome::WordRevisions));
            }
            Action::RestoreWords(index) => {
                let Some(revision) = e.words_revisions.get(index) else { return Task::none(); };
                let before = e.words.as_ref().map(|w|w.text()).unwrap_or_default();
                let changed = before.lines().zip(revision.text.lines()).filter(|(a,b)|a!=b).count()
                    + before.lines().count().abs_diff(revision.text.lines().count());
                e.words_undo = Some((before,e.words_base));
                e.words = Some(text_editor::Content::with_text(&revision.text));
                e.words_base = e.words_revisions.first().map(|r|r.version);
                e.note = format!("Редакция №{} · Изменено строк {}. Проверьте текст перед публикацией.",revision.version,changed);
                e.rights = false;
            }
            Action::UndoWords => {
                if let Some((raw,base))=e.words_undo.take() {
                    e.words = Some(text_editor::Content::with_text(&raw));
                    e.words_base = base;
                    e.rights = false;
                    e.note = "Вернули предыдущий текст".into();
                }
            }
            Action::EditWords(action) => {
                if let Some(words) = &mut e.words {
                    if action.is_edit() {
                        e.rights = false;
                        e.note.clear();
                    }
                    if let text_editor::Action::Edit(text_editor::Edit::Paste(raw)) = &action {
                        if let Err(note) = manual_lyrics::normalize(raw) {
                            e.note = note.into();
                            return Task::none();
                        }
                    }
                    words.perform(action);
                }
            }
            Action::ImportWords if e.selected.is_some() => {
                let hwnd = self.hwnd;
                let Some(edition)=e.selected.as_ref().and_then(Edition::new) else {return Task::none();};
                let (uid,base) = (e.owner.clone(),e.words_base.or_else(|| e.creating.then_some(0)));
                return e.work(Busy::WordsFile, move || {
                    let file = pick::song_text(hwnd);
                    let Some(raw) = file.as_deref().map(manual_lyrics::import).transpose()? else {
                        return Ok(Outcome::WordsFile(None));
                    };
                    let base = match base { Some(v) => v, None => library_api::reconcile(&uid,&edition)?.base };
                    Ok(Outcome::WordsFile(Some((raw,base,"Проверьте текст перед публикацией".into()))))
                });
            }
            Action::OnlyWords if !e.creating => return e.send_words(),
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
            Action::Rights if e.file.is_some() || e.words.is_some() || e.edit_version.is_some()=>e.rights=!e.rights,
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
                        if matches!(kind, Busy::Publish | Busy::History | Busy::Revoke | Busy::Edit) {
                            e.revision = 0;
                            e.rights = false;
                        }
                        e.note = err;
                    }
                    Ok(Outcome::Finder(None)) => {}
                    Ok(Outcome::Finder(Some(draft))) => {
                        match draft.editor() {
                            Ok(mut next) => {
                                next.owner=e.owner.clone();
                                next.grant=e.grant.clone();
                                *e=next;
                                if e.creating {return operation::focus(Id::new("new-song"))}
                            }
                            Err(note)=>e.note=note,
                        }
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
                    Ok(Outcome::WordsFile(Some((raw,base,note)))) => {
                        e.words_undo = e.words.as_ref().map(|w|(w.text(),e.words_base));
                        e.words = Some(text_editor::Content::with_text(&raw));
                        e.words_base = Some(base);
                        e.rights = false;
                        e.note = note;
                        return operation::focus(Id::new("library-words"));
                    }
                    Ok(Outcome::WordsFile(None)) => {}
                    Ok(Outcome::WordRevisions(records)) => {
                        e.note = if records.is_empty() {"История пока пуста".into()} else {"Выберите редакцию для сравнения".into()};
                        e.words_revisions = records;
                    }
                    Ok(Outcome::WordsPublished(local)) => {
                        e.rights = false;
                        e.words = None;
                        e.words_base = None;
                        e.words_revisions.clear();
                        e.words_undo = None;
                        e.note = "Текст сохранён для всех. Аудио и обложка не изменились.".into();
                        e.note.push_str(local.apply(&mut self.manual));
                    }
                    Ok(Outcome::Picture(p)) => {
                        if let Some(p) = p {
                            e.picture = Some(p);
                            e.rights = false;
                        }
                    }
                    Ok(Outcome::Cards(artist,items))=>{
                        e.cards_artist=artist;e.cards=items;
                        e.note=if e.cards.is_empty(){"Ничего не найдено".into()}else{"Выберите из списка".into()};
                    }
                    Ok(Outcome::PrivateSaved) => {
                        let owner = e.owner.clone();
                        self.studio.editor = None;
                        self.dialog = None;
                        return Task::batch([self.load_songs(owner), self.notify_quick("Сохранено в «Моих треках» на компьютере".to_owned())]);
                    }
                    Ok(Outcome::File(Some((file, path, title, artist)))) => {
                        e.source = Some(path);
                        e.file = Some(file);
                        e.rights = false;
                        if e.creating {
                            e.fill_metadata(title, artist);
                            e.selected = None;
                            e.revision = 0;
                            e.history.clear();
                            return operation::focus(Id::new("new-song"));
                        }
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

                        self.studio.playing = None;
                        if self.active && self.is_playing() {
                            let _ = self.handle(Message::Toggle);
                        }
                        if let Some(p) = &self.player {
                            p.play_excerpt(audio, if self.muted { 0. } else { self.volume });
                        }
                    }
                    Ok(Outcome::Remote(reply, card, words)) => {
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
                            Reply::Edited(version,checked)=>{
                                e.edit_version=None;e.revision=0;e.history.clear();e.cards.clear();
                                if let Some(t)=&mut e.selected{library::enrich(t);}
                                e.note=if checked{format!("Связи обновлены · каталог №{version}. Аудио и обложка сохранены.")}
                                    else{format!("Сервер принял правки · №{version}. Обновите историю для проверки.")};
                            }
                            Reply::History(version, list) => {
                                e.revision = version;
                                e.history = list;
                                e.refresh_duplicate();
                            }
                            Reply::Published(version, duplicate, checked) => {
                                e.creating=false;
                                e.duplicate = None;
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
                        if let Some(result) = words {
                            e.file = None;
                            e.picture = None;
                            match result {
                                Ok(local) => {
                                    e.note.push_str(" Текст сохранён для всех.");
                                    e.words = None;
                                    e.words_base = None;
                                    e.words_revisions.clear();
                                    e.words_undo = None;
                                    e.note.push_str(local.apply(&mut self.manual));
                                }
                                Err(error) => {
                                    e.note = format!("MP3 принят. Текст не опубликован. {error} Повторите «Сохранить у всех» для текста без MP3.");
                                }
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
fn credit_form(e:&Editor,album:bool)->Element<'_,Message>{
    let idle=e.busy.is_none();
    let details = e.details || !e.creating;
    let mut list=column![
        text_input("Название песни",&e.new_fields[0]).id(Id::new("new-song"))
            .on_input_maybe(idle.then_some(|s|msg(Action::NewField(0,s)))).style(ui::input).size(15).padding(10),
        text("Исполнители").size(17).font(ui::font_medium()),
    ].spacing(8);
    if details {
        list = list.push(text("Первый исполнитель основной. Неизвестные ID можно пропустить.").size(13).color(ui::c().muted));
    }
    for (i,(name,id)) in e.credits.iter().enumerate(){
        let mut line=row![
            text_input(if i==0{"Основной исполнитель"}else{"Участник"},name)
                .on_input_maybe(idle.then_some(move|s|msg(Action::ArtistField(i,false,s)))).style(ui::input).size(14).padding(10),
        ].spacing(6);
        if details {
            line = line.push(text_input("ID",id).width(106.).on_input_maybe(idle.then_some(move|s|msg(Action::ArtistField(i,true,s)))).style(ui::input).size(14).padding(10));
        }
        line = line.push(pill("Найти",Action::Lookup(Some(i)),idle && !name.trim().is_empty(),false));
        if e.credits.len()>1{line=line.push(pill("Убрать",Action::RemoveArtist(i),idle,false))}
        list=list.push(line);
        if e.cards_artist && i==e.artist_row{
            for c in e.cards.iter().take(24){
                list=list.push(button(text(format!("{} · {} · #{}",c.title,c.subtitle,c.id)).size(14))
                    .style(ui::secondary).on_press_maybe(idle.then(||msg(Action::Attach(true,Some(c.clone()))))));
            }
        }
    }
    if e.creating {
        list = list.push(pill(if details { "Скрыть дополнительные поля" } else { "Дополнительно" }, Action::Details, idle, false));
    }
    if details && e.credits.len()<8{list=list.push(pill("Добавить исполнителя",Action::AddArtist,idle,false))}
    if details && album{
        list=list.push(text("Положение в альбоме").size(16).font(ui::font_medium()))
            .push(row![
                text_input("Диск",&e.disc).on_input_maybe(idle.then_some(|s|msg(Action::Disc(s)))).style(ui::input).size(15).padding(10),
                text_input("Номер трека на диске",&e.new_fields[3]).on_input_maybe(idle.then_some(|s|msg(Action::NewField(3,s)))).style(ui::input).size(15).padding(10),
            ].spacing(8))
            .push(text("Необязательно. Пустое поле снимает ручную привязку.").size(13).color(ui::c().muted));
    }
    list.into()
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
        let Some(e) = self.studio.editor.as_ref().filter(|e| self.studio.admin_stamp() == Some(e.grant.as_str())
            && self.uid.as_deref() == Some(e.owner.as_str())) else {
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
        if let (Some(t),Some(base))=(e.selected.as_ref(),e.edit_version){
            body=body.push(text("Изменить связи записи").size(20).font(ui::font_medium()))
                .push(text(format!("Каталог №{base} · трек #{} · {}",t.id,t.album.as_ref()
                    .map(|a|format!("{} · #{}",e.new_fields[2],a)).unwrap_or_else(||"Без альбома".to_owned()))).size(14).color(colors.muted))
                .push(credit_form(e,t.album.is_some()))
                .push(text("Обновятся название, участники и расположение трека. Альбом, обложка, аудио и текст сохранятся.").size(14).color(colors.muted));
            let check=if e.rights{"✓ Могу опубликовать эти правки для всех"}else{"○ Могу опубликовать эти правки для всех"};
            body=body.push(pill(check,Action::Rights,idle,false))
                .push(row![
                    pill("Назад",Action::EditLinks(false),idle,false),
                    pill("Сохранить для всех",Action::PublishLinks,idle && e.rights && base==e.revision,true),
                ].spacing(8).wrap());
        }else if let Some(t) = e.selected.as_ref() {
            body = body.push(self.edition_tile(t, false));
            if let Some((id, exact)) = &e.duplicate {
                let warning = if *exact {
                    format!("Этот MP3 уже есть в записи #{id}. Повторная загрузка отключена.")
                } else {
                    format!("Похожая запись #{id}. Проверьте, что это другая версия трека.")
                };
                body = body.push(text(warning).size(14).color(colors.accent));
            }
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
                let title = if add && !e.creating {
                    "Заменить трек для всех?"
                } else if add {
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
                    if e.creating && t.album.is_some(){
                        body=body.push(text(format!("Диск {} · номер {}",
                            if e.disc.is_empty(){"авто"}else{&e.disc},
                            if e.new_fields[3].is_empty(){"авто"}else{&e.new_fields[3]})).size(14).color(colors.muted));
                    }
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
                    if let Ok(Some(words)) = e.text_for_edition() {
                        body = body.push(text(format!("Текст песни · {} строк", words.lines().count())).size(15).color(colors.accent));
                    }
                    body=body.push(text("MP3 с тегами и выбранная обложка станут общедоступны на GitHub. Если добавлен текст, он будет опубликован в ASIS вместе с записью.").size(14).color(colors.muted));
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
                            if add && !e.creating {
                                "Заменить трек"
                            } else if add {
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
                    pill(if e.creating { "Изменить карточку" } else { "Сменить трек" }, Action::Change, idle, false),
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
                if matched && !e.creating {
                    controls=controls.push(pill("Изменить связи",Action::EditLinks(true),idle && e.can_revoke(),false));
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
                            text("Слушать с").size(14).color(colors.muted),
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
                    body = body.push(text("Только для предпрослушивания. Трек загружается целиком.").size(13).color(colors.muted));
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
                } else {
                    body = body.push(
                        text("Можно опубликовать только текст или добавить MP3 до 48 МБ.")
                            .size(14)
                            .color(colors.muted),
                    );
                }
                let mut options = row![text("Текст песни").size(16).font(ui::font_medium()).color(colors.text)]
                    .spacing(8).align_y(Alignment::Center);
                if e.words.is_none() {
                    options = options.push(pill("Открыть редактор", Action::AddWords, idle, false));
                }
                options = options.push(pill("TXT / LRC", Action::ImportWords, idle, false));
                if e.words.is_some() && !e.creating {
                    options = options.push(pill("История текста",Action::WordRevisions,idle,false));
                    if let Some(base)=e.words_base.filter(|v|*v>0) {
                        options = options.push(text(format!("ASIS · №{base}")).size(13).color(colors.muted));
                    }
                    for (i,record) in e.words_revisions.iter().take(6).enumerate() {
                        options = options.push(button(text(format!("№{}",record.version))).style(ui::secondary)
                            .on_press_maybe(idle.then(||msg(Action::RestoreWords(i)))));
                    }
                }
                if e.words_undo.is_some() {
                    options = options.push(pill("Отменить замену",Action::UndoWords,idle,false));
                }
                body = body.push(options.wrap().vertical_spacing(6));
                if let Some(words) = &e.words {
                    let editor = text_editor(words)
                        .id(Id::new("library-words"))
                        .placeholder("Введите слова или вставьте текст с метками LRC")
                        .size(15).font(ui::font_lyrics()).padding(12).height(150);
                    let editor = if idle {
                        editor.on_action(|a| msg(Action::EditWords(a)))
                    } else { editor };
                    body = body.push(editor);
                }
                let words = e.text_for_edition();
                if let Err(error) = &words {
                    body = body.push(text(error.clone()).size(13).color(colors.accent));
                }
                let has_text = matches!(words, Ok(Some(_)));
                if has_text {
                    body = body.push(text("После публикации общая версия заменит ваш личный текст этого трека.").size(13).color(colors.muted));
                }
                if e.file.is_some() || has_text {
                    let consent = match (e.file.is_some(), has_text) {
                        (true, true) => "Могу опубликовать запись, обложку и текст для всех",
                        (true, false) => "Могу опубликовать запись и обложку для всех",
                        _ => "Могу опубликовать этот текст для всех",
                    };
                    let check = row![
                        text(if e.rights { "✓" } else { "○" }).size(21).color(colors.accent),
                        text(consent).size(14).color(colors.text)
                    ].spacing(10).align_y(Alignment::Center);
                    body = body.push(button(check).padding([6, 4]).style(ui::row)
                        .on_press_maybe(idle.then(|| msg(Action::Rights))));
                    let mut publish = row![].spacing(8);
                    if e.file.is_some() {
                        publish = publish.push(pill(if e.creating { "Загрузить в библиотеку ASIS" } else { "Заменить трек" },
                            Action::Ask(true), idle && e.can_publish(), true));
                        if e.creating {
                            publish = publish.push(pill("Сохранить только у себя", Action::SavePrivate, idle, false));
                        }
                    }
                    if has_text && !e.creating {
                        publish = publish.push(pill(if e.file.is_some() { "Только текст для всех" } else { "Сохранить у всех" },
                            Action::OnlyWords, !e.creating && idle && e.rights, e.file.is_none()));
                    }
                    body = body.push(publish.wrap().vertical_spacing(6));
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
        } else if e.creating {
            let picked = e.file.is_some();
            body = body.push(row![
                pill(if picked { "Другой MP3" } else { "Выбрать MP3" }, Action::File, idle, !picked),
                text(e.file.as_ref().map_or("До 48 МБ", |f| f.name.as_str())).size(15),
            ].spacing(10).align_y(Alignment::Center))
            .push(text("Проверьте карточку. Для общей публикации потребуется подтверждение. Личная копия останется на компьютере.").size(14).color(colors.muted));
            body=body.push(credit_form(e,e.new_album.is_some()))
                .push(row![
                    text_input("Альбом, ссылка или ID",&e.new_fields[2]).id(Id::new("new-album"))
                        .on_input_maybe(idle.then_some(|s|msg(Action::NewField(2,s)))).style(ui::input).size(15).padding(10),
                    pill("Найти",Action::Lookup(None),idle,false),
                    pill("Без альбома",Action::Attach(false,None),idle,false),
                ].spacing(8));
            if !e.cards_artist{
                for c in e.cards.iter().take(24){
                    body=body.push(button(text(format!("{} · {} · #{}",c.title,c.subtitle,c.id)).size(14))
                        .style(ui::secondary).on_press_maybe(idle.then(||msg(Action::Attach(false,Some(c.clone()))))));
                }
            }
            body=body.push(text(e.new_album.as_ref().map(|a|format!("Обложка альбома · #{}",a.id))
                .unwrap_or_else(||"Без альбома · выберите свою обложку в редакторе".to_owned())).size(14).color(colors.muted))
                .push(row![
                    pill("Загрузить в библиотеку ASIS",Action::Prepare,idle && picked,true),
                    pill("Сохранить только у себя",Action::SavePrivate,idle && picked,false),
                    pill("К поиску",Action::BackToSearch,idle,false),
                ].spacing(8).wrap().vertical_spacing(6));
        } else {
            body = body.push(row![
                pill("Добавить запись",Action::Create(None,Vec::new()),idle,true),
                pill("Открыть пакет Finder",Action::ImportFinder,idle,false),
            ].spacing(8).wrap().vertical_spacing(8))
                .push(
                    text("Изменить существующую запись или текст")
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
    fn new_record_preserves_album_tags_consent_and_retry_identity() {
        let art = "music-avatars.music.yandex.net/get-music-content/123/img.a.77-1/%%";
        let file = Arc::new(Checked {
            name: "test.mp3".into(), ms: 98100, hash: "a".repeat(64),
            bytes: Arc::from([0; 1024]), tagged: true,
        });
        let mut e = Editor::default();
        e.creating = true;
        e.credits = vec![("Исполнитель альбома".into(), "45".into())];
        e.new_album = Some(api::Card {
            id: "77".into(), title: "Альбом".into(), subtitle: String::new(), cover: Some(art.into()),
        });
        e.new_fields[2] = "Альбом".into();
        e.fill_metadata("Название".into(), "Другой".into());
        e.file = Some(file.clone());
        e.source = Some("test.mp3".into());
        e.prepare(&file).unwrap();
        let id = e.selected.as_ref().unwrap().id.clone();
        assert_eq!(e.current_art().as_deref(), Some(art));
        assert_eq!(e.selected.as_ref().unwrap().album.as_deref(), Some("77"));
        let local = e.personal_draft().unwrap();
        assert_eq!(local.title, "Название");
        assert_eq!(local.artist, "Исполнитель альбома");
        assert_eq!(local.artist_id, "45");
        assert!(local.id.is_none() && !e.can_publish());
        e.rights = true;
        e.revision = 42;
        assert!(e.can_publish());
        e.duplicate = Some(("123".into(), true));
        assert!(!e.can_publish());
        e.prepare(&file).unwrap();
        assert_eq!(e.selected.as_ref().unwrap().id, id);
        assert!(!e.rights && !e.can_publish());
    }

    #[test]
    fn local_draft_needs_credits_and_keeps_user_corrections() {
        let mut e = Editor::default();
        e.credits.push(Default::default());
        assert!(e.personal_draft().is_err());
        e.fill_metadata("Песня".into(), "Артист".into());
        e.new_fields[0] = "Исправлено".into();
        e.fill_metadata("Тег".into(), "Другой".into());
        let draft = e.personal_draft().unwrap();
        assert_eq!(draft.title, "Исправлено");
        assert_eq!(draft.artist, "Артист");
        assert!(e.selected.is_none() && !e.posting());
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
        e.words = Some(text_editor::Content::with_text("Тестовая строка"));
        assert_eq!(e.text_for_edition().unwrap().as_deref(), Some("Тестовая строка"));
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
        assert!(!e.can_publish() && !e.rights && e.words.is_none() && e.file.is_none() && e.revision == 0);
        assert!(!format!("{:?}", msg(Action::Query("private".into()))).contains("private"));
    }
}
