//! What the features see of a connection.
//!
//! The features (companion identity, notifications, media, health) are [`Listener`]s in a [`Router`].
//! They talk back through [`Connection`], so their tests run against a recording fake.

use std::sync::Arc;

use crate::proto::{AppKey, Connect, FetchAsset, Request, RootMessage, SetDataItem, SyncStart};

/// Why a send did not reach the link.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Closed;

impl std::fmt::Display for Closed {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("the connection is closed")
    }
}

impl std::error::Error for Closed {}

/// A channel of a connection: its number, and who opened it. Both sides may use the same number.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct ChannelKey {
    pub id: u64,
    /// This phone opened the channel.
    pub ours: bool,
}

/// One data-layer connection with the watch.
///
/// Every `send` is safe from any thread and keeps the order of the calls. It queues the frames for the
/// connection's one writer thread, and waits only while more than 4 MiB or 256 batches are queued.
pub trait Connection: Send + Sync {
    /// Unique in the process. Two connections are the same when their ids are.
    fn id(&self) -> u64;
    fn is_open(&self) -> bool;
    fn local_node_id(&self) -> String;
    /// The watch's node, once its `Connect` arrived.
    fn peer_node_id(&self) -> Option<String>;
    /// The sequence id this connection told the peer for `node` in its `SyncStart`.
    fn advertised_seq_id(&self, node: &str) -> i64;
    fn send(&self, message: RootMessage) -> Result<(), Closed>;
    /// Sends an RPC as `app`. `target` is the peer when `None`. Fills in the request id, the generation
    /// and the fields a stock peer requires, and returns the request as sent.
    fn send_rpc(&self, path: &str, data: &[u8], app: &AppKey, target: Option<&str>) -> Result<Request, Closed>;
    fn send_data_item(&self, item: SetDataItem) -> Result<(), Closed> {
        self.send(RootMessage {
            set_data_item: Some(item),
            ..Default::default()
        })
    }
    /// Announces an asset for `owners` and sends its pieces. Returns its digest.
    fn send_asset(&self, data: &[u8], owners: &[AppKey]) -> Result<String, Closed>;
    /// Closes a channel and tells the peer. The listener is not called back for it, so a feature may hold
    /// its own lock here. Closing a channel that is already closed does nothing.
    fn close_channel(&self, channel: ChannelKey, error_code: i32) -> Result<(), Closed>;
}

pub type Conn = Arc<dyn Connection>;

/// A channel as a listener sees it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ChannelInfo {
    pub key: ChannelKey,
    pub path: String,
    pub package_name: Option<String>,
    pub signature_digest: Option<String>,
}

/// Callbacks of a connection, on its reader thread and in wire order. A callback must not block for
/// long: the next message waits for it. `on_disconnected` runs on the thread that closed the link.
///
/// A callback that returns `bool` answers whether it took the event: the listeners after it in the
/// [`Router`] then do not see it.
#[allow(unused_variables)]
pub trait Listener: Send + Sync {
    /// The peer's `Connect` arrived, and our `Connect` and `SyncStart` are queued.
    fn on_handshake(&self, conn: &Conn, remote: &Connect) {}
    fn on_sync_start(&self, conn: &Conn, sync: &SyncStart) {}
    /// An RPC for this node.
    fn on_rpc(&self, conn: &Conn, request: &Request) -> bool {
        false
    }
    /// Every data item, for every listener.
    fn on_data_item(&self, conn: &Conn, item: &SetDataItem) {}
    fn on_fetch_asset(&self, conn: &Conn, fetch: &FetchAsset) {}
    /// A whole asset of the watch, checked against its digest and acknowledged.
    fn on_asset(&self, conn: &Conn, digest: &str, data: &[u8]) {}
    fn on_channel_opened(&self, conn: &Conn, channel: &ChannelInfo) -> bool {
        false
    }
    /// The data of a channel, for every listener. `last` ends the peer's writing.
    fn on_channel_data(&self, conn: &Conn, channel: &ChannelInfo, data: &[u8], last: bool) {}
    fn on_channel_closed(&self, conn: &Conn, channel: &ChannelInfo) {}
    /// Once per connection.
    ///
    /// [`crate::WearConnection`] calls it on its reader thread too, whoever closed the link, so it comes after
    /// every other callback and never next to one.
    fn on_disconnected(&self, conn: &Conn) {}
}

/// Hands each event to its listeners in order. The order is the order on the wire after a handshake:
/// the companion records go before the notifications, as on a stock phone.
#[derive(Default)]
pub struct Router {
    listeners: Vec<Arc<dyn Listener>>,
}

impl Router {
    pub fn new(listeners: Vec<Arc<dyn Listener>>) -> Self {
        Self { listeners }
    }
}

impl Listener for Router {
    fn on_handshake(&self, conn: &Conn, remote: &Connect) {
        self.listeners.iter().for_each(|l| l.on_handshake(conn, remote));
    }
    fn on_sync_start(&self, conn: &Conn, sync: &SyncStart) {
        self.listeners.iter().for_each(|l| l.on_sync_start(conn, sync));
    }
    fn on_rpc(&self, conn: &Conn, request: &Request) -> bool {
        self.listeners.iter().any(|l| l.on_rpc(conn, request))
    }
    fn on_data_item(&self, conn: &Conn, item: &SetDataItem) {
        self.listeners.iter().for_each(|l| l.on_data_item(conn, item));
    }
    fn on_fetch_asset(&self, conn: &Conn, fetch: &FetchAsset) {
        self.listeners.iter().for_each(|l| l.on_fetch_asset(conn, fetch));
    }
    fn on_asset(&self, conn: &Conn, digest: &str, data: &[u8]) {
        self.listeners.iter().for_each(|l| l.on_asset(conn, digest, data));
    }
    fn on_channel_opened(&self, conn: &Conn, channel: &ChannelInfo) -> bool {
        self.listeners.iter().any(|l| l.on_channel_opened(conn, channel))
    }
    fn on_channel_data(&self, conn: &Conn, channel: &ChannelInfo, data: &[u8], last: bool) {
        self.listeners.iter().for_each(|l| l.on_channel_data(conn, channel, data, last));
    }
    fn on_channel_closed(&self, conn: &Conn, channel: &ChannelInfo) {
        self.listeners.iter().for_each(|l| l.on_channel_closed(conn, channel));
    }
    fn on_disconnected(&self, conn: &Conn) {
        self.listeners.iter().for_each(|l| l.on_disconnected(conn));
    }
}

/// String values that survive a restart. A `put` is on disk when it returns: a sequence id must never
/// be handed out twice after a crash.
pub trait Store: Send + Sync {
    fn get(&self, key: &str) -> Option<String>;
    /// `None` removes the key.
    fn put(&self, key: &str, value: Option<&str>);
}

/// A [`Store`] in memory, for tests and tools.
#[derive(Default)]
pub struct MemoryStore(std::sync::Mutex<std::collections::BTreeMap<String, String>>);

impl Store for MemoryStore {
    fn get(&self, key: &str) -> Option<String> {
        self.0.lock().unwrap().get(key).cloned()
    }
    fn put(&self, key: &str, value: Option<&str>) {
        let mut map = self.0.lock().unwrap();
        match value {
            Some(v) => map.insert(key.into(), v.into()),
            None => map.remove(key),
        };
    }
}

/// A connected byte stream in two halves. Closing `closer` must end a read that is blocked.
pub struct Stream {
    pub reader: Box<dyn std::io::Read + Send>,
    pub writer: Box<dyn std::io::Write + Send>,
    pub closer: Arc<dyn Fn() + Send + Sync>,
}

/// One line for the app log.
pub type LogFn = Arc<dyn Fn(LogLevel, &str) + Send + Sync>;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LogLevel {
    Info,
    Error,
}

/// The apps the records on the wire name. A peer grants access by package name and certificate
/// together, so both must be exact. Sources: docs/samsung/companion-identity.md and
/// docs/health/samsung-health-sync.md.
pub mod apps {
    use crate::proto::AppKey;

    const SAMSUNG_PLATFORM: &str = "9ca5170f381919dfe0446fcdab18b19a143b3163";

    pub fn app(package: &str, digest: &str) -> AppKey {
        AppKey {
            package_name: Some(package.into()),
            signature_digest: Some(digest.into()),
        }
    }
    /// Google Play services, which owns the capability and trust records of a stock phone.
    pub fn gms() -> AppKey {
        app("com.google.android.gms", "38918a453d07199354f8b19af05ec6562ced5788")
    }
    /// The stock Galaxy Watch6 plugin on the phone.
    pub fn plugin() -> AppKey {
        app("com.samsung.wearable.watch6plugin", SAMSUNG_PLATFORM)
    }
    /// Samsung's extension on the watch.
    pub fn watch_extension() -> AppKey {
        app("com.samsung.android.wcs.extension", SAMSUNG_PLATFORM)
    }
    /// Samsung Health on the phone.
    pub fn health_phone() -> AppKey {
        app("com.sec.android.app.shealth", "9741a0f330dc2e8619b76a2597f308c37dbe30a2")
    }
    /// Samsung Health on the watch.
    pub fn health_watch() -> AppKey {
        app("com.samsung.android.wear.shealth", SAMSUNG_PLATFORM)
    }
}
