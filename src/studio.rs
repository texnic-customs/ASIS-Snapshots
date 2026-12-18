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

#[derive(Clone)]
pub enum Action {
    Profile(u64,Sq), SqConfirm(Option<(u64,bool)>), SqNumber(u64,String), SqApply(u64),
    Tap, Code(String), Unlock, Checked(Instant,Option<Grant>), Issues(Box<issues::Event>), Close, Pure, Scene(u64,crate::sq::Adjustment,bool),
    Refresh, Play(usize), Stop, Audit, Audited(String), ResetDsp, RefreshStatus,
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
                return self.refresh_quality(previous);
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
                let anchor=matches!(cmd,Sq::Anchor(_));
                let save=matches!(cmd,Sq::Save);
                if p.reconnecting() || !p.pan.command(epoch,cmd){
                    return self.notify_quick(if anchor {"Точка должна оставаться между соседними позициями"} else {"Проверьте название, выход и доступ к файлу профилей"}.into());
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
                    .push(button(text("Библиотека ASIS · Добавить или изменить запись")).style(ui::accent).padding([10,16])
                        .on_press(crate::library_editor::open(None)))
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
        let position=(1001-delay) as u16;
        let set=move |pos:u16| Action::Scene(epoch,crate::sq::Adjustment{delay:1001-pos as i16,..adjustment},false);
        let step=move |delay| Action::Scene(epoch,crate::sq::Adjustment{delay,..adjustment},false);
        let command=move|cmd|Action::Profile(epoch,cmd);
        let modes=["L","LC","C","RC","R"];
        let selected=(0..5).fold(row![].spacing(6),|row,i|row.push(
            button(text(modes[i]).size(13).width(Length::Fill).center()).padding([10,3]).width(Length::FillPortion(1))
                .on_press(msg(step(profile.anchors[i]))).style(ui::chip(delay==profile.anchors[i]))));
        let label=format!("L  {:.2} мс     R  {:.2} мс",(-delay).max(0) as f32/100.,delay.max(0) as f32/100.).replace('.',",");
        let control=|name:&'static str,action|button(text(name).size(13)).padding([9,13]).style(ui::chip(false)).on_press(msg(action));
        let number=self.studio.sq_number.as_ref().filter(|(e,_)|*e==epoch).map(|(_,n)|n.as_str()).unwrap_or("");
        panel=panel.push(self.mark("HQ Audio",text("HQ Audio · студия SQ").size(25).font(ui::font_headline()).color(ui::c().text).width(Length::Fill)))
            .push(self.sq_tabs())
            .push(row![text_input("Название профиля",&profile.name).on_input(move|s|msg(Action::Profile(epoch,Sq::Rename(s)))).padding(8),
                pill(if profile.enabled {"SQ включён"}else{"SQ выключен"},profile.enabled,command(Sq::Enable))].spacing(8))
            .push(text(if self.studio.pure {"Pure Audio временно отключает сцену"} else if bank.comparing {"Слушаете без SQ и эквалайзера ASIS"}else if bank.dirty() {"Изменения не сохранены"}else if bank.legacy {"Задержка и уровни перенесены. Калибровочное моно отключено."}else{"Профиль этого аудиовыхода"}).size(13).color(ui::c().muted))
            .push(canvas(Scene(position)).width(Length::Fill).height(156))
            .push(selected)
            .push(row![control("−",set(position.saturating_sub(1).max(1))),
                iced::widget::slider(1u16..=2001,position,move|v|msg(set(v))).style(ui::eq_slider(!self.studio.pure,1.0)),
                control("+",set((position+1).min(2001)))].spacing(10).align_y(iced::Alignment::Center))
            .push(text(label).size(16).color(ui::c().text))
            .push(row![control("L +0,01",step((delay-1).max(-1000))),
                text_input("−L / +R, мс",number).padding(8).width(130).on_input(move|s|msg(Action::SqNumber(epoch,s))).on_submit(msg(Action::SqApply(epoch))),
                control("Ввести",Action::SqApply(epoch)),control("R +0,01",step((delay+1).min(1000)))].spacing(8).wrap().vertical_spacing(6))
            .push(text("Сдвиг меняет задержку без смешивания каналов. Для калибровки подберите задержку и назначьте точку. Центр всегда равен нулю.").size(13).color(ui::c().muted))
            .push(row![control("Задать L",command(Sq::Anchor(0))),control("Задать LC",command(Sq::Anchor(1))),
                control("Задать RC",command(Sq::Anchor(3))),control("Задать R",command(Sq::Anchor(4)))].spacing(8).wrap().vertical_spacing(6))
            .push(row![text("Уровни каналов").size(17).font(ui::font_medium()).color(ui::c().text).width(Length::Fill),
                control("Оба по 0 дБ",Action::Scene(epoch,crate::sq::Adjustment{trim:[0,0],..adjustment},false))].spacing(8))
            .push(output_level(epoch,adjustment,0,!self.studio.pure))
            .push(output_level(epoch,adjustment,1,!self.studio.pure))
            .push(row![pill("Сохранить",bank.dirty(),command(Sq::Save)),
                control("Отменить изменения",command(Sq::Cancel)),
                pill(if bank.comparing {"Вернуть SQ"}else{"Сравнить со стерео"},bank.comparing,command(Sq::Compare))].spacing(8).wrap().vertical_spacing(6))
            .push(text(match profile.eq{None=>"Работают общие настройки эквалайзера ASIS.",Some(e) if e.enabled=>"Работают полосы профиля SQ вместо общего эквалайзера.",_=>"Эквалайзер ASIS в профиле выключен."}).size(13).color(ui::c().muted))
            .push(row![control("Скопировать текущий EQ",command(Sq::Eq)),control("Вернуть общий EQ",command(Sq::Bypass))].spacing(8).wrap().vertical_spacing(6))
            .push(row![control("Сбросить профиль",Action::SqConfirm(Some((epoch,false)))),control("Сбросить всё SQ",Action::SqConfirm(Some((epoch,true))))].spacing(8).wrap().vertical_spacing(6));
        if let Some((_,all))=self.studio.sq_confirm.filter(|(e,_)|*e==epoch) {
            panel=panel.push(text(if all {"Удалить профили и черновики для всех выходов этого аккаунта на ПК?"}else{"Очистить только этот профиль на выбранном выходе?"}).size(14))
                .push(row![control("Сбросить",command(if all {Sq::ResetAll}else{Sq::Reset})),control("Отмена",Action::SqConfirm(None))].spacing(8));
        }
        panel=panel
            .push(text("Эталоны SQ").size(19).font(ui::font_medium()).color(ui::c().text))
            .push(text("Настройки сцены слышны и на эталонах. Для исходного звука выберите стерео и обнулите уровни и задержку. Начните с малой громкости.").size(13).color(ui::c().muted))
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
                    let value = count.map(crate::grouped).unwrap_or_else(|| "нет данных".into());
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
struct Scene(u16);
impl canvas::Program<Message> for Scene {
    type State=();
    fn draw(&self,_:&(),renderer:&iced::Renderer,_:&iced::Theme,bounds:iced::Rectangle,_:iced::mouse::Cursor)->Vec<canvas::Geometry>{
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
        if self.0>0 {
            let pos=(self.0-1) as f32/500.;
            let point=p((pos+0.5)*0.2,0.43+((pos-2.).abs()-1.).max(0.)*0.135);
            for j in 1..=5 { f.fill(&Path::circle(point,10.+j as f32*5.),hot.scale_alpha(0.09)); }
            f.stroke(&Path::circle(point,15.),Stroke::default().with_width(1.8).with_color(hot));
            f.fill(&Path::circle(point,8.),hot);
        }
        vec![f.into_geometry()]
    }
}

#[cfg(test)]
mod tests {
    use super::*;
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
