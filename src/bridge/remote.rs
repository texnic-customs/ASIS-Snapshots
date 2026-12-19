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
        self.files.clear();
    }
}

#[derive(Clone, Debug)]
pub(crate) enum Event {
    Start,
    Stop,
    Connected(u64, bool),
    Synced(u64, String),
    Query(u64, Request, SyncSender<Value>),
    Closed(u64, String),
}

#[derive(Clone, Debug, PartialEq)]
pub(crate) enum Request {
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
    Seek(u64),
}

fn parse(data: &Value) -> Option<Request> {
    let cmd = data["cmd"].as_str()?;
    if cmd == "poll" {
        return Some(Request::Poll);
    }
    let n = data["value"].as_u64()?;
    let id = data["trackId"].as_str()?;
    if cmd == "volume" {
        return (id.is_empty() && n <= 100).then_some(Request::Volume(n as u8));
    }
    if id.trim().is_empty() || id.encode_utf16().count() > 512 {
        return None;
    }
    let action = match (cmd, n) {
        ("play", 0) => Control::Play,
        ("pause", 0) => Control::Pause,
        ("next", 0) => Control::Next,
        ("previous", 0) => Control::Previous,
        ("like", 0) => Control::Like,
        ("seek", 0..=86_400_000) => Control::Seek(n),
        _ => return None,
    };
    Some(Request::Track(id.to_owned(), action))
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
        while !done || commands.len() < 5 {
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
                    reply.send(json!({"trackId":"track","title":"Тест","artist":"ASIS","duration":90000,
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
        json!({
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
            Event::Query(id, cmd, reply) if s.generation == id && s.active() => {
                let poll = cmd == Request::Poll;
                let action = match cmd {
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
