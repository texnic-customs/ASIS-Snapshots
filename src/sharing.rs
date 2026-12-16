//! Only public catalogue IDs or reviewed text may leave the player.
use crate::{api::{encode, Track}, uncensor};
use std::time::Duration;

const NEW_ISSUE: &str = "https://github.com/texnic-customs/ASIS/issues/new";
pub const ASIS_SHARE_LINKS: bool = true;
const SHARE_PAGE: &str = "https://texnic-customs.github.io/asis/?track=";
const SHARE_SCHEME: &str = "asis://track/";

fn numeric(id: &str) -> bool {
    (1..=10).contains(&id.len()) && !id.starts_with('0') && id.bytes().all(|c| c.is_ascii_digit())
}

pub fn public_album(id: &str) -> bool {
    numeric(id) && id.parse::<u64>().is_ok_and(|n| n <= 900_000_000)
}

pub fn public_track_id(id: &str) -> bool {
    numeric(id) && !uncensor::is_synthetic_track_id(id)
}

pub fn matching_track(id: &str, tracks: Vec<Track>) -> Option<Track> {
    tracks.into_iter().find(|t| t.id == id && !t.ugc && public_track_id(id))
}

// В запрос к Яндексу передаём только ID трека. Альбом является подсказкой
// для веб-страницы, а в ASIS сведения о релизе приходят из каталога.
pub fn parse_asis_track(text: &str) -> Option<String> {
    let (tail, separator) = if let Some(tail) = text.strip_prefix(SHARE_PAGE) {
        (tail, "&album=")
    } else {
        (text.strip_prefix(SHARE_SCHEME)?, "?album=")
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
    let text = text.trim();
    ["asis:", "https://texnic-customs.github.io", "http://texnic-customs.github.io"]
        .iter().any(|prefix| text.get(..prefix.len()).is_some_and(|s| s.eq_ignore_ascii_case(prefix)))
}

pub fn share_link(track: &Track) -> Option<String> {
    share_link_for(track, ASIS_SHARE_LINKS)
}

fn share_link_for(track: &Track, use_page: bool) -> Option<String> {
    if !use_page {
        return public_link(track);
    }
    if track.ugc || !public_track_id(&track.id) {
        return None;
    }
    let mut link = format!("{SHARE_PAGE}{}", track.id);
    if let Some(album) = track.album.as_deref().filter(|id| public_album(id)) {
        link.push_str("&album=");
        link.push_str(album);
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
    artist: String,
    title: String,
    ids: Option<(String, Option<String>)>,
    link: Option<String>,
    duration: Duration,
    pub timestamp: String,
    pub problem: Problem,
}

impl Report {
    pub fn new(track: &Track, position: Duration) -> Self {
        let link = public_link(track);
        let ids = link.as_ref().map(|_| {
            (track.id.clone(), track.album.clone().filter(|id| public_album(id)))
        });
        let at = if track.duration.is_zero() { position } else { position.min(track.duration) };
        Self {
            artist: metadata(track, &track.artists),
            title: metadata(track, &track.title),
            ids,
            link,
            duration: track.duration,
            timestamp: format!("{:02}:{:02}", at.as_secs() / 60, at.as_secs() % 60),
            problem: Problem::Muted,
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

    pub fn url(&self, timestamp: &str) -> Option<String> {
        let (min, sec) = timestamp.trim().split_once(':')?;
        if !(1..=4).contains(&min.len()) || sec.len() != 2
            || !min.bytes().chain(sec.bytes()).all(|b| b.is_ascii_digit()) {
            return None;
        }
        let (min, sec) = (min.parse::<u64>().ok()?, sec.parse::<u64>().ok()?);
        if sec > 59 || (!self.duration.is_zero() && min * 60 + sec > self.duration.as_secs()) {
            return None;
        }
        let template = if Problem::LYRICS.contains(&self.problem) { "lyrics.md" } else { "censorship.md" };
        // Indent metadata so Markdown in tags cannot embed links or images.
        let mut body = format!("    Исполнитель: {}\n    Трек: {}\n", self.artist, self.title);
        if let Some((track, album)) = &self.ids {
            body.push_str(&format!("    ID трека: {track}\n"));
            if let Some(id) = album {
                body.push_str(&format!("    ID альбома: {id}\n"));
            }
        }
        body.push_str(&format!("    Момент: {min:02}:{sec:02}\n    Проблема: {}", self.problem.label()));
        if let Some(link) = self.link() {
            body.push_str(&format!("\n\n{link}"));
        }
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
            let page = share_link_for(&t, true).unwrap();
            let expected = if album == Some("45") { "&album=45" } else { "" };
            assert_eq!(page, format!("https://texnic-customs.github.io/asis/?track=123{expected}"));
            assert_eq!(crate::api::parse_link(&page), Some(crate::api::Link::Track("123".into())));
            assert_eq!(share_link_for(&t, false), public_link(&t));
        }
        for url in ["asis://track/123", "asis://track/123?album=45"] {
            assert_eq!(crate::api::parse_link(url), Some(crate::api::Link::Track("123".into())));
        }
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
            assert!(share_link_for(&t, true).is_none());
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
