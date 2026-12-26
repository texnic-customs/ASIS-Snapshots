//! Public catalogue. The server signs UTF-8 bytes with P-256. Never trust a URL in JSON.
use crate::audio_pin::Pin;
use ring::signature::{UnparsedPublicKey, ECDSA_P256_SHA256_FIXED};
use serde_json::Value;
use std::{
    collections::HashMap,
    sync::{LazyLock, RwLock},
    time::Duration,
};
pub const PREFIX:&str="https://github.com/texnic-customs/ASIS-Library/releases/download/audio-";
fn asset_name(url:&str)->Option<&str>{
    let (n,name)=url.strip_prefix(PREFIX)?.split_once('/')?;
    if !number(n,6){return None}
    Some(name)
}
fn part(row:&serde_json::Value,key:&str)->Option<u64>{
    if row[key].is_null(){Some(1)} else {row[key].as_u64().filter(|n|(1..=999999).contains(n))}
}
#[cfg(test)]
pub const BASE: &str = "https://github.com/texnic-customs/ASIS-Library/releases/download/audio-1/";
const FEED: &str = "https://asis-music.pages.dev/api/library?format=2";
const RAW: &str = "https://raw.githubusercontent.com/texnic-customs/ASIS-Library/main/index.json";
#[derive(Clone)]
pub struct Item {
    pub album: String,
    pub artist: String,
    pub artist_id:String,
    pub artists:Vec<(String,String)>,
    pub disc:usize,
    pub position:usize,
    pub title: String,
    pub release: String,
    pub cover: Option<String>,
    pub ms: u64,
    pub url: String,
    pub pin: Pin,
}
#[derive(Default)]
struct Library {
    version: u64,
    tracks: HashMap<String, Item>,
    order: Vec<String>,
}
fn parse(raw: &str) -> Option<Library> {
    if raw.len() > 32_000_000 {
        return None;
    }
    let envelope: Value = serde_json::from_str(raw).ok()?;
    let body = envelope["body"].as_str()?;
    if body.len()>1_000_000 { return None }
    let sig = envelope["sig"].as_str()?;
    if sig.len() != 128 || !sig.is_ascii() {
        return None;
    }
    let mut bytes = [0u8; 64];
    for (i, b) in bytes.iter_mut().enumerate() {
        *b = u8::from_str_radix(&sig[2 * i..2 * i + 2], 16).ok()?
    }
    UnparsedPublicKey::new(
        &ECDSA_P256_SHA256_FIXED,
        &include_bytes!("../assets/library210.pub")[26..],
    )
    .verify(body.as_bytes(), &bytes)
    .ok()?;
    let data: Value = serde_json::from_str(body).ok()?;
    unpack(data,&envelope["packed"]).and_then(|v|contents(&v))
}

fn unpack(mut data:Value,packed:&Value)->Option<Value>{
    let Some(list)=data.get("shards") else {return Some(data)};
    let hashes=list.as_array()?.clone();
    let parts=packed.as_array()?;
    if hashes.len()>36 || parts.len()!=hashes.len(){return None}
    for (hash,part) in hashes.iter().zip(parts){
        let s=part.as_str()?;
        if s.len()>700_000 || hash.as_str()?!=checksum(s.as_bytes()) {return None}
        let mut rows:Value=serde_json::from_str(s).ok()?;
        for kind in ["tracks","singles"]{
            let target=data.as_object_mut()?.entry(kind).or_insert_with(||Value::Array(vec![])).as_array_mut()?;
            target.append(rows[kind].as_array_mut()?);
        }
    }
    Some(data)
}

pub(crate) fn number(s: &str, max: usize) -> bool {
    (1..=max).contains(&s.len()) && !s.starts_with('0') && s.bytes().all(|c| c.is_ascii_digit())
}
pub(crate) fn digest(s: &str) -> bool {
    s.len() == 64
        && s.bytes()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
}
pub(crate) fn album_cover(album: &str, raw: &str) -> Option<String> {
    let s = raw
        .strip_prefix("https://")
        .or_else(|| raw.strip_prefix("//"))
        .unwrap_or(raw);
    let [host, "get-music-content", dir, file, "%%"]: [&str; 5] =
        s.split('/').collect::<Vec<_>>().try_into().ok()?
    else {
        return None;
    };
    if !matches!(
        host,
        "music-avatars.music.yandex.net" | "avatars.yandex.net"
    ) || !number(album, 9)
    {
        return None;
    }
    let (key, suffix) = file.split_once(".a.")?;
    let (id, version) = suffix.split_once('-')?;
    (id == album
        && !key.is_empty()
        && key
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
        && [dir, version]
            .iter()
            .all(|n| !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit())))
    .then(|| s.to_owned())
}
pub(crate) fn picture_hash(url: &str) -> Option<&str> {
    let hash = asset_name(url)?
        .strip_prefix("cover-")?
        .strip_suffix(".jpg")?;
    digest(hash).then_some(hash)
}
pub(crate) fn checksum(bytes: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    Sha256::digest(bytes)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}
fn legacy_cover(album: &str) -> Option<String> {
    let path = match album {
        "26642964" => "9837803/eb558b41.a.26642964-1",
        "41355581" => "17674835/6741de7c.a.41355581-1",
        "28026987" => "17655650/fe410a6f.a.28026987-4",
        _ => return None,
    };
    Some(format!(
        "music-avatars.music.yandex.net/get-music-content/{path}/%%"
    ))
}
fn clean(raw: &str, limit: usize) -> String {
    raw.trim()
        .chars()
        .filter(|c| !c.is_control())
        .take(limit)
        .collect()
}
pub(crate) fn credits(raw:&[(String,String)])->Option<Vec<(String,String)>> {
    if !(1..=8).contains(&raw.len()){return None}
    let mut list=Vec::<(String,String)>::new();
    for (name,id) in raw{
        let (name,id)=(name.trim(),id.trim());
        if name.is_empty() || name.chars().any(|c|c.is_control()) || name.encode_utf16().count()>80
            || (!id.is_empty() && !number(id,10)) || list.iter().any(|(n,v)|v==id && (!id.is_empty() || n==name)){return None}
        list.push((name.to_owned(),id.to_owned()));
    }
    (credit_title(&list).encode_utf16().count()<=180).then_some(list)
}
pub(crate) fn credit_title(list:&[(String,String)])->String{
    list.iter().map(|(name,_)|name.as_str()).collect::<Vec<_>>().join(", ")
}
pub(crate) fn credit_json(list:&[(String,String)])->Value{
    Value::Array(list.iter().map(|(name,id)|serde_json::json!({"id":id,"name":name})).collect())
}
pub(crate) fn read_credits(value:&Value)->Option<Vec<(String,String)>> {
    let list=value.as_array()?;
    if list.len()>8{return None}
    let pairs=list.iter().map(|v|Some((v["name"].as_str()?.to_owned(),v["id"].as_str()?.to_owned())))
        .collect::<Option<Vec<_>>>()?;
    credits(&pairs)
}
fn contents(data: &Value) -> Option<Library> {
    let mut lib = Library {
        version: data["version"].as_u64()?,
        ..Default::default()
    };
    let singles = match data.get("singles") {
        None => &[][..],
        Some(rows) => rows.as_array()?.as_slice(),
    };
    for (single, row) in data["tracks"]
        .as_array()?
        .iter()
        .map(|r| (false, r))
        .chain(singles.iter().map(|r| (true, r)))
    {
        let id = row["id"].as_str()?;
        let album = row["album"].as_str()?;
        let hash = row["hash"].as_str()?;
        let ext = row["ext"].as_str()?;
        let bytes = row["bytes"].as_u64()?;
        let ms = row["ms"].as_u64()?;
        if !number(id, 10)
            || !(if single {
                album == "0"
            } else {
                number(album, 9)
            })
            || !digest(hash)
            || !matches!(ext, "mp3" | "flac")
            || !(1024..=64 * 1024 * 1024).contains(&bytes)
            || !(1000..43200000).contains(&ms)
        {
            return None;
        }
        let audio_part=part(row,"part")?;
        let picture_part=part(row,"picturePart")?;
        let picture = row["picture"]
            .as_str()
            .filter(|h| digest(h))
            .map(|h| format!("{PREFIX}{picture_part}/cover-{h}.jpg"));
        let (artist, song) = row["title"]
            .as_str()
            .unwrap_or_default()
            .split_once(" · ")
            .unwrap_or_default();
        let artists=read_credits(&row["artists"]).unwrap_or_default();
        let mut entry = Item {
            artist_id:artists.first().map(|v|v.1.clone()).unwrap_or_else(||
                row["artistId"].as_str().filter(|s|number(s,10)).unwrap_or_default().into()),
            artists,
            disc:row["disc"].as_u64().filter(|v|*v<=99).unwrap_or_default() as usize,
            position:row["position"].as_u64().filter(|v|*v<=999).unwrap_or_default() as usize,
            album: album.into(),
            ms,
            artist: clean(
                row["artist"]
                    .as_str()
                    .filter(|s| !s.trim().is_empty())
                    .unwrap_or(artist),
                180,
            ),
            title: clean(
                row["song"]
                    .as_str()
                    .filter(|s| !s.trim().is_empty())
                    .unwrap_or(song),
                160,
            ),
            release: clean(row["release"].as_str().unwrap_or_default(), 180),
            cover: picture
                .or_else(|| row["cover"].as_str().and_then(|s| album_cover(album, s)))
                .or_else(|| legacy_cover(album)),
            url: format!("{PREFIX}{audio_part}/{id}-{hash}.{ext}"),
            pin: Pin {
                id: id.into(),
                hash: hash.into(),
                bytes,
            },
        };
        if !entry.artists.is_empty(){entry.artist=credit_title(&entry.artists);}
        if lib.tracks.insert(id.into(), entry).is_some() {
            return None;
        }
        lib.order.push(id.to_owned());
    }
    Some(lib)
}
static LIB: LazyLock<RwLock<Library>> = LazyLock::new(|| {
    RwLock::new(parse(include_str!("../assets/asis-library.json")).unwrap_or_default())
});
pub fn matches_edition(id: &str, album: Option<&str>) -> bool {
    LIB.read().is_ok_and(|lib| lib.tracks.get(id)
        .is_some_and(|item| album.is_none_or(|value| value == item.album)))
}
pub fn item(id: &str) -> Option<Item> {
    LIB.read().ok()?.tracks.get(id).cloned()
}
fn duplicate_in(lib: &Library, title: &str, artist: &str, hash: &str) -> Option<(String, bool)> {
    let title = title.trim().to_lowercase();
    let artist = artist.trim().to_lowercase();
    let mut similar = None;
    for (id, item) in &lib.tracks {
        if !hash.is_empty() && item.pin.hash == hash {
            return Some((id.clone(), true));
        }
        if !artist.is_empty() && !title.is_empty() && item.title.trim().to_lowercase() == title
            && item.artist.trim().to_lowercase() == artist {
            similar = Some((id.clone(), false));
        }
    }
    similar
}
pub(crate) fn duplicate(title: &str, artist: &str, hash: &str) -> Option<(String, bool)> {
    let lib = LIB.read().ok()?;
    duplicate_in(&lib, title, artist, hash)
}
pub(crate) fn at_version(id:&str,version:u64)->Option<Item>{
    let lib=LIB.read().ok()?;
    if lib.version!=version{return None}
    lib.tracks.get(id).cloned()
}
pub fn pin(url: &str) -> Option<Pin> {
    let id = asset_name(url)?.split_once('-')?.0;
    item(id).filter(|i| i.url == url).map(|i| i.pin)
}
fn accept(raw: &str) -> bool {
    let Some(next) = parse(raw) else { return false };
    apply(next)
}
fn apply(next:Library)->bool {
    let mut lock = LIB.write().unwrap();
    if next.version <= lock.version {
        return false;
    }
    *lock = next;
    drop(lock);
    crate::uncensor::library_changed();
    true
}
fn cache() -> std::path::PathBuf {
    crate::api::data_dir().join("library-v1.json")
}

pub(crate) fn refresh() -> Option<u64> {
    static FETCH: std::sync::Mutex<()> = std::sync::Mutex::new(());
    let _guard = FETCH.lock().ok()?;
    let client: ureq::Agent = ureq::Agent::config_builder()
        .https_only(true)
        .max_redirects(0)
        .timeout_global(Some(Duration::from_secs(8)))
        .build()
        .into();
    let feed=format!("{FEED}&since={}",LIB.read().ok()?.version);
    for uri in [feed.as_str(), RAW] {
        let Ok(mut res) = client.get(uri).call() else {
            continue;
        };
        if res.status().as_u16()==204 {return Some(LIB.read().ok()?.version)}
        let Ok(raw) = res
            .body_mut()
            .with_config()
            .limit(32_000_000)
            .read_to_string()
        else {
            continue;
        };
        let Some(lib) = parse(&raw) else { continue };
        if lib.version < LIB.read().ok()?.version {
            continue;
        }
        let version=lib.version;
        if apply(lib) {
            let path = cache();
            let tmp = path.with_extension("download");
            if std::fs::write(&tmp, raw).is_ok() {
                let _ = std::fs::rename(tmp, &path);
            }
        }
        return Some(version);
    }
    None
}
pub fn start() {
    if let Ok(data) = std::fs::read_to_string(cache()) {
        accept(&data);
    }
    std::thread::spawn(|| loop {
        refresh();
        std::thread::sleep(Duration::from_secs(60));
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn authentic_only() {
        let raw = include_str!("../assets/asis-library.json");
        let lib = parse(raw).unwrap();
        let e = &lib.tracks["143970958"];
        assert_eq!(e.album, "38638490");
        assert_eq!(e.ms, 117000);
        assert!(pin(&e.url).is_some());
        assert!(pin(&(e.url.clone() + "?x")).is_none());
        assert!(parse(&raw.replace("117000", "117001")).is_none());
        assert!(!accept(raw));
    }
}

// IDs above 9_000_000_000 are local to the ASIS catalogue, not Yandex tracks.
pub(crate) const NOW: &str = "9999211001";
fn metadata(id: &str, album: &str, ms: u64) -> Option<Value> {
    let (title, release, artists, year) = match (id, album) {
        (NOW, "26642964") => (
            "СЕЙЧАС",
            "IN MY DNA",
            serde_json::json!([{"id":10213190,"name":"NEWLIGHTCHILD"}]),
            2023,
        ),
        ("132069094", "41355581") => (
            "4 am in London",
            "4 am in London",
            serde_json::json!([{"id":4841426,"name":"T-Fest"}]),
            2024,
        ),
        ("118841478", "28026987") => (
            "na Circus",
            "Cristoforo Colombo",
            serde_json::json!([{"id":12666124,"name":"FRIENDLY THUG 52 NGG"},{"id":3246342,"name":"Скриптонит"}]),
            2023,
        ),
        _ => return None,
    };
    let value = serde_json::json!({"id":id,"title":title,"durationMs":ms,"year":year,"contentWarning":"explicit","artists":artists,
        "albums":[{"id":album.parse::<u64>().ok()?,"title":release}]});
    Some(value)
}

impl Item {
    fn value(&self) -> Option<Value> {
        let id = self.pin.id.as_str();
        let mut v = if let Some(seed) = metadata(id, &self.album, self.ms) {
            seed
        } else {
            if self.title.is_empty() || self.artist.is_empty() {
                return None;
            }
            let artists = self
                .artist
                .split(", ")
                .map(|name| serde_json::json!({"name":name}))
                .collect::<Vec<_>>();
            let mut v = serde_json::json!({"id":id,"title":self.title,"durationMs":self.ms,"artists":artists});
            if self.album != "0" {
                v["albums"] = serde_json::json!([{"id":self.album.parse::<u64>().ok()?,"title":self.release}]);
            }
            v
        };
        if !self.artists.is_empty(){
            v["artists"]=credit_json(&self.artists);
            if !self.title.is_empty(){v["title"]=self.title.clone().into();}
        }else if !self.artist_id.is_empty() && v["artists"][0].is_object() {v["artists"][0]["id"]=self.artist_id.clone().into();}
        if !self.release.is_empty() && self.album != "0" {
            v["albums"][0]["title"] = self.release.clone().into()
        }
        if let Some(cover) = &self.cover {
            v["coverUri"] = cover.clone().into();
        }
        Some(v)
    }
    fn active(&self) -> bool {
        crate::uncensor::canonical_audio_url(&self.pin.id).as_deref() == Some(&self.url)
    }
}
pub(crate) fn song(id: &str) -> Option<Value> {
    item(id).filter(Item::active)?.value()
}
pub(crate) fn enrich(track: &mut crate::api::Track) {
    let Some(entry) = item(&track.id).filter(Item::active) else {
        return;
    };
    if track.album.as_deref().is_some_and(|id| id != entry.album) {
        return;
    }
    if !entry.artists.is_empty(){
        track.artist_list=entry.artists.clone();
        track.artists=entry.artist.clone();
        if !entry.title.is_empty(){track.title=entry.title.clone();}
    }
    if entry.album != "0" {
        track.album = Some(entry.album.clone());
        if track.album_title.is_empty() {
            track.album_title = entry.release.clone();
        }
    }
    if let Some(art) = entry.cover {
        if track.cover.is_none()
            || (picture_hash(&art).is_some()
                && !track
                    .cover
                    .as_deref()
                    .is_some_and(|s| s.starts_with(crate::uncensor::LOCAL)))
        {
            track.cover = Some(art);
        }
    }
}
fn ids_where(mut keep: impl FnMut(&Item) -> bool) -> Vec<String> {
    let lib = LIB.read().unwrap();
    lib.order
        .iter()
        .filter(|id| keep(&lib.tracks[*id]))
        .cloned()
        .collect()
}
pub(crate) fn for_artist(id:&str) -> (Vec<String>,Vec<String>) {
    if id.is_empty(){return (vec![],vec![])}
    let ids=ids_where(|t|t.artist_id==id || t.artists.iter().any(|a|a.1==id))
        .into_iter().filter(|k|song(k).is_some()).collect::<Vec<_>>();
    let mut albums=Vec::new();
    for k in &ids {
        if let Some(t)=item(k) { if t.album!="0" && !albums.contains(&t.album){albums.push(t.album)} }
    }
    (ids,albums)
}
fn same(a: &crate::api::Track, b: &crate::api::Track) -> bool {
    a.id == b.id
        || (key(&a.title) == key(&b.title)
            && key(&a.artists) == key(&b.artists)
            && !key(&a.title).is_empty())
}
fn place(volumes:&mut Vec<usize>,len:usize,disc:usize,pos:usize)->usize{
    if volumes.is_empty() || volumes.iter().sum::<usize>()!=len{*volumes=vec![len];}
    let disc=if disc==0{volumes.len()}else{disc.min(99)};
    if disc>volumes.len(){volumes.resize(disc,0);}
    let index=disc-1;
    let offset=if pos==0{volumes[index]}else{(pos-1).min(volumes[index])};
    volumes[index]+=1;
    volumes[..index].iter().sum::<usize>()+offset
}
fn remove_slot(volumes:&mut [usize],mut i:usize){
    for count in volumes{
        if i<*count{*count-=1;break}
        i-=*count;
    }
}
pub(crate) fn complete_album(album: &mut crate::api::Album, tracks: &mut Vec<crate::api::Track>) {
    if album.kind != crate::api::AlbumKind::Music || !number(&album.id, 9) {
        return;
    }
    let mut ids=ids_where(|i| i.album==album.id).into_iter().filter_map(|id|{
        let t=item(&id)?;
        Some((id,t.disc,t.position))
    }).collect::<Vec<_>>();
    ids.sort_by_key(|(_,disc,pos)|(if *disc==0{100}else{*disc},if *pos==0{1000}else{*pos}));
    for (id,disc,pos) in ids {
        if song(&id).is_none() {
            continue;
        }
        let Some(mut hit) = crate::api::catalog_track(&id) else {
            continue;
        };
        if hit.album.as_deref() != Some(&album.id) {
            continue;
        }
        if album.cover.is_none() {
            album.cover = hit.cover.clone();
        }
        if let Some(i) = tracks.iter().position(|t| t.id == id) {
            let existing=&mut tracks[i];
            if existing.album.as_deref() == Some(&album.id) || existing.album.is_none() {
                existing.album = Some(album.id.clone());
                existing.album_title = album.title.clone();
                existing.cover = existing
                    .cover
                    .take()
                    .or_else(|| album.cover.clone())
                    .or(hit.cover);
                enrich(existing);
                if disc>0 || pos>0{
                    let old=tracks.remove(i);
                    remove_slot(&mut album.volumes,i);
                    let target=place(&mut album.volumes,tracks.len(),disc,pos);
                    tracks.insert(target,old);
                }
            }
            continue;
        }
        if tracks.iter().any(|t| same(t, &hit)) {
            continue;
        }
        hit.album_title = album.title.clone();
        if hit.cover.as_deref().and_then(picture_hash).is_none() {
            hit.cover = album.cover.clone().or(hit.cover);
        }
        let target=place(&mut album.volumes,tracks.len(),disc,pos);
        tracks.insert(target,hit);
    }
}
fn key(text: &str) -> String {
    text.to_lowercase()
        .chars()
        .filter(|c| c.is_alphanumeric())
        .collect()
}
fn match_ids(query: &str) -> impl Iterator<Item = &'static str> {
    let q = key(query);
    [(NOW,"сейчас newlightchild ньюлайтчайлд newlightchildсейчас сейчасnewlightchild ньюлайтчайлдсейчас"),
     ("132069094","4aminlondon 4утравлондоне четыреутравлондоне tfest4aminlondon tfest4утравлондоне"),
     ("118841478","nacircus нациркус насиркус friendlythug52nggnacircus скриптонитnacircus")]
        .into_iter().filter_map(move |(id,aliases)| (q==id||aliases.split_whitespace().any(|alias|alias==q)).then_some(id))
}

fn search_ids(query: &str) -> Vec<String> {
    let q = key(query);
    if q.is_empty() {
        return Vec::new();
    }
    let mut ids = match_ids(query).map(str::to_string).collect::<Vec<_>>();
    for id in ids_where(|i| {
        let title = key(&i.title);
        let artist = key(&i.artist);
        q == i.pin.id
            || i.artists.iter().any(|(name,_)|key(name)==q || crate::song_match::matches(query,&i.title,name))
            || crate::song_match::matches(query,&i.title,&i.artist)
            || q == title
            || q == artist
            || q == format!("{artist}{title}")
            || q == format!("{title}{artist}")
    }) {
        if !ids.contains(&id) {
            ids.push(id);
        }
    }
    ids
}
pub(crate) fn matches(query: &str) -> bool {
    search_ids(query).iter().any(|id| song(id).is_some())
}
pub(crate) fn merge(query: &str, tracks: &mut Vec<crate::api::Track>) {
    for id in search_ids(query).into_iter().rev() {
        if song(&id).is_none() {
            continue;
        }
        let Some(hit) = crate::api::catalog_track(&id) else {
            continue;
        };
        if tracks.iter().any(|t| t.id != hit.id && same(t, &hit)) {
            continue;
        }
        let mut chosen = tracks
            .iter()
            .position(|t| t.id == id)
            .map(|i| tracks.remove(i))
            .unwrap_or(hit);
        enrich(&mut chosen);
        tracks.insert(0, chosen);
    }
}
#[cfg(test)]
mod search_tests {
    use super::*;
    #[test]
    fn shared_metadata_requires_signed_album() {
        for (q, id) in [
            ("Сейчас", NOW),
            ("new light child", NOW),
            ("4 утра в Лондоне", "132069094"),
            ("na circus", "118841478"),
        ] {
            assert_eq!(match_ids(q).next(), Some(id));
            let e = item(id).unwrap();
            assert!(metadata(id, &e.album, e.ms).is_some());
            assert!(metadata(id, "13", e.ms).is_none());
            assert!(pin(&e.url).is_some());
        }
        assert_eq!(match_ids("nobody").count(), 0);
        assert!(!crate::sharing::public_track_id(NOW));
    }
}

#[cfg(test)]
mod art_tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn duplicate_check_distinguishes_artists_and_audio() {
        let mut lib = Library::default();
        let mut item = item(NOW).unwrap();
        item.title = "Огонь".into();
        item.artist = "Река".into();
        let hash = item.pin.hash.clone();
        lib.tracks.insert(NOW.into(), item);
        assert_eq!(duplicate_in(&lib, " огонь ", "РЕКА", "different"), Some((NOW.into(), false)));
        assert_eq!(duplicate_in(&lib, "Огонь", "Другой", "different"), None);
        assert_eq!(duplicate_in(&lib, "Другое", "Другой", &hash), Some((NOW.into(), true)));
    }
    #[test]
    fn album_paths_require_the_exact_edition() {
        let path = legacy_cover("26642964").unwrap();
        assert_eq!(
            album_cover("26642964", &format!("https://{path}")),
            Some(path.clone())
        );
        for bad in [
            format!("{path}?x"),
            path.replace("net/", "net.attacker/"),
            path.replace("9837803", ".."),
            path.replace("26642964", "13"),
            path.replace("%%", "200x200"),
            format!("http://{path}"),
        ] {
            assert!(album_cover("26642964", &bad).is_none());
        }
        let url = format!("{BASE}cover-{}.jpg", "a".repeat(64));
        assert!(picture_hash(&url).is_some());
        assert!(picture_hash(&url.replace("github.com", "example.org")).is_none());
    }
    #[test]
    fn contributor_id_and_multi_disc_order_round_trip() {
        let rows=vec![("Альфа, Бета".into(),"17".into()),("Гамма".into(),"23".into()),("Гость".into(),String::new())];
        let credits_value=credit_json(&rows);
        assert_eq!(read_credits(&credits_value).unwrap(),rows);
        let mut dup=rows.clone();
        dup.push(("Дубль".into(),"17".into()));
        assert!(credits(&dup).is_none());
        dup[3].1.clear();
        assert_eq!(credits(&dup).unwrap().len(),4);
        dup[3].0="Гость".to_string();
        assert!(credits(&dup).is_none());
        assert!(credits(&[("a".into(),"origin".into())]).is_none());
        assert!(credits(&[("я".repeat(81),"1".into())]).is_none());
        let row=json!({"id":"88","album":"77","hash":"a".repeat(64),"bytes":2048,"ms":120000,
            "ext":"mp3","song":"Запись","artists":credits_value,"position":2,"disc":2,"release":"Сборник"});
        let lib=contents(&json!({"version":5,"tracks":[row]})).unwrap();
        let entry=&lib.tracks["88"];
        assert_eq!(entry.artist_id,"17");
        assert_eq!(entry.artist,"Альфа, Бета, Гамма, Гость");
        assert_eq!(entry.value().unwrap()["artists"],credits_value);
        let mut counts=vec![3,4];
        assert_eq!(place(&mut counts,7,entry.disc,entry.position),4);
        assert_eq!(counts,[3,5]);
        remove_slot(&mut counts,4);
        assert_eq!(counts,[3,4]);
        assert_eq!(place(&mut counts,7,0,0),7);
        assert_eq!(place(&mut counts,8,1,1),0);
        assert_eq!(place(&mut counts,9,3,1),9);
        assert_eq!(counts,[4,5,1]);
    }

    #[test]
    fn metadata_and_singles_are_separate_and_unique() {
        let picture = "b".repeat(64);
        let mut row = json!({"id":"88","album":"0","hash":"a".repeat(64),"bytes":2048,"ms":120000,"ext":"mp3","song":"Запись","artist":"Группа","picture":picture,"cover":"file:///bad"});
        let mut body = json!({"version":5,"tracks":[],"singles":[row]});
        let v = contents(&body).unwrap().tracks["88"].value().unwrap();
        assert_eq!(v["title"], "Запись");
        assert!(v.get("albums").is_none());
        assert_eq!(
            picture_hash(v["coverUri"].as_str().unwrap()),
            Some(picture.as_str())
        );
        row["album"] = "70".into();
        row["release"] = "Выпуск".into();
        row["picture"] = "../bad".into();
        body["tracks"] = json!([row]);
        assert!(contents(&body).is_none());
        body["singles"] = json!([]);
        let album = contents(&body).unwrap().tracks["88"].value().unwrap();
        assert_eq!(album["albums"][0]["id"], 70);
        assert_eq!(album["albums"][0]["title"], "Выпуск");
        assert!(album.get("coverUri").is_none());
        body["tracks"][0]["album"] = "0".into();
        assert!(contents(&body).is_none());
    }
    #[test]
    fn legacy_tracks_have_titles_and_covers() {
        let parsed = parse(include_str!("../assets/asis-library.json")).unwrap();
        for (id, entry) in &parsed.tracks {
            assert!(!entry.value().unwrap()["title"].as_str().unwrap().is_empty());
            if id != "143970958" {
                assert!(album_cover(&entry.album, entry.cover.as_deref().unwrap()).is_some())
            }
        }
        assert!(!parse(include_str!("../assets/asis-library.json"))
            .unwrap()
            .tracks["143970958"]
            .artist
            .is_empty());
    }
}

#[cfg(test)]
#[test]
fn signed_root_requires_exact_shard_data(){
    use serde_json::json;
    let piece=r#"{"tracks":[{"id":"7"}],"singles":[]}"#;
    let root=json!({"version":4,"tracks":[],"shards":[checksum(piece.as_bytes())]});
    assert!(unpack(root.clone(),&json!([])).is_none());
    assert!(unpack(root.clone(),&json!([piece.replace('7',"8")])).is_none());
    assert_eq!(unpack(root,&json!([piece])).unwrap()["tracks"][0]["id"],"7");
}
