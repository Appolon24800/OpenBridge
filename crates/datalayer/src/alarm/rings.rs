//! The alarms that ring now, in the order they started. The stock plugin sends the whole alarm with its
//! alert, and `/w_alarm/dismiss` names none: the watch shows one alert, the one of the first ring.

use crate::notifications::Item;

/// One alarm that rings.
#[derive(Clone, Debug, PartialEq)]
pub struct Ring {
    /// Counts from 1 while the process runs. Clock You posts every alarm with the same notification id,
    /// so the key of a later alarm is that of an earlier one: a request that came for a ring reaches
    /// that ring only, never a later one with the same key.
    pub number: u64,
    pub key: String,
    /// The path of its card on the watch.
    pub path: String,
    /// The id of its notification.
    pub id: i32,
    /// The action that snoozes, when the alarm has one, and the one that dismisses.
    pub snooze: Option<usize>,
    pub dismiss: usize,
    pub label: String,
    /// Hour and minute, when the title of the alarm told them.
    pub time: Option<(u32, u32)>,
    /// When its notification was first posted. A repost does not change it.
    pub first_post: i64,
    /// Its card for the watch, sent or not.
    pub card: Option<Item>,
}

impl Ring {
    /// "Work at 7:05", "Alarm at 7:05" or "Work".
    pub fn title(&self) -> String {
        match self.time {
            Some((hour, minute)) if self.label.is_empty() => format!("{hour}:{minute:02}"),
            Some((hour, minute)) => format!("{} at {hour}:{minute:02}", self.label),
            None => self.label.clone(),
        }
    }
}

/// The rings, the first one first.
#[derive(Debug, Default, PartialEq)]
pub struct Rings {
    rings: Vec<Ring>,
    next: u64,
}

impl Rings {
    pub fn first(&self) -> Option<&Ring> {
        self.rings.first()
    }

    pub fn get(&self, key: &str) -> Option<&Ring> {
        self.rings.iter().find(|r| r.key == key)
    }

    /// Whether the ring with this number is the first one now.
    pub fn is_first(&self, number: u64) -> bool {
        self.first().is_some_and(|r| r.number == number)
    }

    /// A notification of an alarm was posted. `ring` has the number 0 and the time of this post. A post
    /// with the label and the time of the ring that holds its key is that ring again: it keeps its number
    /// and the time of its first post. Any other post is a new ring, and goes last. Returns whether it is
    /// a new ring.
    pub fn posted(&mut self, mut ring: Ring) -> (&mut Ring, bool) {
        let same = self
            .rings
            .iter()
            .position(|r| r.key == ring.key && r.label == ring.label && r.time == ring.time);
        if let Some(index) = same {
            let old = &mut self.rings[index];
            // Its card stays the one of the first post: a repost does not go to the watch again.
            old.id = ring.id;
            old.snooze = ring.snooze;
            old.dismiss = ring.dismiss;
            return (old, false);
        }
        // The same key with another label or time: the earlier alarm ended, and its notification was
        // reused. The new ring goes last, as it started last.
        self.rings.retain(|r| r.key != ring.key);
        self.next += 1;
        ring.number = self.next;
        self.rings.push(ring);
        (self.rings.last_mut().expect("just pushed"), true)
    }

    /// The alarm with this key ended.
    pub fn ended(&mut self, key: &str) -> Option<Ring> {
        let index = self.rings.iter().position(|r| r.key == key)?;
        Some(self.rings.remove(index))
    }

    pub fn take_all(&mut self) -> Vec<Ring> {
        std::mem::take(&mut self.rings)
    }

    pub fn iter(&self) -> impl Iterator<Item = &Ring> {
        self.rings.iter()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ring(key: &str, label: &str, post: i64) -> Ring {
        Ring {
            number: 0,
            key: key.into(),
            path: format!("/bridger/stream_item:{key}"),
            id: 5,
            snooze: Some(0),
            dismiss: 1,
            label: label.into(),
            time: Some((7, 5)),
            first_post: post,
            card: None,
        }
    }

    #[test]
    fn the_rings_keep_their_order_and_numbers() {
        let mut rings = Rings::default();
        assert!(rings.first().is_none());
        let (work, new) = rings.posted(ring("work", "Work", 10));
        assert!((new, work.number, work.first_post) == (true, 1, 10));
        let (gym, new) = rings.posted(ring("gym", "Gym", 20));
        assert!((new, gym.number) == (true, 2));
        let names: Vec<_> = rings.iter().map(|r| r.label.as_str()).collect();
        assert_eq!(names, ["Work", "Gym"]);

        assert_eq!(rings.ended("work").expect("it rang").number, 1);
        assert_eq!(rings.first().map(|r| r.number), Some(2), "the next one is told of");
        assert!(rings.ended("work").is_none());
        assert!(rings.is_first(2) && !rings.is_first(1));
    }

    #[test]
    fn a_repost_is_the_same_ring_and_the_same_key_may_carry_a_new_alarm() {
        let mut rings = Rings::default();
        rings.posted(ring("5", "Work", 10));
        // Clock You posts the alarm again when its alert screen shows or hides.
        let (work, new) = rings.posted(ring("5", "Work", 30));
        assert!((new, work.number, work.first_post) == (false, 1, 10));
        let (later, new) = rings.posted(ring("5", "Gym", 40));
        assert!(
            (new, later.number, later.first_post) == (true, 2, 40),
            "another alarm under the same key"
        );
        assert_eq!(rings.iter().count(), 1);
        assert_eq!(rings.get("5").map(|r| r.label.as_str()), Some("Gym"));
        // A number is never given twice.
        let (third, _) = rings.posted(ring("9", "Pills", 50));
        assert_eq!(third.number, 3);
        assert_eq!(rings.take_all().len(), 2);
        assert!(rings.first().is_none());
        let (fourth, _) = rings.posted(ring("9", "Pills", 50));
        assert_eq!(fourth.number, 4);
    }

    #[test]
    fn a_ring_is_named_by_what_it_is() {
        let mut text = ring("5", "Work", 1);
        text.time = Some((7, 5));
        assert_eq!(text.title(), "Work at 7:05");
        text.label.clear();
        assert_eq!(text.title(), "7:05");
        text.time = None;
        text.label = "Réveil".into();
        assert_eq!(text.title(), "Réveil");
    }
}
