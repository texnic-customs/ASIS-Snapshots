//! Manual requests form a FIFO prefix of the upcoming tracks. While shuffled,
//! remember positions instead of track IDs so two copies can be moved independently.
#[derive(Default)]
pub struct Order {
    pending: usize,
    original: Option<Vec<usize>>,
}

impl Order {
    pub fn restore(pending: usize, len: usize, current: usize, ranks: &serde_json::Value) -> Self {
        let original = ranks.as_array().filter(|r| r.len() == len).and_then(|ranks| {
            let mut seen = vec![false; len];
            ranks.iter().map(|rank| {
                let i = usize::try_from(rank.as_u64()?).ok()?;
                let used = seen.get_mut(i)?;
                if *used { return None; }
                *used = true;
                Some(i)
            }).collect()
        });
        Self { pending: pending.min(len.saturating_sub(current + 1)), original }
    }

    pub fn ranks(&self) -> Option<&[usize]> {
        self.original.as_deref()
    }

    pub fn pending(&self) -> usize {
        self.pending
    }

    pub fn select(&mut self, old: Option<usize>, new: usize) {
        // Going back or wrapping a repeated album starts a new run.
        self.pending = match old {
            Some(old) if new >= old => self.pending.saturating_sub(new - old),
            _ => 0,
        };
    }

    pub fn insert<T>(&mut self, queue: &mut Vec<T>, current: Option<usize>, track: T, next: bool) -> usize {
        let first = current.map_or(0, |i| i + 1).min(queue.len());
        self.pending = self.pending.min(queue.len() - first);
        let at = if next { first + self.pending } else { queue.len() };
        if let Some(ranks) = &mut self.original {
            let position = if next && at > 0 { ranks[at - 1] + 1 } else { ranks.len() };
            for rank in ranks.iter_mut().filter(|v| **v >= position) {
                *rank += 1;
            }
            ranks.insert(at, position);
        }
        queue.insert(at, track);
        if next && current.is_some() {
            self.pending += 1;
        }
        at - first + 1
    }

    pub fn remove(&mut self, current: Option<usize>, index: usize) {
        if current.is_some_and(|i| index > i && index - i <= self.pending) {
            self.pending -= 1;
        }
        if let Some(ranks) = &mut self.original {
            let removed = ranks.remove(index);
            for rank in ranks.iter_mut().filter(|v| **v > removed) {
                *rank -= 1;
            }
        }
    }

    pub fn moved(&mut self, first: usize, from: usize, to: usize) {
        let end = first + self.pending;
        if from < end && to >= end {
            self.pending -= 1;
        } else if from >= end && to < end {
            self.pending += 1;
        }
        if let Some(ranks) = &mut self.original {
            let rank = ranks.remove(from);
            ranks.insert(to, rank);
        }
    }

    // Radio only randomises future recommendations. Keep history and "play
    // next" requests fixed, and extend ranks when a new page arrives.
    pub fn wave_order<T>(&mut self, queue: &mut Vec<T>, current: usize, enable: bool, seed: u64) {
        let start = current.saturating_add(1).saturating_add(self.pending).min(queue.len());
        let mut ranks = self.original.take().unwrap_or_default();
        if ranks.len() > queue.len() { return; }
        ranks.extend(ranks.len()..queue.len());
        let mut tail: Vec<_> = ranks.drain(start..).zip(queue.drain(start..)).collect();
        if enable {
            if tail.len() > 1 {
                // Pick a different first item even when there are only two choices.
                let first = 1 + (seed % (tail.len() - 1) as u64) as usize;
                crate::shuffled(&mut tail, first, seed);
            }
            ranks.extend(tail.iter().map(|(i,_)|*i));
            self.original = Some(ranks);
        } else {
            tail.sort_by_key(|(i,_)|*i);
        }
        queue.extend(tail.into_iter().map(|(_,track)|track));
    }

    pub fn shuffle<T>(&mut self, queue: &mut Vec<T>, current: usize, seed: u64) {
        if current >= queue.len() || self.original.is_some() { return; }
        let mut entries: Vec<_> = queue.drain(..).enumerate().collect();
        let requested: Vec<_> = entries.drain(current + 1..current + 1 + self.pending).collect();
        crate::shuffled(&mut entries, current, seed);
        entries.splice(1..1, requested);
        let (ranks, tracks) = entries.into_iter().unzip();
        self.original = Some(ranks);
        *queue = tracks;
    }

    pub fn unshuffle<T>(&mut self, queue: &mut Vec<T>, current: usize) -> usize {
        let Some(ranks) = self.original.take() else { return current };
        if current >= queue.len() || ranks.len() != queue.len() { return current; }
        let active = ranks[current];
        let mut entries: Vec<_> = ranks.into_iter().zip(queue.drain(..)).collect();
        let requested: Vec<_> = entries.drain(current + 1..current + 1 + self.pending).collect();
        entries.sort_unstable_by_key(|(rank, _)| *rank);
        let new_index = entries.partition_point(|(rank, _)| *rank < active);
        entries.splice(new_index + 1..new_index + 1, requested);
        queue.extend(entries.into_iter().map(|(_, track)| track));
        new_index
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wave_preserves_history_requests_and_new_recommendations() {
        let mut order=Order::default();
        let mut queue=vec!["past","now","a","b"];
        order.insert(&mut queue,Some(1),"requested",true);
        order.wave_order(&mut queue,1,true,2);
        assert_eq!(queue,["past","now","requested","b","a"]);
        queue.extend(["c","d"]);
        order.wave_order(&mut queue,1,true,17);
        assert_eq!(&queue[..3],["past","now","requested"]);
        assert_eq!(order.ranks().unwrap().len(),queue.len());
        order.wave_order(&mut queue,1,false,0);
        assert_eq!(queue,["past","now","requested","a","b","c","d"]);
        assert!(order.ranks().is_none());
    }

    #[test]
    fn requests_keep_order_through_advances_repeat_wave_extensions_and_manual_tail() {
        let mut q = vec!["now", "album"];
        let mut order = Order::default();
        assert_eq!(order.insert(&mut q, Some(0), "a", true), 1);
        assert_eq!(order.insert(&mut q, Some(0), "tail", false), 3);
        assert_eq!(order.insert(&mut q, Some(0), "b", true), 2);
        order.select(Some(0), 0);
        order.select(Some(0), 1);
        q.extend(["wave"]);
        assert_eq!(order.insert(&mut q, Some(1), "c", true), 2);
        assert_eq!(q, ["now", "a", "b", "c", "album", "tail", "wave"]);
        order.select(Some(1), 4);
        assert_eq!(order.pending(), 0);
    }

    #[test]
    fn duplicate_tracks_and_requests_survive_shuffle_removal_and_restart() {
        let mut q = vec!["a", "b", "a", "c"];
        let mut order = Order::default();
        order.insert(&mut q, Some(2), "first", true);
        order.insert(&mut q, Some(2), "second", true);
        order.shuffle(&mut q, 2, 17);
        assert_eq!(&q[..3], &["a", "first", "second"]);
        order.insert(&mut q, Some(0), "third", true);
        order.remove(Some(0), 2);
        q.remove(2);
        let mut restored = Order::restore(order.pending(), q.len(), 0, &serde_json::json!(order.ranks()));
        let now = restored.unshuffle(&mut q, 0);
        assert_eq!(now, 2);
        restored.insert(&mut q, Some(now), "fourth", true);
        assert_eq!(q, ["a", "b", "a", "first", "third", "fourth", "c"]);
    }

    #[test]
    fn pending_count_handles_dragging_removals_and_an_empty_player() {
        let mut order = Order::default();
        let mut q = Vec::new();
        order.insert(&mut q, None, "start", true);
        assert_eq!(order.pending(), 0);
        order.insert(&mut q, Some(0), "a", true);
        order.insert(&mut q, Some(0), "b", true);
        order.insert(&mut q, Some(0), "last", false);
        order.moved(1, 1, 3);
        assert_eq!(order.pending(), 1);
        order.moved(1, 3, 1);
        assert_eq!(order.pending(), 2);
        order.remove(Some(0), 3);
        assert_eq!(order.pending(), 2);
        order.select(Some(0), 1);
        assert_eq!(order.pending(), 1);
        order.select(Some(1), 0);
        assert_eq!(order.pending(), 0);
    }

    #[test]
    fn damaged_saved_data_does_not_invent_items_or_reorder_the_queue() {
        let order = Order::restore(usize::MAX, 2, 1, &serde_json::json!([0,0]));
        assert_eq!(order.pending(), 0);
        assert_eq!(order.ranks(), None);
    }
}
