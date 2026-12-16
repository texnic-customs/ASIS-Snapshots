//! Local, opt-in folder import. A scan is read-only. Copies only enter the current
//! account after preview, and a changed file never gets another file's metadata.
use super::*;
use std::collections::{BTreeSet, HashMap};
use std::sync::atomic::{AtomicBool, Ordering};

const MAX_SONGS: usize = 5_000;
const MAX_ENTRIES: usize = 100_000;

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
struct Quality {
    lossless: bool,
    bits: u32,
    rate: u32,
    kbps: u64,
}

impl Quality {
    fn of(a: &Audio) -> Self {
        Self::new(a.codec,a.bits,a.rate,a.bytes,a.duration)
    }

    fn new(codec: &str, bits: u32, rate: u32, bytes: u64, duration: Duration) -> Self {
        let lossless = matches!(codec, "flac" | "flac-mp4");
        // Compare linear PCM resolution on FLAC and approximate stream rate
        // on lossy tracks. A larger lossless file by itself is not better.
        Self {
            lossless, bits: if lossless { bits } else { 0 },
            rate: if lossless { rate } else { 0 },
            kbps: if lossless { 0 } else { bytes.saturating_mul(8) / (duration.as_millis() as u64).max(1) },
        }
    }

    fn label(self, codec: &str) -> String {
        if self.lossless {
            if self.bits > 0 && self.rate > 0 { format!("FLAC · {} бит · {} Гц", self.bits, self.rate) }
            else { "FLAC".into() }
        } else {
            let label = if codec == "mp3" { "MP3" } else { "AAC" };
            format!("{label} · ≈{} кбит/с", self.kbps)
        }
    }
}

#[derive(Clone)]
pub(crate) struct Item {
    path: PathBuf,
    hash: [u8;32],
    quality: Quality,
    pub id: Option<String>,
    pub artist: String,
    pub title: String,
    pub format: String,
    pub duration: Duration,
    pub duplicate: bool,
    pub best: bool,
    pub selected: bool,
}

impl Item {
    fn inspect(path: PathBuf, old: Option<&Track>, stop: &AtomicBool) -> Option<Self> {
        let audio = inspect(&path).ok()?;
        let hash = fingerprint(&path, stop)?;
        let quality = Quality::of(&audio);
        let (artist, title) = if let Some(track) = old {
            (track.artists.clone(), track.title.clone())
        } else {
            (if audio.artist.trim().is_empty() { "Неизвестный исполнитель".to_string() } else { audio.artist }, audio.title)
        };
        if title.is_empty() { return None; }
        Some(Self { path, hash, quality, id: old.map(|t| t.id.clone()), artist, title,
            format: quality.label(audio.codec), duration: audio.duration, duplicate: false, best: false, selected: false })
    }

    fn draft(&self) -> Result<Draft,String> {
        let audio = inspect_details(&self.path, true)?;
        // Prefer a timed LRC to plain embedded lyrics. Only consume files
        // named after this song or a standard album cover in its directory.
        let lyrics = text(&self.path.with_extension("lrc")).ok()
            .or_else(|| (!audio.lyrics.is_empty()).then_some(audio.lyrics))
            .or_else(|| text(&self.path.with_extension("txt")).ok()).unwrap_or_default();
        let cover = audio.cover.or_else(|| ["jpg","jpeg","png","webp"].iter()
            .find_map(|ext| picture(&self.path.with_extension(ext)).ok()))
            .or_else(|| ["cover.jpg","cover.png","folder.jpg","folder.png","cover.webp"].iter()
                .find_map(|name| picture(&self.path.with_file_name(name)).ok()));
        Ok(Draft { title: self.title.clone(), artist: self.artist.clone(), audio: Some(self.path.clone()),
            lyrics, cover, ..Draft::default() })
    }
}

pub(super) fn fingerprint(path: &Path, stop: &AtomicBool) -> Option<[u8;32]> {
    if !regular(path) { return None; }
    let mut file = File::open(path).ok()?;
    let len = file.metadata().ok()?.len();
    if !(1..=MAX_AUDIO).contains(&len) { return None; }
    let mut data = vec![0u8; 128 * 1024];
    let mut hash = Sha256::new();
    let mut read = 0;
    while !stop.load(Ordering::Relaxed) {
        let n = file.read(&mut data).ok()?;
        if n == 0 { return (read == len).then(|| hash.finalize().into()); }
        read += n as u64;
        if read > len { return None; }
        hash.update(&data[..n]);
    }
    None
}

#[derive(Default, Clone)]
pub(crate) struct Report {
    pub items: Vec<Item>,
    pub failed: usize,
    pub copies: usize,
    pub groups: usize,
    pub limited: bool,
    pub review: bool,
}

fn normal(s: &str) -> String {
    // Don't erase qualifiers like "live", "remix" or "instrumental".
    s.to_lowercase().split_whitespace().collect::<Vec<_>>().join(" ")
}

// Keep the newest slot of each recording for its highest-quality variant.
// Other songs keep their relative positions and every other version stays playable.
pub(super) fn prefer_quality(tracks: &mut [Record]) {
    let mut anchors = HashMap::<(String,String,u64), (usize,Duration,Quality)>::new();
    for i in 0..tracks.len() {
        let item = &tracks[i];
        let duration = item.track.duration;
        let quality = Quality::new(&item.codec,item.bits,item.rate,item.bytes,duration);
        let mut key = (normal(&item.track.artists),normal(&item.track.title),duration.as_secs());
        let mut matched = false;
        for sec in duration.as_secs().saturating_sub(2)..=duration.as_secs()+2 {
            key.2 = sec;
            if let Some((pos,first,best)) = anchors.get_mut(&key) {
                if first.abs_diff(duration) <= Duration::from_secs(2) {
                    if quality > *best { tracks.swap(i,*pos); *best = quality; }
                    matched = true;
                    break;
                }
            }
        }
        if !matched {
            key.2 = duration.as_secs();
            anchors.insert(key,(i,duration,quality));
        }
    }
}

fn group(rows: Vec<Item>, report: &mut Report) {
    let mut hashes = HashMap::new();
    let mut titles = HashMap::<(String,String,u64),usize>::new();
    let mut groups = Vec::<Vec<Item>>::new();
    for row in rows {
        let key = (normal(&row.artist), normal(&row.title), row.duration.as_secs());
        let exact = hashes.get(&row.hash).copied();
        if exact.is_some() && row.id.is_none() {
            report.copies += 1;
            continue;
        }
        let found = exact.or_else(|| {
            let mut k = key.clone();
            (key.2.saturating_sub(2)..=key.2+2).find_map(|sec| {
                k.2 = sec;
                let i = *titles.get(&k)?;
                (groups[i][0].duration.abs_diff(row.duration) <= Duration::from_secs(2)).then_some(i)
            })
        });
        let i = found.unwrap_or_else(|| {
            let i = groups.len();
            titles.insert(key, i);
            groups.push(Vec::new());
            i
        });
        hashes.insert(row.hash, i);
        groups[i].push(row);
    }
    for mut group in groups {
        let duplicate = group.len() > 1;
        if report.review && !duplicate { continue; }
        if !report.review && group.iter().all(|i| i.id.is_some()) { continue; }
        if duplicate { report.groups += 1; }
        group.sort_by_key(|row| std::cmp::Reverse((row.quality, row.id.is_some())));
        for (i, mut row) in group.into_iter().enumerate() {
            row.duplicate = duplicate;
            row.best = i == 0;
            row.selected = row.best && row.id.is_none();
            report.items.push(row);
        }
    }
}

fn collect(root: &Path, mut paths: Vec<PathBuf>, report: &mut Report, stop: &AtomicBool) -> BTreeSet<PathBuf> {
    let private = fs::canonicalize(root).ok();
    let mut songs = BTreeSet::new();
    let mut dirs = HashSet::new();
    let mut count = paths.len();
    while let Some(path) = paths.pop() {
        if stop.load(Ordering::Relaxed) { break; }
        if songs.len() >= MAX_SONGS || count > MAX_ENTRIES { report.limited = true; break; }
        let Ok(meta) = fs::symlink_metadata(&path) else { report.failed += 1; continue; };
        if reparse(&meta) { continue; }
        if meta.is_dir() {
            let Ok(key) = fs::canonicalize(&path) else { report.failed += 1; continue; };
            if private.as_ref().is_some_and(|p| key.starts_with(p)) || !dirs.insert(key) { continue; }
            let Ok(entries) = fs::read_dir(&path) else { report.failed += 1; continue; };
            for entry in entries {
                count += 1;
                if count > MAX_ENTRIES { report.limited = true; break; }
                if let Ok(e) = entry { paths.push(e.path()); }
                else { report.failed += 1; }
            }
        } else if meta.is_file() && matches!(extension(&path).as_str(), "mp3" | "flac" | "aac" | "m4a") {
            if private.as_ref().is_some_and(|p| fs::canonicalize(&path).map_or(true, |s| s.starts_with(p))) { continue; }
            songs.insert(path);
        }
    }
    songs
}

pub(crate) fn scan_files(uid: &str, paths: Vec<PathBuf>, stop: &AtomicBool, mut progress: impl FnMut(usize,usize)) -> Report {
    let root = api::data_dir();
    let mut report = Report { review: paths.is_empty(), ..Default::default() };
    let files = collect(&root, paths, &mut report, stop);
    if !report.review && files.is_empty() { return report; }
    let (library, _) = scan(&root,uid);
    let total = library.len() + files.len();
    let mut rows = Vec::new();
    let known = library.iter().map(|t| (lookup(&root,uid,&t.id).map(|r| r.file), Some(t)));
    let incoming = files.into_iter().map(|p| (Some(p), None));
    for (i,(path,track)) in known.chain(incoming).enumerate() {
        if stop.load(Ordering::Relaxed) { break; }
        progress(i+1,total);
        if let Some(row) = path.and_then(|p| Item::inspect(p,track,stop)) { rows.push(row); }
        else { report.failed += 1; }
    }
    group(rows, &mut report);
    report
}

pub(crate) fn import(uid: &str, rows: Vec<Item>, stop: &AtomicBool, mut progress: impl FnMut(usize,usize)) -> (usize,usize) {
    let root = api::data_dir();
    let (mut saved,mut failed) = (0,0);
    let total = rows.len();
    for (i,row) in rows.into_iter().enumerate() {
        if stop.load(Ordering::Relaxed) { break; }
        if row.id.is_some() || !row.selected { continue; }
        progress(i+1,total);
        match row.draft().and_then(|draft| save_checked_at(&root,uid,draft,Some(row.hash))) {
            Ok(_) => saved += 1,
            Err(_) => failed += 1,
        }
    }
    (saved,failed)
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::tests::silence;

    fn row(tag:u8,codec:&str,duration:u64,bytes:u64) -> Item {
        Item {
            hash:[tag;32], path:PathBuf::new(), quality:Quality::new(codec,16,44100,bytes,Duration::from_secs(duration)),
            id:None,artist:"Север".into(),title:" Звёзды ".into(),format:codec.into(),
            duration:Duration::from_secs(duration),duplicate:false,best:false,selected:false,
        }
    }

    #[test]
    fn exact_copies_skipped_better_editions_selected_originals_remain() {
        let mut old = row(1,"mp3",120,2_000_000);
        old.id = Some("old".into());
        let mut renamed = row(1,"mp3",120,2_000_000);
        renamed.title = "Другое имя".into();
        let mut high = row(2,"flac",121,18_000_000);
        high.artist = "север".into();
        let low = row(3,"mp3",119,5_000_000);
        let mut live = row(4,"mp3",120,1_000_000);
        live.title.push_str("(Live)");
        let extended = row(5,"flac",175,19_000_000);
        let mut report = Report::default();
        group(vec![old,renamed,high,low,live,extended],&mut report);
        assert_eq!((report.copies,report.groups,report.items.len()),(1,1,5));
        assert_eq!(report.items.iter().filter(|v|v.selected).map(|v|v.hash[0]).collect::<Vec<_>>(),[2,4,5]);
        assert!(report.items.iter().any(|v|v.id.is_some() && !v.selected));
    }

    #[test]
    fn duplicate_review_keeps_every_existing_copy_with_no_automatic_action() {
        let mut rows = vec![row(1,"mp3",100,1_000_000),row(2,"mp3",100,4_000_000),row(2,"mp3",100,4_000_000)];
        for (i,r) in rows.iter_mut().enumerate() { r.id = Some(i.to_string()); }
        let mut report = Report { review:true,..Default::default() };
        group(rows,&mut report);
        assert_eq!(report.items.len(),3);
        assert_eq!(report.items[0].hash,[2;32]);
        assert!(!report.items.iter().any(|v|v.selected));
    }

    #[test]
    fn recursive_scan_cover_lyrics_and_changed_input_are_local() {
        let dir = std::env::temp_dir().join(format!("asis-import-{}",nonce().unwrap()));
        let root = dir.join("ASIS");
        let nested = dir.join("Музыка");
        fs::create_dir_all(&nested).unwrap();
        fs::create_dir(&root).unwrap();
        let source = nested.join("Море - Ночь.FLAC");
        fs::write(&source,silence()).unwrap();
        fs::write(root.join("private.flac"),silence()).unwrap();
        fs::write(source.with_extension("lrc"),"[00:00.15]Свет").unwrap();
        fs::write(source.with_extension("txt"),"Запасной").unwrap();
        DynamicImage::new_rgb8(24,16).save(nested.join("cover.png")).unwrap();
        let stop = AtomicBool::new(false);
        let result = collect(&root,vec![dir.clone(),source.clone()],&mut Report::default(),&stop);
        assert_eq!(result.len(),1);
        let item = Item::inspect(result.into_iter().next().unwrap(),None,&stop).unwrap();
        let draft = item.draft().unwrap();
        assert_eq!((&*draft.artist,&*draft.title),("Море","Ночь"));
        assert!(draft.lyrics.contains("Свет"));
        assert_eq!(image::guess_format(draft.cover.as_ref().unwrap()).unwrap(),ImageFormat::Jpeg);
        let track = save_checked_at(&root,"A",draft.clone(),Some(item.hash)).unwrap();
        assert!(open_at(&root,"B",&track.id).is_err());
        assert_eq!(open_at(&root,"A",&track.id).unwrap().lyrics,draft.lyrics);
        fs::write(&source,b"changed").unwrap();
        assert!(save_checked_at(&root,"A",draft,Some(item.hash)).is_err());
        assert_eq!(scan(&root,"A").0.len(),1);
        assert_eq!(fs::read(&source).unwrap(),b"changed");
        stop.store(true,Ordering::Relaxed);
        assert!(fingerprint(&source,&stop).is_none());
        assert!(collect(&root,vec![nested],&mut Report::default(),&stop).is_empty());
        // Single-use randomized test folder, generated above.
        fs::remove_dir_all(dir).unwrap();
    }
}
