//! When to listen for the advert of a watch that is away, and what to do when one is heard.
//!
//! A Galaxy Watch advertises over Bluetooth LE while it has no data layer, and stops when a phone is linked
//! (docs/samsung/presence.md). Listening for that costs the phone far less than paging the watch again and
//! again, and it finds the watch within seconds. The times are in ms by the wall clock, because the
//! monotonic one stops while the phone sleeps.

use openbridge_datalayer::watchinfo::Power;

use crate::advert::Advert;

/// After a watch was heard and the attempts that followed failed, before the phone listens again. It doubles
/// each time: a watch that is there and refuses must not keep the phone busy.
const FIRST_PAUSE: i64 = 30_000;
const LONGEST_PAUSE: i64 = 15 * 60_000;
/// Silence for this long means that the watch was really away, so the pauses start over.
const SILENCE: i64 = 2 * 60_000;
/// After Android refused to listen.
const REFUSED: i64 = 10 * 60_000;
/// A watch turns itself off about here.
const EMPTY: u8 = 3;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Heard {
    /// The chosen watch.
    Ours,
    /// A Samsung watch whose advert does not say which one it is.
    Unknown,
}

#[derive(Debug)]
pub struct Presence {
    /// The watch has been away for more than a moment.
    pub away: bool,
    pub listening: bool,
    /// Its advert was heard since it went away: it is on, whatever its battery was.
    pub alive: bool,
    /// The last try to listen failed, so the attempts must go on by themselves.
    pub refused: bool,
    since: i64,
    not_before: i64,
    pause: i64,
}

impl Default for Presence {
    fn default() -> Self {
        Self {
            away: false,
            listening: false,
            alive: false,
            refused: false,
            since: 0,
            not_before: 0,
            pause: FIRST_PAUSE,
        }
    }
}

impl Presence {
    /// How long until the phone may listen again, 0 for now. A clock that was set back does not make it longer
    /// than the longest pause.
    pub fn wait(&self, now: i64) -> i64 {
        match self.not_before - now {
            left if left <= 0 || left > LONGEST_PAUSE => 0,
            left => left,
        }
    }

    pub fn started(&mut self, now: i64) {
        self.listening = true;
        self.refused = false;
        self.since = now;
    }

    pub fn failed(&mut self, now: i64) {
        self.listening = false;
        self.refused = true;
        self.not_before = now + REFUSED;
    }

    /// The watch was heard, and the phone stops listening to connect. Returns whether this is the first time
    /// since it went away.
    pub fn heard(&mut self, heard: Heard, now: i64) -> bool {
        if now - self.since >= SILENCE {
            self.pause = FIRST_PAUSE;
        }
        self.listening = false;
        self.alive |= heard == Heard::Ours;
        let first = self.pause == FIRST_PAUSE;
        self.not_before = now + self.pause;
        self.pause = (self.pause * 2).min(LONGEST_PAUSE);
        first
    }

    /// The watch is connected, or the user does not want it to be.
    pub fn over(&mut self) {
        let listening = self.listening;
        *self = Self {
            listening,
            ..Self::default()
        };
    }
}

/// Which watch an advert comes from. Android gives the address of the pairing when it has the watch's LE keys.
/// Otherwise the address changes, and the name in the scan response tells the watch.
pub fn who(address: &str, name: Option<&str>, record: &[u8], watch: (&str, &str)) -> Option<Heard> {
    let advert = Advert::from_scan_record(record).filter(Advert::is_watch)?;
    let (chosen, called) = watch;
    let is = |a: &str| a.eq_ignore_ascii_case(chosen);
    if is(address) || advert.classic_address(address).is_some_and(|a| is(&a)) {
        return Some(Heard::Ours);
    }
    match name.filter(|n| !n.is_empty()) {
        Some(name) if name == called => Some(Heard::Ours),
        // Another watch that says so. The scan response holds 29 bytes, so a longer name is cut.
        Some(name) if !(name.len() >= 26 && called.starts_with(name)) => None,
        Some(_) => Some(Heard::Ours),
        None => Some(Heard::Unknown),
    }
}

/// The level the watch was at when its battery most likely ran out. `told` is when it said so.
pub fn empty(level: Option<u8>, power: &Power, told: i64, now: i64) -> Option<u8> {
    let level = level.filter(|_| !power.charging && !power.full)?;
    let left = power.minutes.map(|m| m * 60_000);
    // The watch's own forecast, with a quarter more: it cannot know what it will be used for.
    let over = told > 0 && left.is_some_and(|left| now - told > left + left / 4);
    (level <= EMPTY || over).then_some(level)
}

#[cfg(test)]
mod tests {
    use super::*;

    const WATCH: (&str, &str) = ("AA:BB:CC:DD:EE:FF", "Galaxy Watch6 Classic (4N1Y)");
    /// The advert of the Galaxy Watch6 Classic in the capture of 2026-11-27.
    const RECORD: &[u8] = &[
        2, 1, 2, 0x14, 0xFF, 0x75, 0, 1, 0, 2, 0, 1, 3, 0xFF, 0, 0, 0x43, 0x1E, 0, 0x24, 3, 0x19, 0xC0, 0,
    ];

    #[test]
    fn the_watch_is_known_by_its_address_or_its_name() {
        let heard = |address, name| who(address, name, RECORD, WATCH);
        assert_eq!(heard("aa:bb:cc:dd:ee:ff", None), Some(Heard::Ours));
        assert_eq!(heard("5A:00:00:00:00:01", Some(WATCH.1)), Some(Heard::Ours));
        assert_eq!(heard("5A:00:00:00:00:01", Some("Galaxy Watch6 Classic (4N")), None);
        assert_eq!(heard("5A:00:00:00:00:01", Some("Galaxy Watch7 (ABCD)")), None, "another watch");
        assert_eq!(heard("5A:00:00:00:00:01", None), Some(Heard::Unknown));
        let cut = &"Galaxy Watch6 Classic of somebody"[..29];
        assert_eq!(
            who("5A:00:00:00:00:01", Some(cut), RECORD, ("", "Galaxy Watch6 Classic of somebody")),
            Some(Heard::Ours)
        );
        assert_eq!(who(WATCH.0, Some(WATCH.1), &[2, 1, 6], WATCH), None, "not a watch's advert");
    }

    #[test]
    fn a_watch_that_refuses_is_listened_for_less_and_less() {
        let mut p = Presence::default();
        let mut now = 1_000_000;
        let mut waits = Vec::new();
        for _ in 0..7 {
            p.started(now);
            assert_eq!(p.heard(Heard::Ours, now + 5_000), waits.is_empty());
            waits.push(p.wait(now + 5_000) / 1000);
            now += 5_000 + p.wait(now + 5_000);
        }
        assert_eq!(waits, [30, 60, 120, 240, 480, 900, 900]);
        // It was gone for a while, so it starts over.
        p.started(now);
        assert!(p.heard(Heard::Unknown, now + SILENCE));
        assert_eq!(p.wait(now + SILENCE), FIRST_PAUSE);
        assert_eq!(p.wait(0), 0, "the clock was set back");
        p.over();
        assert!(!p.alive && p.wait(now) == 0);
    }

    #[test]
    fn a_battery_runs_out_by_its_level_or_by_the_watchs_forecast() {
        let hour = 3_600_000;
        let power = |minutes| Power {
            minutes,
            ..Default::default()
        };
        assert_eq!(empty(Some(2), &power(None), hour, hour), Some(2));
        assert_eq!(empty(Some(40), &power(None), hour, 100 * hour), None);
        assert_eq!(empty(Some(9), &power(Some(120)), hour, 3 * hour), None);
        assert_eq!(empty(Some(9), &power(Some(120)), hour, 4 * hour), Some(9));
        assert_eq!(empty(Some(9), &power(Some(120)), 0, 4 * hour), None, "nobody knows when");
        assert_eq!(empty(None, &power(Some(1)), hour, 4 * hour), None);
        let charging = Power {
            charging: true,
            ..power(Some(1))
        };
        assert_eq!(empty(Some(1), &charging, hour, 9 * hour), None);
    }
}
