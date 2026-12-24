//! Resolve one immutable audio request for both playback and preloading.
//! Source identity includes the recording revision, not just the track ID.
use super::*;
use iced::widget::column;
use std::hash::{Hash,Hasher};


#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum Choice { Auto, FullOnce, Service, ServiceOnce, Skip, PinService, Restore }
#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum Conflict {
    FullFlac, FullLimit(u64,Option<u64>), Limit(u64), Offline, Unavailable,
}
#[derive(Clone,Debug)]
pub enum Failure { Conflict(Conflict), Other(String) }
impl From<String> for Failure { fn from(s:String) -> Self {Self::Other(s)} }
impl From<Conflict> for Failure { fn from(c:Conflict) -> Self {Self::Conflict(c)} }
type ResultOf<T>=Result<T,Failure>;

#[derive(Clone,Debug,Hash)]
struct Replacement {
    url:String,
    canonical:String,
    codec:String,
    revision:Option<String>,
    ms:Option<u64>,
    catalog:bool,
    rate:Option<u64>,
}
impl Replacement {
    fn lookup(id:&str) -> Option<Self> {
        let (url,codec)=uncensor::file(id)?;
        let canonical=uncensor::canonical_audio_url(id)?;
        let pin=audio_pin::lookup(&url).filter(|p|p.id==id);
        let ms=uncensor::canonical_audio_duration_ms(id);
        let revision=pin.as_ref().map(|p|p.hash.to_owned()).or_else(||uncensor::canonical_audio_rev(id));
        let rate=pin.as_ref().and_then(|p|traffic::average(p.bytes,ms?));
        Some(Self {url,canonical,codec,revision,ms,catalog:uncensor::is_catalog_track(id),rate})
    }
    fn local(&self) -> bool {self.url.starts_with(uncensor::LOCAL)}
    fn matches(&self,s:&offline::Saved) -> bool {
        // Old releases could write a replacement URL alongside Yandex FLAC.
        if self.local() || s.original || s.source_url.as_ref()!=Some(&self.canonical) ||
            self.revision.as_ref().is_some_and(|r|s.audio_rev.as_ref()!=Some(r)) {return false;}
        if let Some(pin)=audio_pin::lookup(&self.url) {
            if pin.id!=s.track.id || pin.bytes!=s.bytes {return false;}
        }
        let duration=s.audio_duration_ms.unwrap_or(s.track.duration.as_millis() as u64);
        !self.ms.is_some_and(|ms|duration>0 && ms.abs_diff(duration)>2000)
    }
}
#[derive(Clone,Copy,Debug,PartialEq)]
enum Route { Replacement, CachedFull, CachedService, Service }
impl Route {
    fn saved(self)->bool {matches!(self,Self::CachedService|Self::CachedFull)}
    fn full(self)->bool {matches!(self,Self::CachedFull|Self::Replacement)}
}
pub struct Plan {
    quality:Quality,
    id:String,
    duration_ms:u64,
    preview:bool,
    offline:bool,
    cap:Option<u64>,
    pub(super) choice:Choice,
    full:Option<Replacement>,
    edition:Option<String>,
    saved:Option<offline::Saved>,
}
// This flag only selects audio. Preserve custom covers, titles, files
// and the global catalogue switch when the user toggles one song.
const SERVICE_AUDIO: &str = "useServiceAudio";

fn original_available(track: &Track, restored: &[Track]) -> bool {
    !track.original_unavailable && !track.unavailable && !uncensor::is_synthetic_track_id(&track.id)
        && !restored.iter().any(|r| r.id == track.id && r.original_unavailable)
}

// PinService is an attempt, not a saved preference. Never bypass format or traffic limits.
fn playback_choice(choice: Choice, track: &Track, pinned: bool, restored: &[Track]) -> Choice {
    if choice == Choice::Auto && pinned && !track.smart_preview && original_available(track, restored) {
        Choice::PinService
    } else {
        choice
    }
}

fn prefer_service(choice: Choice, preview: bool) -> bool {
    preview || matches!(choice, Choice::Service | Choice::ServiceOnce | Choice::PinService)
}

impl Plan {
    pub fn new(app:&App,track:&Track,choice:Choice)->Self {
        let id=track.id.clone();
        let preview=track.smart_preview;
        let explicit=matches!(choice,Choice::ServiceOnce|Choice::FullOnce);
        let cap=app.traffic.cap().filter(|_|!explicit);
        let pinned = choice == Choice::Auto && uncensor::own(uncensor::Kind::Track, &id)
            .get(SERVICE_AUDIO).and_then(serde_json::Value::as_bool) == Some(true);
        let choice = playback_choice(choice, track, pinned, &app.restored_wave);
        let full = if prefer_service(choice, preview) { None }
            else { Replacement::lookup(&id).filter(|x|!x.url.starts_with(crate::library::PREFIX) ||
                crate::library::item(&id).is_some_and(|e|track.album.as_ref().is_none_or(|a|*a==e.album) && (track.duration.is_zero()||e.ms.abs_diff(track.duration.as_millis() as u64)<2500))) };
        let saved=app.downloads.iter().find(|saved| !preview && saved.track.id==id).cloned();
        let edition=if app.uncensor && !app.offline && !preview && !track.ugc && !track.remember
            && matches!(choice,Choice::Auto | Choice::Restore) && full.is_none() && app.playback_quality()!=Quality::OnlyFlac {
            editions::refresh();
            editions::alternate(&id)
        }else{None};
        Self {id,preview,cap,full,edition,saved,quality:app.playback_quality(),choice,offline:app.offline,
            duration_ms:track.duration.as_millis() as u64}
    }
    pub fn key(&self)->String {
        let mut hash=std::collections::hash_map::DefaultHasher::new();
        (&self.id,self.quality.code(),self.cap,self.preview,self.offline,&self.full,&self.edition).hash(&mut hash);
        format!("{:016x}",hash.finish())
    }
    pub fn strict(&self) -> bool {
        self.quality==Quality::OnlyFlac && self.cap.is_none() && self.choice!=Choice::FullOnce
    }
    fn route(&self) -> ResultOf<Route> {
        if let Some(a)=&self.full {
            let cached=self.saved.as_ref().is_some_and(|s|a.matches(s));
            if self.offline && !cached && !a.local() {return Err(Conflict::Offline.into());}
            let codec=if cached {&self.saved.as_ref().unwrap().codec} else {&a.codec};
            if self.strict() && !hires::flac(codec) {return Err(Conflict::FullFlac.into());}
            if cached {return Ok(Route::CachedFull);}
            if let Some(cap)=self.cap.filter(|_|!a.local()) {
                if a.rate.is_none_or(|rate|rate>cap) {return Err(Conflict::FullLimit(cap,a.rate).into());}
            }
            return Ok(Route::Replacement);
        }
        if self.choice==Choice::FullOnce {return Err(Conflict::Unavailable.into());}
        if let Some(s)=self.saved.as_ref().filter(|s| s.original || s.source_url.is_none()) {
            // Prefer FLAC only when streaming is needed. Strict FLAC still rejects lossy files.
            if !self.strict() || hires::flac(&s.codec) {return Ok(Route::CachedService);}
            if self.offline {return Err(hires::NO_FLAC.to_owned().into());}
        }
        if self.offline {return Err("Нет подходящей записи на устройстве".to_owned().into());}
        if self.preview && self.strict() {return Err(hires::NO_FLAC.to_owned().into());}
        Ok(Route::Service)
    }
    fn resolve(&self,route:Route,token:&str)->ResultOf<api::FileInfo> {
        if route==Route::Replacement {
            let source=self.full.as_ref().unwrap();
            let mut info=api::alternative_info(source.url.clone(),source.codec.clone());
            info.bitrate=source.rate.unwrap_or(0);
            return Ok(info);
        }
        if uncensor::is_synthetic_track_id(&self.id) {
            return Err("Эта запись отсутствует в каталоге Яндекса".to_owned().into());
        }
        if let Some(id)=&self.edition {
            let info=if let Some(cap)=self.cap {
                traffic::select(id,self.duration_ms,token,cap,false).ok().flatten()
            }else{
                api::service_info(id,self.quality.code(),token,self.duration_ms).ok()
            };
            if let Some(mut file)=info {
                file.original=false;
                return Ok(file);
            }
        }
        if let Some(cap)=self.cap {
            return traffic::select(&self.id,self.duration_ms,token,cap,self.preview)?
                .ok_or_else(||Conflict::Limit(cap).into());
        }
        let quality=if self.preview {SMART_PREVIEW} else {self.quality.code()};
        Ok(api::service_info(&self.id,quality,token,self.duration_ms)?)
    }
    fn started(&self,player:&Player,generation:u64,mut sound:api::Sound,route:Route)->api::Sound {
        let ms=self.full.as_ref().and_then(|a|a.ms).unwrap_or(self.duration_ms);
        let rate=player.recording().and_then(|r|traffic::average(r.len,ms)).unwrap_or(sound.kbps);
        if let Some(label)=player.checked_label(generation) {
            sound=api::alternative_info(String::new(),"flac".into()).sound();
            sound.label=label;
        }
        if sound.kbps==0 && rate>0 {
            sound.kbps=rate;
            sound.label.push_str(&format!(" · ≈ {rate} кбит/с"));
        }
        let origin = if self.edition.is_some() && !route.saved() && player.stream_details().is_some_and(|s|s.origin=="Полная запись") {
            sound.replacement=true;
            "другое издание Яндекса"
        } else if let Some(a)=self.full.as_ref().filter(|_|route.full()) {
            sound.replacement=!a.catalog || a.local();
            if a.local() {"свой файл"} else if a.catalog {"Tune"} else {"полная запись"}
        } else if self.preview {"трейлер"} else if route.saved() && !self.saved.as_ref().unwrap().original {"из библиотеки"} else {"Яндекс"};
        sound.label.push_str(&format!(" · {origin}"));
        if route.saved() {sound.label.push_str(" · скачано");}
        if self.choice==Choice::FullOnce || self.choice==Choice::ServiceOnce {
            sound.label.push_str(" · разовое исключение");
        }
        sound
    }
    pub fn play(mut self,player:&Player,generation:u64,track:&Track,token:&str,owner:Option<&str>)->ResultOf<api::Sound> {
        if personal_song::is_local(&self.id) {
            let q=if self.cap.is_some() {Quality::Normal} else {self.quality};
            return Ok(song_editor::play_local(player,generation,track,owner,q)?);
        }
        if self.saved.as_ref().is_some_and(|s|!s.intact()){self.saved=None;}
        let mut route=self.route()?;
        if route==Route::CachedFull {
            let s=self.saved.as_ref().unwrap();
            if s.source_url.as_deref().and_then(audio_pin::lookup).is_some_and(|pin|!pin.file_ok(&s.path())) {
                self.saved=None;
                route=self.route()?;
            }
        }
        let cached=|s:&offline::Saved| ->ResultOf<api::Sound> {
            player.play_file_for(generation,Some(track),s.original,&s.path(),&s.codec)?;
            Ok(s.sound())
        };
        let sound=if route.saved() {
            cached(self.saved.as_ref().unwrap())?
        } else if let Some(prepared)=player.play_prepared_for(generation,Some(track),&self.key()) {
            prepared?
        } else {
            let file=self.resolve(route,token)?;
            if let Err(e)=player.play_for(generation,Some(track),&file) {
                if route.full() && e!=hires::NO_FLAC {return Err(Conflict::Unavailable.into());}
                return Err(e.into());
            }
            file.sound()
        };
        Ok(self.started(player,generation,sound,route))
    }
}

impl App {
    pub fn invalidate_source(&mut self) {
        self.preloaded=None;
        self.dj_prepared=None;
        if let Some(player)=&self.player {player.invalidate_preload();}
    }
    pub fn restart_audio(&mut self) -> Task<Message> {
        self.restart_with(Choice::Auto)
    }
    fn restart_with(&mut self, choice: Choice) -> Task<Message> {
        let restart=quality_restart(self.starting.then_some(self.starting_paused), self.active,
            self.player.as_ref().is_some_and(Player::is_paused),self.unhold);
        if let (Some(paused), Some(index))=(restart,self.current) {
            self.restart=Some(paused);
            self.resume=Some(self.position);
            self.resume_for=self.current_track().map(|t|t.id.clone());
            return self.play_with_choice(index, choice);
        }
        Task::none()
    }
    pub fn source_changed(&mut self)->Task<Message> {
        self.invalidate_source();
        if self.current_track().is_some_and(|t|!t.smart_preview && !personal_song::is_local(&t.id) &&
            (uncensor::file(&t.id).is_some() || self.sound.as_ref().is_some_and(|s|s.replacement) || self.starting)) {
            return self.restart_audio();
        }
        self.preload_next();
        Task::none()
    }
    pub fn preload_source(&mut self,player:Player,next_index:usize,scan:bool) {
        let Some(next)=self.queue.get(next_index) else{return};
        if next.smart_preview {return;}
        let (id,duration)=(next.id.clone(),next.duration);
        let plan=Plan::new(self,next,Choice::Auto);
        let key=plan.key();
        let personal=personal_song::is_local(&id);
        let route=if personal {Route::CachedService} else {
            let Ok(route)=plan.route() else { return; };
            route
        };
        let local=route.saved();
        let album=scan && !self.wave_queue && !self.shuffle && !next.remember &&
            self.current_track().is_some_and(|t| !t.remember && !t.smart_preview && dj::same_album(t,next));
        if album && !personal && duration.as_secs() >= 10 && self.current_track().is_some_and(|t|
            t.duration.as_secs() >= 10 && t.id != id) {
            let file = if local { plan.saved.as_ref().map(|s| (s.path(), s.codec.clone())) } else { None };
            player.probe_album(&key,file);
        }
        let analyze=scan && !next.remember && duration.as_secs()>=30 && self.dj_prepared.as_ref()!=Some(&key) && !dj::has_head(&id);
        if analyze && (local || self.preloaded.as_ref()==Some(&key)) {
            let uid=self.uid.clone();
            let saved=plan.saved.as_ref().map(|s|(s.path(),s.codec.clone()));
            self.dj_prepared=Some(key.clone());
            std::thread::spawn(move || {
                let file=if personal {
                    uid.and_then(|uid|personal_song::playback(&uid,&id)).map(|(p,c,_)|(p,c))
                } else {saved};
                player.profile_next(&id,&key,duration,file);
            });
            return;
        }
        if local || self.preloaded.as_ref()==Some(&key) {return;}
        if scan && plan.cap.is_some() && self.current_track().is_some_and(|t|
            !dj::preload_due(player.recording_duration().unwrap_or(t.duration), self.position, album && duration.as_secs()<30)) {
            // A new queue or quality can invalidate a pending reservation
            // before the next network request is due.
            if self.preloaded.take().is_some() { player.invalidate_preload(); self.dj_prepared=None; }
            return;
        }
        let Some(token)=self.token() else{return};
        self.preloaded=Some(key.clone());
        if analyze {self.dj_prepared=Some(key.clone());}
        let request=player.reserve_preload(&key);
        std::thread::spawn(move || {
            if player.preload(request,&key,||plan.resolve(route,&token).ok()).is_ok() && analyze {
                player.profile_next(&id,&key,duration,None);
            }
        });
    }
    pub fn actual_replacement(&self,t:&Track)->bool {
        self.active && self.current_track().is_some_and(|now|now.id==t.id)
            && self.sound.as_ref().is_some_and(|s|s.replacement)
    }
    pub fn version_toggle_available(&self, track: &Track) -> bool {
        self.active && !self.starting && self.sound.is_some() && !track.smart_preview
            && !track.remember && !personal_song::is_local(&track.id)
            && original_available(track, &self.restored_wave)
            && self.current_track().is_some_and(|t| t.id == track.id)
            && (uncensor::file(&track.id).is_some() || (self.uncensor && !self.offline && editions::alternate(&track.id).is_some()))
            && (!uncensor::is_catalog_track(&track.id) || self.actual_replacement(track))
    }

    pub fn toggle_version(&mut self) -> Task<Message> {
        let Some(track) = self.current_track().filter(|t| self.version_toggle_available(t)) else {
            return Task::none();
        };
        let choice = if self.actual_replacement(track) { Choice::PinService } else { Choice::Restore };
        if self.offline {
            let mut probe = Plan::new(self, track, choice);
            if probe.saved.as_ref().is_some_and(|s| !s.path().is_file()) { probe.saved = None; }
            if probe.route().is_err() {
                return self.notify("Для другой версии нужно подключение к интернету".into());
            }
        }
        self.invalidate_source();
        self.restart_with(choice)
    }

    // Called only for a matching playback generation. Restore cannot trigger another retry.
    pub(super) fn retry_replacement(&mut self) -> Option<Task<Message>> {
        let track = self.current_track()?;
        let plan = Plan::new(self, track, Choice::Restore);
        if plan.full.is_none() && plan.edition.is_none() { return None; }
        self.invalidate_source();
        Some(Task::batch([
            self.notify("Версию Яндекса запустить не удалось. Возвращаем другую запись".into()),
            self.restart_with(Choice::Restore),
        ]))
    }

    pub(super) fn confirm_version(&mut self, choice: Choice, sound: &api::Sound) -> Task<Message> {
        if !matches!(choice, Choice::PinService | Choice::Restore) { return Task::none(); }
        let Some(track) = self.current_track() else { return Task::none(); };
        let service = choice == Choice::PinService;
        if service && (sound.replacement || !original_available(track, &self.restored_wave)) {
            return Task::none();
        }
        let mut fields = uncensor::own(uncensor::Kind::Track, &track.id);
        if service {
            if fields.get(SERVICE_AUDIO).and_then(serde_json::Value::as_bool) == Some(true) { return Task::none(); }
            fields.insert(SERVICE_AUDIO.into(), serde_json::Value::Bool(true));
        } else if fields.remove(SERVICE_AUDIO).is_none() {
            return Task::none();
        }
        if let Err(error) = uncensor::set_own(uncensor::Kind::Track, &track.id, fields) {
            return self.notify(error);
        }
        Task::none()
    }

    pub fn source_pick(&mut self,generation:u64,choice:Choice)->Task<Message> {
        if self.play_id!=generation || !matches!(self.dialog,Some(Dialog::SourceChoice(id,_)) if id==generation) {
            return Task::none();
        }
        self.dialog=None;
        let Some(index)=self.current else{return Task::none()};
        if choice==Choice::Skip {return self.handle(Message::Next);}
        self.resume=Some(self.position);
        self.resume_for=self.current_track().map(|t|t.id.clone());
        self.restart=Some(self.starting_paused);
        self.play_with_choice(index,choice)
    }
    pub fn source_dialog(&self,generation:u64,problem:Conflict)->Element<'_,Message> {
        use Conflict::*;
        let alpha=self.dialog_fade.shown();
        let available=self.current_track().is_some_and(|t| original_available(t, &self.restored_wave));
        let description=match problem {
            FullFlac=>"Полная запись в другом формате. Для неё можно один раз сделать исключение из «Только FLAC». Настройки сохранятся.".into(),
            FullLimit(limit,rate)=>match rate {
                Some(rate)=>format!("Полная запись ≈ {rate} кбит/с. Ваш предел {limit} кбит/с."),
                None=>format!("Для полной записи не указан битрейт. Ваш предел {limit} кбит/с."),
            },
            Limit(limit)=>format!("Нет подтверждённой версии до {limit} кбит/с. Загрузить запись без ограничения один раз?"),
            Offline=>"Полная запись недоступна без интернета. На устройстве сохранена другая версия.".into(),
            Unavailable=>"Не удалось получить или проверить полную запись. Выберите другую версию или пропустите трек.".into(),
        };
        let press=|label:&'static str,action:Choice,accent:bool| {
            let color=if accent {ui::c().on_accent} else {ui::c().text};
            button(text(label).color(color.scale_alpha(alpha)).font(ui::font_medium()).center().width(Length::Fill))
                .style(ui::button_faded(if accent{ui::accent}else{ui::secondary},alpha))
                .padding([10,14]).width(Length::Fill).on_press(Message::SourcePick(generation,action))
        };
        let mut body=column![
            text("Выбор записи").size(21).font(ui::font_medium()).color(ui::c().text),
            text(self.current_track().map_or_else(String::new,|t|clipped(&format!("{} · {}",t.artists,t.title),64))).size(15).color(ui::c().accent),
            text(description).color(ui::c().muted).size(15),
        ].spacing(12);
        if available && !matches!(problem,Limit(_)) {
            let label=match problem {
                FullLimit(..)=>"Версия Яндекса в пределах лимита",
                Offline=>"Включить скачанную версию",
                _ if self.playback_quality()==Quality::OnlyFlac && self.traffic.cap().is_none()=>"Искать FLAC в Яндекс Музыке",
                _=>"Версия Яндекса",
            };
            body=body.push(press(label,Choice::Service,true));
        }
        if matches!(problem,FullLimit(..)) && self.playback_quality()==Quality::OnlyFlac {
            body=body.push(text("Разовый выбор полной записи также разрешит формат без FLAC.").size(14).color(ui::c().muted));
        }
        if matches!(problem,FullLimit(..)|FullFlac) {
            body=body.push(press("Полная запись один раз",Choice::FullOnce,!available));
        } else if available && matches!(problem,Limit(_)) {
            body=body.push(press("Без лимита один раз",Choice::ServiceOnce,false));
        }
        body=body.push(press("Пропустить трек",Choice::Skip,false));
        let panel=reveal(container(body).width(460).padding(24).style(ui::popover_faded(alpha)))
            .scale(0.96+0.04*alpha,0.5,0.5);
        let dim=iced::Color::BLACK.scale_alpha(0.6*alpha);
        reveal(mouse_area(container(panel).center(Length::Fill).style(move |_|container::Style::default().background(dim))))
            .inert(!self.dialog_fade.live).into()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn deleted_original_does_not_disable_monetka_or_reactivate_a_saved_lock() {
        let id = "34972337";
        let db: serde_json::Value = serde_json::from_str(include_str!("../assets/fc.json")).unwrap();
        let entry = &db["sources"][0]["tracksStorages"][0]["tracks"][id];
        let pin = audio_pin::lookup(entry["url"].as_str().unwrap()).unwrap();
        assert_eq!(pin.id, id);
        let mut track = api::parse_track(&serde_json::json!({
            "id": id, "title": "Монетка", "available": false, "artists":[{"name":"ЛСП"}]
        })).unwrap();
        assert!(track.original_unavailable);
        // Attaching the replacement only restores track playback.
        track.unavailable = false;
        let restored = session::track_from(&session::track_value(&track)).unwrap();
        assert!(App::is_track_playable(&restored));
        assert!(!original_available(&restored, &[]));
        assert_eq!(playback_choice(Choice::Auto, &restored, true, &[]), Choice::Auto);
        let mut old = session::track_value(&restored);
        old.as_object_mut().unwrap().remove("originalUnavailable");
        let legacy = session::track_from(&old).unwrap();
        assert!(!original_available(&legacy, std::slice::from_ref(&track)));
        assert_eq!(playback_choice(Choice::Auto, &legacy, true, &[track]), Choice::Auto);
    }

    #[test]
    fn restore_is_not_an_unlimited_retry_or_a_format_exception() {
        let track = Track {id: "123".into(), ..Track::default()};
        let mut p = plan(Quality::OnlyFlac);
        p.choice = playback_choice(Choice::Restore, &track, true, &[]);
        assert_eq!(p.choice, Choice::Restore);
        assert!(!prefer_service(p.choice, false));
        assert!(matches!(p.route(), Err(Failure::Conflict(Conflict::FullFlac))));
        p.cap = Some(64);
        assert!(matches!(p.route(), Err(Failure::Conflict(Conflict::FullLimit(64, _)))));
        p.offline = true;
        assert!(matches!(p.route(), Err(Failure::Conflict(Conflict::Offline))));
        p.saved = Some(saved(p.full.as_ref().unwrap(), false));
        assert_eq!(p.route().unwrap(), Route::CachedFull);
    }

    #[test]
    fn version_lock_is_per_track_and_respects_one_time_overrides() {
        let t = Track {id: "123".into(), ..Track::default()};
        assert!(!prefer_service(playback_choice(Choice::Auto, &t, false, &[]), false));
        assert!(prefer_service(playback_choice(Choice::Auto, &t, true, &[]), false));
        assert!(!prefer_service(playback_choice(Choice::FullOnce, &t, true, &[]), false));
        assert!(prefer_service(Choice::Service, false));
        assert!(prefer_service(Choice::Auto, true));
        let full = plan(Quality::Lossless);
        let mut service = plan(Quality::Lossless);
        service.full = None;
        assert_ne!(service.key(), full.key());
        service.saved = Some(saved(full.full.as_ref().unwrap(), false));
        assert_eq!(service.route().unwrap(), Route::Service);
        assert_eq!(full.route().unwrap(), Route::Replacement);
    }
    fn plan(quality: Quality) -> Plan {
        let id="105566237".to_string();
        let db:serde_json::Value=serde_json::from_str(include_str!("../assets/fc.json")).unwrap();
        let entry=&db["sources"][0]["tracksStorages"][0]["tracks"][&id];
        let url=entry["url"].as_str().unwrap().to_owned();
        let pin=audio_pin::lookup(&url).unwrap();
        let full=Replacement{url:url.clone(),canonical:url,codec:"mp3".into(),revision:Some(pin.hash.into()),
            ms:Some(162743),catalog:false,rate:traffic::average(pin.bytes,162743)};
        Plan{id,quality,full:Some(full),edition:None,saved:None,choice:Choice::Auto,cap:None,offline:false,
            preview:false,duration_ms:162460}
    }
    fn saved(full:&Replacement,original:bool)->offline::Saved {
        offline::Saved{track:Track{id:"105566237".into(),..Default::default()},codec:if original {"flac"}else{"mp3"}.into(),
            bitrate:0, quality:String::new(), bytes:6556487, source_url:Some(full.canonical.clone()),
            original,audio_rev:full.revision.clone(),audio_duration_ms:full.ms}
    }
    #[test] fn elon_musk_full_version_beats_yandex_download_including_prefer_flac() {
        let mut p=plan(Quality::PreferFlac);
        for quality in [Quality::Low,Quality::Normal,Quality::Lossless,Quality::PreferFlac] {
            p.quality=quality;
            p.saved=None;
            assert_eq!(p.route().unwrap(),Route::Replacement);
            p.saved=Some(saved(p.full.as_ref().unwrap(),true));
            assert_eq!(p.route().unwrap(),Route::Replacement);
            let audio=p.resolve(p.route().unwrap(),"").unwrap();
            assert!(!audio.original);
            assert_eq!(audio_pin::lookup(&audio.url).unwrap().id,"105566237");
            assert_eq!(audio.bitrate,323);
        }
        p.full=None;
        assert_eq!(p.route().unwrap(),Route::CachedService);
    }
    #[test] fn downloaded_mp3_wins_even_online_unless_flac_is_required() {
        let mut p=plan(Quality::PreferFlac);
        let mut file=saved(p.full.as_ref().unwrap(),true);
        file.codec="mp3".into();
        p.saved=Some(file);
        p.full=None;
        p.edition=Some("another".into());
        assert_eq!(p.route().unwrap(),Route::CachedService);
        p.quality=Quality::OnlyFlac;
        assert_eq!(p.route().unwrap(),Route::Service);
        p.offline=true;
        assert!(p.route().is_err());
        p.quality=Quality::PreferFlac;
        assert_eq!(p.route().unwrap(),Route::CachedService);
    }
    #[test] fn mismatched_revision_and_offline_cache_never_masquerade_as_current() {
        let mut p=plan(Quality::PreferFlac);
        p.saved=Some(saved(p.full.as_ref().unwrap(),false));
        assert_eq!(p.route().unwrap(), Route::CachedFull);
        p.offline=true;
        assert_eq!(p.route().unwrap(), Route::CachedFull);
        p.saved.as_mut().unwrap().audio_rev=Some("older".into());
        assert!(matches!(p.route(),Err(Failure::Conflict(Conflict::Offline))));
        p.offline=false;
        assert_eq!(p.route().unwrap(), Route::Replacement);
        p.saved=Some(saved(p.full.as_ref().unwrap(),false));
        p.saved.as_mut().unwrap().bytes-=1;
        assert_eq!(p.route().unwrap(), Route::Replacement);
        p.full=None;
        assert_eq!(p.route().unwrap(),Route::Service);
    }
    #[test] fn pure_and_strict_never_substitute_automatically() {
        let pure=studio::Studio::new(true);
        assert_eq!(pure.quality(Quality::Normal),Quality::OnlyFlac);
        let mut p=plan(pure.quality(Quality::Normal));
        assert!(matches!(p.route(),Err(Failure::Conflict(Conflict::FullFlac))));
        p.saved=Some(saved(p.full.as_ref().unwrap(),true));
        assert!(matches!(p.route(),Err(Failure::Conflict(Conflict::FullFlac))));
        p.choice=Choice::FullOnce;
        assert!(!p.strict());
        assert_eq!(p.route().unwrap(),Route::Replacement);
        p.choice=Choice::Service;
        p.full=None;
        assert!(p.strict());
        assert_eq!(p.route().unwrap(),Route::CachedService);
    }
    #[test] fn budget_takes_priority_over_strict_but_never_downgrades_local_files() {
        let mut p=plan(Quality::OnlyFlac);
        p.cap=Some(150);
        assert!(!p.strict());
        assert!(matches!(p.route(),Err(Failure::Conflict(Conflict::FullLimit(150,Some(323))))));
        p.full.as_mut().unwrap().rate=None;
        assert!(matches!(p.route(),Err(Failure::Conflict(Conflict::FullLimit(150,None)))));
        p.saved=Some(saved(p.full.as_ref().unwrap(),false));
        assert_eq!(p.route().unwrap(),Route::CachedFull);
        p.saved=Some(saved(p.full.as_ref().unwrap(),true));
        p.full=None;
        assert_eq!(p.route().unwrap(),Route::CachedService);
        p.cap=None;
        assert!(p.strict());
    }
    #[test] fn prepared_identity_tracks_toggles_revision_and_budget() {
        let mut p=plan(Quality::Lossless);
        let first=p.key();
        let mut full=p.full.take().unwrap();
        let service=p.key();
        assert_ne!(first,service);
        full.revision=Some("new".into());
        p.full=Some(full);
        let updated=p.key();
        assert_ne!(updated,first);
        p.cap=Some(150);
        assert_ne!(updated,p.key());
        let local=p.full.as_mut().unwrap();
        local.url="local:personal.flac".into();
        local.codec="flac".into();
        p.offline=true;
        assert_eq!(p.route().unwrap(),Route::Replacement);
        assert!(!p.key().contains("personal"));
    }
}
