//! The watch's internet over Bluetooth.
//!
//! The watch's system (`sysproxy`) dials the phone over RFCOMM and hands it its TCP streams and UDP
//! datagrams. [`relay`] opens the real sockets on the phone's default network, [`protocol`] is the wire
//! format, and [`watchdog`] notices a watch that is connected and never dials.
//! Sources: docs/tethering/dossier.md and the proxy notes in status/.

pub mod protocol;
pub mod relay;
pub mod watchdog;

pub use protocol::NetworkState;
pub use relay::{Event, Peer, Relay};
pub use watchdog::ProxyWatchdog;

/// SDP names and UUIDs the phone listens on. The Galaxy Watch6 dials the legacy one.
pub const FLOW_NAME: &str = "Flow";
pub const FLOW_UUID: &str = "fafbdd20-83f0-4389-addf-917ac9dae5b2";
pub const FLOW15_NAME: &str = "Flow15";
/// Set per companion app: this is the one of Samsung's plugin.
pub const FLOW15_UUID: &str = "e9dc66d5-e94f-4ba5-809d-cc5595eefa71";
