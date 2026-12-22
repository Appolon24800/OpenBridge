//! The watches the phone knows or hears: the paired devices and the live adverts, one row per watch.

use std::time::{Duration, Instant};

use crate::advert::Advert;

/// A transfer advert counts for thirty seconds after the last one heard.
pub const ADVERT_LIFE: Duration = Duration::from_secs(30);

#[derive(Clone, Debug)]
pub struct Device {
    /// Where the advert came from. For a paired device, its own address.
    pub address: String,
    pub name: Option<String>,
    pub rssi: Option<i32>,
    pub advert: Option<Advert>,
    /// The classic address the advert names.
    pub derived: Option<String>,
    /// The address of the pairing.
    pub bonded: Option<String>,
    pub seen: Instant,
}

impl Device {
    /// The address to connect to.
    pub fn classic(&self) -> &str {
        self.derived.as_deref().or(self.bonded.as_deref()).unwrap_or(&self.address)
    }

    /// False for a bare LE advert. Its address changes, and a connection to it fails (2026-11-28).
    pub fn usable(&self) -> bool {
        self.derived.is_some() || self.bonded.is_some()
    }

    pub fn label(&self) -> String {
        match (&self.name, self.advert.as_ref().and_then(|a| a.device_id)) {
            (Some(name), _) => name.clone(),
            (None, Some(id)) => format!("Samsung {id:04X}"),
            _ => self.address.clone(),
        }
    }

    pub fn looks_like_a_watch(&self) -> bool {
        let name = self.name.as_deref().unwrap_or("").to_lowercase();
        self.advert.as_ref().is_some_and(Advert::is_watch) || ["watch", "gear", "wear"].iter().any(|w| name.contains(w))
    }

    fn is(&self, address: &str) -> bool {
        [Some(&self.address), self.derived.as_ref(), self.bonded.as_ref()]
            .into_iter()
            .flatten()
            .any(|a| a.eq_ignore_ascii_case(address))
    }
}

#[derive(Default)]
pub struct Devices {
    list: Vec<Device>,
}

impl Devices {
    pub fn iter(&self) -> impl Iterator<Item = &Device> {
        self.list.iter()
    }

    pub fn find(&self, address: &str) -> Option<&Device> {
        self.list.iter().find(|d| d.is(address))
    }

    /// The paired devices, watches first, then by name.
    pub fn paired(&self) -> Vec<&Device> {
        let mut out: Vec<_> = self.list.iter().filter(|d| d.bonded.is_some()).collect();
        out.sort_by_key(|d| (!d.looks_like_a_watch(), d.label().to_lowercase()));
        out
    }

    /// Forgets the adverts, before a new scan.
    pub fn clear_live(&mut self) {
        self.list.retain(|d| d.bonded.is_some());
        for d in &mut self.list {
            d.advert = None;
            d.rssi = None;
        }
    }

    /// The paired devices as Android lists them now. One that is gone keeps its row only while it is
    /// heard.
    pub fn set_bonded(&mut self, bonded: Vec<(String, Option<String>)>, now: Instant) {
        for d in &mut self.list {
            d.bonded = None;
        }
        for (address, name) in bonded {
            match self.list.iter_mut().find(|d| d.is(&address)) {
                Some(d) => {
                    d.name = d.name.take().or(name);
                    d.bonded = Some(address);
                }
                None => self.list.push(Device {
                    address: address.clone(),
                    name,
                    rssi: None,
                    advert: None,
                    derived: None,
                    bonded: Some(address),
                    seen: now,
                }),
            }
        }
        self.list.retain(|d| d.bonded.is_some() || d.advert.is_some());
    }

    pub fn heard(&mut self, address: String, name: Option<String>, rssi: i32, record: &[u8], now: Instant) {
        let Some(advert) = Advert::from_scan_record(record) else { return };
        let derived = advert.classic_address(&address);
        let same = |d: &Device| {
            d.is(derived.as_deref().unwrap_or(&address))
                // The row of an earlier advert that did not name the classic address yet.
                || (derived.is_some() && d.derived.is_none() && d.bonded.is_none() && d.address.eq_ignore_ascii_case(&address))
        };
        let (old, rest): (Vec<_>, Vec<_>) = std::mem::take(&mut self.list).into_iter().partition(same);
        self.list = rest;
        let bond = old.iter().find_map(|d| d.bonded.clone());
        self.list.push(Device {
            name: name.or_else(|| old.iter().find_map(|d| d.name.clone())),
            rssi: Some(rssi),
            advert: Some(advert),
            derived: derived.or_else(|| old.iter().find_map(|d| d.derived.clone())),
            bonded: bond,
            address,
            seen: now,
        });
        self.list
            .sort_by_key(|d| (!d.looks_like_a_watch(), -d.rssi.unwrap_or(i32::MIN + 1)));
    }

    /// Drops the adverts that are too old. Returns when the next one is, if any is left.
    pub fn expire(&mut self, now: Instant) -> Option<Instant> {
        for d in &mut self.list {
            if d.advert.is_some() && now.saturating_duration_since(d.seen) >= ADVERT_LIFE {
                d.advert = None;
                d.rssi = None;
            }
        }
        self.list.retain(|d| d.bonded.is_some() || d.advert.is_some());
        self.list.iter().filter(|d| d.advert.is_some()).map(|d| d.seen + ADVERT_LIFE).min()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const BOND: &str = "66:55:44:33:22:10";
    const LE: &str = "00:00:00:00:00:01";

    /// A watch advert whose key gives [`BOND`] when heard from [`LE`]. Without the flag it has no key.
    fn record(key: bool) -> Vec<u8> {
        let payload = [
            0x42,
            0x09,
            0,
            0x02,
            0x16,
            1,
            0xC5,
            33,
            5,
            1,
            0xAA,
            0,
            0xCC,
            0x0A,
            1,
            0xA3,
            3,
            if key { 8 } else { 0 },
            0x11,
            0x22,
            0x33,
            0x44,
            0x55,
            0x66,
        ];
        let mut out = vec![payload.len() as u8 + 3, 0xFF, 0x75, 0];
        out.extend(payload);
        out
    }

    #[test]
    fn an_advert_joins_the_row_of_its_pairing() {
        let now = Instant::now();
        let mut devices = Devices::default();
        devices.set_bonded(vec![(BOND.into(), Some("Galaxy Watch6".into()))], now);
        devices.heard(LE.into(), None, -60, &record(true), now);
        assert_eq!(devices.iter().count(), 1);
        let d = devices.find(BOND).unwrap();
        assert_eq!((d.classic(), d.label().as_str(), d.usable()), (BOND, "Galaxy Watch6", true));
    }

    #[test]
    fn a_bare_advert_is_not_usable_until_it_names_its_classic_address() {
        let now = Instant::now();
        let mut devices = Devices::default();
        devices.heard(LE.into(), Some("Watch".into()), -60, &record(false), now);
        assert!(!devices.find(LE).unwrap().usable());
        devices.heard(LE.into(), None, -60, &record(true), now);
        assert_eq!(devices.iter().count(), 1);
        assert!(devices.find(LE).unwrap().usable());
        assert_eq!(devices.find(LE).unwrap().label(), "Watch");
    }

    #[test]
    fn two_watches_of_the_same_name_stay_apart() {
        let now = Instant::now();
        let mut devices = Devices::default();
        devices.set_bonded(vec![("AA:AA:AA:AA:AA:AA".into(), Some("Watch".into()))], now);
        devices.heard("BB:BB:BB:BB:BB:BB".into(), Some("Watch".into()), -50, &record(false), now);
        assert_eq!(devices.iter().count(), 2);
    }

    #[test]
    fn old_adverts_go_and_pairings_stay() {
        let now = Instant::now();
        let mut devices = Devices::default();
        devices.set_bonded(vec![(BOND.into(), Some("Galaxy Watch6".into()))], now);
        devices.heard(LE.into(), None, -60, &record(true), now);
        devices.heard("CC:CC:CC:CC:CC:CC".into(), None, -70, &record(false), now);
        assert_eq!(devices.expire(now + Duration::from_secs(1)), Some(now + ADVERT_LIFE));
        assert_eq!(devices.expire(now + ADVERT_LIFE), None);
        let left: Vec<_> = devices.iter().collect();
        assert_eq!(left.len(), 1);
        assert!(left[0].advert.is_none() && left[0].bonded.is_some());
    }

    #[test]
    fn a_removed_pairing_goes() {
        let now = Instant::now();
        let mut devices = Devices::default();
        devices.set_bonded(vec![(BOND.into(), None)], now);
        devices.set_bonded(vec![], now);
        assert_eq!(devices.iter().count(), 0);
    }

    #[test]
    fn watches_come_first() {
        let mut devices = Devices::default();
        let list = [
            ("11:11:11:11:11:11", "Buds"),
            ("22:22:22:22:22:22", "Galaxy Watch6"),
            ("33:33:33:33:33:33", "Car"),
        ];
        devices.set_bonded(list.map(|(a, n)| (a.into(), Some(n.into()))).to_vec(), Instant::now());
        let names: Vec<_> = devices.paired().iter().map(|d| d.label()).collect();
        assert_eq!(names, ["Galaxy Watch6", "Buds", "Car"]);
    }
}
