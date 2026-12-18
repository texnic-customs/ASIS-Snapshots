//! The compositor may still consider an obscured window visible.
//! Limit only rendering, never the audio clock or end-of-track deadlines.
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;
static FOCUSED: AtomicBool = AtomicBool::new(true);
pub fn focus(active:bool){ FOCUSED.store(active,Ordering::Relaxed); }
pub fn focused()->bool{ FOCUSED.load(Ordering::Relaxed) }
pub fn delay(ms:u64)->Duration{ interval(ms,focused()) }
fn interval(ms:u64, focus:bool)->Duration{
    Duration::from_millis(if focus { ms } else { ms.max(250) })
}
#[test]
fn foreground_scrubbing_and_background_budget(){
    assert_eq!(interval(16,true).as_millis(),16);
    assert_eq!(interval(33,false).as_millis(),250);
    assert_eq!(interval(500,false).as_millis(),500);
}
