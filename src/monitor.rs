//! The graph reads the shared post-mixer FFT. File parameters always refer to
//! the decoder before equalization, resampling, gain and the output device.
use crate::{audio_profile, player::SPECTRUM_BANDS, ui, App, Message, Section, SettingsTab};
use iced::{
    mouse, window, Element, Length, Point, Rectangle, Renderer, Size, Theme,
    widget::{canvas::{self, Action, Event, Frame, Geometry, Path}, column, row, text, Space},
};
use std::{sync::{atomic::{AtomicU32, Ordering}, Arc}, time::Duration};

struct Spectrum {
    bands: Arc<[AtomicU32; SPECTRUM_BANDS]>,
    live: bool,
    lite: bool,
}
fn height(amplitude: f32) -> f32 {
    if !amplitude.is_finite() || amplitude <= 0. { return 0.; }
    ((20. * amplitude.log10() + 64.) / 64.).clamp(0., 1.)
}
impl canvas::Program<Message> for Spectrum {
    type State = ();
    fn update(&self, _: &mut (), event: &Event, _: Rectangle, _: mouse::Cursor) -> Option<Action<Message>> {
        let Event::Window(window::Event::RedrawRequested(now)) = event else { return None };
        if !self.live || !crate::caption::visible() { return None; }
        Some(Action::request_redraw_at(*now + Duration::from_millis(if self.lite { 84 } else { 33 })))
    }
    fn draw(&self, _: &(), renderer: &Renderer, _: &Theme, bounds: Rectangle, _: mouse::Cursor) -> Vec<Geometry> {
        if bounds.width < 64. || bounds.height < 6. { return vec![]; }
        let mut frame = Frame::new(renderer, bounds.size());
        let cell = bounds.width / SPECTRUM_BANDS as f32;
        let width = cell * 0.76;
        for (i, band) in self.bands.iter().enumerate() {
            let x = cell * (i as f32 + 0.12);
            let strip = |h: f32| Path::rounded_rectangle(Point::new(x, bounds.height - h), Size::new(width, h), (4.0_f32.min(h * 0.5).min(width * 0.5)).into());
            frame.fill(&strip(bounds.height), ui::c().control_pressed);
            let level = if self.live { height(f32::from_bits(band.load(Ordering::Relaxed))) } else { 0. };
            let h = level * bounds.height;
            if h > 0.5 { frame.fill(&strip(h), ui::c().accent); }
        }
        vec![frame.into_geometry()]
    }
}

fn file_info(bytes: u64, seconds: f32) -> String {
    let size = format!("{:.1} МБ", bytes as f64 / 1_048_576.).replace('.', ",");
    if seconds > 0. && seconds.is_finite() {
        let kbps = (bytes as f64 * 8. / 1000. / seconds as f64).round() as u64;
        format!("{size} · ≈ {kbps} кбит/с по размеру файла")
    } else { size }
}

impl App {
    pub fn monitor_visible(&self) -> bool {
        self.section == Section::Settings && self.settings_tab == SettingsTab::Sound
            && self.active && !self.player_full && self.clip.is_none() && !self.muted && self.is_playing()
    }

    pub fn audio_monitor(&self) -> Option<Element<'static, Message>> {
        let player = self.player.as_ref()?;
        let track = self.current_track()?;
        let recording = player.recording()?;
        let channels = match recording.channels {
            1 => "моно".to_string(),
            2 => "стерео".to_string(),
            n => format!("каналов {n}"),
        };
        let format = recording.verified.unwrap_or_else(|| {
            format!("{} · {} Гц", recording.codec.to_uppercase(), recording.rate)
        });
        let mut details = vec![format, channels, file_info(recording.len, track.duration.as_secs_f32())];
        if let Some(p) = audio_profile::get(&track.id).filter(|p| p.pulse >= 0.15 && p.tempo.is_finite()) {
            details.push(format!("≈ {:.0} BPM", p.tempo));
        }
        let chart = Spectrum { bands: player.spectrum_handle(), live: self.monitor_visible(), lite: self.lite };
        let note = |s: &'static str| text(s).size(12).color(ui::c().muted);
        Some(column![
            text(details.join(" · ")).size(14).color(ui::c().text),
            iced::widget::canvas(chart).width(Length::Fill).height(78),
            row![note("Бас"), Space::new().width(Length::Fill), note("Спектр на выходе плеера"), Space::new().width(Length::Fill), note("Верх")],
        ].spacing(7).into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn spectrum_is_monotone_and_mutes_invalid_samples() {
        assert_eq!(height(f32::NAN), 0.);
        assert_eq!(height(0.), 0.);
        assert!(height(0.001) < height(0.01));
        assert_eq!(height(2.), 1.);
    }
    #[test]
    fn bitrate_is_calculated_from_bytes_not_the_requested_quality() {
        assert!(file_info(4_000_000, 100.).contains("320 кбит/с"));
        assert!(!file_info(4_000_000, 0.).contains("кбит/с"));
    }
}
