//! The transport against a fake watch, over links in memory.

mod capture;
mod channels;
mod connection;
mod golden;
mod session;

use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

use openbridge_transport::connection::microg_connect;
use openbridge_transport::fakewatch::{link, FakeWatch};
use openbridge_transport::proto::*;
use openbridge_transport::testkit::PHONE;
use openbridge_transport::*;

const PATIENCE: Duration = Duration::from_secs(5);
/// Long enough to see a message that should not come.
const QUIET: Duration = Duration::from_millis(60);

/// What a listener and the owner of a connection heard, as text.
#[derive(Default)]
struct Heard {
    events: Mutex<Vec<String>>,
    changed: Condvar,
}

impl Heard {
    fn add(&self, event: impl Into<String>) {
        self.events.lock().unwrap().push(event.into());
        self.changed.notify_all();
    }

    fn all(&self) -> Vec<String> {
        self.events.lock().unwrap().clone()
    }

    /// Waits until `count` events start with `prefix`, and returns them.
    fn wait(&self, prefix: &str, count: usize) -> Vec<String> {
        let matching = |events: &Vec<String>| -> Vec<String> { events.iter().filter(|e| e.starts_with(prefix)).cloned().collect() };
        let events = self.events.lock().unwrap();
        let (events, _) = self
            .changed
            .wait_timeout_while(events, PATIENCE, |e| matching(e).len() < count)
            .unwrap();
        let found = matching(&events);
        assert!(found.len() >= count, "waited for {count} of {prefix:?}, heard {events:?}");
        found
    }
}

type OnRpc = Box<dyn Fn(&Conn, &Request) + Send + Sync>;

/// Writes down every callback. `on_rpc` runs on an RPC, on the reader thread.
#[derive(Default)]
struct Recorder {
    heard: Arc<Heard>,
    on_rpc: Option<OnRpc>,
}

impl Listener for Recorder {
    fn on_handshake(&self, _: &Conn, remote: &Connect) {
        self.heard.add(format!("handshake {}", remote.id.as_deref().unwrap_or("-")));
    }
    fn on_sync_start(&self, _: &Conn, sync: &SyncStart) {
        self.heard.add(format!("sync {}", sync.version.unwrap_or(-1)));
    }
    fn on_rpc(&self, conn: &Conn, request: &Request) -> bool {
        self.heard.add(format!("rpc {}", request.path.as_deref().unwrap_or("-")));
        if let Some(on_rpc) = &self.on_rpc {
            on_rpc(conn, request);
        }
        true
    }
    fn on_data_item(&self, _: &Conn, item: &SetDataItem) {
        self.heard.add(format!("item {}", item.uri.as_deref().unwrap_or("-")));
    }
    fn on_fetch_asset(&self, _: &Conn, fetch: &FetchAsset) {
        self.heard.add(format!("fetch {}", fetch.asset_name.as_deref().unwrap_or("-")));
    }
    fn on_asset(&self, _: &Conn, digest: &str, data: &[u8]) {
        self.heard.add(format!("asset {digest} {}", data.len()));
    }
    fn on_channel_opened(&self, _: &Conn, channel: &ChannelInfo) -> bool {
        self.heard.add(format!("opened {} {}", channel.key.id, channel.path));
        true
    }
    fn on_channel_data(&self, _: &Conn, channel: &ChannelInfo, data: &[u8], last: bool) {
        self.heard
            .add(format!("data {} {} {last}", channel.path, String::from_utf8_lossy(data)));
    }
    fn on_channel_closed(&self, _: &Conn, channel: &ChannelInfo) {
        self.heard.add(format!("closed {}", channel.path));
    }
    fn on_disconnected(&self, _: &Conn) {
        self.heard.add("disconnected");
    }
}

/// The phone's settings, with what the owner hears written to `heard`. The phone's sequence id is 7 and the
/// watch's is 3.
fn settings(heard: &Arc<Heard>) -> ConnectionConfig {
    let heard = heard.clone();
    ConnectionConfig {
        seq_ids: Arc::new(|node| if node == PHONE { 7 } else { 3 }),
        on_event: Arc::new(move |event| match event {
            ConnectionEvent::Transfer => heard.add("transfer"),
            ConnectionEvent::Handshake(_) => heard.add("established"),
            ConnectionEvent::Problem(p) => heard.add(format!("problem {:?}", p.kind)),
            ConnectionEvent::Closed(reason) => heard.add(format!("end {reason:?}")),
        }),
        ..ConnectionConfig::new(microg_connect(PHONE, "Phone"))
    }
}

struct Pair {
    phone: Arc<WearConnection>,
    watch: FakeWatch,
    heard: Arc<Heard>,
}

impl Pair {
    /// A phone that has sent its hello, or is about to.
    fn start(change: impl FnOnce(&mut ConnectionConfig), on_rpc: Option<OnRpc>) -> Self {
        let heard = Arc::new(Heard::default());
        let (phone, watch) = link();
        let mut config = settings(&heard);
        change(&mut config);
        let listener = Arc::new(Recorder {
            heard: heard.clone(),
            on_rpc,
        });
        let phone = WearConnection::start(phone, config, listener).unwrap();
        Self {
            phone,
            watch: FakeWatch::new(watch),
            heard,
        }
    }

    /// A phone after the handshake.
    fn connected() -> Self {
        Self::connected_with(|_| {}, None)
    }

    fn connected_with(change: impl FnOnce(&mut ConnectionConfig), on_rpc: Option<OnRpc>) -> Self {
        let mut pair = Self::start(change, on_rpc);
        pair.watch.handshake();
        pair.heard.wait("sync", 1);
        pair
    }

    fn end(self) {
        self.phone.close();
        assert!(self.phone.wait_closed(PATIENCE), "the threads did not end");
        let ends = self.heard.all().iter().filter(|e| *e == "disconnected").count();
        assert_eq!(ends, 1);
    }
}

fn example() -> AppKey {
    apps::app("com.example", "sig")
}
