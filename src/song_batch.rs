//! Windows batch operations. The preview never writes anything; the worker's
//! cancellation token doubles as an identity across account changes and logout.
use super::*;
use files::batch::{self as import, Report};
use iced::widget::column;
use std::sync::atomic::AtomicBool;

#[path = "music_zip.rs"]
mod archive;

const PAGE: usize = 32;

#[derive(Default)]
pub(super) struct State {
    phase: Phase,
    stop: Arc<AtomicBool>,
}

#[derive(Default)]
enum Phase {
    #[default]
    Idle,
    Dropped(Vec<PathBuf>),
    Zip(Selection, Quality),
    Working(&'static str, usize, usize),
    List(Report,usize),
    Imported(usize, usize, bool),
    Exported(archive::Outcome),
    Error(String),
}

enum Selection {
    Favorites(Vec<String>),
    List(String, Vec<Track>),
}

impl Selection {
    fn title(&self) -> &str {
        match self { Self::Favorites(_) => "Мне нравится", Self::List(title,_) => title }
    }

    fn len(&self) -> usize {
        match self { Self::Favorites(v) => v.len(), Self::List(_,v) => v.len() }
    }

    fn resolve(self, token: &str, stop: &AtomicBool) -> Vec<Track> {
        match self {
            Self::List(_,tracks) => tracks,
            Self::Favorites(ids) => {
                // Likes is lazily paginated on screen. Resolve every public ID,
                // leaving holes for unavailable tracks to preserve numbering.
                let mut out = Vec::with_capacity(ids.len());
                for page in ids.chunks(100) {
                    if stop.load(Ordering::Relaxed) { break; }
                    let safe = page.iter().filter(|id| sharing::public_track_id(id)).cloned().collect::<Vec<_>>();
                    let mut found = api::tracks_by_ids(&safe,token).unwrap_or_default();
                    for id in page {
                        let track = found.iter().position(|t| t.id == *id).map(|pos| found.swap_remove(pos));
                        out.push(track.unwrap_or_default());
                    }
                }
                out
            }
        }
    }
}

impl Drop for State {
    fn drop(&mut self) { self.stop.store(true,Ordering::Relaxed); }
}

#[derive(Clone)]
pub(crate) enum Command {
    Drop(PathBuf),
    Folder,
    Review,
    Inspect,
    Zip,
    SaveZip,
    Toggle(usize),
    Select(bool),
    Page(usize),
    Save,
    Step(Arc<AtomicBool>, Change),
}

#[derive(Clone)]
pub(crate) enum Change {
    Cancelled,
    Progress(usize,usize),
    Preview(Arc<Report>),
    Imported(usize,usize),
    Archive(archive::Outcome),
    Error(String),
}

fn cmd(command: Command) -> Message { msg(Action::Batch(Box::new(command))) }

impl State {
    pub(super) fn busy(&self) -> bool { matches!(self.phase,Phase::Working(..)) }
    pub(super) fn cancel_busy(&self) -> bool {
        if !self.busy() { return false; }
        self.stop.store(true,Ordering::Relaxed);
        true
    }

    fn run(&mut self, label: &'static str, job: impl FnOnce(&AtomicBool, &mut dyn FnMut(usize,usize)) -> Change + Send + 'static) -> Task<Message> {
        let (tx,rx) = mpsc::unbounded();
        self.phase = Phase::Working(label,0,0);
        self.stop = Arc::new(AtomicBool::new(false));
        let stop = self.stop.clone();
        let marker = stop.clone();
        std::thread::spawn(move || {
            let mut last = Instant::now();
            let progress = &mut |i,n| {
                if i == 1 || i == n || last.elapsed() >= Duration::from_millis(100) {
                    last = Instant::now();
                    if tx.unbounded_send(Change::Progress(i,n)).is_err() { stop.store(true,Ordering::Relaxed); }
                }
            };
            let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| job(&stop,progress)))
                .unwrap_or_else(|_| Change::Error("Операция прервана. Проверьте выбранные файлы.".into()));
            let _ = tx.unbounded_send(result);
        });
        Task::stream(rx).map(move |step| cmd(Command::Step(marker.clone(),step)))
    }
}

impl App {
    pub(crate) fn song_drops(&self) -> Subscription<Message> {
        if self.uid.is_none() || !matches!(self.screen,Screen::Main(_)) { return Subscription::none(); }
        event::listen_with(|event,_,_| match event {
            Event::Window(window::Event::FileDropped(path)) => Some(cmd(Command::Drop(path))),
            _ => None,
        })
    }

    pub(crate) fn archive_item(&self) -> Option<(ui::Glyph,String,Message,bool)> {
        let list = self.playlist.as_ref()?;
        if self.uid.is_none() || self.offline || self.playlist_tracks.is_empty() || list.source == Source::Artist ||
          self.album.as_ref().is_some_and(|a| list.source == Source::Album && a.kind != AlbumKind::Music) { return None; }
        Some((ui::DOWNLOAD, "Скачать всё в ZIP".into(),cmd(Command::Zip),false))
    }

    pub(crate) fn likes_archive_button(&self) -> Element<'_,Message> {
        let active = self.uid.is_some() && !self.offline && !self.liked_ids.is_empty();
        hint(button(text("ZIP").size(13).font(ui::font_medium())).style(ui::secondary)
            .padding([8,10]).on_press_maybe(active.then(||cmd(Command::Zip))),"Скачать всё в ZIP")
    }

    pub(crate) fn folder_button(&self) -> Element<'_,Message> {
        pill(ui::PLUS,"Из папки",self.uid.is_some().then(||cmd(Command::Folder)),false)
    }

    pub(super) fn duplicate_button(&self) -> Element<'_,Message> {
        pill(ui::SEARCH,"Найти дубли",Some(cmd(Command::Review)),false)
    }

    pub(super) fn batch_action(&mut self, action: Command, owner: String) -> Task<Message> {
        if let Command::Step(marker,step) = action {
            let state = &mut self.songs.batch;
            if !Arc::ptr_eq(&marker,&state.stop) || !state.busy() { return Task::none(); }
            let stopped = marker.load(Ordering::Relaxed);
            state.phase = match step {
                Change::Progress(i,n) => {
                    if let Phase::Working(_,ref mut index,ref mut total) = state.phase { *index = i; *total = n; }
                    return Task::none();
                }
                Change::Cancelled => {
                    self.finish_editor();
                    return Task::none();
                }
                Change::Preview(report) if !stopped => Phase::List(Arc::unwrap_or_clone(report),0),
                Change::Preview(_) => {
                    self.finish_editor();
                    return Task::none();
                }
                Change::Imported(saved,failed) => {
                    state.phase = Phase::Imported(saved,failed,stopped);
                    return self.load_songs(owner);
                }
                Change::Archive(outcome) => Phase::Exported(outcome),
                Change::Error(note) => Phase::Error(note),
            };
            return Task::none();
        }
        if self.songs.batch.busy() || self.songs.form.is_some() || !matches!(self.dialog,None|Some(Dialog::Songs)) {
            return Task::none();
        }
        let hwnd = self.hwnd;
        self.menu = None;
        self.page_menu = None;
        let state = &mut self.songs.batch;
        match action {
            Command::Drop(path) => {
                match &mut state.phase {
                    Phase::Dropped(paths) if paths.len()<5000 => paths.push(path),
                    Phase::Idle | Phase::Imported(..) | Phase::Error(_) | Phase::Exported(_) => {
                        state.phase = Phase::Dropped(vec![path]);
                    }
                    _ => return Task::none(),
                }
                self.dialog = Some(Dialog::Songs);
            }
            Command::Review | Command::Folder | Command::Inspect => {
                self.dialog = Some(Dialog::Songs);
                let pick = matches!(action,Command::Folder);
                let mut paths = if matches!(action,Command::Inspect) {
                    let Phase::Dropped(paths) = &mut state.phase else { return Task::none(); };
                    std::mem::take(paths)
                } else { Vec::new() };
                return state.run("Проверяем файлы и ищем совпадения",move |stop,progress| {
                    if pick {
                        let Some(folder) = pick::folder(hwnd,"Папка с музыкой") else { return Change::Cancelled; };
                        paths.push(folder);
                    }
                    Change::Preview(Arc::new(import::scan_files(&owner,paths,stop,progress)))
                });
            }
            Command::Toggle(i) => {
                if let Phase::List(report,_) = &mut state.phase {
                    if let Some(item) = report.items.get_mut(i).filter(|v|v.id.is_none()) { item.selected = !item.selected; }
                }
            }
            Command::Select(all) => {
                if let Phase::List(report,_) = &mut state.phase {
                    for item in &mut report.items { item.selected = item.id.is_none() && (all || item.best); }
                }
            }
            Command::Page(page) => {
                if let Phase::List(report,current) = &mut state.phase {
                    *current = page.min(report.items.len().saturating_sub(1)/PAGE);
                }
            }
            Command::Save => {
                let Phase::List(report,_) = &mut state.phase else { return Task::none(); };
                let rows = report.items.drain(..).filter(|item| item.selected && item.id.is_none()).collect();
                return state.run("Копируем музыку и обложки",move |stop,progress| {
                    let (saved,failed) = import::import(&owner,rows,stop,progress);
                    Change::Imported(saved,failed)
                });
            }
            Command::Zip => {
                let selection = match self.section {
                    Section::Likes if !self.liked_ids.is_empty() => Selection::Favorites(self.liked_ids.clone()),
                    Section::Playlists if self.archive_item().is_some() => {
                        let Some(list) = &self.playlist else { return Task::none(); };
                        Selection::List(list.title.clone(), self.playlist_tracks.clone())
                    }
                    _ => return Task::none(),
                };
                self.dialog = Some(Dialog::Songs);
                self.songs.batch.phase = Phase::Zip(selection,self.playback_quality());
            }
            Command::SaveZip => {
                let Some(token) = self.token() else { return self.notify("Войдите в аккаунт".into()); };
                let state = &mut self.songs.batch;
                let Phase::Zip(selection,quality) = std::mem::take(&mut state.phase) else { return Task::none(); };
                return state.run("Готовим ZIP",move |stop,progress| {
                    let Some(folder) = pick::folder(hwnd,"Куда сохранить ZIP с музыкой?") else { return Change::Cancelled; };
                    let title = selection.title().to_string();
                    let tracks = selection.resolve(&token,stop);
                    match archive::save(&title,tracks,quality.code(),&token,&folder,stop,progress) {
                        Ok(outcome) => Change::Archive(outcome),
                        Err(note) => Change::Error(note),
                    }
                });
            }
            Command::Step(..) => unreachable!(),
        }
        Task::none()
    }

    pub(super) fn view_song_batch(&self) -> Option<Element<'_,Message>> {
        let state = &self.songs.batch;
        let header = |title: &str| row![
            text(title.to_owned()).size(22).font(ui::font_headline()).color(ui::c().text),
            Space::new().width(Length::Fill),
            icon_button(ui::CLOSE,Message::MenuClose,if state.busy() {"Остановить"} else {"Закрыть"})
        ].spacing(10).align_y(Alignment::Center);
        let description = |s: String| text(s).size(14).color(ui::c().muted);
        let library = || pill(ui::NOTES,"На компьютере",Some(msg(Action::Library)),false);
        let close = || pill(ui::CHECK,"Готово",Some(Message::MenuClose),true);
        let panel = match &state.phase {
            Phase::Idle => return None,
            Phase::Dropped(paths) => column![
                header("Музыка из Проводника"),
                description(format!("Выбрано файлов и папок · {}. Найдём MP3, FLAC, M4A и AAC во вложенных папках, проверим дубли и покажем список до копирования.",paths.len())),
                row![pill(ui::SEARCH,"Проверить",Some(cmd(Command::Inspect)),true),
                    pill(ui::CLOSE,"Отмена",Some(Message::MenuClose),false)].spacing(8)
            ],
            Phase::Working(label,i,total) => {
                let stopping = state.stop.load(Ordering::Relaxed);
                let subtitle = if stopping { "Завершаем текущий файл…".into() }
                    else if *total == 0 { "Подождите немного…".into() } else { format!("{i} из {total}") };
                column![header(label),description(subtitle),
                    pill(ui::CLOSE,"Остановить",(!stopping).then_some(Message::MenuClose),false)]
            }
            Phase::List(report,page) => {
                let count = report.items.iter().filter(|v|v.selected).count();
                let mut body = column![header(if report.review {"Дубли на компьютере"} else {"Добавить музыку"})];
                if report.limited {
                    body = body.push(description("Показана часть папки. За раз можно проверить до 5 000 песен и 100 000 файлов и папок.".into()));
                }
                if report.failed + report.copies > 0 {
                    body = body.push(description(format!("Точных копий пропущено · {}    Не удалось прочитать · {}",report.copies,report.failed)));
                }
                if report.items.is_empty() {
                    body = body.push(description(if report.review { "Совпадений нет".into() }
                        else { "Нет новых песен в форматах MP3, FLAC, M4A или AAC.".into() })).push(close());
                } else {
                    if report.groups>0 {
                        body = body.push(description(format!("Групп совпадений · {}. Сравнили имена и длительность. Сначала FLAC, затем версии с большим битрейтом. Ничего не удаляем.",report.groups)));
                    }
                    if !report.review {
                        body = body.push(description("Скопируем выбранные файлы только в этот профиль. Прочитаем теги, обложки и тексты LRC или TXT рядом с песнями.".into()))
                            .push(row![
                                pill(ui::PLUS,format!("Добавить · {count}"),(count>0).then(||cmd(Command::Save)),true),
                                pill(ui::CHECK,"Лучшие версии",Some(cmd(Command::Select(false))),false),
                                pill(ui::CHECK,"Все версии",Some(cmd(Command::Select(true))),false)
                            ].spacing(8).wrap());
                    }
                    let pages = report.items.len().div_ceil(PAGE);
                    if pages>1 {
                        body = body.push(row![
                            pill(ui::LEFT,"Назад",(*page>0).then(||cmd(Command::Page(*page-1))),false),
                            description(format!("{} / {pages}",page+1)),
                            pill(ui::RIGHT,"Дальше",(page+1<pages).then(||cmd(Command::Page(page+1))),false)
                        ].spacing(10).align_y(Alignment::Center));
                    }
                    let mut rows = column![].spacing(3);
                    for (i,item) in report.items.iter().enumerate().skip(page*PAGE).take(PAGE) {
                        let (icon,action) = match &item.id {
                            Some(id) => (ui::PLAY,msg(Action::Play(id.clone()))),
                            None => (if item.selected {ui::CHECK} else {ui::PLUS},cmd(Command::Toggle(i))),
                        };
                        let flag = if item.duplicate && item.best { " · в приоритете" }
                            else if item.duplicate { " · похожая" } else { "" };
                        let old = if item.id.is_some() { " · на ПК" } else { "" };
                        let tint = if item.selected || (item.best && item.duplicate) { ui::c().accent } else { ui::c().muted };
                        let labels = column![
                            fit(&item.title).font(ui::font_medium()).size(16.0).color(ui::c().text),
                            fit(&item.artist).size(14.0).color(ui::c().muted),
                            text(format!("{} · {}{old}{flag}",clock(item.duration),item.format)).size(13).color(tint)
                        ].spacing(2).width(Length::Fill);
                        let line = row![ui::icon(icon,18.0,tint),labels].spacing(12).align_y(Alignment::Center);
                        rows = rows.push(button(line).on_press(action).width(Length::Fill).style(ui::row).padding(6));
                    }
                    body = body.push(rows);
                }
                body
            }
            Phase::Imported(saved,failed,stopped) => column![
                header(if *stopped {"Импорт остановлен"} else {"Импорт завершён"}),
                description(format!("Добавлено · {saved}    Ошибок · {failed}. Исходные файлы не изменились.")),
                row![library(),close()].spacing(8)
            ],
            Phase::Zip(selection,quality) => column![
                header("Скачать всё в ZIP"),
                description(format!("{} · {} · {}",selection.title(),selection.len(),quality.label())),
                description("Сохраним доступные треки каталога с обложками и номерами по порядку, без фильтров списка. Личные файлы, недоступные записи и отрывки пропустим.".into()),
                pill(ui::DOWNLOAD,"Выбрать папку",Some(cmd(Command::SaveZip)),true)
            ],
            Phase::Exported(outcome) => {
                let mut body = column![header("ZIP готов"),description(format!("Сохранено · {} из {}",outcome.saved,outcome.total))];
                if !outcome.skipped.is_empty() {
                    let ids = outcome.skipped.iter().take(24).map(usize::to_string).collect::<Vec<_>>().join(", ");
                    let suffix = if outcome.skipped.len()>24 { "…" } else { "" };
                    body = body.push(description(format!("Пропущенные номера · {ids}{suffix}. Проверьте доступность и выбранное качество.")));
                }
                body.push(row![pill(ui::RIGHT,"Показать в папке",Some(Message::RevealFile(outcome.path.clone())),true),close()].spacing(8))
            }
            Phase::Error(note) => column![header("Операция остановлена"),description(note.clone()),close()],
        };
        Some(panel.spacing(14).into())
    }
}
