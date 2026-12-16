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
fn period()->u16{
    use windows_sys::Win32::System::SystemInformation::GetLocalTime;
    // SAFETY: GetLocalTime writes one initialized SYSTEMTIME.
    unsafe{let mut t=std::mem::zeroed();GetLocalTime(&mut t);t.wHour/4}
}
#[derive(Default)]
struct Model{owner:String,enabled:bool,events:VecDeque<Value>}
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
    let _=tx.try_send((m.owner.clone(),json!({"on":m.enabled,"events":m.events.iter().collect::<Vec<_>>()})));
}
pub fn bind(uid:Option<&str>){
    let mut slot=LEARNING.lock().unwrap();
    let Some(uid)=uid else{*slot=None;return};
    let owner=tag(uid);if slot.as_ref().is_some_and(|m|m.owner==owner){return}
    let path=path(&owner);
    let v:Value=fs::metadata(&path).ok().filter(|v|v.len()<1_000_000)
        .and_then(|_|fs::read(path).ok()).and_then(|b|serde_json::from_slice(&b).ok()).unwrap_or_default();
    *slot=Some(Model{owner,enabled:v["on"]==true,events:v["events"].as_array().into_iter()
        .flatten().filter(|e|e.is_object()).take(MAX).cloned().collect()})
}
pub fn enabled()->bool{LEARNING.lock().unwrap().as_ref().is_some_and(|m|m.enabled)}
pub fn toggle(reset:bool){
    if let Some(m)=LEARNING.lock().unwrap().as_mut(){
        if reset{m.events.clear()}else{m.enabled=!m.enabled}
        persist(m)
    }
}
fn artist(t:&Track)->Vec<String>{
    let mut a:Vec<_>=t.artist_list.iter().take(6).map(|(name,id)|tag(if id.is_empty(){name}else{id})).collect();
    if a.is_empty()&&!t.artists.is_empty(){a.push(tag(&t.artists))}
    a
}
fn features(t:&Track)->Value{
    let p=audio_profile::get(&t.id);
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
pub fn sort(batch:&mut [Track],liked:&HashSet<String>,previous:Option<&Track>,calibration:&[Track]){
    if batch.len()<2{return}
    let history={
        let guard=LEARNING.lock().unwrap();
        match guard.as_ref().filter(|m|m.enabled) {
            Some(m) => m.events.clone(),
            None if calibration.is_empty() => return,
            None => VecDeque::default(),
        }
    };
    let seeds = calibration.iter().map(features).collect::<Vec<_>>();
    let time=now();let daypart=period();
    let mut items:Vec<_>=batch.iter().enumerate().map(|(i,t)|{
        let near=t.similar_artists.iter().take(25).map(|a|tag(a)).collect::<Vec<_>>();
        let candidate = features(t);
        let mut n=score(&candidate,&near,&history,time,daypart)
            + affinity(&candidate,&near,&seeds) -i as f64*0.15;
        if liked.contains(&t.id){n+=0.35}
        (n,artist(t))
    }).collect();
    let mut last=previous.map(artist).unwrap_or_default();
    for i in 0..items.len(){
        let value=|j:usize| items[j].0-if items[j].1.iter().any(|id|last.contains(id)){1.8}else{0.};
        let best=(i..items.len().min(i+32)).max_by(|a,b|value(*a).total_cmp(&value(*b)).then(b.cmp(a))).unwrap_or(i);
        items.swap(i,best);batch.swap(i,best);last=items[i].1.clone()
    }
}
#[cfg(test)]
mod tests{
    use super::*;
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
