//! The app log of this process, for the developer page. Nothing here goes to disk.

use std::collections::VecDeque;
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

use openbridge_transport::{LogFn, LogLevel};

const LINES: usize = 500;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Line {
    /// "20:15:03", UTC as the frame files.
    pub time: String,
    pub text: String,
    pub error: bool,
}

#[derive(Default)]
struct State {
    lines: VecDeque<Line>,
}

#[derive(Clone, Default)]
pub struct AppLog(Arc<Mutex<State>>);

pub fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as i64)
}

impl AppLog {
    pub fn add(&self, level: LogLevel, text: &str) {
        let error = level == LogLevel::Error;
        if error {
            log::warn!("{text}");
        } else {
            log::info!("{text}");
        }
        self.keep(text, error);
    }

    /// Keeps a line without writing it to Android's log: a frame would fill that.
    pub fn keep(&self, text: &str, error: bool) {
        let s = now_ms() / 1000 % 86_400;
        let time = format!("{:02}:{:02}:{:02}", s / 3600, s / 60 % 60, s % 60);
        let mut state = self.0.lock().unwrap();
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
        let mut state = self.0.lock().unwrap();
        state.lines.clear();
    }

    /// The oldest line first.
    pub fn lines(&self) -> Vec<Line> {
        self.0.lock().unwrap().lines.iter().cloned().collect()
    }

    pub fn function(&self) -> LogFn {
        let log = self.clone();
        Arc::new(move |level, text| log.add(level, text))
    }
}
