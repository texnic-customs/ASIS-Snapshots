//! Keyboard focus is not visibility. Keep network activity and decorative
//! effects on their old budget, but a visible player still needs regular ticks.
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

static FOCUSED: AtomicBool = AtomicBool::new(true);
static COVERED: AtomicBool = AtomicBool::new(false);

pub fn focus(active: bool) {
    FOCUSED.store(active, Ordering::Relaxed);
}
pub fn focused() -> bool {
    FOCUSED.load(Ordering::Relaxed)
}
pub fn delay(ms: u64) -> Duration {
    interval(ms, focused())
}
fn interval(ms: u64, focus: bool) -> Duration {
    Duration::from_millis(if focus { ms } else { ms.max(250) })
}

// Sample only at focus/show changes or a playback tick. Never query other
// windows from the frame loop. Unknown geometry must not freeze the player.
pub fn refresh_visibility(_hwnd: Option<isize>) {
    #[cfg(windows)]
    COVERED.store(
        !focused() && crate::caption::visible() && _hwnd.is_some_and(crate::caption::covered),
        Ordering::Relaxed,
    );
}

pub fn playback_visible() -> bool {
    crate::caption::visible() && !COVERED.load(Ordering::Relaxed)
}

pub fn playback_tick(visible: bool) -> Duration {
    if visible {
        crate::TICK
    } else {
        crate::TICK_HIDDEN
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn unfocused_player_keeps_regular_samples_but_decorations_slow_down() {
        assert_eq!(playback_tick(true).as_millis(), 500);
        assert_eq!(playback_tick(false).as_millis(), 1000);
        assert_eq!(interval(16, true).as_millis(), 16);
        assert_eq!(interval(33, false).as_millis(), 250);
        assert_eq!(interval(500, false).as_millis(), 500);
    }
}
