//! Public GitHub reports. Only the ASIS server receives the administrator grant.
use super::{msg, Action as StudioAction};
use crate::{api, background, studio_grant::library_api, ui, App, Message};
use iced::widget::{button, column, container, row, text};
use iced::{Element, Length, Task};
use serde_json::Value;
use std::collections::BTreeMap;
use std::sync::{Arc,atomic::{AtomicBool, Ordering}};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const REPO: &str = "https://api.github.com/repos/texnic-customs/ASIS";
const SITE: &str = "https://github.com/texnic-customs/ASIS/issues";
const NETWORK: &str = "Не удалось загрузить обращения. Проверьте сеть и обновите список.";
type Marks = BTreeMap<u32, (u64, bool)>;

#[derive(Clone)]
pub struct Issue {
    n: u32,
    title: String,
    body: String,
    owner: String,
    date: String,
    updated: String,
    reason: String,
    track: Option<String>,
    album: Option<String>,
    at: Duration,
}
#[derive(Clone)]
pub enum Event {
    Load(u32),
    Close,
    Expand(u32),
    Change(&'static str, Vec<u32>),
    Confirm(bool),
    Inspect(u32),
    Listen(u32),
    Audio(Instant,Result<rodio::buffer::SamplesBuffer,String>),
    Poll(Instant),
    Comments(u32, u32),
    Loaded(Instant, Result<ResultPage, String>),
}
#[derive(Clone)]
pub enum ResultPage {
    Issues(u32, Vec<Issue>, bool, Result<Marks, String>),
    Notes(u32, u32, Vec<String>, bool),
    Marks(Marks),
    Edition(api::Track, Duration),
}
#[derive(Default)]
pub struct Board {
    pub open: bool,
    pending: Option<Instant>,
    saving: bool,
    rows: Vec<Issue>,
    more: Option<u32>,
    selected: Option<u32>,
    comments: Vec<String>,
    next_comment: Option<u32>,
    marks: Option<Marks>,
    last: String,
    note: String,
    confirm: Option<Vec<u32>>,
    preview:Option<Preview>,
}

struct Preview {
    issue:u32,
    started:bool,
    resume:bool,
    ticket:Instant,
    play_id:u64,
    stop:Arc<AtomicBool>,
}
impl Drop for Preview {
    fn drop(&mut self){self.stop.store(true,Ordering::Release)}
}
impl Issue {
    fn matches(&self,t:&api::Track)->bool{
        !t.ugc && self.track.as_deref()==Some(t.id.as_str())
            && self.album.as_ref().is_none_or(|a|t.album.as_ref()==Some(a))
    }
}
fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}
fn clean(value: &Value, n: usize) -> String {
    value
        .as_str()
        .unwrap_or("")
        .trim()
        .chars()
        .take(n)
        .map(|c| {
            if (c.is_control() && c != '\n')
                || matches!(c,'\u{202a}'..='\u{202e}'|'\u{2066}'..='\u{2069}')
            {
                ' '
            } else {
                c
            }
        })
        .collect()
}
fn parse(value: &Value) -> Option<Issue> {
    if value["state"] != "open"
        || value.get("pull_request").is_some()
        || value["repository_url"]
            .as_str()
            .is_some_and(|s| !s.eq_ignore_ascii_case(REPO))
    {
        return None;
    }
    let n = u32::try_from(value["number"].as_u64()?)
        .ok()
        .filter(|n| *n > 0)?;
    let title = clean(&value["title"], 180).replace('\n', " ");
    let body = clean(&value["body"], 4096);
    let extract = |name: &str| {
        body.lines()
            .find_map(|s| s.trim().strip_prefix(name).map(str::trim))
    };
    let ids = title
        .split_once("[T")
        .and_then(|(_, s)| s.split_once(']'))
        .and_then(|(s, _)| s.split_once('A'));
    let track = ids
        .map(|(t, _)| t)
        .or_else(|| extract("ID трека:"))
        .filter(|v| crate::sharing::public_track_id(v))
        .map(str::to_owned);
    let album = ids
        .map(|(_, a)| a)
        .or_else(|| extract("ID альбома:"))
        .filter(|v| crate::sharing::public_album(v))
        .map(str::to_owned);
    let at = extract("Момент:")
        .and_then(|v| {
            let (m, s) = v.split_once(':')?;
            let (m, s) = (m.parse::<u64>().ok()?, s.parse::<u64>().ok()?);
            (m < 10000 && s < 60).then(|| Duration::from_secs(m * 60 + s))
        })
        .unwrap_or_default();
    let owner = clean(&value["user"]["login"], 50);
    let date = clean(&value["created_at"], 10);
    let reason = extract("Проблема:")
        .unwrap_or("Обращение")
        .chars()
        .take(80)
        .collect();
    Some(Issue {
        n,
        title,
        body,
        owner,
        date,
        updated: clean(&value["updated_at"], 20),
        reason,
        track,
        album,
        at,
    })
}
fn page(issue: Option<u32>, index: u32) -> Result<(Vec<Value>, bool), String> {
    let agent: ureq::Agent = ureq::Agent::config_builder()
        .https_only(true)
        .max_redirects(0)
        .timeout_global(Some(Duration::from_secs(12)))
        .http_status_as_error(false)
        .max_redirects_will_error(false)
        .build()
        .into();
    let path = match issue {
        Some(n) => format!("issues/{n}/comments?per_page=20&page={index}"),
        None => format!("issues?state=open&sort=created&direction=desc&per_page=20&page={index}"),
    };
    let mut res = agent
        .get(format!("{REPO}/{path}"))
        .header("User-Agent", "ASIS-Desktop")
        .header("Accept", "application/vnd.github+json")
        .call()
        .map_err(|_| NETWORK)?;
    match res.status().as_u16() {
        200 => {}
        403 | 429 => return Err("GitHub временно ограничил запросы. Повторите позже.".into()),
        _ => return Err(NETWORK.into()),
    }
    let more = res
        .headers()
        .get("Link")
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.contains("rel=\"next\""));
    let bytes = res
        .body_mut()
        .with_config()
        .limit(2 * 1024 * 1024)
        .read_to_vec()
        .map_err(|_| NETWORK)?;
    let mut items: Vec<Value> = serde_json::from_slice(&bytes).map_err(|_| NETWORK)?;
    items.truncate(20);
    Ok((items, more))
}
fn event(e: Event) -> Message {
    msg(StudioAction::Issues(Box::new(e)))
}
fn button_for(label: &str, e: Event) -> Element<'static, Message> {
    button(text(label.to_owned()).size(14))
        .padding([7, 12])
        .style(ui::secondary)
        .on_press(event(e))
        .into()
}
impl App {
    pub(crate) fn stop_issue_preview(&mut self){
        let Some(preview)=self.studio.issues.preview.take()else{return};
        if !preview.started{return}
        self.listen_count();
        if let Some(player)=&self.player{
            player.end_reference();
            if preview.resume && self.active && !self.starting && preview.play_id==self.play_id
                && !player.reconnecting() && player.is_paused() {
                player.toggle();
            }
        }
    }
    pub(crate) fn check_issue_preview(&mut self){
        if let Some(p)=&self.studio.issues.preview{
            if self.section!=crate::Section::Settings || self.settings_tab!=crate::SettingsTab::Account
                || self.dialog.is_some() || self.player_full || !self.studio.admin()
                || self.play_id!=p.play_id || self.player.as_ref().is_none_or(crate::player::Player::reconnecting){
                self.stop_issue_preview();
            }
        }
    }
    fn listen_to_issue(&mut self,n:u32)->Task<Message>{
        let same=self.studio.issues.preview.as_ref().is_some_and(|p|p.issue==n);
        self.stop_issue_preview();
        if same || !self.studio.issues.open || self.studio.issues.selected!=Some(n){return Task::none()}
        let Some(issue)=self.studio.issues.rows.iter().find(|r|r.n==n).cloned()else{return Task::none()};
        let Some(id)=issue.track.clone()else{return Task::none()};
        if self.starting || self.seeks.pending() || self.clip.is_some() ||
            self.player.as_ref().is_none_or(|p|p.reconnecting() || p.reference_playing()){
            self.studio.issues.note="Аудиовыход занят или недоступен. Повторите после подключения.".into();
            return Task::none()
        }
        let local=self.downloads.iter().find(|s|issue.matches(&s.track))
            .map(|s|(s.track.clone(),(s.path(),s.codec.clone())));
        let token=self.token().filter(|_|!self.offline);
        let cap=self.traffic.cap();
        let ticket=Instant::now();
        let stop=Arc::new(AtomicBool::new(false));
        self.studio.issues.note.clear();
        self.studio.issues.preview=Some(Preview{issue:n,started:false,resume:false,ticket,
            play_id:self.play_id,stop:stop.clone()});
        Task::perform(background(move ||{
            let (track,file)=if let Some((track,file))=local{(track,Some(file))}else{
                let tracks=api::tracks_by_ids(&[id],token.as_deref().ok_or("Для прослушивания нужна сеть.")?)?;
                let t=tracks.into_iter().find(|t|issue.matches(t)).ok_or("Это издание не найдено.")?;
                (t,None)
            };
            if issue.at>track.duration{return Err("Отметка за пределами трека.".into())}
            crate::player::issue_excerpt(file,&track,token,&stop,cap,issue.at)
                .ok_or_else(||"Не удалось открыть отрывок. Проверьте сеть и доступность издания.".into())
        }),move |r|event(Event::Audio(ticket,r)))
    }
    fn issue_audio(&mut self,ticket:Instant,audio:Option<Result<rodio::buffer::SamplesBuffer,String>>)->Task<Message>{
        let Some(p)=&self.studio.issues.preview else{return Task::none()};
        if p.ticket!=ticket{return Task::none()}
        if p.play_id!=self.play_id || self.starting || self.seeks.pending() || self.clip.is_some() ||
            self.player.as_ref().is_none_or(crate::player::Player::reconnecting) {
            self.stop_issue_preview();
            return Task::none()
        }
        if let Some(result)=audio {
            if p.started{return Task::none()}
            let clip=match result{
                Ok(clip)=>clip,
                Err(note)=>{
                    self.stop_issue_preview();
                    self.studio.issues.note=note;
                    return Task::none()
                }
            };
            self.listen_count();
            let player=self.player.as_ref().unwrap();
            if player.reference_playing(){
                self.stop_issue_preview();
                return Task::none()
            }
            let state=self.studio.issues.preview.as_mut().unwrap();
            state.resume=self.active && !player.is_paused();
            if state.resume{player.toggle()}
            player.play_excerpt(clip,if self.muted{0.}else{self.volume});
            state.started=true;
        }else if !self.player.as_ref().is_some_and(crate::player::Player::reference_playing) {
            self.stop_issue_preview();
            return Task::none()
        }
        Task::perform(background(||std::thread::sleep(Duration::from_millis(180))),move |_|event(Event::Poll(ticket)))
    }
    pub fn issues_action(&mut self, e: Event) -> Task<Message> {
        let (Some(uid), Some(grant)) = (
            self.uid.clone(),
            self.studio.admin_stamp().map(str::to_owned),
        ) else {
            return Task::none();
        };
        match e {
            Event::Listen(n)=>return self.listen_to_issue(n),
            Event::Audio(ticket,result)=>return self.issue_audio(ticket,Some(result)),
            Event::Poll(ticket)=>return self.issue_audio(ticket,None),
            Event::Close|Event::Load(1)|Event::Expand(_)|Event::Inspect(_)=>self.stop_issue_preview(),
            _=>{}
        }
        let token = self.token();
        let board = &mut self.studio.issues;
        if matches!(e, Event::Close) {
            *board = Board::default();
            return Task::none();
        }
        if let Event::Loaded(t, result) = e {
            if board.pending != Some(t) || !board.open {
                return Task::none();
            }
            board.pending = None;
            let saving=std::mem::take(&mut board.saving);
            match result {
                Err(note) => {if saving {board.marks=None;} board.note = note;},
                Ok(ResultPage::Issues(i, rows, more, marks)) => {
                    if i == 1 {
                        board.rows.clear();
                        if !rows.iter().any(|r|Some(r.n)==board.selected) {
                            board.selected = None;
                            board.comments.clear();
                            board.next_comment=None;
                        }
                    }
                    for issue in rows {
                        if !board.rows.iter().any(|r| r.n == issue.n) {
                            board.rows.push(issue);
                        }
                    }
                    board.more = more.then(|| i.saturating_add(1));
                    board.marks = marks.ok();
                    if board.marks.is_none() {
                        board.note = "Список загружен. Сервис отметок временно недоступен.".into();
                    }
                    board.last = format!(
                        "Обновлено в {:02}:{:02} UTC",
                        now() / 3600 % 24,
                        now() / 60 % 60
                    );
                }
                Ok(ResultPage::Notes(n, i, replies, more)) if board.selected == Some(n) => {
                    if i == 1 {
                        board.comments.clear();
                    }
                    board.comments.extend(replies);
                    board.next_comment = more.then(|| i.saturating_add(1));
                }
                Ok(ResultPage::Marks(marks)) => board.marks = Some(marks),
                Ok(ResultPage::Edition(track, at)) => return self.open_issue_edition(track, at),
                _ => {}
            }
            return Task::none();
        }
        if board.pending.is_some() {
            return Task::none();
        }
        let e = match e {
            Event::Confirm(show) => {
                board.confirm = show.then(|| board.eligible());
                return Task::none();
            }
            Event::Expand(n) => {
                board.comments.clear();
                board.next_comment = None;
                if board.selected == Some(n) {
                    board.selected = None;
                    return Task::none();
                }
                board.selected = Some(n);
                Event::Comments(n, 1)
            }
            next => next,
        };
        let request = if let Event::Inspect(n) = e {
            let Some(issue) = board.rows.iter().find(|r| r.n == n) else {
                return Task::none();
            };
            if issue.track.is_none() {
                return self.handle(crate::library_editor::open(None));
            }
            Some(issue.clone())
        } else {
            None
        };
        let stamp = Instant::now();
        let updated=match &e {
            Event::Change("done",ids)=>board.rows.iter().find(|r|Some(&r.n)==ids.first()).map(|r|r.updated.clone()),
            _=>None,
        };
        board.saving=matches!(e,Event::Change(..));
        board.pending = Some(stamp);
        board.open = true;
        board.note.clear();
        board.confirm = None;
        Task::perform(
            background(move || match e {
                Event::Load(i) => {
                    let (rows, more) = page(None, i)?;
                    Ok(ResultPage::Issues(
                        i,
                        rows.iter().filter_map(parse).collect(),
                        more,
                        library_api::issue_marks(&uid, &grant, "list", &[],None),
                    ))
                }
                Event::Comments(n, i) => {
                    let (raw, more) = page(Some(n), i)?;
                    let replies = raw
                        .iter()
                        .map(|r| {
                            format!(
                                "{} · {}\n{}",
                                clean(&r["user"]["login"], 50),
                                clean(&r["created_at"], 10),
                                clean(&r["body"], 4096)
                            )
                        })
                        .collect();
                    Ok(ResultPage::Notes(n, i, replies, more))
                }
                Event::Change(action, ids) => {
                    if action=="list" {return library_api::issue_marks(&uid,&grant,action,&ids,None).map(ResultPage::Marks)}
                    let change=library_api::issue_marks(&uid,&grant,action,&ids,updated.as_deref());
                    checked_change(action,&ids,change,||library_api::issue_marks(&uid,&grant,"list",&[],None)).map(ResultPage::Marks)
                }
                Event::Inspect(_) => {
                    let issue = request.ok_or(NETWORK)?;
                    let id = issue.track.as_ref().ok_or(NETWORK)?;
                    let found = api::tracks_by_ids(
                        std::slice::from_ref(id),
                        token.as_deref().ok_or(NETWORK)?,
                    )?;
                    let result = found
                        .into_iter()
                        .find(|t|issue.matches(t))
                        .ok_or("Издание не найдено. Проверьте его в библиотеке ASIS.")?;
                    Ok(ResultPage::Edition(result, issue.at))
                }
                _ => Err(NETWORK.into()),
            }),
            move |result| event(Event::Loaded(stamp, result)),
        )
    }
}
fn checked_change(action:&str, ids:&[u32], result:Result<Marks,String>, read:impl FnOnce()->Result<Marks,String>) -> Result<Marks,String> {
    let confirmed=|m:&Marks| !ids.is_empty() && ids.iter().all(|n| match action {
        "undo"=>!m.contains_key(n),
        "done"=>m.contains_key(n),
        "clear"=>m.get(n).is_some_and(|(_,due)|*due),
        _=>false,
    });
    let why=match result {
        Ok(m) if confirmed(&m) =>return Ok(m),
        Ok(_)=>"Отметка не подтверждена.".to_owned(),
        Err(e)=>e,
    };
    match read() {
        Ok(m) if confirmed(&m)=>Ok(m),
        Ok(_)=>Err(why),
        Err(_)=>Err(format!("{why} Статус неизвестен.")),
    }
}
impl Board {
    fn eligible(&self) -> Vec<u32> {
        self.marks
            .iter()
            .flat_map(|m| m.iter())
            .filter_map(|(&n, &(t, due))| (!due && now() < t.saturating_add(86400)).then_some(n))
            .collect()
    }
    pub fn view(&self) -> Element<'_, Message> {
        let github = |url: String| {
            button(text("Открыть на GitHub ↗").size(14))
                .style(ui::secondary)
                .padding([7, 12])
                .on_press(Message::OpenUrl(url))
        };
        let mut list = column![
            text("Обращения на GitHub")
                .size(21)
                .font(ui::font_headline()),
            row![
                button_for("Назад", Event::Close),
                button_for("Обновить", Event::Load(1)),
                github(SITE.into())
            ]
            .spacing(8)
            .wrap(),
            text(&self.last).size(13).color(ui::c().muted),
        ]
        .spacing(10);
        if !self.note.is_empty() {
            list = list.push(text(&self.note).size(14));
        }
        if self.pending.is_some() {
            list = list.push(text(if self.saving {"Сохраняем…"} else {"Обновляем…"}).size(14));
        } else if self.marks.is_none() && !self.rows.is_empty() {
            list=list.push(button_for("Проверить статус", Event::Change("list",vec![])));
        } else if self.rows.is_empty() && self.note.is_empty() {
            list = list.push(text("На этой странице нет открытых обращений."));
        }
        if let Some(ids) = &self.confirm {
            list = list
                .push(text(format!(
                    "Закрыть обработанные заявки на GitHub? Всего {}. Обсуждение сохранится.",
                    ids.len()
                )))
                .push(
                    row![
                        button_for("Закрыть обработанные", Event::Change("clear", ids.clone())),
                        button_for("Отмена", Event::Confirm(false))
                    ]
                    .spacing(8)
                    .wrap(),
                );
        } else if !self.eligible().is_empty() {
            list = list.push(button_for("Очистить заявки", Event::Confirm(true)));
        }
        for issue in &self.rows {
            let n = issue.n;
            let mark = self.marks.as_ref().and_then(|m| m.get(&n));
            let (action, state) = match mark {
                Some((t, due)) if *due || now() >= t.saturating_add(86400) => {
                    (Some(("Отменить обработку", "undo")), "Обработано · ожидает закрытия".into())
                }
                Some((t, _)) => (
                    Some(("Отменить обработку", "undo")),
                    format!(
                        "Обработано · закрытие через {} ч",
                        t.saturating_add(86400).saturating_sub(now()).div_ceil(3600)
                    ),
                ),
                None if self.marks.is_some() => (Some(("Обработано", "done")), "Открыта".into()),
                _ => (None, "Нет статуса".into()),
            };
            let mut section = column![
                button(
                    text(format!("#{n} · {}", issue.title))
                        .font(ui::font_medium())
                        .size(16)
                )
                .width(Length::Fill)
                .style(ui::ghost)
                .on_press(event(Event::Expand(n))),
                text(format!(
                    "{} · {} · {} · {state}",
                    issue.owner, issue.date, issue.reason
                ))
                .size(13)
                .color(ui::c().muted),
            ]
            .spacing(7);
            let mut controls = row![].spacing(8);
            if let Some((label, mode)) = action {
                controls = controls.push(button_for(label, Event::Change(mode, vec![n])));
            }
            if self.selected == Some(n) {
                section = section.push(text(&issue.body).size(14));
                let label=if issue.track.is_some(){
                    let listen=match self.preview.as_ref().filter(|p|p.issue==n){
                        Some(p) if p.started=>"Остановить отрывок".to_owned(),
                        Some(_)=>"Отменить загрузку".to_owned(),
                        None=>format!("Слушать · {:02}:{:02}",issue.at.as_secs()/60,issue.at.as_secs()%60),
                    };
                    controls=controls.push(button_for(&listen,Event::Listen(n)));
                    section=section.push(text("До 15 секунд с запасом 4 секунды перед отметкой. Очередь останется на месте.").size(13).color(ui::c().muted));
                    "Открыть в библиотеке"
                }else{"Найти вручную"};
                controls = controls
                    .push(button_for(label, Event::Inspect(n)))
                    .push(github(format!("{SITE}/{n}")));
                section = section.push(text("Комментарии").size(15).font(ui::font_medium()));
                if self.comments.is_empty() && self.pending.is_none() {
                    section = section.push(text("Нет загруженных комментариев").size(13));
                }
                for comment in &self.comments {
                    section = section.push(text(comment).size(14));
                }
                if let Some(i) = self.next_comment {
                    section = section.push(button_for("Ещё комментарии", Event::Comments(n, i)));
                }
            }
            list = list.push(
                container(section.push(controls.wrap()))
                    .style(ui::popover)
                    .width(Length::Fill)
                    .padding(10),
            );
        }
        if let Some(i) = self.more {
            list = list.push(button_for("Загрузить ещё", Event::Load(i)));
        }
        container(list)
            .padding(16)
            .width(Length::Fill)
            .style(ui::popover)
            .into()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn verify_lost_reply_without_duplicate_or_false_success(){
        let marks=Marks::from([(1,(123,false))]);
        assert!(checked_change("done",&[1],Err("timeout".into()),||Ok(marks.clone())).is_ok());
        assert!(checked_change("done",&[2],Ok(marks.clone()),||Ok(marks.clone())).is_err());
        assert!(checked_change("undo",&[1],Err("timeout".into()),||Err("offline".into())).is_err());
        assert!(checked_change("clear",&[1],Ok(marks.clone()),||Ok(marks.clone())).is_err());
        assert!(checked_change("undo",&[1],Ok(Marks::new()),||panic!()).is_ok());
    }
    #[test]
    fn only_open_reports_from_this_repo() {
        let mut v = serde_json::json!({"state":"open","number":17,"title":"[Текст] [T121A52] Demo","body":"    Момент: 01:23\n    Проблема: Нет текста","html_url":"https://example.invalid"});
        let issue = parse(&v).unwrap();
        assert_eq!(issue.track.as_deref(), Some("121"));
        assert_eq!(issue.album.as_deref(), Some("52"));
        assert_eq!(issue.at.as_secs(), 83);
        assert_eq!(issue.reason, "Нет текста");
        let mut track=api::Track{id:"121".into(),album:Some("52".into()),..Default::default()};
        assert!(issue.matches(&track));
        track.album=Some("77".into());
        assert!(!issue.matches(&track));
        track.album=Some("52".into());
        track.ugc=true;
        assert!(!issue.matches(&track));
        v["pull_request"] = true.into();
        assert!(parse(&v).is_none());
        assert!(parse(&serde_json::json!({"number":42,"state":"closed"})).is_none());
        assert!(
            parse(&serde_json::json!({"number":41,"state":"open","title":"Другой вопрос"}))
                .unwrap()
                .track
                .is_none()
        );
    }
}
