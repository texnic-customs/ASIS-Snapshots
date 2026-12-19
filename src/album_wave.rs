use crate::{api::{self, Source, Track, Wave}, settings::Repeat, uncensor, QueueFrom};

/// Keep the last track and queue identity until a playable station is ready.
#[derive(Clone, Debug, PartialEq)]
pub struct AlbumEnd {
    pub seed: String,
    pub title: String,
    pub manual: bool,
    last: String,
    repeat: Repeat,
}

impl AlbumEnd {
    pub fn from_queue(
        origin: &QueueFrom, track: &Track, repeat: Repeat, manual: bool, radio: bool, offline: bool,
    ) -> Option<Self> {
        let QueueFrom::List(list) = origin else { return None };
        if radio || offline || track.remember || list.source != Source::Album ||
            repeat == Repeat::All || (repeat == Repeat::One && !manual) ||
            list.kind.parse::<u64>().ok().filter(|n| *n > 0)?.to_string() != list.kind {
            return None;
        }
        Some(Self {
            seed: format!("album:{}", list.kind),
            title: list.title.clone(),
            last: track.id.clone(),
            manual,
            repeat,
        })
    }

    pub fn prepare(
        &self, mut wave: Wave, playable: impl Fn(&Track) -> bool,
        more: impl FnOnce(&str, &[String]) -> Result<Vec<Track>, String>,
    ) -> Result<Wave, String> {
        let accept = |t: &Track| t.id != self.last && !t.remember && playable(t);
        if !wave.tracks.iter().any(accept) {
            let shown: Vec<_> = wave.tracks.iter()
                .filter(|t| !t.ugc && !uncensor::is_synthetic_track_id(&t.id))
                .map(|t| match &t.album {
                    Some(album) if uncensor::is_synthetic_album_id(album) => t.id.clone(),
                    _ => t.full_id(),
                }).collect();
            wave.tracks = more(&wave.session, &shown)?;
        }
        let mut seen = std::collections::HashSet::new();
        wave.tracks.retain(|t| accept(t) && seen.insert(t.id.clone()));
        if wave.tracks.is_empty() {
            return Err("Волна по альбому пока не предложила новых треков".into());
        }
        Ok(wave)
    }

    pub fn start(&self, token: &str, playable: impl Fn(&Track) -> bool) -> Result<Wave, String> {
        self.prepare(api::wave_new(std::slice::from_ref(&self.seed), token)?, playable,
            |session, queue| api::wave_more(session, queue, token))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::api::Playlist;

    #[test]
    fn at_album_end_manual_next_can_break_repeat_one_but_never_repeat_all() {
        let origin = QueueFrom::List(Playlist::album("42", "Альбом"));
        let track = Track { id: "5".into(), ..Track::default() };
        let select = |mode, manual| AlbumEnd::from_queue(&origin, &track, mode, manual, false, false);
        for manual in [true, false] {
            assert_eq!(select(Repeat::Off, manual).unwrap().seed, "album:42");
            assert_eq!(select(Repeat::One, manual).is_some(), manual);
            assert!(select(Repeat::All, manual).is_none());
            assert!(AlbumEnd::from_queue(&origin, &track, Repeat::Off, manual, true, false).is_none());
            assert!(AlbumEnd::from_queue(&origin, &track, Repeat::Off, manual, false, true).is_none());
            assert!(AlbumEnd::from_queue(&QueueFrom::Likes, &track, Repeat::Off, manual, false, false).is_none());
        }
    }

    #[test]
    fn avoids_repeating_last_track_and_requests_at_most_one_extra_batch() {
        let origin = QueueFrom::List(Playlist::album("42", "Альбом"));
        let song = |id: &str| Track { id: id.into(), ..Track::default() };
        let request = AlbumEnd::from_queue(&origin, &song("5"), Repeat::Off, false, false, false).unwrap();
        let wave = Wave { approximate:false, session: "s".into(), tracks: vec![song("5")], seeds: vec!["album:42".into()] };
        let ready = request.prepare(wave.clone(), |_| true, |session, queue| {
            assert_eq!(session, "s");
            assert_eq!(queue, ["5"]);
            Ok(vec![song("5"), song("6"), song("6")])
        }).unwrap();
        assert_eq!(ready.tracks, [song("6")]);
        assert!(request.prepare(wave, |_| true, |_, _| Ok(vec![song("5")])).is_err());
    }
}
