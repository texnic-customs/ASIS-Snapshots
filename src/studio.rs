//! Local controls with account-bound grants.
#[path="issues.rs"]
pub(crate) mod issues;
use crate::studio_grant::{self, Grant};
use crate::sq::Command as Sq;
use zeroize::{Zeroize, Zeroizing};
use crate::{ui, App, Message, SettingsTab, Quality};
use iced::widget::{button, canvas, column, container, row, text, text_input, Space};
use iced::{Element, Task, Length};
use std::path::PathBuf;
use std::time::{Duration,Instant};
use std::num::NonZeroU32;

#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum Role { Admin, Hq }

#[derive(Default)]
pub struct Studio {
    pub pure: bool, taps:u8, tapped:Option<Instant>, visible:bool,
    role:Option<Role>, stamp:Option<String>, moderating:Option<Instant>, code:String, failures:u8, blocked:Option<Instant>, pending:Option<Instant>,
    note:String, references: Vec<PathBuf>, pub playing:Option<usize>, auditing:bool,
    pending_zip: Option<std::sync::Arc<crate::sq_archive::Staged>>,
    zip_job: Option<Instant>,
    sq_confirm: Option<(u64,bool)>,
    sq_number: Option<(u64,String)>,
    sq_delay_open: bool,
    sq_advanced_open: bool,
    pub editor:Option<crate::library_editor::Editor>,
    issues:issues::Board,
}
impl Studio {
    pub fn new(pure:bool)->Self { Self{pure,..Self::default()} }
    pub fn quality(&self, saved:Quality) -> Quality {
        if self.pure { Quality::OnlyFlac } else { saved }
    }
    pub fn unlocked(&self) -> bool { self.role.is_some() }
    pub fn admin(&self) -> bool { self.role==Some(Role::Admin) }
    pub fn admin_stamp(&self) -> Option<&str> {
        self.stamp.as_deref().filter(|_| self.admin())
    }
    fn activate(&mut self, grant:Grant) {
        self.close();
        self.visible=true;
        self.failures=0;
        self.role=Some(grant.role);
        self.stamp=Some(grant.stamp);
        self.references=references();
    }
    pub fn scene_enabled(&self)->bool { self.unlocked() && !self.pure }
    fn tap(&mut self,now:Instant)->bool {
        if self.tapped.is_none_or(|t| now.saturating_duration_since(t)>Duration::from_secs(2)){ self.taps=0; }
        self.tapped=Some(now);
        self.taps+=1;
        if self.taps==12 {self.taps=0; self.visible=true; true} else {false}
    }
    fn close(&mut self){
        self.code.zeroize();
        self.stamp=None;
        self.moderating=None;
        self.issues=issues::Board::default();
        self.editor=None;
        self.auditing=false;
        self.role=None;
        self.visible=false;
        self.pending=None;
        self.playing=None;
        self.references.clear();
        self.sq_confirm=None;
        self.sq_number=None;
        self.sq_delay_open=false;
        self.sq_advanced_open=false;
        self.pending_zip=None;self.zip_job=None;
        self.note.clear();
        self.taps=0;
    }
    fn failure(&mut self) {
        self.failures+=1;
        self.note="Код не подошёл".into();
        if self.failures>=5 {
            self.failures=0;
            self.blocked=Some(Instant::now()+Duration::from_secs(60));
            self.note="Слишком много попыток. Повторите через минуту.".into();
        }
    }
}

fn unhex<const N:usize>(value:&str)->Option<[u8;N]>{
    if value.len()!=2*N || !value.is_ascii() {return None;}
    let mut out=[0;N];
    for (i,b) in out.iter_mut().enumerate() { *b=u8::from_str_radix(&value[2*i..2*i+2],16).ok()?; }
    Some(out)
}

pub(crate) fn valid(code:&str, verifier:Option<&str>)->bool {
    let Some((salt,hash))=verifier.and_then(|s|s.split_once(':')) else {return false;};
    let (Some(salt),Some(hash))=(unhex::<16>(salt), unhex::<32>(hash)) else {return false;};
    ring::pbkdf2::verify(ring::pbkdf2::PBKDF2_HMAC_SHA256,NonZeroU32::new(210_000).unwrap(),&salt,code.as_bytes(),&hash).is_ok()
}
fn references()->Vec<PathBuf>{
    let Some(root)=crate::sq_archive::current().or_else(||std::env::current_exe().ok().and_then(|p|p.parent().map(|p|p.join("треки")))) else{return Vec::new();};
    let mut files:Vec<_>=std::fs::read_dir(root).into_iter().flatten().flatten()
        .filter(|e| e.file_type().is_ok_and(|t|t.is_file()))
        .map(|e|e.path()).filter(|p| p.extension().is_some_and(|x|x.eq_ignore_ascii_case("wav")||x.eq_ignore_ascii_case("flac")))
        .take(180).collect();
    files.sort_by_key(|p| {
        let name=p.file_name().unwrap_or_default().to_string_lossy();
        (name.split(['.',' ']).next().and_then(|s| s.parse::<u32>().ok()).unwrap_or(u32::MAX),name.into_owned())
    });
    files
}

#[derive(Clone,Copy)]
pub enum ShiftEdit { To(i16), Step(i16) }
impl ShiftEdit {
    fn apply(self,mut scene:crate::sq::Adjustment,side:usize)->Option<crate::sq::Adjustment> {
        let shift=scene.shift.get_mut(side)?;
        let value=match self {
            Self::To(value)=>value,
            Self::Step(delta)=>shift.saturating_add(delta),
        };
        let max=crate::sq::Adjustment::MAX_SHIFT;
        *shift=value.clamp(-max,max);
        Some(scene)
    }
}

#[derive(Clone)]
pub enum Action {
    SqDelayPanel, SqAdvancedPanel, SqShift(u64,usize,ShiftEdit),
    Profile(u64,Sq), SqConfirm(Option<(u64,bool)>), SqNumber(u64,String), SqApply(u64),
    Tap, Code(String), Unlock, Checked(Instant,Option<Grant>), Issues(Box<issues::Event>), Close, Pure, Scene(u64,crate::sq::Adjustment,bool),
    Refresh, Play(usize), CheckImages, Stop, Audit, Audited(String), ResetDsp, RefreshStatus,
    ZipPick, ZipReady(Instant,Result<Option<std::sync::Arc<crate::sq_archive::Staged>>,()>), ZipApply, ZipCancel,
}
// Avoid logging digits through iced's Debug formatter.
impl std::fmt::Debug for Action {
    fn fmt(&self,f:&mut std::fmt::Formatter<'_>)->std::fmt::Result{f.write_str("AudioSettings")}
}
fn msg(action:Action)->Message {Message::Studio(action)}

impl App {
    pub fn studio_action(&mut self,a:Action)->Task<Message>{
        match a {
            Action::ZipPick if self.studio.unlocked() && self.studio.zip_job.is_none()=>{
                let tag=Instant::now();
                self.studio.zip_job=Some(tag);
                let owner=self.hwnd;
                return Task::perform(crate::background(move || match crate::pick::sq_archive(owner) {
                    None=>Ok(None),
                    Some(path)=>crate::sq_archive::prepare(&path).map(|p|Some(std::sync::Arc::new(p))).ok_or(())
                }),move|result|msg(Action::ZipReady(tag,result)));
            }
            Action::ZipReady(tag,result) if self.studio.zip_job==Some(tag)=>{
                self.studio.zip_job=None;
                if self.studio.unlocked() {
                    match result {
                        Err(_)=>return self.notify("Проверьте ZIP, свободное место и формат записей WAV или FLAC".into()),
                        Ok(pack)=>self.studio.pending_zip=pack
                    }
                }
            }
            Action::ZipCancel=>self.studio.pending_zip=None,
            Action::ZipApply if self.studio.unlocked()=>{
                if let Some(mut pending)=self.studio.pending_zip.take() {
                    if std::sync::Arc::get_mut(&mut pending).is_none_or(|p|p.apply().is_err()){
                        return self.notify("Не удалось заменить набор SQ".into());
                    }
                    return self.studio_action(Action::Refresh);
                }
            }
            Action::Tap=>{
                if self.studio.tap(Instant::now()) {
                    return self.update(Message::SettingsTabSet(SettingsTab::Account));
                }
            }
            Action::Code(mut code) if self.studio.visible && !self.studio.unlocked() && self.studio.pending.is_none()=>{
                self.studio.code.zeroize();
                self.studio.code=code.chars().filter(char::is_ascii_digit).take(12).collect();
                code.zeroize();
            }
            Action::Unlock if self.studio.visible && !self.studio.unlocked() && self.studio.pending.is_none()=>{
                let Some(uid)=self.uid.clone() else { return self.notify_quick("Дождитесь загрузки аккаунта".into()); };
                if self.studio.blocked.is_some_and(|v| v>Instant::now()){
                    self.studio.note="Подождите минуту после последней попытки.".into();
                    return Task::none();
                }
                let code=Zeroizing::new(std::mem::take(&mut self.studio.code));
                let now=Instant::now();
                self.studio.pending=Some(now);
                self.studio.note="Проверяем…".into();
                return Task::perform(crate::background(move||studio_grant::unlock(uid,code)),move|r|msg(Action::Checked(now,r)));
            }
            Action::Checked(at,result) if self.studio.visible && self.studio.pending==Some(at)=>{
                self.studio.pending=None;
                if let Some(grant)=result {
                    if self.uid.as_ref()!=Some(&grant.uid) {return Task::none();}
                    if grant.save().is_err() {
                        self.studio.note="Не удалось сохранить доступ. Попробуйте ещё раз.".into();
                        return Task::none();
                    }
                    self.studio.activate(grant);
                    self.apply_speed();
                    if !self.studio.admin() {return self.update(Message::SettingsTabSet(SettingsTab::Sound));}
                } else { self.studio.failure(); }
            }
            Action::Issues(event)=>return self.issues_action(*event),
            Action::Close=>{
                let limited=self.traffic.cap().is_some();
                self.studio_lock();
                if limited {return self.restart_audio();}
            }
            Action::Pure=>{
                let previous=self.playback_quality();
                self.studio.pure=!self.studio.pure;
                self.studio.sq_confirm = None;
                self.studio.sq_number = None;
                if let Some(p) = &self.player {
                    if p.image_check_playing() { p.end_reference(); }
                    p.pan.stop_editing();
                }
                return self.refresh_quality(previous);
            }
            Action::SqDelayPanel if self.studio.unlocked()=>{
                self.studio.sq_delay_open=!self.studio.sq_delay_open;
                self.studio.sq_number=None;
                self.studio.sq_confirm=None;
            }
            Action::SqAdvancedPanel if self.studio.unlocked()=>{
                self.studio.sq_advanced_open=!self.studio.sq_advanced_open;
                self.studio.sq_confirm=None;
            }
            Action::SqShift(epoch,side,change) if self.studio.scene_enabled()=>{
                let Some(p)=&self.player else{return self.notify_quick("Нет аудиовыхода".into())};
                // Two rapid events may have come from the same frame. Modify
                // only the requested image using the latest draft on this route.
                let (now,current,_)=p.pan.status();
                if now!=epoch{return Task::none()}
                let Some(next)=change.apply(current,side) else{return Task::none()};
                if next!=current{return self.studio_action(Action::Scene(epoch,next,false))}
            }
            Action::SqConfirm(value) if self.studio.unlocked()=>self.studio.sq_confirm=value,
            Action::SqNumber(epoch,s) if self.studio.unlocked()=>self.studio.sq_number=Some((epoch,s.chars().take(7).collect())),
            Action::SqApply(epoch) if self.studio.scene_enabled()=>{
                let Some((id,s))=self.studio.sq_number.take() else{return Task::none()};
                let Some(p)=&self.player else{return Task::none()};
                let (now,mut next,_)=p.pan.status();
                if epoch!=now || id!=epoch{return Task::none()}
                let Some(delay)=s.trim().replace(',',".").parse::<f32>().ok().filter(|x|(-10.0..=10.0).contains(x)) else{
                    return self.notify_quick("Введите от −10 до 10 мс".into());
                };
                next.delay=(delay*100.).round() as i16;
                return self.studio_action(Action::Scene(epoch,next,false))
            }
            Action::Profile(epoch,cmd) if self.studio.scene_enabled()=>{
                self.studio.sq_confirm=None;
                self.studio.sq_number=None;
                let Some(p)=&self.player else{return Task::none()};
                if matches!(cmd,Sq::BindOutput(_)) {
                    let (_,bank)=p.pan.snapshot();
                    if bank.drafts!=bank.slots {
                        return self.notify_quick("Сохраните или отмените правки во всех профилях".into());
                    }
                }
                let anchor = if let Sq::Anchor(i) = &cmd { Some(*i) } else { None };
                let save=matches!(cmd,Sq::Save);
                if p.reconnecting() || !p.pan.command(epoch,cmd){
                    return self.notify_quick("Проверьте название, выход и доступ к файлу профилей".into());
                }
                if let Some(i) = anchor {
                    let (_, bank) = p.pan.snapshot();
                    return self.notify_quick(format!("Сохранено {} · {} · {}", SQ_MODES[i], sq_delay(bank.edit().anchors[i]), bank.edit().name))
                }
                if save{return self.notify_quick("Профиль SQ сохранён".into())}
            }
            Action::Scene(epoch,next,save) if self.studio.unlocked()=>{
                self.studio.sq_confirm=None;
                self.studio.sq_number=None;
                if self.studio.pure {return self.notify_quick("Выключите Pure Audio для настройки сцены".into());}
                let Some(p)=&self.player else{return self.notify_quick("Нет аудиовыхода".into())};
                if p.reconnecting() || !p.pan.adjust(epoch,next,save) {
                    return self.notify_quick("Проверьте аудиовыход и повторите настройку".into());
                }
                // Both music and SQ references read the same live output controls.
                if save{return self.notify_quick(if next==Default::default(){"Сцена сброшена"}else{"Сцена сохранена"}.into());}
            }
            Action::Refresh if self.studio.unlocked()=> {

                self.studio.references=references();
                self.studio.playing=None;
                if let Some(p)=&self.player {p.end_reference();}
            }
            Action::CheckImages if self.studio.scene_enabled() => {
                if self.starting { return self.notify_quick("Дождитесь запуска трека".into()) }
                if self.player.as_ref().is_none_or(|p| p.reconnecting()) {
                    return self.notify_quick("Дождитесь подключения аудиовыхода".into())
                }
                if self.muted || self.volume <= 0. {
                    return self.notify_quick("Для проверки включите звук на малой громкости".into())
                }
                if self.active && self.is_playing() { let _ = self.handle(Message::Toggle); }
                if let Some(p) = &self.player {
                    if let Err(e) = p.play_image_check(self.volume) { return self.notify_quick(e) }
                    self.studio.playing = None;
                }
            }
            Action::Play(idx) if self.studio.unlocked()=>{
                if self.starting {return self.notify_quick("Дождитесь запуска трека".into());}
                let Some(path)=self.studio.references.get(idx).cloned() else{return Task::none();};

                if self.active && self.is_playing() {let _=self.handle(Message::Toggle);}
                if let Some(p)=&self.player {
                    if let Err(e)=p.play_reference(&path, if self.muted {0.} else {self.volume}) {return self.notify(e);}
                    self.studio.playing=Some(idx);
                }
            }
            Action::Stop=>{

                if let Some(p)=&self.player {p.end_reference();}
                self.studio.playing=None;
            }
            Action::Audit if self.studio.role==Some(Role::Admin) && !self.studio.auditing=>{
                let paths:Vec<_>=self.downloads.iter().map(|s|s.path()).collect();
                self.studio.auditing=true;
                self.studio.note="Читаем заголовки и первые кадры…".into();
                return Task::perform(crate::background(move||{
                    let (mut flac,mut missing)=(0,0);
                    for path in &paths {
                        match crate::hires::inspect_file(path,false,false) {
                            Ok(Some(_))=>flac+=1,
                            Ok(None)=>{},
                            Err(_)=>missing+=1,
                        }
                    }
                    format!("Всего {} · FLAC {} · другие {} · ошибок {}",paths.len(),flac,paths.len()-flac-missing,missing)
                }),|s|msg(Action::Audited(s)));
            }
            Action::Audited(s)=>{
                self.studio.auditing=false;
                if self.studio.role==Some(Role::Admin) {self.studio.note=s;}
            }
            Action::ResetDsp if self.studio.role==Some(Role::Admin)=>{
                self.eq=Default::default(); self.speed=1.0; self.pitch=false;self.reverb=0;
                self.eight_d=Default::default(); self.normalize=false; self.crossfade=false;
                if let Some(p)=&self.player {p.pan.adjust(p.pan.status().0,Default::default(),true);}
                self.eq_apply(false);self.apply_speed();self.apply_volume();self.save_settings();
                self.studio.note="Эффекты выключены, скорость 1×. Личные файлы сохранены.".into();
            }
            Action::RefreshStatus if self.studio.unlocked()=>{}
            _=>{}
        }
        Task::none()
    }
    pub fn restore_studio(&mut self,uid:&str) {
        self.stop_issue_preview();
        self.studio.close();
        self.traffic.lock();
        if let Some(grant)=studio_grant::restore(uid) {
            self.studio.activate(grant);
            if let Some(p)=&self.player {p.pan.bind(self.studio.scene_enabled().then_some(uid));}
            self.traffic=crate::traffic::Settings::load_for(self.studio.admin_stamp());
        } else {
            // Different account, invalid ciphertext or a changed verifier.
            let _=studio_grant::revoke();
        }
    }
    pub fn studio_lock(&mut self) {
        self.stop_issue_preview();
        self.studio.close();
        if studio_grant::revoke().is_err() {
            self.studio.visible=true;
            self.studio.note="Не удалось сбросить сохранённый доступ на диске.".into();
        }
        let limited=self.traffic.cap().is_some();
        self.traffic.lock();
        if limited { self.invalidate_source(); }
        if let Some(p)=&self.player {p.end_reference();p.pan.bind(None);}
    }
    pub fn studio_access(&self)->Element<'_,Message>{
        if !self.studio.visible {return Space::new().into();}
        if self.studio.admin() && self.studio.issues.open {return self.studio.issues.view();}
        let mut card=column![].spacing(12);
        if !self.studio.unlocked() {
            card=card.push(text("Доступ · ASIS").size(22).font(ui::font_headline()).color(ui::c().text))
                .push(text("Введите личный код. Доступ сохранится для этого аккаунта до блокировки или выхода.").size(14).color(ui::c().muted))
                .push(text_input("Код",&self.studio.code).secure(true).on_input(|s|msg(Action::Code(s))).on_submit(msg(Action::Unlock)).style(ui::input).padding(12))
                .push(row![pill("Открыть",true,Action::Unlock),pill("Отмена",false,Action::Close)].spacing(8));
        } else {
            if self.studio.admin() {
                let bytes:u64=self.downloads.iter().map(|s|s.bytes).sum();
                let count=self.queue.iter().filter(|t|t.unavailable).count();
                card=card.push(text("Администратор").size(22).font(ui::font_headline()).color(ui::c().text))
                    .push(self.traffic.view())
                    .push(row![
                        button(text("Загрузить в библиотеку ASIS")).style(ui::accent).padding([10,16])
                            .on_press(crate::library_editor::add()),
                        button(text("Изменить запись")).style(ui::secondary).padding([10,16])
                            .on_press(crate::library_editor::open(None)),
                    ].spacing(8).wrap().vertical_spacing(8))
                    .push(button(text("Обращения на GitHub")).style(ui::secondary).padding([8,14])
                        .on_press(msg(Action::Issues(Box::new(issues::Event::Load(1))))))
                    .push(text(format!("В очереди {} · недоступно {} · на диске {} файлов, {}",self.queue.len(),count,self.downloads.len(),crate::offline::size_label(bytes))).color(ui::c().muted).size(14))
                    .push(row![pill("Проверить FLAC",false,Action::Audit),pill("Выключить эффекты",false,Action::ResetDsp)].spacing(8).wrap().vertical_spacing(8))
                    .push(github_downloads());
            }
            card=card.push(row![button(text("HQ Audio")).on_press(Message::SettingsTabSet(SettingsTab::Sound)).style(ui::accent).padding([9,16]),pill("Заблокировать",false,Action::Close)].spacing(8).wrap().vertical_spacing(8));
        }
        if !self.studio.note.is_empty() {card=card.push(text(&self.studio.note).size(14).color(ui::c().muted));}
        container(card).padding(16).width(Length::Fill).style(ui::popover).into()
    }

    pub fn sq_tabs(&self)->Element<'static,Message>{
        let (epoch,bank)=self.player.as_ref().map(|p|p.pan.snapshot()).unwrap_or_default();
        let mut tabs=row![].spacing(5);
        for (i,p) in bank.drafts.iter().enumerate(){
            let name=format!("{}{}",p.name.chars().take(13).collect::<String>(),if p!=&bank.slots[i] {" *"}else{""});
            tabs=tabs.push(button(text(name).size(12).center().width(Length::Fill))
                .width(Length::FillPortion(1)).padding([8,3]).style(ui::chip(bank.active==i))
                .on_press(msg(Action::Profile(epoch,Sq::Select(i)))));
        }
        tabs.into()
    }
    pub fn quick_balance(&self) -> Element<'static, Message> {
        let Some(player) = &self.player else {return text("Нет аудиовыхода").into()};
        let (epoch,bank) = player.pan.snapshot();
        let pct = bank.edit().scene.balance();
        let pos = match pct { 0=>"Центр".to_owned(), n if n<0=>format!("Влево {}%",-n), n=>format!("Вправо {n}%") };
        let mut block=column![text(format!("Сцена · {pos}")).font(ui::font_medium()).size(15)].spacing(7);
        let reason = if self.studio.pure {Some("Выключите Pure Audio для настройки сцены.")}
            else if player.reconnecting(){Some("Подключаем аудиовыход…")}
            else if bank.comparing {Some("Завершите сравнение в студии SQ.")}
            else if !bank.edit().enabled || !bank.slots[bank.active].enabled {Some("Включите SQ и сохраните профиль в студии.")}
            else {None};
        if let Some(reason) = reason {return block.push(text(reason).size(13)).into()}
        let mut keys=row![].spacing(5);
        for (label,n) in [("L",-100),("LC",-50),("C",0),("RC",50),("R",100)] {
            keys=keys.push(button(text(label).size(13).center().width(Length::Fill))
                .style(ui::chip(n==pct)).width(Length::Fill).padding([7,3])
                .on_press(msg(Action::Profile(epoch,Sq::Balance(n,true)))));
        }
        block=block.push(keys).push(iced::widget::slider(-100i16..=100,pct,
            move|v|msg(Action::Profile(epoch,Sq::Balance(v,false))))
            .step(1i16).on_release(msg(Action::Profile(epoch,Sq::StoreBalance)))
            .style(ui::eq_slider(true,1.)))
            .push(text(format!("Только громкость каналов. Сохраняется в «{}» для этого выхода.",bank.edit().name))
                .size(12).color(ui::c().muted));
        block.into()
    }
    pub fn studio_sound(&self)->Element<'_,Message>{
        let mut panel=column![
            row![pill(if self.studio.pure {"Pure · включён"} else {"Pure"},self.studio.pure,Action::Pure),
                text(if self.traffic.cap().is_some() {"Экономия трафика временно отключает требование FLAC. Сохраняются исходная скорость и воспроизведение без эффектов."} else {"Только FLAC, исходная скорость, без эффектов, эквалайзера, выравнивания и переходов. Выбор другого качества выключает Pure."}).size(13).color(ui::c().muted).width(Length::Fill)].spacing(14).align_y(iced::Alignment::Center)
        ].spacing(14);
        if !self.studio.unlocked() {return panel.into();}
        let (epoch,bank)=self.player.as_ref().map(|p|p.pan.snapshot()).unwrap_or_default();
        let profile=bank.edit();
        let adjustment=profile.scene;
        let delay=adjustment.delay;
        let enabled=self.studio.scene_enabled();
        let command=move|cmd|Action::Profile(epoch,cmd);
        let control=|name:&'static str,action|button(text(name).size(13)).padding([9,13])
            .style(ui::chip(false)).on_press_maybe(enabled.then(||msg(action)));
        let note=|s:&'static str|text(s).size(13).color(ui::c().muted);
        let heading=|s:&'static str|text(s).size(17).font(ui::font_medium()).color(ui::c().text);
        let status=if self.studio.pure {"Чтобы настроить SQ, выключите Pure Audio."}
            else if bank.comparing {"Слушаете без SQ и эквалайзера ASIS."}
            else if bank.dirty() {"В профиле есть несохранённые изменения."}
            else if bank.legacy {"Задержка и уровни перенесены. Калибровочное моно отключено."}
            else {"Профиль этого аудиовыхода"};
        panel=panel.push(self.mark("HQ Audio",text("HQ Audio · студия SQ").size(25).font(ui::font_headline()).color(ui::c().text).width(Length::Fill)))
            .push(self.sq_tabs())
            .push(self.quick_balance())
            .push(row![text_input("Название профиля",&profile.name).on_input(move|s|msg(Action::Profile(epoch,Sq::Rename(s)))).padding(8),
                pill(if profile.enabled {"SQ включён"}else{"SQ выключен"},profile.enabled,command(Sq::Enable))].spacing(8))
            .push(note(status));
        if let Some(player)=&self.player {
            panel=panel.push(text(format!("Аудиовыход · {}",player.pan.output_label())).size(13).color(ui::c().muted));
        }

        let mut images=column![
            heading("Образы LC и RC"),
            note("LC находится между левым краем и центром, RC между центром и правым краем. В стерео положение образов приблизительное. Оба сдвига действуют одновременно."),
            note("Минус сдвигает влево, плюс вправо с шагом 1%. До 100% действует прежняя шкала, до 300% можно двигать дальше к соседней позиции."),
            image_shift(epoch,adjustment.shift[0],0,enabled),
            image_shift(epoch,adjustment.shift[1],1,enabled)
        ].spacing(10);
        if delay!=0 {
            images=images.push(row![
                text(format!("Общая задержка {} сдвигает и L, C, R. Можно убрать её и оставить обе поправки.",sq_delay(delay)))
                    .size(13).color(ui::c().accent).width(Length::Fill),
                control("Убрать задержку",command(Sq::Recall(2)))
            ].spacing(12).align_y(iced::Alignment::Center));
        }
        images=images.push(row![
                button(text("Сохранить оба").size(14).font(ui::font_medium())).padding([10,16]).style(ui::accent)
                    .on_press_maybe(enabled.then(||msg(command(Sq::Save)))),
                control("Отменить правки",command(Sq::Cancel)),
                control(if bank.comparing {"Вернуть SQ"}else{"Сравнить со стерео"},command(Sq::Compare))
            ].spacing(8).wrap().vertical_spacing(6))
            .push(note("Оба сдвига сохраняются вместе с остальными правками выбранного профиля."));
        let checking = self.player.as_ref().and_then(|p| p.image_check_label());
        let test_button = if checking.is_some() {
            button(text("Остановить проверку").size(14)).padding([10,16]).style(ui::accent)
                .on_press(msg(Action::Stop))
        } else {
            button(text("Проверка LC и RC").size(14)).padding([10,16]).style(ui::chip(false))
                .on_press_maybe(enabled.then(|| msg(Action::CheckImages)))
        };
        images=images
            .push(note("Перед проверкой убавьте громкость. За 10 секунд сигнал пройдёт от L до R. Музыка останется на паузе."))
            .push(row![test_button, column![
                text(checking.unwrap_or("По 2 секунды на позицию")).size(14).font(ui::font_medium())
                    .color(if checking.is_some() {ui::c().accent} else {ui::c().text}),
                note("L → LC → C → RC → R")
            ].spacing(3)].spacing(14).align_y(iced::Alignment::Center).wrap().vertical_spacing(6));
        panel=panel.push(container(images).width(Length::Fill).padding(14).style(ui::tile))
            .push(sq_panel("Задержка всей сцены",sq_delay(delay),self.studio.sq_delay_open,Action::SqDelayPanel));

        if self.studio.sq_delay_open {
            let position=(1001-delay) as u16;
            let set=move |pos:u16| Action::Scene(epoch,crate::sq::Adjustment{delay:1001-pos as i16,..adjustment},false);
            let selected=(0..5).fold(row![].spacing(6),|row,i|row.push(
                button(text(SQ_MODES[i]).size(13).width(Length::Fill).center()).padding([10,3]).width(Length::FillPortion(1))
                    .on_press_maybe(enabled.then(|| msg(command(Sq::Recall(i)))))
                    .style(ui::chip(bank.editing.map_or(delay == profile.anchors[i], |j| j == i)))));
            let label=format!("L  {:.2} мс     R  {:.2} мс",(-delay).max(0) as f32/100.,delay.max(0) as f32/100.).replace('.',",");
            let number=self.studio.sq_number.as_ref().filter(|(e,_)|*e==epoch).map(|(_,n)|n.as_str()).unwrap_or("");
            panel=panel
                .push(note("Пять кнопок задают общую задержку для всей сцены. Выберите точку и передвиньте динамик. Положение C всегда убирает задержку. Отдельные поправки LC и RC сохраняются."))
                .push(canvas(Scene { epoch, adjustment, enabled }).width(Length::Fill).height(156))
                .push(selected)
                .push(row![control("← 0,01 мс",set(position.saturating_sub(1).max(1))),
                    iced::widget::slider(1u16..=2001,position,move|v|msg(set(v))).step(1u16).style(ui::eq_slider(enabled,1.0)),
                    control("0,01 мс →",set((position+1).min(2001)))].spacing(10).align_y(iced::Alignment::Center))
                .push(text(label).size(16).color(ui::c().text))
                .push(note("Для точного ввода укажите миллисекунды. Минус задерживает левый канал, плюс правый."))
                .push(row![text_input("−L / +R, мс",number).padding(8).width(130).on_input(move|s|msg(Action::SqNumber(epoch,s))).on_submit(msg(Action::SqApply(epoch))),
                    control("Ввести",Action::SqApply(epoch)),control("Убрать задержку",command(Sq::Recall(2)))].spacing(8).wrap().vertical_spacing(6));
            if let Some(i)=bank.editing.filter(|_|enabled) {
                if let Some(range)=profile.anchor_range(i) {
                    let allowed=range.contains(&delay);
                    let a=range.start().abs();
                    let b=range.end().abs();
                    let side=if *range.start()>0 {"R"}else{"L"};
                    let limits=format!("от {:.2} до {:.2} мс",a.min(b) as f32/100.,a.max(b) as f32/100.).replace('.',",");
                    let info=format!("Кнопка {} сейчас хранит {}. Для неё доступна задержка канала {side} {limits}.",
                        SQ_MODES[i],sq_delay(profile.anchors[i]));
                    panel=panel.push(text(info).size(14)
                            .color(if allowed{ui::c().text}else{ui::c().accent}))
                        .push(button(text(format!("Запомнить {} для кнопки {}",sq_delay(delay),SQ_MODES[i])).size(14)).padding([10,14])
                            .on_press_maybe(allowed.then(||msg(command(Sq::Anchor(i))))).style(ui::chip(allowed)));
                }
            }
            panel=panel.push(note("Запись в кнопку сохраняет и весь профиль. Если сохранить только профиль, значения пяти кнопок останутся прежними."));
        }

        panel=panel
            .push(row![heading("Уровни каналов").width(Length::Fill),
                control("Оба по 0 дБ",Action::Scene(epoch,crate::sq::Adjustment{trim:[0,0],..adjustment},false))].spacing(8))
            .push(output_level(epoch,adjustment,0,enabled))
            .push(output_level(epoch,adjustment,1,enabled))
            .push(sq_panel("Дополнительно","Эквалайзер и сброс".into(),self.studio.sq_advanced_open,Action::SqAdvancedPanel));

        if self.studio.sq_advanced_open {
            if let Some(player)=&self.player {
                let (bound,choices)=player.pan.bindings();
                if !choices.is_empty() || bound.is_some(){
                    panel=panel.push(heading("Привязка профилей"))
                        .push(note("Если система заново определила устройство, выберите его сохранённые профили. Изменения будут общими для обоих выходов."));
                    let mut buttons=row![pill("Свои профили",bound.is_none(),command(Sq::BindOutput(None)))].spacing(8);
                    for (id,name) in choices {
                        let selected=bound.as_ref()==Some(&id);
                        buttons=buttons.push(button(text(name).size(13)).padding([9,13]).style(ui::chip(selected))
                            .on_press_maybe((enabled && !selected).then(||msg(command(Sq::BindOutput(Some(id)))))));
                    }
                    panel=panel.push(buttons.wrap().vertical_spacing(6));
                }
                let eq=if self.studio.pure {"Pure Audio · эквалайзер ASIS отключён".to_owned()}else{player.pan.eq_label()};
                panel=panel.push(heading("Эквалайзер профиля")).push(text(eq).size(14).color(ui::c().text))
                    .push(note("В ASIS работает один эквалайзер. Системные эффекты и обработка в наушниках могут дополнительно изменить звук."));
            }
            panel=panel
                .push(note("Копия сохранит текущие значения, даже если позже изменить общий эквалайзер. После выбора нажмите «Сохранить профиль»."))
                .push(row![control("Скопировать эквалайзер ASIS в профиль",command(Sq::Eq)),control("Использовать общий эквалайзер ASIS",command(Sq::Bypass))].spacing(8).wrap().vertical_spacing(6))
                .push(heading("Сброс настроек SQ"))
                .push(row![control("Сбросить этот профиль",Action::SqConfirm(Some((epoch,false)))),control("Сбросить SQ на всех выходах",Action::SqConfirm(Some((epoch,true))))].spacing(8).wrap().vertical_spacing(6));
            if let Some((_,all))=self.studio.sq_confirm.filter(|(e,_)|*e==epoch) {
                let confirmation=if all {
                    let outputs=self.player.as_ref().map(|p|p.pan.reset_description()).unwrap_or_default();
                    format!("Сбросить все профили, черновики и привязки этого аккаунта на ПК? Выходы · {outputs}. Сброс затронет и ранее отключённые устройства.")
                }else{
                    "Сбросить сдвиги LC и RC, задержку, позиции, уровни, эквалайзер и название этого профиля? Если профиль общий, изменения затронут все привязанные выходы.".into()
                };
                panel=panel.push(text(confirmation).size(14))
                    .push(row![control("Сбросить",command(if all {Sq::ResetAll}else{Sq::Reset})),control("Отмена",Action::SqConfirm(None))].spacing(8));
            }
        }
        panel=panel.push(row![pill("Сохранить профиль",bank.dirty(),command(Sq::Save)),
            control("Отменить правки",command(Sq::Cancel))].spacing(8).wrap().vertical_spacing(6));
        panel=panel
            .push(text("Эталоны SQ").size(19).font(ui::font_medium()).color(ui::c().text))
            .push(text("Начните с малой громкости. Чтобы услышать эталон без поправок SQ, нажмите «Сравнить со стерео».").size(13).color(ui::c().muted))
            .push(row![pill(if self.studio.zip_job.is_some() {"Проверка ZIP…"}else{"Выбрать ZIP"},false,Action::ZipPick),pill("Стоп",false,Action::Stop)].spacing(8));
        let playing=self.player.as_ref().is_some_and(|p|p.reference_playing());
        if let Some(set)=self.studio.pending_zip.as_ref() {
            panel=panel.push(text(format!("Записей в архиве · {}. Установить этот набор?",set.count())))
                .push(row![pill("Установить",true,Action::ZipApply),pill("Отмена",false,Action::ZipCancel)].spacing(8));
        }
        for (i,path) in self.studio.references.iter().enumerate() {
            let selected=playing && self.studio.playing==Some(i);
            let name=path.file_stem().unwrap_or_default().to_string_lossy().to_string();
            panel=panel.push(button(text(name).size(15)).width(Length::Fill).padding([10,14])
                .on_press(msg(if selected {Action::Stop} else {Action::Play(i)})).style(ui::chip(selected)));
        }
        panel.push(pill("Заблокировать HQ Audio",false,Action::Close)).into()
    }
}

fn download_total(total: crate::update::DownloadTotal) -> String {
    match total.known {
        None => "Нет данных".into(),
        Some(n) if total.partial => format!("Не менее {}", crate::grouped(n)),
        Some(n) => crate::grouped(n),
    }
}

fn github_downloads() -> Element<'static, Message> {
    use iced::alignment::Horizontal::Right;
    let colors = ui::c();
    let mut body = column![
        text("Скачивания с GitHub").font(ui::font_medium()).size(18).color(colors.text),
    ].spacing(8);
    if let Some(stats) = crate::update::download_counts() {
        body = body.push(row![
            text("Платформа").size(13).color(colors.muted).width(Length::FillPortion(3)),
            text("Последняя версия").size(13).color(colors.muted).width(Length::FillPortion(4)),
            text("Всего").size(13).color(colors.muted).width(Length::FillPortion(3)).align_x(Right),
        ].spacing(8));
        for (label, platform) in ["Android", "Windows", "Galaxy Watch", "Linux"].into_iter().zip(stats.platforms) {
            let latest = match platform.latest {
                Some(([a, b, c], count)) => {
                    let value = download_total(crate::update::DownloadTotal{
                        known:count, partial:label=="Linux" && stats.linux_latest_partial
                    });
                    format!("{a}.{b}.{c} · {value}")
                }
                None => "Нет данных".into(),
            };
            body = body.push(row![
                text(label).size(14).color(colors.text).width(Length::FillPortion(3)),
                text(latest).size(14).color(colors.text).width(Length::FillPortion(4)),
                text(download_total(platform.total)).size(14).font(ui::font_medium()).color(colors.text)
                    .width(Length::FillPortion(3)).align_x(Right),
            ].spacing(8));
        }
        for (name, total) in crate::update::LINUX_PACKAGES.iter().zip(stats.linux_files) {
            if total.known.is_none() && !total.partial { continue; }
            let (arch,kind)=name.split_once('.').unwrap();
            body = body.push(row![
                text(format!("Linux · {arch} · {kind}")).size(13).color(colors.muted).width(Length::Fill),
                text(download_total(total)).size(13).color(colors.muted)
            ].spacing(8));
        }
        body = body.push(row![
            text(format!("Итого · выпусков {}", stats.releases)).size(15).font(ui::font_medium()).color(colors.text).width(Length::Fill),
            text(download_total(stats.total)).size(16).font(ui::font_medium()).color(colors.accent),
        ].spacing(8).align_y(iced::Alignment::Center))
        .push(text("До 20 последних публичных выпусков. Включены обновления и повторные скачивания. Число пользователей неизвестно.")
            .size(13).color(colors.muted));
    } else {
        body = body.push(text("Данные появятся после проверки обновлений.").size(14).color(colors.muted));
    }
    container(body).width(Length::Fill).style(ui::tile).padding(14).into()
}

fn pill(label:&'static str,on:bool,a:Action)->Element<'static,Message>{
    button(text(label).size(14)).padding([10,16]).style(ui::chip(on)).on_press(msg(a)).into()
}
fn shift_label(shift:i16)->String {
    match shift {
        0=>"0%".to_owned(),
        n if n<0=>format!("−{}%",n.unsigned_abs()),
        n=>format!("+{n}%"),
    }
}

fn image_shift(epoch:u64,shift:i16,side:usize,enabled:bool)->Element<'static,Message>{
    let max=crate::sq::Adjustment::MAX_SHIFT;
    let change=move |edit|msg(Action::SqShift(epoch,side,edit));
    let step=|label:&'static str,delta:i16| {
        button(text(label).size(16).center()).width(36).padding([7,5])
            .on_press_maybe((enabled && (-max..=max).contains(&(shift+delta))).then(||change(ShiftEdit::Step(delta))))
            .style(ui::chip(false))
    };
    row![
        text(if side==0 {"LC"} else {"RC"}).font(ui::font_medium()).size(16).color(ui::c().text).width(28),
        text(shift_label(shift)).font(ui::font_medium()).size(15)
            .color(if shift!=0 && enabled{ui::c().accent}else{ui::c().muted}).width(58),
        step("−",-1),
        iced::widget::slider(-max..=max,shift,move|n|change(ShiftEdit::To(n)))
            .step(1i16).default(0i16).style(ui::eq_slider(enabled,1.)),
        step("+",1),
        button(text("В ноль").size(13).center()).padding([8,10]).style(ui::chip(false))
            .on_press_maybe((enabled && shift!=0).then(||change(ShiftEdit::To(0))))
    ].spacing(8).align_y(iced::Alignment::Center).into()
}

fn sq_panel(label:&'static str,summary:String,open:bool,action:Action)->Element<'static,Message>{
    button(row![
        text(label).font(ui::font_medium()).size(17).width(Length::Fill),
        text(summary).size(14).color(ui::c().muted),
        ui::icon(if open{ui::UP}else{ui::CHEVRON},18.,ui::c().accent),
    ].spacing(8).align_y(iced::Alignment::Center)).width(Length::Fill).padding([11,12])
        .on_press(msg(action)).style(ui::secondary).into()
}

fn output_level(epoch:u64, current:crate::sq::Adjustment, channel:usize, enabled:bool)->Element<'static,Message>{
    let trim = current.trim[channel];
    let update = move |value: i16| {
        let mut next = current;
        next.trim[channel] = (-value).clamp(0,crate::sq::Adjustment::MAX_TRIM as i16) as u8;
        msg(Action::Scene(epoch, next, false))
    };
    let side = if channel == 0 { "L" } else { "R" };
    let db = if trim == 0 { "0,0".to_owned() } else { format!("−{},{}",trim/10,trim%10) };
    let step = |label: &'static str, amount: i16| {
        let next = -(trim as i16) + amount;
        button(text(label).size(15).center()).width(36).padding([7,5])
            .on_press_maybe((enabled && (-120..=0).contains(&next)).then(||update(next)))
            .style(ui::chip(false))
    };
    row![
        text(side).font(ui::font_medium()).size(15).color(ui::c().accent).width(18),
        text(format!("{db} дБ")).size(14).color(ui::c().text).width(78),
        step("−",-1),
        iced::widget::slider(-120i16..=0,-(trim as i16),update).step(1i16).style(ui::eq_slider(enabled,1.)),
        step("+",1)
    ].spacing(8).align_y(iced::Alignment::Center).into()
}
const SQ_MODES: [&str; 5] = ["L", "LC", "C", "RC", "R"];

fn sq_delay(delay: i16) -> String {
    let side = match delay { 0 => "", d if d > 0 => "R ", _ => "L " };
    format!("{side}{:.2} мс", delay.abs() as f32 / 100.).replace('.', ",")
}

struct Scene {
    epoch: u64,
    adjustment: crate::sq::Adjustment,
    enabled: bool,
}
impl Scene {
    // The five cabinet markers span 10%..90% of the dashboard width.
    fn delay_at(x: f32, width: f32) -> i16 {
        ((0.5 - x / width.max(1.0)) * 2500.).round().clamp(-1000., 1000.) as i16
    }
}
impl canvas::Program<Message> for Scene {
    type State = Option<(u64, f32)>;
    fn update(&self,state:&mut Self::State,event:&canvas::Event,bounds:iced::Rectangle,cursor:iced::mouse::Cursor)->Option<canvas::Action<Message>> {
        use iced::{mouse, widget::canvas::Event};
        if !self.enabled || state.is_some_and(|(e,_)| e != self.epoch) { *state = None; }
        if !self.enabled { return None }
        match event {
            Event::Mouse(mouse::Event::ButtonPressed(mouse::Button::Left)) => {
                let at = cursor.position_in(bounds)?;
                let speaker_x = (0.5 - self.adjustment.delay as f32 / 2500.) * bounds.width;
                let diff = at.x - speaker_x;
                *state = Some((self.epoch, if diff.abs() <= 16. { diff } else { 0. }));
            }
            Event::Mouse(mouse::Event::CursorMoved{..}) if state.is_some() => {}
            Event::Mouse(mouse::Event::ButtonReleased(mouse::Button::Left)) if state.is_some() => {
                *state = None;
                return Some(canvas::Action::request_redraw().and_capture())
            }
            Event::Window(iced::window::Event::Unfocused) => { *state = None; return None }
            _ => return None,
        }
        let (_, offset) = (*state)?;
        let delay = Self::delay_at(cursor.position()?.x - bounds.x - offset, bounds.width);
        let next = crate::sq::Adjustment { delay, ..self.adjustment };
        Some(canvas::Action::publish(msg(Action::Scene(self.epoch, next, false))).and_capture())
    }
    fn mouse_interaction(&self,state:&Self::State,bounds:iced::Rectangle,cursor:iced::mouse::Cursor)->iced::mouse::Interaction {
        use iced::mouse::Interaction;
        if !self.enabled { Interaction::default() }
        else if state.is_some() { Interaction::Grabbing }
        else if cursor.is_over(bounds) { Interaction::Grab }
        else { Interaction::default() }
    }
    fn draw(&self,_:&Self::State,renderer:&iced::Renderer,_:&iced::Theme,bounds:iced::Rectangle,_:iced::mouse::Cursor)->Vec<canvas::Geometry>{
        use canvas::{Path,Stroke};
        use iced::{Color,Point,Size};
        let mut f=canvas::Frame::new(renderer,bounds.size());
        let w=bounds.width;let h=bounds.height;
        let p=|x:f32,y:f32| Point::new(w*x,h*y);
        let hot=ui::c().accent;
        let grey=Color::from_rgb8(123,134,156);
        f.fill(&Path::rounded_rectangle(p(0.,0.),Size::new(w,h),18.0.into()),Color::from_rgb8(15,16,23));
        let cabin=Path::new(|b|{
            b.move_to(p(0.115,0.74));b.line_to(p(0.19,0.20));b.bezier_curve_to(p(0.25,0.02),p(0.75,0.02),p(0.81,0.20));b.line_to(p(0.885,0.74));
            b.bezier_curve_to(p(0.79,0.56),p(0.21,0.56),p(0.115,0.74));b.close();
        });
        f.fill(&cabin,Color::from_rgb8(30,35,48));
        f.stroke(&cabin,Stroke::default().with_width(2.).with_color(grey));
        for x in [0.094,0.906] {
            f.fill(&Path::rounded_rectangle(p(x-0.045,0.465),Size::new(w*0.09,33.),10.0.into()),grey.scale_alpha(0.4));
        }
        let dash=Path::new(|b|{b.move_to(p(0.12,0.82)); b.bezier_curve_to(p(0.25,0.66),p(0.75,0.66),p(0.88,0.82));});
        f.stroke(&dash,Stroke::default().with_width(1.6).with_color(grey));
        let wheel=p(0.3,0.83);
        f.stroke(&Path::circle(wheel,20.),Stroke::default().with_width(4.).with_color(Color::from_rgb8(147,156,174)));
        for (x,y) in [(0.27,0.8),(0.33,0.8),(0.30,0.95)]{f.stroke(&Path::line(wheel,p(x,y)),Stroke::default().with_width(3.).with_color(grey));}
        f.fill(&Path::rounded_rectangle(p(0.45,0.73),Size::new(w*0.1,23.),4.0.into()),grey.scale_alpha(0.6));
        for i in 0..5 {
            let point=p((i as f32+0.5)*0.2,if i==0||i==4 {0.565}else{0.43});
            f.fill(&Path::circle(point,5.),grey);
        }
        {
            let pos=(1000-self.adjustment.delay) as f32/500.;
            let point=p((pos+0.5)*0.2,0.43+((pos-2.).abs()-1.).max(0.)*0.135);
            for j in 1..=5 { f.fill(&Path::circle(point,10.+j as f32*5.),hot.scale_alpha(0.09)); }
            f.stroke(&Path::circle(point,15.),Stroke::default().with_width(1.8).with_color(hot));
            let speaker = Path::new(|b| {
                for (i,(x,y)) in [(-9.,-3.),(-5.,-3.),(0.,-7.),(0.,7.),(-5.,3.),(-9.,3.)].into_iter().enumerate() {
                    let at = Point::new(point.x+x, point.y+y);
                    if i == 0 { b.move_to(at) } else { b.line_to(at) }
                }
                b.close();
            });
            f.fill(&speaker,hot);
            let wave = Path::new(|b|{
                b.move_to(Point::new(point.x+4.,point.y-5.));
                b.bezier_curve_to(Point::new(point.x+9.,point.y-3.),Point::new(point.x+9.,point.y+3.),Point::new(point.x+4.,point.y+5.));
            });
            f.stroke(&wave,Stroke::default().with_width(2.).with_color(hot));
        }
        vec![f.into_geometry()]
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn two_images_are_independent_of_delay_and_channel_levels() {
        let base=crate::sq::Adjustment{delay:125,trim:[18,24],..Default::default()};
        let lc=ShiftEdit::To(-20).apply(base,0).unwrap();
        let both=ShiftEdit::To(40).apply(lc,1).unwrap();
        assert_eq!(both,crate::sq::Adjustment{shift:[-20,40],..base});
        let fine=ShiftEdit::Step(1).apply(both,0).unwrap();
        assert_eq!(fine,crate::sq::Adjustment{shift:[-19,40],..base});
        let right=ShiftEdit::To(0).apply(fine,0).unwrap();
        assert_eq!(right,crate::sq::Adjustment{shift:[0,40],..base});
        assert_eq!(ShiftEdit::To(0).apply(right,1),Some(base));
        assert_eq!(ShiftEdit::Step(i16::MAX).apply(right,1).unwrap().shift,[0,300]);
        assert_eq!(ShiftEdit::Step(i16::MIN).apply(lc,0).unwrap().shift,[-300,0]);
        assert!(ShiftEdit::To(1).apply(both,2).is_none());
        assert_eq!(shift_label(-1),"−1%");
        assert_eq!(shift_label(1),"+1%");
        assert_eq!(shift_label(0),"0%");
    }
    #[test] fn dashboard_matches_delay_and_clamps_at_mirrors() {
        for (x, delay) in [(0.,1000),(100.,1000),(300.,500),(500.,0),(700.,-500),(900.,-1000),(1200.,-1000)] {
            assert_eq!(Scene::delay_at(x,1000.), delay);
        }
        assert_eq!(sq_delay(499), "R 4,99 мс");
        assert_eq!(sq_delay(-1), "L 0,01 мс");
        assert_eq!(sq_delay(0), "0,00 мс");
    }
    #[test]
    fn github_downloads_are_admin_only_and_mark_missing_data() {
        use crate::update::DownloadTotal;
        let mut studio = Studio::default();
        assert!(!studio.admin());
        studio.role = Some(Role::Hq);
        assert!(!studio.admin());
        studio.role = Some(Role::Admin);
        assert!(studio.admin());
        studio.close();
        assert!(!studio.admin());
        assert_eq!(download_total(DownloadTotal::default()), "Нет данных");
        assert_eq!(download_total(DownloadTotal {known: Some(0), partial: false}), "0");
        assert_eq!(download_total(DownloadTotal {known: Some(1041), partial: true}), "Не менее 1 041");
    }
    #[test] fn requires_twelve_taps_with_no_long_gap(){
        let mut state=Studio::default();
        let t=Instant::now();
        for _ in 0..11 {assert!(!state.tap(t));}
        assert!(!state.tap(t+Duration::from_secs(3)));
        for _ in 0..10 {assert!(!state.tap(t+Duration::from_secs(3)));}
        assert!(state.tap(t+Duration::from_secs(3)));
        for _ in 0..5 {state.failure();}
        assert!(state.blocked.is_some_and(|time|time>Instant::now()));
    }
    #[test] fn lock_rejects_pending_moderation_and_unverified_stamps() {
        let now=Instant::now();
        let mut st=Studio{role:Some(Role::Hq),stamp:Some("id".into()),moderating:Some(now),pending:Some(now),..Studio::default()};
        assert!(st.admin_stamp().is_none());
        st.role=Some(Role::Admin);
        assert_eq!(st.admin_stamp(),Some("id"));
        st.close();
        assert!(st.admin_stamp().is_none() && st.pending.is_none() && st.moderating.is_none());
        assert!(!st.unlocked());
    }
    #[test] fn pure_restores_saved_quality_and_hq_is_not_admin(){
        let mut st=Studio{role:Some(Role::Hq),..Studio::default()};
        assert!(st.unlocked() && st.role!=Some(Role::Admin));
        for q in Quality::ALL {
            st.pure=true;
            assert_eq!(st.quality(q),Quality::OnlyFlac);
            assert!(!st.scene_enabled());
            st.pure=false;
            assert_eq!(st.quality(q),q);
        }
        st.close();
        assert!(!st.scene_enabled());
        assert!(st.role.is_none());
    }
    #[test] fn fails_closed_and_guards_pan(){
        assert!(!valid("",None) && !valid("a",Some("x:y")));
        assert_eq!(studio_grant::role(""),None);
        let mut st=Studio{..Studio::default()};
        assert!(!st.scene_enabled());
        st.role=Some(Role::Admin);
        assert!(st.scene_enabled());
        st.pure=true;
        assert!(!st.scene_enabled());
        st.close();
        assert!(!st.unlocked());
    }
}
