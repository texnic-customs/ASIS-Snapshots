//! Системная медиапанель Windows и медиаклавиши: приходят сюда без глобального перехвата
//! клавиатуры. Объекты панели привязаны к потоку окна, поэтому живут в состоянии приложения.

use std::ffi::c_void;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use iced::futures::channel::mpsc::{self, UnboundedReceiver, UnboundedSender};
use iced::futures::stream::{self, Stream, StreamExt};
use souvlaki::{MediaControlEvent, MediaControls, MediaMetadata, MediaPlayback, MediaPosition, PlatformConfig};

use crate::api::Track;

/// Расхождение со временем панели, после которого считаем, что трек перемотали.
const POSITION_DRIFT: Duration = Duration::from_secs(2);

#[derive(Clone, Debug)]
pub enum Event {
    Play,
    Pause,
    Toggle,
    Next,
    Previous,
    Seek(Duration),
    #[cfg(target_os="linux")]
    Relative(bool,Duration),
    #[cfg(target_os="linux")]
    Raise,
    #[cfg(target_os="linux")]
    Quit,
}

type Channel = (UnboundedSender<Event>, Mutex<Option<UnboundedReceiver<Event>>>);
static EVENTS: OnceLock<Channel> = OnceLock::new();

fn channel() -> &'static Channel {
    EVENTS.get_or_init(|| {
        let (tx, rx) = mpsc::unbounded();
        (tx, Mutex::new(Some(rx)))
    })
}

/// События панели для подписки приложения. Читать их можно только один раз.
pub fn events() -> impl Stream<Item = Event> {
    match channel().1.lock().unwrap().take() {
        Some(rx) => rx.left_stream(),
        None => stream::pending().right_stream(),
    }
}

fn convert(event: MediaControlEvent) -> Option<Event> {
    Some(match event {
        MediaControlEvent::Play => Event::Play,
        MediaControlEvent::Pause | MediaControlEvent::Stop => Event::Pause,
        MediaControlEvent::Toggle => Event::Toggle,
        MediaControlEvent::Next => Event::Next,
        MediaControlEvent::Previous => Event::Previous,
        #[cfg(target_os="linux")]
        MediaControlEvent::Seek(dir) => Event::Relative(dir==souvlaki::SeekDirection::Forward,Duration::from_secs(10)),
        #[cfg(target_os="linux")]
        MediaControlEvent::SeekBy(dir,time) => Event::Relative(dir==souvlaki::SeekDirection::Forward,time),
        #[cfg(target_os="linux")]
        MediaControlEvent::Raise => Event::Raise,
        #[cfg(target_os="linux")]
        MediaControlEvent::Quit => Event::Quit,
        MediaControlEvent::SetPosition(MediaPosition(position)) => Event::Seek(position),
        _ => return None,
    })
}

pub struct Media {
    hwnd: isize,
    controls: Option<MediaControls>,
    track: Option<(String, String, String)>,
    playing: bool,
    position: Duration,
    sent: Instant,
}

// SMTC may fetch this URI itself. A local song's cover is an account-scoped
// key, never a hostname, even when a cached queue still contains it.
fn cover_url(track: &Track) -> Option<String> {
    let uri = track.cover.as_deref()?.trim_start_matches("https://");
    if uri.is_empty() || uri.starts_with(crate::uncensor::LOCAL)
        || crate::personal_song::is_local(&track.id) || crate::personal_song::is_local(uri) {
        return None;
    }
    Some(format!("https://{}", uri.replace("%%", "400x400")))
}

impl Media {
    pub fn new(hwnd: isize) -> Self {
        Self { hwnd, controls: None, track: None, playing: false, position: Duration::ZERO, sent: Instant::now() }
    }

    fn create(&self) -> Option<MediaControls> {
        let mut controls = MediaControls::new(PlatformConfig { display_name: "ASIS", dbus_name: "asis_music", hwnd: cfg!(windows).then_some(self.hwnd as *mut c_void) }).ok()?;
        let tx = channel().0.clone();
        controls
            .attach(move |event| {
                if let Some(event) = convert(event) {
                    let _ = tx.unbounded_send(event);
                }
            })
            .ok()?;
        Some(controls)
    }

    /// Сообщает панели только об изменениях: зовётся после каждого сообщения приложения.
    pub fn sync(&mut self, track: Option<&Track>, playing: bool, position: Duration) {
        // Нет трека — сессии в панели нет вовсе: пустая показывала бы имя процесса.
        let Some(track) = track else {
            self.controls = None;
            self.track = None;
            return;
        };
        if self.controls.is_none() {
            self.controls = self.create();
            self.track = None;
        }
        let Some(controls) = self.controls.as_mut() else { return };
        // Editing a song keeps the ID. Refresh its credit without restarting playback.
        let changed = self.track.as_ref().is_none_or(|(id, title, artist)| {
            id != &track.id || title != &track.title || artist != &track.artists
        });
        if changed {
            let cover = cover_url(track);
            let _ = controls.set_metadata(MediaMetadata {
                title: Some(&track.title),
                artist: Some(&track.artists),
                album: None,
                cover_url: cover.as_deref(),
                duration: Some(track.duration),
            });
            self.track = Some((track.id.clone(), track.title.clone(), track.artists.clone()));
        }
        let expected = if self.playing { self.position + self.sent.elapsed() } else { self.position };
        let drift = expected.abs_diff(position);
        if changed || playing != self.playing || drift > POSITION_DRIFT {
            let progress = Some(MediaPosition(position));
            let _ = controls.set_playback(if playing { MediaPlayback::Playing { progress } } else { MediaPlayback::Paused { progress } });
            self.playing = playing;
            self.position = position;
            self.sent = Instant::now();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn windows_artwork_never_treats_private_keys_as_network_hosts() {
        let mut track = Track { id: "123".into(), ..Default::default() };
        for uri in ["local:cover.jpg", "asis-local-abc", "https://asis-local-abc"] {
            track.cover = Some(uri.to_owned());
            assert!(cover_url(&track).is_none());
        }
        track.cover = Some("https://avatars.yandex.net/get-music-content/123/key/%%".into());
        assert_eq!(cover_url(&track).as_deref(), Some("https://avatars.yandex.net/get-music-content/123/key/400x400"));
        track.id = "asis-local-abc".into();
        assert!(cover_url(&track).is_none());
    }
}
