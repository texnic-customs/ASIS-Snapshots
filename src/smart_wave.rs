//! Optional reranking of the personal station only. This profile never leaves
//! this account's app data and records no raw song names, files or audio.
use crate::{api::{self,Track},audio_profile, taste};
use sha2::{Sha256,Digest};
use serde_json::{json,Value};
use std::collections::{HashSet,VecDeque};
use std::sync::{Mutex,OnceLock,mpsc::{sync_channel,SyncSender}};
use std::time::{SystemTime,UNIX_EPOCH};
use std::fs;

const MAX:usize=256;
fn tag(v:&str)->String{Sha256::digest(v.as_bytes())[..12].iter().map(|b|format!("{b:02x}")).collect()}
fn now()->u64{SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs()}
#[cfg(target_os="linux")]
fn period()->u16 { (crate::linux::local_time().tm_hour / 4) as u16 }
#[cfg(windows)]
fn period()->u16{
    use windows_sys::Win32::System::SystemInformation::GetLocalTime;
    // SAFETY: GetLocalTime writes one initialized SYSTEMTIME.
    unsafe{let mut t=std::mem::zeroed();GetLocalTime(&mut t);t.wHour/4}
}
#[derive(Default)]
struct Model {
    owner: String, enabled: bool, events: VecDeque<Value>,
    bluetooth: bool, profiles: Value, output: Option<(String, String)>,
}
#[derive(Clone, Debug)]
pub enum Route {
    Toggle,
    Company(String),
    Rename(String,String),
    Reset(String),
    Exclude(String,String),
}

#[derive(Default)]
pub struct View {
    pub bluetooth: bool, pub key:String, pub name:String, pub alias:String, pub company:bool,
    pub muted:bool,
}

impl Model {
    fn route(&self)->Option<&str>{
        self.output.as_ref().filter(|_|self.enabled && self.bluetooth).map(|p|p.0.as_str())
    }
    fn profile(&self)->&Value{
        self.route().map_or(&Value::Null,|key|&self.profiles[key])
    }
    fn history(&self)->VecDeque<Value>{
        self.events.iter().filter(|e|e["output"].as_str()==self.route()).cloned().collect()
    }
    fn apply(&mut self,change:Route){
        match change {
            Route::Toggle=>{self.bluetooth=!self.bluetooth;self.output=None;}
            Route::Company(k) if self.route()==Some(k.as_str())=>{
                self.profiles[&k]["company"]=json!(self.profiles[&k]["company"]!=true);
            }
            Route::Rename(k,name) if self.route()==Some(k.as_str())=>{
                self.profiles[&k]["alias"]=json!(name.chars().filter(|c|!c.is_control()).take(36).collect::<String>());
            }
            Route::Reset(k) if self.route()==Some(k.as_str())=>{
                self.events.retain(|e|e["output"]!=k);
                self.profiles[&k]=Value::Null;
            }
            Route::Exclude(k,id) if self.route()==Some(k.as_str())=>{
                let mut ids=self.profiles[&k]["muted"].as_array().cloned().unwrap_or_default();
                let hash=json!(tag(&id));
                if ids.contains(&hash) {ids.retain(|v|v!=&hash)}
                else {ids.insert(0,hash);ids.truncate(128);}
                self.profiles[&k]["muted"]=json!(ids);
            }
            _=>{}
        }
    }
}

// Follow the sink that actually passed the player's silent probe. No second
// polling thread that can switch learning while the old deck still plays.
static BT:Mutex<Option<(String,String)>>=Mutex::new(None);
static SWITCHING:std::sync::atomic::AtomicBool=std::sync::atomic::AtomicBool::new(false);
fn refresh(m:&mut Model) {
    m.output=BT.lock().unwrap().as_ref().filter(|_|m.enabled && m.bluetooth)
        .map(|(id,name)|(tag(&format!("{}:{id}",m.owner)),name.clone()));
}
pub fn output(route:Option<(&str,&str)>,switching:bool) {
    let mut learning=LEARNING.lock().unwrap();
    *BT.lock().unwrap()=route.map(|(id,name)|(id.into(),name.into()));
    SWITCHING.store(switching,std::sync::atomic::Ordering::Release);
    if let Some(m)=learning.as_mut(){refresh(m);}
}
pub fn output_name()->Option<String>{BT.lock().unwrap().as_ref().map(|(_,name)|name.clone())}
pub fn profile_label()->String {
    let lock=LEARNING.lock().unwrap();
    let Some(m)=lock.as_ref().filter(|m|m.enabled) else{return "Обучение выключено".into()};
    if m.route().is_none(){return "Общий профиль".into()}
    let p=m.profile();
    let alias=p["alias"].as_str().filter(|s|!s.trim().is_empty()).unwrap_or("Профиль устройства");
    if p["company"]==true {format!("{alias} · Для компании")}else{alias.to_owned()}
}

pub fn change(action:Route) {
    if let Some(m)=LEARNING.lock().unwrap().as_mut().filter(|m|m.enabled) {
        m.apply(action);
        persist(m);
        refresh(m);
    }
}

pub fn view(current:Option<&Track>)->View{
    let lock=LEARNING.lock().unwrap();
    let Some(m)=lock.as_ref().filter(|m|m.enabled) else{return View::default()};
    let Some(key)=m.route() else{return View{bluetooth:m.bluetooth,..View::default()}};
    let p=m.profile();
    View{bluetooth:true,key:key.to_string(),company:p["company"]==true,
        name:m.output.as_ref().map(|p|p.1.clone()).unwrap_or_default(),
        alias:p["alias"].as_str().unwrap_or_default().into(),
        muted:current.is_some_and(|t|excluded(p,t))}
}

fn excluded(profile:&Value,t:&Track)->bool{
    profile["muted"].as_array().is_some_and(|ids|ids.contains(&json!(tag(&t.id))))
}

pub fn filter(tracks:&mut Vec<Track>){
    let lock=LEARNING.lock().unwrap();
    if let Some(m)=lock.as_ref().filter(|m|m.route().is_some()){
        tracks.retain(|t|!excluded(m.profile(),t));
    }
}

pub fn reason(t:&Track)->Option<String>{
    let artists=json!(artist(t));
    let lock=LEARNING.lock().unwrap();
    let m=lock.as_ref().filter(|m|m.enabled)?;
    let hits=m.events.iter().filter(|e|e["output"].as_str()==m.route() && e["w"].as_f64().unwrap_or_default()>0.
        && overlap(&e["a"],&artists)).take(2).count();
    (hits>=2).then(||if m.route().is_some() {"Вы уже слушали этого исполнителя на этом выходе".into()}
        else {"Вы уже слушали этого исполнителя".into()})
}

fn energy_penalty(f:&Value,loudness:Option<(f32,f32)>)->f64{
    let excess=|key:&str,start:f64| f[key].as_f64().map_or(0.,|v|((v-start)/(1.-start)).clamp(0.,1.));
    let loud=loudness.map_or(0.,|(l,_)|((l as f64+12.)/7.).clamp(0.,1.));
    5.*excess("e",0.55)+2.*excess("bright",0.55)+3.*loud
}

static LEARNING:Mutex<Option<Model>>=Mutex::new(None);
fn path(owner:&str)->std::path::PathBuf{api::data_dir().join(format!("wave-experiment-{owner}.json"))}
fn persist(m:&Model){
    static TX:OnceLock<SyncSender<(String,Value)>>=OnceLock::new();
    let tx=TX.get_or_init(||{
        let (tx,rx)=sync_channel::<(String,Value)>(6);
        std::thread::spawn(move ||while let Ok((key,value))=rx.recv(){
            let dest=path(&key);let tmp=dest.with_extension("tmp");
            if fs::write(&tmp,value.to_string()).is_ok(){let _=fs::rename(tmp,dest);}
        });tx
    });
    let _=tx.try_send((m.owner.clone(),json!({"on":m.enabled,"profiles":m.profiles,"bluetooth":m.bluetooth,"events":m.events.iter().collect::<Vec<_>>()})));
}
pub fn bind(uid:Option<&str>){
    let mut slot=LEARNING.lock().unwrap();
    let Some(uid)=uid else{*slot=None;return};
    let owner=tag(uid);if slot.as_ref().is_some_and(|m|m.owner==owner){return}
    let path=path(&owner);
    let v:Value=fs::metadata(&path).ok().filter(|v|v.len()<1_000_000)
        .and_then(|_|fs::read(path).ok()).and_then(|b|serde_json::from_slice(&b).ok()).unwrap_or_default();
    *slot=Some(Model{owner,enabled:v["on"]==true,bluetooth:v["bluetooth"]==true,
        profiles:v["profiles"].as_object().cloned().map(Value::Object).unwrap_or_default(),output:None,events:v["events"].as_array().into_iter()
        .flatten().filter(|e|e.is_object()).take(MAX).cloned().collect()});
    if let Some(m)=slot.as_mut(){refresh(m);}
}
pub fn enabled()->bool{LEARNING.lock().unwrap().as_ref().is_some_and(|m|m.enabled)}
pub fn toggle(reset:bool){
    if let Some(m)=LEARNING.lock().unwrap().as_mut(){
        if reset{m.events.clear()}else{m.enabled=!m.enabled;refresh(m);}
        persist(m)
    }
}
fn artist(t:&Track)->Vec<String>{
    let mut a:Vec<_>=t.artist_list.iter().take(6).map(|(name,id)|tag(if id.is_empty(){name}else{id})).collect();
    if a.is_empty()&&!t.artists.is_empty(){a.push(tag(&t.artists))}
    a
}
fn features(t:&Track)->Value{
    features_with_profile(t,audio_profile::get(&t.id))
}
fn features_with_profile(t:&Track,p:Option<audio_profile::AudioProfile>)->Value{
    let bpm=t.wave_params.as_ref().map(|w|w.bpm).filter(|v|*v>0.0).or_else(||p.as_ref().map(|p|p.tempo));
    let energy=t.wave_params.as_ref().map(|w|w.energy).or_else(||p.as_ref().map(|p|p.energy));
    let genres:Vec<_>=t.genres.iter().take(4).map(|g|tag(taste::genre_family(g))).collect();
    json!({"id":tag(&t.id),"a":artist(t),"g":genres,"b":bpm,"e":energy,"y":t.year,
        "l":t.language,"bass":p.as_ref().map(|p|p.bass),"bright":p.as_ref().map(|p|p.brightness)})
}
fn impact(kind:&str,secs:f32,total:f32)->f32{
    let ratio=secs/total.max(1.0);
    match kind{
        "like"=>3.5,"unlike"=>-1.0,"dislike"=>-6.0,"undislike"=>0.5,
        "trackFinished" if ratio>=0.88=>1.35,
        "skip" if ratio>=0.88=>0.65,
        "skip" if secs<20.0&&ratio<0.30=>-2.5,
        "skip" if ratio<0.55=>-0.8,_=>0.0
    }
}
pub fn react(t:&Track,kind:&str,played:Option<f32>){
    let w=impact(kind,played.unwrap_or_default(),t.duration.as_secs_f32());
    if w==0.0||t.smart_preview||!enabled(){return}
    let mut e=features(t);e["w"]=json!(w);e["time"]=json!(now());e["period"]=json!(period());
    if let Some(m)=LEARNING.lock().unwrap().as_mut().filter(|m|m.enabled){
        if SWITCHING.load(std::sync::atomic::Ordering::Acquire){return}
        if let Some(key)=m.route(){e["output"]=json!(key);}
        m.events.push_front(e);m.events.truncate(MAX);persist(m)
    }
}
fn overlap(a:&Value,b:&Value)->bool{
    a.as_array().is_some_and(|a|b.as_array().is_some_and(|b|a.iter().any(|id|b.contains(id))))
}
fn score(f:&Value,near:&[String],events:&VecDeque<Value>,time:u64,period:u16)->f64{
    let mut total=0.;let mut direct=0.;
    for e in events.iter().take(MAX){
        let Some(w)=e["w"].as_f64()else{continue};
        let age=time.saturating_sub(e["time"].as_u64().unwrap_or_default());
        if age>120*86400{continue}
        let decay=0.5_f64.powf(age as f64/(14.*86400.)) * if e["period"]==period{1.35}else{1.0};
        if e["id"]==f["id"] && age<2*86400 {direct-=if w<0.{24.}else{3.}}
        let mut sim=if overlap(&e["a"],&f["a"]){1.0}
            else if e["a"].as_array().is_some_and(|a|near.iter().any(|id|a.iter().any(|n|n==id))){0.45}else{0.0};
        if overlap(&e["g"],&f["g"]){sim+=0.36}
        if e["l"].is_string()&&e["l"]==f["l"]{sim+=0.08}
        for (attr,range,weight) in [("b",22.,0.2),("e",0.22,0.18),("y",5.,0.1),("bass",0.20,0.1),("bright",0.2,0.08)]{
            if let (Some(a),Some(b))=(e[attr].as_f64(),f[attr].as_f64()){
                sim+=weight*(1.-(a-b).abs()/range).max(0.);
            }
        }
        total+=w*decay*sim;
    }
    direct+4.0*(total/6.0).tanh()
}
fn affinity(track:&Value,near:&[String],seeds:&[Value])->f64 {
    // Multiple tracks by one artist should not drown out the rest of the station.
    seeds.iter().map(|seed| {
        let by_artist = if overlap(&seed["a"],&track["a"]) { 2.4 }
            else if seed["a"].as_array().is_some_and(|artists|near.iter().any(|id|artists.iter().any(|a|a==id))) { 1.25 }
            else { 0.0 };
        by_artist + if overlap(&seed["g"],&track["g"]) { 0.8 } else { 0.0 }
    }).fold(0.,f64::max)
}
pub(crate) fn mood_affinities(t:&Track,profile:Option<audio_profile::AudioProfile>)->Option<[f32;4]> {
    use audio_profile::Mood::Active;
    let (p,confidence)=match profile {
        Some(p)=>(p,1.0),
        None=>{
            // Rotor often has energy and tempo before ASIS has analysed the track.
            // Keep the remaining dimensions neutral and give this estimate half weight.
            let (bpm,energy)=t.wave_params.map(|w|(w.bpm,w.energy)).or(t.wave_mood_hint)?;
            let tempo=bpm.is_finite() && bpm>0.0;
            if !tempo && !energy.is_finite(){return None;}
            (audio_profile::AudioProfile{
                energy:if energy.is_finite(){energy.clamp(0.0,1.0)}else{0.5},
                tempo:if tempo{bpm}else{125.0},
                pulse:0.5,brightness:0.5,bass:0.5,mood:Active,vocal:None,timbre:None,
            },0.5)
        }
    };
    // Estimate activity and affect separately. A dark track may still be fast.
    let tempo=((p.tempo-95.0)/60.0).clamp(0.0,1.0);
    let (drive, light) = if profile.is_some() {
        (0.45*p.energy + 0.20*p.pulse + 0.10*p.bass + 0.25*tempo,
         0.60*p.brightness + 0.20*p.pulse + 0.10*p.energy + 0.10*tempo)
    } else {
        let proxy=0.65*p.energy + 0.35*tempo;
        (proxy, 0.5+0.55*(proxy-0.5))
    };
    let scores=[drive,light,1.0-drive,1.0-light].map(|a|0.5+confidence*(a-0.5));
    scores.iter().all(|v|v.is_finite()).then_some(scores)
}
pub fn sort(batch:&mut [Track],liked:&HashSet<String>,previous:Option<&Track>,calibration:&[Track],
            mix:Option<crate::mood::Mix>,cycle:&mut crate::mood::Cycle){
    if batch.is_empty() || (batch.len()==1 && mix.is_none()){return}
    let (history,company,personalize)={
        let guard=LEARNING.lock().unwrap();
        match guard.as_ref().filter(|m|m.enabled) {
            Some(m) => (m.history(),m.profile()["company"]==true,true),
            None if calibration.is_empty() && mix.is_none() => return,
            None => (VecDeque::default(),false,!calibration.is_empty()),
        }
    };
    let seeds = calibration.iter().map(features).collect::<Vec<_>>();
    let time=now();let daypart=period();
    let mut items:Vec<_>=batch.iter().enumerate().map(|(i,t)|{
        let profile=audio_profile::get(&t.id);
        let moods=mix.and_then(|_|mood_affinities(t,profile));
        let mut n=-(i as f64)*0.15;
        if personalize {
            let near=t.similar_artists.iter().take(25).map(|a|tag(a)).collect::<Vec<_>>();
            let candidate=features_with_profile(t,profile);
            n+=score(&candidate,&near,&history,time,daypart)+affinity(&candidate,&near,&seeds);
            if company {n-=energy_penalty(&candidate,t.loudness);}
        }
        if liked.contains(&t.id){n+=0.35}
        (n,artist(t),moods)
    }).collect();
    if !personalize && items.iter().all(|item|item.2.is_none()){return;}
    let mut last=previous.map(artist).unwrap_or_default();
    for i in 0..items.len(){
        // A weighted mean alone would neutralise a centred point. Vary the target
        // over positions as well, carrying any remainder into the next page.
        let target=mix.map(|point|(point,cycle.peek(point)));
        let value=|j:usize| {
            let repeat=items[j].1.iter().any(|id|last.contains(id));
            let bias=target.zip(items[j].2).map_or(0.0,|((point,k),a)|point.bias(k,a));
            items[j].0+bias-if repeat{1.8}else{0.}
        };
        let best=(i..items.len().min(i+32)).max_by(|a,b|value(*a).total_cmp(&value(*b)).then(b.cmp(a))).unwrap_or(i);
        if let Some(point)=mix.filter(|_|items[best].2.is_some()){cycle.advance(point);}
        items.swap(i,best);batch.swap(i,best);last=items[i].1.clone()
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn fast_dark_and_slow_bright_have_independent_mood_axes() {
        for (drive,brightness) in [(1.0,0.0),(0.0,1.0)] {
            let p=audio_profile::AudioProfile{energy:drive,tempo:95.+60.*drive,pulse:drive,bass:drive,
                brightness,mood:audio_profile::Mood::Active,vocal:None,timbre:None};
            let [active,fun,calm,sad]=mood_affinities(&Track::default(),Some(p)).unwrap();
            assert_eq!(active>calm,drive>0.5);
            assert_eq!(fun>sad,brightness>0.5);
        }
    }
    #[test]
    fn mixed_moods_reorder_personal_batches_without_experiment() {
        let song=|label:&str,energy:f32|Track {
            id:format!("test_mood_{label}"),
            wave_params:Some(crate::api::WaveTrackParams { bpm:95.+60.*energy, energy,hue:None }),
            ..Default::default()
        };
        let slow=song("slow",0.);
        let fast=song("fast",1.);
        let mut cycle=crate::mood::Cycle::default();
        for first in [&fast,&fast,&slow,&slow] {
            let other=if first==&fast{&slow}else{&fast};
            let mut list=[other.clone(),first.clone()];
            // One known slot on page one, followed by two on page two.
            let mut peek=cycle;
            sort(&mut list,&HashSet::new(),None,&[],Some(crate::mood::Mix::CENTER),&mut peek);
            assert_eq!(list[0],*first);
            sort(&mut list[..1],&HashSet::new(),None,&[],Some(crate::mood::Mix::CENTER),&mut cycle);
        }
        assert_eq!(cycle,crate::mood::Cycle::default());
        let mut batch=[slow.clone(),slow,fast.clone(),fast.clone()];
        sort(&mut batch,&HashSet::new(),None,&[],Some(crate::mood::Mix::CENTER),&mut cycle);
        assert_eq!(batch[0],fast);
        assert_eq!(batch[1],fast);
        assert_ne!(batch[2],fast);
        assert_ne!(batch[3],fast);
    }
    #[test]
    fn mixed_moods_keep_unknown_tracks_in_order_and_preserve_likes() {
        let track=|id:&str|Track{id:format!("test_mood_{id}"),..Default::default()};
        let mut items=[track("unknown"),track("liked")];
        let liked=HashSet::from([items[1].id.clone()]);
        let mut cycle=crate::mood::Cycle::default();
        let mix=Some(crate::mood::Mix::CENTER);
        sort(&mut items,&liked,None,&[],mix,&mut cycle);
        assert_eq!(items[0],track("unknown"));
        assert_eq!(cycle,crate::mood::Cycle::default());
        for t in &mut items {t.wave_params=Some(crate::api::WaveTrackParams{bpm:125.,energy:0.5,hue:None});}
        sort(&mut items,&liked,None,&[],mix,&mut cycle);
        assert_eq!(items[0].id,"test_mood_liked");
    }
    #[test] fn manual_calibration_does_not_require_learning_or_repeat_bonus(){
        let anchor=json!({"a":["19"],"g":["metal"]});
        let other=json!({"a":["5"],"g":["jazz"]});
        let same_genre=json!({"a":["4"],"g":["metal"]});
        let refs=std::slice::from_ref(&anchor);
        assert_eq!(affinity(&other,&[],refs),0.);
        assert!(affinity(&other,&["19".into()],refs)>affinity(&same_genre,&[],refs));
        assert!(affinity(&anchor,&[],refs)>affinity(&other,&["19".into()],refs));
        assert_eq!(affinity(&anchor,&[],refs),affinity(&anchor,&[],&[anchor.clone(),anchor.clone()]));
    }
    #[test]fn independent_routes_and_account_fallback() {
        let t=Track{id:"123".into(),..Default::default()};
        let mut m=Model{enabled:true,events:VecDeque::from([json!({"output":"a"}),json!({"output":"b"}),json!({"w":1})]),..Default::default()};
        assert!(m.route().is_none());
        m.apply(Route::Toggle);
        m.output=Some(("a".into(),"Headset".into()));
        m.apply(Route::Company("a".into()));
        m.apply(Route::Rename("a".into(),"Дом".into()));
        m.apply(Route::Exclude("a".into(),t.id.clone()));
        assert!(excluded(m.profile(),&t));
        assert_eq!(m.history()[0]["output"],"a");
        m.output=Some(("b".into(),"Car".into()));
        assert!(!excluded(m.profile(),&t));
        assert_ne!(m.profile()["company"],true);
        assert_eq!(m.history()[0]["output"],"b");
        m.output=Some(("a".into(),"Headset".into()));
        assert_eq!(m.profile()["alias"],"Дом");
        assert_eq!(m.profile()["company"],true);
        m.apply(Route::Reset("a".into()));
        assert!(!excluded(m.profile(),&t));
        assert!(m.history().is_empty());
        m.apply(Route::Toggle);
        assert_eq!(m.history()[0]["w"],1);
        assert_eq!(energy_penalty(&Value::Null,None),0.);
        assert!(energy_penalty(&json!({"e":0.95}),Some((-6.,0.)))>6.);
    }
    #[test]fn listening_signals(){
        assert!(impact("skip",2.,150.)<0.);assert!(impact("trackFinished",149.,150.)>0.);
        assert_eq!(impact("trackStarted",0.,160.),0.);assert_eq!(impact("trackFinished",10.,150.),0.);
    }
    #[test]fn positive_context_and_skip_cooldown(){
        let mut e=json!({"id":"a","a":["1"],"g":["rap"],"period":2,"time":100,"w":1.35});
        let f=json!({"id":"b","a":["2"],"g":["rap"]});
        let h=VecDeque::from([e.clone()]);
        assert!(score(&f,&["1".into()],&h,200,2)>score(&f,&[],&h,200,2));
        assert!(score(&f,&[],&h,200,2)>score(&f,&[],&h,200,4));
        e["w"]=json!(-2.5);assert!(score(&e,&[],&VecDeque::from([e.clone()]),200,2)< -20.);
        assert_eq!(score(&f,&[],&h,121*86400,2),0.);
    }
}
