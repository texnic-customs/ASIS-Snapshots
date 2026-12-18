//! One-shot return to an already started personal station. No URLs or audio are cached.
use super::*;

const LIMIT: usize = 8;
const TTL: Duration = Duration::from_secs(300);

#[derive(Default, PartialEq, Eq)]
struct Context {
    uid: String,
    tuning: [usize; 4],
    point: Option<mood::Mix>,
    genre: String,
    options: [bool; 9],
    route: String,
    calibration: Vec<String>,
}

pub(super) struct Standby {
    context: Context,
    session: String,
    tracks: Vec<Track>,
    left: Option<Instant>,
}

impl Standby {
    // Only called with rotor results, never a queue that may contain manual inserts.
    pub(super) fn extend(&mut self, fresh: &[Track]) {
        for t in fresh {
            if self.tracks.len() >= LIMIT { break; }
            if !t.ugc && !t.unavailable && !t.smart_preview && !t.remember &&
                !t.id.is_empty() && t.id.bytes().all(|b| b.is_ascii_digit()) &&
                !uncensor::is_synthetic_track_id(&t.id) && !self.tracks.iter().any(|v| v.id == t.id) {
                self.tracks.push(t.clone());
            }
        }
    }

    pub(super) fn exclude(&mut self, id: &str) { self.tracks.retain(|t| t.id != id); }

    fn take(self, context: Context, now: Instant) -> Option<(String, Vec<Track>)> {
        (self.context == context && now.saturating_duration_since(self.left?) < TTL &&
            !self.tracks.is_empty()).then_some((self.session, self.tracks))
    }
}

impl App {
    fn return_context(&self) -> Option<Context> {
        if self.offline { return None; }
        let profile = smart_wave::view(None);
        Some(Context {
            uid: self.uid.clone()?, tuning: self.wave_tuning, route: profile.key,
            point: self.wave_mix.point, genre: self.wave_genre.clone(),
            options: [self.dj, self.studio.pure, self.uncensor, self.catalog, self.own_in_wave,
                self.restored_in_wave, smart_wave::enabled(), profile.bluetooth, profile.company],
            calibration: self.calibration.saved.iter().map(|t| t.id.clone()).collect(),
        })
    }

    pub(super) fn begin_wave_return(&mut self) {
        self.wave_return = None;
        if self.wave_base != [api::MY_WAVE] { return; }
        let (Some(context), Some(session)) = (self.return_context(), self.wave_pending.clone()) else { return; };
        let mut state = Standby { context, session, tracks: Vec::new(), left: None };
        state.extend(self.queue.get(1..).unwrap_or_default());
        self.wave_return = Some(state);
    }

    pub(super) fn leave_personal_wave(&mut self) {
        if let Some(state) = self.wave_return.as_mut() {
            if self.wave.as_ref() == Some(&state.session) && state.left.is_none() {
                state.left = Some(Instant::now());
            }
        }
    }

    pub(super) fn resume_personal_wave(&mut self) -> Option<Task<Message>> {
        let saved = self.wave_return.take()?;
        if self.wave_queue || self.wave_loading || self.player.is_none() || self.token().is_none() {
            return None;
        }
        let (session, mut tracks) = saved.take(self.return_context()?, Instant::now())?;
        tracks.retain(|t| !self.disliked.contains(&t.id) && !t.artist_list.iter().any(|(_, id)|
            self.disliked_artists.iter().any(|artist| &artist.id == id)));
        smart_wave::filter(&mut tracks);
        if tracks.is_empty() { return None; }
        self.progress_save(false);
        self.wave_wanted = self.wave_wanted.wrapping_add(1);
        self.album_request = None;
        self.wave = Some(session);
        self.wave_pending = None; // same session, do not report radioStarted a second time
        self.wave_base = vec![api::MY_WAVE.to_owned()];
        self.wave_title = None;
        self.wave_queue = true;
        self.wave_fetching = false;
        self.queue_title = None;
        self.queue_from = QueueFrom::Unknown;
        self.queue_order = Default::default();
        self.queue = tracks;
        self.seeks = crossfade::Seeks::default();
        self.cross_plan = None;
        self.failures = 0;
        self.current = Some(0);
        Some(self.play(0))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn standby() -> Standby {
        let mut cache = Standby { context: Context::default(), session:"started".into(),
            left: Some(Instant::now()), tracks: vec![] };
        for i in 1..16 {
            cache.extend(&[Track { id: i.to_string(), ugc:i==1, unavailable:i==2,
                smart_preview:i==3, remember:i==4, ..Default::default() }]);
        }
        cache
    }
    #[test] fn only_unused_public_tracks_can_return() {
        let mut cache = standby();
        assert_eq!(cache.tracks.len(), 8);
        cache.exclude("5");
        let (session, tracks) = cache.take(Context::default(), Instant::now()).unwrap();
        assert_eq!(session, "started");
        assert_eq!(tracks.len(), 7);
        assert_eq!(tracks[0].id, "6");
    }
    #[test] fn stale_user_settings_and_expired_wave_are_rejected() {
        let now = Instant::now();
        assert!(standby().take(Context { uid:"another".into(), ..Default::default() }, now).is_none());
        assert!(standby().take(Context { tuning:[1,0,0,0], ..Default::default() }, now).is_none());
        assert!(standby().take(Context { point:Some(mood::Mix::CENTER), ..Default::default() }, now).is_none());
        assert!(standby().take(Context { genre:"genre:rock".into(), ..Default::default() }, now).is_none());
        assert!(standby().take(Context::default(), now + TTL + Duration::from_secs(1)).is_none());
        let mut pending = standby();
        pending.left = None;
        assert!(pending.take(Context::default(), now).is_none());
    }
}
