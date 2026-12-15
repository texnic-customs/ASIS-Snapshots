//! Полоска перемотки и громкости: при наведении плавно становится толще и показывает бегунок.

use std::f32::consts::TAU;
use std::time::{Duration, Instant};

use iced::mouse;
use iced::widget::canvas::{self, Action, Event, Frame, Geometry, LineCap, LineJoin, Path, Stroke};
use iced::{window, Color, Point, Rectangle, Renderer, Size, Theme};

use crate::{ui, Message};

const THIN: f32 = 3.0;
const THICK: f32 = 5.0;
const KNOB: f32 = 6.0;
/// За сколько секунд полоска откликается на наведение.
const FADE: f32 = 0.12;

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
                let position = cursor.position_in(bounds).map(|_| cursor.position())??;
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

impl canvas::Program<Message> for Seek {
    type State = State;

    fn update(&self, state: &mut State, event: &Event, bounds: Rectangle, cursor: mouse::Cursor) -> Option<Action<Message>> {
        self.input(state, event, bounds, cursor, bounds)
    }

    fn draw(&self, state: &State, renderer: &Renderer, _: &Theme, bounds: Rectangle, _: mouse::Cursor) -> Vec<Geometry> {
        let mut frame = Frame::new(renderer, bounds.size());
        let thick = THIN + (THICK - THIN) * state.level;
        let top = (bounds.height - thick) / 2.0;
        let bar = |frame: &mut Frame, width: f32, color: Color| {
            frame.fill(&Path::rounded_rectangle(Point::new(0.0, top), Size::new(width, thick), (thick / 2.0).into()), color);
        };
        bar(&mut frame, bounds.width, ui::c().control_pressed);
        let to = (self.value / self.total.max(0.001)).clamp(0.0, 1.0) * bounds.width;
        bar(&mut frame, to, if state.level > 0.0 { ui::c().accent } else { ui::c().strong });
        if state.level > 0.0 {
            let center = Point::new(to.clamp(KNOB, (bounds.width - KNOB).max(KNOB)), bounds.height / 2.0);
            frame.fill(&Path::circle(center, KNOB * state.level), ui::c().strong);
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

/// Track controls have a visible thumb. The mini player shares its hit testing,
/// but only the expanded player needs animation frames.
pub struct TrackSeek {
    pub slider: Seek,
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
    let edge = (KNOB + 2.0).min((bounds.width - 1.0).max(0.0) * 0.5);
    Rectangle { x: bounds.x + edge, width: (bounds.width - 2.0 * edge).max(0.0), ..bounds }
}

fn comet_offset(t: f32, length: f32, phase: f32, height: f32) -> f32 {
    let behind = (1.0 - t) * length;
    let tip = (behind / 9.0).clamp(0.0, 1.0);
    let envelope = t * t * tip * tip * (3.0 - 2.0 * tip);
    let amplitude = height.min(9.2) * (length / 26.0).min(1.0);
    (TAU * behind / 16.0 - phase).sin() * amplitude * envelope
}

impl TrackState {
    /// Smooth the 500 ms player ticks without sending synthetic seek events to
    /// the audio engine. Limit extrapolation if the decoder or network stalls.
    fn advance(&mut self, bar: &TrackSeek, now: Instant, visible: bool) -> bool {
        let value = bar.slider.value;
        let moving = visible && bar.expanded && bar.speed > 0.0 && !bar.seeking && !self.slider.dragging;
        let changed = self.id != bar.id;
        if changed {
            self.id.clone_from(&bar.id);
            self.phase = 0.0;
        }
        let dt = self.last.map_or(0.0, |last| now.saturating_duration_since(last).as_secs_f32());
        if changed || bar.seeking || self.slider.dragging || !bar.expanded || dt > 0.75
            || value < self.sample || (value - self.shown).abs() > 0.7 * bar.speed.max(1.0)
        {
            self.shown = value;
        } else if moving {
            let predicted = (self.shown + dt * bar.speed).min(value + 0.65 * bar.speed);
            self.shown = predicted.max(value);
        } else if value != self.sample {
            self.shown = value;
        }
        self.sample = value;
        self.shown = self.shown.clamp(0.0, bar.slider.total);
        let animate = moving && self.shown < bar.slider.total && self.shown < value + 0.65 * bar.speed;
        if animate {
            self.phase = (self.phase + dt.min(0.08) * TAU / 1.024) % TAU;
        }
        self.last = animate.then_some(now);
        animate
    }
}

impl canvas::Program<Message> for TrackSeek {
    type State = TrackState;

    fn update(&self, state: &mut TrackState, event: &Event, bounds: Rectangle, cursor: mouse::Cursor) -> Option<Action<Message>> {
        let action = self.slider.input(&mut state.slider, event, bounds, cursor, track_path(bounds));
        if let Event::Window(window::Event::RedrawRequested(now)) = event {
            let visible = crate::caption::visible() && bounds.width > 1.0 && bounds.height > 1.0;
            if state.advance(self, *now, visible) && action.is_none() {
                return Some(Action::request_redraw_at(*now + Duration::from_millis(16)));
            }
        }
        action
    }

    fn draw(&self, state: &TrackState, renderer: &Renderer, _: &Theme, bounds: Rectangle, _: mouse::Cursor) -> Vec<Geometry> {
        let mut frame = Frame::new(renderer, bounds.size());
        let rail = track_path(bounds);
        let x0 = rail.x - bounds.x;
        let mid = bounds.height * 0.5;
        let value = if self.seeking || state.slider.dragging || !self.expanded || state.id != self.id {
            self.slider.value
        } else {
            state.shown
        };
        let distance = rail.width * (value / self.slider.total.max(0.001)).clamp(0.0, 1.0);
        let center = Point::new(x0 + distance, mid);
        let hover = state.slider.level;
        let width = if self.expanded { 3.2 + hover * 0.8 } else { 2.4 + hover };
        let stroke = |size| Stroke::default().with_width(size).with_line_cap(LineCap::Round).with_line_join(LineJoin::Round);
        let accent = ui::c().accent;
        if distance < rail.width {
            let ahead = Path::line(center, Point::new(x0 + rail.width, mid));
            frame.stroke(&ahead, stroke(width).with_color(ui::c().control_pressed));
        }
        let tail = if self.expanded { distance.min(34.0) } else { 0.0 };
        if distance > tail {
            let played = Path::line(Point::new(x0, mid), Point::new(center.x - tail, mid));
            frame.stroke(&played, stroke(width).with_color(accent));
        }
        if tail > 0.0 {
            let path = Path::new(|p| {
                p.move_to(Point::new(center.x - tail, mid));
                for step in 1..=64 {
                    let t = step as f32 / 64.0;
                    let dy = comet_offset(t, tail, state.phase, (mid - width).max(0.0));
                    p.line_to(Point::new(center.x - tail * (1.0 - t), mid + dy));
                }
            });
            frame.stroke(&path, stroke(width + 3.0).with_color(accent.scale_alpha(0.15)));
            frame.stroke(&path, stroke(width).with_color(accent));
        }
        let radius = if self.expanded { 5.2 + hover * 1.4 } else { 3.5 + hover * 1.8 };
        let radius = radius.min(x0).min(mid);
        if radius > 0.0 {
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
    fn comet_tapers_at_both_ends() {
        for phase in [0.0, 1.0, 2.0, 4.0] {
            for length in [0.0, 1.0, 12.0, 34.0] {
                assert_eq!(comet_offset(0.0, length, phase, 9.0), 0.0);
                assert_eq!(comet_offset(1.0, length, phase, 9.0), 0.0);
            }
        }
    }

    #[test]
    fn tick_smoothing_stops_on_pause_seek_hidden_and_mini() {
        let mut state = TrackState::default();
        let mut bar = TrackSeek {
            slider: Seek { value: 10.0, total: 60.0, on_change: Message::Seek, on_done: Some(Message::SeekDone) },
            id: "14".into(), expanded: true, speed: 1.0, seeking: false,
        };
        let at = Instant::now();
        assert!(state.advance(&bar, at, true));
        assert!(state.advance(&bar, at + Duration::from_millis(250), true));
        assert_eq!(state.shown, 10.25);
        bar.speed = 0.0;
        let phase = state.phase;
        assert!(!state.advance(&bar, at + Duration::from_millis(300), true));
        assert_eq!((state.phase, state.shown), (phase, 10.25));
        bar.speed = 1.0;
        bar.seeking = true;
        bar.slider.value = 2.0;
        assert!(!state.advance(&bar, at + Duration::from_secs(1), true));
        assert_eq!(state.shown, 2.0);
        bar.seeking = false;
        assert!(!state.advance(&bar, at + Duration::from_secs(2), false));
        bar.expanded = false;
        assert!(!state.advance(&bar, at + Duration::from_secs(3), true));
    }
}
