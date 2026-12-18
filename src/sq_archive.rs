//! Local reference sets. The active set is switched only after validating every member.
use std::{io::{self, Read, Write},fs::{self,File},path::{Path,PathBuf}};

const MAX_BYTES:u64=1_500_000_000;
pub fn current() -> Option<PathBuf> {
    let dir = crate::api::data_dir().join("sq-sets");
    let id = fs::read_to_string(dir.join("active")).ok()?;
    if id.len()!=32 || !id.bytes().all(|c|c.is_ascii_hexdigit()) {return None;}
    let path=dir.join(id);
    path.is_dir().then_some(path)
}
fn extract(path:&Path, destination:&Path)->Result<usize,Box<dyn std::error::Error>> {
    let mut zip=zip::ZipArchive::new(File::open(path)?)?;
    if zip.len()>512 {return Err("entries".into());}
    let mut names=std::collections::HashSet::new();
    let mut left=MAX_BYTES;
    for index in 0..zip.len() {
        let mut item=zip.by_index(index)?;
        let name=item.name().replace('\\',"/");
        if item.enclosed_name().is_none() || item.is_symlink() || name.contains(':') || name.starts_with('/') ||
            name.split('/').any(|s|s=="..") || name.chars().any(|c|c.is_control()) {
            return Err("path".into());
        }
        if item.is_dir() {
            if item.size()!=0 {return Err("dir".into());}
            continue;
        }
        let leaf=name.rsplit('/').next().ok_or("name")?;
        let key=leaf.to_lowercase();
        let stem=key.split('.').next().unwrap_or("").trim();
        if leaf.len()>235 || stem.is_empty() || matches!(stem,"con"|"aux"|"prn"|"nul") ||
           ["com","lpt"].iter().any(|p|stem.strip_prefix(p).is_some_and(|s|s.len()==1 && s.as_bytes()[0].is_ascii_digit())) ||
           !(key.ends_with(".flac")||key.ends_with(".wav")) || !names.insert(key.clone()) ||
           names.len()>180 || item.size()==0 || item.size()>left {return Err("file".into());}
        let target=destination.join(leaf);
        let mut file=File::create_new(&target)?;
        let size=item.size();
        if io::copy(&mut (&mut item).take(size+1),&mut file)?!=size {return Err("length".into());}
        left-=size;
        file.flush()?;
        drop(file);
        let mut head=[0u8;12];
        File::open(&target)?.read_exact(&mut head)?;
        if if key.ends_with(".wav") { &head[..4]!=b"RIFF" || &head[8..]!=b"WAVE" } else { &head[..4]!=b"fLaC" } {
            return Err("format".into());
        }
        let mut decoder=rodio::Decoder::try_from(File::open(&target)?)?;
        if decoder.next().is_none() {return Err("empty".into());}
    }
    if names.is_empty(){return Err("empty".into());}
    Ok(names.len())
}

#[derive(Debug)]
pub struct Staged(PathBuf, String, usize);
impl Drop for Staged {
    fn drop(&mut self){
        if !self.0.as_os_str().is_empty(){let _=fs::remove_dir_all(&self.0);}
    }
}
pub fn prepare(path:&Path)->Option<Staged> {
    use ring::rand::{SecureRandom,SystemRandom};
    let mut bytes=[0u8;16]; SystemRandom::new().fill(&mut bytes).ok()?;
    let id=format!("{:032x}",u128::from_le_bytes(bytes));
    let dir=crate::api::data_dir().join("sq-sets");
    fs::create_dir_all(&dir).ok()?;
    let folder=dir.join(&id);
    fs::create_dir(&folder).ok()?;
    let mut staged=Staged(folder,id,0);
    staged.2=extract(path,&staged.0).ok()?;
    Some(staged)
}
impl Staged {
    pub fn count(&self)->usize { self.2 }
    pub fn apply(&mut self)->io::Result<()> {
        let base=self.0.parent().ok_or(io::ErrorKind::NotFound)?;
        let token=self.0.join("active.tmp");
        let mut file=File::create_new(&token)?;
        file.write_all(self.1.as_bytes())?;
        file.sync_all()?;
        drop(file);
        let old=current();
        fs::rename(token,base.join("active"))?;
        self.0.clear();
        if let Some(old)=old {let _=fs::remove_dir_all(old);}
        Ok(())
    }
}
