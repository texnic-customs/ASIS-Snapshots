//! Синхронный текст. Виджет владеет разметкой и перемещает её без перестройки
//! страницы и без обратных событий прокрутки от программного перехода.
use std::time::{Duration, Instant};
use iced::advanced::layout::{self, Layout};
use iced::advanced::renderer;
use iced::advanced::text::{self, Paragraph as _, Renderer as _};
use iced::advanced::widget::{tree, Tree, Widget};
use iced::advanced::{Clipboard, Renderer as _, Shell};
use iced::{alignment, mouse, touch, window, Color, Element, Event, Length, Pixels, Point, Rectangle, Renderer, Size, Theme};
use crate::{api::Lyrics, ui, App, Message};

pub(super) fn page_art(width: f32, height: f32) -> Option<f32> {
    (width >= 680.0 && height >= 345.0)
        .then(|| (width * 0.36).min(height - 104.0).min(460.0))
}

pub(super) fn full_art(line: f32, height: f32) -> Option<f32> {
    let edge = (height - 358.0).min(line * 0.78).min(360.0);
    (edge >= 86.0).then_some(edge)
}

/// Only the paint transform moves. Wrapping and the line scroller keep
/// their final viewport throughout the transition, including reversals.
#[derive(Default)]
pub(super) struct Motion {
    value: f32,
    open: bool,
}

impl Motion {
    pub fn target(&mut self, open: bool, immediate: bool) {
        self.open = open;
        if immediate { self.value = if open { 1. } else { 0. }; }
    }
    pub fn busy(&self) -> bool { if self.open { self.value < 1. } else { self.value > 0. } }
    pub fn mounted(&self) -> bool { self.open || self.value > 0. }
    pub fn advance(&mut self, elapsed: f32) {
        self.value = (self.value + elapsed / if self.open { 0.34 } else { -0.26 }).clamp(0., 1.);
    }
    pub fn shown(&self) -> f32 { self.value * self.value * (3. - 2. * self.value) }
}

// Прокрутка и подсветка идут независимо. Как только аудиочасы дошли до
// метки, новая строка уже ярче прежней, даже если она длится один кадр.
const TRANSITION: f32 = 0.48;
const TINT_BLEND: f32 = 0.12;
const HOLD: Duration = Duration::from_secs(5);

pub(super) fn wake_up(now: Instant, position: f32, next: Option<f32>, speed: f32) -> Option<Instant> {
    let secs = (next? - position) / speed;
    // Повторная сверка нужна, если часы аудиодрайвера отстали от таймера окна.
    (secs.is_finite() && (0.0..86400.0).contains(&secs))
        .then(|| now + Duration::from_secs_f32(secs.max(0.016)))
}

pub(super) fn synced<'a>(app: &'a App, id: &'a str, lyrics: &'a Lyrics, opacity: f32) -> Element<'a, Message> {
    Element::new(Pane { app, id, lyrics, opacity })
}

struct Pane<'a> {
    app: &'a App,
    id: &'a str,
    lyrics: &'a Lyrics,
    opacity: f32,
}

impl Pane<'_> {
    fn seek(&self, index: usize) -> Option<f32> {
        let (time, words) = self.lyrics.lines.get(index)?;
        if words.is_empty() {
            return None;
        }
        self.app.lyrics_rhythm.as_ref().map_or(*time, |guide| guide.seek(index))
            .filter(|t| t.is_finite() && *t >= 0.0 && *t < 86400.0)
    }
}

type Paragraph = <Renderer as text::Renderer>::Paragraph;

struct Row {
    paragraph: Option<Paragraph>,
    center: f32,
    height: f32,
    width: f32,
}

impl Row {
    fn new(words: &str, width: f32, size: f32, credit: bool, top: f32) -> Self {
        let paragraph = (!words.is_empty()).then(|| Paragraph::with_text(text::Text {
            content: words,
            bounds: Size::new(width, f32::INFINITY),
            size: Pixels(size),
            line_height: text::LineHeight::Relative(1.25),
            font: if credit { ui::font() } else { ui::font_lyrics() },
            align_x: text::Alignment::Center,
            align_y: alignment::Vertical::Top,
            shaping: text::Shaping::Advanced,
            wrapping: text::Wrapping::WordOrGlyph,
        }));
        let measured = paragraph.as_ref().map_or(Size::new(size * 2.0, size * 1.6), |p| p.min_bounds());
        Self { paragraph, center: top + measured.height * 0.5, width: measured.width, height: measured.height }
    }

    fn top(&self) -> f32 { self.center - self.height * 0.5 }
    fn bottom(&self) -> f32 { self.center + self.height * 0.5 }
}

#[derive(Default)]
struct Scroll {
    /// Координата фрагмента текста, проходящего через центр панели.
    y: f32,
    tween: Option<(Instant, f32, f32, f32)>,
    hold: Option<Instant>,
    wheel_after: Option<Instant>,
}

impl Scroll {
    fn select(&mut self, now: Instant, to: f32) {
        // Общая плавная прокрутка окна посылает остаток движения колеса ещё
        // несколько кадров. Он не должен вернуть паузу в слежении после клика.
        self.wheel_after = Some(now + Duration::from_millis(450));
        self.start(now, to, 0.36);
    }

    fn wheel(&mut self, delta: f32, limit: f32, now: Instant) {
        if self.wheel_after.is_some_and(|until| now < until) {
            return;
        }
        self.manual(delta, limit, now);
    }

    fn start(&mut self, now: Instant, to: f32, duration: f32) {
        self.hold = None;
        self.tween = (self.y != to).then_some((now, self.y, to, duration));
    }

    fn step(&mut self, now: Instant) {
        if let Some((started, from, to, duration)) = self.tween {
            let t = now.saturating_duration_since(started).as_secs_f32() / duration;
            if t >= 1.0 {
                self.y = to;
                self.tween = None;
            } else {
                self.y = from + (to - from) * crate::smooth_step(t);
            }
        }
    }

    fn manual(&mut self, delta: f32, limit: f32, now: Instant) {
        self.tween = None;
        self.hold = Some(now + HOLD);
        self.y = (self.y - delta).clamp(0.0, limit);
    }
}

#[derive(Default)]
struct State {
    id: String,
    revision: u64,
    width: f32,
    size: u8,
    rows: Vec<Row>,
    scroll: Scroll,
    active: Option<usize>,
    previous: Option<usize>,
    changed: Option<Instant>,
    hover: Option<usize>,
    pressed: Option<(Point, Option<usize>)>,
    drag: Option<f32>,
}

// The player header and bottom controls can have different heights. Use
// the same screen-space anchor for layout, clipping and pointer hit testing.
fn focus_in(bounds:Rectangle,window_height:f32)->f32{
    let inset=(bounds.height*0.24).clamp(0.,60.);
    (window_height*0.5).clamp(bounds.y+inset,bounds.y+bounds.height-inset)
}
fn focus(bounds:Rectangle)->f32{
    let height=crate::WINDOW.try_lock().map_or(bounds.center_y()*2.,|w|w.1);
    focus_in(bounds,height)
}

impl State {
    fn accent_mix(&self, now: Instant) -> f32 {
        self.changed.map_or(1.0, |at| {
            let phase = (now.saturating_duration_since(at).as_secs_f32() / TINT_BLEND).min(1.0);
            0.72 + 0.28 * crate::smooth_step(phase)
        })
    }

    fn center(&self, active: Option<usize>) -> f32 {
        self.rows.get(active.unwrap_or(0)).map_or(0.0, |row| row.center)
    }

    fn measure(&mut self, pane: &Pane<'_>, width: f32) {
        let size = pane.app.lyrics_size;
        let revision = pane.app.manual.revision();
        if self.id == pane.id && self.revision == revision && self.width == width && self.size == size {
            return;
        }
        *self = Self {
            id: pane.id.to_owned(),
            revision, width, size,
            active: pane.app.lyrics_line,
            rows: Vec::with_capacity(pane.lyrics.lines.len() + 2),
            ..Self::default()
        };
        let mut top = 0.0;
        let mut add = |words: &str, size: f32, credit| {
            let row = Row::new(words, (width - 40.0).max(1.0), size, credit, top);
            top = row.bottom() + 18.0;
            self.rows.push(row);
        };
        for (_, words) in &pane.lyrics.lines {
            add(words, f32::from(size), false);
        }
        if !pane.lyrics.authors.is_empty() {
            add(&format!("Авторы: {}", pane.lyrics.authors.join(", ")), 14.0, true);
        }
        if !matches!(pane.lyrics.source, "Яндекс Музыка" | "Мой текст" | "ASIS") {
            add(&format!("Текст: {}", pane.lyrics.source), 13.0, true);
        }
        self.scroll.y = self.center(self.active);
    }

    fn advance(&mut self, now: Instant, active: Option<usize>, next: Option<Instant>) {
        self.scroll.step(now);
        if active != self.active {
            self.previous = self.active;
            self.changed = Some(now);
            self.active = active;
            if self.scroll.hold.is_none() {
                // На плотных куплетах оставляем две трети текущей строки
                // неподвижной в центре. Таймер next уже учитывает скорость.
                let duration = next.map_or(TRANSITION, |at|
                    (at.saturating_duration_since(now).as_secs_f32() / 3.0).clamp(0.016, TRANSITION));
                self.scroll.start(now, self.center(active), duration);
            }
        }
        if self.drag.is_none() && self.scroll.hold.is_some_and(|until| now >= until) {
            self.scroll.start(now, self.center(active), 0.55);
        }
        if self.changed.is_some_and(|at| now.saturating_duration_since(at).as_secs_f32() >= TINT_BLEND) {
            self.changed = None;
            self.previous = None;
        }
    }

    fn visible(&self, height: f32) -> std::ops::Range<usize> {
        let first = self.rows.partition_point(|r| r.bottom() < self.scroll.y - height * 0.5);
        let end = self.rows.partition_point(|r| r.top() <= self.scroll.y + height * 0.5);
        first..end
    }

    fn hit(&self,point:Point,bounds:Rectangle)->Option<usize>{
        self.hit_at(point,bounds,focus(bounds))
    }

    fn hit_at(&self, point: Point, bounds: Rectangle, focus_y:f32) -> Option<usize> {
        if !bounds.contains(point) { return None; }
        let y = self.scroll.y + point.y - focus_y;
        let index = self.rows.partition_point(|r| r.bottom() + 5.0 < y);
        let row = self.rows.get(index)?;
        (y >= row.top() - 5.0 && (point.x - bounds.center_x()).abs() <= row.width * 0.5 + 6.0)
            .then_some(index)
    }

    fn scroll_by(&mut self, delta: f32) {
        let limit = self.rows.last().map_or(0.0, Row::bottom);
        self.scroll.manual(delta, limit, Instant::now());
    }
}

impl Widget<Message, Theme, Renderer> for Pane<'_> {
    fn tag(&self) -> tree::Tag { tree::Tag::of::<State>() }

    fn state(&self) -> tree::State { tree::State::new(State::default()) }

    fn size(&self) -> Size<Length> { Size::new(Length::Fill, Length::Fill) }

    fn layout(&mut self, tree: &mut Tree, _: &Renderer, limits: &layout::Limits) -> layout::Node {
        let bounds = limits.resolve(Length::Fill, Length::Fill, Size::ZERO);
        tree.state.downcast_mut::<State>().measure(self, bounds.width);
        layout::Node::new(bounds)
    }

    fn update(&mut self, tree: &mut Tree, event: &Event, layout: Layout<'_>, cursor: mouse::Cursor,
        _: &Renderer, _: &mut dyn Clipboard, shell: &mut Shell<'_, Message>, viewport: &Rectangle) {
        let state = tree.state.downcast_mut::<State>();
        let bounds = layout.bounds();
        let mouse = cursor.position_over(*viewport);
        let now = Instant::now();
        match event {
            Event::Window(window::Event::RedrawRequested(at)) => {
                let due = self.app.lyrics_due;
                state.advance(*at, self.app.lyrics_line, due);
                if let Some(at) = due {
                    if now >= at {
                        shell.publish(Message::LyricsPulse);
                        // Pulse обновляет активную строку в App после этого
                        // события. Не ждём следующего общего тика плеера.
                        shell.request_redraw();
                    } else {
                        shell.request_redraw_at(at);
                    }
                }
                if let Some(until) = state.scroll.hold.filter(|_| state.drag.is_none()) {
                    shell.request_redraw_at(until);
                }
                let dots = state.active.and_then(|i| state.rows.get(i)).is_some_and(|r| r.paragraph.is_none());
                if state.scroll.tween.is_some() || state.changed.is_some() || (dots && self.app.is_playing()) {
                    if crate::frame_budget::focused() { shell.request_redraw(); }
                    else { shell.request_redraw_at(now + crate::frame_budget::delay(16)); }
                }
            }
            Event::Mouse(mouse::Event::WheelScrolled { delta }) if cursor.is_over(bounds) => {
                let delta = match *delta {
                    mouse::ScrollDelta::Pixels { y, .. } => y,
                    mouse::ScrollDelta::Lines { y, .. } => y * crate::WHEEL_PIXELS,
                };
                if delta != 0.0 {
                    let limit = state.rows.last().map_or(0.0, Row::bottom);
                    state.scroll.wheel(delta, limit, now);
                    shell.capture_event();
                    shell.request_redraw();
                }
            }
            Event::Mouse(mouse::Event::ButtonPressed(mouse::Button::Right)) => {
                if let Some(i) = mouse.and_then(|p| state.hit(p, bounds))
                    .filter(|&i| self.lyrics.lines.get(i).is_some_and(|(_, w)| !w.trim().is_empty())) {
                    state.scroll.select(now, state.center(self.app.lyrics_line));
                    shell.publish(Message::LyricsRhythm(self.id.to_owned(), crate::rhythm::Action::Mark(i)));
                    shell.capture_event();
                    shell.request_redraw();
                }
            }
            Event::Mouse(mouse::Event::ButtonPressed(mouse::Button::Left)) | Event::Touch(touch::Event::FingerPressed { .. }) => {
                if let Some(point) = pointer(event, mouse).filter(|p| bounds.contains(*p)) {
                    state.pressed = Some((point, state.hit(point, bounds)));
                    shell.capture_event();
                }
            }
            Event::Touch(touch::Event::FingerMoved { position, .. }) | Event::Mouse(mouse::Event::CursorMoved { position }) => {
                if let Some((start, _)) = state.pressed {
                    if state.drag.is_some() || (position.y - start.y).abs() > 5.0 {
                        let last = state.drag.replace(position.y).unwrap_or(start.y);
                        state.scroll_by(position.y - last);
                        shell.capture_event();
                        shell.request_redraw();
                    }
                }
            }
            Event::Touch(touch::Event::FingerLifted { .. }) | Event::Mouse(mouse::Event::ButtonReleased(mouse::Button::Left)) => {
                if let Some((start, pressed)) = state.pressed.take() {
                    let click = pointer(event, mouse).is_some_and(|p| p.distance(start) <= 6.0);
                    if state.drag.take().is_none() && click {
                        if let Some((i, time)) = pressed.and_then(|i| self.seek(i).map(|t| (i, t))) {
                            // Даже повторный клик на текущей строке снимает паузу после прокрутки.
                            state.scroll.select(now, state.center(Some(i)));
                            shell.publish(Message::LyricsSeek(self.id.to_owned(), time));
                        }
                    }
                    shell.capture_event();
                    shell.request_redraw();
                }
            }
            Event::Window(window::Event::Unfocused) | Event::Touch(touch::Event::FingerLost { .. }) => {
                state.pressed = None;
                state.drag = None;
                shell.request_redraw();
            }
            _ => {}
        }
        let hover = mouse.and_then(|p| state.hit(p, bounds)).filter(|&i| self.seek(i).is_some());
        if state.hover != hover {
            state.hover = hover;
            shell.request_redraw();
        }
    }

    fn mouse_interaction(&self, tree: &Tree, layout: Layout<'_>, cursor: mouse::Cursor, viewport: &Rectangle, _: &Renderer) -> mouse::Interaction {
        let state = tree.state.downcast_ref::<State>();
        if state.drag.is_some() { return mouse::Interaction::Grabbing; }
        let hit = cursor.position_over(*viewport).and_then(|p| state.hit(p, layout.bounds()));
        if hit.and_then(|i| self.seek(i)).is_some() { mouse::Interaction::Pointer } else { mouse::Interaction::default() }
    }

    fn draw(&self, tree: &Tree, renderer: &mut Renderer, _: &Theme, _: &renderer::Style, layout: Layout<'_>, _: mouse::Cursor, viewport: &Rectangle) {
        let state = tree.state.downcast_ref::<State>();
        let opacity = self.opacity;
        let bounds = layout.bounds();
        let Some(clip) = bounds.intersection(viewport) else { return };
        let palette = ui::c();
        let mix = state.accent_mix(Instant::now());
        renderer.with_layer(clip, |renderer| {
            let focus_y=focus(bounds);
            for i in state.visible(bounds.height+2.*(bounds.center_y()-focus_y).abs()) {
                let row = &state.rows[i];
                let y = focus_y + (row.center - state.scroll.y);
                let current = state.active == Some(i);
                let focus = if current { mix } else if state.previous == Some(i) { 1.0 - mix } else { 0.0 };
                let edge = ((bounds.height * 0.5 - (y - bounds.center_y()).abs()) / (bounds.height * 0.17).max(1.0)).clamp(0.0, 1.0);
                let fade = opacity * if current { 1.0 } else { 0.24 + 0.76 * edge };
                if let Some(paragraph) = &row.paragraph {
                    let credit = i >= self.lyrics.lines.len();
                    let distance = i.abs_diff(state.active.unwrap_or(0)) as f32;
                    let alpha = if state.hover == Some(i) { 0.95 } else { (0.76 - 0.075 * distance).max(0.38) };
                    let base = palette.strong;
                    let lit = palette.accent;
                    let blend = |a: f32, b: f32| a + (b - a) * focus;
                    let color = if credit { palette.muted } else {
                        Color::from_rgba(blend(base.r, lit.r), blend(base.g, lit.g), blend(base.b, lit.b), blend(alpha, 1.0))
                    };
                    let origin = Point::new(bounds.center_x() - row.width * 0.5, y - row.height * 0.5);
                    renderer.fill_paragraph(paragraph, origin, color.scale_alpha(fade), clip);
                } else {
                    dots(renderer, Point::new(bounds.center_x(), y), row.height, current && self.app.is_playing(), fade);
                }
            }
        });
    }
}

fn pointer(event: &Event, mouse: Option<Point>) -> Option<Point> {
    match *event {
        Event::Touch(touch::Event::FingerPressed { position, .. } | touch::Event::FingerLifted { position, .. }) => Some(position),
        _ => mouse,
    }
}

fn dots(renderer: &mut Renderer, point: Point, height: f32, playing: bool, fade: f32) {
    let size = height * 0.23;
    let clock = if playing { crate::clock_seconds() } else { 0.0 };
    for i in -1..=1 {
        let phase = if playing { (clock * 5.0 - i as f32 * 0.8).sin() } else { -1.0 };
        let x = point.x + i as f32 * size * 1.75;
        let y = point.y - size * 0.35 * (1.0 + phase);
        let bounds = Rectangle::new(Point::new(x - size / 2.0, y - size / 2.0), Size::new(size, size));
        let color = ui::c().strong.scale_alpha(fade * (0.43 + phase * 0.25));
        renderer.fill_quad(renderer::Quad { bounds, border: iced::border::rounded(size / 2.0), ..Default::default() }, color);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn geometry(heights: &[f32]) -> State {
        let mut state = State::default();
        let mut top = 0.0;
        for &height in heights {
            state.rows.push(Row { paragraph: None, width: 120.0, center: top + height / 2.0, height });
            top += height + 18.0;
        }
        state
    }

    #[test]
    fn small_windows_leave_room_for_controls_and_text() {
        assert_eq!(page_art(610.0, 680.0), None);
        assert_eq!(page_art(900.0, 320.0), None);
        assert!(page_art(810.0, 440.0).unwrap() < 336.0);
        assert_eq!(full_art(400.0, 370.0), None);
        assert_eq!(full_art(540.0, 860.0), Some(360.0));
    }

    #[test]
    fn first_wrapped_and_last_lines_stop_at_the_exact_center() {
        let mut s = geometry(&[36.0, 108.0, 35.0, 16.0]);
        let now = Instant::now();
        for index in [0, 1, 2, 0] {
            s.advance(now, Some(index), None);
            s.advance(now + Duration::from_secs(1), Some(index), None);
            for h in [160.0, 720.0] {
                let b = Rectangle::new(Point::new(230.0, 62.0), Size::new(430.0, h));
                for height in [260.,458.,822.] {
                    let y=focus_in(b,height);
                    assert_eq!(s.hit_at(Point::new(b.center_x(),y),b,y),Some(index));
                    if h>500. { assert_eq!(y,height/2.); }
                }
                assert_eq!(s.rows[index].center - s.scroll.y, 0.0);
            }
        }
    }

    #[test]
    fn motion_is_monotone_and_frame_rate_independent() {
        let now = Instant::now();
        for step in [4, 17, 48, 100] {
            let mut s = Scroll::default();
            s.start(now, 560.0, TRANSITION);
            for n in (0..240).step_by(step) {
                let last = s.y;
                s.step(now + Duration::from_millis(n));
                assert!((last..=280.0).contains(&s.y));
            }
            s.step(now + Duration::from_millis(240));
            assert_eq!(s.y, 280.0);
            s.step(now + Duration::from_millis(480));
            assert_eq!(s.y, 560.0);
            assert!(s.tween.is_none());
        }
    }

    #[test]
    fn hand_scroll_waits_but_clicking_the_current_cue_centers_immediately() {
        let now = Instant::now();
        let mut s = geometry(&[32.0; 20]);
        s.scroll.manual(-420.0, 980.0, now);
        s.advance(now + Duration::from_secs(1), Some(15), None);
        assert_eq!(s.scroll.y, 420.0);
        s.scroll.select(now + Duration::from_secs(1), s.center(Some(15)));
        s.scroll.wheel(-1.0, 980.0, now + Duration::from_millis(1050));
        assert!(s.scroll.hold.is_none());
        s.advance(now + Duration::from_secs(2), Some(15), None);
        assert_eq!(s.scroll.y, s.center(Some(15)));
        s.scroll.wheel(4.0, 980.0, now + Duration::from_secs(2));
        assert!(s.scroll.hold.is_some());
    }

    #[test]
    fn rapid_cue_change_starts_from_actual_offset_and_meets_deadline() {
        let start = Instant::now();
        let mut s = geometry(&[32.0; 30]);
        s.advance(start, Some(18), None);
        let now = start + Duration::from_millis(180);
        s.advance(now, Some(18), None);
        let actual = s.scroll.y;
        s.advance(now, Some(6), Some(now + Duration::from_millis(200)));
        assert_eq!(s.scroll.y, actual);
        s.advance(now + Duration::from_millis(150), Some(6), None);
        assert_eq!(s.scroll.y, s.center(Some(6)));
    }

    #[test]
    fn active_color_switches_at_the_audio_cue_even_in_a_fast_passage() {
        let start = Instant::now();
        let mut s = geometry(&[32.0; 6]);
        let lyrics = Lyrics {
            shared_version: None,
            lines: (0..6).map(|i| (Some(i as f32 * 0.09), format!("Ряд {i}"))).collect(),
            authors: vec![], source: "Тест", view: None,
        };
        for i in 0..6 {
            let now = start + Duration::from_millis(i as u64 * 90);
            let next = now + Duration::from_millis(90);
            let position = i as f32 * 0.09;
            assert_eq!(lyrics.line_at(position - 0.001), s.active);
            s.advance(now, lyrics.line_at(position), Some(next));
            assert_eq!(s.active, Some(i));
            assert!(s.accent_mix(now) > 0.5);
            s.advance(now + Duration::from_millis(32), Some(i), Some(next));
            assert_eq!(s.scroll.y, s.center(Some(i)));
        }
        let now = start + Duration::from_millis(590);
        s.advance(now, Some(5), None);
        assert_eq!(s.accent_mix(now), 1.0);
        assert!(s.previous.is_none());
    }

    #[test]
    fn long_text_draws_only_the_visible_cues() {
        let mut s = geometry(&[32.0; 2000]);
        s.scroll.y = s.center(Some(1000));
        assert_eq!(s.visible(300.0), 997..1004);
    }

    #[test]
    fn panel_motion_reverses_without_reset_and_stops_at_both_ends() {
        let mut motion = Motion::default();
        motion.target(true, false);
        assert!(motion.busy() && motion.mounted());
        motion.advance(0.17);
        let half = motion.shown();
        assert!((half - 0.5).abs() < 1e-5);
        motion.target(false, false);
        assert_eq!(motion.shown(), half);
        motion.advance(0.08);
        assert!(motion.mounted() && motion.shown() < half);
        motion.target(true, false);
        motion.advance(0.34);
        assert!(!motion.busy() && motion.mounted());
        assert_eq!(motion.shown(), 1.);
        motion.target(false, false);
        motion.advance(0.26);
        assert!(!motion.busy() && !motion.mounted());
        motion.target(true, true);
        assert!(!motion.busy() && motion.mounted());
    }

    #[test]
    fn local_timer_is_driven_by_next_cue_and_playback_speed() {
        let now = Instant::now();
        assert_eq!(wake_up(now, 10.0, Some(11.0), 2.0), Some(now + Duration::from_millis(500)));
        assert_eq!(wake_up(now, 10.0, None, 1.0), None);
        assert_eq!(wake_up(now, 10.0, Some(f32::NAN), 1.0), None);
        assert_eq!(wake_up(now, 10.0, Some(f32::INFINITY), 1.0), None);
    }
}
