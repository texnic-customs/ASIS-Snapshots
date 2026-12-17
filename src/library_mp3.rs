//! Check and preview the exact bytes that will be sent, not a path that may change.
use ring::digest::{digest, SHA256};
use rodio::{buffer::SamplesBuffer, Decoder, Source};
use std::{
    fs::File,
    io::{Cursor, Read},
    path::Path,
    sync::{atomic::AtomicBool, Arc},
    time::Duration,
};
use symphonia::core::{codecs::CODEC_TYPE_MP3, errors::Error, io::MediaSourceStream, probe::Hint};

const LIMIT: u64 = 48 * 1024 * 1024;
const INVALID: &str = "Нужен исправный MP3. Переименование другого формата в .mp3 не поможет.";

pub struct Checked {
    pub name: String,
    pub bytes: Arc<[u8]>,
    pub ms: u64,
    pub hash: String,
    pub tagged: bool,
}

fn audio_start(b: &[u8]) -> Option<usize> {
    if b.len() < 1024 || b.len() as u64 > LIMIT {
        return None;
    }
    let mut i = 0;
    if b.starts_with(b"ID3") {
        if b[6..10].iter().any(|x| *x >= 128) {
            return None;
        }
        i = 10 + b[6..10].iter().fold(0usize, |n, x| n * 128 + *x as usize);
    }
    let h = b.get(i..i + 4)?;
    (h[0] == 255 && h[1] & 0xe6 == 0xe2 && h[2] & 12 != 12 && h[2] >> 4 != 15).then_some(i)
}

fn duration(bytes: Arc<[u8]>) -> Result<u64, String> {
    let source = MediaSourceStream::new(Box::new(Cursor::new(bytes)), Default::default());
    let mut hint = Hint::new();
    hint.with_extension("mp3");
    let mut format = symphonia::default::get_probe()
        .format(&hint, source, &Default::default(), &Default::default())
        .map_err(|_| INVALID)?
        .format;
    let track = format.default_track().ok_or(INVALID)?;
    if track.codec_params.codec != CODEC_TYPE_MP3 {
        return Err(INVALID.into());
    }
    let id = track.id;
    let rate = track
        .codec_params
        .sample_rate
        .filter(|r| *r > 0)
        .ok_or(INVALID)? as u64;
    let expected = track.codec_params.n_frames;
    let mut decoder = symphonia::default::get_codecs()
        .make(&track.codec_params, &Default::default())
        .map_err(|_| INVALID)?;
    let mut frames = 0u64;
    loop {
        let packet = match format.next_packet() {
            Ok(p) if p.track_id() == id => p,
            Ok(_) => continue,
            Err(Error::IoError(e)) if e.kind() == std::io::ErrorKind::UnexpectedEof => break,
            Err(_) => return Err(INVALID.into()),
        };
        let decoded = decoder.decode(&packet).map_err(|_| INVALID)?;
        if decoded.spec().rate as u64 != rate {
            return Err(INVALID.into());
        }
        frames += decoded.frames() as u64;
        if frames >= rate * 43200 {
            return Err("Слишком длинная запись".into());
        }
    }
    if frames < rate || expected.is_some_and(|n| n > frames + rate / 2) {
        return Err("MP3 слишком короткий или оборван".into());
    }
    Ok((frames * 1000 + rate / 2) / rate)
}

pub fn read(path: &Path) -> Result<Checked, String> {
    let file = File::open(path).map_err(|_| "Нет доступа к файлу")?;
    let metadata = file.metadata().map_err(|_| "Не удалось прочитать размер")?;
    if !metadata.is_file() || !(1024..=LIMIT).contains(&metadata.len()) {
        return Err("Выберите MP3 от 1 КБ до 48 МБ".into());
    }
    let mut data = Vec::with_capacity(metadata.len() as usize);
    file.take(LIMIT + 1)
        .read_to_end(&mut data)
        .map_err(|_| "Не удалось прочитать файл")?;
    if data.len() as u64 != metadata.len() {
        return Err("Файл изменился. Выберите его заново.".into());
    }
    let start = audio_start(&data).ok_or(INVALID)?;
    let tagged = start > 0
        || data[data.len() - 128..].starts_with(b"TAG")
        || data[data.len() - 32..].starts_with(b"APETAGEX");
    let bytes: Arc<[u8]> = data.into();
    let ms = duration(bytes.clone())?;
    let hash = digest(&SHA256, &bytes)
        .as_ref()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    let name = path
        .file_name()
        .unwrap_or_default()
        .to_string_lossy()
        .into_owned();
    Ok(Checked {
        name,
        bytes,
        hash,
        ms,
        tagged,
    })
}

pub fn preview(file: &Checked, stamp: u64) -> Result<SamplesBuffer, String> {
    let mut src = Decoder::builder()
        .with_data(Cursor::new(file.bytes.clone()))
        .with_byte_len(file.bytes.len() as u64)
        .with_hint("mp3")
        .build()
        .map_err(|_| INVALID)?;
    let start = stamp.min(file.ms).saturating_sub(3000);
    if start > 0 {
        src.try_seek(Duration::from_millis(start))
            .map_err(|_| "Не удалось перейти к отметке")?;
    }
    crate::player::excerpt(src, &AtomicBool::new(false))
        .ok_or_else(|| "Отрывок слишком короткий".into())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_bad_audio_and_id3_lengths() {
        assert_eq!(audio_start(&[0; 1024]), None);
        let mut b = [0u8; 2048];
        b[..3].copy_from_slice(b"ID3");
        b[6..10].fill(127);
        assert_eq!(audio_start(&b), None);
        b[6..10].fill(0);
        b[10..14].copy_from_slice(&[255, 251, 144, 0]);
        assert_eq!(audio_start(&b), Some(10));
        assert!(duration(Arc::from(b)).is_err());
        b[11] = 249;
        assert_eq!(audio_start(&b), None);
    }
    #[test]
    #[ignore = "requires an approved local MP3 fixture matching the bundled catalogue"]
    fn verified_local_fixture() {
        let path = std::env::var_os("ASIS_MP3_FIXTURE").unwrap();
        let file = read(Path::new(&path)).unwrap();
        let bundled: serde_json::Value =
            serde_json::from_str(include_str!("../assets/asis-library.json")).unwrap();
        let index: serde_json::Value =
            serde_json::from_str(bundled["body"].as_str().unwrap()).unwrap();
        let track = &index["tracks"][0];
        assert_eq!(file.hash, track["hash"].as_str().unwrap());
        assert!(file.ms.abs_diff(track["duration"].as_u64().unwrap()) < 500);
        let preview = preview(&file, 19000).unwrap();
        assert_eq!(preview.total_duration().unwrap().as_secs(), 15);
        assert!(preview.into_iter().any(|s| s.abs() > 0.001));
    }
}
