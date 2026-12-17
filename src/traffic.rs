//! Desktop network budget applies to streaming and preloading only. Values
//! are in decimal kbit/s. A missing bitrate never counts as zero.
use crate::{api::{self, FileInfo}, ui, App, Message, Task};
use iced::{Element, Length, Alignment};
use iced::widget::{column, row, text_input, text, button};
use serde_json::{json,Value};
use std::fs;

const DEFAULT:u64 = 150;
const MAX:u64 = 100_000;
pub fn average(bytes:u64, duration_ms:u64) -> Option<u64> {
    (bytes > 0 && duration_ms > 0).then(||bytes.checked_mul(8).map(|bits|bits.div_ceil(duration_ms))).flatten()
}
fn positive(v:&Value) -> Option<u64> {
    v.as_u64().or_else(||v.as_str()?.parse().ok()).filter(|v|*v>0)
}
pub fn metadata(v:&Value,duration_ms:u64) -> Option<u64> {
    let stated = positive(&v["bitrateInKbps"]).or_else(||positive(&v["bitrate"]).map(|rate|
        if rate >= 8000 {rate.div_ceil(1000)} else {rate}));
    let duration = positive(&v["durationMs"]).unwrap_or(duration_ms);
    let measured = ["size","fileSize","sizeInBytes"].iter().find_map(|k|
        positive(&v[*k]).and_then(|bytes|average(bytes,duration)));
    // A provider can give both nominal and average rates for the same file.
    stated.into_iter().chain(measured).max()
}
fn best(files: impl IntoIterator<Item=FileInfo>, cap:u64) -> Option<FileInfo> {
    files.into_iter().filter(|info| (1..=cap).contains(&info.bitrate))
        .max_by_key(|info| (info.bitrate, crate::hires::flac(&info.codec)))
}
pub fn select(id:&str, duration_ms:u64, token:&str, cap:u64, preview:bool) -> Result<Option<FileInfo>,String> {
    let mut error=None;
    let mut options = vec![];
    let tiers:&[&str] = if preview { &[crate::SMART_PREVIEW] } else { &["nq","lq","hq","lossless"] };
    for &tier in tiers {
        match api::tier_info(id,tier,token,false,duration_ms) {
            Ok(info) => {
                if info.bitrate == cap { return Ok(Some(info)); }
                options.push(info);
            }
            Err(e) if api::network_error(&e) && options.is_empty() => return Err(e),
            Err(e) => { error = Some(e); }
        }
    }
    if options.is_empty() { return Err(error.unwrap_or_else(||"Нет данных о качестве записи".into())); }
    Ok(best(options,cap))
}

#[derive(Clone, Debug)]
pub enum Action { Enabled(bool), Input(String), Apply }
pub struct Settings {
    enabled:bool,
    max:u64,
    draft:String,
    notice:&'static str,
}
impl Settings {
    fn parse(value:&Value) -> Self {
        let max=value["maxKbps"].as_u64().filter(|v|(1..=MAX).contains(v)).unwrap_or(DEFAULT);
        Self {enabled:value["enabled"]==true,max,draft:max.to_string(),notice:""}
    }
    fn bound(value:&Value, stamp:Option<&str>) -> Self {
        let mut settings=Self::parse(value);
        settings.enabled &= stamp.is_some_and(|s| !s.is_empty() && value["studioGrant"].as_str()==Some(s));
        settings
    }
    pub fn load() -> Self { Self::load_for(None) }
    pub fn load_for(stamp:Option<&str>) -> Self {
        let data=fs::read(api::data_dir().join("stream-budget.json")).ok().and_then(|s|serde_json::from_slice(&s).ok()).unwrap_or_default();
        Self::bound(&data,stamp)
    }
    pub fn lock(&mut self) {
        self.enabled=false;
        self.draft=self.max.to_string();
        self.notice="";
    }
    pub fn cap(&self) -> Option<u64> { self.enabled.then_some(self.max) }
    pub fn label(&self,track:&str) -> String {
        match self.cap() {
            None=>track.to_owned(),
            Some(rate)=>format!("{track} · лимит сети {rate} кбит/с"),
        }
    }
    fn value(&self) -> Value { json!({"enabled":self.enabled,"maxKbps":self.max}) }
    fn change(&mut self,action:Action) -> bool {
        self.notice="";
        match action {
            Action::Input(input) => {
                if input.len() <= 6 && input.bytes().all(|c|c.is_ascii_digit()) { self.draft=input; }
                return false;
            }
            Action::Enabled(false) => { self.enabled=false; self.draft=self.max.to_string(); }
            Action::Enabled(true)|Action::Apply => {
                let Some(max)=self.draft.parse::<u64>().ok().filter(|v|(1..=MAX).contains(v)) else {
                    self.notice="Введите число от 1 до 100 000 кбит/с";
                    return false;
                };
                if matches!(action,Action::Enabled(true)) { self.enabled=true; }
                self.max=max;
                self.draft=max.to_string();
            }
        }
        true
    }
    pub fn view(&self) -> Element<'_,Message> {
        let enabled=self.enabled;
        let toggle=button(row![text("Экономия трафика").font(ui::font_medium()).width(Length::Fill),
            crate::view_switch(Some(enabled))].align_y(Alignment::Center))
            .style(ui::row).width(Length::Fill).on_press(Message::Traffic(Action::Enabled(!enabled)));
        let input=text_input("150",&self.draft).width(102).padding(10).style(ui::input)
            .on_input(|s|Message::Traffic(Action::Input(s))).on_submit(Message::Traffic(Action::Apply));
        let apply=button(text("Применить")).style(ui::secondary).padding([9,14]).on_press(Message::Traffic(Action::Apply));
        let mut body=column![toggle,row![text("Максимальный битрейт, кбит/с").size(14),
            input,apply].spacing(10).align_y(Alignment::Center).wrap().vertical_spacing(6),
            text("При прослушивании из сети лимит важнее «Только FLAC» и Pure Audio. У VBR учитываем среднее значение. На скачивание и сохранённые файлы лимит не влияет.").size(13).color(ui::c().muted)].spacing(8);
        if !self.notice.is_empty() {body=body.push(text(self.notice).size(13).color(ui::c().accent));}
        body.into()
    }
}
impl App {
    pub fn traffic_change(&mut self,action:Action) -> Task<Message> {
        let Some(stamp)=self.studio.admin_stamp() else {return Task::none();};
        let before=self.traffic.cap();
        if !self.traffic.change(action) {return Task::none();}
        let dir=api::data_dir();
        let path=dir.join("stream-budget.json");
        let draft=path.with_extension("tmp");
        let mut value=self.traffic.value();
        value["studioGrant"]=Value::from(stamp);
        if fs::create_dir_all(dir).and_then(|_|fs::write(&draft,value.to_string()))
            .and_then(|_|fs::rename(draft,path)).is_err() {self.traffic.notice="Не удалось сохранить лимит на диске";}
        else {self.traffic.notice="Сохранено";}
        if before!=self.traffic.cap() {
            self.invalidate_source();
            return self.restart_audio();
        }
        Task::none()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn file(rate:u64)->FileInfo {FileInfo{url:String::new(),key:None,codec:"mp3".into(),original:true,quality:String::new(),bitrate:rate}}
    #[test] fn only_highest_known_rate_under_limit_can_start() {
        let choices=|| [320,0,96,1000,128].map(file);
        assert_eq!(best(choices(),150).unwrap().bitrate,128);
        assert_eq!(best(choices(),320).unwrap().bitrate,320);
        assert!(best(choices(),95).is_none());
        assert!(best([file(0)],1000).is_none());
    }
    #[test] fn precise_units_and_unknown_values_fail_closed() {
        assert_eq!(metadata(&json!({"bitrateInKbps":"128"}),0),Some(128));
        assert_eq!(metadata(&json!({"bitrate":128000}),0),Some(128));
        assert_eq!(metadata(&json!({"fileSize":187501,"bitrate":128}),10000),Some(151));
        assert_eq!(metadata(&json!({"size":187500,"durationMs":10000}),0),Some(150));
        assert_eq!(metadata(&json!({"fileSize":22999}),0),None);
        assert_eq!(average(u64::MAX,1),None);
        assert_eq!(average(6556487,162743),Some(323));
    }
    #[test] fn admin_budget_is_disabled_on_legacy_records_rekey_and_lock() {
        let mut old=json!({"enabled":true,"maxKbps":144});
        assert_eq!(Settings::bound(&old,None).cap(),None);
        assert_eq!(Settings::bound(&old,Some("new")).cap(),None);
        old["studioGrant"]=Value::from("new");
        assert_eq!(Settings::bound(&old,None).cap(),None);
        assert_eq!(Settings::bound(&old,Some("another")).cap(),None);
        let mut owned=Settings::bound(&old,Some("new"));
        assert_eq!(owned.cap(),Some(144));
        owned.lock();
        assert_eq!(owned.cap(),None);
        assert_eq!(owned.max,144);
    }
    #[test] fn preference_survives_disable_and_invalid_values() {
        let mut s=Settings::parse(&Value::Null);
        assert_eq!(s.cap(),None);
        s.change(Action::Input("147".into()));
        assert!(s.change(Action::Enabled(true)));
        s.change(Action::Input("0".into()));
        assert!(!s.change(Action::Apply));
        assert_eq!(s.cap(),Some(147));
        s.change(Action::Enabled(false));
        let mut again=Settings::parse(&s.value());
        assert_eq!(again.cap(),None);
        again.change(Action::Enabled(true));
        assert_eq!(again.cap(),Some(147));
    }
}
