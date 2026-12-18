use crate::{ui, Message};
use iced::{
    mouse, touch,
    widget::canvas::{self, Action, Event, Frame, Geometry, Path},
    Point, Rectangle, Renderer, Theme,
};
use serde_json::{json, Value};

const UNIT: u16 = 10_000;
const TOTAL: i64 = UNIT as i64 * UNIT as i64;
const RADIUS: f32 = 18.0;

/// Clockwise from the upper left: active, fun, calm, sad.
/// Fixed-point coordinates keep ties deterministic even after a restart.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Mix {
    x: u16,
    y: u16,
}

impl Mix {
    pub const CENTER: Self = Self {
        x: UNIT / 2,
        y: UNIT / 2,
    };
    const CORNERS: [Self; 4] = [
        Self { x: 0, y: 0 },
        Self { x: UNIT, y: 0 },
        Self { x: UNIT, y: UNIT },
        Self { x: 0, y: UNIT },
    ];
    pub fn from_choice(choice: usize) -> Option<Self> {
        Self::CORNERS.get(choice.checked_sub(1)?).copied()
    }
    pub fn choice(self) -> usize {
        Self::CORNERS
            .iter()
            .position(|p| *p == self)
            .map_or(0, |i| i + 1)
    }
    fn weights(self) -> [i64; 4] {
        let (x, y, u) = (i64::from(self.x), i64::from(self.y), i64::from(UNIT));
        [(u - x) * (u - y), x * (u - y), x * y, (u - x) * y]
    }
    pub fn percentages(self) -> [i64; 4] {
        let weights = self.weights();
        let mut pct = weights.map(|n| 100 * n / TOTAL);
        let mut order = [0, 1, 2, 3];
        order.sort_by_key(|&i| -(weights[i] * 100 % TOTAL));
        let remaining = 100 - pct.iter().sum::<i64>();
        for i in order.into_iter().take(remaining as usize) {
            pct[i] += 1;
        }
        pct
    }
    pub fn bias(self, target: usize, affinity: [f32; 4]) -> f64 {
        let expected = self
            .weights()
            .iter()
            .zip(affinity)
            .map(|(&w, a)| w as f64 * f64::from(a))
            .sum::<f64>()
            / TOTAL as f64;
        2.0 * (f64::from(affinity[target]) - 0.5) + (expected - 0.5)
    }
    fn at(p: Point, bounds: Rectangle) -> Self {
        let axis = |v: f32, extent: f32| {
            (((v - RADIUS) / (extent - 2.0 * RADIUS).max(1.0)).clamp(0.0, 1.0) * f32::from(UNIT))
                .round() as u16
        };
        Self {
            x: axis(p.x, bounds.width),
            y: axis(p.y, bounds.height),
        }
    }
}

/// One independent cycle for new sessions and another for positions in a batch.
/// Advance only when the corresponding session or position actually gets used.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Cycle([i64; 4]);
impl Cycle {
    pub fn advance(&mut self, point: Mix) -> usize {
        let mut best = 0;
        for (i, w) in point.weights().into_iter().enumerate() {
            self.0[i] += w;
            if self.0[i] > self.0[best] {
                best = i;
            }
        }
        self.0[best] -= TOTAL;
        best
    }
    pub fn peek(mut self, point: Mix) -> usize {
        self.advance(point)
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Tuning {
    pub point: Option<Mix>,
    pub sessions: Cycle,
}
impl Tuning {
    pub fn parse(v: &Value, legacy: usize) -> Self {
        let axis = |n: &Value| {
            n.as_u64()
                .filter(|x| *x <= u64::from(UNIT))
                .map(|x| x as u16)
        };
        let Some((x, y)) = axis(&v["x"]).zip(axis(&v["y"])) else {
            return Self {
                point: Mix::from_choice(legacy),
                ..Default::default()
            };
        };
        let sessions = serde_json::from_value::<[i64; 4]>(v["credits"].clone())
            .ok()
            .filter(|a| {
                a.iter().all(|n| (-2 * TOTAL..=2 * TOTAL).contains(n)) && a.iter().sum::<i64>() == 0
            })
            .map(Cycle)
            .unwrap_or_default();
        Self {
            point: Some(Mix { x, y }),
            sessions,
        }
    }
    pub fn as_json(self) -> Value {
        match self.point {
            Some(p) => json!({"x":p.x,"y":p.y,"credits":self.sessions.0}),
            None => Value::Null,
        }
    }
    pub fn seed_choice(self, base: &[String], cycle: Cycle) -> usize {
        self.point
            .filter(|_| base == [crate::api::MY_WAVE])
            .map_or(0, |p| cycle.peek(p) + 1)
    }
}

pub fn is_filtered_home(seeds:&[String],genre:&str)->bool {
    seeds.len()==2 && genre.starts_with("genre:") &&
        seeds.iter().any(|s|s==crate::api::MY_WAVE) && seeds.iter().any(|s|s==genre)
}
#[test]
fn restoring_own_genre_keeps_mood_but_never_claims_a_manual_station(){
    let home = crate::api::MY_WAVE.to_owned();
    let rock = "genre:rock".to_string();
    assert!(is_filtered_home(&[home.clone(),rock.clone()], &rock));
    assert!(!is_filtered_home(&[home,rock.clone()], "genre:pop"));
    assert!(!is_filtered_home(&[rock.clone()], &rock));
    assert!(!is_filtered_home(&["artist:1".into(),rock.clone()], &rock));
}

pub fn load() -> String {
    std::fs::read_to_string(crate::api::config_dir().join("wave-genre.txt"))
        .ok()
        .filter(|s| s.starts_with("genre:") && s.len() < 120 && !s.contains([',', '\n', '\r']))
        .unwrap_or_default()
}
pub fn save(seed: &str) {
    let _ = std::fs::write(crate::api::config_dir().join("wave-genre.txt"), seed);
}

pub struct Pad(pub Option<Mix>);
#[derive(PartialEq, Eq)]
pub enum Drag {
    Mouse,
    Finger(touch::Finger),
}

impl canvas::Program<Message> for Pad {
    type State = Option<Drag>;
    fn update(
        &self,
        state: &mut Self::State,
        event: &Event,
        bounds: Rectangle,
        cursor: mouse::Cursor,
    ) -> Option<Action<Message>> {
        let at = match *event {
            Event::Mouse(mouse::Event::ButtonPressed(mouse::Button::Left)) if state.is_none() => {
                let at = cursor.position_in(bounds)?;
                *state = Some(Drag::Mouse);
                at
            }
            Event::Mouse(mouse::Event::CursorMoved { position }) if *state == Some(Drag::Mouse) => {
                Point::new(position.x - bounds.x, position.y - bounds.y)
            }
            Event::Mouse(mouse::Event::ButtonReleased(mouse::Button::Left))
                if *state == Some(Drag::Mouse) =>
            {
                *state = None;
                return Some(Action::request_redraw().and_capture());
            }
            Event::Touch(touch::Event::FingerPressed { id, position })
                if state.is_none() && bounds.contains(position) =>
            {
                *state = Some(Drag::Finger(id));
                Point::new(position.x - bounds.x, position.y - bounds.y)
            }
            Event::Touch(touch::Event::FingerMoved { id, position })
                if *state == Some(Drag::Finger(id)) =>
            {
                Point::new(position.x - bounds.x, position.y - bounds.y)
            }
            Event::Touch(
                touch::Event::FingerLifted { id, .. } | touch::Event::FingerLost { id, .. },
            ) if *state == Some(Drag::Finger(id)) => {
                *state = None;
                return Some(Action::request_redraw().and_capture());
            }
            Event::Window(iced::window::Event::Unfocused) => {
                *state = None;
                return None;
            }
            _ => return None,
        };
        let mix = Mix::at(at, bounds);
        Some(Action::publish(Message::WaveMood(Some(mix))).and_capture())
    }
    fn draw(
        &self,
        _: &Self::State,
        renderer: &Renderer,
        _: &Theme,
        bounds: Rectangle,
        _: mouse::Cursor,
    ) -> Vec<Geometry> {
        let mut f = Frame::new(renderer, bounds.size());
        let c = ui::c();
        let at = |x: f32, y: f32| {
            Point::new(
                RADIUS + x * (bounds.width - 2. * RADIUS),
                RADIUS + y * (bounds.height - 2. * RADIUS),
            )
        };
        for x in 0..9 {
            for y in 0..5 {
                f.fill(
                    &Path::circle(at(x as f32 / 8., y as f32 / 4.), 1.8),
                    c.muted.scale_alpha(0.55),
                );
            }
        }
        if let Some(point) = self.0 {
            let p = at(
                f32::from(point.x) / f32::from(UNIT),
                f32::from(point.y) / f32::from(UNIT),
            );
            f.fill(&Path::circle(p, RADIUS), c.accent.scale_alpha(0.22));
            f.fill(&Path::circle(p, 12.), c.text);
            f.fill(&Path::circle(p, 10.), c.accent);
        }
        vec![f.into_geometry()]
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn drag_preserves_edges_and_interior() {
        let bounds = Rectangle::with_size(iced::Size::new(536., 136.));
        let p = |x, y| Mix::at(Point::new(x, y), bounds);
        assert_eq!(
            [p(18., 18.), p(518., 18.), p(536., 136.), p(-3., 150.)],
            Mix::CORNERS
        );
        assert_eq!(p(268., 68.), Mix::CENTER);
        assert_eq!(p(268., 68.).percentages(), [25; 4]);
        assert_eq!(p(168., 88.).percentages(), [21, 9, 21, 49]);
        assert_eq!(p(268., 18.).percentages(), [50, 50, 0, 0]);
        assert_eq!(p(518., 68.).percentages(), [0, 50, 50, 0]);
        assert_eq!(p(268., 118.).percentages(), [0, 0, 50, 50]);
        assert_eq!(p(18., 68.).percentages(), [50, 0, 0, 50]);
        for x in (0..=UNIT).step_by(113) {
            for y in (0..=UNIT).step_by(237) {
                let v = Mix { x, y };
                assert_eq!(v.weights().iter().sum::<i64>(), TOTAL);
                assert_eq!(v.percentages().iter().sum::<i64>(), 100);
            }
        }
        let tiny = p(268.01, 68.01);
        assert_eq!(tiny.percentages(), [25; 4]);
        assert_ne!(tiny.weights(), Mix::CENTER.weights());
    }
    #[test]
    fn old_mood_upgrades_and_reset_remains_distinct_from_center() {
        assert_eq!(Tuning::parse(&Value::Null, 0).point, None);
        for i in 1..=4 {
            let upgraded = Tuning::parse(&Value::Null, i);
            let point = upgraded.point.unwrap();
            assert_eq!(point.choice(), i);
            assert_eq!(point.percentages()[i - 1], 100);
            assert_eq!(Tuning::parse(&upgraded.as_json(), 0), upgraded);
        }
        let broken = json!({"x":10001,"y":0});
        assert_eq!(Tuning::parse(&broken, 2).point, Mix::from_choice(2));
        let bad_credits = json!({"x":5000,"y":5000,"credits":[i64::MAX,i64::MIN,1,0]});
        let t = Tuning::parse(&bad_credits, 0);
        assert_eq!(t.point, Some(Mix::CENTER));
        assert_eq!(t.sessions, Cycle::default());
    }
    #[test]
    fn session_mix_survives_reload_and_skips_custom_stations() {
        let me = vec![crate::api::MY_WAVE.to_owned()];
        let mut cycle = Cycle::default();
        for step in 0..12 {
            assert_eq!(cycle.advance(Mix::CENTER), step % 4);
        }
        let point = Mix { x: 3000, y: 7000 };
        let mut actual = [0; 4];
        let mut tuning = Tuning {
            point: Some(point),
            ..Default::default()
        };
        for _ in 0..100 {
            let k = tuning.seed_choice(&me, tuning.sessions);
            assert_eq!(
                tuning.seed_choice(&["artist:42".into()], tuning.sessions),
                0
            );
            assert_eq!(
                tuning.seed_choice(&[me[0].clone(), "mood:sad".into()], tuning.sessions),
                0
            );
            assert_eq!(k, tuning.sessions.advance(point) + 1);
            actual[k - 1] += 1;
            tuning = Tuning::parse(&tuning.as_json(), 0);
            assert_eq!(tuning.point, Some(point));
        }
        assert_eq!(actual, [21, 9, 21, 49]);
        assert_eq!(Tuning::default().seed_choice(&me, cycle), 0);
    }
}
