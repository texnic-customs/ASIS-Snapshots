//! Share a thumbnail between album, playlist and track tiles. Keep the table
//! local to a signed-in App. Local files and private pictures bypass it.
use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

type Picture = OnceLock<Option<Arc<[u8]>>>;
#[derive(Default)]
pub struct Covers(Mutex<HashMap<String, (Instant, Arc<Picture>)>>);

impl Covers {
    pub fn read(&self, uri: &str, size: &str, load: impl FnOnce() -> Option<Vec<u8>>) -> Option<Arc<[u8]>> {
        let key = uri.replace("%%", size);
        let cell = {
            let mut table = self.0.lock().unwrap();
            if let Some((at, entry)) = table.get(&key) {
                if at.elapsed() >= Duration::from_secs(60) && entry.get().is_some() {
                    table.remove(&key);
                }
            }
            if table.len() >= 96 && !table.contains_key(&key) {
                let oldest = table.iter().filter(|(_, (_, e))| e.get().is_some())
                    .min_by_key(|(_, (at, _))| *at).map(|(k, _)| k.clone());
                if let Some(old) = oldest { table.remove(&old); }
            }
            table.entry(key.clone()).or_insert_with(|| (Instant::now(), Arc::default())).1.clone()
        };
        // Never hold the table lock over network IO. Retain at most 96 x 192 KiB.
        let value = cell.get_or_init(|| load().map(Arc::from)).clone();
        if value.as_ref().is_none_or(|v| v.len() > 192 * 1024) {
            let mut table = self.0.lock().unwrap();
            if table.get(&key).is_some_and(|(_, cur)| Arc::ptr_eq(cur, &cell)) {
                table.remove(&key);
            }
        }
        value
    }

    pub fn forget(&self, uri: &str, size: &str) {
        self.0.lock().unwrap().remove(&uri.replace("%%", size));
    }
}

#[test]
fn shared_art_uses_one_fetch_and_failed_requests_can_retry() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    let cache = Covers::default();
    let calls = AtomicUsize::new(0);
    std::thread::scope(|scope| {
        for _ in 0..6 {
            scope.spawn(|| {
                assert_eq!(&*cache.read("album/%%", "100", || {
                    calls.fetch_add(1,Ordering::Relaxed);
                    Some(vec![1])
                }).unwrap(), &[1]);
            });
        }
    });
    assert_eq!(calls.load(Ordering::Relaxed),1);
    assert!(cache.read("album/%%","600",|| None).is_none());
    assert_eq!(&*cache.read("album/%%","600",||Some(vec![2])).unwrap(),&[2]);
    cache.forget("album/%%","100");
    assert_eq!(&*cache.read("album/%%","100",||Some(vec![3])).unwrap(),&[3]);
}
