//! Local command counts. No song, account, file or time data is stored.
use std::cmp::Reverse;
use crate::{api::Track, ui, Dialog, Message};

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[repr(usize)]
pub enum Action {
    Wave, Album, Download, Next, Last, Report,
    Playlist, Artist, Lyrics, Link, File, Flac, Info, Spoof, Upload, Edit, Finished, Embed,
    // trackMenuCounts stores indices on disk. Keep slot 18 reserved for older clients.
    Like = 19, Dislike,
    RemoveSaved, RemoveQueue, RemovePlaylist, Complaint, Library,
}

const SIZE: usize = Action::Library as usize + 1;

/// Both the list and the player use the exact track captured when the menu opened.
pub fn destinations(track: &Track) -> impl Iterator<Item = (Action, ui::Glyph, &'static str, Message)> {
    let details = (Action::Info, ui::INFO, "Открыть трек", Message::DialogOpen(Dialog::TrackInfo(track.clone())));
    let album = track.album.as_deref().filter(|id| !id.is_empty()).map(|_| {
        (Action::Album, ui::ALBUM, "Открыть альбом", Message::OpenAlbum(track.clone()))
    });
    std::iter::once(details).chain(album)
}

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Usage(pub [u16; SIZE]);

impl Usage {
    pub fn load(raw:&serde_json::Value)->Self{
        let mut data=raw.clone();
        if let Some(counts)=data.as_array_mut(){
            if counts.len()+1==SIZE {counts.push(0.into())}
        }
        Self(serde_json::from_value(data).unwrap_or_default())
    }

    pub fn record(&mut self, action: Action) {
        if self.0[action as usize] >= 1024 {
            for count in &mut self.0 { *count /= 2; }
        }
        self.0[action as usize] += 1;
    }

    /// Personalization never moves file, moderation or destructive commands above playback.
    pub fn key(&self, action: Action) -> (u8, Reverse<u16>, usize) {
        use Action::*;
        let index = action as usize;
        let group = match action {
            Wave | Next | Last | Playlist | Lyrics | Like | Dislike | Finished => 0,
            Album | Artist | Info | Link | Embed => 1,
            Download | File | Flac | Upload | Edit | Spoof => 2,
            Complaint | Report => 3,
            Library => 4,
            RemoveSaved | RemoveQueue | RemovePlaylist => 5,
        };
        let uses = if group >= 3 { 0 } else { self.0[index] / 3 };
        (group, Reverse(uses), index)
    }
}

#[cfg(test)]
mod tests {
    use super::{Action, SIZE, Action::*, Usage, destinations, Dialog, Message, Track};

    #[test]
    fn both_destinations_stay_bound_to_clicked_track_and_album() {
        let mut clicked = Track { id: "123".into(), album: Some("45".into()), ..Default::default() };
        let mut commands = destinations(&clicked);
        clicked.id = "456".into();
        clicked.album = None;
        assert!(matches!(commands.next(), Some((Info, _, _, Message::DialogOpen(Dialog::TrackInfo(t)))) if t.id == "123"));
        assert!(matches!(commands.next(), Some((Album, _, _, Message::OpenAlbum(t))) if t.id == "123" && t.album.as_deref() == Some("45")));
        assert_eq!(destinations(&clicked).count(), 1);
    }

    #[test]
    fn adding_library_preserves_older_menu_order(){
        let counts=serde_json::json!(vec![6u16;SIZE-1]);
        let saved=Usage::load(&counts);
        assert_eq!(saved.0[Action::Complaint as usize],6);
        assert_eq!(saved.0[Action::Library as usize],0);
    }

    #[test]
    fn stored_counts_keep_their_indices_after_the_device_picker_is_removed() {
        let mut usage = Usage::default();
        usage.0[18] = 9;
        usage.record(Like);
        usage.record(Dislike);
        assert_eq!(&usage.0[18..21], &[9, 1, 1]);
    }

    #[test]
    fn first_open_and_repeated_clicks_keep_the_groups_stable() {
        let mut usage = Usage::default();
        let mut menu = [Like, Last, Complaint, Album, Report, Next, Wave, Lyrics, Download, Link];
        usage.record(Next);
        menu.sort_by_key(|&id| usage.key(id));
        assert_eq!(&menu[..6], &[Wave, Next, Last, Lyrics, Like, Album]);
        for _ in 0..3 { usage.record(Next); usage.record(Link); }
        for _ in 0..50 { usage.record(Like); usage.record(Complaint); }
        menu.sort_by_key(|&id| usage.key(id));
        assert_eq!(menu, [Like, Next, Wave, Last, Lyrics, Link, Album, Download, Report, Complaint]);
        for _ in 0..50 { usage.record(Library); usage.record(RemoveQueue); }
        assert!(usage.key(Library) > usage.key(Download));
        assert!(usage.key(RemoveQueue) > usage.key(Library));
    }
}
