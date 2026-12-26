//! Only public catalogue IDs or reviewed text may leave the player.
use crate::{api::{encode, Album, Track}, uncensor};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use std::time::Duration;

const NEW_ISSUE: &str = "https://github.com/texnic-customs/ASIS/issues/new";
pub const ASIS_SHARE_LINKS: bool = true;
const SHARE_PAGE: &str = "https://texnic-customs.github.io/asis/?track=";
const SHARE_SCHEME: &str = "asis://track/";

/// Only the project's exact production host is eligible, never arbitrary Pages subdomains.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct PagesHost<'a>(&'a str);

impl<'a> PagesHost<'a> {
    fn parse(host: &'a str) -> Option<Self> {
        let label = host.strip_suffix(".pages.dev")?;
        ((1..=63).contains(&label.len())
            && !label.starts_with('-') && !label.ends_with('-')
            && label.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-'))
            .then_some(Self(host))
    }
}

fn pages_host() -> Option<PagesHost<'static>> {
    PagesHost::parse(option_env!("ASIS_PAGES_HOST").unwrap_or("asis-music.pages.dev"))
}

fn numeric(id: &str) -> bool {
    (1..=10).contains(&id.len()) && !id.starts_with('0') && id.bytes().all(|c| c.is_ascii_digit())
}

pub fn public_album(id: &str) -> bool {
    numeric(id) && id.parse::<u64>().is_ok_and(|n| n <= 900_000_000)
}

pub fn public_track_id(id: &str) -> bool {
    numeric(id) && !uncensor::is_synthetic_track_id(id)
}

fn card_owner(owner: &str) -> bool {
    (1..=100).contains(&owner.len()) && !matches!(owner, "." | "..")
        && owner.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-'))
}

fn playlist_uuid(id: &str) -> bool {
    id.len() == 36 && id.bytes().enumerate().all(|(i, b)| {
        if matches!(i, 8 | 13 | 18 | 23) { b == b'-' } else { b.is_ascii_hexdigit() }
    })
}

fn preview_parameter(value: &str) -> bool {
    (1..=2048).contains(&value.len())
        && value.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
}

pub fn parse_card(text: &str) -> Option<crate::api::Link> {
    use crate::api::Link;
    let path = text.strip_prefix("asis://card/").or_else(||
        text.strip_prefix("https://")?.strip_prefix(pages_host()?.0)?.strip_prefix("/c/"))?;
    // The preview is for the browser. Always fetch the album by its path ID.
    let path = match path.split_once("?m=") {
        Some((path, value)) if path.starts_with("album/") && preview_parameter(value) => path,
        Some(_) => return None,
        None => path,
    };
    // Validate the unmodified path. Never normalize traversal or accept extra segments.
    if path.len() > 128 { return None; }
    let parts: Vec<_> = path.split('/').collect();
    match parts.as_slice() {
        ["album", id] if numeric(id) => Some(Link::Album(id.to_string())),
        ["artist", id] if numeric(id) => Some(Link::Artist(id.to_string())),
        ["users", owner, "playlists", id] if card_owner(owner) && numeric(id) =>
            Some(Link::Playlist(owner.to_string(), id.to_string())),
        ["playlists", id] if playlist_uuid(id) => Some(Link::PlaylistUuid(id.to_string())),
        _ => None,
    }
}

pub fn share_card(link: crate::api::Link) -> Option<String> {
    use crate::api::Link;
    let path = match link {
        Link::Album(id) if public_album(&id) => format!("album/{id}"),
        Link::Artist(id) if numeric(&id) && !uncensor::is_synthetic_artist_id(&id) => format!("artist/{id}"),
        Link::Playlist(owner, id) if owner != uncensor::CATALOG_OWNER && card_owner(&owner) && numeric(&id) =>
            format!("users/{owner}/playlists/{id}"),
        Link::PlaylistUuid(id) if playlist_uuid(&id) => format!("playlists/{id}"),
        _ => return None,
    };
    if ASIS_SHARE_LINKS {
        if let Some(host) = pages_host() { return Some(format!("https://{}/c/{path}",host.0)); }
    }
    Some(format!("https://music.yandex.ru/{path}"))
}

pub fn playlist_card(owner: &str, kind: &str) -> Option<String> {
    if owner == uncensor::CATALOG_OWNER { return None; }
    if playlist_uuid(kind) {
        share_card(crate::api::Link::PlaylistUuid(kind.into()))
    } else {
        share_card(crate::api::Link::Playlist(owner.into(),kind.into()))
    }
}

pub fn album_card(id: &str, album: Option<&Album>) -> Option<String> {
    let mut url = share_card(crate::api::Link::Album(id.into()))?;
    if ASIS_SHARE_LINKS && pages_host().is_some() {
        if let Some(preview) = album.filter(|a| a.id == id).and_then(album_preview) {
            url.push_str("?m=");
            url.push_str(&preview);
        }
    }
    Some(url)
}

#[test]
fn asis_cards_roundtrip_and_keep_track_links_distinct() {
    use crate::api::{parse_link, Link};
    let uuid = "74a2a094-d189-40bb-83a8-67C65AB92D00";
    for (path, link) in [
        ("album/123".to_owned(), Link::Album("123".into())),
        ("artist/456".to_owned(), Link::Artist("456".into())),
        ("users/u.s_er-1/playlists/27".to_owned(), Link::Playlist("u.s_er-1".into(),"27".into())),
        (format!("playlists/{uuid}"), Link::PlaylistUuid(uuid.into())),
    ] {
        let native=format!("asis://card/{path}");
        let web=share_card(link.clone()).unwrap();
        if ASIS_SHARE_LINKS && pages_host().is_some() { assert!(web.ends_with(&format!("/c/{path}"))); }
        assert_eq!(parse_link(&native),Some(link.clone()));
        assert_eq!(parse_link(&web),Some(link));
        assert!(parse_asis_track(&native).is_none());
    }
    assert!(playlist_card("", uuid).unwrap().ends_with(uuid));
    assert!(playlist_card(&"a".repeat(100),"1234567890").is_some());
    assert!(playlist_card(&"a".repeat(101),"1").is_none());
    assert!(playlist_card(uncensor::CATALOG_OWNER,"3").is_none());
}

#[test]
fn cards_reject_malformed_paths_and_foreign_origins() {
    for raw in ["album/0","album/0001","album/1?a","album/1#test","artist/12345678901",
                "artist/1/","artist/1/song","users/./playlists/1","users/../playlists/1",
                "users/a%2Fb/playlists/1","users//playlists/1","playlists/abc",
                "playlists/74a2a094-d189-40bb-83a8-67C65AB92D0x"] {
        assert_eq!(crate::api::parse_link(&format!("asis://card/{raw}")), None, "{raw}");
    }
    for url in ["https://other.pages.dev/c/album/1", "https://asis-music.pages.dev@other.dev/c/artist/1",
                "http://asis-music.pages.dev/c/album/1", "asis://card//album/1"] {
        assert!(parse_card(url).is_none());
    }
}

pub fn matching_track(id: &str, tracks: Vec<Track>) -> Option<Track> {
    tracks.into_iter().find(|t| t.id == id && !t.ugc && public_track_id(id))
}

// В запрос к Яндексу передаём только ID трека. Альбом является подсказкой
// для веб-страницы, а в ASIS сведения о релизе приходят из каталога.
pub fn parse_asis_track(text: &str) -> Option<String> {
    parse_asis_track_for(text, pages_host())
}

fn parse_asis_track_for(text: &str, pages: Option<PagesHost<'_>>) -> Option<String> {
    let (tail, separator) = if let Some(tail) = text.strip_prefix(SHARE_PAGE) {
        (tail, "&album=")
    } else if let Some(tail) = text.strip_prefix(SHARE_SCHEME) {
        (tail, "?album=")
    } else {
        // Check the raw path before URL decoding or normalization can hide extra segments.
        let tail = text.strip_prefix("https://")?.strip_prefix(pages?.0)?.strip_prefix("/t/")?;
        // A preview never controls client metadata. Only the two public IDs are used.
        let tail = if let Some((path, preview)) = tail.split_once("?m=") {
            if !path.contains('/') || !preview_parameter(preview) {
                return None;
            }
            path
        } else { tail };
        (tail, "/")
    };
    let id = match tail.split_once(separator) {
        Some((id, album)) if public_album(album) => id,
        Some(_) => return None,
        None => tail,
    };
    public_track_id(id).then(|| id.to_owned())
}

// Некорректную ссылку, в том числе с лишними параметрами, не отправляем как поисковый запрос.
pub fn looks_like_asis_link(text: &str) -> bool {
    looks_like_asis_link_for(text, pages_host())
}

fn looks_like_asis_link_for(text: &str, pages: Option<PagesHost<'_>>) -> bool {
    let text = text.trim();
    if text.get(..5).is_some_and(|s| s.eq_ignore_ascii_case("asis:")) {
        return true;
    }
    let Some((scheme, address)) = text.split_once("://") else { return false };
    if !scheme.eq_ignore_ascii_case("https") && !scheme.eq_ignore_ascii_case("http") {
        return false;
    }
    let starts_with = |host: &str| address.get(..host.len()).is_some_and(|s| s.eq_ignore_ascii_case(host));
    starts_with("texnic-customs.github.io") || pages.is_some_and(|host| starts_with(host.0))
}

pub fn share_link(track: &Track) -> Option<String> {
    share_link_for(track, ASIS_SHARE_LINKS, pages_host())
}

/// Detect edits made after parsing, even if an override has subsequently been disabled.
pub(crate) fn public_fingerprint(track: &Track) -> u64 {
    use std::hash::{DefaultHasher, Hash, Hasher};
    let mut hash = DefaultHasher::new();
    (&track.id, &track.album, &track.title, &track.artists, &track.cover, &track.artist_list).hash(&mut hash);
    hash.finish()
}

pub(crate) fn album_fingerprint(album: &Album) -> u64 {
    use std::hash::{DefaultHasher, Hash, Hasher};
    let mut hash = DefaultHasher::new();
    (&album.id, &album.title, &album.artists, &album.cover).hash(&mut hash);
    hash.finish()
}

fn preview_text(raw: &str) -> Option<String> {
    // Rust strings cannot contain unmatched surrogates. Reject control, format,
    // direction-changing and line-separator characters before normalizing spaces.
    if raw.chars().any(|c| c.is_control() || matches!(c, '<' | '>' | '/' | '\\') ||
        matches!(c as u32, 0xAD | 0x600..=0x605 | 0x61C | 0x6DD | 0x70F | 0x890..=0x891 |
            0x8E2 | 0x180E | 0x200B..=0x200F | 0x2028..=0x202E | 0x2060..=0x206F |
            0xFEFF | 0xFFF9..=0xFFFB | 0xFFFD | 0x110BD | 0x110CD | 0x13430..=0x1343F |
            0x1BCA0..=0x1BCA3 | 0x1D173..=0x1D17A | 0xE0001 | 0xE0020..=0xE007F)) {
        return None;
    }
    let text = raw.split_whitespace().collect::<Vec<_>>().join(" ");
    let lower = text.to_ascii_lowercase();
    if !(1..=160).contains(&text.encode_utf16().count()) ||
        ["www.", "javascript:", "data:", "file:", "mailto:", "intent:", "local:"].iter().any(|s| lower.contains(s)) {
        return None;
    }
    Some(text)
}

fn cover_parts<'a>(uri: &'a str, album: &str) -> Option<(&'a str, &'a str)> {
    let uri = uri.strip_prefix("https://").or_else(|| uri.strip_prefix("//")).unwrap_or(uri);
    let mut parts = uri.split('/');
    if !matches!(parts.next()?, "music-avatars.music.yandex.net" | "avatars.yandex.net" | "avatars.mds.yandex.net")
        || parts.next()? != "get-music-content" { return None; }
    let (folder, stem, size) = (parts.next()?, parts.next()?, parts.next()?);
    if parts.next().is_some() || !(1..=12).contains(&folder.len()) || folder.starts_with('0')
        || !folder.bytes().all(|b| b.is_ascii_digit()) { return None; }
    let (key, rev) = stem.split_once(&format!(".a.{album}-"))?;
    if !(1..=64).contains(&key.len()) || !key.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
        || !(1..=6).contains(&rev.len()) || !rev.bytes().all(|b| b.is_ascii_digit()) { return None; }
    if size != "%%" {
        let (w,h) = size.strip_prefix('m').unwrap_or(size).split_once('x')?;
        if ![w,h].into_iter().all(|n| (1..=4).contains(&n.len()) && !n.starts_with('0') && n.bytes().all(|b| b.is_ascii_digit())) {
            return None;
        }
    }
    Some((folder, stem))
}

fn modified(kind: uncensor::Kind, id: &str) -> bool {
    uncensor::listed(kind, id) || !uncensor::own(kind, id).is_empty()
}

fn encode_preview(title: &str, artist: &str, cover: &str, album: &str) -> Option<String> {
    let (folder, stem) = cover_parts(cover, album)?;
    let title = preview_text(title)?;
    let artist = preview_text(artist)?;
    let encoded = URL_SAFE_NO_PAD.encode(serde_json::to_vec(&(1, title, artist, folder, stem)).ok()?);
    (encoded.len() <= 2048).then_some(encoded)
}

fn album_preview(album: &Album) -> Option<String> {
    if album.share_proof? != album_fingerprint(album) || modified(uncensor::Kind::Album, &album.id)
        || album.artists.iter().any(|(_, id)| !numeric(id) || uncensor::is_synthetic_artist_id(id)
            || modified(uncensor::Kind::Artist, id)) {
        return None;
    }
    let artists = album.artists.iter().map(|(name, _)| name.as_str()).collect::<Vec<_>>().join(", ");
    encode_preview(&album.title, &artists, album.cover.as_deref()?, &album.id)
}

fn preview_payload(track: &Track, album: &str) -> Option<String> {
    if track.ugc || track.remember || track.unavailable || track.share_proof? != public_fingerprint(track) {
        return None;
    }
    // Never use edited metadata, personal replacements or extra catalogue entries.
    if modified(uncensor::Kind::Track, &track.id) || modified(uncensor::Kind::Album, album)
        || track.artist_list.iter().any(|(_, id)| !numeric(id) || uncensor::is_synthetic_artist_id(id)
            || modified(uncensor::Kind::Artist, id)) {
        return None;
    }
    encode_preview(&track.title, &track.artists, track.cover.as_deref()?, album)
}

fn share_link_for(track: &Track, use_page: bool, pages: Option<PagesHost<'_>>) -> Option<String> {
    if !use_page {
        return public_link(track);
    }
    if track.ugc || !public_track_id(&track.id) {
        return None;
    }
    let (mut link, separator) = match pages {
        Some(PagesHost(host)) => (format!("https://{host}/t/{}", track.id), "/"),
        None => (format!("{SHARE_PAGE}{}", track.id), "&album="),
    };
    if let Some(album) = track.album.as_deref().filter(|id| public_album(id)) {
        link.push_str(separator);
        link.push_str(album);
        if pages.is_some() {
            if let Some(preview) = preview_payload(track, album) {
                link.push_str("?m=");
                link.push_str(&preview);
            }
        }
    }
    Some(link)
}

pub fn public_link(track: &Track) -> Option<String> {
    if track.ugc || !public_track_id(&track.id) {
        return None;
    }
    Some(match track.album.as_deref().filter(|id| public_album(id)) {
        Some(album) => format!("https://music.yandex.ru/album/{album}/track/{}", track.id),
        None => format!("https://music.yandex.ru/track/{}", track.id),
    })
}

// Missing tags may be filled with a full filename, URL or internal identifier.
// Drop the entire field, especially paths with spaces, instead of guessing its end.
fn metadata(track: &Track, value: &str) -> String {
    let value = value.trim();
    if value.contains(['/', '\\']) || value.contains("://") || value.starts_with("local:")
        || value.contains(['\r', '\n']) || value == track.id || Some(value) == track.album.as_deref()
    {
        return String::new();
    }
    let mut clean = value.to_string();
    for id in [Some(track.id.as_str()), track.album.as_deref()].into_iter().flatten() {
        if !id.is_empty() && (track.ugc || !numeric(id) || uncensor::is_synthetic_track_id(id)
            || (Some(id) == track.album.as_deref() && !public_album(id))) {
            clean = clean.replace(id, "");
        }
    }
    clean.split_whitespace().collect::<Vec<_>>().join(" ").chars().filter(|c| !c.is_control()).take(70).collect()
}

pub fn caption(track: &Track) -> String {
    [metadata(track, &track.artists), metadata(track, &track.title)]
        .into_iter().filter(|s| !s.is_empty()).collect::<Vec<_>>().join(" · ")
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Problem {
    Muted, Changed, Cut, Unsynced, Late, Early, Missing, Wrong,
}

impl Problem {
    pub const CENSORSHIP: [Self; 3] = [Self::Muted, Self::Changed, Self::Cut];
    pub const LYRICS: [Self; 5] = [Self::Unsynced, Self::Late, Self::Early, Self::Missing, Self::Wrong];

    pub fn label(self) -> &'static str {
        match self {
            Self::Muted => "Заглушено слово",
            Self::Changed => "Заменены слова",
            Self::Cut => "Вырезан фрагмент",
            Self::Unsynced => "Нет синхронизации",
            Self::Late => "Текст отстаёт",
            Self::Early => "Текст спешит",
            Self::Missing => "Нет текста",
            Self::Wrong => "Неверный текст",
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct Report {
    draft_key: String,
    artist: String,
    title: String,
    ids: Option<(String, Option<String>)>,
    link: Option<String>,
    duration: Duration,
    pub timestamp: String,
    pub problem: Problem,
    pub comment: String,
}

// Keep only the editable fields. Metadata and sharing permissions always
// come from the current track, never from a previous browser handoff.
struct Draft {
    owner:Option<String>, key:String, problem:Problem,
    timestamp:String, comment:String, opened:bool,
}
#[derive(Default)]
pub struct Drafts(std::collections::VecDeque<Draft>);
impl Drafts {
    fn find(&self,user:Option<&str>,report:&Report)->Option<usize>{
        self.0.iter().position(|d|d.owner.as_deref()==user && d.key==report.draft_key)
    }
    pub fn remember(&mut self,user:Option<&str>,report:&Report,stamp:&str,opened:bool){
        self.forget(user,report);
        if self.0.len()>=64 {self.0.pop_front();}
        self.0.push_back(Draft{owner:user.map(str::to_owned),key:report.draft_key.clone(),
            problem:report.problem,timestamp:stamp.chars().take(7).collect(),
            comment:report.comment.chars().take(180).collect(),opened});
    }
    pub fn forget(&mut self,user:Option<&str>,report:&Report){
        if let Some(i)=self.find(user,report){self.0.remove(i);}
    }
    pub fn opened(&self,user:Option<&str>,report:&Report)->Option<bool>{
        self.find(user,report).map(|i|self.0[i].opened)
    }
    pub fn restore(&self,user:Option<&str>,report:&mut Report)->String{
        let Some(i)=self.find(user,report) else{return report.timestamp.clone()};
        let d=&self.0[i];
        report.problem=d.problem;
        report.comment=d.comment.clone();
        d.timestamp.clone()
    }
}

impl Report {
    pub fn new(track: &Track, position: Duration) -> Self {
        let link = public_link(track);
        let ids = link.as_ref().map(|_| {
            (track.id.clone(), track.album.clone().filter(|id| public_album(id)))
        });
        let at = if track.duration.is_zero() { position } else { position.min(track.duration) };
        Self {
            draft_key:crate::library::checksum(format!("{}\0{}\0{}\0{}",track.ugc,
                track.id,track.album.as_deref().unwrap_or(""),
                if track.id.is_empty(){format!("{}\0{}",track.artists,track.title)}else{String::new()}).as_bytes()),
            artist: metadata(track, &track.artists),
            title: metadata(track, &track.title),
            ids,
            link,
            duration: track.duration,
            timestamp: format!("{:02}:{:02}", at.as_secs() / 60, at.as_secs() % 60),
            problem: Problem::Muted,
            comment: String::new(),
        }
    }

    pub fn heading(&self) -> String {
        let kind = if Problem::LYRICS.contains(&self.problem) { "Текст" } else { "Цензура" };
        let key = self.ids.as_ref().map(|(track, album)| {
            format!(" [T{track}A{}]", album.as_deref().unwrap_or("0"))
        }).unwrap_or_default();
        let name = [self.artist.as_str(), self.title.as_str()].into_iter()
            .filter(|s| !s.is_empty()).collect::<Vec<_>>().join(" · ").replace('@', "＠");
        format!("[{kind}]{key} {}", if name.is_empty() { "Песня без названия" } else { &name })
    }

    pub fn link(&self) -> Option<&str> {
        self.link.as_deref()
    }

    pub fn preview(&self, timestamp: &str) -> Option<String> {
        let (min, sec) = timestamp.trim().split_once(':')?;
        if !(1..=4).contains(&min.len()) || sec.len() != 2
            || !min.bytes().chain(sec.bytes()).all(|b| b.is_ascii_digit()) {
            return None;
        }
        let (min, sec) = (min.parse::<u64>().ok()?, sec.parse::<u64>().ok()?);
        if sec > 59 || (!self.duration.is_zero() && min * 60 + sec > self.duration.as_secs()) {
            return None;
        }
        // Indent metadata so Markdown in tags cannot embed links or images.
        let mut body = format!("    Исполнитель: {}\n    Трек: {}\n", self.artist, self.title);
        if let Some((track, album)) = &self.ids {
            body.push_str(&format!("    ID трека: {track}\n"));
            if let Some(id) = album {
                body.push_str(&format!("    ID альбома: {id}\n"));
            }
        }
        body.push_str(&format!("    Момент: {min:02}:{sec:02}\n    Проблема: {}", self.problem.label()));
        let note:String=self.comment.chars().filter(|c|!c.is_control()).take(180).collect();
        if !note.trim().is_empty(){body.push_str(&format!("\n    Комментарий: {}",note.trim()));}
        if let Some(link) = self.link() {
            body.push_str(&format!("\n\n{link}"));
        }
        Some(body)
    }
    pub fn url(&self,timestamp:&str)->Option<String>{
        let body=self.preview(timestamp)?;
        let template = if Problem::LYRICS.contains(&self.problem) { "lyrics.md" } else { "censorship.md" };
        Some(format!("{NEW_ISSUE}?template={template}&title={}&body={}", encode(&self.heading()), encode(&body)))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn song() -> Track {
        Track {
            id: "123".into(), album: Some("45".into()), title: "Трек &labels=private".into(),
            artists: "ABC".into(), duration: Duration::from_secs(82), ..Track::default()
        }
    }

    #[test]
    fn shares_only_public_ids_and_filters_the_album_separately() {
        let mut t = song();
        assert_eq!(public_link(&t).as_deref(), Some("https://music.yandex.ru/album/45/track/123"));
        for id in ["900000123", "9000000123", "../x", "00", "1?x=3"] {
            t.album = Some(id.into());
            assert_eq!(public_link(&t).as_deref(), Some("https://music.yandex.ru/track/123"));
            assert!(Report::new(&t, Duration::ZERO).heading().contains("[T123A0]"));
        }
        for id in ["9000000123", "local:secret", "1?x=3", "+5", "00", ""] {
            t.id = id.into();
            assert_eq!(public_link(&t), None);
        }
    }

    #[test]
    fn both_share_formats_round_trip_through_the_track_parser() {
        let mut t = song();
        for album in [Some("45"), None, Some("900000345"), Some("9000000000"), Some("local:secret")] {
            t.album = album.map(String::from);
            let page = share_link_for(&t, true, None).unwrap();
            let expected = if album == Some("45") { "&album=45" } else { "" };
            assert_eq!(page, format!("https://texnic-customs.github.io/asis/?track=123{expected}"));
            assert_eq!(crate::api::parse_link(&page), Some(crate::api::Link::Track("123".into())));
            assert_eq!(share_link_for(&t, false, None), public_link(&t));
        }
        for url in ["asis://track/123", "asis://track/123?album=45"] {
            assert_eq!(crate::api::parse_link(url), Some(crate::api::Link::Track("123".into())));
        }
    }

    #[test]
    fn pages_host_accepts_only_one_lowercase_dns_label() {
        for host in ["a.pages.dev", "0.pages.dev", "asis-music.pages.dev", "asis-1.pages.dev"] {
            assert_eq!(PagesHost::parse(host), Some(PagesHost(host)));
        }
        assert!(PagesHost::parse(&format!("{}.pages.dev", "a".repeat(63))).is_some());
        assert!(PagesHost::parse(&format!("{}.pages.dev", "a".repeat(64))).is_none());
        for host in ["", "pages.dev", ".pages.dev", ".x.pages.dev", "x.y.pages.dev",
            "A.pages.dev", "x.PAGES.dev", "-x.pages.dev", "x-.pages.dev", "x_.pages.dev",
            "x.pages.dev.", "x.pages.dev:443", "https://x.pages.dev", "x.pages.dev/",
            "x.pages.dev.evil", "x.pages.dev?", "x.pages.dev#", "x@y.pages.dev", "я.pages.dev",
            "*.pages.dev", " x.pages.dev", "x.pages.dev\n", "x%2Ey.pages.dev",
        ] {
            assert!(PagesHost::parse(host).is_none(), "{host:?}");
        }
    }

    #[test]
    fn configured_pages_links_round_trip_and_keep_legacy_links_readable() {
        let configured = Some(PagesHost::parse("asis-music.pages.dev").unwrap());
        let mut t = Track { id: "38994111".into(), ..song() };
        for album in [Some("40963745"), None, Some("900000001"), Some("local:private")] {
            t.album = album.map(str::to_owned);
            let link = share_link_for(&t, true, configured).unwrap();
            let suffix = if album == Some("40963745") { "/40963745" } else { "" };
            assert_eq!(link, format!("https://asis-music.pages.dev/t/38994111{suffix}"));
            assert!(looks_like_asis_link_for(&link, configured));
            assert_eq!(parse_asis_track_for(&link, configured).as_deref(), Some("38994111"));
            assert!(!looks_like_asis_link_for(&link, None));
            assert_eq!(parse_asis_track_for(&link, None), None);
            let legacy = share_link_for(&t, true, None).unwrap();
            assert_eq!(parse_asis_track_for(&legacy, configured).as_deref(), Some("38994111"));
            assert_eq!(share_link_for(&t, false, configured), public_link(&t));
        }
        for url in ["asis://track/38994111", "asis://track/38994111?album=40963745"] {
            assert!(looks_like_asis_link_for(url, configured));
            assert_eq!(parse_asis_track_for(url, configured).as_deref(), Some("38994111"));
        }
        t.ugc = true;
        assert!(share_link_for(&t, true, configured).is_none());
        t.ugc = false;
        t.id = "9000000123".into();
        assert!(share_link_for(&t, true, configured).is_none());
    }

    #[test]
    fn pages_rejects_other_origins_extra_segments_queries_and_non_public_ids() {
        let configured = Some(PagesHost::parse("asis-music.pages.dev").unwrap());
        for url in [
            "https://other.pages.dev/t/1", "https://branch.asis-music.pages.dev/t/1",
            "https://user@asis-music.pages.dev/t/1", "https://asis-music.pages.dev@evil.test/t/1",
            "https://asis-music.pages.dev.evil.test/t/1", "https://asis-music.pages.dev:443/t/1",
            "http://asis-music.pages.dev/t/1", "https://ASIS-MUSIC.pages.dev/t/1",
            "https://asis-music.pages.dev/track/1", "https://asis-music.pages.dev/t/1/2/3",
        ] {
            assert_eq!(parse_asis_track_for(url, configured), None, "{url}");
        }
        for id in ["", "0", "01", "１２", "+1", "-2", "1.5", "1/", "1?", "1#", "1#name",
            "1?album=2", "1&album=2", "1%2F2", "1/../2", "1//2", "12345678901", "9000000001"] {
            for prefix in ["", "45/"] {
                let url = format!("https://asis-music.pages.dev/t/{prefix}{id}");
                assert!(looks_like_asis_link_for(&url, configured));
                assert_eq!(parse_asis_track_for(&url, configured), None, "{url}");
            }
        }
        assert_eq!(parse_asis_track_for("https://asis-music.pages.dev/t/1/900000001", configured), None);
    }

    #[test]
    fn public_page_preview_is_compact_and_navigation_uses_only_path_id() {
        let host = PagesHost::parse("asis-music.pages.dev");
        let mut t = Track {
            id:"38994111".into(), album:Some("40963745".into()),
            title:"  Евродэнс ".into(), artists:"GSPD".into(),
            cover:Some("avatars.mds.yandex.net/get-music-content/18172800/bb48ff4b.a.40963745-1/%%".into()),
            ..Default::default()
        };
        t.share_proof = Some(public_fingerprint(&t));
        let base = "https://asis-music.pages.dev/t/38994111/40963745";
        let link = share_link_for(&t, true, host).unwrap();
        let (prefix, m) = link.split_once("?m=").unwrap();
        assert_eq!(prefix, base);
        assert_eq!(String::from_utf8(URL_SAFE_NO_PAD.decode(m).unwrap()).unwrap(),
            r#"[1,"Евродэнс","GSPD","18172800","bb48ff4b.a.40963745-1"]"#);
        assert_eq!(parse_asis_track_for(&link, host).as_deref(), Some("38994111"));
        assert_eq!(parse_asis_track_for(&format!("{base}?m=e30"), host).as_deref(), Some("38994111"));
        for suffix in ["?m=", "?m=aa&x=3", "?m=aa=", "?m=bb#x", "?m=aa?m=bb", "?y=x"] {
            assert!(parse_asis_track_for(&format!("{base}{suffix}"), host).is_none());
        }
        assert!(parse_asis_track_for(&format!("{base}?m={}", "a".repeat(2049)), host).is_none());
        assert!(parse_asis_track_for("https://asis-music.pages.dev/t/11?m=foo", host).is_none());
        assert!(parse_asis_track_for("asis://track/11?album=12?m=foo", host).is_none());
        assert!(!share_link_for(&t, true, None).unwrap().contains("?m="));
        t.title = "Изменено вручную".into();
        assert_eq!(share_link_for(&t, true, host).as_deref(), Some(base));
        t.share_proof = None;
        assert_eq!(share_link_for(&t, true, host).as_deref(), Some(base));
        t.ugc = true;
        assert!(share_link_for(&t, true, host).is_none());
    }

    #[test]
    fn previews_drop_unsafe_tags_and_unrelated_images() {
        assert_eq!(preview_text("  A  B  ").as_deref(), Some("A B"));
        for bad in ["\u{202e}ABC", "http://local", "<hey>", "www.example.org", "A\tB", "file:x",
            "C:\\personal\\song.mp3", "\u{fffd}", "mailto:x@y", "\u{2067}x", ""] {
            assert!(preview_text(bad).is_none(), "{bad}");
        }
        assert!(preview_text(&"✨".repeat(160)).is_some());
        assert!(preview_text(&"🎵".repeat(81)).is_none());
        let root = "https://music-avatars.music.yandex.net/get-music-content/";
        assert_eq!(cover_parts(&format!("{root}123/abc_-12.a.45-12/m1000x1000"), "45"), Some(("123", "abc_-12.a.45-12")));
        for bad in ["0/x.a.45-1/%%", "1/a.a.45-1/%%#extra", "1/a.a.45-1/%%/evil", "2/a.a.45-1/100x100?m=2",
            "3/a.a.46-1/%%", "4/a.a.45-1234567/%%", "01/a.a.45-1/%%", "1/../%%"] {
            assert!(cover_parts(&format!("{root}{bad}"), "45").is_none());
        }
        assert!(cover_parts("https://evil.com/get-music-content/12/a.a.45-1/%%", "45").is_none());
    }

    #[test]
    fn active_build_share_link_is_recognized_by_search() {
        let t = song();
        let link = share_link(&t).unwrap();
        if option_env!("ASIS_PAGES_HOST").is_none() {
            assert_eq!(link, "https://asis-music.pages.dev/t/123/45");
            assert_eq!(share_link(&Track { album: None, ..song() }).as_deref(), Some("https://asis-music.pages.dev/t/123"));
        }
        let expected = match pages_host() {
            Some(PagesHost(host)) => format!("https://{host}/t/123/45"),
            None => format!("{SHARE_PAGE}123&album=45"),
        };
        assert_eq!(link, expected);
        assert_eq!(crate::api::parse_link(&link), Some(crate::api::Link::Track("123".into())));
    }

    #[test]
    fn resolves_only_the_requested_public_track() {
        let private = Track { ugc: true, ..song() };
        let synthetic = Track { id: "9000000123".into(), ..song() };
        assert!(matching_track("123", vec![private.clone()]).is_none());
        assert!(matching_track("9000000123", vec![synthetic]).is_none());
        assert!(matching_track("321", vec![song()]).is_none());
        let wrong = Track { id: "45".into(), ..song() };
        let found = matching_track("123", vec![wrong, private, song()]).unwrap();
        assert_eq!(found.id, "123");
        assert!(!found.ugc);
    }

    #[test]
    fn strict_asis_links_never_accept_unexpected_paths_private_ids_or_extra_arguments() {
        for url in [
            "http://texnic-customs.github.io/asis/?track=1",
            "https://texnic-customs.github.io.evil.example/asis/?track=1",
            "https://texnic-customs.github.io/asis?track=1",
            "https://texnic-customs.github.io/asis/?track=1&track=1",
            "https://texnic-customs.github.io/asis/?track=1&album=2&extra=3",
            "https://texnic-customs.github.io/asis/?track=1&album=2#x",
            "asis://track/1/2", "asis://track/1/", "asis://track/1?album=2&album=3",
            "asis://track/1?album=2&x", "asis://track/1?x=3", "asis://artist/1",
            "asis://track/1%2F2", "asis://track/1#fragment", "asis://track/1?album=900000001",
        ] {
            assert!(looks_like_asis_link(url));
            assert_eq!(crate::api::parse_link(url), None, "{url}");
        }
        for id in ["", "0", "012", "+1", "-1", "1.0", "１２", "10000000000", "9000000001", "local:secret"] {
            for url in [format!("{SHARE_PAGE}{id}"), format!("{SHARE_SCHEME}{id}"),
                format!("{SHARE_PAGE}1&album={id}"), format!("{SHARE_SCHEME}1?album={id}")] {
                assert_eq!(parse_asis_track(&url), None, "{url}");
            }
        }
    }

    #[test]
    fn private_and_synthetic_records_have_no_ids_or_filenames_in_drafts() {
        for (ugc, id) in [(true, "681243"), (false, "9000000123")] {
            let t = Track {
                id: id.into(), ugc, album: Some("900000345".into()),
                title: r"C:\Private Folder\song.mp3".into(), artists: format!("ABC {id}"), ..Track::default()
            };
            assert!(public_link(&t).is_none());
            assert!(share_link_for(&t, true, None).is_none());
            assert_eq!(caption(&t), "ABC");
            let draft = Report::new(&t, Duration::ZERO);
            assert!(!draft.heading().contains("[T"));
            let url = draft.url("0:00").unwrap();
            for value in ["Private", "song.mp3", id, "900000345", "yandex.ru"] {
                assert!(!url.contains(value));
            }
        }
    }

    #[test]
    fn report_drafts_are_private_to_one_user_and_edition_and_survive_handoff() {
        let mut drafts=Drafts::default();
        let track=song();
        let mut original=Report::new(&track,Duration::ZERO);
        original.comment="Проверить паузу".into();
        original.problem=Problem::Cut;
        drafts.remember(Some("one"),&original,"00:42",false);
        let mut other=Report::new(&track,Duration::ZERO);
        assert_eq!(drafts.restore(Some("two"),&mut other),"00:00");
        assert!(other.comment.is_empty());
        let mut alt=track.clone();
        alt.album=Some("77".into());
        let mut other_album=Report::new(&alt,Duration::ZERO);
        assert_eq!(drafts.restore(Some("one"),&mut other_album),"00:00");
        assert_eq!(drafts.restore(Some("one"),&mut other),"00:42");
        assert_eq!(other.comment,original.comment);
        assert_eq!(other.problem,Problem::Cut);
        drafts.remember(Some("one"),&other,"00:42",true);
        assert_eq!(drafts.opened(Some("one"),&original),Some(true));
        assert_eq!(drafts.0.len(),1);
        drafts.forget(Some("one"),&original);
        assert_eq!(drafts.opened(Some("one"),&original),None);
    }

    #[test]
    fn separate_github_templates_are_encoded_and_do_not_auto_label() {
        let mut draft = Report::new(&song(), Duration::from_secs(43));
        assert_eq!(draft.timestamp, "00:43");
        for problem in Problem::CENSORSHIP.into_iter().chain(Problem::LYRICS) {
            draft.problem = problem;
            let (prefix, template) = if Problem::CENSORSHIP.contains(&problem) {
                ("[Цензура] [T123A45]", "censorship.md")
            } else {
                ("[Текст] [T123A45]", "lyrics.md")
            };
            let url = draft.url("01:22").unwrap();
            assert!(url.starts_with(&format!("{NEW_ISSUE}?template={template}&title={}", encode(prefix))));
            assert_eq!(url.matches('&').count(), 2);
            assert!(url.contains(&encode("01:22")));
            assert!(!url.contains("&labels="));
        }
        for invalid in ["", "01:23", "0:60", "4", "-1:23", "1:2", "0:00&x"] {
            assert!(draft.url(invalid).is_none());
        }
    }
}
