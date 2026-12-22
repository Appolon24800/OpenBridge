//! Samsung's Bluetooth LE advert (company id 0x0075), the only sign of a Galaxy Watch on a phone that
//! is not a Samsung. Layout: docs/protocol/bt-surfaces.md, sections 3.1 and 3.2. A field that the
//! advert cuts short is `None`.
//!
//! Offsets count from the header Samsung puts in front: `[len + 3, 0xFF, 0x75, 0x00, payload...]`.

const CATEGORY_WATCH: u8 = 33;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Format {
    /// Samsung's old format. It says nothing about a watch.
    Old,
    Bredr,
    /// What a Wear OS Galaxy Watch sends.
    Le,
    /// Tizen and early Wear OS watches.
    LegacyWatch,
    #[default]
    Unknown,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Advert {
    pub format: Format,
    pub features: u8,
    pub category: Option<u8>,
    pub account: Option<u8>,
    pub device_id: Option<u16>,
    /// 1 setup, 2 connected before, 3 and 4 accepts a transfer request, 5 switching, 21 transferring.
    pub mode: Option<u8>,
    /// Legacy watches: 1 setup, 2 and 3 auto connection, 4 worn, 5 switching.
    pub purpose: Option<u8>,
    address_key: Option<[u8; 6]>,
}

/// What a phone switch can do with the watch now.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Transfer {
    /// The watch takes the request for its transfer popup.
    Ask,
    /// The watch is in its switching mode: pair it.
    Pair,
}

impl Advert {
    /// From a whole scan record: the advert and the scan response.
    pub fn from_scan_record(record: &[u8]) -> Option<Self> {
        let mut payload = Vec::new();
        let mut found = false;
        let mut rest = record;
        while let [len, tail @ ..] = rest {
            let len = *len as usize;
            if len == 0 || len > tail.len() {
                break;
            }
            // Some firmware swaps the bytes of the company id. Samsung's scan filter takes both.
            if let [0xFF, 0x75, 0x00, data @ ..] | [0xFF, 0x00, 0x75, data @ ..] = &tail[..len] {
                payload.extend_from_slice(data);
                found = true;
            }
            rest = &tail[len..];
        }
        found.then(|| Self::from_payload(&payload))
    }

    /// From the bytes after the company id.
    pub fn from_payload(payload: &[u8]) -> Self {
        let mut b = vec![(payload.len() + 3) as u8, 0xFF, 0x75, 0x00];
        b.extend_from_slice(payload);
        let samsung = parse_samsung(&b);
        match samsung {
            Some(ad) if ad.is_watch() => ad,
            // The service id of the legacy format also matches the old Samsung format.
            other => parse_legacy(&b).or(other).unwrap_or_default(),
        }
    }

    pub fn is_watch(&self) -> bool {
        match self.format {
            Format::Le | Format::Bredr => self.category == Some(CATEGORY_WATCH),
            Format::LegacyWatch => self.device_id.is_some(),
            _ => false,
        }
    }

    pub fn is_setup_mode(&self) -> bool {
        if self.mode == Some(1) {
            return true;
        }
        match (self.format, self.features, self.account) {
            (Format::LegacyWatch, ..) => self.purpose == Some(1),
            (Format::Le, 0x14, Some(a)) => matches!(a, 0x08 | 0x09),
            (Format::Le, 0x94, Some(a)) => matches!(a, 0x88 | 0x89 | 0x08 | 0x09),
            _ => false,
        }
    }

    /// Rule SR-1 of docs/samsung/host-adoption.md: a transfer is asked for only while a live advert
    /// says the watch takes it. An unknown mode allows nothing.
    pub fn transfer(&self) -> Option<Transfer> {
        match (self.mode, self.purpose) {
            (Some(5 | 21), _) | (_, Some(5)) => Some(Transfer::Pair),
            (Some(3 | 4), _) | (_, Some(3 | 4)) => Some(Transfer::Ask),
            _ => None,
        }
    }

    /// The watch's classic address, as Samsung derives it from the advert and the LE address it came
    /// from. `None` without a key.
    pub fn classic_address(&self, le_address: &str) -> Option<String> {
        let key = self.address_key.filter(|k| k.iter().any(|b| *b != 0))?;
        let le = address_bytes(le_address)?;
        let bytes: Vec<String> = (0..6).map(|i| format!("{:02X}", key[5 - i] ^ le[i])).collect();
        Some(bytes.join(":"))
    }

    pub fn describe(&self) -> String {
        let mut out = format!("{:?}", self.format);
        if let Some(id) = self.device_id {
            out += &format!(" id={id:04X}");
        }
        if let Some(mode) = self.mode {
            out += &format!(" mode={mode}");
        }
        if let Some(purpose) = self.purpose {
            out += &format!(" purpose={purpose}");
        }
        if self.is_setup_mode() {
            out += " setup";
        }
        out
    }
}

pub fn address_bytes(address: &str) -> Option<[u8; 6]> {
    let mut out = [0; 6];
    let mut parts = address.split(':');
    for slot in &mut out {
        let part = parts.next().filter(|p| p.len() == 2)?;
        *slot = u8::from_str_radix(part, 16).ok()?;
    }
    parts.next().is_none().then_some(out)
}

fn u16_at(b: &[u8], i: usize) -> Option<u16> {
    Some(u16::from_be_bytes([*b.get(i)?, *b.get(i + 1)?]))
}

fn parse_samsung(b: &[u8]) -> Option<Advert> {
    if b.len() < 9 {
        return None;
    }
    match (b[5], b[6], b[7]) {
        (0x00, 0x02, _) => Some(Advert {
            format: Format::Old,
            ..Default::default()
        }),
        (0x09, _, 0x00) => {
            let associated = b.get(31).is_some_and(|len| *len > 0 && b.len() > *len as usize + 31);
            Some(Advert {
                format: Format::Bredr,
                category: b.get(10).copied(),
                device_id: if associated { u16_at(b, 32) } else { None },
                mode: if associated { b.get(34).copied() } else { None },
                ..Default::default()
            })
        }
        (0x09, _, 0x02) => Some(parse_le(b)),
        _ => None,
    }
}

/// The blocks follow byte 8 in the order of its bits: packet number 1 byte, proximity 2, device 6,
/// connectivity 18, association.
fn parse_le(b: &[u8]) -> Advert {
    let features = b[8];
    let mut at = 9;
    let mut block = |bit: u8, size: usize| {
        (features & bit != 0).then(|| {
            at += size;
            at - size
        })
    };
    block(0x01, 1);
    block(0x02, 2);
    let device = block(0x04, 6);
    block(0x08, 18);
    let assoc = block(0x10, 0);
    let flags = assoc.and_then(|a| b.get(a + 4).copied());
    let address_key = match (assoc, flags) {
        (Some(a), Some(flags)) if flags & 0x08 != 0 => {
            // The key comes after an optional checksum (2), P2P address (6) and hash (9).
            let skip = [(0x01, 2), (0x02, 6), (0x04, 9)]
                .iter()
                .filter(|(bit, _)| flags & bit != 0)
                .map(|(_, n)| n)
                .sum::<usize>();
            b.get(a + 5 + skip..a + 11 + skip).and_then(|k| k.try_into().ok())
        }
        _ => None,
    };
    Advert {
        format: Format::Le,
        features,
        category: device.and_then(|d| b.get(d).copied()),
        account: device.and_then(|d| b.get(d + 4).copied()),
        device_id: assoc.and_then(|a| u16_at(b, a + 1)),
        mode: assoc.and_then(|a| b.get(a + 3).copied()),
        purpose: None,
        address_key,
    }
}

fn parse_legacy(b: &[u8]) -> Option<Advert> {
    if b.get(4) != Some(&1) || u16_at(b, 5) != Some(2) || u16_at(b, 7) != Some(1) {
        return None;
    }
    let has_id = b.get(10) == Some(&0xFF);
    Some(Advert {
        format: Format::LegacyWatch,
        purpose: b.get(9).copied(),
        device_id: if has_id { u16_at(b, 13) } else { None },
        category: if has_id { b.get(15).copied() } else { None },
        ..Default::default()
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn le_with(mode: u8, flags: u8, account: u8, features: u8) -> Vec<u8> {
        vec![
            0x42, 0x09, 0x00, 0x02, features, 0x01, 0xC5, 33, 5, 1, 0xAA, account, 0xCC, 0x0A, 0x01, 0xA3, mode, flags, 0x11, 0x22, 0x33,
            0x44, 0x55, 0x66,
        ]
    }
    fn le() -> Vec<u8> {
        le_with(2, 0x08, 0, 0x16)
    }

    #[test]
    fn a_watch_advert() {
        let ad = Advert::from_payload(&le());
        assert_eq!((ad.format, ad.device_id, ad.mode), (Format::Le, Some(0x01A3), Some(2)));
        assert!(ad.is_watch() && !ad.is_setup_mode());
        assert_eq!(ad.describe(), "Le id=01A3 mode=2");
    }

    #[test]
    fn the_classic_address_comes_from_the_key() {
        let ad = Advert::from_payload(&le());
        assert_eq!(ad.classic_address("00:00:00:00:00:01").unwrap(), "66:55:44:33:22:10");
        assert_eq!(ad.classic_address("FF:FF:FF:FF:FF:FF").unwrap(), "99:AA:BB:CC:DD:EE");
        assert_eq!(ad.classic_address("nonsense"), None);
        assert_eq!(
            Advert::from_payload(&le_with(2, 0, 0, 0x16)).classic_address("00:00:00:00:00:01"),
            None
        );
        let mut zero = le();
        zero[18..24].fill(0);
        assert_eq!(Advert::from_payload(&zero).classic_address("00:00:00:00:00:01"), None);
    }

    #[test]
    fn optional_fields_move_the_key() {
        let mut b = le_with(2, 0x09, 0, 0x16)[..18].to_vec();
        b.extend([0xE1, 0xE2, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66]);
        assert_eq!(
            Advert::from_payload(&b).classic_address("00:00:00:00:00:01").unwrap(),
            "66:55:44:33:22:10"
        );
        assert_eq!(Advert::from_payload(&b[..b.len() - 1]).classic_address("00:00:00:00:00:01"), None);
    }

    #[test]
    fn setup_mode() {
        assert!(Advert::from_payload(&le_with(1, 8, 0, 0x16)).is_setup_mode());
        let pattern = [0x42, 0x09, 0, 0x02, 0x14, 33, 0, 0, 0, 0x09, 0, 0x04, 0x01, 0xA3, 0, 0];
        assert!(Advert::from_payload(&pattern).is_setup_mode());
    }

    #[test]
    fn packet_number_and_connectivity_blocks_are_skipped() {
        let mut b = vec![0x42, 0x09, 0, 0x02, 0x0D, 0x07, 33, 0, 0, 0, 0, 0];
        b.extend([0; 18]);
        assert!(Advert::from_payload(&b).is_watch());
    }

    #[test]
    fn a_cut_advert_never_panics() {
        let full = le();
        for n in 0..=full.len() {
            let ad = Advert::from_payload(&full[..n]);
            ad.describe();
            ad.classic_address("00:00:00:00:00:01");
        }
    }

    #[test]
    fn other_formats() {
        assert_eq!(Advert::from_payload(&[1, 0, 2, 0, 0]).format, Format::Old);
        let mut bredr = [0; 31];
        (bredr[1], bredr[6]) = (0x09, 33);
        assert!(Advert::from_payload(&bredr).is_watch());
        let legacy = [0x01, 0, 2, 0, 1, 1, 0xFF, 0, 0, 0x01, 0x23, 0x21, 4];
        let ad = Advert::from_payload(&legacy);
        assert_eq!((ad.format, ad.device_id), (Format::LegacyWatch, Some(0x0123)));
        assert!(ad.is_watch() && ad.is_setup_mode());
    }

    #[test]
    fn both_parts_of_a_scan_record_join() {
        let whole = le();
        let mut record = vec![2, 1, 6];
        record.extend([9 + 3, 0xFF, 0x75, 0x00]);
        record.extend(&whole[..9]);
        record.extend([5, 0xFF, 0x4C, 0, 1, 2]);
        record.extend([(whole.len() - 9 + 3) as u8, 0xFF, 0x00, 0x75]);
        record.extend(&whole[9..]);
        record.extend([0; 8]);
        assert_eq!(Advert::from_scan_record(&record), Some(Advert::from_payload(&whole)));
        assert_eq!(Advert::from_scan_record(&[2, 1, 6, 5, 0xFF, 0x4C, 0, 1, 2]), None);
        assert_eq!(Advert::from_scan_record(&[9, 0xFF, 0x75, 0, 1]), None);
        assert_eq!(Advert::from_scan_record(&[]), None);
    }

    #[test]
    fn only_a_live_mode_allows_a_transfer() {
        let with = |mode| Advert::from_payload(&le_with(mode, 8, 0, 0x16)).transfer();
        assert_eq!((with(3), with(4)), (Some(Transfer::Ask), Some(Transfer::Ask)));
        assert_eq!((with(5), with(21)), (Some(Transfer::Pair), Some(Transfer::Pair)));
        assert_eq!((with(0), with(2), with(99)), (None, None, None));
    }
}
