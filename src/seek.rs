//! Перемотка в обоих плеерах и ползунки громкости.

use std::cell::Cell;
use std::f32::consts::TAU;
use std::rc::Rc;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use iced::mouse;
use iced::widget::canvas::{self, Action, Event, Frame, Geometry, LineCap, LineJoin, Path, Stroke};
use iced::{window, Color, Point, Rectangle, Renderer, Size, Theme};

use crate::{player::SPECTRUM_BANDS, settings::TrackStyle, ui, Message};

const THIN: f32 = 3.0;
const THICK: f32 = 5.0;
const KNOB: f32 = 6.0;
/// За сколько секунд полоска откликается на наведение.
const FADE: f32 = 0.12;

type Bands = [f32; SPECTRUM_BANDS];
type AudioBands = Arc<[AtomicU32; SPECTRUM_BANDS]>;

/// Одна копия последнего видимого спектра для мини-плеера, большого плеера и настроек.
/// При паузе аудиомикшер продолжает выдавать тишину, поэтому сохраняем кадр на стороне UI.
#[derive(Clone, Default)]
pub struct TrackSpectrum {
    input: Option<AudioBands>,
    gain: f32,
    frame: Rc<Cell<(Option<Instant>, Bands)>>,
}

impl TrackSpectrum {
    pub fn bind(&mut self, input: Option<AudioBands>, gain: f32) {
        self.input = input;
        self.gain = gain;
    }

    pub fn clear(&mut self) {
        self.input = None;
        self.frame.set(Default::default());
    }

    fn sample(&self, now: Instant) -> Bands {
        let (last, mut levels) = self.frame.get();
        let Some(input) = &self.input else { return levels };
        // Несколько шкал в одном кадре читают одно измерение. У FFT уже сглажена атака.
        let dt = last.map_or(1.0, |time| now.saturating_duration_since(time).as_secs_f32());
        if dt < 0.004 { return levels; }
        let release = (-dt / 0.080).exp();
        for (height, band) in levels.iter_mut().zip(input.iter()) {
            let raw = f32::from_bits(band.load(Ordering::Relaxed));
            let target = if raw.is_finite() && raw > 0.0 && self.gain > 0.0 {
                // FFT снимается после регулятора громкости. Диапазон шкалы от -66 до -6 дБ.
                ((20.0 * (raw / self.gain).log10() + 66.0) / 60.0).clamp(0.0, 1.0)
            } else { 0.0 };
            *height = target + (*height - target).max(0.0) * release;
            if *height < 0.001 { *height = 0.0; }
        }
        self.frame.set((Some(now), levels));
        levels
    }
}

/// Низкие частоты слева, высокие у бегунка. Между полосами интерполируем реальные уровни.
fn spectrum_height(bands: &Bands, fraction: f32) -> f32 {
    let position = (fraction * SPECTRUM_BANDS as f32 - 0.5).clamp(0.0, (SPECTRUM_BANDS - 1) as f32);
    let left = position as usize;
    let right = (left + 1).min(SPECTRUM_BANDS - 1);
    bands[left] + (bands[right] - bands[left]) * (position - left as f32)
}

fn phase_delta(style: TrackStyle, seconds: f32) -> f32 {
    let rate = match style {
        TrackStyle::Classic | TrackStyle::Equalizer => 0.0,
        TrackStyle::Ribbon => 0.65,
        _ => 1.0,
    };
    seconds * rate * TAU / 1.28
}

pub struct Seek {
    pub value: f32,
    pub total: f32,
    pub on_change: fn(f32) -> Message,
    /// Что отправить, когда полоску отпустили.
    pub on_done: Option<Message>,
}

#[derive(Default)]
pub struct State {
    dragging: bool,
    hovered: bool,
    level: f32,
    last: Option<Instant>,
}

fn value_at(cursor: Point, bounds: Rectangle, total: f32) -> f32 {
    ((cursor.x - bounds.x) / bounds.width.max(0.001)).clamp(0.0, 1.0) * total
}

impl Seek {
    fn input(&self, state: &mut State, event: &Event, bounds: Rectangle, cursor: mouse::Cursor, path: Rectangle) -> Option<Action<Message>> {
        let hovered = cursor.is_over(bounds);
        match event {
            Event::Mouse(mouse::Event::ButtonPressed(mouse::Button::Left)) => {
                let position = cursor.position().filter(|_| hovered)?;
                state.dragging = true;
                Some(Action::publish((self.on_change)(value_at(position, path, self.total))).and_capture())
            }
            Event::Mouse(mouse::Event::CursorMoved { position }) if state.dragging => Some(Action::publish((self.on_change)(value_at(*position, path, self.total))).and_capture()),
            Event::Mouse(mouse::Event::ButtonReleased(mouse::Button::Left)) | Event::Window(window::Event::Unfocused) if state.dragging => {
                state.dragging = false;
                Some(self.on_done.clone().map_or_else(Action::request_redraw, Action::publish))
            }
            Event::Window(window::Event::RedrawRequested(now)) => {
                let elapsed = state.last.map_or(0.0, |last| now.saturating_duration_since(last).as_secs_f32());
                let target = if hovered || state.dragging { 1.0 } else { 0.0 };
                state.hovered = hovered;
                state.level += (target - state.level).clamp(-elapsed / FADE, elapsed / FADE);
                state.last = (state.level != target).then_some(*now);
                (state.level != target).then(Action::request_redraw)
            }
            _ if hovered != state.hovered => {
                state.hovered = hovered;
                Some(Action::request_redraw())
            }
            _ => None,
        }
    }
}

fn rail(bounds:Rectangle,volume:bool)->Rectangle {
    if !volume{return bounds}
    let inset=KNOB.min(bounds.width/4.).min(bounds.height/2.);
    Rectangle{x:bounds.x+inset,width:bounds.width-2.*inset,..bounds}
}

#[test]
fn quiet_rail_first_pixels_move_the_knob(){
    let bounds=Rectangle{x:25.,y:18.,width:138.,height:24.};
    let path=rail(bounds,true);
    for i in 0..=6{
        let x=path.x+i as f32;
        let value=value_at(Point::new(x,20.),path,1.);
        assert!((path.x+value*path.width-x).abs()<0.0001);
    }
    assert_eq!(value_at(Point::new(bounds.x,20.),path,1.),0.);
    assert_eq!(value_at(Point::new(bounds.x+bounds.width,20.),path,1.),1.);
}

impl canvas::Program<Message> for Seek {
    type State = State;

    fn update(&self, state: &mut State, event: &Event, bounds: Rectangle, cursor: mouse::Cursor) -> Option<Action<Message>> {
        self.input(state, event, bounds, cursor, rail(bounds,self.on_done.is_none()))
    }

    fn draw(&self, state: &State, renderer: &Renderer, _: &Theme, bounds: Rectangle, _: mouse::Cursor) -> Vec<Geometry> {
        if bounds.width < 1.0 || bounds.height < 1.0 {
            return vec![];
        }
        let mut frame = Frame::new(renderer, bounds.size());
        let thick = (THIN + (THICK - THIN) * state.level).min(bounds.height);
        let path=rail(bounds,self.on_done.is_none());
        let inset=path.x-bounds.x;
        let top = (bounds.height - thick) / 2.0;
        let bar = |frame: &mut Frame, width: f32, color: Color| {
            if width > 0.0 {
                frame.fill(&Path::rounded_rectangle(Point::new(inset, top), Size::new(width, thick), (width.min(thick) / 2.0).into()), color);
            }
        };
        bar(&mut frame, path.width, ui::c().control_pressed);
        let to = (self.value / self.total.max(0.001)).clamp(0.0, 1.0) * path.width;
        bar(&mut frame, to, ui::c().accent);
        if state.level > 0.0 {
            let r = KNOB.min(bounds.width.min(bounds.height) / 2.0);
            let center = Point::new((inset+to).clamp(r, bounds.width - r), bounds.height / 2.0);
            frame.fill(&Path::circle(center, r * state.level), ui::c().accent);
        }
        vec![frame.into_geometry()]
    }

    fn mouse_interaction(&self, state: &State, bounds: Rectangle, cursor: mouse::Cursor) -> mouse::Interaction {
        if state.dragging || cursor.is_over(bounds) {
            mouse::Interaction::Pointer
        } else {
            mouse::Interaction::default()
        }
    }
}

/// Обе шкалы используют одни координаты для рисования, клика и перетаскивания.
pub struct TrackSeek {
    pub slider: Seek,
    pub style: TrackStyle,
    pub spectrum: TrackSpectrum,
    pub id: String,
    pub expanded: bool,
    pub speed: f32,
    pub seeking: bool,
}

#[derive(Default)]
pub struct TrackState {
    slider: State,
    id: String,
    last: Option<Instant>,
    sample: f32,
    shown: f32,
    phase: f32,
}

fn track_path(bounds: Rectangle) -> Rectangle {
    // Вмещает максимальный размер бегунка и его ореол с обоих концов.
    let edge = 10.0_f32.min((bounds.width - 1.0).max(0.0) * 0.5);
    Rectangle { x: bounds.x + edge, width: (bounds.width - 2.0 * edge).max(0.0), ..bounds }
}

fn thumb_x(rail: Rectangle, value: f32, total: f32) -> f32 {
    rail.x + rail.width * (value / total.max(0.001)).clamp(0.0, 1.0)
}

fn comet_offset(t: f32, length: f32, phase: f32, height: f32) -> f32 {
    // Нулевой наклон и нулевая высота в обеих точках стыка с прямой.
    let envelope = 16.0 * t * t * (1.0 - t) * (1.0 - t);
    let amplitude = height.clamp(0.0, 4.8) * (length / 32.0).clamp(0.0, 1.0);
    (TAU * (1.0 - t) * 1.4 - phase).sin() * amplitude * envelope
}

fn envelope(x: f32, length: f32, ramp: f32) -> f32 {
    let t = (x.min(length - x) / ramp).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

fn pen(width: f32, color: Color) -> Stroke<'static> {
    Stroke::default().with_width(width).with_color(color).with_line_cap(LineCap::Round).with_line_join(LineJoin::Round)
}

// Равномерная сетка на всей шкале. При смене позиции первые точки не сдвигаются.
fn marks(rail: f32, length: f32, spacing: f32, limit: usize) -> impl Iterator<Item = (f32, f32)> {
    let columns = (rail / spacing).floor().clamp(1.0, limit as f32);
    let step = rail / columns;
    let shown = ((length / step).floor() as usize).min(columns as usize);
    (0..shown).map(move |i| (i as f32, (i as f32 + 0.5) * step))
}

/// Одна отрисовка для обоих размеров плеера и образца в настройках.
/// Фигуры группируем в контуры, число шагов ограничиваем для широких окон.
fn played(frame: &mut Frame, style: TrackStyle, phase: f32, spectrum: &TrackSpectrum, start: Point, length: f32, width: f32, radius: f32) {
    if length <= 0.0 {
        return;
    }
    let accent = ui::c().accent;
    let at = |x, y| Point::new(start.x + x, start.y + y);
    let end = at(length, 0.0);
    let line = || Path::line(start, end);
    let rail = (frame.width() - 2.0 * start.x).max(length);
    let height = (start.y - width).clamp(0.0, 8.0);
    let style = if length < 8.0 || height < 1.0 { TrackStyle::Classic } else { style };
    match style {
        TrackStyle::Classic => frame.stroke(&line(), pen(width, accent)),
        TrackStyle::Comet => {
            let tail = (length - radius).clamp(0.0, 38.0);
            let curve = Path::new(|p| {
                p.move_to(start);
                let offset = length - radius - tail;
                if offset > 0.0 {
                    p.line_to(at(offset, 0.0));
                }
                if tail > 1.0 {
                    for step in 1..=40 {
                        let t = step as f32 / 40.0;
                        p.line_to(at(offset + t * tail, comet_offset(t, tail, phase, height)));
                    }
                }
                p.line_to(end);
            });
            frame.stroke(&curve, pen(width, accent));
        }
        TrackStyle::Equalizer => {
            let bands = spectrum.sample(Instant::now());
            frame.stroke(&line(), pen(width, accent));
            if bands.iter().all(|&level| level == 0.0) {
                return;
            }
            let bars = Path::new(|p| {
                for (_, x) in marks(rail, length, 4.5, 320) {
                    let level = spectrum_height(&bands, x / length);
                    let extra = height * envelope(x, length, 10.0) * level;
                    if extra < 0.05 { continue; }
                    let h = width * 0.5 - 1.0 + extra;
                    p.move_to(at(x, -h));
                    p.line_to(at(x, h));
                }
            });
            frame.stroke(&bars, pen(2.0, accent.scale_alpha(0.82)));
        }
        TrackStyle::Ribbon => {
            let count = (length / 2.0).clamp(12.0, 640.0) as usize;
            for back in [true, false] {
                let ribbon = Path::new(|p| {
                    p.move_to(start);
                    for i in 1..count {
                        let x = length * i as f32 / count as f32;
                        let swell = 0.7 + 0.3 * (0.035 * x - phase).cos();
                        let wave = if back { -(0.10 * x - phase).sin() } else { (0.11 * x - 2.0 * phase).sin() };
                        p.line_to(at(x, wave * swell * height * 0.8 * envelope(x, length, 16.0)));
                    }
                    p.line_to(end);
                });
                frame.stroke(&ribbon, if back { pen(width * 0.5, accent.scale_alpha(0.45)) } else { pen(width * 0.78, accent) });
            }
        }
        TrackStyle::Orbits => {
            frame.stroke(&line(), pen(width * 0.65, accent));
            let spacing = 62.0;
            let mut x = phase / TAU * spacing;
            while x < length {
                let r = height * 0.82 * envelope(x, length, 15.0);
                if r > 1.5 {
                    frame.stroke(&Path::circle(at(x, 0.0), r), pen(1.3, accent.scale_alpha(0.56)));
                    let (dy, dx) = (phase * 2.0 + x * 0.065).sin_cos();
                    for sign in [1.0, -1.0] {
                        frame.fill(&Path::circle(at(x + dx * sign * r, dy * sign * r), r.min(1.9)), accent);
                    }
                }
                x += spacing;
            }
        }
        TrackStyle::Metronome => {
            frame.stroke(&line(), pen(width * 0.45, accent.scale_alpha(0.52)));
            let dots = Path::new(|p| {
                for (i, x) in marks(rail, length, 8.0, 240) {
                    let beat = 0.5 + 0.5 * (phase - i * 0.56).cos();
                    let r = (width * 0.38 + 1.96 * beat.powi(3) * envelope(x, length, 9.0)).min(3.9);
                    p.circle(at(x, 0.0), r);
                }
            });
            frame.fill(&dots, accent);
        }
    }
}

/// Короткая демонстрация при каждом выборе, без таймера на весь сеанс.
pub struct Preview {
    pub style: TrackStyle,
    pub animate: bool,
    pub spectrum: TrackSpectrum,
}

impl canvas::Program<Message> for Preview {
    type State = (Option<TrackStyle>, Option<Instant>, f32);

    fn update(&self, state: &mut Self::State, event: &Event, _: Rectangle, _: mouse::Cursor) -> Option<Action<Message>> {
        let Event::Window(window::Event::RedrawRequested(now)) = event else { return None };
        if !self.animate || matches!(self.style, TrackStyle::Classic | TrackStyle::Equalizer) || !crate::caption::visible() {
            *state = Default::default();
            return None;
        }
        if state.0 != Some(self.style) {
            *state = (Some(self.style), Some(*now), 0.0);
        }
        let elapsed = now.saturating_duration_since(state.1?).as_secs_f32();
        if elapsed >= 2.56 {
            state.1 = None;
            state.2 = 0.0;
            return None;
        }
        state.2 = phase_delta(self.style, elapsed) % TAU;
        Some(Action::request_redraw_at(*now + crate::frame_budget::delay(33)))
    }

    fn draw(&self, state: &Self::State, renderer: &Renderer, _: &Theme, bounds: Rectangle, _: mouse::Cursor) -> Vec<Geometry> {
        if bounds.width < 24.0 || bounds.height < 18.0 {
            return vec![];
        }
        let mut frame = Frame::new(renderer, bounds.size());
        let rail = track_path(bounds);
        let start = Point::new(rail.x - bounds.x, bounds.height * 0.5);
        let distance = rail.width * 0.67;
        let thumb = Point::new(start.x + distance, start.y);
        let end = Point::new(start.x + rail.width, start.y);
        frame.stroke(&Path::line(thumb, end), pen(4.0, ui::c().control_pressed));
        played(&mut frame, self.style, state.2, &self.spectrum, start, distance, 4.0, 6.0);
        frame.fill(&Path::circle(thumb, 8.0), ui::c().accent.scale_alpha(0.14));
        frame.fill(&Path::circle(thumb, 6.0), ui::c().accent);
        vec![frame.into_geometry()]
    }
}

impl TrackState {
    /// Smooth the 500 ms player ticks without sending synthetic seek events to
    /// the audio engine. Limit extrapolation if the decoder or network stalls.
    fn advance(&mut self, bar: &TrackSeek, now: Instant, visible: bool) -> bool {
        let value = bar.slider.value;
        let moving = visible && bar.speed > 0.0 && !bar.seeking && !self.slider.dragging;
        let changed = self.id != bar.id;
        if changed {
            self.id.clone_from(&bar.id);
            self.phase = 0.0;
        }
        let dt = self.last.map_or(0.0, |last| now.saturating_duration_since(last).as_secs_f32());
        if changed || !moving || dt > 0.75
            || value < self.sample || (value - self.shown).abs() > 0.7 * bar.speed.max(1.0)
        {
            self.shown = value;
        } else {
            let predicted = (self.shown + dt * bar.speed).min(value + 0.65 * bar.speed);
            self.shown = predicted.max(value);
        }
        self.sample = value;
        self.shown = self.shown.clamp(0.0, bar.slider.total);
        let animate = moving && self.shown < bar.slider.total && self.shown < value + 0.65 * bar.speed;
        if animate && !changed {
            self.phase = (self.phase + phase_delta(bar.style, dt.min(0.08))) % TAU;
        }
        self.last = animate.then_some(now);
        animate
    }
}

impl TrackSeek {
    fn redraw_interval(&self, width: f32) -> Duration {
        // Only a moving, visible player reaches this point. Keyboard focus
        // controls decorative redraws, not the playback timeline.
        Duration::from_millis(if self.style == TrackStyle::Classic {
            (250.0 * self.slider.total / (width * self.speed)).clamp(33.0, 100.0) as u64
        } else if self.expanded {
            16
        } else {
            33
        })
    }
}

impl canvas::Program<Message> for TrackSeek {
    type State = TrackState;

    fn update(&self, state: &mut TrackState, event: &Event, bounds: Rectangle, cursor: mouse::Cursor) -> Option<Action<Message>> {
        if state.id != self.id {
            state.slider.dragging = false;
        }
        let action = self.slider.input(&mut state.slider, event, bounds, cursor, track_path(bounds));
        if let Event::Window(window::Event::RedrawRequested(now)) = event {
            let visible = crate::frame_budget::playback_visible() && bounds.width > 1.0 && bounds.height > 1.0;
            if state.advance(self, *now, visible) && action.is_none() {
                return Some(Action::request_redraw_at(*now + self.redraw_interval(bounds.width)));
            }
        }
        if action.is_none() && matches!(event, Event::Mouse(mouse::Event::CursorMoved { .. })) && cursor.is_over(bounds) {
            return Some(Action::request_redraw());
        }
        action
    }

    fn draw(&self, state: &TrackState, renderer: &Renderer, _: &Theme, bounds: Rectangle, cursor: mouse::Cursor) -> Vec<Geometry> {
        if bounds.width < 5.0 || bounds.height < 6.0 {
            return vec![];
        }
        let mut frame = Frame::new(renderer, bounds.size());
        let rail = track_path(bounds);
        let x0 = rail.x - bounds.x;
        let mid = bounds.height * 0.5;
        let dragging = self.seeking || state.slider.dragging;
        let value = if dragging || state.id != self.id || self.speed <= 0.0 {
            self.slider.value
        } else {
            state.shown
        };
        let center = Point::new(thumb_x(rail, value, self.slider.total) - bounds.x, mid);
        let distance = (center.x - x0).clamp(0.0, rail.width);
        let hover = crate::anim::ease_out(state.slider.level);
        let width = (if self.expanded { 4.0 } else { 3.0 }) + hover;
        let radius = if self.expanded { 6.0 + hover } else { 4.5 + hover * 1.5 };
        let radius = radius.min(x0).min(mid);
        let stroke = |size| Stroke::default().with_width(size).with_line_cap(LineCap::Round).with_line_join(LineJoin::Round);
        let colors = ui::c();
        let accent = colors.accent;
        if distance < rail.width {
            let ahead = Path::line(center, Point::new(x0 + rail.width, mid));
            frame.stroke(&ahead, stroke(width).with_color(colors.control_pressed));
        }
        // При ручной перемотке прямая линия для точного позиционирования.
        let style = if dragging { TrackStyle::Classic } else { self.style };
        played(&mut frame, style, state.phase, &self.spectrum, Point::new(x0, mid), distance, width, radius);
        // Метка под курсором не сдвигает позицию воспроизведения до клика.
        if !dragging && hover > 0.0 {
            if let Some(pos) = cursor.position_in(bounds) {
                let x = pos.x.clamp(x0, x0 + rail.width);
                if (center.x - x).abs() > radius + 5.0 {
                    let h = (width * 0.5 + 2.0 * hover).min(mid - 1.0);
                    let mark = Path::line(Point::new(x, mid - h), Point::new(x, mid + h));
                    frame.stroke(&mark, stroke(2.0).with_color(colors.strong.scale_alpha(0.8 * hover)));
                }
            }
        }
        if radius > 0.0 {
            let halo = (radius + 2.0 + hover).min(x0).min(mid);
            frame.fill(&Path::circle(center, halo), accent.scale_alpha(0.14 + 0.1 * hover));
            frame.fill(&Path::circle(center, radius), accent);
        }
        vec![frame.into_geometry()]
    }

    fn mouse_interaction(&self, state: &TrackState, bounds: Rectangle, cursor: mouse::Cursor) -> mouse::Interaction {
        canvas::Program::mouse_interaction(&self.slider, &state.slider, bounds, cursor)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn value_follows_cursor() {
        let bounds = Rectangle::new(Point::new(100.0, 0.0), Size::new(200.0, 50.0));
        assert_eq!(value_at(Point::new(200.0, 10.0), bounds, 60.0), 30.0);
        assert_eq!(value_at(Point::new(0.0, 10.0), bounds, 60.0), 0.0);
    }

    #[test]
    fn track_thumb_and_hit_target_share_both_edges() {
        let bounds = Rectangle::new(Point::new(121.0, 0.0), Size::new(246.0, 26.0));
        let path = track_path(bounds);
        assert!(path.x - bounds.x > KNOB);
        assert_eq!(value_at(Point::new(path.x, 13.0), path, 90.0), 0.0);
        assert_eq!(value_at(Point::new(path.x + path.width, 13.0), path, 90.0), 90.0);
        assert_eq!(value_at(Point::new(244.0, 13.0), path, 90.0), 45.0);
    }

    #[test]
    fn both_players_scrub_to_exactly_the_position_under_the_thumb() {
        for (width, height) in [(300.0, 28.0), (1290.0, 24.0), (421.75, 28.0), (26.0, 24.0)] {
            let bounds = Rectangle::new(Point::new(127.25, 30.0), Size::new(width, height));
            let rail = track_path(bounds);
            let total = 449.0;
            for value in [0.0, 0.1, 21.0, 124.5, 245.0, 448.9, total] {
                let x = thumb_x(rail, value, total);
                assert!(x - 10.0 >= bounds.x && x + 10.0 <= bounds.x + width);
                let actual = value_at(Point::new(x, 41.0), rail, total);
                assert!((actual - value).abs() < 0.002, "{actual} != {value}");
            }
            assert_eq!(value_at(Point::new(bounds.x, 33.0), rail, total), 0.0);
            assert_eq!(value_at(Point::new(bounds.x + width, 33.0), rail, total), total);
        }
    }

    #[test]
    fn comet_tapers_at_both_ends() {
        for phase in [0.0, 1.0, 2.0, 4.0] {
            for length in [0.0, 1.0, 12.0, 34.0] {
                assert_eq!(comet_offset(0.0, length, phase, 9.0), 0.0);
                assert_eq!(comet_offset(1.0, length, phase, 9.0), 0.0);
            }
        }
    }

    #[test]
    fn ornaments_taper_and_cover_wide_rails_without_reflow() {
        for width in [24.0, 390.0, 900.5, 1920.0, 3840.0] {
            for (step, limit) in [(4.5, 320), (8.0, 240)] {
                let full: Vec<_> = marks(width, width, step, limit).collect();
                assert!(full.len() <= limit);
                assert!(full.last().unwrap().1 > width * 0.8);
                for length in [0.0, 0.1, width * 0.67, width] {
                    let partial: Vec<_> = marks(width, length, step, limit).collect();
                    assert!(partial.iter().all(|&(_, x)| x >= 0.0 && x < length));
                    assert!(full.starts_with(&partial));
                    assert_eq!(envelope(0.0, length, 9.0), 0.0);
                    assert_eq!(envelope(length, length, 9.0), 0.0);
                }
            }
        }
    }

    #[test]
    fn equalizer_uses_real_bands_and_holds_the_same_frame_across_views_on_pause() {
        let input: AudioBands = Arc::default();
        let mut meter = TrackSpectrum::default();
        let now = Instant::now();
        meter.bind(Some(input.clone()), 0.25);
        assert_eq!(meter.sample(now), [0.0; SPECTRUM_BANDS]);
        input[3].store(0.125_f32.to_bits(), Ordering::Relaxed);
        input[4].store(f32::NAN.to_bits(), Ordering::Relaxed);
        let peak = meter.sample(now + Duration::from_millis(32));
        assert!(peak[3] > 0.99);
        assert!(peak.iter().enumerate().all(|(i, &v)| i == 3 || v == 0.0));
        assert_eq!(spectrum_height(&peak, 3.5 / SPECTRUM_BANDS as f32), peak[3]);
        assert_eq!(spectrum_height(&peak, 4.0 / SPECTRUM_BANDS as f32), peak[3] * 0.5);
        assert_eq!(spectrum_height(&peak, 0.0), 0.0);
        assert_eq!(spectrum_height(&peak, 1.0), 0.0);
        meter.bind(None, 0.0);
        input[3].store(0, Ordering::Relaxed);
        let expanded = meter.clone();
        assert_eq!(expanded.sample(now + Duration::from_secs(8)), peak);
        meter.bind(Some(input), 0.25);
        assert_eq!(meter.sample(now + Duration::from_secs(9)), [0.0; SPECTRUM_BANDS]);
        meter.clear();
        assert_eq!(expanded.sample(now + Duration::from_secs(10)), [0.0; SPECTRUM_BANDS]);
    }

    #[test]
    fn ribbon_slows_down_without_changing_other_effects_or_the_playback_clock() {
        let old = 0.05 * TAU / 1.28;
        for style in TrackStyle::ALL {
            let expected = match style {
                TrackStyle::Classic | TrackStyle::Equalizer => 0.0,
                TrackStyle::Ribbon => old * 0.65,
                _ => old,
            };
            assert!((phase_delta(style, 0.05) - expected).abs() < 1e-6);
        }
    }

    #[test]
    fn visible_wave_keeps_moving_between_samples_after_focus_loss() {
        for expanded in [false, true] {
            let mut bar = TrackSeek {
                slider: Seek { value: 10.0, total: 60.0, on_change: Message::Seek, on_done: Some(Message::SeekDone) },
                id: "14".into(), style: TrackStyle::Ribbon, spectrum: TrackSpectrum::default(),
                expanded, speed: 1.0, seeking: false,
            };
            let now = Instant::now();
            let step = bar.redraw_interval(800.0);
            let tick = crate::frame_budget::playback_tick(true);
            assert_eq!(step.as_millis(), if expanded {16} else {33});
            let mut state = TrackState::default();
            let mut sample = Duration::ZERO;
            let mut elapsed = Duration::ZERO;
            while elapsed < Duration::from_secs(5) {
                if elapsed >= sample + tick {
                    sample += tick;
                    bar.slider.value = 10.0 + sample.as_secs_f32();
                }
                let previous = (state.shown, state.phase);
                assert!(state.advance(&bar, now + elapsed, true));
                if !elapsed.is_zero() {
                    assert!(state.shown > previous.0);
                    assert_ne!(state.phase, previous.1);
                }
                elapsed += step;
            }
            assert!(!state.advance(&bar, now + elapsed, false));
            assert!(state.last.is_none());
            bar.slider.value = 18.0;
            assert!(state.advance(&bar, now + Duration::from_secs(8), true));
            assert_eq!(state.shown, 18.0);
        }
    }

    #[test]
    fn both_players_animate_only_the_selected_motion_styles() {
        let now = Instant::now();
        for style in TrackStyle::ALL {
            for expanded in [false, true] {
                let mut state = TrackState::default();
                let bar = TrackSeek {
                    slider: Seek { value: 5.0, total: 60.0, on_change: Message::Seek, on_done: Some(Message::SeekDone) },
                    id: "14".into(), style, spectrum: TrackSpectrum::default(), expanded, speed: 1.0, seeking: false,
                };
                assert!(state.advance(&bar, now, true));
                assert!(state.advance(&bar, now + Duration::from_millis(32), true));
                assert_eq!(state.phase > 0.0, !matches!(style, TrackStyle::Classic | TrackStyle::Equalizer));
                assert!((state.shown - 5.032).abs() < 1e-5);
                let phase = state.phase;
                state.slider.dragging = true;
                assert!(!state.advance(&bar, now + Duration::from_millis(50), true));
                assert_eq!(state.phase, phase);
            }
        }
    }

    #[test]
    fn tick_smoothing_stops_on_pause_seek_hidden_and_classic_keeps_a_straight_line() {
        let mut state = TrackState::default();
        let mut bar = TrackSeek {
            slider: Seek { value: 10.0, total: 60.0, on_change: Message::Seek, on_done: Some(Message::SeekDone) },
            id: "14".into(), style: TrackStyle::Comet, spectrum: TrackSpectrum::default(), expanded: true, speed: 1.0, seeking: false,
        };
        let at = Instant::now();
        assert!(state.advance(&bar, at, true));
        assert!(state.advance(&bar, at + Duration::from_millis(250), true));
        assert_eq!(state.shown, 10.25);
        bar.speed = 0.0;
        bar.slider.value = 10.27;
        let phase = state.phase;
        assert!(!state.advance(&bar, at + Duration::from_millis(300), true));
        assert_eq!((state.phase, state.shown), (phase, 10.27));
        bar.speed = 1.0;
        bar.seeking = true;
        bar.slider.value = 2.0;
        assert!(!state.advance(&bar, at + Duration::from_secs(1), true));
        assert_eq!(state.shown, 2.0);
        bar.seeking = false;
        assert!(!state.advance(&bar, at + Duration::from_secs(2), false));
        bar.expanded = false;
        bar.style = TrackStyle::Classic;
        assert!(state.advance(&bar, at + Duration::from_secs(3), true));
        assert!(state.advance(&bar, at + Duration::from_millis(3250), true));
        assert_eq!((state.phase, state.shown), (phase, 2.25));
        // Пока нет новых данных декодера, шкала не должна убегать вперёд.
        assert!(!state.advance(&bar, at + Duration::from_millis(3700), true));
        assert_eq!(state.shown, 2.65);
        bar.id = "15".into();
        bar.slider.value = 0.0;
        assert!(state.advance(&bar, at + Duration::from_secs(4), true));
        assert_eq!((state.phase, state.shown), (0.0, 0.0));
    }
}
