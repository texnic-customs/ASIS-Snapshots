//! Signed table of alternate public catalogue IDs. No media URLs or user data.
use std::{collections::HashMap,fs,sync::{LazyLock,RwLock,atomic::{AtomicU64,Ordering}},time::{Duration,SystemTime,UNIX_EPOCH}};
use ring::signature::{UnparsedPublicKey,RSA_PKCS1_2048_8192_SHA256};
use base64::{Engine,engine::general_purpose::STANDARD};
use serde_json::Value;

const KEY:&str="MIIBigKCAYEAyQp9tlTvIhQfZua+EG6hn2+BQGEolTvU15rGXY3Wgd8vD6Fc/Exons5K0Jkf+EY451T4dywxow52QbfoFXJ4g/nvSk7Vv0+pwTS2ymNfjKi138gYK4h0mWn4DCUSq/Q9uNv6D66QQqui0jhEB9iDSA322sOmfJnu74b69wyHnn/TACGeM2g7xmEjnU0Pg3lyP34oDZaz9IM9yVU+H5Xs6WzguavJTwvPU8DFxCcfIFv4EdsZ1oy+2oSXZxkMQgVYoM0bHLK01iTxhVuN9aovTkczzuT74g1uU2kub7+Od8IULvsbmLDGHcshsfDWogN2ng5kXXBOsTOwqne191k6XFiOXzVkf7U//FTcj5FuSFRAo7e+hOqavRwRSi388XuZ1Um1Hn/HSUkAABuLBYhnRNPaQA6zwmoAlgrLnMF9YNG7RS71fDyP7EH5fwDkbIUcWDuKa/ULu70K4VuJMrjN+CftQIPHyITJ0WlxMUg8YeF5svKRBAjdxpaMXynwZ7iFAgMBAAE=";
const URL:&str="https://texnic-customs.github.io/asis/editions.json";
const MAX:u64=256*1024;
type Table=HashMap<String,String>;
static EDITIONS:LazyLock<RwLock<(u64,Table)>>=LazyLock::new(Default::default);
static ATTEMPT:AtomicU64=AtomicU64::new(0);

fn valid(id:&str)->bool{
    !id.is_empty() && id.len()<=10 && !id.starts_with('0') && id.bytes().all(|b|b.is_ascii_digit())
        && crate::sharing::public_track_id(id)
}

fn verify(bytes:&[u8],now:u64)->Option<(u64,Table)>{
    if bytes.len() as u64>MAX{return None;}
    let signed:Value=serde_json::from_slice(bytes).ok()?;
    let payload=STANDARD.decode(signed["payload"].as_str()?).ok()?;
    let signature=STANDARD.decode(signed["signature"].as_str()?).ok()?;
    UnparsedPublicKey::new(&RSA_PKCS1_2048_8192_SHA256,STANDARD.decode(KEY).ok()?).verify(&payload,&signature).ok()?;
    let body:Value=serde_json::from_slice(&payload).ok()?;
    let issued=body["issued"].as_u64()?;
    if issued==0||issued>now.saturating_add(3600){return None;}
    let mut tracks=Table::new();
    for (id,other) in body["tracks"].as_object()? {
        let other=other.as_str()?;
        if !valid(id)||!valid(other)||id==other{return None;}
        tracks.insert(id.clone(),other.into());
    }
    Some((issued,tracks))
}

pub fn alternate(id:&str)->Option<String>{
    EDITIONS.read().ok()?.1.get(id).cloned()
}

pub fn refresh(){
    let now=SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs();
    if ATTEMPT.fetch_update(Ordering::AcqRel,Ordering::Acquire,|last|
        (now.saturating_sub(last)>=900).then_some(now)).is_err(){return;}
    std::thread::spawn(move || {
        let dest=crate::api::data_dir().join("editions.json");
        let apply=|bytes:&[u8]|->bool{
            let Some(new)=verify(bytes,now) else{return false};
            let mut slot=EDITIONS.write().unwrap();
            if new.0<slot.0{return false;}
            *slot=new;
            true
        };
        if fs::metadata(&dest).is_ok_and(|m|m.len()<=MAX) {
            if let Ok(bytes)=fs::read(&dest){apply(&bytes);}
        }
        let agent:ureq::Agent=ureq::Agent::config_builder().https_only(true).max_redirects(0)
            .timeout_global(Some(Duration::from_secs(3))).build().into();
        let Ok(mut response)=agent.get(URL).call() else{return};
        if !response.status().is_success(){return;}
        let Ok(bytes)=response.body_mut().with_config().limit(MAX).read_to_vec() else{return};
        if apply(&bytes) {
            let tmp=dest.with_extension("tmp");
            if fs::write(&tmp,bytes).is_ok(){let _=fs::rename(tmp,dest);}
        }
    });
}

#[test]
fn signed_empty_catalogue_rejects_tampering_and_future_issue(){
    let envelope=br#"{"signature":"kTyct5g6p6fqQFF14un9FaPHLiZ6goweRnLwDBC5eVpJy9UWBBPJty5T6NcigalUBg5Hn4DGodld/WwpnOjp9NUpi2fajM4eBDhsIaH08OCozjICROzb9lY4BJpIZI2ShYOlpGWA4CGz9QMhLJM+rUQkhTZ/NonD3B5T3RdRmdeO3Jbihnnh2kDqMqMArOHjGRl49zZslgrWnEYZbDQoGMBfIyrvTj87m05nu50XiZE2AH5jLbslKXsJxXW/sYKP1xHMqZPyE0ZFbejfAaoOvO97N2+mM46PioU1m6hbPkDYxxGQ9TbBHf4velYCZp0FfKMdot6TzbOZp3dAET90VLnHyHk+0b1EJxRkzBMyyUxg1fvImIe1D+TkyvvwdFQySy3T/DQ7tCwZuEcLBdcXjNYwpg2UuTrxJ3jufZ9Ev5Gbao0SoGG1v72Cjd74ohT2WN/mWmLzvc+g2kRJgtxOKfCsnEzKEGyLFC4n1MsoZicFUrGLTxX1X07HXx8jOpIe","payload":"eyJpc3N1ZWQiOjE3OTc0NjcxOTgsInRyYWNrcyI6e319"}"#;
    let (issued,table)=verify(envelope,u64::MAX).unwrap();
    assert!(table.is_empty());
    assert!(verify(envelope,issued-3601).is_none());
    let mut broken:Value=serde_json::from_slice(envelope).unwrap();
    broken["payload"]=Value::String(STANDARD.encode(b"{}"));
    assert!(verify(&serde_json::to_vec(&broken).unwrap(),issued).is_none());
    assert!(valid("123") && !valid("0002") && !valid("local:123") && !valid("https://"));
}
