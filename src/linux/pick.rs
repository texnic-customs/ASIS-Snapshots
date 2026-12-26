//! GtkFileChooserNative uses the desktop portal with a GTK fallback. A GTK
//! event loop cannot be created on an iced worker thread, so use a helper.
use std::{io::Write, os::unix::ffi::OsStrExt, path::PathBuf, process::Command};

pub fn run() {
    use gtk::{prelude::*, FileChooserAction, FileChooserNative, FileFilter, ResponseType};
    let args: Vec<_> = std::env::args().skip(2).collect();
    if args.len() != 3 || gtk::init().is_err() {
        return;
    }
    let action = if args[0] == "folder" {
        FileChooserAction::SelectFolder
    } else {
        FileChooserAction::Open
    };
    let picker = FileChooserNative::new(
        Some(&args[1]),
        None::<&gtk::Window>,
        action,
        Some("Выбрать"),
        Some("Отмена"),
    );
    picker.set_select_multiple(args[0] == "multiple");
    if !args[2].is_empty() {
        let filter = FileFilter::new();
        filter.set_name(Some(&args[2]));
        for ext in args[2].split_whitespace() {
            let pat = ext
                .chars()
                .map(|ch| {
                    if ch.is_ascii_alphabetic() {
                        format!("[{}{}]", ch, ch.to_ascii_uppercase())
                    } else {
                        ch.to_string()
                    }
                })
                .collect::<String>();
            filter.add_pattern(&format!("*.{pat}"));
        }
        picker.add_filter(filter);
    }
    if picker.run() != ResponseType::Accept {
        return;
    }
    let mut out = std::io::stdout().lock();
    for file in picker.filenames() {
        if out
            .write_all(file.as_os_str().as_bytes())
            .and_then(|_| out.write_all(&[0]))
            .is_err()
        {
            break;
        }
    }
}
fn paths(data: &[u8]) -> Vec<PathBuf> {
    data.split(|b| *b == 0)
        .map(|p| PathBuf::from(std::ffi::OsStr::from_bytes(p)))
        .filter(|p| p.is_absolute())
        .collect()
}
fn choose(mode: &str, title: &str, ext: &str) -> Vec<PathBuf> {
    std::env::current_exe()
        .and_then(|exe| {
            Command::new(exe)
                .env("GTK_USE_PORTAL", "1")
                .args(["--asis-picker", mode, title, ext])
                .output()
        })
        .ok()
        .filter(|out| out.status.success())
        .map(|out| paths(&out.stdout))
        .unwrap_or_default()
}
pub fn folder(_: Option<isize>, title: &str) -> Option<PathBuf> {
    choose("folder", title, "").pop()
}
pub fn image(_: Option<isize>, title: &str) -> Option<PathBuf> {
    choose("one", title, "jpg jpeg png webp").pop()
}
pub fn sq_archive(_: Option<isize>) -> Option<PathBuf> {
    choose("one", "Эталоны SQ", "zip").pop()
}
pub fn finder_manifest(_: Option<isize>) -> Option<PathBuf> {
    choose("one", "Открыть manifest.json из ASIS Finder", "json").pop()
}
pub fn library_mp3(_: Option<isize>) -> Option<PathBuf> {
    choose("one", "Запись для библиотеки", "mp3").pop()
}
pub fn song(_: Option<isize>) -> Option<PathBuf> {
    choose("one", "Личная запись", "mp3").pop()
}
pub fn song_cover(owner: Option<isize>) -> Option<PathBuf> {
    image(owner, "Обложка")
}
pub fn song_text(_: Option<isize>) -> Option<PathBuf> {
    choose("one", "Текст песни", "txt lrc").pop()
}
pub fn audio(_: Option<isize>, title: &str) -> Vec<PathBuf> {
    choose("multiple", title, "mp3 wav flac m4a aac")
}
pub fn mp3(_: Option<isize>) -> Vec<PathBuf> {
    choose("multiple", "Добавить в мои треки", "mp3")
}
#[test]
fn handles_spaces_cyrillic_newlines_and_non_utf8() {
    let mut bytes = "/музыка/мой трек.mp3\0/one\nline\0relative\0"
        .as_bytes()
        .to_vec();
    bytes.extend(b"/file\xff\0");
    let list = paths(&bytes);
    assert_eq!(list.len(), 3);
    assert_eq!(list[2].as_os_str().as_bytes(), b"/file\xff");
}
