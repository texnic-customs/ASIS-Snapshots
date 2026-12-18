//! Store audio without recompressing. Write UTF-8 filenames and ZIP64 offsets,
//! retaining only the central directory and one exported track at a time.
use crate::{api::Track, export, personal_song, sharing, ui, uncensor};
use std::fs::{self, File};
use std::io::{self, Read, Write, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};

const DISK: &str = "Не удалось записать ZIP. Проверьте место на диске и права на папку.";
const CANCEL: &str = "Скачивание остановлено. Незавершённый ZIP не сохранён.";
const UTF8: u16 = 0x0800;
const MAX32: u64 = u32::MAX as u64;

fn clean(value: &str, max: usize) -> String {
    let v: String = value.chars().filter(|c| !c.is_control() && !matches!(*c,
        '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
        .map(|c| if r#"<>:"/\|?*"#.contains(c) { '_' } else { c })
        .take(max).collect();
    // Also leave room under the 255-byte component limit on Android/Unix.
    // Truncate at a Unicode scalar boundary; never split multibyte names.
    let mut end = v.len().min(110);
    while !v.is_char_boundary(end) { end -= 1; }
    v[..end].trim_matches([' ','.']).to_owned()
}

fn entry_name(index: usize, total: usize, track: &Track, ext: &str) -> Option<String> {
    if !matches!(ext, "mp3" | "flac" | "m4a" | "aac") { return None; }
    let width = total.to_string().len().max(2);
    let artist = clean(&track.artists, 45);
    let title = clean(&track.title, 60);
    let label = if artist.is_empty() { title } else { format!("{artist} - {title}") };
    Some(format!("{index:0width$}. {label}.{ext}"))
}

fn public_audio(track: &Track, plus: bool) -> bool {
    sharing::public_track_id(&track.id) && !track.unavailable && !track.remember &&
        !track.smart_preview && !track.ugc && (!track.plus_only || plus)
}

struct Entry { name: String, crc: u32, length: u32, offset: u64 }

fn word(w: &mut impl Write, n: u16) -> io::Result<()> { w.write_all(&n.to_le_bytes()) }
fn long(w: &mut impl Write, n: u32) -> io::Result<()> { w.write_all(&n.to_le_bytes()) }
fn wide(w: &mut impl Write, n: u64) -> io::Result<()> { w.write_all(&n.to_le_bytes()) }

impl Entry {
    fn fields(&self, out: &mut impl Write, big: bool) -> io::Result<()> {
        for n in [if big { 45 } else { 20 }, UTF8, 0, 0, 33] { word(out,n)?; }
        for n in [self.crc,self.length,self.length] { long(out,n)?; }
        word(out, self.name.len() as u16)?;
        word(out, if big { 12 } else { 0 })
    }

    fn write(out: &mut (impl Write+Seek), mut input: impl Read, name: String, size: u64, stop: &AtomicBool) -> io::Result<Self> {
        if size == 0 || size >= MAX32 || name.len() > u16::MAX as usize { return Err(io::ErrorKind::InvalidData.into()); }
        let offset = out.stream_position()?;
        let mut entry = Self { name, crc: 0, length: size as u32, offset };
        long(out,0x04034b50)?;
        entry.fields(out,false)?;
        out.write_all(entry.name.as_bytes())?;
        let mut buf = vec![0u8;128*1024];
        let mut crc = crc32fast::Hasher::new();
        let mut rem = size;
        while rem > 0 {
            if stop.load(Ordering::Relaxed) { return Err(io::ErrorKind::Interrupted.into()); }
            let n = rem.min(buf.len() as u64) as usize;
            input.read_exact(&mut buf[..n])?;
            crc.update(&buf[..n]);
            out.write_all(&buf[..n])?;
            rem -= n as u64;
        }
        entry.crc = crc.finalize();
        let end = out.stream_position()?;
        out.seek(SeekFrom::Start(offset + 14))?;
        long(out,entry.crc)?;
        out.seek(SeekFrom::Start(end))?;
        Ok(entry)
    }

    fn central(&self, out: &mut impl Write) -> io::Result<()> {
        let big = self.offset >= MAX32;
        long(out,0x02014b50)?;
        word(out,45)?;
        self.fields(out,big)?;
        for _ in 0..3 { word(out,0)?; }
        long(out,0)?;
        long(out,self.offset.min(MAX32) as u32)?;
        out.write_all(self.name.as_bytes())?;
        if big {
            word(out,1)?;
            word(out,8)?;
            wide(out,self.offset)?;
        }
        Ok(())
    }
}

fn finish(out: &mut (impl Write+Seek), entries: &[Entry]) -> io::Result<()> {
    let start = out.stream_position()?;
    for entry in entries { entry.central(out)?; }
    let end = out.stream_position()?;
    let count = entries.len() as u64;
    let size = end - start;
    if count >= 65535 || start >= MAX32 || size >= MAX32 {
        long(out,0x06064b50)?;
        wide(out,44)?;
        word(out,45)?;
        word(out,45)?;
        long(out,0)?;
        long(out,0)?;
        for n in [count,count,size,start] { wide(out,n)?; }
        long(out,0x07064b50)?;
        long(out,0)?;
        wide(out,end)?;
        long(out,1)?;
    }
    long(out,0x06054b50)?;
    for v in [0,0,count.min(65535) as u16,count.min(65535) as u16] { word(out,v)?; }
    long(out,size.min(MAX32) as u32)?;
    long(out,start.min(MAX32) as u32)?;
    word(out,0)
}

struct Scratch(PathBuf);
impl Drop for Scratch {
    fn drop(&mut self) {
        // This random directory was created exclusively by this job. Never walk
        // the destination or delete files other than our own partial archive.
        let _ = fs::remove_file(self.0.join("archive.part"));
        let _ = fs::remove_dir(&self.0);
    }
}

#[cfg(target_os="linux")]
fn publish(from: &Path, to: &Path) -> io::Result<()> {
    // Atomic no-clobber rename, including when a second writer picks the same name.
    use std::{ffi::CString, os::unix::ffi::OsStrExt};
    let from = CString::new(from.as_os_str().as_bytes())?;
    let to = CString::new(to.as_os_str().as_bytes())?;
    let status = unsafe { libc::renameat2(libc::AT_FDCWD, from.as_ptr(), libc::AT_FDCWD, to.as_ptr(), libc::RENAME_NOREPLACE) };
    if status == 0 { Ok(()) } else { Err(io::Error::last_os_error()) }
}
#[cfg(windows)]
fn publish(from: &Path, to: &Path) -> io::Result<()> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::Storage::FileSystem::MoveFileW;
    let wide = |p:&Path| p.as_os_str().encode_wide().chain(Some(0)).collect::<Vec<_>>();
    // SAFETY: NUL-terminated buffers live for the call. MoveFileW fails if 'to'
    // already exists, including races with another ASIS process.
    if unsafe { MoveFileW(wide(from).as_ptr(),wide(to).as_ptr()) } == 0 { Err(io::Error::last_os_error()) }
    else { Ok(()) }
}

fn publish_free(part: &Path, dir: &Path, title: &str) -> io::Result<PathBuf> {
    let stem = clean(title,72);
    for i in 1..=9999 {
        let suffix = if i==1 { String::new() } else { format!(" ({i})") };
        let path = dir.join(format!("ASIS - {stem}{suffix}.zip"));
        match publish(part,&path) {
            Ok(()) => return Ok(path),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(e) => return Err(e),
        }
    }
    Err(io::ErrorKind::AlreadyExists.into())
}

#[derive(Clone)]
pub(crate) struct Outcome {
    pub path: PathBuf,
    pub total: usize,
    pub saved: usize,
    pub skipped: Vec<usize>,
}

// This is the same catalogue exporter as «Скачать в файл». Never walk the
// download cache, open a local replacement, or add metadata sidecars to ZIP.
pub(super) fn save(title: &str, tracks: Vec<Track>, quality: &str, token: &str, dir: &Path,
    stop: &AtomicBool, progress: impl FnMut(usize, usize)) -> Result<Outcome,String> {
    assemble(title,tracks,dir,stop,progress, |track,temp| {
        if uncensor::file(&track.id).is_some_and(|(url,_)| url.starts_with(uncensor::LOCAL)) { return Err(()); }
        export::save_to(track,quality,token,temp).map_err(|_|())
    })
}

fn assemble(title: &str, tracks: Vec<Track>, dir: &Path, stop: &AtomicBool,
    mut progress: impl FnMut(usize, usize), mut fetch: impl FnMut(&Track,&Path) -> Result<PathBuf,()>) -> Result<Outcome,String> {
    let unique = personal_song::nonce()?;
    let temp = dir.join(format!(".asis-{}", &unique[..20]));
    fs::create_dir(&temp).map_err(|_|DISK)?;
    let temp = Scratch(temp);
    let part = temp.0.join("archive.part");
    let mut out = File::create_new(&part).map_err(|_| DISK)?;
    let mut entries = Vec::new();
    let mut skipped = Vec::new();
    let total = tracks.len();
    let plus = ui::HAS_PLUS.load(Ordering::Relaxed);
    for (i,mut track) in tracks.into_iter().enumerate() {
        if stop.load(Ordering::Relaxed) { return Err(CANCEL.into()); }
        progress(i+1,total);
        if !public_audio(&track,plus) {
            skipped.push(i+1);
            continue;
        }
        track.cover = track.cover.filter(|url| {
            let url = url.strip_prefix("https://").unwrap_or(url);
            url.starts_with("avatars.yandex.net/") || url.starts_with("avatars.mds.yandex.net/")
        });
        let Ok(path) = fetch(&track,&temp.0) else { skipped.push(i+1); continue; };
        let result = (|| {
            let name = path.extension().and_then(|e| e.to_str()).and_then(|ext|entry_name(i+1,total,&track,ext))
                .ok_or(io::ErrorKind::InvalidData)?;
            if path.parent()!=Some(temp.0.as_path()) { return Err(io::ErrorKind::InvalidData.into()); }
            let file = File::open(&path)?;
            let len = file.metadata()?.len();
            Entry::write(&mut out,file,name,len,stop)
        })();
        if path.parent()==Some(temp.0.as_path()) { let _ = fs::remove_file(&path); }
        if stop.load(Ordering::Relaxed) { return Err(CANCEL.into()); }
        entries.push(result.map_err(|_|DISK)?);
    }
    if stop.load(Ordering::Relaxed) { return Err(CANCEL.into()); }
    if entries.is_empty() { return Err("Нет доступных файлов. Проверьте подключение, подписку и выбранное качество.".into()); }
    finish(&mut out,&entries).and_then(|_|out.sync_all()).map_err(|_|DISK)?;
    drop(out);
    if stop.load(Ordering::Relaxed) { return Err(CANCEL.into()); }
    let path = publish_free(&part,dir,title).map_err(|_|DISK)?;
    Ok(Outcome { path,total,saved:entries.len(),skipped })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;
    fn u16_at(raw: &[u8], i: usize) -> u16 { u16::from_le_bytes(raw[i..i+2].try_into().unwrap()) }
    fn u32_at(raw: &[u8], i: usize) -> u32 { u32::from_le_bytes(raw[i..i+4].try_into().unwrap()) }

    #[test]
    fn unicode_numbering_and_crc_roundtrip() {
        let t = Track { artists: "Баста / Саша".into(), title: "../Звёзды: 🎵".into(), ..Default::default() };
        let name = entry_name(1,105,&t,"flac").unwrap();
        let other = entry_name(2,105,&t,"flac").unwrap();
        assert_ne!(name,other);
        assert!(name.starts_with("001. ") && name.ends_with("🎵.flac"));
        assert!(!name.contains([':', '/', '\\']));
        assert!(entry_name(1,2,&t,"../key.json").is_none());
        let long = Track { artists:"🎵".repeat(90),title:"🌙".repeat(100),..Default::default() };
        assert!(entry_name(1,5000,&long,"mp3").unwrap().len()<255);
        let mut zip = Cursor::new(Vec::new());
        let mut entries = Vec::new();
        for n in [name.clone(),other.clone()] {
            entries.push(Entry::write(&mut zip, &b"123456789"[..], n,9,&AtomicBool::new(false)).unwrap());
        }
        finish(&mut zip,&entries).unwrap();
        let raw = zip.into_inner();
        let end = raw.len()-22;
        assert_eq!(u32_at(&raw,end),0x06054b50);
        assert_eq!(u16_at(&raw,end+10),2);
        let mut directory = u32_at(&raw,end+16) as usize;
        assert_eq!(directory + u32_at(&raw,end+12) as usize,end);
        for n in [name,other] {
            assert_eq!(u32_at(&raw,directory),0x02014b50);
            assert_eq!(u16_at(&raw,directory+8),UTF8);
            assert_eq!(u32_at(&raw,directory+16),0xcbf43926);
            let start = u32_at(&raw,directory+42) as usize;
            assert_eq!(u32_at(&raw,start),0x04034b50);
            assert_eq!(u32_at(&raw,start+14),0xcbf43926);
            assert_eq!(u32_at(&raw,start+18),9);
            assert_eq!(&raw[directory+46..directory+46+n.len()],n.as_bytes());
            assert_eq!(&raw[start+30..start+30+n.len()],n.as_bytes());
            assert_eq!(&raw[start+30+n.len()..start+39+n.len()], b"123456789");
            directory += 46+n.len();
        }
        assert_eq!(directory,end);
    }

    #[test]
    fn zip64_directory_points_to_real_offset() {
        let entry = Entry { name:"01.mp3".into(), crc:0, length:1, offset:MAX32+77 };
        let mut raw = Vec::new();
        entry.central(&mut raw).unwrap();
        assert_eq!(u32_at(&raw,42),u32::MAX);
        assert_eq!(u16_at(&raw,30),12);
        let i = 46 + entry.name.len();
        assert_eq!(u16_at(&raw,i),1);
        assert_eq!(u64::from_le_bytes(raw[i+4..i+12].try_into().unwrap()),MAX32+77);
    }

    #[test]
    fn no_overwrite_and_private_or_protected_items_are_skipped() {
        let dir = std::env::temp_dir().join(format!("asis-zip-{}",personal_song::nonce().unwrap()));
        fs::create_dir(&dir).unwrap();
        let old = dir.join("ASIS - Минск.zip");
        let part = dir.join("new.part");
        fs::write(&old,b"original").unwrap();
        fs::write(&part,b"second").unwrap();
        let published = publish_free(&part,&dir,"Минск").unwrap();
        assert_eq!(fs::read(&old).unwrap(),b"original");
        assert_eq!(fs::read(&published).unwrap(),b"second");
        assert_eq!(published,dir.join("ASIS - Минск (2).zip"));
        let private = Track { id:"asis-local-not-a-public-track".into(),..Default::default() };
        let protected = Track { id:"123".into(),plus_only:true,..Default::default() };
        assert!(!public_audio(&private,true));
        assert!(!public_audio(&protected,false));
        let result = save("private",vec![private],"lossless","",&dir,&AtomicBool::new(false),|_,_|{});
        assert!(result.is_err());
        assert_eq!(fs::read_dir(&dir).unwrap().count(),2);
        for p in [published,old] { fs::remove_file(p).unwrap(); }
        fs::remove_dir(dir).unwrap();
    }

    #[test]
    fn zip64_reader_sees_virtual_4gb_offset_without_allocating_4gb() {
        // Emulate the preceding entries by advancing the logical file position.
        // Only a few hundred bytes reach disk, even on non-sparse filesystems.
        const BASE: u64 = MAX32+77;
        struct Tail(Cursor<Vec<u8>>);
        impl Write for Tail {
            fn write(&mut self, data:&[u8]) -> io::Result<usize> { self.0.write(data) }
            fn flush(&mut self) -> io::Result<()> { Ok(()) }
        }
        impl Seek for Tail {
            fn seek(&mut self, pos:SeekFrom) -> io::Result<u64> {
                let local = match pos { SeekFrom::Start(n) => SeekFrom::Start(n-BASE), p => p };
                Ok(self.0.seek(local)? + BASE)
            }
        }
        let mut tail = Tail(Cursor::new(Vec::new()));
        let data = personal_song::tests::silence();
        let item = Entry::write(&mut tail,&data[..],"09. Север.flac".into(),data.len() as u64,&AtomicBool::new(false)).unwrap();
        finish(&mut tail,&[item]).unwrap();
        let raw = tail.0.into_inner();
        assert_eq!(u32_at(&raw,raw.len()-98),0x06064b50);
        assert_eq!(u32_at(&raw,raw.len()-42),0x07064b50);
        assert_eq!(u32_at(&raw,raw.len()-6),u32::MAX);
        if let Some(python) = std::env::var_os("ASIS_QA_PYTHON") {
            let script = r#"
import io, sys, zipfile
base = int(sys.argv[1])
class Tail(io.BytesIO):
    def seek(self, pos, whence=0):
        return base + super().seek(pos-base if whence==0 else pos, whence)
    def tell(self):
        return base + super().tell()
with zipfile.ZipFile(Tail(bytes.fromhex(sys.argv[2]))) as z:
    assert z.testzip() is None
    assert z.infolist()[0].header_offset == base
    assert z.read('09. Север.flac').startswith(b'fLaC')
    print('Python zipfile OK: ZIP64 offset over 4 GiB')
"#;
            let hex = raw.iter().map(|b|format!("{b:02x}")).collect::<String>();
            let status = std::process::Command::new(python).args(["-I","-B","-X","utf8","-c",script])
                .arg(BASE.to_string()).arg(hex).status().unwrap();
            assert!(status.success());
        }
    }

    #[test]
    fn synthetic_album_roundtrip() {
        let dir = std::env::temp_dir().join(format!("asis-zip-{}",personal_song::nonce().unwrap()));
        fs::create_dir(&dir).unwrap();
        let audio = personal_song::tests::silence();
        let source = dir.join("source.flac");
        fs::write(&source,&audio).unwrap();
        let track = Track { id:"123".into(),artists:"Север".into(),title:"Звёзды 🎵".into(),
            cover:Some("local:private".into()),..Default::default() };
        let unavailable = Track { id:"456".into(),unavailable:true,..track.clone() };
        let missing = Track { id:"789".into(),..track.clone() };
        let mut seen = Vec::new();
        let result = assemble("Музыка",vec![track.clone(),unavailable,track,missing],&dir,&AtomicBool::new(false),
            |i,n| seen.push((i,n)),|t,temp| {
                assert!(t.cover.is_none());
                if t.id=="789" { return Err(()); }
                assert_eq!(t.id,"123");
                let path = temp.join("из каталога.flac");
                fs::write(&path,&audio).unwrap();
                Ok(path)
            }).unwrap();
        assert_eq!(seen,[(1,4),(2,4),(3,4),(4,4)]);
        assert_eq!(result.skipped,[2,4]);
        assert_eq!(result.saved,2);
        assert_eq!(fs::read_dir(&dir).unwrap().count(),2);
        if let Some(python) = std::env::var_os("ASIS_QA_PYTHON") {
            let script = r#"
import sys, pathlib, zipfile
src = pathlib.Path(sys.argv[2]).read_bytes()
with zipfile.ZipFile(sys.argv[1]) as z:
    assert z.testzip() is None
    assert z.namelist() == [f'{n:02}. Север - Звёзды 🎵.flac' for n in (1, 3)]
    assert all(z.read(entry) == src for entry in z.infolist())
    print('Python zipfile OK: names, CRC, audio, order, duplicates, skipped tracks')
"#;
            let status = std::process::Command::new(python).args(["-I","-B","-X","utf8","-c",script])
                .arg(&result.path).arg(&source).status().unwrap();
            assert!(status.success());
        }
        fs::remove_file(result.path).unwrap();
        fs::remove_file(source).unwrap();
        fs::remove_dir(dir).unwrap();
    }

    #[test]
    fn truncated_audio_or_cancel_cannot_finalize_an_entry() {
        let mut zip = Cursor::new(Vec::new());
        assert!(Entry::write(&mut zip,io::empty(),"a.mp3".into(),9,&AtomicBool::new(false)).is_err());
        assert!(Entry::write(&mut zip,io::repeat(1),"b.mp3".into(),9,&AtomicBool::new(true)).is_err());
    }
}
