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

const LABELS: [&str; 4] = ["Энергично", "Весело", "Спокойно", "Грустно"];

/// Keep what was requested together with the generation. A newly opened
/// settings sheet and the cycle's next mood must not rename an existing queue.
#[derive(Clone, Debug)]
pub struct Request {
    pub id: u64,
    pub summary: String,
    pub asked: Vec<String>,
    pub point: Option<Mix>,
    pub phase: Phase,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Phase {
    Searching,
    Ready,
    Approximate,
    Local,
    Failed,
}

impl Request {
    pub fn new(id: u64, asked: &[String], point: Option<Mix>, stations: &[crate::stations::Station]) -> Self {
        let mut parts = Vec::new();
        if let Some(p) = point {
            if let Some(i) = p.choice().checked_sub(1) {
                parts.push(LABELS[i].to_owned());
            } else {
                let shares = p.percentages();
                parts.push([0, 1, 3, 2].into_iter()
                    .filter(|&i| shares[i] > 0)
                    .map(|i| format!("{} {}%", LABELS[i], shares[i]))
                    .collect::<Vec<_>>().join(" · "));
            }
        }
        for group in [1, 3, 0] {
            if group == 3 {
                if let Some(genre) = asked.iter().find(|seed|
                    seed.strip_prefix("genre:").is_some_and(|id| !id.trim().is_empty())) {
                    let name = stations.iter().find(|s| s.seed == *genre)
                        .map(|s| s.name.trim()).filter(|name| !name.is_empty()).unwrap_or_else(|| match genre.as_str() {
                            "genre:pop"=>"Поп", "genre:rock"=>"Рок", "genre:rap"=>"Рэп", "genre:hiphop"=>"Хип-хоп",
                            _=>genre.trim_start_matches("genre:"),
                        });
                    parts.push(name.to_owned());
                }
            }
            if let Some(&(name, seed)) = crate::settings::WAVE_GROUPS[group].1.iter()
                .find(|(_, seed)| !seed.is_empty() && asked.iter().any(|s| s == *seed)) {
                parts.push((if seed == "settingDiversity:popular" { "Хиты" } else { name }).to_owned());
            }
        }
        let summary = parts.join(" + ");
        Self { id, summary, asked: asked.to_vec(), point, phase: Phase::Searching }
    }

    pub fn is_pending(&self, wanted: u64) -> bool {
        self.id == wanted && self.phase == Phase::Searching
    }

    pub fn description(&self) -> String {
        let prefix = match self.phase {
            Phase::Searching => "Ищем треки",
            Phase::Ready => "",
            Phase::Approximate => "Близкая подборка",
            Phase::Local => "Близкая подборка из скачанного",
            Phase::Failed => "Не удалось запустить",
        };
        if self.summary.is_empty() {
            return if self.phase == Phase::Failed { prefix.to_owned() } else { String::new() };
        }
        if prefix.is_empty() { self.summary.clone() } else { format!("{prefix} · {}", self.summary) }
    }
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
    fn resetting_filters_removes_the_entire_caption_but_keeps_real_errors() {
        let base = [crate::api::MY_WAVE.to_owned()];
        let mut current = Request::new(1, &base, Mix::from_choice(3), &[]);
        assert_eq!(current.description(), "Ищем треки · Спокойно");
        current.phase = Phase::Local;
        assert_eq!(current.description(), "Близкая подборка из скачанного · Спокойно");
        let mut bare = Request::new(2, &base, None, &[]);
        assert!(bare.is_pending(2));
        assert!(bare.summary.is_empty());
        for phase in [Phase::Searching, Phase::Ready, Phase::Local, Phase::Approximate] {
            bare.phase = phase;
            assert!(bare.description().is_empty());
        }
        bare.phase = Phase::Failed;
        assert_eq!(bare.description(), "Не удалось запустить");
        current.phase = Phase::Failed;
        assert_eq!(current.description(), "Не удалось запустить · Спокойно");
    }

    #[test]
    fn genre_alone_survives_missing_station_metadata() {
        let station = crate::stations::Station {
            seed: "genre:pop".into(), name: " ".into(), group: 3, search: "поп".into(),
        };
        let mut r = Request::new(3, &["genre: ".into(), station.seed.clone()], None, &[station]);
        r.phase = Phase::Ready;
        assert_eq!(r.description(), "Поп");
        assert!(Request::new(4, &["genre:".into()], None, &[]).summary.is_empty());
    }

    #[test]
    fn applying_same_filters_again_invalidates_the_old_result() {
        let asked = [crate::api::MY_WAVE, "genre:pop", "settingDiversity:favorite",
            "settingMoodEnergy:calm", "settingLanguage:russian"].map(String::from);
        let station = crate::stations::Station {
            seed: "genre:pop".into(), name: "Поп".into(), group: 3, search: "поп".into(),
        };
        let mut current = Request::new(8, &asked, Mix::from_choice(3), &[station]);
        assert_eq!(current.summary, "Спокойно + Любимое + Поп + Русский");
        assert!(!current.is_pending(7));
        assert!(current.is_pending(8));
        assert!(!current.is_pending(9));
        current.phase = Phase::Approximate;
        assert!(!current.is_pending(8));
        assert_eq!(current.description(), "Близкая подборка · Спокойно + Любимое + Поп + Русский");
        let centre = Request::new(9, &asked, Some(Mix::CENTER), &[]);
        assert_eq!(centre.summary.matches("25%").count(), 4);
    }

    #[test]
    fn bilinear_target_cycle_covers_every_quadrant_and_both_axes() {
        for x in 0..=10 {
            for y in 0..=10 {
                let p = Mix { x:x*1000, y:y*1000 };
                let expected = [(10-x)*(10-y), x*(10-y), x*y, (10-x)*y].map(i64::from);
                assert_eq!(p.percentages(), expected);
                let mut hits = [0; 4];
                let mut cycle = Cycle::default();
                for _ in 0..100 { hits[cycle.advance(p)] += 1; }
                assert_eq!(hits, expected);
            }
        }
    }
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

#[cfg(test)]
mod regression_230 {
    use super::*;

    fn grid() -> Vec<Mix> {
        (0..=20)
            .flat_map(|x| {
                (0..=20).map(move |y| Mix {
                    x: x * (UNIT / 20),
                    y: y * (UNIT / 20),
                })
            })
            .collect()
    }

    #[test]
    fn grid_21x21_corners_center_and_invariants() {
        let cells = grid();
        assert_eq!(cells.len(), 441);
        assert_eq!(cells[0], Mix { x: 0, y: 0 });
        assert_eq!(cells[20], Mix { x: 0, y: UNIT });
        assert_eq!(cells[420], Mix { x: UNIT, y: 0 });
        assert_eq!(cells[440], Mix { x: UNIT, y: UNIT });
        assert_eq!(cells[220], Mix::CENTER);
        for (i, m) in cells.iter().enumerate() {
            assert_eq!(m.weights().iter().sum::<i64>(), TOTAL);
            assert_eq!(m.percentages().iter().sum::<i64>(), 100);
            assert_eq!(
                m.choice(),
                match i {
                    0 => 1,
                    20 => 4,
                    420 => 2,
                    440 => 3,
                    _ => 0,
                }
            );
        }
        assert_eq!(cells[220].percentages(), [25; 4]);
        assert_eq!(cells[0].percentages(), [100, 0, 0, 0]);
        assert_eq!(cells[20].percentages(), [0, 0, 0, 100]);
        assert_eq!(cells[420].percentages(), [0, 100, 0, 0]);
        assert_eq!(cells[440].percentages(), [0, 0, 100, 0]);
    }

    #[test]
    fn mix_and_cycle_round_trip_through_json_text() {
        let point = Mix { x: 2500, y: 7500 };
        let mut cycle = Cycle::default();
        for _ in 0..7 {
            cycle.advance(point);
        }
        let tuning = Tuning {
            point: Some(point),
            sessions: cycle,
        };
        let text = serde_json::to_string(&tuning.as_json()).unwrap();
        let back = Tuning::parse(&serde_json::from_str::<Value>(&text).unwrap(), 0);
        assert_eq!(back, tuning);
        assert_eq!(back.point, Some(point));
        assert_eq!(back.sessions, tuning.sessions);
        assert_eq!(
            serde_json::from_str::<Value>(&text).unwrap()["credits"]
                .as_array()
                .unwrap()
                .len(),
            4
        );
    }

    #[test]
    fn reset_clears_point_and_credits() {
        let fresh = Tuning::default();
        assert_eq!(fresh.as_json(), Value::Null);
        assert_eq!(Tuning::parse(&Value::Null, 0), fresh);
        let mut cycle = Cycle::default();
        cycle.advance(Mix { x: 6500, y: 3000 });
        let dirty = Tuning {
            point: Some(Mix { x: 1, y: 2 }),
            sessions: cycle,
        };
        assert_ne!(dirty.as_json(), Value::Null);
        let reset = Tuning {
            point: None,
            sessions: dirty.sessions,
        };
        assert_eq!(reset.as_json(), Value::Null);
        assert_eq!(Tuning::parse(&reset.as_json(), 0), fresh);
        assert_eq!(
            reset.seed_choice(&[crate::api::MY_WAVE.to_owned()], dirty.sessions),
            0
        );
    }

    #[test]
    fn shares_over_10000_choices_with_fractional_point() {
        let point = Mix { x: 2500, y: 7500 };
        let expected = [1875_i64, 625, 1875, 5625];
        let mut cycle = Cycle::default();
        let mut counts = [0_i64; 4];
        for _ in 0..10_000 {
            counts[cycle.advance(point)] += 1;
        }
        assert_eq!(counts.iter().sum::<i64>(), 10_000);
        for i in 0..4 {
            assert!(
                (counts[i] - expected[i]).abs() <= 2,
                "{counts:?} vs {expected:?}"
            );
        }
    }

    #[test]
    fn repeated_peek_does_not_shift_the_cycle() {
        let point = Mix { x: 7000, y: 3000 };
        let mut cycle = Cycle::default();
        for _ in 0..5 {
            cycle.advance(point);
        }
        let before = cycle;
        let first = cycle.peek(point);
        assert_eq!(cycle.peek(point), first);
        assert_eq!(cycle.peek(point), first);
        assert_eq!(cycle, before);
        assert_eq!(cycle.advance(point), first);
    }
}
