//! Вход как в оригинальном клиенте: страница OAuth Яндекса возвращает токен на адрес
//! music-application://desktop/oauth. Окно входа живёт в отдельном процессе: когда он
//! закрывается, память WebView2 освобождается, а основное окно о нём не знает.

use tao::dpi::LogicalSize;
use tao::event::{Event, WindowEvent};
use tao::event_loop::{ControlFlow, EventLoop};
use tao::window::WindowBuilder;
use wry::{NewWindowResponse, WebContext, WebViewBuilder};

use crate::api;

const AUTHORIZE: &str = "https://oauth.yandex.ru/authorize";
const CLIENT_ID: &str = "97fe03033fa34407ac9bcf91d5afed5b";
const REDIRECT: &str = "music-application://desktop/oauth";

fn encode(value: &str) -> String {
    value.bytes().fold(String::new(), |mut out, b| {
        if b.is_ascii_alphanumeric() || b"-_.~".contains(&b) {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
        out
    })
}

fn authorize_url(state: &str) -> String {
    format!(
        "{AUTHORIZE}?response_type=token&display=popup&scope=music:content&scope=music:read&scope=music:write&client_id={CLIENT_ID}&redirect_uri={}&state={state}&origin=music_desktop&language=ru",
        encode(REDIRECT)
    )
}

// Only top-level Yandex sign-in pages may open here. Do not rely on a suffix
// match, which could accept userinfo or a look-alike host.
fn login_navigation(url: &str) -> bool {
    if url.bytes().any(|b| b.is_ascii_control() || matches!(b, b' ' | b'\\')) {
        return false;
    }
    let Some(rest) = url.strip_prefix("https://") else { return false };
    let host = rest.split(['/', '?', '#']).next().unwrap_or_default();
    matches!(host,
        "oauth.yandex.ru" | "oauth.yandex.com"
        | "passport.yandex.ru" | "passport.yandex.com"
        | "id.yandex.ru" | "id.yandex.com"
        | "passport.yandex.by" | "passport.yandex.kz" | "passport.yandex.com.tr"
    )
}

// Only decode already isolated token bytes. Never decode a URL before
// validating its authority, redirect path, query and parameter boundaries.
fn decode_token(raw: &str) -> Option<String> {
    if raw.len() > 3 * 8192 { return None; }
    let mut bytes = raw.bytes();
    let mut token = String::new();
    while let Some(mut byte) = bytes.next() {
        if byte == b'%' {
            let hi = char::from(bytes.next()?).to_digit(16)?;
            let lo = char::from(bytes.next()?).to_digit(16)?;
            byte = (hi * 16 + lo) as u8;
        }
        token.push(char::from(byte));
    }
    api::valid_token(&token).then_some(token)
}

fn parse_token(url: &str, state: &str) -> Option<String> {
    let (destination, fragment) = url.split_once('#')?;
    if state.is_empty() || fragment.contains('#') ||
        !matches!(destination.strip_prefix(REDIRECT)?, "" | "?language=ru") {
        return None;
    }
    let mut received = None;
    let mut token = None;
    for pair in fragment.split('&') {
        let (key, value) = pair.split_once('=')?;
        if key.is_empty() || !key.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_') {
            return None;
        }
        match key {
            "state" if received.is_none() => received = Some(value),
            "access_token" if token.is_none() => token = Some(value),
            "error" | "error_description" | "state" | "access_token" => return None,
            _ => {}
        }
    }
    if received? != state { return None; }
    decode_token(token?)
}

/// Показывает окно входа и завершает процесс: 0 — токен сохранён, 1 — вход не удался.
pub fn run() -> ! {
    let Ok(state) = api::login_nonce() else { std::process::exit(1) };
    let event_loop = EventLoop::new();
    let window = WindowBuilder::new()
        .with_title("ASIS · Вход в Яндекс")
        .with_inner_size(LogicalSize::new(480.0, 720.0))
        .build(&event_loop)
        .expect("окно входа");
    let mut context = WebContext::new(Some(api::login_data_dir()));
    let builder = WebViewBuilder::new_with_web_context(&mut context)
        .with_url(authorize_url(&state))
        .with_incognito(true)
        .with_devtools(false)
        .with_new_window_req_handler(|_, _| NewWindowResponse::Deny)
        .with_navigation_handler(move |url| {
            if !url.starts_with("music-application:") {
                return login_navigation(&url);
            }
            let saved = parse_token(&url, &state).is_some_and(|token| {
                #[cfg(windows)]
                { api::save_token(&token).is_ok() }
                #[cfg(target_os="linux")]
                { deliver(&token) }
            });
            std::process::exit(if saved { 0 } else { 1 });
        });
    #[cfg(windows)]
    let _webview = builder.build(&window).expect("WebView2 для входа");
    #[cfg(target_os="linux")]
    let _webview = {
        use tao::platform::unix::WindowExtUnix;
        use wry::WebViewBuilderExtUnix;
        let Some(vbox)=window.default_vbox() else { std::process::exit(1) };
        let Ok(view)=builder.build_gtk(vbox) else { std::process::exit(1) };
        view
    };
    event_loop.run(move |event, _, flow| {
        *flow = ControlFlow::Wait;
        if let Event::WindowEvent { event: WindowEvent::CloseRequested, .. } = event {
            std::process::exit(1);
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_token_only_with_our_state() {
        let url = "music-application://desktop/oauth?language=ru#access_token=abc&token_type=bearer&expires_in=100&state=s1";
        assert_eq!(parse_token(url, "s1").as_deref(), Some("abc"));
        assert_eq!(parse_token(url, "s2"), None);
        assert_eq!(parse_token("music-application://desktop/oauth#error=access_denied&state=s1", "s1"), None);
    }

    #[test]
    fn login_only_allows_trusted_https_hosts() {
        assert!(login_navigation(AUTHORIZE));
        assert!(login_navigation("https://passport.yandex.ru/auth?retpath=example"));
        for url in [
            "http://oauth.yandex.ru/authorize", "file:///test", "javascript:void(0)",
            "https://oauth.yandex.ru.invalid/", "https://passport.yandex.ru@invalid/",
            "https://id.yandex.ru:4443/", "https://passport.yandex.ru\\@example.invalid/",
        ] {
            assert!(!login_navigation(url));
        }
    }

    #[test]
    fn callback_requires_exact_destination_and_unique_parameters() {
        let valid = format!("{REDIRECT}#state=one&access_token=a%2Bb%3D");
        assert_eq!(parse_token(&valid, "one").as_deref(), Some("a+b="));
        for url in [
            "music-application://other/oauth#state=one&access_token=a",
            "music-application://desktop/oauth/path#state=one&access_token=a",
            "music-application://desktop/oauth?state=one#state=one&access_token=a",
            "https://oauth.yandex.ru/#state=one&access_token=a",
            "music-application://desktop/oauth#state=one&state=two&access_token=a",
            "music-application://desktop/oauth#state=one&access_token=a&access_token=b",
            "music-application://desktop/oauth#state=one&access_token=a&error=denied",
            "music-application://desktop/oauth#state=one&access_token=x%0D%0Ay",
            "music-application://desktop/oauth#state=one&access_token=",
            "music-application://desktop/oauth#access_token=a",
        ] {
            assert_eq!(parse_token(url, "one"), None);
        }
    }

    #[test]
    fn fresh_state_is_unique_and_url_safe() {
        let first = api::login_nonce().unwrap();
        assert_ne!(first, api::login_nonce().unwrap());
        assert_eq!(first.len(), 43);
        assert_eq!(encode(&first), first);
    }

    #[test]
    fn url_encodes_redirect() {
        assert!(authorize_url("s").contains("redirect_uri=music-application%3A%2F%2Fdesktop%2Foauth&"));
    }
}

// The login subprocess returns its result only over an anonymous socket pair
// to the same executable. No token in arguments, environment, disk or logs.
#[cfg(target_os="linux")]
fn deliver(token:&str)->bool{
    use std::{io::Write,os::{unix::net::UnixStream,fd::FromRawFd}};
    let parent=unsafe{libc::getppid()};
    let Ok(owner)=std::fs::read_link(format!("/proc/{parent}/exe")) else{return false};
    if std::env::current_exe().ok().as_ref()!=Some(&owner){return false}
    let mut credentials:libc::ucred=unsafe{std::mem::zeroed()};
    let mut len=std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    let status=unsafe{libc::getsockopt(0,libc::SOL_SOCKET,libc::SO_PEERCRED,std::ptr::addr_of_mut!(credentials).cast(),&mut len)};
    if status!=0 || credentials.pid!=parent {return false}
    let fd=unsafe{libc::dup(0)};
    if fd<0{return false}
    unsafe{UnixStream::from_raw_fd(fd)}.write_all(token.as_bytes()).is_ok()
}

#[cfg(target_os="linux")]
pub fn child()->bool{
    use std::{io::Read,os::{unix::net::UnixStream,fd::OwnedFd},process::{Command,Stdio}};
    let Ok((child,reader))=UnixStream::pair() else{return false};
    let Ok(exe)=std::env::current_exe() else{return false};
    let run=Command::new(exe).arg("--login").stdin(OwnedFd::from(child)).stdout(Stdio::null()).stderr(Stdio::null()).status();
    if !run.is_ok_and(|s|s.success()){return false}
    let mut token=String::new();
    let _=reader.set_read_timeout(Some(std::time::Duration::from_secs(2)));
    if reader.take(8193).read_to_string(&mut token).is_err() || !api::valid_token(&token){return false}
    if api::save_token(&token).is_err(){api::remember(token)}
    true
}
