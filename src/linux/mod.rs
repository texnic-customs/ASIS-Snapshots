//! Native Linux integration. GTK helpers use a separate event loop.
pub mod audio;
use std::{
    env, fs, io,
    path::{Path, PathBuf},
    process::Command,
    sync::OnceLock,
    time::Duration,
};

pub fn home() -> PathBuf {
    absolute("HOME").expect("Задайте абсолютный путь HOME для ASIS")
}
fn absolute(key: &str) -> Option<PathBuf> {
    env::var_os(key)
        .map(PathBuf::from)
        .filter(|p| p.is_absolute())
}
fn xdg(key: &str, default: &str) -> PathBuf {
    absolute(key)
        .unwrap_or_else(|| home().join(default))
        .join("asis-music")
}
pub fn data_dir() -> PathBuf {
    xdg("XDG_DATA_HOME", ".local/share")
}
pub fn config_dir() -> PathBuf {
    xdg("XDG_CONFIG_HOME", ".config")
}
pub fn state_dir() -> PathBuf {
    xdg("XDG_STATE_HOME", ".local/state")
}
pub fn cache_dir() -> PathBuf {
    xdg("XDG_CACHE_HOME", ".cache")
}

pub fn startup() -> bool {
    if unsafe { libc::geteuid() } == 0 {
        eprintln!("Откройте ASIS из обычной учётной записи");
        return true;
    }
    unsafe {
        libc::umask(0o077);
    }
    if env::args().nth(1).as_deref() == Some("--asis-picker") {
        crate::pick::run();
        return true;
    }
    if env::args().nth(1).as_deref() == Some("--version") {
        println!(
            "ASIS {} Linux {}",
            crate::update::VERSION,
            env::consts::ARCH
        );
        return true;
    }
    false
}
pub fn local_time() -> libc::tm {
    unsafe {
        let mut result = std::mem::zeroed();
        let now = libc::time(std::ptr::null_mut());
        libc::localtime_r(&now, &mut result);
        result
    }
}
pub fn local_today() -> (i32, u32, u32) {
    let t = local_time();
    (1900 + t.tm_year, (1 + t.tm_mon) as u32, t.tm_mday as u32)
}
pub fn system_light() -> bool {
    static LIGHT: OnceLock<bool> = OnceLock::new();
    *LIGHT.get_or_init(|| {
        Command::new("gsettings")
            .args(["get", "org.gnome.desktop.interface", "color-scheme"])
            .output()
            .is_ok_and(|o| {
                o.status.success() && String::from_utf8_lossy(&o.stdout).contains("prefer-light")
            })
    })
}
pub fn wait_for_exit(pid: u32) {
    let path = PathBuf::from(format!("/proc/{pid}"));
    for _ in 0..100 {
        if !path.exists() {
            break;
        }
        std::thread::sleep(Duration::from_millis(100));
    }
}
fn launch(path: &std::ffi::OsStr) -> io::Result<()> {
    let mut child = Command::new("xdg-open").arg(path).spawn()?;
    std::thread::spawn(move || {
        let _ = child.wait();
    });
    Ok(())
}
pub fn reveal(path: &Path) {
    if path.is_absolute() {
        let _ = launch(path.as_os_str());
    }
}
pub fn open_in_browser(url: &str) -> Result<(), String> {
    if !url.starts_with("https://") || url.chars().any(|c| c.is_control()) {
        return Err("Проверьте адрес ссылки".into());
    }
    launch(url.as_ref()).map_err(|_| "Не удалось открыть браузер".into())
}
fn desktop_file(path: &Path) -> Result<String, String> {
    let s = path
        .to_str()
        .filter(|s| !s.chars().any(char::is_control) && path.is_absolute())
        .ok_or("Недопустимый путь ASIS")?;
    let quoted = s
        .replace('\\', "\\\\\\\\")
        .replace('"', "\\\\\"")
        .replace('$', "\\\\$")
        .replace('\u{60}', "\\\\\u{60}")
        .replace('%', "%%");
    Ok(format!("[Desktop Entry]\nType=Application\nName=ASIS\nExec=\"{quoted}\" %u\nIcon=asis-music\nTerminal=false\nCategories=AudioVideo;Audio;Player;\nMimeType=x-scheme-handler/asis;x-scheme-handler/yandexmusic;\n"))
}
fn desktop() -> Result<String, String> {
    let exe = absolute("APPIMAGE")
        .or_else(|| env::current_exe().ok())
        .ok_or("Нет пути к ASIS")?;
    desktop_file(&exe)
}
pub fn set_autostart(on: bool) -> Result<(), String> {
    let dir = config_dir().with_file_name("autostart");
    let file = dir.join("asis-music.desktop");
    if !on {
        return match fs::remove_file(file) {
            Ok(()) => Ok(()),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(e.to_string()),
        };
    }
    let data = desktop()?;
    fs::create_dir_all(dir)
        .and_then(|_| fs::write(file, data))
        .map_err(|e| e.to_string())
}
pub mod protocol {
    use super::*;
    fn file() -> PathBuf {
        data_dir()
            .with_file_name("applications")
            .join("asis-music.desktop")
    }
    pub fn register_own() {
        if absolute("APPIMAGE").is_none() {
            return;
        }
        let Ok(text) = desktop() else { return };
        let path = file();
        let _ = fs::create_dir_all(path.parent().unwrap()).and_then(|_| fs::write(path, text));
        let icons = data_dir()
            .with_file_name("icons")
            .join("hicolor/256x256/apps");
        let _ = fs::create_dir_all(&icons).and_then(|_| {
            fs::write(
                icons.join("asis-music.png"),
                include_bytes!("../../assets/tune.png"),
            )
        });
    }
    pub fn remove_own() {
        let _ = fs::remove_file(file());
    }
    pub fn set_yandex(on: bool) -> Result<(), String> {
        const MIME: &str = "x-scheme-handler/yandexmusic";
        const ID: &str = "asis-music.desktop";
        let saved = config_dir().join("previous-yandex-handler");
        let current = Command::new("xdg-mime")
            .args(["query", "default", MIME])
            .output()
            .map_err(|e| e.to_string())?;
        let current = String::from_utf8_lossy(&current.stdout).trim().to_owned();
        if (current == ID) == on {
            return Ok(());
        }
        let valid = |id: &str| {
            id.ends_with(".desktop")
                && !id.starts_with('-')
                && id
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
        };
        let target = if on {
            fs::create_dir_all(config_dir())
                .and_then(|_| fs::write(&saved, &current))
                .map_err(|e| e.to_string())?;
            ID.to_string()
        } else {
            fs::read_to_string(&saved).unwrap_or_default()
        };
        if !valid(&target) {
            return Err("Выберите обработчик ссылок в настройках рабочего стола".into());
        }
        if Command::new("xdg-mime")
            .args(["default", &target, MIME])
            .status()
            .is_ok_and(|s| s.success())
        {
            Ok(())
        } else {
            Err("Система не изменила обработчик ссылок".into())
        }
    }
}
// The compositor owns decorations, focus, DPI scaling and window placement.
pub mod caption {
    pub const HEIGHT: f32 = 0.;
    pub const BUTTON: f32 = 0.;
    pub fn set_hidden(_: bool) {}
    pub fn hidden() -> bool {
        true
    }
    pub fn active() -> bool {
        true
    }
    pub fn visible() -> bool {
        true
    }
    pub fn zoomed(_: isize) -> bool {
        false
    }
    pub fn max_state() -> (bool, bool) {
        (false, false)
    }
    pub fn events() -> impl iced::futures::Stream<Item = ()> {
        iced::futures::stream::pending()
    }
}
// GNOME does not expose a persistent tray by default. Keep the native window
// reachable via the task switcher and MPRIS, and let Close always quit.
pub mod tray {
    use std::{
        process::{Child, Command, Stdio},
        sync::Mutex,
    };
    pub const ICON: &[u8] = include_bytes!("../../assets/tune.png");
    #[derive(Debug, Clone)]
    pub enum Event {
        Show,
        Settings,
        Restart,
        Toggle,
        Next,
        Previous,
        Quit,
    }
    pub fn events() -> impl iced::futures::Stream<Item = Event> {
        iced::futures::stream::pending()
    }
    static INHIBITOR: Mutex<(bool, Option<Child>)> = Mutex::new((false, None));
    pub fn sync(playing: bool, _light: bool) {
        let mut state = INHIBITOR.lock().unwrap();
        if state.0 == playing {
            return;
        }
        state.0 = playing;
        if playing {
            state.1 = Command::new("systemd-inhibit")
                .args([
                    "--what=idle",
                    "--who=ASIS",
                    "--why=Music playback",
                    "--mode=block",
                    "/usr/bin/cat",
                ])
                .stdin(Stdio::piped())
                .stderr(Stdio::null())
                .stdout(Stdio::null())
                .spawn()
                .ok();
        } else if let Some(mut cmd) = state.1.take() {
            drop(cmd.stdin.take());
            std::thread::spawn(move || {
                let _ = cmd.wait();
            });
        }
    }
    pub fn remove() {
        sync(false, false)
    }
}

#[test]
fn desktop_escapes_paths_and_rejects_line_breaks() {
    assert!(desktop_file(Path::new("/папка/ASIS 100%.AppImage"))
        .unwrap()
        .contains("\"/папка/ASIS 100%%.AppImage\" %u"));
    assert!(desktop_file(Path::new("/tmp/foo\nExec=unsafe")).is_err());
    assert!(desktop_file(Path::new("relative")).is_err());
}
