//! Геометрия разворота и прокрутки текста. Переносы зависят от шрифта и ширины окна.
use iced::advanced::layout::{self, Layout};
use iced::advanced::renderer;
use iced::advanced::widget::{tree, Operation, Tree, Widget};
use iced::advanced::{Clipboard, Shell};
use iced::{mouse, window, Element, Event, Length, Rectangle, Renderer, Size, Theme};
use crate::Message;

pub(super) fn page_art(width: f32, height: f32) -> Option<f32> {
    (width >= 680.0 && height >= 345.0)
        .then(|| (width * 0.36).min(height - 104.0).min(460.0))
}

pub(super) fn full_art(line: f32, height: f32) -> Option<f32> {
    let edge = (height - 358.0).min(line * 0.78).min(360.0);
    (edge >= 86.0).then_some(edge)
}

fn center(top: f32, height: f32, content: f32, view: f32) -> f32 {
    ((top + (height - view) * 0.5) / (content - view).max(1.0)).clamp(0.0, 1.0)
}

pub(super) fn position(offsets: &[f32], count: usize, shown: f32) -> f32 {
    if offsets.len() != count || count == 0 {
        return ((shown + 0.5) / count.max(1) as f32).clamp(0.0, 1.0);
    }
    if shown < 0.0 {
        return offsets[0] * (shown + 1.0).max(0.0);
    }
    let lower = (shown as usize).min(count - 1);
    let upper = (lower + 1).min(count - 1);
    offsets[lower] + (offsets[upper] - offsets[lower]) * shown.fract()
}

/// Сохраняем координаты строк после переноса. Сверху в колонке один отступ,
/// за строками могут идти авторы и источник, которые в фокус не попадают.
pub(super) fn measure<'a>(content: Element<'a, Message>, id: &'a str, count: usize, view: f32) -> Element<'a, Message> {
    Element::new(Measured { content, id, count, view })
}

struct Measured<'a> {
    content: Element<'a, Message>,
    id: &'a str,
    count: usize,
    view: f32,
}

#[derive(Default)]
struct Last {
    id: String,
    offsets: Vec<f32>,
}

impl Widget<Message, Theme, Renderer> for Measured<'_> {
    fn tag(&self) -> tree::Tag {
        tree::Tag::of::<Last>()
    }

    fn state(&self) -> tree::State {
        tree::State::new(Last::default())
    }

    fn children(&self) -> Vec<Tree> {
        vec![Tree::new(&self.content)]
    }

    fn diff(&self, tree: &mut Tree) {
        tree.diff_children(std::slice::from_ref(&self.content));
    }

    fn size(&self) -> Size<Length> {
        self.content.as_widget().size()
    }

    fn layout(&mut self, tree: &mut Tree, renderer: &Renderer, limits: &layout::Limits) -> layout::Node {
        self.content.as_widget_mut().layout(&mut tree.children[0], renderer, limits)
    }

    fn operate(&mut self, tree: &mut Tree, layout: Layout<'_>, renderer: &Renderer, operation: &mut dyn Operation) {
        self.content.as_widget_mut().operate(&mut tree.children[0], layout, renderer, operation);
    }

    fn update(&mut self, tree: &mut Tree, event: &Event, layout: Layout<'_>, cursor: mouse::Cursor, renderer: &Renderer, clipboard: &mut dyn Clipboard, shell: &mut Shell<'_, Message>, viewport: &Rectangle) {
        if matches!(event, Event::Window(window::Event::RedrawRequested(_))) && self.view > 0.0 {
            let last = tree.state.downcast_mut::<Last>();
            let bounds = layout.bounds();
            let positions = || layout.children().skip(1).take(self.count).map(|child| {
                let b = child.bounds();
                center(b.y - bounds.y, b.height, bounds.height, self.view)
            });
            if last.id != self.id || last.offsets.len() != self.count ||
                positions().zip(&last.offsets).any(|(a, b)| (a - b).abs() > 0.0001)
            {
                last.id = self.id.to_owned();
                last.offsets = positions().collect();
                if last.offsets.len() == self.count {
                    shell.publish(Message::LyricGeometry(last.id.clone(), last.offsets.clone()));
                }
            }
        }
        self.content.as_widget_mut().update(&mut tree.children[0], event, layout, cursor, renderer, clipboard, shell, viewport);
    }

    fn mouse_interaction(&self, tree: &Tree, layout: Layout<'_>, cursor: mouse::Cursor, viewport: &Rectangle, renderer: &Renderer) -> mouse::Interaction {
        self.content.as_widget().mouse_interaction(&tree.children[0], layout, cursor, viewport, renderer)
    }

    fn draw(&self, tree: &Tree, renderer: &mut Renderer, theme: &Theme, style: &renderer::Style, layout: Layout<'_>, cursor: mouse::Cursor, viewport: &Rectangle) {
        self.content.as_widget().draw(&tree.children[0], renderer, theme, style, layout, cursor, viewport);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn small_windows_leave_room_for_controls_and_text() {
        assert_eq!(page_art(610.0, 680.0), None);
        assert_eq!(page_art(900.0, 320.0), None);
        assert!(page_art(810.0, 440.0).unwrap() < 336.0);
        assert_eq!(full_art(400.0, 370.0), None);
        assert_eq!(full_art(540.0, 860.0), Some(360.0));
    }

    #[test]
    fn wrapped_lines_remain_centered_even_with_credits() {
        let single = center(200.0, 40.0, 800.0, 400.0);
        let wrapped = center(260.0, 120.0, 800.0, 400.0);
        assert!((single - 0.05).abs() < 0.0001);
        assert!((wrapped - 0.30).abs() < 0.0001);
        let positions = [single, wrapped];
        assert!((position(&positions, 2, 0.5) - 0.175).abs() < 0.0001);
        assert_eq!(position(&positions, 2, 9.0), wrapped);
        assert_eq!(position(&positions, 2, -1.0), 0.0);
        assert_eq!(position(&positions, 5, 2.0), 0.5);
    }
}
