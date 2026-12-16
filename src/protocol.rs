//! ASIS регистрирует свой протокол только для текущего пользователя.
//! Протокол Яндекс Музыки можно переключить вручную в настройках.

use windows_sys::Win32::Foundation::ERROR_FILE_NOT_FOUND;
use windows_sys::Win32::System::Registry::{RegCloseKey, RegDeleteTreeW, RegGetValueW, RegOpenKeyExW,
    RegSetKeyValueW, HKEY_CLASSES_ROOT, HKEY_CURRENT_USER, KEY_READ, REG_SZ, RRF_RT_REG_SZ};

const OWN: &str = "asis";
const YANDEX: &str = "yandexmusic";

fn wide(text: &str) -> Vec<u16> {
    text.encode_utf16().chain([0]).collect()
}

fn classes(scheme: &str, sub: &str) -> String {
    if sub.is_empty() { format!("Software\\Classes\\{scheme}") } else { format!("Software\\Classes\\{scheme}\\{sub}") }
}

/// Строковое значение; `None` — нет ключа или значения.
fn get(key: &str, name: &str) -> Option<String> {
    let (key, name) = (wide(key), wide(name));
    let name_ptr = if name.len() > 1 { name.as_ptr() } else { std::ptr::null() };
    let mut size = 0u32;
    // SAFETY: строки оканчиваются нулём; первый вызов узнаёт размер, второй читает.
    unsafe {
        if RegGetValueW(HKEY_CURRENT_USER, key.as_ptr(), name_ptr, RRF_RT_REG_SZ, std::ptr::null_mut(), std::ptr::null_mut(), &mut size) != 0 {
            return None;
        }
        let mut buffer = vec![0u16; (size as usize).div_ceil(2)];
        if RegGetValueW(HKEY_CURRENT_USER, key.as_ptr(), name_ptr, RRF_RT_REG_SZ, std::ptr::null_mut(), buffer.as_mut_ptr().cast(), &mut size) != 0 {
            return None;
        }
        let end = buffer.iter().position(|&c| c == 0).unwrap_or(buffer.len());
        Some(String::from_utf16_lossy(&buffer[..end]))
    }
}

fn set(key: &str, name: &str, value: &str) -> Result<(), String> {
    let (key, name, value) = (wide(key), wide(name), wide(value));
    let name_ptr = if name.len() > 1 { name.as_ptr() } else { std::ptr::null() };
    // SAFETY: строки оканчиваются нулём, длина значения — в байтах вместе с нулём.
    let status = unsafe { RegSetKeyValueW(HKEY_CURRENT_USER, key.as_ptr(), name_ptr, REG_SZ, value.as_ptr().cast(), (value.len() * 2) as u32) };
    if status == 0 { Ok(()) } else { Err(format!("Не удалось записать ссылки в реестр ({status})")) }
}

/// Команда запуска Tune со ссылкой.
fn command() -> Result<String, String> {
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    Ok(format!("\"{}\" \"%1\"", exe.display()))
}

fn handler(scheme: &str) -> Option<String> {
    get(&classes(scheme, "shell\\open\\command"), "")
}

fn write(scheme: &str) -> Result<(), String> {
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    set(&classes(scheme, ""), "", "URL:ASIS")?;
    set(&classes(scheme, ""), "URL Protocol", "")?;
    set(&classes(scheme, "DefaultIcon"), "", &format!("\"{}\",0", exe.display()))?;
    set(&classes(scheme, "shell\\open\\command"), "", &command()?)
}

/// Обработчик — это Tune (возможно, из другой папки).
fn is_tune(command: &str) -> bool {
    command.split('"').nth(1).and_then(|path| std::path::Path::new(path).file_name())
        .is_some_and(|name| {
            let name = name.to_string_lossy().to_lowercase();
            name == "asis.exe" || name == "asis-windows.exe" || (name.starts_with("asis-") && name.ends_with("-windows-x64.exe"))
        })
}

// HKCR объединяет регистрации компьютера и пользователя. Ключ без команды
// или с отказом в чтении тоже считаем занятым.
fn scheme_is_free() -> bool {
    let name = wide(OWN);
    let mut key = std::ptr::null_mut();
    // SAFETY: name завершается нулём, при успехе закрываем выданный дескриптор.
    unsafe {
        let status = RegOpenKeyExW(HKEY_CLASSES_ROOT, name.as_ptr(), 0, KEY_READ, &mut key);
        if status == 0 {
            RegCloseKey(key);
        }
        status == ERROR_FILE_NOT_FOUND
    }
}

fn our_registration(label: Option<&str>, registered: Option<&str>, current: &str) -> bool {
    label == Some("URL:ASIS") && registered.is_some_and(|s| s == current || is_tune(s))
}

/// При переносе ASIS обновляем путь только в своей регистрации.
pub fn register_own() {
    std::thread::spawn(|| {
        let Ok(current) = command() else { return };
        let registered = handler(OWN);
        if registered.as_deref() == Some(current.as_str()) {
            return;
        }
        let label = get(&classes(OWN, ""), "");
        if !our_registration(label.as_deref(), registered.as_deref(), &current) && !scheme_is_free() {
            return;
        }
        if let Err(e) = write(OWN) {
            crate::api::log(&e);
        }
    });
}

/// При удалении не затрагиваем другую установленную копию.
pub fn remove_own() {
    let Ok(current) = command() else { return };
    if get(&classes(OWN, ""), "").as_deref() == Some("URL:ASIS") && handler(OWN).as_deref() == Some(current.as_str()) {
        let key = wide(&classes(OWN, ""));
        // SAFETY: строка оканчивается нулём, удаляется только наш ключ протокола.
        unsafe { RegDeleteTreeW(HKEY_CURRENT_USER, key.as_ptr()) };
    }
}

fn saved_path() -> std::path::PathBuf {
    crate::api::data_dir().join("yandexmusic-handler.txt")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn protocol_ownership_requires_our_label_and_command() {
        let current = r#""C:\Apps\ASIS.exe" "%1""#;
        let old = r#""D:\ASIS-1.1.9-Windows-x64.exe" "%1""#;
        let other = r#""C:\Other\player.exe" "%1""#;
        assert_eq!(OWN, "asis");
        assert!(our_registration(Some("URL:ASIS"), Some(current), current));
        assert!(our_registration(Some("URL:ASIS"), Some(old), current));
        assert!(!our_registration(Some("Other"), Some(old), current));
        assert!(!our_registration(Some("URL:ASIS"), Some(other), current));
        assert!(!our_registration(None, None, current));
    }
}

/// Берёт `yandexmusic://` себе или возвращает прежнему обработчику.
pub fn set_yandex(on: bool) -> Result<(), String> {
    let current = handler(YANDEX);
    if on {
        if let Some(other) = current.as_ref().filter(|current| !is_tune(current)) {
            std::fs::create_dir_all(crate::api::data_dir()).map_err(|e| e.to_string())?;
            std::fs::write(saved_path(), other).map_err(|e| e.to_string())?;
        }
        return write(YANDEX);
    }
    if !current.as_deref().is_some_and(is_tune) {
        return Ok(());
    }
    match std::fs::read_to_string(saved_path()) {
        Ok(previous) => {
            set(&classes(YANDEX, "shell\\open\\command"), "", &previous)?;
            // Значок и подпись были наши — у прежнего обработчика они берутся из его программы.
            let exe = previous.trim_start_matches('"').split('"').next().unwrap_or_default().to_string();
            set(&classes(YANDEX, "DefaultIcon"), "", &format!("\"{exe}\",0"))?;
            set(&classes(YANDEX, ""), "", "URL:yandexmusic")?;
            let _ = std::fs::remove_file(saved_path());
            Ok(())
        }
        Err(_) => {
            let key = wide(&classes(YANDEX, ""));
            // SAFETY: строка оканчивается нулём, удаляется только наш ключ протокола.
            unsafe { RegDeleteTreeW(HKEY_CURRENT_USER, key.as_ptr()) };
            Ok(())
        }
    }
}
