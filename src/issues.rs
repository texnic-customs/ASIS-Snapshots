//! Public GitHub reports. Only the ASIS server receives the administrator grant.
use super::{msg, Action as StudioAction};
use crate::{api, background, studio_grant::library_api, ui, App, Message};
use iced::widget::{button, column, container, row, text};
use iced::{Element, Length, Task};
use serde_json::Value;
use std::collections::BTreeMap;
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
    rows: Vec<Issue>,
    more: Option<u32>,
    selected: Option<u32>,
    comments: Vec<String>,
    next_comment: Option<u32>,
    marks: Option<Marks>,
    last: String,
    note: String,
    confirm: Option<Vec<u32>>,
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
    pub fn issues_action(&mut self, e: Event) -> Task<Message> {
        let (Some(uid), Some(grant)) = (
            self.uid.clone(),
            self.studio.admin_stamp().map(str::to_owned),
        ) else {
            return Task::none();
        };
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
            match result {
                Err(note) => board.note = note,
                Ok(ResultPage::Issues(i, rows, more, marks)) => {
                    if i == 1 {
                        board.rows.clear();
                        board.selected = None;
                        board.comments.clear();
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
                        library_api::issue_marks(&uid, &grant, "list", &[]),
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
                    library_api::issue_marks(&uid, &grant, action, &ids).map(ResultPage::Marks)
                }
                Event::Inspect(_) => {
                    let issue = request.ok_or(NETWORK)?;
                    let id = issue.track.ok_or(NETWORK)?;
                    let found = api::tracks_by_ids(
                        std::slice::from_ref(&id),
                        token.as_deref().ok_or(NETWORK)?,
                    )?;
                    let result = found
                        .into_iter()
                        .find(|t| {
                            t.id == id
                                && issue
                                    .album
                                    .as_ref()
                                    .is_none_or(|a| t.album.as_ref() == Some(a))
                        })
                        .ok_or("Издание не найдено. Проверьте его в библиотеке ASIS.")?;
                    Ok(ResultPage::Edition(result, issue.at))
                }
                _ => Err(NETWORK.into()),
            }),
            move |result| event(Event::Loaded(stamp, result)),
        )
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
            list = list.push(text("Обновляем…").size(14));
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
                    (None, "Ожидает закрытия".into())
                }
                Some((t, _)) => (
                    Some(("Отменить обработку", "undo")),
                    format!(
                        "Закрытие через {} ч",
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
                let label = if issue.track.is_some() {
                    format!(
                        "Проверить · {:02}:{:02}",
                        issue.at.as_secs() / 60,
                        issue.at.as_secs() % 60
                    )
                } else {
                    "Найти вручную".into()
                };
                controls = controls
                    .push(button_for(&label, Event::Inspect(n)))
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
    fn only_open_reports_from_this_repo() {
        let mut v = serde_json::json!({"state":"open","number":17,"title":"[Текст] [T121A52] Demo","body":"    Момент: 01:23\n    Проблема: Нет текста","html_url":"https://example.invalid"});
        let issue = parse(&v).unwrap();
        assert_eq!(issue.track.as_deref(), Some("121"));
        assert_eq!(issue.album.as_deref(), Some("52"));
        assert_eq!(issue.at.as_secs(), 83);
        assert_eq!(issue.reason, "Нет текста");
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
