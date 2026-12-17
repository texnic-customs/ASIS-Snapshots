//! Same immutable source metadata and byte-level checks as Android AudioPin.
//! No audio, account identifiers or authorization headers are bundled.
use ring::digest::{Context, SHA1_FOR_LEGACY_USE_ONLY, SHA256};
use std::collections::HashMap;
use std::io::{Read, Write};
use std::path::Path;
use std::sync::{OnceLock,atomic::{AtomicBool, Ordering}};
use std::time::Duration;

#[derive(Clone, Debug)]
pub struct Pin {
    pub id: String,
    pub hash: String,
    pub bytes: u64,
}

fn index() -> &'static HashMap<&'static str, Pin> {
    static PINS: OnceLock<HashMap<&str, Pin>> = OnceLock::new();
    PINS.get_or_init(|| include_str!("../assets/pins.tsv").lines().filter_map(|line| {
        let mut fields = line.split('\t');
        let (url, id, hash) = (fields.next()?, fields.next()?, fields.next()?);
        let bytes = fields.next()?.parse().ok()?;
        let valid = fields.next().is_none() && (1..=16).contains(&id.len()) && id.bytes().all(|c|c.is_ascii_digit())
            && matches!(hash.len(), 40|64) && hash.bytes().all(|b|b.is_ascii_hexdigit()) && (1024..=125_829_120).contains(&bytes)
            && (url.starts_with("https://raw.githubusercontent.com/") ||
                url.starts_with("https://github.com/tune-music/tune-catalog-data/releases/download/audio-1/"));
        valid.then_some((url,Pin{id:id.into(),hash:hash.into(),bytes}))
    }).collect())
}
pub fn lookup(url:&str) -> Option<Pin> { index().get(url).cloned().or_else(||crate::library::pin(url)) }

const INVALID:&str="Не совпала контрольная сумма полной записи. Воспроизведение остановлено.";
impl Pin {
    fn verify(&self, mut reader: impl Read, mut writer: impl Write, stop: &AtomicBool) -> Result<u64,String> {
        let mut digest = if self.hash.len() == 40 {
            let mut context = Context::new(&SHA1_FOR_LEGACY_USE_ONLY);
            context.update(format!("blob {}\0",self.bytes).as_bytes());
            context
        } else { Context::new(&SHA256) };
        let mut buf=vec![0;64*1024];
        let mut count=0;
        loop {
            if stop.load(Ordering::Acquire) { return Err("Отменено".into()); }
            let n=reader.read(&mut buf).map_err(|_|"Не удалось прочитать полную запись")?;
            if n==0 {break}
            count+=n as u64;
            if count > self.bytes {return Err(INVALID.into());}
            digest.update(&buf[..n]);
            writer.write_all(&buf[..n]).map_err(|_|"Не удалось сохранить полную запись")?;
        }
        let hash:String=digest.finish().as_ref().iter().map(|b|format!("{b:02x}")).collect();
        if count!=self.bytes || hash!=self.hash {return Err(INVALID.into());}
        Ok(count)
    }

    pub fn file_ok(self,path:&Path) -> bool {
        std::fs::File::open(path).ok().is_some_and(|file| {
            self.verify(file,std::io::sink(),&AtomicBool::new(false)).is_ok()
        })
    }

    pub fn fetch(self,url:&str,path:&Path,stop:&AtomicBool)->Result<u64,String> {
        // Only a URL from this executable can enter this path. Never forward a Yandex token.
        let agent:ureq::Agent = ureq::Agent::config_builder().https_only(true).max_redirects(0)
            .timeout_connect(Some(Duration::from_secs(8))).timeout_global(Some(Duration::from_secs(55)))
            .http_status_as_error(false).build().into();
        let mut address=url.to_string();
        for _ in 0..3 {
            if stop.load(Ordering::Acquire) {return Err("Отменено".into());}
            let response=agent.get(address.as_str()).header("Accept-Encoding","identity").call()
                .map_err(|_|"Источник полной записи недоступен")?;
            match response.status().as_u16() {
                200 => {
                    let bytes=response.headers().get("content-length").and_then(|v|v.to_str().ok()).and_then(|v|v.parse::<u64>().ok());
                    if bytes.is_some_and(|v|v!=self.bytes) {return Err(INVALID.into());}
                    let input=response.into_body().into_with_config().limit(self.bytes+1).reader();
                    let output=std::fs::File::create(path).map_err(|_|"Не удалось открыть файл полной записи")?;
                    let checked=self.verify(input,output,stop);
                    if checked.is_err() { let _=std::fs::remove_file(path); }
                    return checked;
                }
                301|302|303|307|308 => {
                    let next=response.headers().get("location").and_then(|v|v.to_str().ok()).unwrap_or_default();
                    if !next.starts_with("https://release-assets.githubusercontent.com/") &&
                        !next.starts_with("https://objects.githubusercontent.com/") {
                        return Err("Неизвестный адрес полной записи".into());
                    }
                    address=next.to_owned();
                }
                _ => return Err("Источник полной записи недоступен".into()),
            }
        }
        Err("Слишком много перенаправлений".into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn github_and_plain_hashes_reject_truncation_or_substitution() {
        let stop=AtomicBool::new(false);
        for hash in ["f2ba8f84ab5c1bce84a7b441cb1959cfc7093b7f","ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"] {
            let pin=Pin{id:"1".into(),hash:hash.into(),bytes:3};
            assert_eq!(pin.verify(&b"abc"[..],std::io::sink(),&stop),Ok(3));
            for bad in ["abd","ab","abcd"] {
                assert!(pin.verify(bad.as_bytes(),std::io::sink(),&stop).is_err());
            }
            assert!(pin.verify(&b"abc"[..],std::io::sink(),&AtomicBool::new(true)).is_err());
        }
    }
    #[test] fn public_metadata_only() {
        assert_eq!(index().len(), include_str!("../assets/pins.tsv").lines().count());
        for url in index().keys() {
            assert!(!url.contains(['?','#','@','\\']));
            assert!(!url.contains(".."));
            if url.starts_with("https://raw.githubusercontent.com/") {
                assert!(url.split('/').nth(5).is_some_and(|part|
                    part.len()==40 && part.bytes().all(|b|b.is_ascii_hexdigit())));
            }
        }
    }
}
