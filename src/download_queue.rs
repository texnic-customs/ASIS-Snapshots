//! Persistent intent contains only track IDs. The verified on-disk index is
//! the source of truth for completed items, even after an interrupted batch.
use crate::{api::Track, offline, personal_song};
use std::collections::{HashMap, HashSet, VecDeque};
use std::{fs, io, path::PathBuf};

#[derive(Default)]
pub struct Batch {
    pub generation: u64,
    pub waiting: VecDeque<String>,
    pub preparing: bool,
    pub retry: Vec<String>,
    pub already: usize,
    pub unavailable: usize,
    pub duplicates: usize,
    pub reason: Option<String>,
    pub summary: String,
}

impl Batch {
    pub fn reset(&mut self) {
        *self = Self { generation: self.generation.wrapping_add(1), ..Self::default() };
    }

    pub fn plan(&mut self, ids: Vec<String>, saved: &HashSet<String>) {
        self.reset();
        let mut unique = HashSet::new();
        for id in ids {
            if !unique.insert(id.clone()) {
                self.duplicates += 1;
            } else if saved.contains(&id) || personal_song::is_local(&id) {
                self.already += 1;
            } else {
                self.waiting.push_back(id);
            }
        }
    }

    pub fn status(&self, done: usize, total: usize, failed: usize) -> String {
        let mut s = format!("Готово {} из {}", self.already + done, self.already + total);
        if self.already > 0 { s += &format!(" · уже было {}", self.already); }
        if self.unavailable > 0 { s += &format!(" · недоступно {}", self.unavailable); }
        if failed > 0 { s += &format!(" · ошибок {failed}"); }
        if self.duplicates > 0 { s += &format!(" · повторов {}", self.duplicates); }
        s
    }
}

// Request only missing rows on the second attempt. Never discard an earlier
// successful result if the retry fails, and never substitute a different ID.
pub fn page(ids: &[String], mut fetch: impl FnMut(&[String]) -> Result<Vec<Track>, String>)
    -> Vec<Track> {
    let mut found = HashMap::new();
    let mut missing = ids.to_vec();
    for _ in 0..2 {
        if let Ok(rows) = fetch(&missing) {
            for row in rows { found.entry(row.id.clone()).or_insert(row); }
        }
        missing.retain(|id| !found.contains_key(id));
        if missing.is_empty() { break; }
    }
    ids.iter().filter_map(|id| found.remove(id)).collect()
}

fn path(uid: &str) -> PathBuf {
    // No account name, token or URL in the resume file.
    let key: String = uid.as_bytes().iter().map(|b| format!("{b:02x}")).collect();
    offline::dir().join(format!("queue-{key}.json"))
}

pub fn save(uid: &str, ids: &[&str]) -> io::Result<()> {
    let path = path(uid);
    if ids.is_empty() {
        return match fs::remove_file(path) {
            Err(e) if e.kind()==io::ErrorKind::NotFound => Ok(()),
            other => other,
        };
    }
    fs::create_dir_all(offline::dir())?;
    let tmp = path.with_extension("tmp");
    fs::write(&tmp, serde_json::to_vec(ids)?)?;
    fs::rename(tmp, path)
}

pub fn restore(uid: &str, saved: &HashSet<String>) -> Vec<String> {
    let mut ids = fs::read(path(uid)).ok()
        .and_then(|b| serde_json::from_slice::<Vec<String>>(&b).ok()).unwrap_or_default();
    ids.retain(|id| !saved.contains(id) && !id.is_empty() && id.len() <= 256);
    ids
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn liked_counts_include_existing_files_and_every_missing_track() {
        for (total, existing) in [(884,47), (3929,203)] {
            let ids: Vec<_> = (1..=total).map(|id|id.to_string()).collect();
            let saved = ids.iter().take(existing).cloned().collect();
            let mut batch = Batch::default();
            batch.plan(ids, &saved);
            assert_eq!(batch.waiting.len(), total-existing);
            assert_eq!(batch.already, existing);
            assert!(batch.status(37, total-existing, 0).contains(&format!("{} из {total}", existing+37)));
            let generation = batch.generation;
            batch.reset();
            assert_ne!(generation, batch.generation);
            assert!(batch.waiting.is_empty());
        }
    }
    #[test]
    fn partial_response_does_not_duplicate_or_reorder() {
        let ids = ["1","2","3"].map(String::from);
        let mut n = 0;
        let result = page(&ids, |req| {
            n+=1;
            if n==2 { assert_eq!(req, ["2"]); }
            let rows = if n==1 {vec![3,1,1,4]} else {vec![2]};
            Ok(rows.into_iter().map(|id|crate::api::parse_track(
                &serde_json::json!({"id":id.to_string(),"title":"test","available":true})).unwrap()).collect())
        });
        assert_eq!(result.into_iter().map(|r|r.id).collect::<Vec<_>>(),ids);
    }
    #[test]
    fn large_collection_survives_missing_row_38_and_later_page_failure() {
        let ids:Vec<_>=(1..=3929).map(|id|id.to_string()).collect();
        let mut batch=Batch::default();
        batch.plan(ids.clone(),&ids[3726..].iter().cloned().collect());
        let mut got=Vec::new();
        let mut failed=0;
        while !batch.waiting.is_empty() {
            let ids:Vec<_>=batch.waiting.drain(..batch.waiting.len().min(crate::LIKES_PAGE)).collect();
            let rows=page(&ids, |req| {
                if req[0]=="301" {return Err("offline".into());}
                Ok(req.iter().filter(|s|s.as_str()!="38").map(|id|crate::api::parse_track(
                    &serde_json::json!({"id":id,"title":"Test","available":true})).unwrap()).collect())
            });
            failed+=ids.len()-rows.len();
            got.extend(rows.into_iter().map(|t|t.id));
        }
        assert_eq!(got[37],"39");
        assert_eq!(got.last().unwrap(),"3726");
        assert_eq!(failed,101);
        assert_eq!(batch.already+got.len()+failed,3929);
    }

    #[test]
    fn failed_page_has_a_limit_and_next_page_is_preserved() {
        let mut batch=Batch::default();
        let mut ids: Vec<_>=(1..=231).map(|i|i.to_string()).collect();
        ids.push("2".into());
        batch.plan(ids,&HashSet::new());
        assert_eq!(batch.duplicates,1);
        let page1: Vec<_> = batch.waiting.drain(..100).collect();
        let mut attempts=0;
        assert!(page(&page1, |_| {attempts+=1;Err("offline".into())}).is_empty());
        assert_eq!(attempts,2);
        assert_eq!(batch.waiting.front().unwrap(),"101");
    }
}
