//! The phone's side of the watch's internet proxy.
//!
//! A session has three threads, whatever the number of its flows. One reads the Bluetooth stream and
//! one writes it, because that stream can only block. The third polls the sockets of all flows and
//! never blocks on anything else, so a slow server holds back neither the watch nor another flow. The
//! first relay had eight threads for everything: the watch's open connections and its DNS flows filled
//! them within minutes, and no reply reached the watch until the Bluetooth link dropped
//! (status/2026-12-13-proxy-intermittent.md).
//!
//! No timer closes a silent session. The watch sends nothing while it is idle and keeps its socket open,
//! so the former two-minute limit took its network down every two minutes
//! (status/2026-11-29-proxy-recycle.md). A lost Bluetooth link ends the stream by itself.

mod output;
mod session;
#[cfg(test)]
mod tests;

use std::collections::HashMap;
use std::io::{self, Read, Write};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use crate::protocol::NetworkState;
use session::Link;

const MAX_SESSIONS: usize = 128;

/// An accepted Bluetooth stream. `Ok(0)` from `reader` means its end, as [`Read`] says.
pub struct Peer {
    pub reader: Box<dyn Read + Send>,
    pub writer: Box<dyn Write + Send>,
    /// Ends a read or a write that is blocked. Called once, from any thread.
    pub closer: Arc<dyn Fn() + Send + Sync>,
}

/// What a relay reports. It comes from the threads of the sessions, and the traffic of a session waits
/// for the callback.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Event {
    SessionAccepted {
        session: u32,
        active: usize,
    },
    SessionRejected {
        reason: String,
    },
    SessionClosed {
        session: u32,
        active: usize,
    },
    /// Payload bytes in both directions, and the total since the relay started.
    BytesRelayed {
        bytes: u64,
        total: u64,
    },
}

/// What differs between the phone and the tests.
#[derive(Clone, Copy)]
struct Limits {
    /// TCP and UDP together, per session.
    flows: usize,
    /// The watch sends each DNS query from a new source port, so flows must expire.
    udp_idle: Duration,
    /// A watch app gives up long before the system's own limit of about two minutes.
    connect: Duration,
}

impl Default for Limits {
    fn default() -> Self {
        Self {
            flows: 128,
            udp_idle: Duration::from_secs(60),
            connect: Duration::from_secs(30),
        }
    }
}

pub struct Relay(Arc<Shared>);

struct Shared {
    limits: Limits,
    network_state: Box<dyn Fn() -> NetworkState + Send + Sync>,
    events: Box<dyn Fn(Event) + Send + Sync>,
    relayed: AtomicU64,
    sessions: Mutex<Sessions>,
}

#[derive(Default)]
struct Sessions {
    closed: bool,
    last_id: u32,
    open: HashMap<u32, Arc<Link>>,
}

impl Relay {
    /// `network_state` is asked on a session's thread each time the watch must be told.
    pub fn new(network_state: impl Fn() -> NetworkState + Send + Sync + 'static, events: impl Fn(Event) + Send + Sync + 'static) -> Self {
        Self::with_limits(Limits::default(), network_state, events)
    }

    fn with_limits(
        limits: Limits,
        network_state: impl Fn() -> NetworkState + Send + Sync + 'static,
        events: impl Fn(Event) + Send + Sync + 'static,
    ) -> Self {
        Self(Arc::new(Shared {
            limits,
            network_state: Box::new(network_state),
            events: Box::new(events),
            relayed: AtomicU64::new(0),
            sessions: Mutex::default(),
        }))
    }

    /// Serves a watch until its stream ends. Returns false, with the stream closed, when it cannot.
    /// A legacy Flow session starts with the phone's network state. Flow15 gets it after its handshake.
    pub fn accept(&self, peer: Peer, legacy_flow: bool) -> bool {
        let Peer { reader, writer, closer } = peer;
        let (session, link, active) = match self.0.register(&closer) {
            Ok(registered) => registered,
            Err(reason) => {
                closer();
                (self.0.events)(Event::SessionRejected { reason });
                return false;
            }
        };
        (self.0.events)(Event::SessionAccepted { session, active });
        let started = session::start(self.0.clone(), session, link.clone(), reader, writer, legacy_flow);
        if started.is_err() {
            link.close();
            self.0.ended(session);
        }
        started.is_ok()
    }

    /// The phone's default network changed. Every session that has told the watch a state tells it the
    /// new one, if it differs. The stock phone does this too: without it, a watch that attached while
    /// the phone had no network keeps believing so.
    pub fn network_changed(&self) {
        self.0.sessions().open.values().for_each(|link| link.network_changed());
    }

    /// Ends every session and refuses new ones. The threads end on their own shortly after.
    pub fn close(&self) {
        let open: Vec<_> = {
            let mut sessions = self.0.sessions();
            sessions.closed = true;
            sessions.open.values().cloned().collect()
        };
        open.iter().for_each(|link| link.close());
    }

    pub fn active_sessions(&self) -> usize {
        self.0.sessions().open.len()
    }

    /// Payload bytes in both directions since the relay started.
    pub fn relayed_bytes(&self) -> u64 {
        self.0.relayed.load(Ordering::Relaxed)
    }
}

impl Drop for Relay {
    fn drop(&mut self) {
        self.close();
    }
}

impl Shared {
    fn sessions(&self) -> MutexGuard<'_, Sessions> {
        self.sessions.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn register(&self, closer: &Arc<dyn Fn() + Send + Sync>) -> Result<(u32, Arc<Link>, usize), String> {
        let mut sessions = self.sessions();
        if sessions.closed {
            return Err("the relay is closed".into());
        }
        if sessions.open.len() >= MAX_SESSIONS {
            return Err("too many sessions".into());
        }
        let link = Link::new(closer.clone()).map_err(|error: io::Error| error.to_string())?;
        let link = Arc::new(link);
        sessions.last_id += 1;
        let id = sessions.last_id;
        sessions.open.insert(id, link.clone());
        Ok((id, link, sessions.open.len()))
    }

    fn ended(&self, session: u32) {
        let active = {
            let mut sessions = self.sessions();
            sessions.open.remove(&session);
            sessions.open.len()
        };
        (self.events)(Event::SessionClosed { session, active });
    }

    fn count(&self, bytes: u64) {
        let total = self.relayed.fetch_add(bytes, Ordering::Relaxed) + bytes;
        (self.events)(Event::BytesRelayed { bytes, total });
    }
}
