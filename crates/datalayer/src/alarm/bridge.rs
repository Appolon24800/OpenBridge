//! The alarm module of the plugin on the phone: its records after the `SyncStart` of the watch, the
//! alert with its end when an alarm rings, and what the answers of the watch do. Record:
//! docs/samsung/alarm-bridge.md, section 10.
//!
//! One thread owns the rings, the engine's notification worker, which also handles the reports of the
//! notification listener in order. `started` and `stopped` go out from there only: the ids of the RPCs
//! are handed out in queue order, the watch drops an id lower than the one it expects, and with two
//! threads sending, a `stopped` could pass the `started` of an earlier event. What starts on another
//! thread, a `SyncStart` on the reader thread or a message of the watch, is queued there by the
//! [`Executor`].

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Arc, Mutex};

use openbridge_transport::proto::{Request, SyncStart};
use openbridge_transport::{Conn, Listener, LogFn, LogLevel, Store};

use super::messages::{self, DISMISS, SNOOZE, STARTED, STOPPED, WATCH_PREFIX};
use super::rings::{Ring, Rings};
use super::rule::{self, Actions};
use crate::companion::CompanionAdvertiser;
use crate::notifications::{alarm_item, Image, Item, Notification, Publisher};
use crate::{lock, Clock, SeqIds};

/// The setting that says the watch was told `started` and no `stopped` since.
const TOLD: &str = "alarm_started";

/// What runs on the thread that owns the rings.
pub type Job = Box<dyn FnOnce() + Send>;

/// Runs a job on the thread that owns the rings. The engine gives its notification worker.
pub trait Executor: Send + Sync {
    fn run(&self, job: Job);
}

impl<F: Fn(Job) + Send + Sync> Executor for F {
    fn run(&self, job: Job) {
        self(job)
    }
}

/// What the phone does for the watch. Called on the thread that owns the rings, one call at a time.
pub trait Host: Send + Sync {
    /// Runs the action `index` of the notification with this key. False when it did not start.
    fn run_action(&self, key: &str, index: i32) -> bool;
    /// Cancels the notification with this key now. Nothing is kept for a listener that is not bound: a
    /// cancel that waits could end the next alarm of the app, which has the same key.
    fn cancel(&self, key: &str);
}

/// What the engine has to know after a change on the thread that owns the rings.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Change {
    /// The alarms that ring changed.
    Rings,
    /// The Dismiss action of the first alarm ran, asked by the watch. The engine looks 1.5 s later
    /// whether the alarm ended.
    Dismiss,
}

pub struct Config {
    pub publisher: Arc<Publisher>,
    pub host: Arc<dyn Host>,
    pub executor: Arc<dyn Executor>,
    /// The open connection, when there is one.
    pub connection: Box<dyn Fn() -> Option<Conn> + Send + Sync>,
    pub store: Arc<dyn Store>,
    pub clock: Clock,
    /// Seconds east of Greenwich now, for a time read from a post.
    pub offset: Box<dyn Fn() -> i32 + Send + Sync>,
    /// The switch "Alarms".
    pub on: Box<dyn Fn() -> bool + Send + Sync>,
    /// The Developer switch of the stock alert.
    pub alert: Box<dyn Fn() -> bool + Send + Sync>,
    /// The Developer switch of the card.
    pub card: Box<dyn Fn() -> bool + Send + Sync>,
    /// This phone's node.
    pub node: Box<dyn Fn() -> String + Send + Sync>,
    pub log: LogFn,
    pub changed: Box<dyn Fn(Change) + Send + Sync>,
}

#[derive(Default)]
struct State {
    rings: Rings,
    /// The watch was told `started` and not `stopped` since. Starts from the settings.
    told: bool,
    /// The ring the watch was told of last. `None` on a new link: the watch hears of it again.
    told_ring: Option<u64>,
    /// A listener reported since the start of the process: its first list, or a post. Until then
    /// nobody knows what rings, and the flag from the settings decides nothing.
    known: bool,
    /// The link whose `SyncStart` was handled last, with the connection: the watch may repeat it.
    link: Option<(u64, Conn)>,
    /// The ring whose Dismiss action ran and whose notification may need a cancel.
    dismissing: Option<u64>,
}

/// A message the watch is waiting for.
enum Note {
    /// The alert for this ring.
    Start(Box<Ring>),
    /// The end of the alert.
    Stop,
}

/// The alarms of the phone, as the watch needs to know them. Every method but [`Alarms::is_on`],
/// [`Alarms::holds`], [`Alarms::ringing`] and [`Alarms::queue`] runs on the thread that owns them.
pub struct Alarms {
    publisher: Arc<Publisher>,
    host: Arc<dyn Host>,
    executor: Arc<dyn Executor>,
    connection: Box<dyn Fn() -> Option<Conn> + Send + Sync>,
    store: Arc<dyn Store>,
    clock: Clock,
    offset: Box<dyn Fn() -> i32 + Send + Sync>,
    on: Box<dyn Fn() -> bool + Send + Sync>,
    alert: Box<dyn Fn() -> bool + Send + Sync>,
    card: Box<dyn Fn() -> bool + Send + Sync>,
    node: Box<dyn Fn() -> String + Send + Sync>,
    log: LogFn,
    changed: Box<dyn Fn(Change) + Send + Sync>,
    state: Mutex<State>,
    /// The first ring as the window shows it, for any thread.
    ringing: Mutex<Option<String>>,
}

/// The alarms of a listener that was just bound.
pub struct Now {
    /// The keys of their notifications: the shell keeps the actions of these.
    pub keys: Vec<String>,
    /// Their cards, when the alarm goes as a notification too.
    pub cards: Vec<Item>,
}

impl Alarms {
    pub fn new(config: Config) -> Arc<Self> {
        let told = config.store.get(TOLD).is_some();
        Arc::new(Self {
            publisher: config.publisher,
            host: config.host,
            executor: config.executor,
            connection: config.connection,
            store: config.store,
            clock: config.clock,
            offset: config.offset,
            on: config.on,
            alert: config.alert,
            card: config.card,
            node: config.node,
            log: config.log,
            changed: config.changed,
            state: Mutex::new(State {
                told,
                ..Default::default()
            }),
            ringing: Mutex::default(),
        })
    }

    /// The switch "Alarms".
    pub fn is_on(&self) -> bool {
        (self.on)()
    }

    /// Whether the notification with this key is an alarm that rings now. Any thread.
    pub fn holds(&self, key: &str) -> bool {
        lock(&self.state).rings.get(key).is_some()
    }

    /// The first ring as the window shows it: "Work at 7:05". Any thread.
    pub fn ringing(&self) -> Option<String> {
        lock(&self.ringing).clone()
    }

    /// The first ring.
    fn first(&self) -> Option<Ring> {
        lock(&self.state).rings.first().cloned()
    }

    /// Queues a job on the thread that owns the rings. Any thread.
    pub fn queue(&self, job: impl FnOnce() + Send + 'static) {
        self.executor.run(Box::new(job));
    }

    /// The ring of a notification of a known alarm app. Its card is not built here.
    fn ring(notification: &Notification, actions: Actions, offset: i32) -> Ring {
        let (label, time) = rule::title(&notification.title_text().unwrap_or_default());
        Ring {
            number: 0,
            key: notification.key.clone(),
            path: String::new(),
            id: notification.id,
            snooze: actions.snooze,
            dismiss: actions.dismiss,
            label,
            time: time.or_else(|| Some(rule::time_of(notification.post_time, offset))),
            first_post: notification.post_time,
            card: None,
        }
    }

    /// The notification of an alarm was posted, the first time or again.
    pub fn posted(&self, notification: &Notification, actions: Actions, images: &[Image], app_name: &str) {
        let node = (self.node)();
        let mut ring = Self::ring(notification, actions, (self.offset)());
        ring.path = notification.path(&node);
        let (note, card) = {
            let mut state = lock(&self.state);
            // A post comes from the bound listener, like its list.
            state.known = true;
            let (ring, _) = state.rings.posted(ring);
            // A new ring gets its card, built from its first post. A repost keeps that card and sends
            // nothing: the alert of the ring went out already.
            let card = ring.card.is_none().then(|| {
                let card = alarm_item(notification, images, &node, app_name, ring.first_post);
                ring.card = Some(card.clone());
                card
            });
            let note = self.reconcile(&mut state);
            self.show(&state);
            (note, card)
        };
        if let Some(card) = card.filter(|_| (self.card)()) {
            self.publisher.posted(card);
        }
        self.send(note);
        (self.changed)(Change::Rings);
    }

    /// The alarm with this key ended: dismissed, snoozed, or it gave up.
    pub fn ended(&self, key: &str) {
        let (note, ring) = {
            let mut state = lock(&self.state);
            let Some(ring) = state.rings.ended(key) else { return };
            if state.dismissing == Some(ring.number) {
                state.dismissing = None;
            }
            let note = self.reconcile(&mut state);
            self.show(&state);
            (note, ring)
        };
        self.publisher.removed(&ring.path);
        self.info(&format!("Alarm ended on the phone: {}", ring.title()));
        self.send(note);
        (self.changed)(Change::Rings);
    }

    /// The notification listener is bound, or the shell lists its notifications again. `alarms` are
    /// those that are alarms of a known app, in any order. The list of the shell is the truth: a ring
    /// that is not in it ended, and one that is in it stays the same ring, so the watch is not told of
    /// it again. Returns what the shell and the publisher have to know about them.
    pub fn listener_connected(&self, mut alarms: Vec<(Notification, Actions)>, images: &[Image], app_name: &dyn Fn(&str) -> String) -> Now {
        let (node, offset) = ((self.node)(), (self.offset)());
        // They started in the order of their first post.
        alarms.sort_by_key(|(notification, _)| notification.post_time);
        let with_card = (self.card)();
        let (ended, note, now) = {
            let mut state = lock(&self.state);
            let listed = |ring: &Ring| alarms.iter().any(|(notification, _)| notification.key == ring.key);
            let ended: Vec<Ring> = state.rings.iter().filter(|ring| !listed(ring)).cloned().collect();
            for ring in &ended {
                state.rings.ended(&ring.key);
            }
            let mut now = Now {
                keys: Vec::with_capacity(alarms.len()),
                cards: Vec::new(),
            };
            for (notification, actions) in &alarms {
                now.keys.push(notification.key.clone());
                let mut posted = Self::ring(notification, *actions, offset);
                posted.path = notification.path(&node);
                let (ring, new) = state.rings.posted(posted);
                // A ring that goes on keeps the card of its first post, which is not sent again.
                if new || ring.card.is_none() {
                    ring.card = Some(alarm_item(
                        notification,
                        images,
                        &node,
                        &app_name(&notification.package),
                        ring.first_post,
                    ));
                }
                if with_card {
                    now.cards.push(ring.card.clone().expect("the card was just kept"));
                }
            }
            state.known = true;
            let note = self.reconcile(&mut state);
            self.show(&state);
            (ended, note, now)
        };
        for ring in &ended {
            self.info(&format!("Alarm ended on the phone: {}", ring.title()));
        }
        self.send(note);
        (self.changed)(Change::Rings);
        now
    }

    /// The notification listener is unbound: what rings is not known any more, and nothing can be done
    /// about an alarm until it is back.
    pub fn listener_gone(&self) {
        let (note, gone) = {
            let mut state = lock(&self.state);
            let gone = state.rings.take_all();
            state.dismissing = None;
            state.known = true;
            let note = self.reconcile(&mut state);
            self.show(&state);
            (note, gone)
        };
        self.release(gone, "the notification listener is gone");
        self.send(note);
        (self.changed)(Change::Rings);
    }

    /// The `SyncStart` of link `id` was handled: the worker's half of it. On a new link the watch hears
    /// of a ring again, and a `stopped` that could not go out on the last one goes now. The connection
    /// comes along: the session knows it only after this thread heard of the handshake, and this job
    /// may run first.
    pub fn link_up(&self, id: u64, conn: Conn) {
        let note = {
            let mut state = lock(&self.state);
            if state.link.as_ref().is_some_and(|(seen, _)| *seen == id) {
                return;
            }
            state.link = Some((id, conn));
            if !state.known {
                return;
            }
            state.told_ring = None;
            self.reconcile(&mut state)
        };
        self.send(note);
    }

    /// The switch "Alarms" changed. Off: nothing goes to the watch any more. On: the shell lists the
    /// notifications again, and the listener brings the alarms.
    pub fn switched(&self, on: bool) {
        if on {
            return;
        }
        let (note, gone) = {
            let mut state = lock(&self.state);
            let gone = state.rings.take_all();
            state.dismissing = None;
            let note = self.reconcile(&mut state);
            self.show(&state);
            (note, gone)
        };
        self.release(gone, "the switch Alarms is off");
        self.send(note);
        (self.changed)(Change::Rings);
    }

    /// The Developer switch of the stock alert changed.
    pub fn alert_switched(&self) {
        let note = self.reconcile(&mut lock(&self.state));
        self.send(note);
    }

    /// The Developer switch of the card changed: the cards go or come back, the rings stay.
    pub fn card_switched(&self) {
        let on = (self.card)();
        let state = lock(&self.state);
        for ring in state.rings.iter() {
            match &ring.card {
                Some(card) if on => self.publisher.posted(card.clone()),
                _ => self.publisher.removed(&ring.path),
            }
        }
    }

    /// The watch dismissed the alarm: from its Clock, or with a swipe on the card. The Dismiss action is
    /// the app's own dismissal, which stops its sound too. A cancel only hides the notification when the
    /// app has no delete intent, so it is the fallback.
    pub fn dismiss(&self, from: &'static str) {
        let Some(ring) = self.first() else {
            return self.info("The watch dismissed an alarm, but none rings");
        };
        self.info(&format!("Alarm dismissed from {from}: {}", ring.title()));
        let started = catch_unwind(AssertUnwindSafe(|| self.host.run_action(&ring.key, ring.dismiss as i32))).unwrap_or(false);
        if !started {
            return self.cancel(&ring, "its Dismiss action did not start");
        }
        let mut state = lock(&self.state);
        if state.rings.is_first(ring.number) {
            state.dismissing = Some(ring.number);
            drop(state);
            (self.changed)(Change::Dismiss);
        }
    }

    /// 1.5 s after the Dismiss action ran. The alarm still rings, so its notification is cancelled.
    pub fn fallback(&self) {
        let ring = {
            let mut state = lock(&self.state);
            let number = state.dismissing.take();
            state.rings.first().filter(|r| Some(r.number) == number).cloned()
        };
        if let Some(ring) = ring {
            self.cancel(&ring, "it still rings 1.5 s after its Dismiss action ran");
        }
    }

    /// Cancels the notification of the ring while it is the first. A later ring with the same key is
    /// left alone.
    fn cancel(&self, ring: &Ring, why: &str) {
        if !lock(&self.state).rings.is_first(ring.number) {
            return;
        }
        self.info(&format!("Alarm {}: its notification is cancelled, {why}", ring.title()));
        catch_unwind(AssertUnwindSafe(|| self.host.cancel(&ring.key))).ok();
    }

    /// The watch snoozed the alarm.
    pub fn snooze(&self) {
        let Some(ring) = self.first() else {
            return self.info("The watch snoozed an alarm, but none rings");
        };
        let Some(index) = ring.snooze else {
            return self.info(&format!("The watch asked to snooze {}, which has no snooze action", ring.title()));
        };
        self.info(&format!("Alarm snoozed from the watch: {}", ring.title()));
        let started = catch_unwind(AssertUnwindSafe(|| self.host.run_action(&ring.key, index as i32))).unwrap_or(false);
        if !started {
            self.info("The snooze action did not start");
        }
    }

    /// The cards of rings that are not followed any more go from the watch.
    fn release(&self, rings: Vec<Ring>, why: &str) {
        for ring in rings {
            self.info(&format!("Alarm {}: {why}", ring.title()));
            self.publisher.removed(&ring.path);
        }
    }

    /// What the watch has to hear after a change: `started` for the first ring, or `stopped` when
    /// nothing rings any more and the watch was told.
    fn reconcile(&self, state: &mut State) -> Option<Note> {
        if !state.known {
            return None;
        }
        let first = state.rings.first().filter(|_| (self.on)() && (self.alert)()).cloned();
        match first {
            Some(ring) => {
                if state.told && state.told_ring == Some(ring.number) {
                    return None;
                }
                // Kept before it goes out: a crash in between gives a `stopped` too many, never an
                // alert that nothing ends.
                if !state.told {
                    state.told = true;
                    self.store.put(TOLD, Some("1"));
                }
                state.told_ring = Some(ring.number);
                Some(Note::Start(Box::new(ring)))
            }
            None if state.told => Some(Note::Stop),
            None => None,
        }
    }

    /// Sends the note. Without a link it waits for the next one: `link_up` decides again.
    fn send(&self, note: Option<Note>) {
        let Some(note) = note else { return };
        let (path, data, line, waiting) = match &note {
            Note::Start(ring) => {
                let item = messages::alarm_item(
                    ring.id,
                    &ring.label,
                    ring.time,
                    ring.snooze.is_some(),
                    ring.first_post,
                    (self.clock)(),
                );
                (
                    STARTED,
                    messages::started(&item),
                    format!("Alarm alert sent to the watch: {} ({STARTED})", ring.title()),
                    format!("Alarm alert for {} waits for the watch: no link", ring.title()),
                )
            }
            Note::Stop => (
                STOPPED,
                messages::stopped(),
                format!("Alarm alert ended on the watch ({STOPPED})"),
                "The end of the alarm alert waits for the watch: no link".to_string(),
            ),
        };
        // The link of the last `SyncStart` stands in while the session does not know it yet.
        let early = || {
            lock(&self.state)
                .link
                .as_ref()
                .map(|(_, conn)| conn.clone())
                .filter(|c| c.is_open())
        };
        let Some(conn) = (self.connection)().filter(|c| c.is_open()).or_else(early) else {
            return self.info(&waiting);
        };
        match conn.send_rpc(path, &data, &openbridge_transport::apps::plugin(), None) {
            Ok(_) => {
                self.info(&line);
                if matches!(note, Note::Stop) {
                    lock(&self.state).told = false;
                    self.store.put(TOLD, None);
                }
            }
            Err(_) => self.info(&format!("{waiting}: the link is closed")),
        }
    }

    fn show(&self, state: &State) {
        *lock(&self.ringing) = state.rings.first().map(Ring::title);
    }

    fn info(&self, line: &str) {
        (self.log)(LogLevel::Info, line);
    }
}

/// The alarm module on the connection: its two records after the `SyncStart` of the watch, and the
/// messages of the watch's Clock. It stands before the notification publisher in the `Router`: the
/// records go out on the reader thread, before the publisher starts sending on its own thread with the
/// ids of the same counter.
pub struct Bridge {
    alarms: Arc<Alarms>,
    advertiser: Arc<CompanionAdvertiser>,
    seq_ids: SeqIds,
    /// The version code of the clock app of the table, when it is installed.
    version: Box<dyn Fn() -> Option<i64> + Send + Sync>,
    /// The open connection, when there is one.
    connection: Box<dyn Fn() -> Option<Conn> + Send + Sync>,
    clock: Clock,
    log: LogFn,
    /// The link the records went out on: the watch may repeat its `SyncStart`.
    published: Mutex<Option<u64>>,
}

impl Bridge {
    pub fn new(
        alarms: Arc<Alarms>,
        advertiser: Arc<CompanionAdvertiser>,
        seq_ids: SeqIds,
        version: impl Fn() -> Option<i64> + Send + Sync + 'static,
        connection: impl Fn() -> Option<Conn> + Send + Sync + 'static,
        clock: Clock,
        log: LogFn,
    ) -> Arc<Self> {
        Arc::new(Self {
            alarms,
            advertiser,
            seq_ids,
            version: Box::new(version),
            connection: Box::new(connection),
            clock,
            log,
            published: Mutex::default(),
        })
    }

    /// The two records of the phone, once per connection, as the plugin sends them after the
    /// `SyncStart` of the watch: what clock app the phone has, then that its alarms alert on the watch.
    fn publish(&self, conn: &Conn) {
        if !conn.is_open() {
            return;
        }
        let Some(watch) = conn.peer_node_id() else {
            return self.info("The alarm records wait: the watch did not say its node");
        };
        if lock(&self.published).replace(conn.id()) == Some(conn.id()) {
            return;
        }
        let node = conn.local_node_id();
        let now = (self.clock)();
        let mut floor = conn.advertised_seq_id(&node);
        for (path, data) in messages::records(&watch, (self.version)(), now) {
            floor = (self.seq_ids)(&node, floor);
            let item = messages::record(&node, &path, data, floor, now);
            let name = path.rsplit('/').next().unwrap_or(&path).to_string();
            if conn.send_data_item(item).is_err() {
                return;
            }
            self.info(&format!("Alarm record published: {name} for the watch {watch} (seq {floor})"));
        }
    }

    /// The switch "Alarms" changed while the watch may be connected. On: the capability and the two
    /// records go out at once on the current connection. Off: `noti_map` with `false`, as the plugin
    /// sends it when the Clock is removed.
    pub fn switched(&self, on: bool) {
        let Some(conn) = (self.connection)().filter(|c| c.is_open()) else {
            return;
        };
        let Some(watch) = conn.peer_node_id() else {
            return;
        };
        // This runs on the engine's thread, while the cards may go out on another: one order for the ids.
        self.alarms.publisher.in_order(|| self.switched_now(&conn, &watch, on));
    }

    fn switched_now(&self, conn: &Conn, watch: &str, on: bool) {
        let node = conn.local_node_id();
        if on {
            self.advertiser.advertise(conn, &messages::capability());
            self.publish(conn);
            return;
        }
        // The records go again when the switch comes back on this link.
        lock(&self.published).take();
        let seq = (self.seq_ids)(&node, conn.advertised_seq_id(&node));
        let item = messages::noti_map_record(&node, watch, false, seq, (self.clock)());
        if conn.send_data_item(item).is_err() {
            return;
        }
        self.info(&format!(
            "Alarm record published: noti_map for the watch {watch}, false (seq {seq})"
        ));
    }

    /// Queues a job on the worker, with the alarms it needs.
    fn defer(&self, job: impl FnOnce(&Alarms) + Send + 'static) {
        let alarms = self.alarms.clone();
        self.alarms.queue(move || job(&alarms));
    }

    fn info(&self, line: &str) {
        (self.log)(LogLevel::Info, line);
    }
}

impl Listener for Bridge {
    /// The records go out here, on the reader thread, and one job goes to the worker: the link is up.
    fn on_sync_start(&self, conn: &Conn, _sync: &SyncStart) {
        if self.alarms.is_on() {
            self.publish(conn);
        }
        let (id, conn) = (conn.id(), conn.clone());
        self.defer(move |alarms| alarms.link_up(id, conn));
    }

    /// The messages of the watch's Clock. They are answered on the worker, never here.
    fn on_rpc(&self, _conn: &Conn, request: &Request) -> bool {
        let path = request.path();
        if !path.starts_with(WATCH_PREFIX) {
            return false;
        }
        match path {
            DISMISS => self.defer(|alarms| alarms.dismiss("the Clock of the watch")),
            SNOOZE => self.defer(Alarms::snooze),
            _ => self.info(&format!("The watch's Clock sent {path}: {}", text(request.raw_data()))),
        }
        true
    }
}

/// The text of a message of the watch, for the log.
fn text(data: &[u8]) -> String {
    let text = String::from_utf8_lossy(data).trim().to_string();
    if text.is_empty() {
        "no text".into()
    } else {
        text
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bundle::Read;
    use crate::companion::{CompanionAdvertiser, Profile};
    use crate::notifications::{parse, AppRules, Source};
    use crate::testing::{hex, log, seq_ids};
    use openbridge_transport::apps;
    use openbridge_transport::proto::{DataBundle, SetDataItem, SyncStart};
    use openbridge_transport::testkit::{rpc, FakeConnection, PHONE, WATCH};
    use openbridge_transport::MemoryStore;
    use prost::Message as _;
    use serde_json::json;
    use std::sync::atomic::{AtomicBool, Ordering::SeqCst};
    use std::sync::{mpsc, OnceLock};
    use std::time::Duration;

    /// Packet 3584 of captures/2026-11-27_stock-transfer: the S21's `noti_map` for the watch `73be8fe4`.
    const S21_NOTI_MAP: &str = "0a310a096e6f74695f64617461122408021220121e7b226e6f74695f6d6170223a7b223733626538666534223a747275657d7d";
    const CLOCK_YOU: &str = "com.bnyro.clock";
    /// The key of every alarm of Clock You: they all post with the id 5.
    const KEY: &str = "0|com.bnyro.clock|5|null|10123";
    /// `Notification.DEFAULT_VIBRATE`.
    const DEFAULT_VIBRATE: i32 = 2;

    /// What the phone did for the watch.
    #[derive(Default)]
    struct PhoneHost(Mutex<Vec<String>>);

    impl Host for PhoneHost {
        fn run_action(&self, key: &str, index: i32) -> bool {
            self.0.lock().unwrap().push(format!("run {key} {index}"));
            !key.contains("broken")
        }
        fn cancel(&self, key: &str) {
            self.0.lock().unwrap().push(format!("cancel {key}"));
        }
    }

    /// The publisher's host. As the adapter of the engine does, it hands a swipe on a key that rings
    /// to the dismiss path of the alarms.
    struct Swipes {
        alarms: Arc<OnceLock<Arc<Alarms>>>,
        calls: mpsc::Sender<String>,
    }

    impl crate::notifications::Host for Swipes {
        fn dismiss(&self, key: &str) {
            if let Some(alarms) = self.alarms.get().filter(|alarms| alarms.holds(key)).cloned() {
                let queued = alarms.clone();
                alarms.queue(move || queued.dismiss("the card"));
            }
            self.calls.send(format!("swipe {key}")).unwrap();
        }
        fn run_action(&self, _key: &str, _index: i32, _inputs: &[(String, String)]) -> bool {
            false
        }
    }

    /// The worker: inline, or a queue a test empties when it chooses.
    struct Queue {
        inline: AtomicBool,
        jobs: Mutex<Vec<Job>>,
    }

    impl Executor for Queue {
        fn run(&self, job: Job) {
            if self.inline.load(SeqCst) {
                job();
            } else {
                self.jobs.lock().unwrap().push(job);
            }
        }
    }

    impl Queue {
        /// Runs the jobs that waited, in their order.
        fn drain(&self) {
            let jobs = std::mem::take(&mut *self.jobs.lock().unwrap());
            jobs.into_iter().for_each(|job| job());
        }
    }

    /// A phone with the whole chain: the shell's reports go through [`Source`], the alarms and the
    /// publisher feed the same recording connection, and [`Bridge`] handles the watch's messages.
    struct Rig {
        source: Source,
        alarms: Arc<Alarms>,
        bridge: Arc<Bridge>,
        advertiser: Arc<CompanionAdvertiser>,
        link: Arc<Mutex<Option<Conn>>>,
        host: Arc<PhoneHost>,
        swipes: mpsc::Receiver<String>,
        lines: Arc<Mutex<Vec<String>>>,
        changes: Arc<Mutex<Vec<Change>>>,
        on: Arc<AtomicBool>,
        alert: Arc<AtomicBool>,
        card: Arc<AtomicBool>,
        notifications: Arc<AtomicBool>,
        queue: Arc<Queue>,
        store: Arc<MemoryStore>,
    }

    fn start(store: Arc<MemoryStore>) -> Rig {
        let (log, lines) = log();
        let link: Arc<Mutex<Option<Conn>>> = Arc::default();
        let host = Arc::new(PhoneHost::default());
        let switch = |on| Arc::new(AtomicBool::new(on));
        let (on, alert, card, notifications) = (switch(true), switch(true), switch(true), switch(true));
        let queue = Arc::new(Queue {
            inline: AtomicBool::new(true),
            jobs: Mutex::default(),
        });
        let changes = Arc::new(Mutex::new(Vec::new()));
        let swiped: Arc<OnceLock<Arc<Alarms>>> = Arc::default();
        let (sender, swipes) = mpsc::channel();
        let publisher = Publisher::new(
            Arc::new(Swipes {
                alarms: swiped.clone(),
                calls: sender,
            }),
            || PHONE.into(),
            seq_ids(store.clone()),
            store.clone(),
            Arc::new(|| 2_000),
            log.clone(),
        );
        let read = |flag: Arc<AtomicBool>| Box::new(move || flag.load(SeqCst)) as Box<dyn Fn() -> bool + Send + Sync>;
        let alarms = Alarms::new(Config {
            publisher: publisher.clone(),
            host: host.clone(),
            executor: queue.clone(),
            connection: Box::new({
                let link = link.clone();
                move || link.lock().unwrap().clone()
            }),
            store: store.clone(),
            clock: Arc::new(|| 2_000),
            offset: Box::new(|| 3600),
            on: read(on.clone()),
            alert: read(alert.clone()),
            card: read(card.clone()),
            node: Box::new(|| PHONE.into()),
            log: log.clone(),
            changed: Box::new({
                let changes = changes.clone();
                move |change| changes.lock().unwrap().push(change)
            }),
        });
        assert!(swiped.set(alarms.clone()).is_ok());
        let advertiser = CompanionAdvertiser::new(
            Profile::plugin(),
            seq_ids(store.clone()),
            || true,
            Profile::default,
            Arc::new(|| 2_000),
            log.clone(),
        );
        let bridge = Bridge::new(
            alarms.clone(),
            advertiser.clone(),
            seq_ids(store.clone()),
            || Some(26),
            {
                let link = link.clone();
                move || link.lock().unwrap().clone()
            },
            Arc::new(|| 2_000),
            log.clone(),
        );
        let source = Source {
            publisher,
            alarms: alarms.clone(),
            rules: Arc::new(AppRules::new(store.clone())),
            own_package: "org.openbridge".into(),
            enabled: Box::new({
                let notifications = notifications.clone();
                move || notifications.load(SeqCst)
            }),
            node: Box::new(|| PHONE.into()),
            app_name: Box::new(|package| (package == CLOCK_YOU).then(|| "Clock You".into())),
        };
        Rig {
            source,
            alarms,
            bridge,
            advertiser,
            link,
            host,
            swipes,
            lines,
            changes,
            on,
            alert,
            card,
            notifications,
            queue,
            store,
        }
    }

    impl Rig {
        /// The watch connects: the companion records, the alarm records, then the publisher's items.
        fn connect(&self) -> Arc<FakeConnection> {
            let conn = FakeConnection::new();
            *self.link.lock().unwrap() = Some(conn.conn());
            self.sync(&conn);
            conn
        }

        /// The `SyncStart` of the watch on `conn`, through the listeners in the order of the `Router`.
        fn sync(&self, conn: &Arc<FakeConnection>) {
            let (conn, sync) = (conn.conn(), SyncStart::default());
            self.advertiser.on_sync_start(&conn, &sync);
            self.bridge.on_sync_start(&conn, &sync);
            self.source.publisher.on_sync_start(&conn, &sync);
        }

        /// The shell lists the notifications: `jsons` are their JSON, in any order.
        fn listen(&self, jsons: &[String]) -> Vec<String> {
            self.source.listener_connected(&format!("[{}]", jsons.join(",")), &[]).unwrap()
        }

        fn post(&self, json: &str) {
            self.source.posted(json, &[]).unwrap();
        }

        fn removed(&self, key: &str) {
            self.source.removed(&removal(key)).unwrap();
        }

        /// What the phone did for the watch.
        fn calls(&self) -> Vec<String> {
            self.host.0.lock().unwrap().clone()
        }

        fn changes(&self) -> Vec<Change> {
            self.changes.lock().unwrap().clone()
        }

        fn log(&self) -> Vec<String> {
            self.lines.lock().unwrap().clone()
        }
    }

    /// A ringing alarm of Clock You, as the shell reports it: the notification of a foreground service.
    fn alarm(key: &str, label: &str, post: i64) -> String {
        json!({
            "package": CLOCK_YOU, "id": 5, "key": key, "postTime": post, "category": "alarm",
            "flags": 0x40, "priority": 2, "template": "android.app.Notification$BigTextStyle",
            "channel": {"id": "alarm_silent", "importance": 4, "vibrates": false, "sound": false},
            "title": {"plain": format!("{label} alarm at 7:05 is ringing")},
            "text": {"plain": "7:05"}, "bigText": {"plain": "Tap to dismiss"},
            "actions": [{"title": {"plain": "Snooze"}}, {"title": {"plain": "Dismiss"}}],
        })
        .to_string()
    }

    /// The second post of the alarm, when its alert screen shows: `setSilent`, as androidx writes it.
    fn silent_post(post: i64) -> String {
        let mut value: serde_json::Value = serde_json::from_str(&alarm(KEY, "Work", post)).unwrap();
        value["flags"] = json!(0x40 | 0x8);
        value["group"] = json!("silent");
        value["groupAlertBehavior"] = json!(1);
        value.to_string()
    }

    fn removal(key: &str) -> String {
        json!({"package": CLOCK_YOU, "id": 5, "key": key}).to_string()
    }

    /// A notification that is not an alarm.
    fn normal(key: &str) -> String {
        json!({"package": "org.example", "id": 7, "key": key, "flags": 0}).to_string()
    }

    fn deletion(uri: String) -> SetDataItem {
        SetDataItem {
            uri: Some(uri),
            deleted: Some(true),
            seq_id: Some(500),
            ..Default::default()
        }
    }

    /// The paths of the alarm messages on `conn`, in order.
    fn alerts(conn: &FakeConnection) -> Vec<String> {
        conn.rpcs().iter().map(|r| r.path().to_string()).collect()
    }

    /// The `alarmName` of every `started` on `conn`.
    fn names(conn: &FakeConnection) -> Vec<String> {
        conn.rpcs()
            .iter()
            .filter(|r| r.path() == STARTED)
            .map(|r| {
                let item: serde_json::Value = serde_json::from_slice(r.raw_data()).unwrap();
                item["alarmItem"]["alarmName"].as_str().unwrap().to_string()
            })
            .collect()
    }

    /// The data items of the notification bridge on `conn`.
    fn card_items(conn: &FakeConnection) -> Vec<SetDataItem> {
        conn.items().into_iter().filter(|i| i.uri().contains("/bridger/")).collect()
    }

    // The records and the link.
    #[test]
    fn the_records_go_out_once_after_the_sync_start_as_the_stock_plugin_signs_them() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        let item = |suffix: &str| conn.items().into_iter().find(|i| i.uri().ends_with(suffix)).unwrap();
        let (info, map) = (item("/c_alarm/clockpackage_info"), item("/c_alarm/noti_map"));
        assert_eq!(info.uri(), "wear://a1b2c3d4/c_alarm/clockpackage_info");
        assert_eq!(map.uri(), "wear://a1b2c3d4/c_alarm/noti_map");
        // After the four companion records, from the same counter.
        assert_eq!((info.seq_id(), map.seq_id()), (5, 6));
        for item in [&info, &map] {
            assert_eq!(item.package_name(), "com.samsung.wearable.watch6plugin");
            assert_eq!(item.signature_digest, apps::plugin().signature_digest);
            assert_eq!((item.source(), item.deleted(), item.last_modified()), (PHONE, false, 2_000));
        }
        let b = DataBundle::decode(info.data()).unwrap();
        assert_eq!(
            (
                b.boolean("install"),
                b.int("v"),
                b.long("long_v"),
                b.long("last_sync_t"),
                b.long("water_p_cap")
            ),
            (Some(true), Some(26), Some(26), Some(2_000), Some(2)),
            "the version code of Clock You"
        );
        assert_eq!(hex(map.data()), S21_NOTI_MAP, "the S21's item for this watch");
        assert_eq!(
            rig.log()[4..],
            [
                "Alarm record published: clockpackage_info for the watch 73be8fe4 (seq 5)",
                "Alarm record published: noti_map for the watch 73be8fe4 (seq 6)",
            ]
        );
        conn.clear();
        rig.sync(&conn);
        assert!(conn.items().is_empty(), "a repeated SyncStart publishes nothing");
    }

    #[test]
    fn without_the_clock_app_the_record_says_not_installed() {
        let store = Arc::new(MemoryStore::default());
        let (log, _) = log();
        let alarms = Alarms::new(Config {
            publisher: Publisher::new(
                Arc::new(NoHost),
                || PHONE.into(),
                seq_ids(store.clone()),
                store.clone(),
                Arc::new(|| 1),
                log.clone(),
            ),
            host: Arc::new(PhoneHost::default()),
            executor: Arc::new(Queue {
                inline: AtomicBool::new(true),
                jobs: Mutex::default(),
            }),
            connection: Box::new(|| None),
            store,
            clock: Arc::new(|| 1),
            offset: Box::new(|| 0),
            on: Box::new(|| true),
            alert: Box::new(|| true),
            card: Box::new(|| true),
            node: Box::new(|| PHONE.into()),
            log: log.clone(),
            changed: Box::new(|_| {}),
        });
        let bridge = Bridge::new(
            alarms,
            CompanionAdvertiser::new(
                Profile::default(),
                seq_ids(Arc::new(MemoryStore::default())),
                || true,
                Profile::default,
                Arc::new(|| 1),
                log.clone(),
            ),
            seq_ids(Arc::new(MemoryStore::default())),
            || None,
            || None,
            Arc::new(|| 1),
            log,
        );
        let conn = FakeConnection::new();
        bridge.on_sync_start(&conn.conn(), &SyncStart::default());
        let items = conn.items();
        assert_eq!(items.len(), 2);
        let b = DataBundle::decode(items[0].data()).unwrap();
        assert_eq!(
            (b.boolean("install"), b.int("v"), b.long("long_v")),
            (Some(false), Some(-1), Some(-1))
        );
    }

    struct NoHost;

    impl crate::notifications::Host for NoHost {
        fn dismiss(&self, _key: &str) {}
        fn run_action(&self, _key: &str, _index: i32, _inputs: &[(String, String)]) -> bool {
            false
        }
    }

    #[test]
    fn with_alarms_off_nothing_is_published_until_the_switch_comes_on() {
        let rig = start(Arc::new(MemoryStore::default()));
        rig.on.store(false, SeqCst);
        let conn = rig.connect();
        assert!(conn.items().iter().all(|i| !i.uri().contains("c_alarm")));

        rig.on.store(true, SeqCst);
        rig.bridge.switched(true);
        let uris: Vec<String> = conn.items()[4..].iter().map(|i| i.uri().to_string()).collect();
        assert_eq!(uris.len(), 3, "{uris:?}");
        assert!(
            uris[0].starts_with("wear://a1b2c3d4/capabilities/com.samsung.wearable.watch6plugin/"),
            "{}",
            uris[0]
        );
        assert!(uris[0].ends_with("%252Fc_alarm%252Fcapability"), "{}", uris[0]);
        assert_eq!(
            &uris[1..],
            ["wear://a1b2c3d4/c_alarm/clockpackage_info", "wear://a1b2c3d4/c_alarm/noti_map"]
        );
        assert_eq!(rig.rpcs_on(&conn).len(), 0);
    }

    impl Rig {
        fn rpcs_on(&self, conn: &FakeConnection) -> Vec<(String, Vec<u8>)> {
            conn.rpcs()
                .into_iter()
                .map(|r| (r.path().to_string(), r.raw_data().to_vec()))
                .collect()
        }
    }

    #[test]
    fn nothing_goes_out_without_a_link() {
        let rig = start(Arc::new(MemoryStore::default()));
        rig.listen(&[alarm(KEY, "Work", 100)]);
        assert_eq!(rig.alarms.ringing().as_deref(), Some("Work at 7:05"));
        assert_eq!(
            rig.log().last().unwrap(),
            "Alarm alert for Work at 7:05 waits for the watch: no link"
        );
        assert_eq!(rig.store.get("alarm_started").as_deref(), Some("1"), "kept before it goes out");
        let conn = rig.connect();
        assert_eq!(alerts(&conn), [STARTED]);
        assert_eq!(names(&conn), ["Work"]);
        rig.removed(KEY);
        assert_eq!(alerts(&conn), [STARTED, STOPPED]);
    }

    // The alert and its end.
    #[test]
    fn the_watch_hears_started_then_stopped() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.listen(&[alarm(KEY, "Work", 100)]);
        let rpcs = rig.rpcs_on(&conn);
        assert_eq!(rpcs.len(), 1);
        assert_eq!(
            (rpcs[0].0.as_str(), rpcs[0].1.as_slice()),
            (
                STARTED,
                messages::started(&messages::alarm_item(5, "Work", Some((7, 5)), true, 100, 2_000)).as_slice()
            )
        );
        let sent = conn.rpcs().remove(0);
        assert_eq!(
            (sent.package_name(), sent.target_node_id()),
            ("com.samsung.wearable.watch6plugin", WATCH)
        );
        assert_eq!(rig.alarms.ringing().as_deref(), Some("Work at 7:05"));
        assert_eq!(rig.changes(), [Change::Rings]);

        rig.removed(KEY);
        let rpcs = rig.rpcs_on(&conn);
        assert_eq!(
            (rpcs.len(), rpcs[1].0.as_str(), rpcs[1].1.as_slice()),
            (2, STOPPED, messages::stopped().as_slice())
        );
        assert_eq!(rig.store.get("alarm_started"), None, "cleared after it went out");
        assert_eq!(rig.alarms.ringing(), None);
        rig.removed(KEY);
        assert_eq!(alerts(&conn).len(), 2, "nothing more");
        assert!(rig.log().contains(&"Alarm ended on the phone: Work at 7:05".to_string()));
        assert!(rig.log().contains(&"Alarm alert ended on the watch (/c_alarm/stopped)".to_string()));
    }

    #[test]
    fn a_list_that_comes_again_changes_nothing() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.listen(&[alarm(KEY, "Work", 100)]);
        assert_eq!(alerts(&conn), [STARTED]);
        assert_eq!(card_items(&conn).len(), 1);
        // The shell lists again while the alarm rings: the same ring, told of once.
        rig.listen(&[alarm(KEY, "Work", 100)]);
        assert_eq!(alerts(&conn), [STARTED]);
        assert_eq!(card_items(&conn).len(), 1, "the card is not sent again");
        // The list says the alarm ended.
        rig.listen(&[]);
        assert_eq!(alerts(&conn), [STARTED, STOPPED]);
        assert!(card_items(&conn).last().unwrap().deleted());
    }

    #[test]
    fn a_second_alarm_is_told_of_when_the_first_ends() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.listen(&[alarm("k2", "Gym", 200), alarm("k1", "Work", 100)]);
        assert_eq!(names(&conn), ["Work"], "the one that started first");
        rig.removed("k1");
        assert_eq!(names(&conn), ["Work", "Gym"]);
        assert_eq!(alerts(&conn), [STARTED, STARTED], "no stopped between the two");
        rig.removed("k2");
        assert_eq!(alerts(&conn), [STARTED, STARTED, STOPPED]);
    }

    #[test]
    fn a_ring_is_told_again_on_each_link_and_its_end_waits_for_one() {
        let rig = start(Arc::new(MemoryStore::default()));
        let first = rig.connect();
        rig.listen(&[alarm(KEY, "Work", 100)]);
        assert_eq!(alerts(&first), [STARTED]);

        // The link comes up again while the alarm still rings.
        let next = rig.connect();
        assert_eq!(alerts(&next), [STARTED]);

        // The alarm ends with the link down.
        next.close();
        rig.removed(KEY);
        assert_eq!(rig.log().last().unwrap(), "The end of the alarm alert waits for the watch: no link");
        assert_eq!(rig.store.get("alarm_started").as_deref(), Some("1"));
        let third = rig.connect();
        assert_eq!(alerts(&third), [STOPPED]);
        assert_eq!(rig.store.get("alarm_started"), None);
        rig.sync(&third);
        assert_eq!(alerts(&third).len(), 1, "a repeated SyncStart on the same link changes nothing");
    }

    #[test]
    fn a_ring_is_told_on_the_link_of_its_sync_start_before_the_session_knows_it() {
        let rig = start(Arc::new(MemoryStore::default()));
        // The alarm rings, and no link is known yet.
        rig.listen(&[alarm(KEY, "Work", 100)]);
        rig.queue.inline.store(false, SeqCst);
        let conn = FakeConnection::new();
        rig.sync(&conn);
        // The worker handles the link before the session hands out its connection.
        rig.queue.drain();
        assert_eq!(alerts(&conn), [STARTED], "the connection of the SyncStart carries the alert");
        // The session catches up: nothing is told twice.
        *rig.link.lock().unwrap() = Some(conn.conn());
        rig.removed(KEY);
        assert_eq!(alerts(&conn), [STARTED, STOPPED]);
    }

    #[test]
    fn a_post_before_the_first_list_is_a_report_of_the_listener() {
        // The shell reports an alarm before its first list reaches Rust.
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.post(&alarm(KEY, "Work", 100));
        assert_eq!(alerts(&conn), [STARTED]);
        // The list that follows is the truth.
        rig.listen(&[]);
        assert_eq!(alerts(&conn), [STARTED, STOPPED]);
    }

    #[test]
    fn a_start_on_the_flag_waits_for_the_listener() {
        // OpenBridge was killed after `started` went out.
        let store = Arc::new(MemoryStore::default());
        store.put("alarm_started", Some("1"));
        let rig = start(store);
        let conn = rig.connect();
        assert!(alerts(&conn).is_empty(), "nobody knows what rings");
        // The alarm ended while OpenBridge was away.
        rig.listen(&[]);
        assert_eq!(alerts(&conn), [STOPPED]);
        assert_eq!(rig.store.get("alarm_started"), None);

        // It still rings.
        let store = Arc::new(MemoryStore::default());
        store.put("alarm_started", Some("1"));
        let rig = start(store);
        let conn = rig.connect();
        rig.listen(&[alarm(KEY, "Work", 100)]);
        assert_eq!(names(&conn), ["Work"], "told again on this link");
    }

    #[test]
    fn a_listener_that_goes_away_sends_stopped() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.listen(&[alarm(KEY, "Work", 100)]);
        rig.alarms.listener_gone();
        assert_eq!(alerts(&conn), [STARTED, STOPPED]);
        assert_eq!(rig.alarms.ringing(), None);
        let cards = card_items(&conn);
        assert_eq!((cards.len(), cards[1].deleted()), (2, true), "the card went with it");
        // The listener is back during another alarm.
        rig.listen(&[alarm(KEY, "Gym", 300)]);
        assert_eq!(names(&conn), ["Work", "Gym"]);
        assert_eq!(alerts(&conn).len(), 3);
        let cards = card_items(&conn);
        assert_eq!((cards.len(), cards[2].deleted()), (3, false));
    }

    #[test]
    fn a_link_that_comes_up_while_a_ring_ends_keeps_started_before_stopped() {
        let rig = start(Arc::new(MemoryStore::default()));
        rig.listen(&[]);
        rig.connect();
        // From here the jobs of the reader thread wait: the worker handles the alarm first.
        rig.queue.inline.store(false, SeqCst);
        let next = FakeConnection::new();
        *rig.link.lock().unwrap() = Some(next.conn());
        rig.post(&alarm(KEY, "Work", 100));
        rig.sync(&next);
        assert_eq!(alerts(&next), [STARTED], "the link is up, and its job waits behind the alarm");
        rig.removed(KEY);
        rig.queue.drain();
        assert_eq!(alerts(&next), [STARTED, STOPPED]);
        assert_eq!(rig.store.get("alarm_started"), None);

        // A link that comes up between the post and the end hears of the ring twice.
        let third = FakeConnection::new();
        *rig.link.lock().unwrap() = Some(third.conn());
        rig.post(&alarm(KEY, "Gym", 200));
        rig.sync(&third);
        rig.queue.drain();
        rig.removed(KEY);
        assert_eq!(alerts(&third), [STARTED, STARTED, STOPPED]);
        assert_eq!(names(&third), ["Gym", "Gym"]);
    }

    // What comes from the watch.
    #[test]
    fn the_dismiss_of_the_watch_runs_the_action_then_cancels_the_notification() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.listen(&[alarm(KEY, "Work", 100)]);
        assert!(rig.bridge.on_rpc(&conn.conn(), &rpc(DISMISS, b"")));
        assert_eq!(rig.calls(), [format!("run {KEY} 1")], "the Dismiss action, the second one");
        assert_eq!(alerts(&conn).len(), 1, "nothing is answered on the wire");
        assert_eq!(rig.changes(), [Change::Rings, Change::Dismiss]);
        assert!(rig
            .log()
            .contains(&"Alarm dismissed from the Clock of the watch: Work at 7:05".to_string()));

        // The action did not end the alarm: 1.5 s later its notification is cancelled.
        rig.alarms.fallback();
        assert_eq!(rig.calls(), [format!("run {KEY} 1"), format!("cancel {KEY}")]);
        assert!(rig
            .log()
            .last()
            .unwrap()
            .starts_with("Alarm Work at 7:05: its notification is cancelled"));
        // A second look does nothing.
        rig.alarms.fallback();
        assert_eq!(rig.calls().len(), 2);
        assert_eq!(rig.changes().len(), 2);
    }

    #[test]
    fn the_fallback_reaches_its_own_ring_only() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        // The alarm ended before the look.
        rig.listen(&[alarm(KEY, "Work", 100)]);
        assert!(rig.bridge.on_rpc(&conn.conn(), &rpc(DISMISS, b"")));
        rig.removed(KEY);
        rig.alarms.fallback();
        assert_eq!(rig.calls(), [format!("run {KEY} 1")], "nothing to cancel");

        // The same key carries another alarm before the look, as Clock You reuses its notification.
        rig.listen(&[alarm(KEY, "Gym", 300)]);
        assert!(rig.bridge.on_rpc(&conn.conn(), &rpc(DISMISS, b"")));
        rig.post(&alarm(KEY, "Pills", 400));
        rig.alarms.fallback();
        assert!(rig.calls()[2..].is_empty(), "the new alarm is left alone: {:?}", rig.calls());
        assert_eq!(rig.alarms.ringing().as_deref(), Some("Pills at 7:05"));

        // The Dismiss action did not start: the notification is cancelled at once.
        rig.removed(KEY);
        rig.post(&alarm("broken", "Work", 500));
        assert!(rig.bridge.on_rpc(&conn.conn(), &rpc(DISMISS, b"")));
        assert_eq!(rig.calls()[2..], ["run broken 1", "cancel broken"]);
        assert_eq!(rig.changes().last(), Some(&Change::Rings), "no look without a started action");

        // Nothing rings.
        rig.removed("broken");
        assert!(rig.bridge.on_rpc(&conn.conn(), &rpc(DISMISS, b"")));
        assert!(rig.log().last().unwrap().contains("but none rings"));
    }

    #[test]
    fn the_snooze_of_the_watch_runs_the_snooze_action() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.listen(&[alarm(KEY, "Work", 100)]);
        assert!(rig.bridge.on_rpc(&conn.conn(), &rpc(SNOOZE, b"")));
        assert_eq!(rig.calls(), [format!("run {KEY} 0")], "the Snooze action, the first one");
        assert!(rig.log().last().unwrap().contains("Alarm snoozed from the watch: Work at 7:05"));
        assert_eq!(alerts(&conn).len(), 1, "nothing is answered on the wire");

        // An alarm without snooze cannot be snoozed from its notification.
        let mut single = serde_json::from_str::<serde_json::Value>(&alarm(KEY, "Work", 300)).unwrap();
        single["actions"] = json!([{"title": {"plain": "Dismiss"}}]);
        rig.removed(KEY);
        rig.post(&single.to_string());
        assert!(rig.bridge.on_rpc(&conn.conn(), &rpc(SNOOZE, b"")));
        assert_eq!(rig.calls().len(), 1);
        assert!(rig.log().last().unwrap().contains("which has no snooze action"));

        // Nothing rings.
        rig.removed(KEY);
        assert!(rig.bridge.on_rpc(&conn.conn(), &rpc(SNOOZE, b"")));
        assert!(rig.log().last().unwrap().contains("but none rings"));
    }

    #[test]
    fn a_swipe_on_the_card_takes_the_dismiss_path() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.listen(&[alarm(KEY, "Work", 100)]);
        let path = parse(&removal(KEY)).unwrap().path(PHONE);
        rig.source
            .publisher
            .on_data_item(&conn.conn(), &deletion(format!("wear://{PHONE}{path}")));
        assert_eq!(rig.swipes.recv_timeout(Duration::from_secs(5)).unwrap(), format!("swipe {KEY}"));
        assert_eq!(rig.calls(), [format!("run {KEY} 1")]);
        assert!(rig.log().contains(&"Alarm dismissed from the card: Work at 7:05".to_string()));

        // A swipe on any other notification is what it was.
        rig.post(&normal("n"));
        let path = parse(&normal("n")).unwrap().path(PHONE);
        rig.source
            .publisher
            .on_data_item(&conn.conn(), &deletion(format!("wear://{PHONE}{path}")));
        assert_eq!(rig.swipes.recv_timeout(Duration::from_secs(5)).unwrap(), "swipe n");
        assert_eq!(rig.calls().len(), 1);
    }

    #[test]
    fn other_messages_of_the_clock_are_logged_and_not_answered() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        assert!(!rig.bridge.on_rpc(&conn.conn(), &rpc("/other/path", b"")));
        assert!(rig
            .bridge
            .on_rpc(&conn.conn(), &rpc("/w_alarm/resetweardb", b"Clearing DB At Plugin Side")));
        assert!(rig.bridge.on_rpc(&conn.conn(), &rpc("/w_alarm/update", b"\xff\xfe")));
        assert!(rig.bridge.on_rpc(&conn.conn(), &rpc("/w_alarm/delete", b"")));
        assert_eq!(
            rig.log()[6..],
            [
                "The watch's Clock sent /w_alarm/resetweardb: Clearing DB At Plugin Side",
                "The watch's Clock sent /w_alarm/update: \u{fffd}\u{fffd}",
                "The watch's Clock sent /w_alarm/delete: no text",
            ]
        );
        assert!(conn.rpcs().is_empty());
        assert!(rig.calls().is_empty());
    }

    // The switches.
    #[test]
    fn the_switch_off_sends_stopped_and_noti_map_false_and_takes_the_cards() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.listen(&[alarm(KEY, "Work", 100)]);
        assert_eq!(card_items(&conn).len(), 1);
        conn.clear();
        rig.on.store(false, SeqCst);
        rig.alarms.switched(false);
        rig.bridge.switched(false);
        assert_eq!(alerts(&conn), [STOPPED]);
        let items = conn.items();
        assert_eq!(
            items.len(),
            2,
            "{:?}",
            items.iter().map(|i| i.uri().to_string()).collect::<Vec<_>>()
        );
        let map = items.iter().find(|i| i.uri().ends_with("/c_alarm/noti_map")).unwrap();
        assert!(!map.deleted());
        assert_eq!(
            DataBundle::decode(map.data()).unwrap().string("noti_data"),
            Some(r#"{"noti_map":{"73be8fe4":false}}"#)
        );
        assert_eq!(map.seq_id(), 9, "after the card and its deletion");
        let card = items.iter().find(|i| i.uri().contains("/bridger/")).unwrap();
        assert!(card.deleted());
        assert_eq!(rig.store.get("alarm_started"), None);
        assert_eq!(rig.alarms.ringing(), None);

        // On again, on the same link: the capability and the records with `true`.
        conn.clear();
        rig.on.store(true, SeqCst);
        rig.bridge.switched(true);
        let uris: Vec<String> = conn.items().iter().map(|i| i.uri().to_string()).collect();
        assert_eq!(uris.len(), 3, "{uris:?}");
        assert!(uris[0].ends_with("%252Fc_alarm%252Fcapability"));
        assert!(uris[1].ends_with("/c_alarm/clockpackage_info"));
        assert!(uris[2].ends_with("/c_alarm/noti_map"));
        assert_eq!(
            DataBundle::decode(conn.items()[2].data()).unwrap().string("noti_data"),
            Some(r#"{"noti_map":{"73be8fe4":true}}"#)
        );
    }

    #[test]
    fn the_switch_of_the_stock_alert_stops_and_starts_again() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.listen(&[alarm(KEY, "Work", 100)]);
        rig.alert.store(false, SeqCst);
        rig.alarms.alert_switched();
        assert_eq!(alerts(&conn), [STARTED, STOPPED]);
        assert_eq!(card_items(&conn).len(), 1, "the card stays");
        rig.alert.store(true, SeqCst);
        rig.alarms.alert_switched();
        assert_eq!(alerts(&conn), [STARTED, STOPPED, STARTED]);
        // Off while nothing rings: nothing goes out.
        rig.removed(KEY);
        rig.alert.store(false, SeqCst);
        rig.alarms.alert_switched();
        assert_eq!(alerts(&conn).len(), 4);
    }

    #[test]
    fn the_switch_of_the_card_removes_and_sends_the_cards() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.listen(&[alarm(KEY, "Work", 100)]);
        assert_eq!(card_items(&conn).len(), 1);
        rig.card.store(false, SeqCst);
        rig.alarms.card_switched();
        let cards = card_items(&conn);
        assert_eq!((cards.len(), cards[1].deleted()), (2, true));
        assert_eq!(alerts(&conn), [STARTED], "the alert is not touched");
        rig.card.store(true, SeqCst);
        rig.alarms.card_switched();
        let cards = card_items(&conn);
        assert_eq!((cards.len(), cards[2].deleted()), (3, false));
        assert_eq!(rig.alarms.ringing().as_deref(), Some("Work at 7:05"), "the ring stays");
    }

    #[test]
    fn a_card_off_from_the_start_sends_none() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.card.store(false, SeqCst);
        rig.listen(&[alarm(KEY, "Work", 100), normal("n")]);
        assert!(card_items(&conn).iter().all(|i| !i.uri().contains(CLOCK_YOU)));
        assert_eq!(alerts(&conn), [STARTED]);
    }

    // The card.
    #[test]
    fn the_card_is_sent_once_per_ring_with_what_makes_it_alert() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        rig.listen(&[]);
        rig.post(&alarm(KEY, "Work", 100));
        let cards = card_items(&conn);
        assert_eq!(cards.len(), 1);
        assert_eq!(
            cards[0].uri(),
            format!("wear://{PHONE}/bridger/stream_item:{PHONE}:{CLOCK_YOU}:5:null_tag:0~7Ccom.bnyro.clock~7C5~7Cnull~7C10123")
        );
        assert_eq!(
            (cards[0].package_name(), cards[0].deleted()),
            ("com.samsung.wearable.watch6plugin", false)
        );
        let b = DataBundle::decode(cards[0].data()).unwrap();
        assert_eq!(
            (
                b.int("notification_flags"),
                b.int("group_alert_behavior"),
                b.boolean("only_alert_once"),
                b.string("group")
            ),
            (Some(0), Some(0), Some(true), None)
        );
        assert_eq!(
            (
                b.int("defaults"),
                b.boolean("has_sound"),
                b.long("revision"),
                b.long("post_time_millis")
            ),
            (Some(DEFAULT_VIBRATE), None, Some(100), Some(100))
        );
        assert_eq!(
            (b.string("category"), b.string("app_name"), b.string("title_raw")),
            (Some("alarm"), Some("Clock You"), Some("Work alarm at 7:05 is ringing"))
        );
        assert_eq!(names(&conn), ["Work"]);

        // The second post, silent, is the same ring: nothing goes out.
        conn.clear();
        rig.post(&silent_post(130));
        assert!(conn.rpcs().is_empty(), "no started again on the same link");
        assert!(card_items(&conn).is_empty(), "and no card");
        assert_eq!(rig.store.get("bridger:a1b2c3d4").unwrap().lines().count(), 1);

        // Another alarm under the same key is a new ring, with its card.
        rig.removed(KEY);
        assert!(card_items(&conn)[0].deleted(), "the card of the ring went with it");
        conn.clear();
        rig.post(&alarm(KEY, "Gym", 200));
        let cards = card_items(&conn);
        assert_eq!((cards.len(), cards[0].deleted()), (1, false));
        assert_eq!(DataBundle::decode(cards[0].data()).unwrap().long("revision"), Some(200));
        assert_eq!(names(&conn), ["Gym"]);
    }

    #[test]
    fn the_listener_names_the_keys_and_the_cards_of_the_alarms() {
        let rig = start(Arc::new(MemoryStore::default()));
        let conn = rig.connect();
        let keys = rig.listen(&[alarm("k1", "Work", 100), normal("n")]);
        assert_eq!(keys, ["n", "k1"], "the shell keeps the actions of both");
        let uris: Vec<String> = conn.items().iter().map(|i| i.uri().to_string()).collect();
        assert_eq!(uris.iter().filter(|u| u.contains("/bridger/")).count(), 2);

        // With the bridge off, the alarm alone goes through.
        let rig = start(Arc::new(MemoryStore::default()));
        rig.notifications.store(false, SeqCst);
        let conn = rig.connect();
        let keys = rig.listen(&[alarm("k1", "Work", 100), normal("n")]);
        assert_eq!(keys, ["k1"]);
        let uris: Vec<String> = conn.items().iter().map(|i| i.uri().to_string()).collect();
        assert_eq!(uris.iter().filter(|u| u.contains("/bridger/")).count(), 1);
        assert!(uris.iter().any(|u| u.contains("com.bnyro.clock")));
        assert_eq!(names(&conn), ["Work"]);
    }
}
