//! A snapshot for the player UI. The decoder and mixer own the actual
//! format. No URL, file path, extra I/O or decoding is needed for display.
use super::{FileInfo, Player, Track, SPECTRUM_BANDS};
use std::{sync::atomic::Ordering, time::Duration};

pub(super) struct Origin {
    pub original: bool,
    pub name: &'static str,
    pub reported_kbps: Option<u64>,
}

impl Origin {
    pub fn stream(info: &FileInfo) -> Self {
        let name = if info.url.starts_with(crate::uncensor::LOCAL) { "Файл на ПК" }
            else if info.original { "Яндекс Музыка" }
            else { "Полная запись" };
        Self {
            original: info.original,
            name,
            reported_kbps: (info.original && info.bitrate > 0).then_some(info.bitrate),
        }
    }

    pub fn file(track: Option<&Track>, original: bool) -> Self {
        let name = if track.is_none_or(|t| crate::personal_song::is_local(&t.id)) { "Файл на ПК" }
            else if original { "Яндекс Музыка · скачано" }
            else { "Библиотека · скачано" };
        Self { original, name, reported_kbps: None }
    }
}

#[derive(Clone, Debug)]
pub struct StreamDetails {
    pub codec: String,
    pub container: &'static str,
    pub decoder: &'static str,
    pub verified_flac: bool,
    pub bits: Option<u32>,
    pub rate: u32,
    pub channels: u16,
    pub output_rate: u32,
    pub output_channels: u16,
    pub bytes: u64,
    pub downloaded: u64,
    pub kbps: Option<u64>,
    pub reported_kbps: Option<u64>,
    pub origin: &'static str,
    pub spectrum: [f32; SPECTRUM_BANDS],
}

fn average_kbps(bytes: u64, duration: Option<Duration>) -> Option<u64> {
    let seconds = duration.filter(|d| !d.is_zero())?.as_secs_f64();
    let kbps = (bytes as f64 * 8. / (1000. * seconds)).round() as u64;
    (kbps > 0).then_some(kbps)
}

impl Player {
    pub fn stream_details(&self) -> Option<StreamDetails> {
        let recording = self.recording.lock().ok()?;
        let r = recording.as_ref().filter(|r| r.current() && !self.is_empty())?;
        let live = self.want_spectrum.load(Ordering::Acquire) && !self.is_paused();
        let spectrum = std::array::from_fn(|i| {
            let amplitude = f32::from_bits(self.spectrum[i].load(Ordering::Relaxed));
            if live && amplitude.is_finite() { amplitude.clamp(0., 1.) } else { 0. }
        });
        Some(StreamDetails {
            codec: r.codec.clone(),
            container: r.container,
            decoder: if r.codec.starts_with("he-aac") { "Windows Media Foundation" } else { "Symphonia" },
            verified_flac: r.verified.is_some() && crate::hires::flac(&r.codec),
            bits: r.bits,
            rate: r.rate,
            channels: r.channels,
            output_rate: self.output_rate.get(),
            output_channels: self.output_channels.get(),
            bytes: r.len,
            downloaded: r.progress.written.load(Ordering::Acquire).min(r.len),
            kbps: average_kbps(r.len, r.duration),
            reported_kbps: r.reported_kbps,
            origin: r.origin,
            spectrum,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bitrate_is_the_average_file_rate_and_missing_data_stays_unknown() {
        assert_eq!(average_kbps(4_000_000, Some(Duration::from_secs(100))), Some(320));
        assert_eq!(average_kbps(100_000, Some(Duration::from_millis(1250))), Some(640));
        assert_eq!(average_kbps(0, Some(Duration::from_secs(100))), None);
        assert_eq!(average_kbps(50, Some(Duration::ZERO)), None);
        assert_eq!(average_kbps(50, None), None);
    }

    #[test]
    fn cached_and_alternate_origins_do_not_claim_a_service_bitrate() {
        let mut info = crate::api::alternative_info(String::new(), "mp3".into());
        info.bitrate = 256;
        assert_eq!(Origin::stream(&info).reported_kbps, None);
        info.original = true;
        assert_eq!(Origin::stream(&info).reported_kbps, Some(256));
        info.bitrate = 0;
        assert_eq!(Origin::stream(&info).reported_kbps, None);
        assert_eq!(Origin::file(None, true).reported_kbps, None);
    }
}
