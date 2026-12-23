//! The short texts of the interface that depend on numbers and times.

use openbridge_datalayer::watchinfo::Power;

/// "7 B", "12.3 KB", "1.0 MB".
pub fn bytes(n: i64) -> String {
    let n = n.max(0);
    if n < 1000 {
        return format!("{n} B");
    }
    let mut value = n as f64;
    let mut unit = "";
    for next in ["KB", "MB", "GB", "TB"] {
        if value < 1000.0 {
            break;
        }
        value /= 1000.0;
        unit = next;
    }
    format!("{value:.1} {unit}")
}

/// "Watch6 Classic" for "Galaxy Watch6 Classic (4N1Y)": without the maker's prefix and the serial at the end.
pub fn short_name(name: &str) -> &str {
    let name = name.trim();
    let short = match name.rsplit_once(" (") {
        Some((short, serial)) if serial.ends_with(')') => short,
        _ => name,
    };
    let short = short.strip_prefix("Galaxy ").unwrap_or(short).trim();
    if short.is_empty() {
        name
    } else {
        short
    }
}

/// "40 min", "2 h 15 min", "7 h", "2 days".
pub fn span(minutes: i64) -> String {
    match (minutes / 60, minutes % 60) {
        (0, m) => format!("{m} min"),
        (h, m) if h < 5 && m > 0 => format!("{h} h {m} min"),
        (h, _) if h < 48 => format!("{h} h"),
        (h, _) => format!("{} days", h / 24),
    }
}

/// What the battery does: "Charging, full in 40 min".
pub fn power(power: &Power) -> String {
    match (power.minutes, power.charging, power.full) {
        (.., true) => "Fully charged".into(),
        (Some(minutes), true, _) => format!("Charging, full in {}", span(minutes)),
        (None, true, _) => "Charging".into(),
        (Some(minutes), ..) => format!("About {} left", span(minutes)),
        _ => String::new(),
    }
}

/// "4:05", "1:02:09".
#[cfg(any(test, target_os = "android"))]
pub fn duration(ms: i64) -> String {
    let s = ms.max(0) / 1000;
    match s / 3600 {
        0 => format!("{}:{:02}", s / 60, s % 60),
        h => format!("{h}:{:02}:{:02}", s / 60 % 60, s % 60),
    }
}

/// "just now", "5 minutes ago", "3 hours ago", "2 days ago". Empty when `then` is 0.
pub fn ago(then_ms: i64, now_ms: i64) -> String {
    if then_ms <= 0 {
        return String::new();
    }
    let minutes = (now_ms - then_ms).max(0) / 60_000;
    let (n, unit) = match minutes {
        0 => return "just now".into(),
        1..=59 => (minutes, "minute"),
        60..=1439 => (minutes / 60, "hour"),
        _ => (minutes / 1440, "day"),
    };
    format!("{n} {unit}{} ago", if n == 1 { "" } else { "s" })
}

/// The phone's network, by the numbers of the proxy protocol.
pub fn network(kind: Option<(i32, bool)>) -> &'static str {
    match kind {
        Some((0, _)) => "Mobile data",
        Some((1, _)) => "Wi-Fi",
        Some((2, _)) => "Bluetooth",
        Some((3, _)) => "Ethernet",
        Some((4, _)) => "VPN",
        Some((-1, _)) => "None",
        _ => "Unknown",
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_battery_in_words() {
        let say = |charging, full, minutes| {
            power(&Power {
                charging,
                full,
                minutes,
                ..Default::default()
            })
        };
        assert_eq!(say(true, false, Some(40)), "Charging, full in 40 min");
        assert_eq!(say(true, false, None), "Charging");
        assert_eq!(say(false, true, None), "Fully charged");
        assert_eq!(say(false, false, Some(135)), "About 2 h 15 min left");
        assert_eq!(say(false, false, Some(420)), "About 7 h left");
        assert_eq!(say(false, false, Some(3000)), "About 2 days left");
        assert_eq!(say(false, false, None), "");
    }

    #[test]
    fn short_names() {
        assert_eq!(short_name("Galaxy Watch6 Classic (4N1Y)"), "Watch6 Classic");
        assert_eq!(short_name("Galaxy Watch6"), "Watch6");
        assert_eq!(short_name("My watch (left) hand"), "My watch (left) hand");
        assert_eq!(
            (short_name("Galaxy "), short_name("(4N1Y)"), short_name("")),
            ("Galaxy", "(4N1Y)", "")
        );
    }

    #[test]
    fn sizes() {
        let all = [-5, 7, 999, 1000, 12_340, 1_020_000, 3_400_000_000, 5_000_000_000_000_000].map(bytes);
        assert_eq!(all, ["0 B", "7 B", "999 B", "1.0 KB", "12.3 KB", "1.0 MB", "3.4 GB", "5000.0 TB"]);
    }

    #[test]
    fn times() {
        assert_eq!([0, 245_000, 3_729_000].map(duration), ["0:00", "4:05", "1:02:09"]);
        let now = 100 * 86_400_000;
        assert_eq!(ago(0, now), "");
        assert_eq!(ago(now + 5, now), "just now");
        assert_eq!(ago(now - 60_000, now), "1 minute ago");
        assert_eq!(ago(now - 3 * 3_600_000, now), "3 hours ago");
        assert_eq!(ago(now - 2 * 86_400_000, now), "2 days ago");
    }
}
