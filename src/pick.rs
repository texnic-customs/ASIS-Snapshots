//! Системное окно выбора файла Windows.

use std::path::PathBuf;

use windows_sys::Win32::UI::Controls::Dialogs::{GetOpenFileNameW, OFN_ALLOWMULTISELECT, OFN_DONTADDTORECENT, OFN_EXPLORER, OFN_FILEMUSTEXIST, OFN_NOCHANGEDIR, OFN_PATHMUSTEXIST, OPENFILENAMEW};

fn wide(text: &str) -> Vec<u16> {
    text.encode_utf16().chain(std::iter::once(0)).collect()
}

/// Вызывается в отдельном потоке. Разрешены только настоящие каталоги файловой системы.
pub fn folder(owner: Option<isize>, title: &str) -> Option<PathBuf> {
    use windows::Win32::{
        Foundation::HWND,
        System::Com::{CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_INPROC_SERVER, COINIT_APARTMENTTHREADED},
        UI::Shell::{FileOpenDialog, IFileOpenDialog, FOS_PICKFOLDERS, FOS_FORCEFILESYSTEM, FOS_PATHMUSTEXIST, FOS_DONTADDTORECENT, FOS_NOCHANGEDIR, SIGDN_FILESYSPATH},
    };
    // SAFETY: освобождаем строку Shell и объекты диалога в том же STA до CoUninitialize.
    unsafe {
        CoInitializeEx(None, COINIT_APARTMENTTHREADED).ok().ok()?;
        let picked = (|| {
            let dialog: IFileOpenDialog = CoCreateInstance(&FileOpenDialog, None, CLSCTX_INPROC_SERVER).ok()?;
            dialog.SetOptions(dialog.GetOptions().ok()? | FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST | FOS_DONTADDTORECENT | FOS_NOCHANGEDIR).ok()?;
            dialog.SetTitle(windows::core::PCWSTR(wide(title).as_ptr())).ok()?;
            dialog.Show(owner.map(|value| HWND(value as _))).ok()?;
            let raw = dialog.GetResult().ok()?.GetDisplayName(SIGDN_FILESYSPATH).ok()?;
            let result = raw.to_string().ok().map(PathBuf::from);
            CoTaskMemFree(Some(raw.0.cast()));
            result
        })();
        CoUninitialize();
        picked
    }
}

/// Картинка JPEG или PNG. Окно привязано к окну приложения и держит его, пока открыто,
/// поэтому зовётся в фоне. `None` — окно закрыли без выбора.
pub fn image(owner: Option<isize>, title: &str) -> Option<PathBuf> {
    single(owner, title, "Картинки JPEG и PNG\0*.jpg;*.jpeg;*.png\0")
}

pub fn sq_archive(owner: Option<isize>) -> Option<PathBuf> {
    single(owner, "Выбрать ZIP", "ZIP\0*.zip\0")
}

pub fn finder_manifest(owner: Option<isize>) -> Option<PathBuf> {
    single(owner, "Открыть пакет ASIS Finder", "Манифест Finder\0manifest.json\0")
}

pub fn library_mp3(owner: Option<isize>) -> Option<PathBuf> {
    single(owner, "Запись для библиотеки ASIS", "MP3\0*.mp3\0")
}

pub fn song(owner: Option<isize>) -> Option<PathBuf> {
    single(owner, "Выберите песню", "Музыка MP3, FLAC, M4A и AAC\0*.mp3;*.flac;*.m4a;*.aac\0")
}

pub fn song_cover(owner: Option<isize>) -> Option<PathBuf> {
    single(owner, "Обложка песни", "Картинки JPEG, PNG и WebP\0*.jpg;*.jpeg;*.png;*.webp\0")
}

pub fn song_text(owner: Option<isize>) -> Option<PathBuf> {
    single(owner, "Текст песни", "Текст TXT или LRC\0*.txt;*.lrc\0")
}

fn single(owner: Option<isize>, title: &str, filter: &str) -> Option<PathBuf> {
    let mut file = vec![0u16; 32768];
    // Фильтр — пары «подпись, маска», разделённые нулями, в конце двойной ноль.
    let filter = wide(filter);
    let title = wide(title);
    // SAFETY: структура из простых полей, нули в ней — «не задано».
    let mut dialog: OPENFILENAMEW = unsafe { std::mem::zeroed() };
    dialog.lStructSize = size_of::<OPENFILENAMEW>() as u32;
    dialog.hwndOwner = owner.unwrap_or(0) as _;
    dialog.lpstrFilter = filter.as_ptr();
    dialog.lpstrFile = file.as_mut_ptr();
    dialog.nMaxFile = file.len() as u32;
    dialog.lpstrTitle = title.as_ptr();
    dialog.Flags = OFN_EXPLORER | OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR | OFN_DONTADDTORECENT;
    // SAFETY: все строки живут до конца вызова, буфер под путь передан с его длиной.
    if unsafe { GetOpenFileNameW(&mut dialog) } == 0 {
        return None;
    }
    let length = file.iter().position(|&c| c == 0)?;
    Some(PathBuf::from(String::from_utf16_lossy(&file[..length])))
}

/// Аудиофайлы, можно несколько сразу. Пустой список — окно закрыли без выбора.
pub fn audio(owner: Option<isize>, title: &str) -> Vec<PathBuf> {
    choose_audio(owner, title, "Музыка\0*.mp3;*.m4a;*.aac;*.flac;*.ogg;*.opus;*.wav\0Все файлы\0*.*\0")
}

pub fn mp3(owner: Option<isize>) -> Vec<PathBuf> {
    choose_audio(owner, "Выберите MP3 для Яндекс Музыки", "Музыка MP3\0*.mp3\0")
}

fn choose_audio(owner: Option<isize>, title: &str, filter: &str) -> Vec<PathBuf> {
    // Под много файлов нужен буфер побольше: в нём папка и все имена через нули.
    let mut file = vec![0u16; 65536];
    let filter = wide(filter);
    let title = wide(title);
    // SAFETY: структура из простых полей, нули в ней — «не задано».
    let mut dialog: OPENFILENAMEW = unsafe { std::mem::zeroed() };
    dialog.lStructSize = size_of::<OPENFILENAMEW>() as u32;
    dialog.hwndOwner = owner.unwrap_or(0) as _;
    dialog.lpstrFilter = filter.as_ptr();
    dialog.lpstrFile = file.as_mut_ptr();
    dialog.nMaxFile = file.len() as u32;
    dialog.lpstrTitle = title.as_ptr();
    dialog.Flags = OFN_EXPLORER | OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR | OFN_ALLOWMULTISELECT | OFN_DONTADDTORECENT;
    // SAFETY: все строки живут до конца вызова, буфер под пути передан с его длиной.
    if unsafe { GetOpenFileNameW(&mut dialog) } == 0 {
        return Vec::new();
    }
    chosen(&file)
}

/// Один файл приходит полным путём, несколько — папкой и именами; конец — двойной ноль.
fn chosen(buffer: &[u16]) -> Vec<PathBuf> {
    let parts: Vec<String> = buffer.split(|&c| c == 0).take_while(|part| !part.is_empty()).map(String::from_utf16_lossy).collect();
    match parts.as_slice() {
        [] => Vec::new(),
        [single] => vec![PathBuf::from(single)],
        [folder, names @ ..] => names.iter().map(|name| PathBuf::from(folder).join(name)).collect(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn several_files_join_folder() {
        let buffer: Vec<u16> = "C:\\Music\0a.mp3\0b.mp3\0\0".encode_utf16().collect();
        assert_eq!(chosen(&buffer), vec![PathBuf::from("C:\\Music\\a.mp3"), PathBuf::from("C:\\Music\\b.mp3")]);
        let single: Vec<u16> = "C:\\Music\\a.mp3\0\0".encode_utf16().collect();
        assert_eq!(chosen(&single), vec![PathBuf::from("C:\\Music\\a.mp3")]);
    }
}
