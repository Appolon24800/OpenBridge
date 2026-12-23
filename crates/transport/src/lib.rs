//! The Wear OS data-layer protocol, phone side.

pub mod api;
pub mod assets;
mod channels;
pub mod connection;
pub mod digest;
#[doc(hidden)]
pub mod fakewatch;
pub mod frame;
pub mod pieces;
pub mod proto;
pub mod session;
pub mod tap;
pub mod testkit;

pub use api::*;
pub use connection::{CloseReason, ConnectionConfig, ConnectionEvent, WearConnection};
pub use pieces::{Problem, ProblemKind};
pub use session::{
    ConnectOptions, HandshakeConfig, LinkFactory, NodeIdentity, NodeIdentityStore, ReconnectPolicy, RpcSequence, SeqIdStore, Session,
    SessionConfig, SessionState,
};
pub use tap::{timestamp, CsvDump, Direction, FrameEvent, FrameListener};

/// Locks a mutex, also after a thread panicked with it: a listener's panic must not end the link.
pub(crate) fn lock<T>(mutex: &std::sync::Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}
