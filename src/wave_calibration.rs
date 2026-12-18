//! Song references for the personal station. Editing and previewing do not change playback history.
use super::*;
use iced::widget::column;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{fs, path::{Path, PathBuf}, sync::atomic::AtomicBool};

const LIMIT: usize = 10;
const RESULTS: usize = 25;
const LIST_ID: &str = "calibration-tracks";

#[derive(Debug, Clone)]
pub enum Action {
    Open,
    Query(String),
    Search(u64),
    Found(u64, Option<Vec<Track>>),
    Toggle(Track),
    Preview(Track),
    Loaded(u64, Option<rodio::buffer::SamplesBuffer>),
    Poll(u64),
    Save,
}
use Message::Calibration as Cal;

#[derive(Default)]
pub struct State {
    owner: Option<PathBuf>,
    pub saved: Vec<Track>,
    editing: bool,
    draft: Vec<Track>,
    query: String,
    results: Vec<Track>,
    request: u64,
    searching: bool,
    preview: Option<Previewing>,
    revision: u64,
    note: &'static str,
}

struct Previewing {
    id: String,
    play_id: u64,
    started: bool,
    resume: bool,
    stop: Arc<AtomicBool>,
}

fn storage(uid: &str) -> PathBuf {
    let key: String = Sha256::digest(uid.as_bytes())[..12].iter().map(|b|format!("{b:02x}")).collect();
    api::data_dir().join(format!("wave-tracks-{key}.json"))
}

fn eligible(t: &Track) -> bool {
    !t.remember && !t.ugc && !t.smart_preview && !t.unavailable && !t.title.trim().is_empty()
        && sharing::public_track_id(&t.id)
}

fn encode(songs: &[Track]) -> Value {
    Value::Array(songs.iter().filter(|t| eligible(t)).take(LIMIT).map(|t| {
        json!({"id": t.id, "title": t.title, "artists": t.artists, "artistList": t.artist_list,
            "genres": t.genres, "ms": t.duration.as_millis() as u64})
    }).collect())
}

fn load(file: &Path) -> Vec<Track> {
    let data: Value = fs::metadata(file).ok().filter(|m| m.len() <= 256*1024)
        .and_then(|_| fs::read(file).ok()).and_then(|s| serde_json::from_slice(&s).ok()).unwrap_or_default();
    let mut seen = HashSet::new();
    data.as_array().into_iter().flatten().filter_map(|v| {
        let mut t = session::track_from(v)?;
        t.genres = serde_json::from_value(v["genres"].clone()).unwrap_or_default();
        (eligible(&t) && seen.insert(t.id.clone())).then_some(t)
    }).take(LIMIT).collect()
}

impl State {
    fn begin(&mut self) {
        self.editing = true;
        self.draft = self.saved.clone();
        self.note = "";
        self.query.clear();
        self.results.clear();
    }

    fn finish(&mut self) {
        self.editing = false;
        self.request += 1;
        self.searching = false;
        self.draft.clear();
        self.results.clear();
        self.query.clear();
    }

    fn commit(&mut self) -> std::io::Result<()> {
        let file = self.owner.as_ref().ok_or(std::io::ErrorKind::NotConnected)?;
        fs::create_dir_all(file.parent().unwrap())?;
        let tmp = file.with_extension("tmp");
        let bytes = encode(&self.draft).to_string();
        if bytes.len() > 256*1024 { return Err(std::io::ErrorKind::InvalidData.into()); }
        fs::write(&tmp, bytes)?;
        fs::rename(tmp, file)?;
        self.saved.clone_from(&self.draft);
        Ok(())
    }

    fn toggle(&mut self, track: Track) {
        self.note = "";
        if let Some(i) = self.draft.iter().position(|t|t.id == track.id) {
            self.draft.remove(i);
        } else if self.draft.len() >= LIMIT {
            self.note = "Сначала уберите один из выбранных треков";
        } else if eligible(&track) {
            self.draft.push(track);
        }
    }

    fn current(&self, request: u64) -> bool {
        self.editing && self.request == request && self.searching
    }

    fn candidates<'a>(&mut self, tracks: impl Iterator<Item=&'a Track>) {
        let words: Vec<_> = self.query.split_whitespace().map(str::to_lowercase).collect();
        let mut seen = HashSet::new();
        self.results = tracks.filter(|track| {
            if !eligible(track) || !seen.insert(&track.id) { return false; }
            if words.is_empty() { return true; }
            let label = format!("{} {}", track.title, track.artists).to_lowercase();
            words.iter().all(|w| label.contains(w))
        }).take(RESULTS).cloned().collect();
    }

    fn merge(&mut self, remote: Vec<Track>) {
        let mut seen = HashSet::new();
        self.results = remote.into_iter().chain(self.results.drain(..))
            .filter(|t| eligible(t) && seen.insert(t.id.clone())).take(RESULTS).collect();
    }
}

fn poll(revision: u64) -> Task<Message> {
    Task::perform(background(|| std::thread::sleep(Duration::from_millis(180))), move |_| Cal(Action::Poll(revision)))
}

impl App {
    pub fn apply_quick_wave(&mut self) -> Task<Message> {
        // Keep playback, pending crossfades and manual queues intact. Personal
        // batches use the new weights locally; the next session updates Rotor.
        if self.wave_queue && self.wave_base==[crate::api::MY_WAVE] {
            return self.notify("Настроение учтём в следующих рекомендациях. Все фильтры применятся при новом запуске волны.".into());
        }
        if self.current.is_some() || self.wave_loading || (self.section == Section::Settings && !self.player_full) {
            return self.notify("Настройки сохранены для следующего запуска Моей волны.".into());
        }
        self.update(Message::WaveStart)
    }

    pub fn bind_calibration(&mut self, uid: Option<&str>) {
        let owner = uid.map(storage);
        if owner == self.calibration.owner { return; }
        self.stop_calibration_preview();
        if matches!(self.dialog,Some(Dialog::Calibration)) { self.dialog = None; }
        let state = &mut self.calibration;
        state.finish();
        state.saved = owner.as_deref().map(load).unwrap_or_default();
        state.owner = owner;
    }

    pub fn stop_calibration_preview(&mut self) {
        let Some(p) = self.calibration.preview.take() else { return; };
        p.stop.store(true, Ordering::Relaxed);
        self.calibration.revision += 1;
        if !p.started { return; }
        self.listen_count();
        if let Some(player) = &self.player {
            player.end_reference();
            if p.resume && p.play_id == self.play_id && self.active && !self.starting && player.is_paused() {
                player.toggle();
            }
        }
    }

    pub fn check_calibration(&mut self) {
        if !self.calibration.editing { return; }
        if !matches!(self.dialog,Some(Dialog::Calibration)) {
            self.stop_calibration_preview();
            self.calibration.finish();
        } else if self.calibration.preview.as_ref().is_some_and(|p| p.play_id != self.play_id) {
            self.stop_calibration_preview();
        }
    }

    fn calibration_candidates(&mut self) {
        self.calibration.candidates(self.liked.iter().chain(self.queue.iter()).chain(self.downloads.iter().map(|d|&d.track)));
    }

    fn calibration_covers(&self) -> Task<Message> {
        if self.offline { return Task::none(); }
        self.fetch_wave_covers(&self.calibration.results)
    }

    pub fn calibrate(&mut self, action: Action) -> Task<Message> {
        if matches!(action,Action::Open) {
            let Some(uid) = self.uid.clone() else { return Task::none(); };
            self.bind_calibration(Some(&uid));
            self.calibration.begin();
            self.calibration_candidates();
            let dialog = self.handle(Message::DialogOpen(Dialog::Calibration));
            return Task::batch([dialog, self.calibration_covers(), operation::focus(Id::new(DIALOG_INPUT))]);
        }
        if !self.calibration.editing || !matches!(self.dialog,Some(Dialog::Calibration)) { return Task::none(); }
        match action {
            Action::Query(query) => {
                let online = !self.offline && self.token().is_some();
                let state = &mut self.calibration;
                state.query = query.chars().take(160).collect();
                state.note = "";
                state.request += 1;
                let request = state.request;
                state.searching = online && !state.query.trim().is_empty();
                self.calibration_candidates();
                let load = if self.calibration.searching {
                    Task::perform(background(|| std::thread::sleep(SEARCH_DELAY)), move |_|Cal(Action::Search(request)))
                } else { self.calibration_covers() };
                return Task::batch([load, operation::snap_to(Id::new(LIST_ID), scrollable::RelativeOffset::START)]);
            }
            Action::Search(id) if self.calibration.current(id) => {
                if let Some(token) = self.token().filter(|_| !self.offline) {
                    let query = self.calibration.query.trim().to_string();
                    return Task::perform(background(move || api::search(&query,&token).ok()),move |response|Cal(Action::Found(id,response)));
                }
                self.calibration.searching = false;
            }
            Action::Found(id,result) if self.calibration.current(id) => {
                let state = &mut self.calibration;
                state.searching = false;
                if let Some(items) = result { state.merge(items); }
                else { state.note = "Каталог недоступен. Поиск по коллекции"; }
                return self.calibration_covers();
            }
            Action::Toggle(track) => self.calibration.toggle(track),
            Action::Preview(track) if eligible(&track) => {
                let again = self.calibration.preview.as_ref().is_some_and(|p|p.id == track.id);
                self.stop_calibration_preview();
                self.calibration.note = "";
                if again { return Task::none(); }
                let local = self.downloads.iter().find(|saved|saved.track.id==track.id).map(|saved|(saved.path(),saved.codec.clone()));
                let token = self.token().filter(|_|!self.offline);
                let stop = Arc::new(AtomicBool::new(false));
                self.calibration.revision += 1;
                let revision = self.calibration.revision;
                self.calibration.preview = Some(Previewing {
                    id: track.id.clone(), play_id:self.play_id, started:false, resume:false, stop:stop.clone()
                });
                let cap=self.traffic.cap();
                return Task::perform(background(move || player::calibration_excerpt(local,&track.id,token,&stop,track.duration.as_millis() as u64,cap)),
                    move |clip| Cal(Action::Loaded(revision,clip)));
            }
            Action::Loaded(id,clip) if id == self.calibration.revision => {
                let ready = !self.starting && !self.seeks.pending() && self.clip.is_none();
                self.listen_count();
                if let (true,Some(clip),Some(p),Some(player)) = (ready,clip,self.calibration.preview.as_mut(),&self.player) {
                    if p.play_id != self.play_id || p.started { return Task::none(); }
                    p.resume = self.active && !player.is_paused();
                    if p.resume { player.toggle(); }
                    p.started = true;
                    player.play_excerpt(clip,if self.muted {0.} else {self.volume});
                    return poll(id);
                }
                self.stop_calibration_preview();
                self.calibration.note = "Не удалось проиграть отрывок";
            }
            Action::Poll(id) if id == self.calibration.revision => {
                if self.player.as_ref().is_some_and(Player::reference_playing) { return poll(id); }
                self.stop_calibration_preview();
            }
            Action::Save => {
                if self.calibration.commit().is_ok() {
                    self.dialog = None;
                    self.check_calibration();
                } else { self.calibration.note = "Не удалось сохранить выбор на компьютере"; }
            }
            _ => {}
        }
        Task::none()
    }

    pub fn wave_preferences(&self) -> Element<'_, Message> {
        let entry = |title: &'static str, detail: String, action: Message| {
            let body = row![text(title).font(ui::font_medium()).color(ui::c().text).width(Length::Fill),
                text(detail).color(ui::c().muted).size(14),ui::icon(ui::RIGHT,18.,ui::c().accent)]
                .spacing(8).align_y(Alignment::Center);
            self.mark(title,button(body).padding([12,12]).style(ui::row).width(Length::Fill)
                .on_press_maybe(self.uid.as_ref().map(|_|action)))
        };
        let (title,options) = settings::WAVE_GROUPS[settings::ACTIVITY];
        let chips = options.iter().enumerate().fold(row![].spacing(8),|row,(i,(label,_))| {
            row.push(shine(button(text(*label).wrapping(Wrapping::None))
                .style(ui::chip(self.wave_tuning[settings::ACTIVITY]==i))
                .padding([7,14]).on_press(Message::WaveTune(settings::ACTIVITY,i)),18.))
        }).wrap().vertical_spacing(8);
        column![
            entry("Калибровка",format!("{} из {LIMIT} треков",self.calibration.saved.len()),Cal(Action::Open)),
            entry("Быстрый выбор","Настроение, язык и характер".into(),Message::DialogOpen(Dialog::WaveTune)),
            self.mark(title, container(column![
                text(title).font(ui::font_medium()).color(ui::c().text),
                text("Со следующего запуска волны").size(13).color(ui::c().muted), chips,
            ].spacing(8)).padding([8,12])),
        ].spacing(4).into()
    }

    fn calibration_row<'a>(&'a self,track:&'a Track,selected:bool) -> Element<'a,Message> {
        let c = ui::c();
        let preview = self.calibration.preview.as_ref().filter(|p|p.id==track.id);
        let play = match preview {
            Some(p) if !p.started => text("…").size(20).color(c.accent).into(),
            Some(_) => ui::icon(ui::PAUSE,22.,c.accent),
            None => ui::icon(ui::PLAY,22.,c.text),
        };
        let audio = hint(button(container(play).center(38)).padding(0).style(ui::secondary)
            .on_press(Cal(Action::Preview(track.clone()))),
            if preview.is_some() {"Остановить отрывок"} else {"Послушать отрывок"});
        let lines = column![
            text(track.title.as_str()).color(if selected {c.accent}else{c.text}).font(ui::font_medium()).size(15)
                .wrapping(Wrapping::None).width(Length::Fill),
            text(track.artists.as_str()).color(c.muted).size(13).wrapping(Wrapping::None).width(Length::Fill)
        ].spacing(2).width(Length::Fill);
        let badge = if selected {ui::icon(ui::CHECK,22.,c.accent)} else {ui::icon(ui::PLUS,20.,c.muted)};
        let choose = button(row![self.cover(track,40.),container(lines).clip(true).width(Length::Fill),badge]
            .spacing(12).align_y(Alignment::Center)).padding([5,8]).style(ui::row)
            .on_press(Cal(Action::Toggle(track.clone()))).width(Length::Fill);
        row![audio,choose].align_y(Alignment::Center).spacing(6).padding([0,5]).into()
    }

    pub fn view_calibration(&self) -> Element<'_, Message> {
        let s = &self.calibration;
        let c = ui::c();
        let alpha = self.dialog_fade.shown();
        let title = row![text("Калибровка").font(ui::font_medium()).size(22).color(c.text).width(Length::Fill),
            text(format!("{} / {LIMIT}",s.draft.len())).size(16).font(ui::font_medium()).color(c.accent)]
            .align_y(Alignment::Center);
        let mut search = row![text_input("Трек или исполнитель",&s.query).id(DIALOG_INPUT)
            .on_input(|value|Cal(Action::Query(value))).style(ui::input_faded(alpha)).padding([10,14])]
            .spacing(6).align_y(Alignment::Center);
        if !s.query.is_empty() {
            search = search.push(hint(button(ui::icon(ui::WINDOW_CLOSE,22.,c.muted)).padding(8).style(ui::ghost)
                .on_press(Cal(Action::Query(String::new()))),"Очистить поиск"));
        }
        let blank = s.query.trim().is_empty();
        let mut tracks = column![].spacing(3);
        let heading = |name: &'static str| container(text(name).size(13).font(ui::font_medium()).color(c.muted)).padding([6,5]);
        if blank && !s.draft.is_empty() {
            tracks = tracks.push(heading("Выбрано"));
            for t in &s.draft { tracks = tracks.push(self.calibration_row(t,true)); }
        }
        let mut first = true;
        for t in &s.results {
            let chosen=s.draft.iter().any(|a|a.id==t.id);
            if chosen && blank {continue;}
            if first {
                tracks = tracks.push(heading(if blank {"Из вашей музыки"} else if s.searching {"Ищем в каталоге…"} else {"Результаты поиска"}));
                first = false;
            }
            tracks = tracks.push(self.calibration_row(t,chosen));
        }
        if first && (!blank || s.draft.is_empty()) {
            tracks = tracks.push(heading(if s.searching {"Ищем треки…"} else if blank {"Найдите песню по названию или исполнителю"} else {"По этому запросу ничего не нашли"}));
        }
        let footer = row![button(text("Отмена")).style(ui::secondary).padding([9,18]).on_press(Message::MenuClose),
            Space::new().width(Length::Fill),
            shine(button(text("Сохранить").font(ui::font_medium()).color(c.on_accent)).style(ui::accent)
                .padding([9,20]).on_press(Cal(Action::Save)),22.)];
        let mut body=column![title,
            text("Выберите до 10 треков. В новых подборках выше окажутся похожие исполнители и жанры.").size(14).color(c.muted),
            search, ui::scroll(tracks).id(LIST_ID).height(Length::Fill).width(Length::Fill)].spacing(12);
        if !s.note.is_empty() { body = body.push(text(s.note).color(c.accent).size(13)); }
        let h = (WINDOW.lock().unwrap().1 - 96.).clamp(330.,680.);
        let panel = reveal(container(body.push(footer)).width(594).height(h).padding(22).style(ui::popover_faded(alpha)))
            .scale(0.96 + 0.04 * alpha,0.5,0.5).shift(0.,10.*(1.-alpha));
        let dim = iced::Color::BLACK.scale_alpha(0.6*alpha);
        reveal(mouse_area(container(mouse_area(panel).on_press(Message::DialogInput(String::new()))).center(Length::Fill)
            .style(move |_|container::Style::default().background(dim))).on_press(Message::MenuClose)).inert(!self.dialog_fade.live).into()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn track(n:u32) -> Track {
        Track {
            id:n.to_string(), title:format!("Песня {n}"), artists:"Группа".into(),
            artist_list:vec![("Группа".into(),format!("{n}"))],
            genres:vec!["rock".into()],duration:Duration::from_secs(120),..Default::default()
        }
    }

    #[test]
    fn quick_controls_do_not_include_or_reset_activity() {
        let labels = settings::QUICK_WAVE.map(|i|settings::WAVE_GROUPS[i].0);
        assert_eq!(labels,["Под настроение","По языку","По характеру"]);
        let mut tuning=[3,2,1,1];
        settings::reset_quick_wave(&mut tuning);
        assert_eq!(tuning,[3,0,0,0]);
        assert_eq!(settings::wave_seeds(tuning),["activity:work-background"]);
    }

    #[test]
    fn manual_selection_reranks_only_existing_tracks_without_learning() {
        let seed = track(77);
        let mut list = [
            Track{ genres:vec!["rap".into()],..track(31) },
            Track{ artists:seed.artists.clone(),artist_list:seed.artist_list.clone(),..track(88) },
        ];
        smart_wave::sort(&mut list,&HashSet::new(),None,&[],None,&mut Default::default());
        assert_eq!(list[0].id,"31");
        smart_wave::sort(&mut list,&HashSet::new(),None,&[seed],None,&mut Default::default());
        assert_eq!(list[0].id,"88");
        assert_eq!(list[1].id,"31");
    }

    #[test]
    fn ten_unique_anchors_cancel_and_deselect() {
        let mut state=State::default();
        state.saved.push(track(1));
        state.begin();
        for n in 2..=11 { state.toggle(track(n)); }
        assert_eq!(state.draft.len(),10);
        assert_eq!(state.draft[9].id,"10");
        assert!(!state.note.is_empty());
        state.toggle(track(5));
        state.toggle(track(11));
        assert_eq!(state.draft.len(),10);
        assert_eq!(state.draft[9].id,"11");
        state.finish();
        state.begin();
        assert_eq!(state.draft,vec![track(1)]);
        state.toggle(track(1));
        assert!(state.draft.is_empty());
    }

    #[test]
    fn mixed_search_excludes_private_and_stale_results() {
        let mut state=State::default();
        state.begin();
        state.query="ГРУП 2".into();
        state.request = 11;
        state.searching = true;
        assert!(!state.current(10));
        assert!(state.current(11));
        let tracks=[track(1),track(2),track(2),Track{ugc:true,..track(3)},Track{id:"local:12".into(),..track(12)}];
        state.candidates(tracks.iter());
        assert_eq!(state.results,vec![track(2)]);
        state.merge(vec![track(23),track(2),Track{remember:true,..track(4)},Track{unavailable:true,..track(5)}]);
        assert_eq!(state.results,vec![track(23),track(2)]);
        state.finish();
        state.begin();
        state.searching=true;
        assert!(!state.current(11));
    }

    #[test]
    fn selection_roundtrip_is_per_account_and_excludes_urls() {
        assert_ne!(storage("fake-a"),storage("fake-b"));
        assert!(!storage("fake-a").file_name().unwrap().to_string_lossy().contains("fake-a"));
        let file=std::env::temp_dir().join(format!("asis-calibration-test-{}.json",std::process::id()));
        let mut state=State{owner:Some(file.clone()),..Default::default()};
        state.begin();
        state.toggle(Track{cover:Some("private-url".into()),..track(77)});
        state.commit().unwrap();
        assert_eq!(load(&file),vec![track(77)]);
        assert!(!fs::read_to_string(&file).unwrap().contains("private-url"));
        state.toggle(track(77));
        state.commit().unwrap();
        assert!(load(&file).is_empty());
        fs::remove_file(file).unwrap();
    }
}
