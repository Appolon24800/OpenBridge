//! What a companion phone tells the watch, and what the watch tells about itself.
//!
//! Each feature is a [`Listener`](openbridge_transport::Listener) of the connection:
//! [`companion::CompanionAdvertiser`], [`opening::OpeningMessages`], [`alarm::Bridge`],
//! [`notifications::Publisher`], [`control::WatchControl`] and [`watchinfo::WatchObserver`], in that order on
//! the wire.

pub mod alarm;
pub mod bundle;
pub mod companion;
pub mod control;
pub mod notifications;
pub mod opening;
pub mod watchinfo;

use std::sync::Arc;

/// Hands out the next sequence id for the data items of a node: above every id given before and above
/// `floor`. It must be on disk before it returns, because the watch keeps the record with the highest id.
pub type SeqIds = Arc<dyn Fn(&str, i64) -> i64 + Send + Sync>;

/// The time in ms since 1970.
pub type Clock = Arc<dyn Fn() -> i64 + Send + Sync>;

/// The clock of the system.
pub fn system_clock() -> Clock {
    Arc::new(|| {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_millis() as i64)
    })
}

/// A lock that a panic in another thread does not poison: the state here is valid between statements.
fn lock<T>(mutex: &std::sync::Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|e| e.into_inner())
}

#[cfg(test)]
mod testing {
    use super::*;
    use openbridge_transport::{LogFn, Store};
    use std::sync::Mutex;

    /// Sequence ids as the session gives them, kept in `store`.
    pub fn seq_ids(store: Arc<dyn Store>) -> SeqIds {
        Arc::new(move |node, floor| {
            let key = format!("seq_id:{node}");
            let last = store.get(&key).and_then(|v| v.parse().ok()).unwrap_or(0i64);
            let next = last.max(floor) + 1;
            store.put(&key, Some(&next.to_string()));
            next
        })
    }

    /// A log that keeps its lines.
    pub fn log() -> (LogFn, Arc<Mutex<Vec<String>>>) {
        let lines = Arc::new(Mutex::new(Vec::new()));
        let sink = lines.clone();
        (Arc::new(move |_, line| sink.lock().unwrap().push(line.to_string())), lines)
    }

    pub fn hex(bytes: &[u8]) -> String {
        bytes.iter().map(|b| format!("{b:02x}")).collect()
    }
}
