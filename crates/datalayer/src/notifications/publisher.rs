//! Keeps the phone's notifications on the watch, as data items of the bridge.
//!
//! The watch posts one notification for each item under `/bridger/stream_item:` that our node created,
//! updates it when the item changes, and removes it when the item is deleted. It keeps the items across
//! connections. Its `SyncStart` names the newest sequence id it holds of ours: what is newer than that,
//! and every deletion it has not seen, goes out again.

use std::collections::{HashMap, HashSet};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{mpsc, Arc, Mutex};

use openbridge_transport::digest::digest;
use openbridge_transport::proto::{AppKey, Asset, AssetEntry, FetchAsset, Request, SetDataItem, SyncStart};
use openbridge_transport::{apps, Closed, Conn, Listener, LogFn, LogLevel, Store};

use super::content::Image;
use super::paths::{parse_path, path_of_uri};
use super::payload::{action_result, parse_action, ActionRequest};
use super::source::{ACTION_INTENT_PREFIX, CONTENT_INTENT_ID};
use crate::companion::digest_bytes;
use crate::{lock, Clock, SeqIds};

/// Watch to phone: an action tapped on the watch.
pub const RPC_PATH: &str = "/bridger/rpc";
/// Phone to watch: the outcome, which the watch waits five seconds for.
pub const RESULT_PATH: &str = "/bridger/result";

/// Deletions kept for a watch that has not seen them, so the record cannot grow without end.
const MAX_TOMBSTONES: usize = 200;
/// Assets kept to answer a `fetch_asset`.
const MAX_ASSETS_HELD: usize = 256;
/// The third field of all 113 asset entries in the stock capture of 2026-11-27. Its meaning is unknown.
const ASSET_ENTRY_THIRD_FIELD: i32 = 4;

/// One notification ready for the wire.
#[derive(Clone, Debug, PartialEq)]
pub struct Item {
    pub path: String,
    pub payload: Vec<u8>,
    /// The images the payload refers to by index.
    pub assets: Vec<Image>,
    pub targets: Targets,
    /// A ringing alarm. The Alarms switch decides over it, not the switch of the bridge.
    pub alarm: bool,
}

/// What a tap on the watch can start on the phone.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Targets {
    pub content_intent: bool,
    pub actions: Vec<ActionTarget>,
}

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct ActionTarget {
    pub intent: bool,
    /// The action takes a reply.
    pub inputs: bool,
}

/// What the phone does for the watch. Called on the publisher's own thread, one call at a time.
pub trait Host: Send + Sync {
    /// The user dismissed the notification with this system key on the watch.
    fn dismiss(&self, key: &str);
    /// The user tapped an action: its index, or -1 for the content intent. `inputs` are the replies as
    /// (result key, text). Returns whether the phone started it.
    fn run_action(&self, key: &str, index: i32, inputs: &[(String, String)]) -> bool;
}

/// A notification the watch has or should have. `seq` is the id it was sent with, 0 when it must go out.
struct Entry {
    path: String,
    deleted: bool,
    seq: i64,
    /// Unknown after a restart, until the notification listener is back.
    item: Option<Item>,
    /// An alarm, which the switch of the bridge does not touch.
    alarm: bool,
}

#[derive(Default)]
struct State {
    /// In the order they were first posted.
    entries: Vec<Entry>,
    /// The node the entries were loaded for.
    loaded_for: Option<String>,
    /// The text in the store.
    saved: Option<String>,
    targets: HashMap<String, Targets>,
    /// The connection whose `SyncStart` arrived. Items only go out on it.
    synced: Option<Conn>,
    /// The assets sent on that connection by digest, the last used at the end. The watch keeps an asset,
    /// so each goes once per connection, and the watch asks again for one it lost.
    assets: Vec<(String, Image)>,
}

impl State {
    fn entry(&mut self, path: &str) -> Option<&mut Entry> {
        self.entries.iter_mut().find(|e| e.path == path)
    }

    fn put(&mut self, item: Item) {
        self.targets.insert(item.path.clone(), item.targets.clone());
        match self.entry(&item.path) {
            Some(entry) => {
                if entry.deleted || entry.item.as_ref() != Some(&item) {
                    entry.seq = 0;
                }
                entry.deleted = false;
                entry.alarm = item.alarm;
                entry.item = Some(item);
            }
            None => {
                let alarm = item.alarm;
                self.entries.push(Entry {
                    path: item.path.clone(),
                    deleted: false,
                    seq: 0,
                    item: Some(item),
                    alarm,
                })
            }
        }
    }

    /// The asset with this digest, now the last used.
    fn held(&mut self, digest: &str) -> Option<Image> {
        let index = self.assets.iter().position(|(d, _)| d == digest)?;
        let asset = self.assets.remove(index);
        self.assets.push(asset.clone());
        Some(asset.1)
    }

    /// The entry of an image in its item. An image the watch did not get on this connection joins `new`.
    fn asset(&mut self, index: usize, image: &Image, new: &mut Vec<Image>) -> AssetEntry {
        let digest = digest(image);
        if self.held(&digest).is_none() {
            new.push(image.clone());
            self.assets.push((digest.clone(), image.clone()));
            if self.assets.len() > MAX_ASSETS_HELD {
                self.assets.remove(0);
            }
        }
        AssetEntry {
            key: Some(index.to_string()),
            value: Some(Asset { digest: Some(digest) }),
            unknown3: Some(ASSET_ENTRY_THIRD_FIELD),
        }
    }
}

/// A record on its way to the watch.
struct Record {
    conn: Conn,
    path: String,
    /// The images the watch does not have yet.
    new_images: Vec<Image>,
    item: SetDataItem,
}

impl Record {
    /// The images first: the watch finds an asset of the item by its digest.
    fn send(&self) -> Result<(), Closed> {
        for image in &self.new_images {
            self.conn.send_asset(image, &asset_owners())?;
        }
        self.conn.send_data_item(self.item.clone())
    }
}

type Job = Box<dyn FnOnce() + Send>;

pub struct Publisher {
    host: Arc<dyn Host>,
    node: Box<dyn Fn() -> String + Send + Sync>,
    seq_ids: SeqIds,
    /// Remembers what was sent, under the key and in the format of the Kotlin app: `bridger:<node>`, one
    /// line `L|D <tab> seq <tab> path` for each entry.
    store: Arc<dyn Store>,
    clock: Clock,
    log: LogFn,
    state: Mutex<State>,
    /// Held while records go out, so that they keep their order. Taken before `state`.
    sending: Mutex<()>,
    jobs: Mutex<mpsc::Sender<Job>>,
}

impl Publisher {
    pub fn new(
        host: Arc<dyn Host>,
        node: impl Fn() -> String + Send + Sync + 'static,
        seq_ids: SeqIds,
        store: Arc<dyn Store>,
        clock: Clock,
        log: LogFn,
    ) -> Arc<Self> {
        let (jobs, queue) = mpsc::channel::<Job>();
        // The thread ends with the publisher, which holds the only sender.
        std::thread::Builder::new()
            .name("bridger-actions".into())
            .spawn(move || queue.into_iter().for_each(|job| job()))
            .expect("the system can start a thread");
        let (state, sending, jobs) = (Mutex::default(), Mutex::default(), Mutex::new(jobs));
        Arc::new(Self {
            host,
            node: Box::new(node),
            seq_ids,
            store,
            clock,
            log,
            state,
            sending,
            jobs,
        })
    }

    /// The notification listener is connected, or the switches changed. `items` are all notifications to
    /// bridge: what was bridged and is not among them is removed on the watch.
    pub fn listener_ready(&self, items: Vec<Item>) {
        let mut state = self.loaded();
        let live: HashSet<&str> = items.iter().map(|i| i.path.as_str()).collect();
        state.targets.retain(|path, _| live.contains(path.as_str()));
        for entry in state.entries.iter_mut().filter(|e| !e.deleted && !live.contains(e.path.as_str())) {
            remove(entry);
        }
        items.into_iter().for_each(|item| state.put(item));
        drop(state);
        self.flush();
    }

    /// A notification was posted or updated.
    pub fn posted(&self, item: Item) {
        let mut state = self.loaded();
        state.put(item);
        drop(state);
        self.flush();
    }

    /// A notification was removed on the phone, or is no longer bridged.
    pub fn removed(&self, path: &str) {
        let mut state = self.loaded();
        state.targets.remove(path);
        if let Some(entry) = state.entry(path).filter(|e| !e.deleted) {
            remove(entry);
            drop(state);
            self.flush();
        }
    }

    /// Forgets every notification without touching the watch. The alarms stay: the switch of the bridge
    /// does not decide over them.
    pub fn clear(&self) {
        let mut state = self.loaded();
        state.entries.retain(|e| e.alarm);
        self.persist(&mut state);
    }

    /// The alarms that ring now, and only they: an alarm that is not among `items` goes from the watch,
    /// and nothing else moves. For the switch of the bridge that is off.
    pub fn alarms_ready(&self, items: Vec<Item>) {
        let mut state = self.loaded();
        let live: HashSet<&str> = items.iter().map(|i| i.path.as_str()).collect();
        let alarms: Vec<String> = state.entries.iter().filter(|e| e.alarm).map(|e| e.path.clone()).collect();
        state
            .targets
            .retain(|path, _| live.contains(path.as_str()) || !alarms.contains(path));
        for entry in state
            .entries
            .iter_mut()
            .filter(|e| e.alarm && !e.deleted && !live.contains(e.path.as_str()))
        {
            remove(entry);
        }
        items.into_iter().for_each(|item| state.put(item));
        drop(state);
        self.flush();
    }

    /// Runs `send` while no record of this publisher is on its way out. The alarm module writes records
    /// with ids of the same counter from another thread, and the watch drops an id lower than the last
    /// it saw.
    pub fn in_order(&self, send: impl FnOnce()) {
        let _sending = lock(&self.sending);
        send();
    }

    /// The state, with the entries of the current node.
    fn loaded(&self) -> std::sync::MutexGuard<'_, State> {
        let node = (self.node)();
        let mut state = lock(&self.state);
        if state.loaded_for.as_ref() != Some(&node) {
            state.saved = self.store.get(&record_key(&node));
            state.entries = state.saved.iter().flat_map(|s| s.lines()).filter_map(parse_line).collect();
            state.loaded_for = Some(node);
        }
        state
    }

    fn persist(&self, state: &mut State) {
        let tombstones = state.entries.iter().filter(|e| e.deleted).count();
        let mut excess = tombstones.saturating_sub(MAX_TOMBSTONES);
        state.entries.retain(|e| {
            let drop = e.deleted && excess > 0;
            excess -= usize::from(drop);
            !drop
        });
        let line = |e: &Entry| {
            format!(
                "{}\t{}\t{}{}",
                if e.deleted { 'D' } else { 'L' },
                e.seq,
                e.path,
                if e.alarm { "\tA" } else { "" }
            )
        };
        let text = state.entries.iter().map(line).collect::<Vec<_>>().join("\n");
        if let Some(node) = state.loaded_for.as_ref().filter(|_| state.saved.as_ref() != Some(&text)) {
            self.store.put(&record_key(node), Some(&text));
            state.saved = Some(text);
        }
    }

    /// Sends every record that is waiting, when the watch is ready for them. The state stays unlocked
    /// during a send, which may wait for room: the reader thread needs the state, and the watch may only
    /// read again once we have read what it sent.
    fn flush(&self) {
        let _sending = lock(&self.sending);
        if lock(&self.state).synced.is_none() {
            return;
        }
        while let Some(record) = self.next_record() {
            let path = &record.path;
            if record.send().is_err() {
                // It goes out on the next connection, unless it changed meanwhile and waits already.
                if let Some(entry) = lock(&self.state).entry(path).filter(|e| Some(e.seq) == record.item.seq_id) {
                    entry.seq = 0;
                }
                break;
            }
            self.info(&if record.item.deleted() {
                format!("Notification removed on the watch: {path}")
            } else {
                let (bytes, assets) = (record.item.data().len(), record.item.assets.len());
                format!(
                    "Notification sent to the watch: {path} ({bytes} bytes, {assets} assets, seq {})",
                    record.item.seq_id()
                )
            });
        }
        self.persist(&mut self.loaded());
    }

    /// Takes the first record that is waiting, which then counts as sent.
    fn next_record(&self) -> Option<Record> {
        let mut state = lock(&self.state);
        let conn = state.synced.clone().filter(|c| c.is_open())?;
        let node = conn.local_node_id();
        let entry = state.entries.iter_mut().find(|e| e.seq == 0 && (e.deleted || e.item.is_some()))?;
        entry.seq = (self.seq_ids)(&node, conn.advertised_seq_id(&node));
        let (path, seq, deleted) = (entry.path.clone(), entry.seq, entry.deleted);
        let (payload, images) = entry
            .item
            .as_ref()
            .map(|i| (i.payload.clone(), i.assets.clone()))
            .unwrap_or_default();
        let mut new_images = Vec::new();
        let assets = images
            .iter()
            .enumerate()
            .map(|(i, image)| state.asset(i, image, &mut new_images))
            .collect();
        let owner = apps::plugin();
        let item = SetDataItem {
            package_name: owner.package_name,
            uri: Some(format!("wear://{node}{path}")),
            data: Some(payload),
            seq_id: Some(seq),
            deleted: Some(deleted),
            source: Some(node),
            assets,
            signature_digest: owner.signature_digest,
            last_modified: Some((self.clock)()),
            ..Default::default()
        };
        Some(Record {
            conn,
            path,
            new_images,
            item,
        })
    }

    fn info(&self, line: &str) {
        (self.log)(LogLevel::Info, line);
    }

    fn run(&self, job: impl FnOnce() + Send + 'static) {
        // The thread only ends with the publisher.
        let _ = lock(&self.jobs).send(Box::new(job));
    }
}

fn record_key(node: &str) -> String {
    format!("bridger:{node}")
}

/// `L|D <tab> seq <tab> path [<tab> A]`. The last column marks an alarm; lines of versions before 0.4.5
/// have none.
fn parse_line(line: &str) -> Option<Entry> {
    let columns: Vec<_> = line.split('\t').collect();
    let [kind @ ("L" | "D"), seq, path, alarm @ ("A" | "")] = columns[..] else {
        let [kind @ ("L" | "D"), seq, path] = columns[..] else {
            return None;
        };
        return Some(Entry {
            path: path.into(),
            deleted: kind == "D",
            seq: seq.parse().ok()?,
            item: None,
            alarm: false,
        });
    };
    Some(Entry {
        path: path.into(),
        deleted: kind == "D",
        seq: seq.parse().ok()?,
        item: None,
        alarm: alarm == "A",
    })
}

fn remove(entry: &mut Entry) {
    entry.deleted = true;
    entry.item = None;
    entry.seq = 0;
}

/// The apps on every asset. Play services on the watch lets an app open an asset only when the app's key
/// is on it, and the watch's extension reads the items (docs/samsung/notification-bridge.md, section 11).
fn asset_owners() -> Vec<AppKey> {
    vec![apps::plugin(), apps::watch_extension()]
}

/// What to run for a request: the notification's key and the index of the action, or why there is nothing.
fn resolve(request: &ActionRequest, targets: Option<&Targets>) -> Result<(String, i32), String> {
    let path = &request.path;
    let targets = targets.ok_or_else(|| format!("an action on {path}, which is not on the phone"))?;
    let key = request
        .item
        .as_ref()
        .and_then(|i| i.key.clone())
        .ok_or_else(|| format!("{path}, which has no key"))?;
    if request.intent_id.as_deref() == Some(CONTENT_INTENT_ID) {
        return if targets.content_intent {
            Ok((key, -1))
        } else {
            Err(format!("{path}, which opens nothing"))
        };
    }
    let index = request.index;
    let action = usize::try_from(index)
        .ok()
        .and_then(|i| targets.actions.get(i))
        .filter(|_| !request.is_wearable);
    match action {
        Some(a) if a.intent && (a.inputs || request.inputs.is_empty()) => Ok((key, index)),
        Some(_) => Err(format!("action {ACTION_INTENT_PREFIX}{index} of {path}, which cannot run")),
        None => Err(format!("action {index} of {path}, which does not exist")),
    }
}

impl Listener for Publisher {
    fn on_sync_start(&self, conn: &Conn, sync: &SyncStart) {
        let mut state = self.loaded();
        let node = conn.local_node_id();
        let known = sync.sync_table.iter().find(|e| e.key() == node).map_or(0, |e| e.value());
        // The watch has the records up to `known`. A deletion has done its job once it is there.
        let has = |e: &Entry| (1..=known).contains(&e.seq);
        state.entries.retain(|e| !(e.deleted && has(e)));
        state.entries.iter_mut().filter(|e| !has(e)).for_each(|e| e.seq = 0);
        if state.synced.as_ref().map(|c| c.id()) != Some(conn.id()) {
            state.assets.clear();
        }
        state.synced = Some(conn.clone());
        drop(state);
        self.flush();
    }

    fn on_disconnected(&self, conn: &Conn) {
        let mut state = lock(&self.state);
        if state.synced.as_ref().is_some_and(|c| c.id() == conn.id()) {
            state.synced = None;
            state.assets.clear();
        }
    }

    /// The watch lacks an asset, or asks for an app that was not on it: it goes again for that app too.
    fn on_fetch_asset(&self, conn: &Conn, fetch: &FetchAsset) {
        let mut state = lock(&self.state);
        let synced = state.synced.as_ref().is_some_and(|c| c.id() == conn.id());
        let held = if synced { state.held(fetch.asset_name()) } else { None };
        drop(state);
        let Some(image) = held else {
            return self.info(&format!(
                "The watch asked for asset {}, which is not of a notification",
                fetch.asset_name()
            ));
        };
        let mut owners = asset_owners();
        let requester = apps::app(fetch.package_name(), fetch.signature_digest());
        if !fetch.package_name().is_empty() && digest_bytes(&requester).is_some() && !owners.contains(&requester) {
            owners.push(requester);
        }
        // A closed connection has no use for the asset.
        let _ = conn.send_asset(&image, &owners);
    }

    /// The watch deletes the item of a notification that the user dismissed there.
    fn on_data_item(&self, conn: &Conn, item: &SetDataItem) {
        if !item.deleted() {
            return;
        }
        let Some(path) = path_of_uri(item.uri()) else { return };
        let Some(parsed) = parse_path(&path).filter(|p| p.node == conn.local_node_id()) else {
            return;
        };
        let mut state = self.loaded();
        let Some(index) = state.entries.iter().position(|e| e.path == path) else {
            return;
        };
        let entry = state.entries.remove(index);
        self.persist(&mut state);
        drop(state);
        // Our own deletions come back too, and are not dismissals.
        if entry.deleted {
            return;
        }
        match parsed.key {
            Some(key) => {
                let host = self.host.clone();
                self.run(move || {
                    let _ = catch_unwind(AssertUnwindSafe(|| host.dismiss(&key)));
                });
            }
            None => self.info(&format!("The watch dismissed {path}, which has no key")),
        }
    }

    fn on_rpc(&self, conn: &Conn, request: &Request) -> bool {
        if request.path() != RPC_PATH {
            return false;
        }
        let Some(action) = parse_action(request.raw_data()) else {
            self.info(&format!("Ignoring {RPC_PATH}: not a bridged action"));
            return true;
        };
        let target = resolve(&action, lock(&self.state).targets.get(&action.path));
        if let Err(what) = &target {
            self.info(&format!("The watch asked for {what}"));
        }
        let (host, conn, source) = (self.host.clone(), conn.clone(), request.source_node_id.clone());
        self.run(move || {
            // A panic in the host counts as a failed action. The next ones still run.
            let done = target
                .is_ok_and(|(key, index)| catch_unwind(AssertUnwindSafe(|| host.run_action(&key, index, &action.inputs))).unwrap_or(false));
            let result = action_result(action.invocation_id.as_deref(), done);
            // Without a connection there is nobody to tell.
            let _ = conn.send_rpc(RESULT_PATH, &result, &apps::plugin(), source.as_deref());
        });
        true
    }
}

#[cfg(test)]
mod tests {
    use super::super::paths::item_path;
    use super::*;
    use crate::bundle::{Read, Writer};
    use crate::testing::{log, seq_ids};
    use openbridge_transport::proto::{DataBundle, SyncTableEntry};
    use openbridge_transport::testkit::{rpc, FakeConnection, PHONE, WATCH};
    use openbridge_transport::MemoryStore;
    use prost::Message;
    use std::time::Duration;

    const RECORD: &str = "bridger:a1b2c3d4";

    /// Sends what it is asked to a channel, so a test waits for it without polling.
    struct FakeHost(Mutex<mpsc::Sender<String>>);

    impl Host for FakeHost {
        fn dismiss(&self, key: &str) {
            self.0.lock().unwrap().send(format!("dismiss {key}")).unwrap();
        }
        fn run_action(&self, key: &str, index: i32, inputs: &[(String, String)]) -> bool {
            self.0.lock().unwrap().send(format!("run {key} {index} {inputs:?}")).unwrap();
            assert!(index != 1, "the host fails");
            true
        }
    }

    struct Phone {
        publisher: Arc<Publisher>,
        host: mpsc::Receiver<String>,
        lines: Arc<Mutex<Vec<String>>>,
    }

    /// A start of the app on what `store` remembers.
    fn start(store: &Arc<MemoryStore>) -> Phone {
        let (sender, host) = mpsc::channel();
        let (log, lines) = log();
        let host_impl = Arc::new(FakeHost(Mutex::new(sender)));
        let seq = seq_ids(store.clone());
        let publisher = Publisher::new(host_impl, || PHONE.into(), seq, store.clone(), Arc::new(|| 77), log);
        Phone { publisher, host, lines }
    }

    impl Phone {
        /// Runs the jobs that are queued now.
        fn settle(&self) {
            let (done, wait) = mpsc::channel();
            self.publisher.run(move || done.send(()).unwrap());
            wait.recv_timeout(Duration::from_secs(5)).unwrap();
        }
        /// The watch connects and holds our records up to `known`.
        fn connect(&self, known: i64) -> Arc<FakeConnection> {
            let conn = FakeConnection::new();
            self.sync(&conn, known);
            conn
        }
        fn sync(&self, conn: &Arc<FakeConnection>, known: i64) {
            let table = vec![SyncTableEntry {
                key: Some(PHONE.into()),
                value: Some(known),
            }];
            self.publisher.on_sync_start(
                &conn.conn(),
                &SyncStart {
                    sync_table: table,
                    ..Default::default()
                },
            );
        }
    }

    fn path(key: &str) -> String {
        item_path(PHONE, "org.example", 1, None, Some(key))
    }

    fn item(key: &str) -> Item {
        let payload = format!("payload-{key}").into_bytes();
        Item {
            path: path(key),
            payload,
            assets: vec![],
            targets: Targets::default(),
            alarm: false,
        }
    }

    fn seqs(conn: &FakeConnection) -> Vec<i64> {
        conn.items().iter().map(|i| i.seq_id()).collect()
    }

    #[test]
    fn items_go_out_after_the_watch_starts_its_sync_and_are_removed() {
        let store = Arc::new(MemoryStore::default());
        let phone = start(&store);
        phone.publisher.posted(item("a"));
        let conn = phone.connect(0);
        let first = conn.items().remove(0);
        assert_eq!(first.uri(), format!("wear://{PHONE}{}", path("a")));
        assert_eq!(first.source(), PHONE);
        assert_eq!(first.package_name(), "com.samsung.wearable.watch6plugin");
        assert_eq!(first.signature_digest, apps::plugin().signature_digest);
        assert_eq!((first.seq_id(), first.deleted, first.last_modified()), (1, Some(false), 77));
        assert_eq!(first.data(), b"payload-a");

        // The same notification again sends nothing. A change does.
        phone.publisher.posted(item("a"));
        phone.publisher.posted(Item {
            payload: b"changed".into(),
            ..item("a")
        });
        assert_eq!(seqs(&conn), [1, 2]);
        assert_eq!(conn.items()[1].data(), b"changed");

        phone.publisher.removed(&path("a"));
        let removed = conn.items().remove(2);
        assert_eq!((removed.seq_id(), removed.deleted, removed.data()), (3, Some(true), &[][..]));
        assert_eq!(removed.uri, first.uri);
        assert_eq!(store.get(RECORD), Some(format!("D\t3\t{}", path("a"))));

        phone.publisher.removed(&path("a"));
        phone.publisher.removed(&path("never sent"));
        assert_eq!(conn.items().len(), 3);

        phone.publisher.posted(item("a"));
        assert_eq!(seqs(&conn), [1, 2, 3, 4], "posted again after its removal");
    }

    #[test]
    fn after_a_restart_only_what_the_watch_lacks_is_sent() {
        let store = Arc::new(MemoryStore::default());
        let phone = start(&store);
        let conn = phone.connect(0);
        phone.publisher.listener_ready(vec![item("a"), item("b")]);
        phone.publisher.removed(&path("b"));
        assert_eq!(seqs(&conn), [1, 2, 3]);
        assert_eq!(store.get(RECORD), Some(format!("L\t1\t{}\nD\t3\t{}", path("a"), path("b"))));

        // The watch has the deletion. The live item goes again, because its payload was not kept.
        let phone = start(&store);
        let conn = phone.connect(3);
        phone.publisher.listener_ready(vec![item("a")]);
        assert_eq!(seqs(&conn), [4]);
        assert_eq!(conn.items()[0].deleted, Some(false));
        assert_eq!(store.get(RECORD), Some(format!("L\t4\t{}", path("a"))));

        // The watch lost the item. It goes out once the listener has it.
        let phone = start(&store);
        let conn = phone.connect(2);
        assert!(conn.items().is_empty());
        phone.publisher.listener_ready(vec![item("a")]);
        assert_eq!(seqs(&conn), [5]);

        // A reconnect of the same process: nothing when the watch has it all, everything when it does not.
        assert!(phone.connect(5).items().is_empty());
        assert_eq!(seqs(&phone.connect(0)), [6]);
    }

    #[test]
    fn a_notification_removed_while_the_app_was_away_is_removed_on_the_watch() {
        let store = Arc::new(MemoryStore::default());
        store.put(
            RECORD,
            Some(&format!("L\t10\t{}\nbroken\nX\t1\tp\nL\t11\t{}", path("gone"), path("kept"))),
        );
        store.put("seq_id:a1b2c3d4", Some("11"));
        let phone = start(&store);
        let conn = phone.connect(11);
        phone.publisher.listener_ready(vec![item("kept")]);
        let items = conn.items();
        assert_eq!(
            (items[0].uri(), items[0].deleted),
            (&*format!("wear://{PHONE}{}", path("gone")), Some(true))
        );
        assert_eq!(seqs(&conn), [12, 13]);
        // The deletion stays until a SyncStart shows that the watch has it.
        assert_eq!(store.get(RECORD), Some(format!("D\t12\t{}\nL\t13\t{}", path("gone"), path("kept"))));
        phone.connect(13);
        assert_eq!(store.get(RECORD), Some(format!("L\t13\t{}", path("kept"))));
    }

    #[test]
    fn a_removal_without_a_connection_goes_out_on_the_next_one() {
        let store = Arc::new(MemoryStore::default());
        let phone = start(&store);
        let conn = phone.connect(0);
        phone.publisher.posted(item("a"));
        phone.publisher.on_disconnected(&conn.conn());
        phone.publisher.removed(&path("a"));
        assert_eq!(conn.items().len(), 1);
        let next = phone.connect(1);
        assert_eq!(next.items()[0].deleted, Some(true));
    }

    #[test]
    fn an_item_that_met_a_closed_link_goes_out_again() {
        let phone = start(&Arc::new(MemoryStore::default()));
        let conn = phone.connect(0);
        conn.close();
        phone.publisher.posted(item("a"));
        assert_eq!(phone.connect(0).items().len(), 1);
    }

    #[test]
    fn only_the_newest_deletions_are_kept() {
        let store = Arc::new(MemoryStore::default());
        let phone = start(&store);
        phone.connect(0);
        for i in 0..MAX_TOMBSTONES + 5 {
            phone.publisher.posted(item(&i.to_string()));
            phone.publisher.removed(&path(&i.to_string()));
        }
        let record = store.get(RECORD).unwrap();
        assert_eq!(record.lines().count(), MAX_TOMBSTONES);
        assert!(record.lines().next().unwrap().ends_with(&path("5")));
    }

    #[test]
    fn forgetting_everything_leaves_the_watch_alone() {
        let store = Arc::new(MemoryStore::default());
        let phone = start(&store);
        let conn = phone.connect(0);
        phone.publisher.posted(item("a"));
        phone.publisher.clear();
        assert_eq!(conn.items().len(), 1);
        assert_eq!(store.get(RECORD).as_deref(), Some(""));
    }

    fn alarm(key: &str) -> Item {
        Item { alarm: true, ..item(key) }
    }

    #[test]
    fn a_record_sent_in_order_takes_its_id_between_two_notifications() {
        let store = Arc::new(MemoryStore::default());
        let phone = start(&store);
        let conn = phone.connect(0);
        let seq = seq_ids(store);
        // What the alarm module writes from another thread: an id of the same counter, on the same link.
        let record = |conn: &Arc<FakeConnection>| {
            let link = conn.conn();
            let floor = link.advertised_seq_id(PHONE);
            let item = crate::alarm::record(PHONE, "/c_alarm/noti_map", Vec::new(), seq(PHONE, floor), 0);
            link.send_data_item(item).unwrap();
        };
        phone.publisher.posted(item("a"));
        phone.publisher.in_order(|| record(&conn));
        phone.publisher.posted(item("b"));
        assert_eq!(seqs(&conn), [1, 2, 3]);
        assert!(conn.items()[1].uri().ends_with("/c_alarm/noti_map"));
    }

    #[test]
    fn forgetting_everything_keeps_the_alarms() {
        let store = Arc::new(MemoryStore::default());
        let phone = start(&store);
        let conn = phone.connect(0);
        phone.publisher.posted(item("a"));
        phone.publisher.posted(alarm("alarm"));
        phone.publisher.clear();
        assert_eq!(
            store.get(RECORD),
            Some(format!("L\t2\t{}\tA", path("alarm"))),
            "the alarm alone stays, marked"
        );
        assert_eq!(conn.items().len(), 2, "nothing is removed on the watch");

        // After a restart it is still an alarm: the switch of the bridge does not touch it, and the
        // list of the alarms alone takes it from the watch.
        let phone = start(&store);
        let conn = phone.connect(2);
        phone.publisher.clear();
        assert!(conn.items().is_empty());
        phone.publisher.alarms_ready(vec![]);
        let items = conn.items();
        assert_eq!(
            (items.len(), items[0].deleted(), items[0].uri()),
            (1, true, &*format!("wear://{PHONE}{}", path("alarm")))
        );
        assert_eq!(store.get(RECORD), Some(format!("D\t3\t{}\tA", path("alarm"))));
    }

    #[test]
    fn with_the_bridge_off_the_alarms_alone_follow_the_phone() {
        let phone = start(&Arc::new(MemoryStore::default()));
        let conn = phone.connect(0);
        phone.publisher.posted(item("kept"));
        phone.publisher.alarms_ready(vec![alarm("alarm")]);
        assert_eq!(seqs(&conn), [1, 2]);
        // The same list again sends nothing.
        phone.publisher.alarms_ready(vec![alarm("alarm")]);
        assert_eq!(conn.items().len(), 2);
        // The alarm ended: its card goes, the other notification stays.
        phone.publisher.alarms_ready(vec![]);
        let items = conn.items();
        assert_eq!((items.len(), items[2].deleted()), (3, true));
        assert!(items[2].uri().ends_with(&path("alarm")));
        // A normal notification that ended is not the business of this call.
        phone.publisher.alarms_ready(vec![alarm("alarm")]);
        assert_eq!(
            (conn.items().len(), conn.items()[3].deleted()),
            (4, false),
            "the card again, and the other one untouched"
        );
        assert!(conn.items()[3].uri().ends_with(&path("alarm")));
    }

    fn deletion(uri: String) -> SetDataItem {
        SetDataItem {
            uri: Some(uri),
            deleted: Some(true),
            seq_id: Some(500),
            ..Default::default()
        }
    }

    #[test]
    fn a_deletion_from_the_watch_dismisses_the_notification() {
        let phone = start(&Arc::new(MemoryStore::default()));
        let conn = phone.connect(0);
        phone.publisher.posted(item("a"));
        phone.publisher.posted(item("b"));
        phone.publisher.removed(&path("b"));
        let from_watch = |uri| phone.publisher.on_data_item(&conn.conn(), &deletion(uri));

        from_watch("wear://b289a3f5/bridger/stream_item:b289a3f5:org.example:1:null_tag:k".into());
        from_watch(format!("wear://{PHONE}{}", path("b")));
        // The watch spells the path as it stores it, with every colon as %3A.
        from_watch(format!("wear://{PHONE}{}", path("a").replace(':', "%3A")));
        phone.settle();
        assert_eq!(
            phone.host.try_iter().collect::<Vec<_>>(),
            ["dismiss a"],
            "not another phone's, not our deletion"
        );

        let sent = conn.items().len();
        phone.publisher.removed(&path("a"));
        assert_eq!(conn.items().len(), sent, "the item is forgotten");
    }

    #[test]
    fn an_image_goes_before_its_item_once_and_again_when_the_watch_asks() {
        let phone = start(&Arc::new(MemoryStore::default()));
        let conn = phone.connect(0);
        let (logo, dot): (Image, Image) = (Image::from([1, 2, 3]), Image::from([9]));
        phone.publisher.posted(Item {
            assets: vec![logo.clone(), dot.clone()],
            ..item("a")
        });
        let owners = asset_owners();
        assert_eq!(
            *conn.assets.lock().unwrap(),
            [(logo.to_vec(), owners.clone()), (dot.to_vec(), owners.clone())],
            "for the plugin and the extension that reads them"
        );
        let entries = &conn.items()[0].assets;
        let entry = |e: &AssetEntry| (e.key().to_string(), e.value.as_ref().unwrap().digest().to_string(), e.unknown3());
        assert_eq!(
            entries.iter().map(entry).collect::<Vec<_>>(),
            [("0".into(), digest(&logo), 4), ("1".into(), digest(&dot), 4)]
        );

        phone.publisher.posted(Item {
            assets: vec![logo.clone()],
            ..item("b")
        });
        assert_eq!(conn.assets.lock().unwrap().len(), 2, "the watch keeps an image");
        assert_eq!(entry(&conn.items()[1].assets[0]).1, digest(&logo));

        let fetch = |name: String, package: &str, key: String| {
            let fetch = FetchAsset {
                asset_name: Some(name),
                package_name: Some(package.into()),
                signature_digest: Some(key),
                ..Default::default()
            };
            phone.publisher.on_fetch_asset(&conn.conn(), &fetch);
        };
        fetch(digest(&dot), "com.other.reader", "a".repeat(40));
        let again = conn.assets.lock().unwrap().last().cloned().unwrap();
        assert_eq!(
            again,
            (
                dot.to_vec(),
                [owners.clone(), vec![apps::app("com.other.reader", &"a".repeat(40))]].concat()
            )
        );
        fetch(digest(&dot), "com.other.reader", "not a digest".into());
        assert_eq!(conn.assets.lock().unwrap().last().unwrap().1, owners);

        fetch(digest(&[7]), "com.other.reader", "a".repeat(40));
        assert_eq!(conn.assets.lock().unwrap().len(), 4);
        assert!(phone.lines.lock().unwrap().last().unwrap().contains(&digest(&[7])));

        // Another connection may be another watch: the image goes again.
        assert_eq!(phone.connect(0).assets.lock().unwrap().len(), 2);
    }

    fn action(path: &str, intent: &str, index: i32, reply: Option<&str>) -> Request {
        let reply = reply.map(|r| {
            Writer::new()
                .bundle("reply", Writer::new().string("string_result", r).build())
                .build()
        });
        let body = Writer::new()
            .string("rpc_command", "bridged_action")
            .string("remote_stream_item_id", path)
            .int("action_index", index)
            .string("intent_id", intent)
            .string("com.google.android.clockwork.actions.RpcWithCallback.invocation_id", "1f")
            .bundle("remote_input_results", reply);
        rpc(RPC_PATH, &body.encode())
    }

    #[test]
    fn an_action_runs_on_the_phone_and_is_answered() {
        let phone = start(&Arc::new(MemoryStore::default()));
        let conn = phone.connect(0);
        let can = |inputs| ActionTarget { intent: true, inputs };
        let targets = Targets {
            content_intent: true,
            actions: vec![can(true), can(false), ActionTarget::default()],
        };
        phone.publisher.posted(Item { targets, ..item("a") });
        phone.publisher.posted(item("b"));

        let run = |path: &str, intent: &str, index, reply| {
            conn.clear();
            assert!(phone.publisher.on_rpc(&conn.conn(), &action(path, intent, index, reply)));
            phone.settle();
            let answer = conn.rpcs().remove(0);
            assert_eq!((answer.path(), answer.target_node_id()), (RESULT_PATH, WATCH));
            assert_eq!(answer.package_name(), "com.samsung.wearable.watch6plugin");
            let body = DataBundle::decode(answer.raw_data()).unwrap();
            let name = |n: &str| format!("com.google.android.clockwork.actions.RpcWithCallback.{n}");
            assert_eq!(body.string(&name("invocation_id")), Some("1f"));
            let done = body.bundle(&name("result")).unwrap().boolean(&name("successful")).unwrap();
            (phone.host.try_iter().next(), done)
        };
        let a = path("a");
        assert_eq!(run(&a, "a0", 0, Some("ok")), (Some(r#"run a 0 [("reply", "ok")]"#.into()), true));
        assert_eq!(run(&a, "content", 0, None), (Some("run a -1 []".into()), true));
        assert_eq!(run(&a, "a1", 1, None), (Some("run a 1 []".into()), false), "a host that panics");
        assert_eq!(
            run(&a, "a1", 1, Some("no field")),
            (None, false),
            "a reply to an action without one"
        );
        assert_eq!(run(&a, "a2", 2, None), (None, false), "no intent");
        assert_eq!(run(&a, "a9", 9, None), (None, false));
        assert_eq!(run(&a, "a9", -5, None), (None, false));
        assert_eq!(run(&path("b"), "content", 0, None), (None, false), "it opens nothing");
        assert_eq!(run(&path("c"), "content", 0, None), (None, false), "not on the phone");
    }

    #[test]
    fn other_messages_are_left_to_the_other_features() {
        let phone = start(&Arc::new(MemoryStore::default()));
        let conn = phone.connect(0);
        assert!(!phone.publisher.on_rpc(&conn.conn(), &rpc("/other/path", b"")));
        assert!(
            phone.publisher.on_rpc(&conn.conn(), &rpc(RPC_PATH, b"junk")),
            "ours, and not an action"
        );
        phone.settle();
        assert!(conn.rpcs().is_empty());
    }

    /// A link that has no room until the test lets it go on.
    struct FullLink {
        inner: Arc<FakeConnection>,
        waiting: Mutex<mpsc::Sender<()>>,
        room: Mutex<mpsc::Receiver<()>>,
    }

    impl openbridge_transport::Connection for FullLink {
        fn id(&self) -> u64 {
            self.inner.id()
        }
        fn is_open(&self) -> bool {
            self.inner.is_open()
        }
        fn local_node_id(&self) -> String {
            self.inner.local_node_id()
        }
        fn peer_node_id(&self) -> Option<String> {
            self.inner.peer_node_id()
        }
        fn advertised_seq_id(&self, node: &str) -> i64 {
            self.inner.advertised_seq_id(node)
        }
        fn send(&self, message: openbridge_transport::proto::RootMessage) -> Result<(), Closed> {
            self.waiting.lock().unwrap().send(()).unwrap();
            self.room.lock().unwrap().recv_timeout(Duration::from_secs(5)).unwrap();
            self.inner.send(message)
        }
        fn send_rpc(&self, path: &str, data: &[u8], app: &AppKey, target: Option<&str>) -> Result<Request, Closed> {
            self.inner.send_rpc(path, data, app, target)
        }
        fn send_asset(&self, data: &[u8], owners: &[AppKey]) -> Result<String, Closed> {
            self.inner.send_asset(data, owners)
        }
        fn close_channel(&self, channel: openbridge_transport::ChannelKey, error: i32) -> Result<(), Closed> {
            self.inner.close_channel(channel, error)
        }
    }

    #[test]
    fn the_watch_is_heard_while_a_send_waits_for_room() {
        let phone = start(&Arc::new(MemoryStore::default()));
        let ((waiting, is_waiting), (make_room, room)) = (mpsc::channel(), mpsc::channel());
        let inner = FakeConnection::new();
        let link: Conn = Arc::new(FullLink {
            inner: inner.clone(),
            waiting: Mutex::new(waiting),
            room: Mutex::new(room),
        });
        phone.publisher.on_sync_start(&link, &SyncStart::default());
        std::thread::scope(|scope| {
            scope.spawn(|| phone.publisher.posted(item("a")));
            is_waiting.recv_timeout(Duration::from_secs(5)).unwrap();
            // On the reader thread: these return although the item is still on its way.
            phone.publisher.on_fetch_asset(&link, &FetchAsset::default());
            phone
                .publisher
                .on_data_item(&link, &deletion(format!("wear://{PHONE}{}", path("a"))));
            // A change that comes meanwhile goes out after it.
            scope.spawn(|| phone.publisher.posted(item("b")));
            make_room.send(()).unwrap();
            is_waiting.recv_timeout(Duration::from_secs(5)).unwrap();
            make_room.send(()).unwrap();
        });
        phone.settle();
        assert_eq!(phone.host.try_iter().collect::<Vec<_>>(), ["dismiss a"]);
        assert_eq!(seqs(&inner), [1, 2]);
    }
}
