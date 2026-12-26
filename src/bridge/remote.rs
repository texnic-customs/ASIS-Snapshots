//! A phone controls the desktop queue. One-shot pairing, no persistent device secret.
use super::*;
use iced::futures::channel::mpsc::UnboundedSender;
use iced::widget::column;
use std::sync::mpsc::{sync_channel, SyncSender};

const LOST: &str = "Связь с телефоном прервана. Покажите новый QR-код.";
const EXPIRED: &str = "Время подключения истекло. Покажите новый QR-код.";

#[derive(Default)]
pub(super) struct Session {
    generation: u64,
    selection: u64,
    selection_status: &'static str,
    stop: Option<Arc<AtomicBool>>,
    qr: Option<iced::widget::image::Handle>,
    status: String,
    files: String,
}

impl Session {
    pub(super) fn active(&self) -> bool {
        self.stop.is_some()
    }
    pub(super) fn clear(&mut self) {
        if let Some(stop) = self.stop.take() {
            stop.store(true, Ordering::Release)
        }
        self.generation = self.generation.wrapping_add(1);
        self.qr = None;
        self.status.clear();
        self.selection_status = "";
        self.files.clear();
    }
}

#[derive(Clone, Debug)]
pub(crate) enum Event {
    Start,
    Stop,
    Connected(u64, bool),
    Synced(u64, String),
    Selected(u64, u64, String, Vec<Track>, usize, Option<bool>, Option<bool>, bool),
    Query(u64, Request, SyncSender<Value>),
    Closed(u64, String),
}

#[derive(Clone, Debug, PartialEq)]
pub(crate) enum Request {
    Select(Vec<String>, usize, Option<bool>, Option<bool>, bool),
    Wave(Vec<String>),
    Jump(String, usize, String),
    Poll,
    Volume(u8),
    Track(String, Control),
}
#[derive(Clone, Debug, PartialEq)]
pub(crate) enum Control {
    Play,
    Pause,
    Next,
    Previous,
    Like,
    Dislike,
    Repeat,
    Shuffle,
    Seek(u64),
}

fn parse(data: &Value) -> Option<Request> {
    let cmd = data["cmd"].as_str()?;
    if cmd == "poll" {
        return Some(Request::Poll);
    }
    if cmd == "wave" {
        let values = data["seeds"].as_array()?;
        if values.is_empty() || values.len() > 12 { return None; }
        let mut seeds = Vec::new();
        for v in values {
            let seed = v.as_str()?;
            if seed.len() > 160 || !seed.contains(':') ||
                !seed.bytes().all(|b| b.is_ascii_alphanumeric() || b":_-.".contains(&b)) { return None; }
            seeds.push(seed.to_owned());
        }
        return Some(Request::Wave(seeds));
    }
    if cmd == "select" {
        let ids = data["ids"].as_array()?;
        let index = usize::try_from(data["index"].as_u64()?).ok()?;
        if ids.len() > 64 || index >= ids.len() { return None; }
        let mut keys = Vec::with_capacity(ids.len());
        for v in ids {
            let key = v.as_str()?;
            if key.is_empty() || key.len() > 19 || !key.bytes().all(|b| b.is_ascii_digit()) {
                return None;
            }
            keys.push(key.to_owned());
        }
        let insert = match data.get("insert") {
            None => None, Some(v) => Some(v.as_bool()?),
        };
        let shuffle = match data.get("shuffle") {
            None => None, Some(v) => Some(v.as_bool()?),
        };
        let search = match data.get("searchWave") {
            Some(value) => value.as_bool()?,
            None => false,
        };
        if search && (keys.len() != 1 || insert.is_some()) { return None; }
        return Some(Request::Select(keys, index, insert, shuffle, search));
    }
    let n = data["value"].as_u64()?;
    let id = data["trackId"].as_str()?;
    if cmd == "volume" {
        return (id.is_empty() && n <= 100).then_some(Request::Volume(n as u8));
    }
    if id.trim().is_empty() || id.encode_utf16().count() > 512 {
        return None;
    }
    if cmd == "jump" {
        let target = data["target"].as_str()?;
        if !(1..=8).contains(&n) || target.is_empty() || target.len() > 96 { return None; }
        return Some(Request::Jump(id.to_owned(), n as usize, target.to_owned()));
    }
    let action = match (cmd, n) {
        ("play", 0) => Control::Play,
        ("pause", 0) => Control::Pause,
        ("next", 0) => Control::Next,
        ("previous", 0) => Control::Previous,
        ("like", 0) => Control::Like,
        ("dislike", 0) => Control::Dislike,
        ("repeat", 0) => Control::Repeat,
        ("shuffle", 0) => Control::Shuffle,
        ("seek", 0..=86_400_000) => Control::Seek(n),
        _ => return None,
    };
    Some(Request::Track(id.to_owned(), action))
}

fn resolve_selection(ids: &[String], index: usize, saved: &[Track], catalog: &[Track]) -> (Vec<Track>, usize) {
    let mut tracks = Vec::new();
    let mut start = 0;
    for (i, key) in ids.iter().enumerate() {
        let item = saved.iter().chain(catalog).find(|t| &t.id == key && (!t.unavailable || uncensor::file(key).is_some()))
            .cloned().or_else(|| api::catalog_track(key));
        if i == index {
            if item.is_none() { return (Vec::new(), 0); }
            start = tracks.len();
        }
        if let Some(track) = item { tracks.push(track); }
    }
    (tracks, start)
}

fn receive_small(pipe: &mut Pipe) -> R<Value> {
    serde_json::from_slice(&pipe.read(4096)?).map_err(|_| BAD.into())
}

fn authenticate(
    mut socket: TcpStream,
    uid: &str,
    password: &str,
    stop: Arc<AtomicBool>,
) -> R<(Pipe, bool)> {
    socket.set_nonblocking(false).map_err(|_| LOST)?;
    socket.set_nodelay(true).map_err(|_| LOST)?;
    let limit = Some(Duration::from_secs(5));
    socket
        .set_read_timeout(limit)
        .and_then(|_| socket.set_write_timeout(limit))
        .map_err(|_| LOST)?;
    let challenge = rand::<32>()?;
    let mut response = [0; 32];
    socket
        .write_all(&challenge)
        .and_then(|_| socket.read_exact(&mut response))
        .map_err(|_| LOST)?;
    let key = key(&derive(
        &format!("remote/2/{password}"),
        uid,
        &challenge,
        &response,
    ))?;
    let mut pipe = Pipe {
        socket,
        key,
        tx: 0,
        rx: 0,
        stop,
    };
    let start = receive_small(&mut pipe)?;
    if start["hello"] != 2 {
        return Err(BAD.into());
    }
    let sync = start["sync"].as_bool().ok_or(BAD)?;
    pipe.socket
        .set_read_timeout(Some(Duration::from_secs(18)))
        .map_err(|_| LOST)?;
    Ok((pipe, sync))
}

fn event(e: Event) -> Message {
    Message::Bridge(Action::Remote(e))
}
type Sink = UnboundedSender<Message>;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn missing_neighbors_do_not_change_selected_track() {
        let ids = vec!["11".to_string(),"22".to_string(),"33".to_string()];
        let tracks = vec![Track { id: "22".into(), ..Default::default() }];
        let (q, start) = resolve_selection(&ids,1,&tracks,&[]);
        assert_eq!(q[start].id,"22");
        assert!(resolve_selection(&ids,0,&tracks,&[]).0.is_empty());
    }

    #[test]
    fn selection_is_bounded_and_never_accepts_paths() {
        assert!(matches!(parse(&json!({"cmd":"jump","value":2,"trackId":"1","target":"3"})), Some(Request::Jump(_,2,_))));
        assert_eq!(parse(&json!({"cmd":"jump","value":9,"trackId":"1","target":"3"})), None);
        assert_eq!(parse(&json!({"cmd":"wave","seeds":["user:onyourwave"]})), Some(Request::Wave(vec!["user:onyourwave".into()])));
        assert_eq!(parse(&json!({"cmd":"wave","seeds":["file:///tmp"]})), None);
        let select = |ids: Vec<&str>, i: i32| parse(&json!({"cmd":"select","ids":ids,"index":i}));
        assert_eq!(select(vec!["1","42"],1), Some(Request::Select(vec!["1".into(),"42".into()],1,None,None, false)));
        for bad in ["", "file:///a", "../a", "1&2", "-1", "https://a"] {
            assert_eq!(select(vec![bad],0),None);
        }
        assert_eq!(select(vec!["1";65],0),None);
        assert_eq!(select(vec!["42"],1),None);
        assert_eq!(select(vec!["42"],-1),None);
        assert!(matches!(parse(&json!({"cmd":"select","ids":["42"],"index":0,"searchWave":true})),Some(Request::Select(_,0,None,None,true))));
        assert_eq!(parse(&json!({"cmd":"select","ids":["42","1"],"index":0,"searchWave":true})),None);
    }

    #[test]
    fn commands_are_limited_to_player_actions() {
        let cmd =
            |name: &str, n: i64, track: &str| parse(&json!({"cmd":name,"value":n,"trackId":track}));
        assert_eq!(cmd("volume", 0, ""), Some(Request::Volume(0)));
        assert_eq!(cmd("volume", 100, ""), Some(Request::Volume(100)));
        for invalid in [
            cmd("volume", 101, ""),
            cmd("volume", -1, ""),
            cmd("seek", -10, "1"),
            cmd("seek", 86_400_001, "1"),
            cmd("like", 0, ""),
            cmd("next", 1, "1"),
            cmd("open", 0, "1"),
        ] {
            assert_eq!(invalid, None);
        }
        let t = Track {
            duration: Duration::from_secs(8),
            ..Default::default()
        };
        assert!(matches!(control_message(Control::Seek(10_000),&t,true),
            Some(Message::Media(media::Event::Seek(d))) if d==t.duration));
        assert!(control_message(Control::Like, &t, false).is_none());
        assert!(matches!(
            control_message(Control::Like, &t, true),
            Some(Message::LikeCurrent)
        ));
    }

    #[test]
    fn stopping_invalidates_the_phone_and_discards_the_qr() {
        let stop = Arc::new(AtomicBool::new(false));
        let mut session = Session {
            stop: Some(stop.clone()),
            qr: render_qr("ASIS:2:192.168.10.8:23456789ABCDEFGH"),
            ..Default::default()
        };
        let id = session.generation;
        assert!(session.qr.is_some() && session.active());
        session.clear();
        assert!(stop.load(Ordering::Acquire) && !session.active() && session.qr.is_none());
        assert_ne!(session.generation, id);
    }

    #[test]
    #[ignore = "Run with PcRemoteLoopbackTest and a new isolated LOCALAPPDATA"]
    fn pc_remote_loopback() {
        let dir = std::path::PathBuf::from(std::env::var_os("ASIS_BRIDGE_QA").unwrap());
        assert_eq!(api::data_dir(), dir.join("ASIS"));
        assert!(dir.is_absolute() && !dir.join("ASIS").exists());
        fs::create_dir(dir.join("ASIS")).unwrap();
        let uid = "qa-handshake";
        let password = "ABCD2345EFGH6789";
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        fs::write(
            dir.join("port"),
            listener.local_addr().unwrap().port().to_string(),
        )
        .unwrap();
        let (tx, mut rx) = mpsc::unbounded();
        let stop = Arc::new(AtomicBool::new(false));
        let worker = thread::spawn(move || {
            for attempt in 0..3 {
                let (s, peer) = listener.accept().unwrap();
                let pair = authenticate(s, uid, password, stop.clone());
                if attempt < 2 {
                    assert!(pair.is_err());
                    continue;
                }
                let (pipe, sync) = pair.unwrap();
                assert!(sync);
                listener.set_nonblocking(true).unwrap();
                let _ = control_loop(listener, pipe, peer.ip(), uid.to_owned(), sync, 1, &tx);
                break;
            }
        });
        let start = Instant::now();
        let mut commands = Vec::new();
        let mut done = false;
        let mut connected = false;
        while !done || commands.len() < 9 {
            assert!(
                start.elapsed() < Duration::from_secs(60),
                "incomplete exchange"
            );
            let Ok(Message::Bridge(Action::Remote(event))) = rx.try_recv() else {
                thread::sleep(Duration::from_millis(5));
                continue;
            };
            match event {
                Event::Connected(1, true) => connected = true,
                Event::Query(1, cmd, reply) => {
                    assert!(connected);
                    if cmd == Request::Track("track".into(), Control::Pause) {
                        assert!(!done)
                    }
                    commands.push(cmd);
                    reply.send(json!({"select":true,"upcoming":[{"id":"22","title":"Next","artist":"ASIS"}],"trackId":"track","title":"Тест","artist":"ASIS","duration":90000,
                        "position":24000,"volume":12,"liked":false,"playing":false,"canLike":true})).unwrap();
                }
                Event::Synced(1, status) => {
                    assert!(status.contains("на ПК 1"), "{status}");
                    done = true;
                }
                _ => panic!("Unexpected test event"),
            }
        }
        assert_eq!(
            commands,
            vec![
                Request::Poll,
                Request::Select(vec!["11".into(),"22".into()], 1, None, None, false),
                Request::Wave(vec!["user:onyourwave".into()]),
                Request::Jump("track".into(), 1, "22".into()),
                Request::Select(vec!["22".into()], 0, Some(true), None, false),
                Request::Track("track".into(), Control::Pause),
                Request::Track("track".into(), Control::Seek(24000)),
                Request::Volume(12),
                Request::Track("track".into(), Control::Next)
            ]
        );
        worker.join().unwrap();
        assert_eq!(personal_song::list_with_mp3(uid).0.len(), 1);
    }
}

fn serve(
    listener: TcpListener,
    uid: String,
    password: String,
    stop: Arc<AtomicBool>,
    id: u64,
    tx: &Sink,
) -> R<()> {
    listener.set_nonblocking(true).map_err(|_| LOST)?;
    let expires = Instant::now() + Duration::from_secs(300);
    let (pipe, peer, sync) = loop {
        if stop.load(Ordering::Acquire) || Instant::now() >= expires {
            return Err(EXPIRED.into());
        }
        match listener.accept() {
            Ok((socket, peer)) if matches!(peer,SocketAddr::V4(a) if a.ip().is_private()) => {
                // Random LAN probes must neither gain access nor use up the QR code.
                if let Ok((pipe, sync)) = authenticate(socket, &uid, &password, stop.clone()) {
                    if Instant::now() >= expires {
                        return Err(EXPIRED.into());
                    }
                    break (pipe, peer.ip(), sync);
                }
            }
            Ok(_) => continue,
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                thread::sleep(Duration::from_millis(100))
            }
            Err(_) => return Err(LOST.into()),
        }
    };
    control_loop(listener, pipe, peer, uid, sync, id, tx)
}

fn control_loop(
    listener: TcpListener,
    mut pipe: Pipe,
    peer: std::net::IpAddr,
    uid: String,
    sync: bool,
    id: u64,
    tx: &Sink,
) -> R<()> {
    // The second socket reuses the already bound port, with its own single-use secret.
    // The file worker never blocks the request/response loop or the audio thread.
    if sync {
        let transfer = code()?;
        pipe.put(json!({"hello":2,"transfer":transfer}))?;
        let stop = pipe.stop.clone();
        let other = tx.clone();
        tx.unbounded_send(event(Event::Connected(id, true)))
            .map_err(|_| LOST)?;
        thread::spawn(move || {
            let result =
                exchange(listener, Some(peer), transfer, uid, true, stop).unwrap_or_else(|e| e);
            let _ = other.unbounded_send(event(Event::Synced(id, result)));
        });
    } else {
        drop(listener);
        pipe.put(json!({"hello":2}))?;
        tx.unbounded_send(event(Event::Connected(id, false)))
            .map_err(|_| LOST)?;
    }
    loop {
        let request = parse(&receive_small(&mut pipe)?).ok_or(BAD)?;
        let (reply, rx) = sync_channel(1);
        tx.unbounded_send(event(Event::Query(id, request, reply)))
            .map_err(|_| LOST)?;
        pipe.put(rx.recv_timeout(Duration::from_secs(5)).map_err(|_| LOST)?)?;
        thread::sleep(Duration::from_millis(25));
    }
}

fn control_message(control: Control, current: &Track, can_like: bool) -> Option<Message> {
    Some(match control {
        Control::Play => Message::Media(media::Event::Play),
        Control::Pause => Message::Media(media::Event::Pause),
        Control::Next => Message::Next,
        Control::Previous => Message::Previous,
        Control::Like if can_like => Message::LikeCurrent,
        Control::Dislike if can_like => Message::DislikeCurrent,
        Control::Repeat => Message::RepeatNext,
        Control::Shuffle => Message::ShuffleToggle,
        Control::Seek(ms) if !current.duration.is_zero() => Message::Media(media::Event::Seek(
            Duration::from_millis(ms).min(current.duration),
        )),
        _ => return None,
    })
}

impl App {
    fn remote_snapshot(&self, stale: bool) -> Value {
        let current = self.current_track().filter(|_| self.clip.is_none());
        let duration = current.map_or(0, |t| t.duration.as_millis().min(86_400_000) as u64);
        let pos = self
            .player
            .as_ref()
            .filter(|_| self.active)
            .map_or(self.position, |p| p.position());
        let volume = if self.muted {
            0.
        } else {
            volume_scale::position(self.volume)
        };
        let upcoming: Vec<_> = self.current.into_iter().flat_map(|i| self.queue.iter().skip(i + 1))
            .take(8).map(|t| json!({"id":t.id.chars().take(96).collect::<String>(),
                "title":t.title.chars().take(64).collect::<String>(), "artist":t.artists.chars().take(48).collect::<String>()})).collect();
        let (device,wave,sq)=self.output_profiles().unwrap_or_default();
        json!({
            "bluetoothName":device, "waveProfile":wave, "sqProfile":sq,
            "upcoming":upcoming,
            "shuffle":self.active_shuffle(),"repeat":match self.active_repeat() { Repeat::Off => 0, Repeat::One => 1, _ => 2 },
            "disliked":current.is_some_and(|t|self.disliked.contains(&t.id)),
            "select":true,"selection":self.bridge.remote.selection_status,
            "trackId":current.map_or("",|t|t.id.as_str()),
            "title":current.map(|t|t.title.chars().take(512).collect::<String>()).unwrap_or_default(),
            "artist":current.map(|t|t.artists.chars().take(512).collect::<String>()).unwrap_or_default(),
            "liked":current.is_some_and(|t|self.liked_set.contains(&t.id)),
            "canLike":current.is_some_and(|t|!self.offline && !personal_song::is_local(&t.id)),
            "playing":current.is_some() && self.is_playing(),
            "duration":duration,"position":pos.as_millis().min(duration as u128) as u64,
            "volume":(volume*100.).round() as u8,"stale":stale
        })
    }

    pub(super) fn remote_event(&mut self, e: Event, uid: String) -> Task<Message> {
        let s = &mut self.bridge.remote;
        match e {
            Event::Start if !s.active() && self.bridge.pending.is_none() => {
                let addr = match address() {
                    Ok(a) => a,
                    Err(e) => return self.notify(e),
                };
                let Ok(password) = code() else {
                    return self.notify("Не удалось создать код".into());
                };
                let Some(qr) = render_qr(&format!("ASIS:2:{addr}:{password}")) else {
                    return self.notify("Не удалось создать QR-код".into());
                };
                let Ok(listener) = TcpListener::bind((addr, PORT)) else {
                    return self.notify(
                        "Порт 46271 занят. Завершите другое подключение и повторите.".into(),
                    );
                };
                s.clear();
                let id = s.generation;
                let stop = Arc::new(AtomicBool::new(false));
                s.stop = Some(stop.clone());
                s.qr = Some(qr);
                s.status = format!("ПК {addr} · Код для одного телефона, действует 5 минут");
                let (tx, rx) = mpsc::unbounded();
                thread::spawn(move || {
                    let result = serve(listener, uid, password, stop, id, &tx);
                    let _ = tx.unbounded_send(event(Event::Closed(
                        id,
                        if result.err().as_deref() == Some(EXPIRED) {
                            EXPIRED.to_owned()
                        } else {
                            LOST.to_owned()
                        },
                    )));
                });
                return Task::stream(rx);
            }
            Event::Stop => {
                s.clear();
                return self.load_songs(uid);
            }
            Event::Connected(id, sync) if s.generation == id => {
                s.qr = None;
                s.status = "Телефон подключён · Управление активно".into();
                if sync {
                    s.files = "Личная библиотека сверяется в фоне".into()
                }
            }
            Event::Synced(id, result) if s.generation == id => {
                s.files = result;
                self.manual.invalidate();
                self.covers.retain(|id, _| !personal_song::is_local(id));
                return self.load_songs(uid);
            }
            Event::Closed(id, reason) if s.generation == id => {
                s.clear();
                s.status = reason;
                return self.load_songs(uid);
            }
            Event::Selected(id, seq, owner, mut tracks, index, insert, shuffle, search)
                if s.generation == id && s.selection == seq && s.active() && owner == uid => {
                if !tracks.get(index).is_some_and(Self::is_track_playable) {
                    s.selection_status = "missing";
                    return Task::none();
                }
                s.selection_status = "";
                if let Some(next) = insert.filter(|_| self.current.is_some()) {
                    if next { tracks.reverse(); }
                    let mut tasks = Vec::new();
                    for t in tracks {
                        tasks.push(self.update(if next { Message::PlayNext(t) } else { Message::PlayLast(t) }));
                    }
                    return Task::batch(tasks);
                }
                if search { return self.play_search_song(tracks.remove(index)); }
                if let Some(enabled) = shuffle { self.shuffle = enabled; }
                return self.play_list(tracks, "С телефона".into(), index);
            }
            Event::Query(id, Request::Wave(seeds), reply) if s.generation == id && s.active() => {
                s.selection = s.selection.wrapping_add(1);
                s.selection_status = "";
                let task = self.update(Message::WaveStartSeeds(seeds, None));
                let _ = reply.try_send(self.remote_snapshot(false));
                return task;
            }
            Event::Query(id, Request::Select(ids, index, insert, shuffle, search), reply) if s.generation == id && s.active() => {
                s.selection = s.selection.wrapping_add(1);
                let seq = s.selection;
                s.selection_status = "loading";
                let _ = reply.try_send(self.remote_snapshot(false));
                let owner = uid.clone();
                let token = self.token().filter(|_| !self.offline);
                let saved: Vec<_> = self.download_tracks.iter().chain(self.queue.iter())
                    .filter(|t| ids.contains(&t.id)).cloned().collect();
                return Task::perform(background(move || {
                    let catalog = token.and_then(|key| api::tracks_by_ids(&ids, &key).ok()).unwrap_or_default();
                    resolve_selection(&ids, index, &saved, &catalog)
                }), move |(tracks, start)| event(Event::Selected(id, seq, owner.clone(), tracks, start, insert, shuffle, search)));
            }
            Event::Query(id, cmd, reply) if s.generation == id && s.active() => {
                if matches!(cmd, Request::Jump(..) | Request::Track(_, Control::Next | Control::Previous | Control::Pause | Control::Play)) {
                    s.selection = s.selection.wrapping_add(1);
                    s.selection_status = "";
                }
                let poll = cmd == Request::Poll;
                let action = match cmd {
                    Request::Jump(from, offset, target) => self.current.filter(|&i| self.queue.get(i).is_some_and(|t| t.id == from))
                        .map(|i| i + offset).filter(|&i| self.queue.get(i).is_some_and(|t| t.id == target))
                        .map(Message::QueuePlay),
                    Request::Volume(n) => {
                        Some(Message::Volume(volume_scale::gain(n as f32 / 100.)))
                    }
                    Request::Track(expected, control) if self.clip.is_none() => self
                        .current_track()
                        .filter(|t| t.id == expected)
                        .and_then(|t| {
                            control_message(
                                control,
                                t,
                                !self.offline && !personal_song::is_local(&t.id),
                            )
                        }),
                    _ => None,
                };
                let stale = !poll && action.is_none();
                let task = action.map_or_else(Task::none, |m| self.update(m));
                let _ = reply.try_send(self.remote_snapshot(stale));
                return task;
            }
            _ => {}
        }
        Task::none()
    }

    pub(crate) fn remote_settings(&self) -> Element<'_, Message> {
        let s = &self.bridge.remote;
        let mut body=column![
            self.explain("Пульт телефона по Wi-Fi","В ASIS на телефоне откройте «Пульт компьютера». Войдите в тот же аккаунт и подключитесь к одной сети. Музыка останется на ПК."),
            text("На телефоне можно также включить фоновый обмен личными записями в обе стороны. При совпадении аудио приоритет у данных ПК. Входящий порт TCP 46271.").size(14).color(ui::c().muted)
        ].spacing(10);
        if let Some(qr) = &s.qr {
            body = body.push(iced::widget::image(qr.clone()).width(202).height(202));
        }
        for line in [&s.status, &s.files] {
            if !line.is_empty() {
                body = body.push(text(line.as_str()).color(ui::c().accent).size(14));
            }
        }
        let (label, action) = if s.active() {
            (
                if s.qr.is_some() {
                    "Отменить подключение"
                } else {
                    "Отключить телефон"
                },
                Event::Stop,
            )
        } else {
            ("Показать QR-код пульта", Event::Start)
        };
        body.push(
            button(text(label))
                .padding([9, 16])
                .style(ui::secondary)
                .on_press_maybe(
                    (self.uid.is_some() && self.bridge.pending.is_none()).then_some(event(action)),
                ),
        )
        .into()
    }
}
