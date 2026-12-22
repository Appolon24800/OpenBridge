//! The exchanges of the health sync as they were on the wire, for the developer.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::PathBuf;
use std::sync::Mutex;

use base64::engine::general_purpose::STANDARD;
use base64::Engine;

use crate::Switch;

const PREFIX: &str = "health-";
const SUFFIX: &str = ".jsonl";
/// The number of files kept.
const KEEP: usize = 20;

/// One message of the sync.
pub struct Exchange<'a> {
    pub outgoing: bool,
    /// `message`, `data_item` or `channel`.
    pub carrier: &'a str,
    /// The node that sent it.
    pub node: &'a str,
    pub path: &'a str,
    pub bytes: &'a [u8],
}

/// Writes one file per connection, `health-<UTC time>.jsonl`, with one JSON object per line and the bytes in
/// Base64. `tools/health_trace.py` reads it. The files hold private health data, so nothing is written unless
/// the developer switch is on.
pub struct CaptureLog {
    dir: PathBuf,
    on: Switch,
    file: Mutex<Option<File>>,
}

impl CaptureLog {
    pub fn new(dir: PathBuf, on: Switch) -> Self {
        Self {
            dir,
            on,
            file: Mutex::new(None),
        }
    }

    /// Writes one line at once, so a session that ends badly keeps what arrived. A line that cannot be
    /// written is lost, and the sync goes on.
    pub fn record(&self, exchange: &Exchange) {
        let mut file = self.file.lock().unwrap_or_else(|e| e.into_inner());
        if !(self.on)() {
            *file = None;
            return;
        }
        let now = crate::now();
        if file.is_none() {
            *file = self.open(now).ok();
        }
        if let Some(file) = file.as_mut() {
            let _ = file.write_all(line(exchange, now).as_bytes());
        }
    }

    /// The connection ended: the next exchange starts a new file.
    pub fn end(&self) {
        *self.file.lock().unwrap_or_else(|e| e.into_inner()) = None;
    }

    fn open(&self, now: i64) -> io::Result<File> {
        fs::create_dir_all(&self.dir)?;
        let mut old: Vec<PathBuf> = fs::read_dir(&self.dir)?
            .flatten()
            .filter(|e| e.file_name().to_str().is_some_and(|n| n.starts_with(PREFIX) && n.ends_with(SUFFIX)))
            .map(|e| e.path())
            .collect();
        old.sort();
        for path in old.iter().take((old.len() + 1).saturating_sub(KEEP)) {
            let _ = fs::remove_file(path);
        }
        OpenOptions::new()
            .create(true)
            .append(true)
            .open(self.dir.join(format!("{PREFIX}{}{SUFFIX}", timestamp(now))))
    }
}

fn line(exchange: &Exchange, now: i64) -> String {
    let text = |s: &str| serde_json::Value::from(s).to_string();
    format!(
        "{{\"time\": \"{now}\", \"direction\": \"{}\", \"carrier\": {}, \"node\": {}, \"path\": {}, \"bytes\": \"{}\"}}\n",
        if exchange.outgoing { "out" } else { "in" },
        text(exchange.carrier),
        text(exchange.node),
        text(exchange.path),
        STANDARD.encode(exchange.bytes),
    )
}

/// `yyyyMMdd-HHmmss` in UTC. The date follows <https://howardhinnant.github.io/date_algorithms.html>.
fn timestamp(ms: i64) -> String {
    let seconds = ms.div_euclid(1000);
    let (days, second) = (seconds.div_euclid(86_400) + 719_468, seconds.rem_euclid(86_400));
    let era = days.div_euclid(146_097);
    let day = days.rem_euclid(146_097);
    let year = (day - day / 1_460 + day / 36_524 - day / 146_096) / 365;
    let day = day - (365 * year + year / 4 - year / 100);
    let shifted = (5 * day + 2) / 153;
    let month = if shifted < 10 { shifted + 3 } else { shifted - 9 };
    let year = year + era * 400 + i64::from(month <= 2);
    let day = day - (153 * shifted + 2) / 5 + 1;
    format!(
        "{year:04}{month:02}{day:02}-{:02}{:02}{:02}",
        second / 3_600,
        second / 60 % 60,
        second % 60
    )
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Arc;

    use super::*;
    use crate::testing::{files, TempDir};

    const IN: Exchange = Exchange {
        outgoing: false,
        carrier: "message",
        node: "73be8fe4",
        path: "/samsung_health/capability",
        bytes: b"{\"a\":1}",
    };

    #[test]
    fn every_exchange_is_one_line_as_it_was_on_the_wire() {
        assert_eq!(
            line(&IN, 1_795_000_000_000),
            "{\"time\": \"1795000000000\", \"direction\": \"in\", \"carrier\": \"message\", \"node\": \"73be8fe4\", \"path\": \"/samsung_health/capability\", \"bytes\": \"eyJhIjoxfQ==\"}\n"
        );
        let odd = Exchange {
            outgoing: true,
            path: "a\"\n",
            bytes: b"",
            ..IN
        };
        let parsed: serde_json::Value = serde_json::from_str(&line(&odd, 1)).unwrap();
        assert_eq!((&parsed["direction"], &parsed["path"]), (&"out".into(), &"a\"\n".into()));
    }

    #[test]
    fn nothing_is_written_while_the_switch_is_off() {
        let dir = TempDir::new();
        let on = Arc::new(AtomicBool::new(false));
        let switch = on.clone();
        let log = CaptureLog::new(dir.join("health"), Arc::new(move || switch.load(Ordering::SeqCst)));
        log.record(&IN);
        assert!(!dir.join("health").exists());

        on.store(true, Ordering::SeqCst);
        log.record(&IN);
        log.record(&IN);
        on.store(false, Ordering::SeqCst);
        log.record(&IN);
        log.end();
        let names = files(&dir.join("health"));
        assert_eq!(names.len(), 1);
        assert_eq!(fs::read_to_string(dir.join("health").join(&names[0])).unwrap().lines().count(), 2);
    }

    #[test]
    fn the_newest_files_are_kept() {
        let dir = TempDir::new();
        for day in 1..=25 {
            fs::write(dir.join(format!("health-202011{day:02}-000000.jsonl")), "x").unwrap();
        }
        fs::write(dir.join("notes.jsonl"), "not a capture").unwrap();
        CaptureLog::new(dir.to_path_buf(), Arc::new(|| true)).record(&IN);
        let names = files(&dir);
        assert_eq!(names.len(), KEEP + 1);
        assert_eq!(names[0], "health-20201107-000000.jsonl");
        assert!(names.contains(&"notes.jsonl".to_owned()));
    }

    #[test]
    fn the_time_in_the_name() {
        assert_eq!(timestamp(0), "19700101-000000");
        assert_eq!(timestamp(951_782_399_000), "20000228-235959");
        assert_eq!(timestamp(951_782_400_000), "20000229-000000");
        assert_eq!(timestamp(1_795_000_000_000), "20261118-110640");
    }
}
