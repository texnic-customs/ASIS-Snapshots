//! User-started transfer of private files on one local network. Never touches
//! service downloads, authentication tokens, account history or a remote server.
use crate::*;
use iced::widget::{column, row};
use ring::{aead, rand::{SecureRandom,SystemRandom}};
use sha2::{Digest,Sha256};
use serde_json::{json,Value};
use std::io::{self, Read, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Instant,Duration};
use std::collections::HashMap;
use std::fs::{self,File};
use std::thread;
mod remote;

const PORT:u16=46271;
const CHUNK:usize=256*1024;
const CAP:u64=300*1024*1024;
const IMAGE:usize=4*1024*1024;
const MAX_SONGS:usize=5000;
type R<T>=Result<T,String>;
const LINK:&str="Связь прервалась. Проверьте сеть и повторите перенос";
const BAD:&str="Не удалось проверить данные. Сверьте код, аккаунт и версию ASIS";
fn rand<const N:usize>()->R<[u8;N]>{
    let mut v=[0;N];SystemRandom::new().fill(&mut v).map_err(|_|BAD)?;Ok(v)
}
fn code()->R<String>{
    let alphabet=b"23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
    Ok(rand::<16>()?.iter().map(|n|alphabet[usize::from(n&31)] as char).collect())
}
fn derive(code:&str,uid:&str,local:&[u8],remote:&[u8])->[u8;32]{
    Sha256::new().chain_update(b"ASIS/bridge/1\0").chain_update(code.as_bytes())
        .chain_update(uid.as_bytes()).chain_update(local).chain_update(remote).finalize().into()
}
struct Pipe {
    socket:TcpStream,key:aead::LessSafeKey,tx:u64,rx:u64,stop:Arc<AtomicBool>,
}
fn nonce(prefix:u32,n:u64)->aead::Nonce{
    let mut iv=[0;12];iv[..4].copy_from_slice(&prefix.to_be_bytes());
    iv[4..].copy_from_slice(&n.to_be_bytes());aead::Nonce::assume_unique_for_key(iv)
}
fn key(data:&[u8])->R<aead::LessSafeKey>{
    aead::UnboundKey::new(&aead::AES_256_GCM,data).map(aead::LessSafeKey::new).map_err(|_|BAD.into())
}
impl Pipe {
    fn check(&self)->R<()>{
        if self.stop.load(Ordering::Acquire){Err("Перенос остановлен".into())}else{Ok(())}
    }
    fn send(&mut self,mut data:Vec<u8>)->R<()>{
        self.check()?;
        self.key.seal_in_place_append_tag(nonce(1,self.tx),aead::Aad::empty(),&mut data).map_err(|_|BAD)?;
        self.tx+=1;
        self.socket.write_all(&(data.len() as u32).to_be_bytes()).and_then(|_|self.socket.write_all(&data)).map_err(|_|LINK.into())
    }
    fn read(&mut self,limit:usize)->R<Vec<u8>>{
        self.check()?;
        let mut len=[0;4];self.socket.read_exact(&mut len).map_err(|_|LINK)?;
        let n=u32::from_be_bytes(len) as usize;
        if !(16..=limit+16).contains(&n){return Err(BAD.into());}
        let mut buf=vec![0;n];self.socket.read_exact(&mut buf).map_err(|_|LINK)?;
        let count=self.key.open_in_place(nonce(2,self.rx),aead::Aad::empty(),&mut buf).map_err(|_|BAD)?.len();
        self.rx+=1;buf.truncate(count);Ok(buf)
    }
    fn put(&mut self,v:Value)->R<()>{self.send(v.to_string().into_bytes())}
    fn get(&mut self)->R<Value>{serde_json::from_slice(&self.read(512*1024)?).map_err(|_|BAD.into())}
}
fn hash(path:&Path,stop:&AtomicBool)->R<String>{
    let mut file=File::open(path).map_err(|_|LINK)?;
    let mut sha=Sha256::new();
    let mut b=vec![0;CHUNK];
    loop {
        if stop.load(Ordering::Acquire){return Err(LINK.into())}
        let n=file.read(&mut b).map_err(|_|LINK)?; if n==0{break} sha.update(&b[..n]);
    }
    Ok(sha.finalize().iter().map(|b|format!("{b:02x}")).collect())
}
fn valid(sha:&str,ext:&str,size:u64)->bool{
    sha.len()==64&&sha.bytes().all(|c|c.is_ascii_hexdigit()&&!c.is_ascii_uppercase())
        &&matches!(ext,"mp3"|"aac"|"m4a"|"flac")&&(1..=CAP).contains(&size)
}
fn art_hash(bytes:&[u8])->String {
    Sha256::digest(bytes).iter().map(|b|format!("{b:02x}")).collect()
}
fn send_tracks(p:&mut Pipe,uid:&str, tracks:&[Track])->R<(usize,usize)>{
    let mut sent=0;let mut skipped=0;
    for track in tracks {
        p.check()?;
        let Ok(d)=personal_song::open(uid,&track.id) else {skipped+=1;continue};
        let Some(path)=d.audio else {skipped+=1;continue};
        let size=path.metadata().map_or(0,|m|m.len());
        let ext=path.extension().and_then(|s|s.to_str()).unwrap_or_default().to_ascii_lowercase();
        let cover=d.cover.unwrap_or_default();
        if !(1..=CAP).contains(&size)||cover.len()>IMAGE{skipped+=1;continue}
        let sha=hash(&path,&p.stop)?;
        if !valid(&sha,&ext,size){skipped+=1;continue}
        p.put(json!({"sha":sha,"ext":ext,"size":size,"title":d.title,"artist":d.artist,
                    "credit":d.artist_id,"words":d.lyrics,"cover":cover.len(),"art":art_hash(&cover)}))?;
        let response=p.get()?;
        let need=response["need"].as_str().ok_or(BAD)?;
        if need=="skip"{continue}
        if !matches!(need,"add"|"edit"){return Err(BAD.into())}
        if !cover.is_empty(){p.send(cover)?;}
        if need=="add"{
            let mut f=File::open(path).map_err(|_|LINK)?;let mut left=size;
            while left>0{
                let mut buf=vec![0;left.min(CHUNK as u64) as usize];
                f.read_exact(&mut buf).map_err(|_|LINK)?;left-=buf.len() as u64;p.send(buf)?;
            }
        }
        if p.get()?["ok"]!=true{return Err("Телефон не сохранил песню. Проверьте свободное место".into())}
        sent+=1;
    }
    p.put(json!({"done":true,"skipped":skipped}))?;
    Ok((sent,skipped))
}
struct Scratch(std::path::PathBuf);
impl Drop for Scratch{fn drop(&mut self){let _=fs::remove_file(&self.0);}}
fn scratch(ext:&str)->R<(Scratch,File)>{
    let path=api::data_dir().join(format!("receive-{}.{ext}",code()?));
    let f=File::create_new(&path).map_err(|_|"Не удалось создать временный файл")?;
    Ok((Scratch(path),f))
}
fn receive(p:&mut Pipe,uid:&str, tracks:&[Track], update:bool)->R<(usize,usize)>{
    let mut known=HashMap::new();
    for t in tracks {
        if let Some(path)=personal_song::audio_path(uid,&t.id){
            if path.metadata().is_ok_and(|m|m.len()<=CAP){known.insert(hash(&path,&p.stop)?,t.id.clone());}
        }
    }
    let mut count=0;
    let mut seen=std::collections::HashSet::new();
    for _ in 0..=MAX_SONGS {
        let v=p.get()?;
        if v["done"]==true{return Ok((count,v["skipped"].as_u64().unwrap_or(0).min(5000) as usize))}
        let strval=|field:&str|v[field].as_str().unwrap_or_default();
        let sha=strval("sha");let size=v["size"].as_u64().unwrap_or(0);let ext=strval("ext");
        let cover=v["cover"].as_u64().ok_or(BAD)?;
        if !valid(sha,ext,size)||cover>IMAGE as u64||strval("words").len()>98304||strval("title").trim().is_empty()
            ||strval("artist").len()>2048||strval("title").len()>2048{return Err(BAD.into())}
        let old=known.get(sha);
        if (!update&&old.is_some())||!seen.insert(sha.to_owned()){p.put(json!({"need":"skip"}))?;continue}
        let mut d=if let Some(id)=old {
            personal_song::open(uid,id)?
        }else{personal_song::Draft::default()};
        if old.is_some() && d.title==strval("title") && d.artist==strval("artist") && d.artist_id==strval("credit")
            && (strval("words").trim().is_empty() || d.lyrics.trim()==strval("words").trim())
            && (cover==0 || d.cover.as_ref().is_some_and(|b|art_hash(b)==strval("art"))){
            p.put(json!({"need":"skip"}))?;
            continue;
        }
        p.put(json!({"need":if old.is_some(){"edit"}else{"add"}}))?;
        d.title=strval("title").to_string();d.artist=strval("artist").to_string();d.artist_id=strval("credit").to_string();
        if !strval("words").trim().is_empty(){d.lyrics=strval("words").to_string();}
        if cover>0 {
            let bytes=p.read(cover as usize)?;if bytes.len()!=cover as usize{return Err(BAD.into())}
            let (scratch,mut f)=scratch("jpg")?;
            f.write_all(&bytes).map_err(|_|LINK)?;drop(f);
            d.cover=Some(personal_song::picture(&scratch.0)?);
        }
        let mut temp=None;
        if old.is_none(){
            let (path,mut file)=scratch(ext)?;
            let mut left=size;
            while left>0{
                let data=p.read(left.min(CHUNK as u64) as usize)?;
                if data.is_empty(){return Err(BAD.into())}
                left-=data.len() as u64;
                file.write_all(&data).map_err(|_|"Недостаточно места для музыки")?;
            }
            drop(file);
            if hash(&path.0,&p.stop)?!=sha{return Err(BAD.into())}
            d.audio=Some(path.0.clone());temp=Some(path);
        }
        p.check()?;
        let saved=personal_song::save(uid,d)?;
        drop(temp);
        known.insert(sha.into(),saved.id);count+=1;
        p.put(json!({"ok":true}))?;
    }
    Err(BAD.into())
}

fn address()->R<Ipv4Addr>{
    for probe in ["192.168.1.1:46271","10.0.0.1:46271","172.16.0.1:46271"]{
        // UDP connect selects a route without sending a datagram.
        if let Ok(sock)=UdpSocket::bind("0.0.0.0:0"){
            if sock.connect(probe).is_ok(){
                if let Ok(SocketAddr::V4(addr))=sock.local_addr(){
                    if addr.ip().is_private(){return Ok(*addr.ip())}
                }
            }
        }
    }
    Err("Подключите компьютер и телефон к одной локальной сети".into())
}
fn server(addr:Ipv4Addr,password:String,uid:String,prefer_pc:bool,stop:Arc<AtomicBool>)->R<String>{
    let listener=TcpListener::bind((addr,PORT)).map_err(|_|"Не удалось открыть соединение. Повторите позже")?;
    exchange(listener,None,password,uid,prefer_pc,stop)
}
fn exchange(listener:TcpListener,paired:Option<std::net::IpAddr>,password:String,uid:String,prefer_pc:bool,stop:Arc<AtomicBool>)->R<String>{
    listener.set_nonblocking(true).map_err(|_|LINK)?;
    let start=Instant::now();
    loop {
        if start.elapsed()>Duration::from_secs(300){return Err("Время истекло. Создайте новый код".into())}
        if stop.load(Ordering::Acquire){return Err("Перенос отменён".into())}
        let (mut socket,peer)=match listener.accept(){
            Ok(v)=>v,
            Err(e) if e.kind()==io::ErrorKind::WouldBlock=>{thread::sleep(Duration::from_millis(150));continue}
            _=>return Err(LINK.into()),
        };
        if let Some(phone)=paired {
            if peer.ip()!=phone {continue}
        } else if !matches!(peer,SocketAddr::V4(a) if a.ip().is_private()){continue}
        drop(listener);
        socket.set_nonblocking(false).map_err(|_|LINK)?;
        socket.set_nodelay(true).map_err(|_|LINK)?;
        let timeouts=|s:&TcpStream,t|s.set_read_timeout(Some(Duration::from_secs(t))).and_then(|_|s.set_write_timeout(Some(Duration::from_secs(t))));
        timeouts(&socket,12).map_err(|_|LINK)?;
        let challenge=rand::<32>()?;let mut response=[0;32];
        socket.write_all(&challenge).and_then(|_|socket.read_exact(&mut response)).map_err(|_|LINK)?;
        let mut p=Pipe{socket,key:key(&derive(&password,&uid,&challenge,&response))?,tx:0,rx:0,stop};
        if p.get()?["hello"]!=1{return Err(BAD.into())}
        timeouts(&p.socket,300).map_err(|_|LINK)?;
        let tracks=personal_song::list_with_mp3(&uid).0;
        if tracks.len()>MAX_SONGS{return Err("За сеанс можно перенести до 5000 песен".into())}
        p.put(json!({"hello":1,"pc":prefer_pc}))?;
        let (a,b)=send_tracks(&mut p,&uid,&tracks)?;
        let (c,d)=receive(&mut p,&uid,&tracks,!prefer_pc)?;
        p.put(json!({"end":true}))?;
        return Ok(format!("На телефон отправлено или обновлено {a}, на ПК {c}. Пропущено по размеру или формату {}",b+d))
    }
}
// Render the short-lived LAN pairing string once. Never send the code to a QR service.
fn pairing_payload(addr:Ipv4Addr,password:&str)->String{ format!("ASIS:1:{addr}:{password}") }
fn pairing_qr(addr:Ipv4Addr,password:&str)->Option<iced::widget::image::Handle>{
    render_qr(&pairing_payload(addr,password))
}
fn render_qr(payload:&str)->Option<iced::widget::image::Handle>{
    let qr=qrcode::QrCode::new(payload.as_bytes()).ok()?;
    let scale=5;
    let size=(qr.width()+8)*scale;
    let mut rgba=vec![255u8;size*size*4];
    for y in 0..qr.width(){
        for x in 0..qr.width(){
            if qr[(x,y)]!=qrcode::Color::Dark {continue}
            for dy in 0..scale {
                let base=((y+4)*scale+dy)*size+(x+4)*scale;
                for dx in 0..scale {let offset=(base+dx)*4;rgba[offset..offset+3].fill(0);}
            }
        }
    }
    Some(iced::widget::image::Handle::from_rgba(size as u32,size as u32,rgba))
}
#[derive(Default)]
pub(super) struct State{
    remote:remote::Session,
    qr:Option<iced::widget::image::Handle>,
    pending:Option<(String,Arc<AtomicBool>)>,message:String,serial:u64,
}
impl State{
    pub fn reset(&mut self){
        self.remote.clear();
        if let Some((_,flag))=self.pending.take(){flag.store(true,Ordering::Release)}
        self.qr=None;self.message.clear();self.serial=self.serial.wrapping_add(1);
    }
}
#[derive(Clone,Debug)]
pub(super) enum Action{Start(bool),Stop,Finished(u64,Result<String,String>),Remote(remote::Event)}
impl App{
    pub(super) fn bridge_action(&mut self,action:Action)->Task<Message>{
        let Some(uid)=self.uid.clone() else{return Task::none()};
        match action{
            Action::Remote(event)=>return self.remote_event(event,uid),
            Action::Stop=>{self.bridge.reset();return self.load_songs(uid)},
            Action::Finished(n,r) if n==self.bridge.serial=>{
                self.bridge.reset();
                self.bridge.message=r.unwrap_or_else(|e|e);
                self.manual.invalidate();
                self.covers.retain(|id,_|!personal_song::is_local(id));
                return self.load_songs(uid)
            }
            Action::Start(pc) if self.bridge.pending.is_none() && !self.bridge.remote.active()=>{
                let addr=match address(){Ok(v)=>v,Err(e)=>return self.notify(e)};
                let Ok(password)=code()else{return self.notify("Не удалось создать код".into())};
                let stop=Arc::new(AtomicBool::new(false));
                let pretty=password.as_bytes().chunks(4).map(|p|std::str::from_utf8(p).unwrap_or_default()).collect::<Vec<_>>().join(" ");
                self.bridge.reset();let serial=self.bridge.serial;
                self.bridge.qr=pairing_qr(addr,&password);
                self.bridge.pending=Some((format!("{addr}    ·    {pretty}"),stop.clone()));
                return Task::perform(background(move || server(addr,password,uid,pc,stop)),move |v|Message::Bridge(Action::Finished(serial,v)))
            }
            _=>{}
        }
        Task::none()
    }
    pub(super) fn bridge_settings(&self)->Element<'_,Message>{
        let c=ui::c();
        let mut body=column![
            self.explain("Личная библиотека по Wi-Fi", "На телефоне войдите в тот же аккаунт и выберите «Обмен с ПК». При совпадении аудио приоритет определяет, с какого устройства взять название, обложку и текст."),
            text("Файлы передаются в обе стороны. Если мешает фаервол, разрешите входящий TCP 46271 на ПК только с адреса телефона в локальной сети.").size(14).color(c.muted),
        ].spacing(10);
        if let Some((label,_))=&self.bridge.pending{
            if let Some(qr)=&self.bridge.qr{
                body=body.push(row![
                    iced::widget::image(qr.clone()).width(185).height(185),
                    text("На телефоне откройте «Обмен с ПК» и нажмите «Сканировать QR-код». Сверьте адрес и подтвердите обмен. Можно ввести данные вручную.").size(14).width(iced::Length::Fill)
                ].spacing(16).align_y(iced::Alignment::Center));
            }
            body=body.push(text(label).size(20).color(c.accent).font(ui::font_medium()))
                .push(text("Код действует 5 минут для одного подключения. Не передавайте код другим людям.").size(13).color(c.muted))
                .push(button(text("Остановить")).padding([8,16]).style(ui::secondary).on_press(Message::Bridge(Action::Stop)));
        }else{
            let option=|name: &'static str,pc|button(text(name)).padding([9,16]).style(ui::secondary)
                .on_press_maybe((self.uid.is_some() && !self.bridge.remote.active()).then_some(Message::Bridge(Action::Start(pc))));
            body=body.push(row![option("Приоритет ПК",true),option("Приоритет телефона",false)].spacing(8).wrap());
            if !self.bridge.message.is_empty(){body=body.push(text(&self.bridge.message).size(14).color(c.accent));}
        }
        body.into()
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn qr_contract(){
        let addr=Ipv4Addr::new(192,168,10,8);
        let token="23456789ABCDEFGH";
        assert_eq!(pairing_payload(addr,token),"ASIS:1:192.168.10.8:23456789ABCDEFGH");
        assert!(pairing_qr(addr,token).is_some());
        let mut state=State{qr:pairing_qr(addr,token),..Default::default()};
        state.reset();assert!(state.qr.is_none());
    }
    #[test]
    #[ignore="Run with the Android JVM test and a fresh isolated LOCALAPPDATA"]
    fn paired_loopback() {
        let dir=std::path::PathBuf::from(std::env::var_os("ASIS_BRIDGE_QA").unwrap());
        assert_eq!(api::data_dir(),dir.join("ASIS"));
        assert!(dir.is_absolute() && !dir.join("ASIS").exists());
        fs::create_dir(dir.join("ASIS")).unwrap();
        let listener=TcpListener::bind("127.0.0.1:0").unwrap();
        fs::write(dir.join("port"),listener.local_addr().unwrap().port().to_string()).unwrap();
        listener.set_nonblocking(true).unwrap();
        let start=Instant::now();
        let mut s=loop{
            if let Ok((s,_))=listener.accept(){break s}
            assert!(start.elapsed().as_secs()<150);
            thread::sleep(Duration::from_millis(100));
        };
        s.set_nonblocking(false).unwrap();
        s.set_read_timeout(Some(Duration::from_secs(30))).unwrap();
        let uid="qa-handshake";
        let challenge=rand::<32>().unwrap();
        let mut remote=[0;32];
        s.write_all(&challenge).unwrap();s.read_exact(&mut remote).unwrap();
        let key=key(&derive("ABCD2345EFGH6789",uid,&challenge,&remote)).unwrap();
        let mut p=Pipe{socket:s,key,tx:0,rx:0,stop:Arc::new(AtomicBool::new(false))};
        assert_eq!(p.get().unwrap()["hello"],1);
        assert_eq!(receive(&mut p,uid,&[],false).unwrap(),(1,0));
        let library=personal_song::list_with_mp3(uid).0;
        assert_eq!(library.len(),1);
        assert_eq!(send_tracks(&mut p,uid,&library).unwrap(),(1,0));
        assert_eq!(receive(&mut p,uid,&library,true).unwrap(),(1,0));
        let latest=personal_song::list_with_mp3(uid).0;
        assert_eq!(latest.len(),1);
        assert_eq!(latest[0].title,"Другая подпись");
        assert_eq!(latest[0].id,library[0].id);
        p.put(json!({"end":true})).unwrap();
    }
    #[test]fn file_and_header_limits(){
        let hash="0".repeat(64);assert!(valid(&hash,"aac",CAP));assert!(!valid(&hash,"../exe",1));
        assert!(!valid(&hash,"mp3",0));assert!(!valid(&hash,"flac",CAP+1));assert!(!valid("../bad","mp3",1));
    }
    #[test]fn cross_platform_test_vector(){
        let k=derive("ABCD2345EFGH6789","12345",&[1;32],&[3;32]);
        let key=key(&k).unwrap();
        let mut b=b"hello".to_vec();
        key.seal_in_place_append_tag(nonce(2,0),aead::Aad::empty(),&mut b).unwrap();
        assert_eq!(b.iter().map(|b|format!("{b:02x}")).collect::<String>(),"58ba0eabed994e6e75fdd6da8b54329f8e34d5f077");
        for (dir,n) in [(1,0),(2,1)]{
            assert!(key.open_in_place(nonce(dir,n),aead::Aad::empty(),&mut b.clone()).is_err());
        }
        assert_ne!(k,derive("ABCD2345EFGH6789","12346",&[1;32],&[3;32]));
    }
}
