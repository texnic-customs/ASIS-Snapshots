//! Per-account, per-recording lyric overrides. No clipboard access before a user gesture.
use crate::{api, ui, App, Message};
use iced::widget::{button, column, container, operation, row, text, text_editor, Id, Space};
use iced::{Alignment, Border, Element, Length, Task};
use sha2::{Digest, Sha256};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};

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

pub(crate) fn parse(raw: &str) -> Result<api::Lyrics, &'static str> {
    let mut lines = api::parse_lrc(raw);
    if !lines.iter().any(|(_, words)| !words.is_empty()) {
        return Err("Введите хотя бы одну строку.");
    }
    // Avoid invalid seek times even when the clipboard contains malformed LRC.
    for (time, _) in &mut lines {
        if time.is_some_and(|s| !s.is_finite() || !(0.0..86400.0).contains(&s)) { *time = None; }
    }
    let lyrics = api::Lyrics { lines, source: SOURCE, authors: Vec::new(), view: None };
    // Keep an author's free-form line breaks and the editable file untouched.
    // Imported word-timed LRC is grouped only in the display copy.
    Ok(if lyrics.synced() { crate::lyrics::phrases(lyrics) } else { lyrics })
}

pub(crate) fn read(path: &Path) -> Option<String> {
    let mut raw = String::new();
    std::fs::File::open(path).ok()?.take((MAX_BYTES + 1) as u64).read_to_string(&mut raw).ok()?;
    normalize(&raw).ok()
}

pub(crate) fn write(path: &Path, raw: &str) -> io::Result<()> {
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
}

impl Draft {
    fn new(saved: Option<&str>) -> Self {
        Self {
            content: text_editor::Content::with_text(saved.unwrap_or("")),
            waiting: saved.is_none(),
            note: "",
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

    fn edit(&mut self, action: text_editor::Action) {
        if action.is_edit() {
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
    revision: u64,
    pub saved: Option<String>,
    pub failed: bool,
    draft: Option<Draft>,
    removing: bool,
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
    }

    pub fn revision(&self) -> u64 { self.revision }

    pub fn cancel(&mut self) -> bool {
        let had = self.draft.is_some() || self.removing;
        self.draft = None;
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
        if !self.manual.active(self.uid.as_deref(), track) {
            let track = track.map(str::to_owned);
            self.manual.bind(self.uid.clone(), track);
            self.clear_lyric_cache();
        } else if !self.lyrics_visible() || self.lyrics_closing.is_some() {
            self.cancel_lyric_edit();
        }
    }

    pub fn cancel_lyric_edit(&mut self) -> bool {
        (self.manual.draft.is_some() || self.manual.removing) && self.manual.cancel()
    }

    pub fn manual_action(&mut self, rev: u64, action: Action) -> Task<Message> {
        let id = self.current_track().map(|t| t.id.as_str());
        if !self.lyrics_visible() || self.lyrics_closing.is_some() ||
            !self.manual.accept(rev, self.uid.as_deref(), id) {
            return Task::none();
        }
        let Some((id, words)) = self.lyrics.as_ref().filter(|(known, _)| Some(known.as_str()) == id) else {
            return Task::none();
        };
        match action {
            Action::Retry if words.is_none() && self.manual.draft.is_none() => {
                self.manual.invalidate();
                self.clear_lyric_cache();
                return self.lyrics_sync();
            }
            Action::Open if self.manual.draft.is_none() && (words.is_none() || self.manual.saved.is_some()) => {
                self.manual.cancel();
                let rev = self.manual.revision;
                self.manual.draft = Some(Draft::new(self.manual.saved.as_deref()));
                let focus = operation::focus(Id::new(EDITOR));
                if self.manual.saved.is_none() {
                    let paste = iced::clipboard::read().map(move |d| Message::ManualLyrics(rev, Action::Clipboard(d)));
                    return Task::batch([focus, paste]);
                }
                return focus;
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
                self.manual.cancel();
                self.manual.saved = Some(raw);
                self.clear_lyric_cache();
                self.lyrics = Some((id, Some(parsed)));
                return self.notify_quick("Текст сохранён на этом компьютере".into());
            }
            Action::Cancel => { self.cancel_lyric_edit(); }
            Action::AskRemove if self.manual.saved.is_some() && self.manual.draft.is_none() => {
                self.manual.cancel();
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

    pub fn editor(&self) -> Option<Element<'_, Message>> {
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
            text("Мой текст").font(ui::font_headline()).size(21).color(ui::c().text),
            text("Проверьте строки перед сохранением. Текст останется на этом компьютере в вашем профиле ASIS.")
                .size(14).color(ui::c().muted),
            editor,
        ].height(Length::Fill).spacing(11);
        if !draft.note.is_empty() {
            body = body.push(text(draft.note).size(14).color(ui::c().accent));
        }
        body = body.push(row![
            Space::new().width(Length::Fill),
            self.button("Отмена", Action::Cancel, false),
            self.button("Сохранить", Action::Save, true),
        ].spacing(10));
        Some(container(container(body).max_width(780)).height(Length::Fill).center_x(Length::Fill).into())
    }

    pub fn controls(&self) -> Element<'_, Message> {
        let buttons = if self.removing {
            row![
                text("Вернуться к автоматическому поиску?").size(14).color(ui::c().text),
                self.button("Отмена", Action::Cancel, false),
                self.button("Убрать текст", Action::Remove, true),
            ]
        } else {
            row![
                text("Мой текст").size(14).color(ui::c().muted),
                self.button("Изменить", Action::Open, false),
                self.button("Убрать", Action::AskRemove, false),
            ]
        };
        container(buttons.spacing(9).align_y(Alignment::Center).wrap().vertical_spacing(6)).center_x(Length::Fill).into()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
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
