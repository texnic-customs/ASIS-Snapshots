//! The graph reads the shared post-mixer FFT. File parameters always refer to
//! the decoder before equalization, resampling, gain and the output device.
use crate::{api, audio_profile, hint, player::{StreamDetails, SPECTRUM_BANDS}, reveal, ui, App,
    Dialog, Message, Section, SettingsTab, Track, INFO_MARGIN, TUNE_WIDTH, WINDOW};
use iced::{
    mouse, window, Alignment, Color, Element, Length, Padding, Point, Rectangle, Renderer, Size, Theme,
    widget::{button, canvas::{self, Action, Event, Frame, Geometry, Path}, column, container,
        mouse_area, row, text, Space},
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
        Some(Action::request_redraw_at(*now + crate::frame_budget::delay(if self.lite { 84 } else { 33 })))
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

// A service label and a confirmed FLAC frame are distinct evidence.
// In particular, never infer a lossless file from the user's quality setting.
fn badge(codec: &str, verified_flac: bool) -> (&'static str, bool) {
    if verified_flac { return ("FLAC", true); }
    let name = match codec {
        "flac" | "flac-mp4" => "FLAC*",
        "alac" | "alac-mp4" => "ALAC",
        "aac" | "aac-mp4" => "AAC",
        "he-aac" | "he-aac-mp4" => "HE-AAC",
        "mp3" => "MP3",
        "opus" => "Opus",
        "wav" | "pcm" => "WAV",
        "ogg" | "vorbis" => "OGG",
        _ => "Звук",
    };
    (name, false)
}

fn channel_info(rate: u32, channels: u16) -> String {
    let name = match channels {
        1 => "моно".to_string(),
        2 => "стерео".to_string(),
        n => format!("каналов {n}"),
    };
    let hz = if rate % 1000 == 0 { format!("{}", rate / 1000) }
        else { (rate as f64 / 1000.).to_string().replace('.', ",") };
    format!("{hz} кГц · {name}")
}

fn size_mb(bytes: u64) -> String {
    format!("{:.1} МБ", bytes as f64 / 1_048_576.).replace('.', ",")
}

fn pill(active: bool) -> impl Fn(&Theme, button::Status) -> button::Style {
    move |_, status| {
        let tint = if active { ui::c().accent } else { ui::c().text };
        let amount = match status {
            button::Status::Hovered => 0.23,
            button::Status::Pressed => 0.33,
            button::Status::Disabled => 0.06,
            _ if active => 0.14,
            _ => 0.09,
        };
        button::Style {
            background: Some(tint.scale_alpha(amount).into()),
            text_color: if active { tint } else { ui::c().muted },
            border: iced::border::rounded(12).width(1).color(tint.scale_alpha(if active { 0.38 } else { 0.06 })),
            ..Default::default()
        }
    }
}

impl App {
    pub fn monitor_visible(&self) -> bool {
        let shown = matches!(self.dialog, Some(Dialog::StreamInfo)) ||
            (self.section == Section::Settings && self.settings_tab == SettingsTab::Sound && !self.player_full);
        shown && self.active && !self.starting && self.clip.is_none() && !self.muted && self.volume > 0.
            && self.is_playing()
    }

    fn current_stream(&self) -> Option<StreamDetails> {
        if self.starting || !self.active || self.sound.is_none() { return None; }
        self.player.as_ref()?.stream_details()
    }

    pub fn stream_controls(&self, track: &Track, compact: bool) -> Element<'static, Message> {
        let (label, flac) = self.current_stream().map(|s| badge(&s.codec, s.verified_flac))
            .unwrap_or(("Звук", false));
        let size = if compact { 22. } else { 26. };
        let note = match (label, flac) {
            (_, true) => "FLAC подтверждён плеером · Спектр и формат",
            ("FLAC*", _) => "FLAC по данным источника, без проверки · Спектр и формат",
            _ => "Спектр и формат",
        };
        let name = text(label).font(ui::font_medium()).size(if compact { 11 } else { 12 })
            .wrapping(text::Wrapping::None);
        let open = button(container(name).center_y(size)).style(pill(flac)).padding([0, 9])
            .on_press(Message::DialogOpen(Dialog::StreamInfo));
        let mut group = row![hint(open, note)].align_y(Alignment::Center).spacing(6);
        let alternative = self.actual_replacement(track);
        let available = self.version_toggle_available(track);
        if alternative || available {
            let (icon, tint, hint_text) = if !available {
                (ui::UNLOCKED, ui::c().muted, "Играет замена · Оригинал недоступен")
            } else if alternative {
                (ui::UNLOCKED, ui::c().accent, "Играет замена · Включить оригинал")
            } else {
                (ui::LOCK, ui::c().muted, "Играет оригинал · Включить замену")
            };
            let face = container(ui::icon(icon, if compact { 14. } else { 16. }, tint)).center_y(size);
            let switch = button(face).padding([0, 8]).style(pill(alternative && available))
                .on_press_maybe(available.then_some(Message::ToggleVersion));
            group = group.push(hint(switch, hint_text));
        }
        group.into()
    }

    pub fn stream_dialog(&self) -> Element<'_, Message> {
        let alpha = self.dialog_fade.shown();
        let ink = ui::c().text.scale_alpha(alpha);
        let accent = ui::c().accent.scale_alpha(alpha);
        let quiet = ui::c().muted.scale_alpha(alpha);
        let close = hint(button(ui::icon(ui::CLOSE, 20., quiet)).padding(6).style(ui::ghost)
            .on_press(Message::MenuClose), "Закрыть · Esc");
        let head = row![
            text("Спектр и формат").size(23).font(ui::font_headline()).color(ink).width(Length::Fill),
            close,
        ].align_y(Alignment::Center);
        let mut body = column![].spacing(12).padding(Padding::ZERO.right(14));
        if let Some(track) = self.current_track() {
            let song = format!("{} · {}", track.artists, track.title);
            body = body.push(text(song).size(15).font(ui::font_medium()).color(ink));
        }
        if let (Some(s), Some(player)) = (self.current_stream(), self.player.as_ref()) {
            let (name, verified) = badge(&s.codec, s.verified_flac);
            let codec = if verified { "FLAC".to_owned() } else { api::codec_name(&s.codec) };
            let title = match (name, verified) {
                (_, true) => "FLAC · подтверждён плеером".to_owned(),
                ("FLAC*", _) => "FLAC* · по данным источника, без проверки".to_owned(),
                _ => codec,
            };
            let chart = Spectrum { bands: player.spectrum_handle(), live: self.monitor_visible(), lite: self.lite };
            let caption = if self.muted || self.volume == 0. { "Звук выключен" }
                else if !self.is_playing() { "Пауза" } else { "Спектр на выходе плеера" };
            let note = |s: &'static str| text(s).size(12).color(quiet);
            let graph = column![
                iced::widget::canvas(chart).width(Length::Fill).height(90),
                row![note("Бас"), Space::new().width(Length::Fill), note(caption),
                    Space::new().width(Length::Fill), note("Верх")],
            ].spacing(6);
            let entry = |label: &'static str, value: String| row![
                text(label).size(13).color(quiet).width(148),
                text(value).size(14).color(ink).width(Length::Fill),
            ].spacing(12).align_y(Alignment::Center);
            let mut input = channel_info(s.rate, s.channels);
            if let Some(bits) = s.bits.filter(|n| *n > 0) { input.push_str(&format!(" · {bits} бит")); }
            let mut rows = column![
                entry("Источник", s.origin.to_owned()),
                entry("Качество в настройках", self.playback_quality().label().to_owned()),
                entry("Контейнер", s.container.to_owned()),
                entry("Декодер", s.decoder.to_owned()),
                entry("Запись", input),
            ].spacing(8);
            if let Some(n) = s.reported_kbps {
                rows = rows.push(entry("Битрейт источника", format!("{n} кбит/с")));
            }
            if let Some(n) = s.kbps {
                rows = rows.push(entry("Средний битрейт", format!("≈ {n} кбит/с с контейнером")));
            }
            if let Some(n) = self.traffic.cap() {
                rows = rows.push(entry("Лимит для сети", format!("{n} кбит/с")));
            }
            if s.bytes > 0 {
                let file = size_mb(s.bytes);
                rows = if s.downloaded < s.bytes {
                    rows.push(entry("Загружено", format!("{} из {file}", size_mb(s.downloaded))))
                } else { rows.push(entry("Размер файла", file)) };
            }
            rows = rows.push(entry("Микшер ASIS", channel_info(s.output_rate, s.output_channels)));
            if let Some(player)=self.player.as_ref(){
                rows=rows.push(entry("Аудиовыход",format!("{} · {}",player.pan.output_label(),player.output_label())))
                    .push(entry("Обработка ASIS",if self.studio.pure {"Pure Audio".to_owned()}else{player.pan.eq_label()}));
            }
            if let Some(p) = self.current_track().and_then(|t| audio_profile::get(&t.id))
                .filter(|p| p.pulse >= 0.15 && p.tempo.is_finite() && p.tempo > 0.) {
                rows = rows.push(entry("Темп", format!("≈ {:.0} BPM", p.tempo)));
            }
            body = body.push(text(title).size(17).font(ui::font_medium()).color(if verified { accent } else { ink }))
                .push(graph).push(rows)
                .push(note("Спектр измеряется после обработки звука в ASIS. Система и устройство вывода могут дополнительно изменить сигнал."));
        } else {
            let empty = if self.starting { "Загружаем запись…" } else { "Начните воспроизведение, чтобы узнать формат записи." };
            body = body.push(text(empty).size(14).color(quiet));
        }
        let (width, height) = *WINDOW.lock().unwrap();
        let tall = (height - INFO_MARGIN - 94.).max(96.);
        let panel = container(column![head,
            container(ui::scroll(body).style(ui::scroll_still)).max_height(tall),
        ].spacing(12)).width(TUNE_WIDTH.min((width - 28.).max(280.))).padding(22)
            .style(ui::popover_faded(alpha));
        let panel = reveal(panel).scale(0.94 + 0.06 * alpha, 0.5, 0.5).shift(0., 10. * (1. - alpha));
        let dim = Color::BLACK.scale_alpha(0.6 * alpha);
        let inside = mouse_area(panel).on_press(Message::DialogInput(self.dialog_text.clone()));
        let backdrop = container(inside).center(Length::Fill)
            .style(move |_| container::Style::default().background(dim));
        reveal(mouse_area(backdrop).on_press(Message::MenuClose)).inert(!self.dialog_fade.live).into()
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
    fn flac_pill_requires_decoder_evidence_not_a_filename_or_setting() {
        assert_eq!(badge("flac-mp4", true), ("FLAC", true));
        assert_eq!(badge("flac", false), ("FLAC*", false));
        assert_eq!(badge("flac-mp4", false), ("FLAC*", false));
        assert_eq!(badge("aac-mp4", false), ("AAC", false));
        assert_eq!(badge("mp3", false), ("MP3", false));
        assert_eq!(badge("", false), ("Звук", false));
        assert_eq!(badge("lossless", false), ("Звук", false));
    }

    #[test]
    fn stream_and_output_frequencies_do_not_lose_precision() {
        assert_eq!(channel_info(44100, 2), "44,1 кГц · стерео");
        assert_eq!(channel_info(48000, 1), "48 кГц · моно");
        assert_eq!(channel_info(22050, 6), "22,05 кГц · каналов 6");
    }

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
