//! What the log records besides the lines of the features: every call to Android that has to do with the
//! link, with its result and time, and every event, without private content.

use std::sync::Arc;
use std::time::Instant;

use openbridge_transport::Stream;

use crate::applog::AppLog;
use crate::engine::Event;
use crate::platform::{Arg, Platform, Result};

/// The calls that say something about the link. The others are frequent, or hold private content.
const CALLS: [&str; 18] = [
    "startService",
    "stopService",
    "openRfcomm",
    "connectRfcomm",
    "listenRfcomm",
    "accept",
    "close",
    "remoteAddress",
    "isLinked",
    "createBond",
    "fetchServices",
    "startScan",
    "listenForWatch",
    "gattStart",
    "associate",
    "requestNearby",
    "openBluetoothSettings",
    "shareLog",
];

/// The platform with a log of its calls.
pub struct Logged {
    pub inner: Arc<dyn Platform>,
    pub log: AppLog,
}

impl Logged {
    fn call<T>(&self, name: &str, args: &[Arg], show: impl Fn(&T) -> String, run: impl FnOnce() -> Result<T>) -> Result<T> {
        let start = Instant::now();
        let result = run();
        let known = CALLS.contains(&name);
        if known || result.is_err() {
            // An argument of another call can be a text of the user.
            let args = if known { format!("{args:?}") } else { String::new() };
            let outcome = match &result {
                Ok(value) => show(value),
                Err(e) => format!("failed: {e}"),
            };
            self.log
                .detail(&format!("Android {name} {args} {outcome} ({} ms)", start.elapsed().as_millis()));
        }
        result
    }
}

impl Platform for Logged {
    fn act(&self, name: &str, args: &[Arg]) -> Result<()> {
        self.call(name, args, |()| "done".into(), || self.inner.act(name, args))
    }
    fn ask(&self, name: &str, args: &[Arg]) -> Result<bool> {
        self.call(name, args, |v| format!("= {v}"), || self.inner.ask(name, args))
    }
    fn text(&self, name: &str, args: &[Arg]) -> Result<String> {
        self.call(name, args, |v| format!("= {v}"), || self.inner.text(name, args))
    }
    fn number(&self, name: &str, args: &[Arg]) -> Result<i32> {
        self.call(name, args, |v| format!("= {v}"), || self.inner.number(name, args))
    }
    fn bytes(&self, name: &str, args: &[Arg]) -> Result<Option<Vec<u8>>> {
        self.inner.bytes(name, args)
    }
    fn stream(self: Arc<Self>, handle: i32) -> Stream {
        self.inner.clone().stream(handle)
    }
}

/// The line for an event. `None` for those that are frequent, that log a line of their own, or that hold
/// private content.
pub fn describe(event: &Event) -> Option<String> {
    let text = match event {
        Event::ListenerConnected(..) => "the notification listener is connected".into(),
        Event::NotificationPosted(..) | Event::NotificationRemoved(_) | Event::MediaChanged | Event::AudioChanged(_) => return None,
        Event::Playing(..) | Event::Apps(_) | Event::Icons(_) | Event::WatchInfo | Event::HealthChanged => return None,
        // The engine writes a line when it acts on one.
        Event::WatchHeard { .. } => return None,
        Event::Heard { .. } | Event::SetApp(..) | Event::Diagnostic(_) | Event::Gatt(..) => return None,
        Event::SaveIdentity(_) | Event::SaveHandshake(_) | Event::SavePhoneName(_) | Event::Media(_) => return None,
        Event::Session(state) => format!("session {state:?}"),
        other => format!("event {other:?}"),
    };
    Some(text)
}
