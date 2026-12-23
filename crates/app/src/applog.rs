//! The app log. The developer page shows the last lines of this process. All of them, and more detail, go to
//! a file that the user can send: `files/logs/log.txt`, and `log.1.txt` before it.
//!
//! No line holds the content of a notification, a health record or a message, nor the name of an account.

use std::collections::VecDeque;
use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{SystemTime, UNIX_EPOCH};

use openbridge_transport::{timestamp, LogFn, LogLevel};

const LINES: usize = 500;
/// Of one file. There are two.
const FILE_BYTES: u64 = 1_500_000;
/// What a sent log holds of the files at most.
const SENT_BYTES: usize = 1_500_000;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Line {
    /// "20:15:03", UTC as the frame files.
    pub time: String,
    pub text: String,
    pub error: bool,
}

struct LogFile {
    dir: PathBuf,
    file: File,
    bytes: u64,
}

#[derive(Default)]
struct State {
    lines: VecDeque<Line>,
    file: Option<LogFile>,
}

#[derive(Clone, Default)]
pub struct AppLog(Arc<Mutex<State>>);

pub fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as i64)
}

impl LogFile {
    fn open(dir: &Path) -> std::io::Result<Self> {
        fs::create_dir_all(dir)?;
        let file = File::options().create(true).append(true).open(dir.join("log.txt"))?;
        let bytes = file.metadata()?.len();
        Ok(Self {
            dir: dir.into(),
            file,
            bytes,
        })
    }

    fn write(&mut self, kind: char, text: &str) -> std::io::Result<()> {
        if self.bytes > FILE_BYTES {
            fs::rename(self.dir.join("log.txt"), self.dir.join("log.1.txt"))?;
            *self = Self::open(&self.dir)?;
        }
        let line = format!("{} {kind} {}\n", timestamp(now_ms() as u64), scrub(text));
        self.bytes += line.len() as u64;
        self.file.write_all(line.as_bytes())
    }
}

/// Takes out what names a person or a device: the tag of a notification, accounts, and most of a Bluetooth
/// address. The last two bytes stay, as in Android's own log, to tell the devices apart.
fn scrub(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let part = |c: char| c.is_alphanumeric() || matches!(c, ':' | '@' | '.' | '_' | '+' | '-' | '%');
    let mut rest = text;
    while !rest.is_empty() {
        let end = rest.find(|c| !part(c)).unwrap_or(rest.len());
        let (word, tail) = rest.split_at(end);
        let inside = |at: usize| at > 0 && at + 1 < word.len();
        if word.find('@').is_some_and(inside) || word.find("%40").is_some_and(inside) {
            out.push_str("<account>");
        } else {
            out.push_str(&mask_addresses(word));
        }
        let gap = tail.find(part).unwrap_or(tail.len());
        out.push_str(&tail[..gap]);
        rest = &tail[gap..];
    }
    cut_tags(&out)
}

fn mask_addresses(word: &str) -> String {
    const LENGTH: usize = 17;
    let is_address = |b: &[u8]| {
        b.iter()
            .enumerate()
            .all(|(i, c)| if i % 3 == 2 { *c == b':' } else { c.is_ascii_hexdigit() })
    };
    let bytes = word.as_bytes();
    let mut out = String::with_capacity(word.len());
    let mut from = 0;
    let mut at = 0;
    while at + LENGTH <= bytes.len() {
        if is_address(&bytes[at..at + LENGTH]) {
            out.push_str(&word[from..at]);
            out.push_str("XX:XX:XX:XX:");
            from = at + 12;
            at += LENGTH;
        } else {
            at += 1;
        }
    }
    out + &word[from..]
}

/// Cuts the id and the tag from the address of a notification. A tag can name a person.
fn cut_tags(text: &str) -> String {
    const KEY: &str = "stream_item";
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(at) = rest.find(KEY) {
        out.push_str(&rest[..at]);
        let tail = &rest[at..];
        let end = tail
            .find(|c: char| c.is_whitespace() || matches!(c, ',' | '"' | ')'))
            .unwrap_or(tail.len());
        let word = tail[..end].replace("%3A", ":");
        let parts: Vec<&str> = word.splitn(4, ':').collect();
        out.push_str(&parts[..parts.len().min(3)].join(":"));
        if parts.len() > 3 {
            out.push_str(":...");
        }
        rest = &tail[end..];
    }
    out + rest
}

impl AppLog {
    fn state(&self) -> MutexGuard<'_, State> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// From now on the lines go to the files in `dir` too.
    pub fn keep_in(&self, dir: &Path) {
        match LogFile::open(dir) {
            Ok(file) => self.state().file = Some(file),
            Err(e) => log::warn!("The log file: {e}"),
        }
    }

    pub fn add(&self, level: LogLevel, text: &str) {
        let error = level == LogLevel::Error;
        if error {
            log::warn!("{text}");
        } else {
            log::info!("{text}");
        }
        self.state().write(if error { 'E' } else { 'I' }, text);
        self.keep(text, error);
    }

    /// A line for the file only.
    pub fn detail(&self, text: &str) {
        self.state().write('D', text);
    }

    /// The last words of a thread that panics. The panic may have come from inside this log.
    pub fn crash(&self, text: &str) {
        if let Ok(mut state) = self.0.try_lock() {
            state.write('E', text);
        }
    }

    /// Keeps a line without writing it to Android's log: a frame would fill that.
    pub fn keep(&self, text: &str, error: bool) {
        let s = now_ms() / 1000 % 86_400;
        let time = format!("{:02}:{:02}:{:02}", s / 3600, s / 60 % 60, s % 60);
        let mut state = self.state();
        if state.lines.len() == LINES {
            state.lines.pop_front();
        }
        state.lines.push_back(Line {
            time,
            text: text.into(),
            error,
        });
    }

    pub fn info(&self, text: &str) {
        self.add(LogLevel::Info, text);
    }

    pub fn error(&self, text: &str) {
        self.add(LogLevel::Error, text);
    }

    pub fn clear(&self) {
        self.state().lines.clear();
    }

    /// The oldest line first.
    pub fn lines(&self) -> Vec<Line> {
        self.state().lines.iter().cloned().collect()
    }

    pub fn function(&self) -> LogFn {
        let log = self.clone();
        Arc::new(move |level, text| log.add(level, text))
    }

    /// Writes one file with `head`, the newest part of the log and `tail`, and returns its path.
    pub fn export(&self, head: &str, tail: &str) -> std::io::Result<PathBuf> {
        let state = self.state();
        let Some(file) = &state.file else {
            return Err(std::io::Error::other("there is no log file"));
        };
        let read = |name| fs::read(file.dir.join(name)).unwrap_or_default();
        let mut log = read("log.1.txt");
        log.extend(read("log.txt"));
        let mut from = log.len().saturating_sub(SENT_BYTES);
        if from > 0 {
            from += log[from..].iter().position(|b| *b == b'\n').map_or(0, |i| i + 1);
        }
        let dir = file.dir.join("sent");
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir)?;
        let name = timestamp(now_ms() as u64)[..19].replace(':', "-");
        let path = dir.join(format!("OpenBridge-log-{name}.txt"));
        let mut out = File::create(&path)?;
        writeln!(out, "{}\n==== log, times in UTC", scrub(head))?;
        out.write_all(&log[from..])?;
        writeln!(out, "\n==== Android's log of this app, local time\n{}", scrub(tail))?;
        Ok(path)
    }
}

impl State {
    fn write(&mut self, kind: char, text: &str) {
        let failed = self.file.as_mut().is_some_and(|f| f.write(kind, text).is_err());
        if failed {
            self.file = None;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_file_survives_a_restart_and_is_sent_whole() {
        let dir = tempfile::tempdir().unwrap();
        let first = AppLog::default();
        first.keep_in(dir.path());
        first.info("before the restart");
        drop(first);
        let log = AppLog::default();
        log.keep_in(dir.path());
        log.detail("only in the file");
        log.error("a failure");
        assert_eq!(log.lines().len(), 1);
        let text = fs::read_to_string(log.export("the phone", "the system").unwrap()).unwrap();
        let at = |part: &str| text.find(part).unwrap_or_else(|| panic!("no {part} in {text}"));
        assert!(at("the phone") < at(" I before the restart"));
        assert!(at(" I before the restart") < at(" D only in the file"));
        assert!(at(" E a failure") < at("the system"));
    }

    #[test]
    fn a_full_file_is_followed_by_a_second_one() {
        let dir = tempfile::tempdir().unwrap();
        let log = AppLog::default();
        log.keep_in(dir.path());
        let long = "x".repeat(200_000);
        (0..24).for_each(|n| log.detail(&format!("{n} {long}")));
        let size = |name| fs::metadata(dir.path().join(name)).unwrap().len();
        assert!(size("log.txt") < FILE_BYTES + 300_000 && size("log.1.txt") < FILE_BYTES + 300_000);
        let sent = fs::read_to_string(log.export("", "").unwrap()).unwrap();
        assert!(sent.len() < SENT_BYTES + 1_000 && sent.contains(" D 23 x"));
    }

    #[test]
    fn the_tag_of_a_notification_stays_out() {
        let line = "sent /bridger/stream_item:0b1d9e00:chat:7:Ann%20B (12 B) and stream_item%3Aa%3Achat%3A8%3ABob";
        assert_eq!(
            scrub(line),
            "sent /bridger/stream_item:0b1d9e00:chat:... (12 B) and stream_item:a:chat:..."
        );
        assert_eq!(scrub("nothing"), "nothing");
    }

    #[test]
    fn accounts_and_whole_addresses_stay_out() {
        let line = "élan ann.b+c@example.com, wear://x/ann%40example.com to AA:BB:CC:DD:52:19 (12:30:05) wear:AA:BB:CC:DD:00:01";
        assert_eq!(
            scrub(line),
            "élan <account>, wear://x/<account> to XX:XX:XX:XX:52:19 (12:30:05) wear:XX:XX:XX:XX:00:01"
        );
    }
}
