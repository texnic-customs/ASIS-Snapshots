//! An abstract Unix socket is atomically bound and removed by the kernel on
//! crash. Authenticate both peers by uid before transferring any link.
use iced::futures::{channel::mpsc, stream, Stream, StreamExt};
use std::{
    io::{Read, Write},
    os::{
        fd::AsRawFd,
        linux::net::SocketAddrExt,
        unix::net::{SocketAddr, UnixListener, UnixStream},
    },
    sync::{Mutex, OnceLock},
    time::Duration,
};

static OWNER: OnceLock<Mutex<Option<UnixListener>>> = OnceLock::new();
pub(crate) fn same_user(stream: &UnixStream) -> bool {
    unsafe {
        let mut user: libc::ucred = std::mem::zeroed();
        let mut len = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
        libc::getsockopt(
            stream.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            std::ptr::addr_of_mut!(user).cast(),
            &mut len,
        ) == 0
            && user.uid == libc::geteuid()
    }
}
pub fn forward(link: &str) -> bool {
    let name = format!("asis-music.{}", unsafe { libc::geteuid() });
    let Ok(addr) = SocketAddr::from_abstract_name(name.as_bytes()) else {
        return false;
    };
    if let Ok(listener) = UnixListener::bind_addr(&addr) {
        let _ = OWNER.set(Mutex::new(Some(listener)));
        return false;
    }
    if link.len() > 8192 {
        return true;
    }
    let Ok(mut stream) = UnixStream::connect_addr(&addr) else {
        return false;
    };
    if !same_user(&stream) {
        return false;
    }
    let _ = stream.set_write_timeout(Some(Duration::from_secs(1)));
    stream.write_all(link.as_bytes()).is_ok()
}
pub fn links() -> impl Stream<Item = String> {
    let Some(listener) = OWNER.get().and_then(|o| o.lock().ok()?.take()) else {
        return stream::pending().left_stream();
    };
    let (tx, rx) = mpsc::unbounded();
    std::thread::spawn(move || {
        for conn in listener.incoming().flatten() {
            if !same_user(&conn) {
                continue;
            }
            let _ = conn.set_read_timeout(Some(Duration::from_secs(1)));
            let mut link = String::new();
            if conn.take(8193).read_to_string(&mut link).is_ok()
                && link.len() <= 8192
                && (link.is_empty() || crate::api::parse_link(&link).is_some())
                && tx.unbounded_send(link).is_err()
            {
                break;
            }
        }
    });
    rx.right_stream()
}
#[test]
fn verifies_local_peer() {
    let (a, b) = UnixStream::pair().unwrap();
    assert!(same_user(&a) && same_user(&b));
}
