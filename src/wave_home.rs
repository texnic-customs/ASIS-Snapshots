use super::*;
use iced::widget::column;

pub(super) const FOOTER: f32 = 88.0;
const PREVIEW: usize = 12;
const GUTTER: f32 = 8.0;

pub(super) fn sidebar_width(width: f32) -> f32 {
    (width * 0.195).clamp(224.0, 250.0)
}

// Queue order (including shuffle) lives in App. Never sort or deduplicate this slice.
pub(super) fn upcoming(current: Option<usize>, len: usize) -> Range<usize> {
    let Some(at) = current.filter(|&i| i < len) else {
        return 0..0;
    };
    let start = at + 1;
    start..len.min(start.saturating_add(PREVIEW))
}

#[derive(Clone, Copy)]
pub(super) struct WaveLayout {
    pub stage: f32,
    pub columns: usize,
    picks: bool,
}

impl WaveLayout {
    pub fn new(area: Size, picks: bool) -> Self {
        let stage = (area.width - GUTTER).max(1.);
        let columns = ((stage + WAVE_CARD_GAP) / (220. + WAVE_CARD_GAP)).floor().clamp(1., 4.) as usize;
        Self { stage, columns, picks }
    }

    pub fn card_width(self) -> f32 {
        (self.stage - WAVE_CARD_GAP * (self.columns - 1) as f32) / self.columns as f32
    }

    pub fn card_height(self) -> f32 {
        (self.card_width() * 0.36).clamp(80., 108.)
    }

    pub fn art(
        self,
        height: f32,
        compact: bool,
        short: bool,
        tuned: bool,
        smart: bool,
        note: bool,
        output: bool,
    ) -> f32 {
        let chrome = if short {
            146.
        } else if compact {
            164.
        } else {
            206.
        };
        let info = if tuned { 28. } else { 0. }
            + if smart { 32. } else { 0. }
            + if output { 22. } else { 0. }
            + if note { WORD_SLOT + 14. } else { 0. };
        // Leave the start of the first row visible on tall windows.
        let preview = if self.picks {
            ((height - 460.) * 0.4).clamp(0., 130.)
        } else {
            0.
        };
        (height - chrome - info - preview)
            .min(self.stage * 0.85)
            .clamp(116., 620.)
    }

    pub fn viewport(self, view: scrollable::Viewport, count: usize) -> WaveViewport {
        let row_height = self.card_height() + WAVE_CARD_GAP;
        let grid = count.div_ceil(self.columns) as f32 * row_height - WAVE_CARD_GAP;
        let content = view.content_bounds().height;
        WaveViewport {
            offset: view.absolute_offset().y,
            max: (content - view.bounds().height).max(0.),
            first: content - FOOTER - grid,
            count,
            columns: self.columns,
            row_height,
        }
    }
}

#[derive(Debug, Clone, Copy)]
pub(super) struct WaveViewport {
    pub offset: f32,
    max: f32,
    first: f32,
    count: usize,
    columns: usize,
    row_height: f32,
}

impl WaveViewport {
    // When the grid reflows, keep the first visible card in the same part of
    // the viewport. Never override an ordinary scroll or a return to the top.
    fn reflow(self, prev: Self) -> Option<f32> {
        if self.count == 0
            || self.count != prev.count
            || self.offset == 0.
            || prev.offset == 0.
            || (self.columns == prev.columns
                && self.row_height == prev.row_height
                && (self.first - prev.first).abs() < 1.)
        {
            return None;
        }
        let rel = prev.offset - prev.first;
        if rel < -48. {
            return None;
        }
        let row = (rel.max(0.) / prev.row_height).floor() as usize;
        let index = row * prev.columns;
        let inside = rel - row as f32 * prev.row_height;
        let y = self.first + (index / self.columns) as f32 * self.row_height + inside;
        let y = y.clamp(0., self.max);
        ((y - self.offset).abs() >= 1.).then_some(y)
    }
}

impl App {
    pub(super) fn wave_view_changed(&mut self, view: WaveViewport) -> Task<Message> {
        if self.section != Section::Wave {
            return Task::none();
        }
        let previous = self.wave_viewport.replace(view);
        if let Some(y) = previous.and_then(|prev| view.reflow(prev)) {
            return operation::scroll_to(Id::new(WAVE_SCROLL), scrollable::AbsoluteOffset { x: 0., y });
        }
        Task::none()
    }

    pub(super) fn output_button(&self) -> Option<Element<'_, Message>> {
        let name = profile_text(&smart_wave::output_name()?);
        let caption = if name.chars().count() > 28 {
            format!("{}…", name.chars().take(27).collect::<String>())
        } else {
            name
        };
        Some(
            button(
                row![
                    ui::icon(ui::BLUETOOTH, 13.5, ui::c().accent.scale_alpha(0.7)),
                    text(caption).size(12).color(ui::c().text.scale_alpha(0.7)).wrapping(Wrapping::None)
                ]
                .spacing(4)
                .align_y(Alignment::Center),
            )
            .style(ui::ghost)
            .padding([3, 10])
            .on_press(Message::DialogOpen(Dialog::OutputProfiles))
            .into(),
        )
    }

    pub(super) fn wave_queue_label(&self) -> &'static str {
        if self.wave_queue {
            "Далее в волне"
        } else {
            "Далее в очереди"
        }
    }

    pub(super) fn wave_up_next(&self, width: f32, range: Range<usize>) -> Element<'_, Message> {
        let remaining = self
            .current
            .map_or(0, |i| self.queue.len().saturating_sub(i.saturating_add(1)));
        let header = row![
            text(self.wave_queue_label())
                .size(if width < 325. { 18 } else { 21 })
                .font(ui::font_headline())
                .color(ui::c().strong)
                .width(Length::Fill),
            hint(
                button(ui::icon(ui::CLOSE, 20., ui::c().text))
                    .padding(8)
                    .style(ui::ghost)
                    .on_press(Message::WaveDrawer(false)),
                "Закрыть очередь · Esc"
            ),
        ]
        .spacing(8)
        .align_y(Alignment::Center);
        let mut rows = column![].width(Length::Fill);
        if range.is_empty() {
            rows = rows
                .push(container(text("Здесь появятся следующие треки").size(14).color(ui::c().muted)).padding(12));
        }
        let first = range.start;
        for index in range {
            let track = &self.queue[index];
            let playable = Self::is_track_playable(track);
            let color = if playable { ui::c().strong } else { ui::c().muted };
            let names = column![
                fit(&track.title).font(ui::font_medium()).color(color).size(15),
                fit(&track.artists).color(ui::c().muted).size(13),
            ]
            .width(Length::Fill)
            .spacing(2)
            .clip(true);
            let art = reveal(self.sleeve_art(track, 40., 6.)).clip();
            let mut line = row![art, names].align_y(Alignment::Center).spacing(8);
            if width >= 342. && !track.duration.is_zero() {
                line = line.push(text(clock(track.duration)).size(12).color(ui::c().muted));
            }
            let item = queue_buttons(index, playable, line);
            let item = self.drag_target(item, DragList::Queue, index);
            let tile = container(item).width(Length::Fill).style(move |_| {
                let style = container::Style::default().border(iced::border::rounded(10));
                if index == first {
                    style.background(ui::c().accent.scale_alpha(0.085))
                } else {
                    style
                }
            });
            rows = rows.push(tile);
        }
        let list = ui::scroll_y_thin(rows)
            .height(Length::Fill)
            .width(Length::Fill)
            .id(Id::new(WAVE_QUEUE));
        let more = button(
            container(
                text(format!("Вся очередь · {remaining}"))
                    .size(14)
                    .font(ui::font_medium())
                    .color(ui::c().accent),
            )
            .center_x(Length::Fill),
        )
        .padding([9, 8])
        .width(Length::Fill)
        .style(ui::secondary)
        .on_press(Message::QueueToggle);
        container(column![header, list, more].spacing(10))
            .width(width)
            .height(Length::Fill)
            .padding(10)
            .style(|_| {
                container::Style::default()
                    .background(iced::Color {
                        a: 1.0,
                        ..ui::c().popover
                    })
                    .border(
                        iced::border::rounded(18)
                            .color(ui::c().control.scale_alpha(0.6))
                            .width(1),
                    )
            })
            .into()
    }
}

fn queue_buttons<'a>(index: usize, playable: bool, line: iced::widget::Row<'a, Message>) -> Element<'a, Message> {
    let press = if playable {
        Message::QueuePlay(index)
    } else {
        Message::Unavailable
    };
    let play = button(line)
        .width(Length::Fill)
        .height(ROW)
        .padding([9, 6])
        .style(ui::row)
        .on_press(press);
    let remove = hint(
        button(ui::icon(ui::CLOSE, 15., ui::c().muted))
            .padding(5)
            .style(ui::ghost)
            .on_press(Message::QueueRemove(index)),
        "Убрать из очереди",
    );
    let row = row![play, remove, App::grip(DragList::Queue, index)].align_y(Alignment::Center);
    mouse_area(row).on_right_press(Message::QueueMenu(index)).into()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn click_remove_drag_and_context_menu_are_distinct() {
        use iced::advanced::{clipboard, layout, renderer::Headless, widget::Tree, Layout, Shell};
        use iced::futures::FutureExt;
        use iced::{Pixels, Point, Rectangle};
        let renderer = <iced::Renderer as Headless>::new(iced::Font::default(), Pixels(16.), Some("tiny-skia"))
            .now_or_never()
            .flatten()
            .unwrap();
        let click = |width: f32, x, key, playable| {
            let line = row![Space::new().width(40).height(40), Space::new().width(Length::Fill)];
            let mut view = queue_buttons(17, playable, line);
            let mut tree = Tree::new(&view);
            let size = Size::new(width, ROW);
            let node = view
                .as_widget_mut()
                .layout(&mut tree, &renderer, &layout::Limits::new(Size::ZERO, size));
            let cursor = mouse::Cursor::Available(Point::new(x, ROW / 2.));
            let mut messages = vec![];
            for event in [mouse::Event::ButtonPressed(key), mouse::Event::ButtonReleased(key)] {
                view.as_widget_mut().update(
                    &mut tree,
                    &Event::Mouse(event),
                    Layout::new(&node),
                    cursor,
                    &renderer,
                    &mut clipboard::Null,
                    &mut Shell::new(&mut messages),
                    &Rectangle::with_size(size),
                );
            }
            messages
        };
        use mouse::Button::{Left, Right};
        for w in [254., 368.] {
            assert!(matches!(click(w, 25., Left, true).as_slice(), [Message::QueuePlay(17)]));
            assert!(matches!(click(w, 90., Left, false).as_slice(), [Message::Unavailable]));
            assert!(matches!(
                click(w, 90., Right, true).as_slice(),
                [Message::QueueMenu(17)]
            ));
            assert!(matches!(
                click(w, w - 42., Left, true).as_slice(),
                [Message::QueueRemove(17)]
            ));
            assert!(matches!(
                click(w, w - 15., Left, true).as_slice(),
                [Message::DragStart(DragList::Queue, 17)]
            ));
        }
    }

    #[test]
    fn upcoming_uses_queue_indices_and_caps_large_lists() {
        assert_eq!(upcoming(None, 0), 0..0);
        assert_eq!(upcoming(None, 9), 0..0);
        assert_eq!(upcoming(Some(9), 9), 0..0);
        assert_eq!(upcoming(Some(0), 1), 1..1);
        assert_eq!(upcoming(Some(2), 5), 3..5);
        assert_eq!(upcoming(Some(22), 4000), 23..35);
    }

    #[test]
    fn wave_columns_fit_scaled_windows_and_preserve_cover() {
        for scale in [1., 1.25, 1.5, 2.] {
            for pixels in [900.0_f32, 1024., 1280., 1366., 1440., 1920., 2560.] {
                let w = (pixels / scale).max(900.0_f32);
                let width = w - sidebar_width(w) - 60.;
                for picks in [false, true] {
                    let layout = WaveLayout::new(Size::new(width, 460.), picks);
                    let total =
                        layout.card_width() * layout.columns as f32 + WAVE_CARD_GAP * (layout.columns - 1) as f32;
                    assert!((total - layout.stage).abs() < 0.01);
                    assert!(layout.stage >= 440. && layout.card_width() >= 220.);
                    assert!((layout.stage + GUTTER - width).abs() < 0.01);
                    assert!((1..=4).contains(&layout.columns));
                    for h in [295., 350., 440., 540., 720., 980., 1420.] {
                        let art = |note| layout.art(h, h < 540., h < 410., false, false, note, false);
                        assert!(art(true) >= 116. && art(false) >= art(true));
                        assert!(art(false) <= layout.stage * 0.85 && art(false) <= 620.);
                        if (440. ..=720.).contains(&h) {
                            assert!(art(false) > art(true));
                        }
                    }
                }
            }
        }
        let wide = WaveLayout::new(Size::new(1738., 950.), true);
        assert_eq!(wide.columns, 4);
        assert_eq!(wide.art(950., false, false, false, false, false, false), 614.);
    }

    #[test]
    fn reflow_anchors_card_without_interfering_with_user_scroll() {
        let prev = WaveViewport {
            offset: 812.,
            max: 1200.,
            first: 600.,
            count: 40,
            columns: 4,
            row_height: 100.,
        };
        let narrow = WaveViewport {
            columns: 2,
            first: 540.,
            row_height: 90.,
            ..prev
        };
        assert_eq!(narrow.reflow(prev), Some(912.));
        assert_eq!(WaveViewport { offset: 0., ..narrow }.reflow(prev), None);
        assert_eq!(WaveViewport { count: 0, ..narrow }.reflow(prev), None);
        assert_eq!(WaveViewport { offset: 672., ..prev }.reflow(prev), None);
        assert_eq!(narrow.reflow(WaveViewport { offset: 210., ..prev }), None);
        assert_eq!(WaveViewport { max: 735., ..narrow }.reflow(prev), Some(735.));
    }
}
