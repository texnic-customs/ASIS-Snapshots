//! Optional, pinned offline Vosk model. No strings or audio enter the HTTP client.
//! The official x64 Python wheel supplies the standalone native C API and its DLLs.
use super::{digest, Language, Word};
#[cfg(windows)]
use libloading::os::windows::Library;
#[cfg(windows)]
use std::os::windows::fs::OpenOptionsExt;
#[cfg(target_os="linux")]
use libloading::Library;
use std::{
    ffi::{c_char, c_void, CStr, CString},
    fs::{self, File, OpenOptions},
    io::Read,

    path::{Path, PathBuf},
    time::Duration,
};
include!("speech_assets.rs");

#[cfg(windows)]
const ENGINE: &str = "https://files.pythonhosted.org/packages/c0/4c/deb0861f7da9696f8a255f1731bb73e9412cca29c4b3888a3fcb2a930a59/vosk-0.3.45-py3-none-win_amd64.whl";
pub(super) const INVALID: &str = "Не удалось проверить файлы Vosk";
const SAVE: &str = "Не удалось сохранить модель на компьютере";
const OPEN: &str = "Не удалось запустить Vosk";
type Result<T> = std::result::Result<T, &'static str>;

struct Archive {
    url: &'static str,
    bytes: usize,
    hash: &'static str,
    entries: &'static [Entry],
    folder: &'static str,
}

#[cfg(all(target_os="linux",target_arch="x86_64"))]
const RUNTIME: Archive = Archive {
    url: "https://files.pythonhosted.org/packages/fc/ca/83398cfcd557360a3d7b2d732aee1c5f6999f68618d1645f38d53e14c9ff/vosk-0.3.45-py3-none-manylinux_2_12_x86_64.manylinux2010_x86_64.whl",
    bytes:7173758, hash:"25e025093c4399d7278f543568ed8cc5460ac3a4bf48c23673ace1e25d26619f",
    entries:&[("libvosk.so",45,7164645,25986496,"85c4654de3acdeb99abab86eeb2a6e603927d37089597c0fcc33d8638dc2ccaf")],
    folder:"vosk-0.3.45-x64"
};
#[cfg(all(target_os="linux",target_arch="aarch64"))]
const RUNTIME: Archive = Archive {
    url:"https://files.pythonhosted.org/packages/a4/23/3130a69fa0bf4f5566a52e415c18cd854bf561547bb6505666a6eb1bb625/vosk-0.3.45-py3-none-manylinux2014_aarch64.whl",
    bytes:2368543, hash:"54efb47dd890e544e9e20f0316413acec7f8680d04ec095c6140ab4e70262704",
    entries:&[("libvosk.so",2550,2359447,7496288,"0e9df29f060a93cf3df3263a4d3635e1b75688a5fd84e86ade1599372e3c9597")],
    folder:"vosk-0.3.45-arm64"
};
#[cfg(windows)]
const RUNTIME: Archive = Archive {
    url: ENGINE, bytes: 13997596, hash: "6994ddc68556c7e5730c3b6f6bad13320e3519b13ce3ed2aa25a86724e7c10ac",
    entries: DLL, folder: "vosk-0.3.45",
};
fn model(lang: Language) -> Archive {
    match lang {
        Language::Ru => Archive {
            url: "https://github.com/BartekReterski/VoskModels/releases/download/v1/vosk-model-small-ru-0.22.zip",
            bytes: 46236750, hash: "961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4",
            entries: RU, folder: "ru-0.22",
        },
        Language::En => Archive {
            url: "https://github.com/BartekReterski/VoskModels/releases/download/v1/vosk-model-small-en-us-0.15.zip",
            bytes: 41205931, hash: "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498",
            entries: EN, folder: "en-0.15",
        },
    }
}

fn root() -> PathBuf { crate::api::data_dir().join("speech-v1") }
impl Archive {
    fn present(&self, base: &Path) -> bool {
        let dir = base.join(self.folder);
        self.entries.iter().all(|(name, _, _, size, _)| {
            fs::metadata(dir.join(name)).is_ok_and(|m| m.is_file() && m.len() == *size as u64)
        })
    }

    fn fetch(&self) -> Result<()> {
        if self.verify(&root()).is_ok() { return Ok(()); }
        let agent: ureq::Agent = ureq::Agent::config_builder()
            .https_only(true).max_redirects(3)
            .timeout_global(Some(Duration::from_secs(300)))
            .timeout_per_read(Some(Duration::from_secs(25)))
            .build().into();
        let data = agent.get(self.url).header("Accept-Encoding", "identity").call()
            .map_err(|_| "Не удалось скачать Vosk. Проверьте подключение")?
            .body_mut().with_config().limit(self.bytes as u64 + 1).read_to_vec()
            .map_err(|_| "Загрузка модели прервана")?;
        self.extract(&root(), &data)
    }

    fn extract(&self, base: &Path, data: &[u8]) -> Result<()> {
        if data.len() != self.bytes || digest(data) != self.hash { return Err(INVALID); }
        // Never use an archive-supplied path, compressed length or output size.
        for &(name, offset, length, size, hash) in self.entries {
            let compressed = data.get(offset..offset + length).ok_or(INVALID)?;
            let mut plain = Vec::with_capacity(size);
            flate2::read::DeflateDecoder::new(compressed).take(size as u64 + 1)
                .read_to_end(&mut plain).map_err(|_| INVALID)?;
            if plain.len() != size || digest(&plain) != hash { return Err(INVALID); }
            let target = base.join(self.folder).join(name);
            fs::create_dir_all(target.parent().ok_or(SAVE)?).map_err(|_| SAVE)?;
            let part = target.with_extension("installing");
            fs::write(&part, plain).map_err(|_| SAVE)?;
            fs::rename(part, target).map_err(|_| SAVE)?;
        }
        Ok(())
    }

    // Keep read-only handles without FILE_SHARE_WRITE/DELETE until recognition ends.
    fn verify(&self, base: &Path) -> Result<Vec<File>> {
        let dir = base.join(self.folder);
        self.entries.iter().map(|&(name, _, _, size, hash)| {
            let mut opts = OpenOptions::new();
            #[cfg(windows)]
            opts.share_mode(1);
            let file = opts.read(true).open(dir.join(name)).map_err(|_| INVALID)?;
            let mut bytes = Vec::with_capacity(size);
            (&file).take(size as u64 + 1).read_to_end(&mut bytes).map_err(|_| INVALID)?;
            if bytes.len() != size || digest(&bytes) != hash { return Err(INVALID); }
            Ok(file)
        }).collect()
    }
}

pub fn installed(lang: Language) -> bool { RUNTIME.present(&root()) && model(lang).present(&root()) }
pub fn install(lang: Language) -> Result<()> {
    RUNTIME.fetch()?;
    model(lang).fetch()
}

type Handle = *mut c_void;
type Release = unsafe extern "C" fn(Handle);
type Output = unsafe extern "C" fn(Handle) -> *const c_char;
pub struct Recognizer {
    dll: Library,
    _handles: Vec<File>,
    model: Handle,
    recognizer: Handle,
    free_model: Release,
    free_recognizer: Release,
    accept: unsafe extern "C" fn(Handle, *const i16, i32) -> i32,
    result: Output,
    final_result: Output,
}

impl Recognizer {
    pub fn new(lang: Language) -> Result<Self> { Self::open(&root(), lang) }

    fn open(base: &Path, lang: Language) -> Result<Self> {
        let model_files = model(lang);
        let mut handles = RUNTIME.verify(base)?;
        handles.extend(model_files.verify(base)?);
        #[cfg(windows)]
        let path = base.join(RUNTIME.folder).join("libvosk.dll");
        #[cfg(target_os="linux")]
        let path = {
            use std::os::fd::AsRawFd;
            PathBuf::from(format!("/proc/self/fd/{}",handles[0].as_raw_fd()))
        };
        let dir = base.join(model_files.folder);
        let name = CString::new(dir.to_str().ok_or(OPEN)?).map_err(|_| OPEN)?;
        if !path.is_absolute() { return Err(OPEN); }
        // The binary is pinned to one release of vosk_api.h. All symbols
        // are resolved before allocating any native objects. Only search
        // the pinned DLL folder and System32 for its runtime dependencies.
        unsafe {
            #[cfg(target_os="linux")]
            let dll = Library::new(path).map_err(|_| OPEN)?;
            #[cfg(windows)]
            let dll = Library::load_with_flags(path, 0x100 | 0x800).map_err(|_| OPEN)?;
            let log = *dll.get::<unsafe extern "C" fn(i32)>(b"vosk_set_log_level\0").map_err(|_| OPEN)?;
            let load = *dll.get::<unsafe extern "C" fn(*const c_char) -> Handle>(b"vosk_model_new\0").map_err(|_| OPEN)?;
            let create = *dll.get::<unsafe extern "C" fn(Handle, f32) -> Handle>(b"vosk_recognizer_new\0").map_err(|_| OPEN)?;
            let words = *dll.get::<unsafe extern "C" fn(Handle, i32)>(b"vosk_recognizer_set_words\0").map_err(|_| OPEN)?;
            let free_model = *dll.get::<Release>(b"vosk_model_free\0").map_err(|_| OPEN)?;
            let free_recognizer = *dll.get::<Release>(b"vosk_recognizer_free\0").map_err(|_| OPEN)?;
            let accept = *dll.get::<unsafe extern "C" fn(Handle, *const i16, i32) -> i32>(b"vosk_recognizer_accept_waveform_s\0").map_err(|_| OPEN)?;
            let result = *dll.get::<Output>(b"vosk_recognizer_result\0").map_err(|_| OPEN)?;
            let final_result = *dll.get::<Output>(b"vosk_recognizer_final_result\0").map_err(|_| OPEN)?;
            log(-1);
            let model = load(name.as_ptr());
            if model.is_null() { return Err(OPEN); }
            let recognizer = create(model, 16000.0);
            if recognizer.is_null() { free_model(model); return Err(OPEN); }
            words(recognizer, 1);
            Ok(Self { dll, _handles: handles, model, recognizer, free_model, free_recognizer, accept, result, final_result })
        }
    }

    pub fn push(&mut self, pcm: &[i16], out: &mut Vec<Word>) -> Result<()> {
        if pcm.is_empty() { return Ok(()); }
        let count = i32::try_from(pcm.len()).map_err(|_| OPEN)?;
        match unsafe { (self.accept)(self.recognizer, pcm.as_ptr(), count) } {
            0 => Ok(()),
            1 => self.collect(self.result, out),
            _ => Err("Ошибка распознавания"),
        }
    }
    pub fn finish(&mut self, out: &mut Vec<Word>) -> Result<()> { self.collect(self.final_result, out) }
    fn collect(&mut self, result: Output, out: &mut Vec<Word>) -> Result<()> {
        let p = unsafe { result(self.recognizer) };
        if p.is_null() { return Err(OPEN); }
        let value: serde_json::Value = serde_json::from_slice(unsafe { CStr::from_ptr(p) }.to_bytes()).map_err(|_| OPEN)?;
        for entry in value["result"].as_array().into_iter().flatten() {
            if let (Some(text), Some(start), Some(conf)) = (entry["word"].as_str(), entry["start"].as_f64(), entry["conf"].as_f64()) {
                if conf >= 0.42 && start.is_finite() && start >= 0.0 && out.len() < 4500 {
                    out.push(Word { token: super::normalize(text), at: start as f32, confidence: conf as f32 });
                }
            }
        }
        Ok(())
    }
}

impl Drop for Recognizer {
    fn drop(&mut self) {
        unsafe {
            (self.free_recognizer)(self.recognizer);
            (self.free_model)(self.model);
        }
        let _keep_alive = &self.dll;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_wrong_artifact_before_output() {
        assert_eq!(RUNTIME.extract(Path::new("not-used"), b"bad"), Err(INVALID));
    }
    #[test]
    #[ignore = "requires official pinned archives and synthetic RU/EN speech in ASIS_VOSK_TEST"]
    fn offline_native_recognition() {
        let fixtures = PathBuf::from(std::env::var_os("ASIS_VOSK_TEST").expect("fixture path"));
        let base = std::env::temp_dir().join(format!("asis-vosk-test-{}", std::process::id()));
        fs::create_dir(&base).unwrap();
        RUNTIME.extract(&base, &fs::read(fixtures.join("vosk1112.whl")).unwrap()).unwrap();
        for (lang, pack, wave) in [
            (Language::Ru, "verify-vosk-model-small-ru-0.22.zip", "ru.wav"),
            (Language::En, "verify-vosk-model-small-en-us-0.15.zip", "en.wav"),
        ] {
            model(lang).extract(&base, &fs::read(fixtures.join(pack)).unwrap()).unwrap();
            let wav = fs::read(fixtures.join("qa-word119").join(wave)).unwrap();
            let at = wav.windows(4).position(|w| w == b"data").unwrap() + 8;
            let mut rec = Recognizer::open(&base, lang).unwrap();
            let mut words = Vec::new();
            for bytes in wav[at..].chunks(8192) {
                let samples: Vec<_> = bytes.chunks_exact(2).map(|p| i16::from_le_bytes([p[0], p[1]])).collect();
                rec.push(&samples, &mut words).unwrap();
            }
            rec.finish(&mut words).unwrap();
            assert!(words.len() >= 3, "{lang:?} detected {} words", words.len());
            assert!(words.windows(2).all(|p| p[0].at <= p[1].at));
        }
        fs::remove_dir_all(base).unwrap();
    }
}
