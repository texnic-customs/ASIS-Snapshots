//! Public catalogue. The server signs UTF-8 bytes with P-256. Never trust a URL in JSON.
use std::{collections::HashMap, sync::{LazyLock,RwLock}, time::Duration};
use ring::signature::{UnparsedPublicKey,ECDSA_P256_SHA256_FIXED};
use crate::audio_pin::Pin;
use serde_json::Value;
pub const BASE:&str="https://github.com/texnic-customs/ASIS-Library/releases/download/audio-1/";
const FEED:&str="https://asis-music.pages.dev/api/library";
const RAW:&str="https://raw.githubusercontent.com/texnic-customs/ASIS-Library/main/index.json";
#[derive(Clone)]
pub struct Item {pub album:String,pub ms:u64,pub url:String,pub pin:Pin}
#[derive(Default)]
struct Library {version:u64,tracks:HashMap<String,Item>}
fn parse(raw:&str)->Option<Library>{
    if raw.len()>2_000_000{return None}
    let envelope:Value=serde_json::from_str(raw).ok()?;
    let body=envelope["body"].as_str()?;
    let sig=envelope["sig"].as_str()?;
    if sig.len()!=128 || !sig.is_ascii(){return None}
    let mut bytes=[0u8;64];
    for (i,b) in bytes.iter_mut().enumerate(){*b=u8::from_str_radix(&sig[2*i..2*i+2],16).ok()?}
    UnparsedPublicKey::new(&ECDSA_P256_SHA256_FIXED,&include_bytes!("../assets/library210.pub")[26..])
        .verify(body.as_bytes(),&bytes).ok()?;
    let data:Value=serde_json::from_str(body).ok()?;
    let mut lib=Library{version:data["version"].as_u64()?,..Default::default()};
    for row in data["tracks"].as_array()?{
        let id=row["id"].as_str()?;let album=row["album"].as_str()?;
        let hash=row["hash"].as_str()?;let ext=row["ext"].as_str()?;
        let bytes=row["bytes"].as_u64()?;let ms=row["ms"].as_u64()?;
        if ![id,album].iter().all(|s|s.parse::<u64>().is_ok_and(|n|n>0 && n.to_string()==*s)) ||
            hash.len()!=64 || !hash.bytes().all(|b|b.is_ascii_hexdigit()) || !matches!(ext,"mp3"|"flac") ||
            !(1024..=64*1024*1024).contains(&bytes) || !(1000..43200000).contains(&ms){return None}
        let entry=Item{album:album.into(),ms,url:format!("{BASE}{id}-{hash}.{ext}"),pin:Pin{id:id.into(),hash:hash.into(),bytes}};
        if lib.tracks.insert(id.into(),entry).is_some(){return None}
    }
    Some(lib)
}
static LIB:LazyLock<RwLock<Library>>=LazyLock::new(||RwLock::new(parse(include_str!("../assets/asis-library.json")).unwrap_or_default()));
pub fn item(id:&str)->Option<Item>{LIB.read().ok()?.tracks.get(id).cloned()}
pub fn pin(url:&str)->Option<Pin>{
    let id=url.strip_prefix(BASE)?.split_once('-')?.0;
    item(id).filter(|i|i.url==url).map(|i|i.pin)
}
fn accept(raw:&str)->bool{
    let Some(next)=parse(raw) else{return false};
    let mut lock=LIB.write().unwrap();
    if next.version<=lock.version{return false}
    *lock=next; crate::uncensor::library_changed(); true
}
pub fn start(){
    let path=crate::api::data_dir().join("library-v1.json");
    if let Ok(data)=std::fs::read_to_string(&path){accept(&data);}
    std::thread::spawn(move||{
        let client:ureq::Agent=ureq::Agent::config_builder().https_only(true).max_redirects(0)
            .timeout_global(Some(Duration::from_secs(8))).build().into();
        loop {
            for uri in [FEED,RAW]{
                let Ok(mut res)=client.get(uri).call() else {continue};
                let Ok(raw)=res.body_mut().with_config().limit(2_000_000).read_to_string() else {continue};
                if parse(&raw).is_none(){continue}
                if accept(&raw){
                    let tmp=path.with_extension("download");
                    if std::fs::write(&tmp,raw).is_ok(){let _=std::fs::rename(tmp,&path);}
                }
                break
            }
            std::thread::sleep(Duration::from_secs(60));
        }
    });
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn authentic_only(){
        let raw=include_str!("../assets/asis-library.json");
        let lib=parse(raw).unwrap();let e=&lib.tracks["143970958"];
        assert_eq!(e.album,"38638490");assert_eq!(e.ms,117000);
        assert!(pin(&e.url).is_some());assert!(pin(&(e.url.clone()+"?x")).is_none());
        assert!(parse(&raw.replace("117000","117001")).is_none());
        assert!(!accept(raw));
    }
}
