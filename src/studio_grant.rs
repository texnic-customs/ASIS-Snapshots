//! Local grant protected by user-scoped DPAPI. The account ID and both
//! verifier revisions are authenticated entropy, separate from the OAuth file.
use crate::{api,studio::Role};
use ring::{digest, pbkdf2};
use std::{fs, io::{self, Read}, num::NonZeroU32, path::PathBuf, time::Duration};
use ureq::http::{header, HeaderValue};
use zeroize::Zeroizing;

const ADMIN: Option<&str> = option_env!("ASIS_ADMIN_VERIFIER");
const HQ: Option<&str> = option_env!("ASIS_HQ_VERIFIER");
const URL: &str = "https://asis-music.pages.dev/api/session";
const ORIGIN: &str = "https://asis-music.pages.dev";
const MAX: u64 = 8192;

fn file() -> PathBuf { api::data_dir().join("studio-v1.dpapi") }

fn entropy(uid:&str,admin:Option<&str>,hq:Option<&str>) -> Option<digest::Digest> {
    if uid.is_empty() || uid.len()>128 || uid.as_bytes().contains(&0) {return None;}
    Some(digest::digest(&digest::SHA256,
        format!("ASIS/Windows/Studio/v1\0{uid}\0{}\0{}",admin?,hq?).as_bytes()))
}

pub fn role(code:&str) -> Option<Role> {
    if !code.bytes().all(|b|b.is_ascii_digit()) {return None;}
    match code.len() {
        12 if crate::studio::valid(code,ADMIN) => Some(Role::Admin),
        6 if crate::studio::valid(code,HQ) => Some(Role::Hq),
        _=>None,
    }
}

fn proof(code:&str) -> Zeroizing<[u8;32]> {
    let mut bytes=Zeroizing::new([0;32]);
    pbkdf2::derive(pbkdf2::PBKDF2_HMAC_SHA256,NonZeroU32::new(210_000).unwrap(),
        b"asis/moderation/admin/v1",code.as_bytes(),&mut bytes[..]);
    bytes
}

// The async worker returns only ciphertext. The UI checks the account and
// pending operation again before persisting any result.
#[derive(Clone)]
pub struct Grant {
    pub role: Role,
    pub uid: String,
    pub stamp: String,
    blob: Vec<u8>,
}
fn hex(bytes:&[u8]) -> String {
    use std::fmt::Write;
    let mut out=String::with_capacity(bytes.len()*2);
    for b in bytes { let _=write!(out,"{b:02x}"); }
    out
}
fn stamp(blob:&[u8]) -> String {hex(digest::digest(&digest::SHA256,blob).as_ref())}
fn seal(code:&str,role:Role,salt:&[u8]) -> Option<Vec<u8>> {
    let mut data=Zeroizing::new(Vec::with_capacity(33));
    match role {
        Role::Admin=>{data.push(b'A'); data.extend_from_slice(&proof(code)[..]);}
        Role::Hq=>data.push(b'H'),
    }
    api::protected_bytes(&data,true,salt).ok()
}
fn decode(blob:&[u8],salt:&[u8]) -> Option<(Role,Zeroizing<Vec<u8>>)> {
    let data=Zeroizing::new(api::protected_bytes(blob,false,salt).ok()?);
    let role=match data.as_slice() {
        [b'A', ..] if data.len()==33=>Role::Admin,
        [b'H']=>Role::Hq,
        _=>return None,
    };
    Some((role,data))
}
pub fn unlock(uid:String,code:Zeroizing<String>) -> Option<Grant> {
    let role=role(&code)?;
    let blob=seal(&code,role,entropy(&uid,ADMIN,HQ)?.as_ref())?;
    Some(Grant{role,uid,stamp:stamp(&blob),blob})
}
impl Grant {
    pub fn save(&self) -> io::Result<()> {
        fs::create_dir_all(api::data_dir())?;
        // A partial write is invalid and grants no access.
        fs::write(file(),&self.blob)
    }
}
pub fn revoke() -> io::Result<()> {
    match fs::OpenOptions::new().write(true).truncate(true).open(file()) {
        Err(err) if err.kind()!=io::ErrorKind::NotFound=>Err(err),
        _=>Ok(()),
    }
}
fn read() -> Option<Vec<u8>> {
    let mut data=Vec::new();
    fs::File::open(file()).ok()?.take(MAX+1).read_to_end(&mut data).ok()?;
    (!data.is_empty() && data.len() as u64 <= MAX).then_some(data)
}
pub fn restore(uid:&str) -> Option<Grant> {
    let blob=read()?;
    let (role,_)=decode(&blob,entropy(uid,ADMIN,HQ)?.as_ref())?;
    Some(Grant{role,uid:uid.to_string(),stamp:stamp(&blob),blob})
}
fn read_admin(uid:&str,expected:&str) -> Option<Zeroizing<Vec<u8>>> {
    let blob=read()?;
    if stamp(&blob)!=expected {return None;}
    let (role,data)=decode(&blob,entropy(uid,ADMIN,HQ)?.as_ref())?;
    (role==Role::Admin).then_some(data)
}
fn client() -> ureq::Agent {
    ureq::Agent::config_builder()
        .https_only(true).max_redirects(0).max_redirects_will_error(false)
        .http_status_as_error(false)
        .timeout_global(Some(Duration::from_secs(12)))
        .timeout_connect(Some(Duration::from_secs(5)))
        .build().into()
}

// Never route the fragment through Message::OpenUrl (derived Debug) or logs.
#[derive(Clone)]
pub struct Ticket(Zeroizing<String>);
fn parse_ticket(body:&[u8]) -> Option<Ticket> {
    let mut json:serde_json::Value=serde_json::from_slice(body).ok()?;
    let serde_json::Value::String(raw)=json.get_mut("ticket")?.take() else {return None};
    let text=Zeroizing::new(raw);
    (text.len()==64 && text.bytes().all(|c|c.is_ascii_digit()||matches!(c,b'a'..=b'f')))
        .then_some(Ticket(text))
}
impl Ticket {
    pub fn open(self,uid:&str,expected:&str,track:Option<&crate::api::Track>) -> bool {
        if read_admin(uid,expected).is_none() {return false;}
        let mut url=Zeroizing::new(format!("{ORIGIN}/community/#start={}",self.0.as_str()));
        if let Some(t)=track.filter(|t|t.id.parse::<u64>().is_ok()){
            let title=format!("{} · {}",t.artists,t.title).bytes().map(|b|format!("%{b:02X}")).collect::<String>();
            let album=t.album.as_deref().filter(|a|a.parse::<u64>().is_ok()).unwrap_or_default();
            url.push_str(&format!("&id={}&album={album}&duration={}&title={title}",t.id,t.duration.as_millis()));
        }
        crate::open_in_browser(&url).is_ok()
    }
}
fn auth_header(secret:&[u8]) -> Option<HeaderValue> {
    if secret.len()!=32 {return None;}
    let code=Zeroizing::new(hex(secret));
    let value=Zeroizing::new(format!("Bearer {}",code.as_str()));
    let mut auth=HeaderValue::from_str(&value).ok()?;
    auth.set_sensitive(true);
    Some(auth)
}
pub fn request(uid:&str,expected:&str) -> Option<Ticket> {
    let auth=auth_header(&read_admin(uid,expected)?[1..])?;
    let mut response=client().post(URL)
        .header(header::AUTHORIZATION,auth)
        .header(header::ORIGIN,ORIGIN)
        .header(header::CONTENT_TYPE,"application/json")
        .header(header::ACCEPT,"application/json")
        .header(header::ACCEPT_ENCODING,"identity")
        .send("{}").ok()?;
    if response.status().as_u16()!=200 {return None;}
    let body=Zeroizing::new(response.body_mut().with_config().limit(2048).read_to_vec().ok()?);
    parse_ticket(&body)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn ascii_proof_matches_independent_sha256_vector() {
        let data=proof(&"0".repeat(12));
        assert_eq!(hex(&data[..]),"fff3e2d4661d6698024143175987f5b4bb2603bc2478215b37ec8b4745eba726");
        let auth=auth_header(&data[..]).unwrap();
        assert!(auth.is_sensitive());
        assert_eq!(auth.as_bytes().len(),71);
        assert!(auth.as_bytes().starts_with(b"Bearer "));
        assert!(!format!("{auth:?}").contains("fff3e2d4"));
        assert!(auth_header(&data[..31]).is_none());
        assert!(role("１２３４５６").is_none());
    }
    #[test]
    fn dpapi_rejects_mismatched_account_tampering_and_rotation_of_either_verifier() {
        let salt=entropy("alice",Some("a"),Some("h")).unwrap();
        assert!(entropy("",Some("a"),Some("h")).is_none());
        assert!(entropy("alice",None,Some("h")).is_none());
        for role in [Role::Admin,Role::Hq] {
            let code=if role==Role::Admin {"0".repeat(12)} else {"2".repeat(6)};
            let mut blob=seal(&code,role,salt.as_ref()).unwrap();
            assert!(!blob.windows(code.len()).any(|x|x==code.as_bytes()));
            let (decoded,data)=decode(&blob,salt.as_ref()).unwrap();
            assert_eq!(decoded,role);
            if role==Role::Admin {
                assert_eq!(&data[1..],&proof(&code)[..]);
                assert!(!blob.windows(32).any(|x|x==&data[1..]));
            } else {
                assert_eq!(&data[..],b"H");
                assert!(auth_header(&data[1..]).is_none());
            }
            for (uid,a,h) in [("bob","a","h"),("alice","a2","h"),("alice","a","h2")] {
                let other=entropy(uid,Some(a),Some(h)).unwrap();
                assert!(decode(&blob,other.as_ref()).is_none());
            }
            assert!(decode(&blob,b"ASIS/Windows/YandexMusic/OAuth/v1").is_none());
            let prior=stamp(&blob);
            blob[3]^=1;
            assert_ne!(stamp(&blob),prior);
            assert!(decode(&blob,salt.as_ref()).is_none());
        }
    }
    #[test]
    fn redirects_disabled_ticket_strictly_validated_and_debug_redacted() {
        let agent=client();
        assert_eq!(agent.config().max_redirects(),0);
        let sample="a1".repeat(32);
        let parse=|s:&str|parse_ticket(serde_json::json!({"ticket":s}).to_string().as_bytes());
        for malformed in [sample.to_uppercase(),sample[1..].into(),format!("{sample}#"),"z".repeat(64)] {
            assert!(parse(&malformed).is_none());
        }
        assert!(parse_ticket(b"{}").is_none());
        assert!(parse_ticket(b"[]").is_none());
        assert!(parse_ticket(br#"{"ticket":null}"#).is_none());
        let ticket=parse(&sample).unwrap();
        let action=crate::studio::Action::Moderated(std::time::Instant::now(),"alice".into(),"epoch".into(),Some(ticket));
        assert_eq!(format!("{action:?}"),"AudioSettings");
    }
}
