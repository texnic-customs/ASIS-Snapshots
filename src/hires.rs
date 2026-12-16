//! Verify FLAC from a demuxed track and decoded frames. Never create FLAC from PCM or lossy samples.
use std::io::ErrorKind;
use std::path::Path;
use symphonia::core::{
    codecs::{DecoderOptions, CODEC_TYPE_FLAC},
    errors::Error,
    io::{MediaSource, MediaSourceStream},
    probe::Hint,
};

pub const NO_FLAC: &str = "Нет подтверждённого FLAC. Выберите «Сначала FLAC» для других форматов.";
pub fn requested(q: &str) -> bool { matches!(q, "flac-first" | "flac-only") }
pub fn flac(codec: &str) -> bool { matches!(codec, "flac" | "flac-mp4") }

#[derive(Debug)]
pub struct Verified {
    pub codec: &'static str,
    pub label: String,
    pub native: Option<Vec<u8>>,
    pub bits: Option<u32>,
    pub duration: Option<std::time::Duration>,
}

pub fn inspect_file(path: &Path, full: bool, extract: bool) -> Result<Option<Verified>, String> {
    inspect(std::fs::File::open(path).map_err(|_| "Файл недоступен")?, full, extract)
}

pub fn inspect<S: MediaSource + 'static>(src: S, full: bool, extract: bool) -> Result<Option<Verified>, String> {
    probe(src, full, extract).map(|p| p.verified)
}

pub struct Probe {
    pub verified: Option<Verified>,
    pub container: &'static str,
}

pub fn probe<S: MediaSource + 'static>(mut src: S, full: bool, extract: bool) -> Result<Probe, String> {
    let mut magic = [0_u8; 8];
    src.read_exact(&mut magic).map_err(|_| "Не удалось прочитать заголовок аудио")?;
    let mp4 = &magic[4..] == b"ftyp";
    let container = if mp4 { "MP4 / M4A" }
        else if &magic[..4] == b"fLaC" { "FLAC" }
        else if magic[0] == 0xff && magic[1] & 0xf6 == 0xf0 { "ADTS" }
        else if &magic[..3] == b"ID3" || (magic[0] == 0xff && magic[1] & 0xe6 == 0xe2) { "MP3" }
        else { "Не определён" };
    let mut probe = Probe { verified: None, container };
    if !mp4 && &magic[..4] != b"fLaC" { return Ok(probe); }
    src.rewind().map_err(|_| "Не удалось открыть начало записи")?;
    let mut hint = Hint::new();
    hint.with_extension(if mp4 { "m4a" } else { "flac" });
    let stream = MediaSourceStream::new(Box::new(src), Default::default());
    let reader = symphonia::default::get_probe().format(&hint, stream, &Default::default(), &Default::default());
    let mut format = match reader {
        Ok(reader) => reader.format,
        Err(_) if mp4 => return Ok(probe),
        Err(_) => return Err("Повреждён заголовок FLAC".into()),
    };
    let track = format.default_track().ok_or("В контейнере нет звуковой дорожки")?;
    if track.codec_params.codec != CODEC_TYPE_FLAC { return Ok(probe); }
    let id = track.id;
    let params = &track.codec_params;
    let mut decoder = symphonia::default::get_codecs().make(params, &DecoderOptions { verify: full })
        .map_err(|_| "Не удалось открыть поток FLAC")?;
    let info = params.extra_data.as_deref().filter(|s| s.len() == 34).ok_or("Отсутствует STREAMINFO")?;
    let expected = u64::from_be_bytes(info[10..18].try_into().unwrap()) & 0x0000_000f_ffff_ffff;
    let bits = params.bits_per_sample.unwrap_or(0);
    let mut native = (mp4 && extract).then(|| {
        let mut bytes = b"fLaC\x80\x00\x00\x22".to_vec();
        bytes.extend_from_slice(info);
        bytes
    });
    let mut frames = 0u64;
    let mut rate = 0;
    loop {
        match format.next_packet() {
            Ok(packet) if packet.track_id() == id => {
                let data = decoder.decode(&packet).map_err(|_| "Ошибочный кадр FLAC")?;
                rate = data.spec().rate;
                frames += data.frames() as u64;
                if let Some(bytes) = &mut native { bytes.extend_from_slice(packet.buf()); }
                if !full && !extract { break; }
            }
            Ok(_) => {}
            Err(Error::IoError(error)) if error.kind() == ErrorKind::UnexpectedEof => break,
            Err(_) => return Err("Не удалось проверить поток FLAC".into()),
        }
    }
    if frames == 0 || (full && expected != 0 && frames != expected) || decoder.finalize().verify_ok == Some(false) {
        return Err("Проверка FLAC не пройдена. Проверьте целостность записи.".into());
    }
    let duration = (expected > 0 && rate > 0)
        .then(|| std::time::Duration::from_secs_f64(expected as f64 / rate as f64));
    let rate = format!("{:.1}", rate as f64 / 1000.0).trim_end_matches(".0").replace('.', ",");
    let depth = if bits > 0 { format!("{bits} бит · ") } else { String::new() };
    probe.verified = Some(Verified {
        codec: if mp4 { "flac-mp4" } else { "flac" },
        label: format!("FLAC · {depth}{rate} кГц"),
        native,
        bits: (bits > 0).then_some(bits),
        duration,
    });
    Ok(probe)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn wrong_extension_and_fake_flac_are_rejected() {
        for bytes in [b"ID3....12345678".as_slice(), b"fLaC\0\0\0\0fake".as_slice(), b"bad"] {
            assert!(!matches!(inspect(std::io::Cursor::new(bytes.to_vec()), true, true), Ok(Some(_))));
        }
        assert!(requested("flac-first") && requested("flac-only"));
        assert!(!requested("lossless") && !flac("alac"));
    }
    #[test]
    fn optional_local_fixtures() {
        let Some(root) = std::env::var_os("ASIS_TEST_AUDIO") else { return; };
        let mut count = 0;
        for path in std::fs::read_dir(root).unwrap().flatten().map(|e| e.path()) {
            let ext = path.extension().unwrap_or_default().to_string_lossy().to_lowercase();
            if ext == "flac" || ext == "m4a" {
                let verified = inspect_file(&path, true, true).unwrap().unwrap();
                if let Some(native) = verified.native {
                    assert_eq!(inspect(std::io::Cursor::new(native), true, false).unwrap().unwrap().codec, "flac");
                }
                count += 1;
            }
        }
        assert!(count > 0);
    }
}
