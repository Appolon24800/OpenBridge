//! The session with one watch: it opens links, runs a connection over each, and reconnects.
//!
//! Also what a session keeps across restarts: who this phone is, and the numbers it handed out. The keys and
//! the formats are those of the Kotlin app (up to 0.3.2), whose data is carried over.

use std::collections::{BTreeSet, VecDeque};
use std::hash::{BuildHasher, Hasher};
use std::io;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, Ordering};
use std::sync::mpsc::{channel, Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Condvar, Mutex, PoisonError};
use std::thread;
use std::time::{Duration, Instant};

use crate::connection::{microg_connect, panic_text, SeqIdFn};
use crate::lock;
use crate::proto::Connect;
use crate::tap::{FrameListener, LinkTap, Taps};
use crate::{CloseReason, Conn, ConnectionConfig, ConnectionEvent, Listener, LogFn, LogLevel, Store, Stream, WearConnection};

/// How long the end of a session waits for its last messages to be written.
/// How often a run that did a transfer tries again on a watch that still says it waits for one.
const TRANSFER_LEFTOVERS: u32 = 5;
const GRACEFUL_CLOSE: Duration = Duration::from_secs(2);

// ---- the link

/// Opens the links of one run of a session, one for each attempt.
pub trait LinkFactory: Send + Sync {
    /// The other end, for the log.
    fn describe(&self) -> String;
    /// Blocks until the link is up. `PermissionDenied` ends the run; any other error is tried again.
    fn open(&self) -> io::Result<Stream>;
    /// Ends an `open` that blocks, from another thread. It is called once, when the run stops, and may come
    /// just before `open` starts: that `open` must fail too.
    fn cancel(&self);
}

// ---- what is stored

/// Who this phone is on the data layer. The watch remembers the node id.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NodeIdentity {
    /// Lowercase hex. Every stock node seen has 8 characters.
    pub node_id: String,
    pub name: String,
    /// The Android id of the Google check-in. Without Play services there is none, and 0 is sent.
    pub peer_android_id: i64,
    /// `None`: the node id.
    pub network_id: Option<String>,
}

impl NodeIdentity {
    pub const DEFAULT_NAME: &'static str = "OpenBridge";

    pub fn new(node_id: impl Into<String>) -> Self {
        Self {
            node_id: node_id.into(),
            name: Self::DEFAULT_NAME.into(),
            peer_android_id: 0,
            network_id: None,
        }
    }

    pub fn is_valid(&self) -> bool {
        valid_node_id(&self.node_id) && !self.name.is_empty()
    }
}

fn valid_node_id(id: &str) -> bool {
    (1..=64).contains(&id.len()) && id.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// The node id in what a user typed, or `None`.
pub fn normalize_node_id(input: &str) -> Option<String> {
    Some(input.trim().to_lowercase()).filter(|id| valid_node_id(id))
}

/// A random node id of `length` hex characters, 1 to 64.
fn random_node_id(length: usize) -> String {
    // The standard library seeds its hasher from the system's random source.
    let word = || format!("{:016x}", std::hash::RandomState::new().build_hasher().finish());
    let mut id: String = (0..4).map(|_| word()).collect();
    id.truncate(length.clamp(1, 64));
    id
}

/// Loads and keeps the [`NodeIdentity`]. The node id is made once, so the watch sees the same node again.
pub struct NodeIdentityStore {
    store: Arc<dyn Store>,
    lock: Mutex<()>,
}

impl NodeIdentityStore {
    pub const NODE_ID: &'static str = "node_id";
    pub const NAME: &'static str = "node_name";
    pub const PEER_ANDROID_ID: &'static str = "peer_android_id";
    pub const NETWORK_ID: &'static str = "network_id";

    pub fn new(store: Arc<dyn Store>) -> Self {
        Self {
            store,
            lock: Mutex::new(()),
        }
    }

    /// The stored identity. A missing node id, or one that is not hex, is replaced by a new one.
    pub fn load(&self) -> NodeIdentity {
        let _guard = lock(&self.lock);
        let stored = self.store.get(Self::NODE_ID);
        let node_id = stored.as_deref().and_then(normalize_node_id).unwrap_or_else(|| random_node_id(8));
        if stored.as_deref() != Some(&node_id) {
            self.store.put(Self::NODE_ID, Some(&node_id));
        }
        let text = |key| self.store.get(key).filter(|v| !v.is_empty());
        NodeIdentity {
            node_id,
            name: text(Self::NAME).unwrap_or_else(|| NodeIdentity::DEFAULT_NAME.into()),
            peer_android_id: text(Self::PEER_ANDROID_ID).and_then(|v| v.parse().ok()).unwrap_or(0),
            network_id: text(Self::NETWORK_ID),
        }
    }

    /// Stores every field. False, and nothing stored, when the identity is not valid.
    pub fn save(&self, identity: &NodeIdentity) -> bool {
        if !identity.is_valid() {
            return false;
        }
        let _guard = lock(&self.lock);
        self.store.put(Self::NODE_ID, Some(&identity.node_id));
        self.store.put(Self::NAME, Some(&identity.name));
        self.store.put(Self::PEER_ANDROID_ID, Some(&identity.peer_android_id.to_string()));
        self.store.put(Self::NETWORK_ID, identity.network_id.as_deref());
        true
    }

    /// Replaces the node id by a new one of `length` hex characters. Stock nodes have 8.
    pub fn regenerate(&self, length: usize) -> NodeIdentity {
        let identity = NodeIdentity {
            node_id: random_node_id(length),
            ..self.load()
        };
        self.save(&identity);
        identity
    }
}

/// The sequence ids of the data items this phone publishes, at `seq_id:<node>`.
///
/// The watch keeps the item with the highest id for each URI and node. So each record needs an id above every
/// id sent before, also after a restart. Share one store between all users.
pub struct SeqIdStore {
    store: Arc<dyn Store>,
    lock: Mutex<()>,
}

impl SeqIdStore {
    pub fn new(store: Arc<dyn Store>) -> Self {
        Self {
            store,
            lock: Mutex::new(()),
        }
    }

    /// The last id handed out for `node`, or 0.
    pub fn current(&self, node: &str) -> i64 {
        self.store
            .get(&Self::key(node))
            .and_then(|v| v.parse().ok())
            .filter(|v| *v >= 0)
            .unwrap_or(0)
    }

    /// Stores and returns the next id: one above the last one and above `floor`. The floor is what the
    /// connection told the peer ([`crate::Connection::advertised_seq_id`]), which a setting can raise.
    ///
    /// # Panics
    /// When the ids are used up.
    pub fn next(&self, node: &str, floor: i64) -> i64 {
        let _guard = lock(&self.lock);
        let next = self.current(node).max(floor).checked_add(1).expect("the sequence ids are used up");
        self.store.put(&Self::key(node), Some(&next.to_string()));
        next
    }

    fn key(node: &str) -> String {
        format!("seq_id:{node}")
    }
}

/// The generation and the request ids of the RPCs of this phone.
///
/// Play services on the watch puts the RPCs of a node in order (GMS 26.45, `dgsp`). In one generation the first
/// id it sees sets the id it expects next. A lower id is dropped, a higher one waits until the missing ones
/// came or 20 seconds passed, and another generation starts over. Stock nodes add one to a stored generation
/// when their process starts, and count the ids from 1 in memory over every connection. So does this: make one
/// per process and share it between all connections.
pub struct RpcSequence {
    generation: i32,
    ids: AtomicI32,
}

impl RpcSequence {
    pub const KEY: &'static str = "rpc_generation";

    /// Takes the next generation from `store`. The first one is 2, as on a stock node.
    pub fn new(store: &dyn Store) -> Self {
        let stored = store
            .get(Self::KEY)
            .and_then(|v| v.parse::<i32>().ok())
            .filter(|v| *v >= 1)
            .unwrap_or(1);
        // After the last one it starts over: the watch only looks whether the generation changed.
        let generation = stored.checked_add(1).unwrap_or(2);
        store.put(Self::KEY, Some(&generation.to_string()));
        Self {
            generation,
            ids: AtomicI32::new(0),
        }
    }

    pub fn generation(&self) -> i32 {
        self.generation
    }

    pub fn next_id(&self) -> i32 {
        self.ids.fetch_add(1, Ordering::Relaxed) + 1
    }
}

// ---- the settings

/// The values of our handshake. The defaults are microG's, which the watch accepted on 2026-11-28.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HandshakeConfig {
    pub sync_start_version: i32,
    /// `Connect` fields 4, 5 and 6. `None` leaves a field out.
    pub unknown4: Option<i32>,
    pub peer_version: Option<i32>,
    pub peer_minimum_version: Option<i32>,
    pub send_connect_first: bool,
    /// Announces a phone transfer. A run with accounts sets it by itself.
    pub is_migrating: bool,
    pub send_sync_start: bool,
    pub heartbeat_after_handshake: bool,
    pub cloud_seq_id: Option<i64>,
    pub heartbeat_after_rpc: bool,
    pub heartbeat_interval_millis: Option<u64>,
    pub peer_timeout_millis: Option<u64>,
    /// Used only without an [`RpcSequence`].
    pub rpc_generation: i32,
    pub max_outbound_piece_size: Option<usize>,
    /// How long a link may stay open without the peer's `Connect`. `None` waits for ever.
    pub handshake_timeout_millis: Option<u64>,
}

impl Default for HandshakeConfig {
    fn default() -> Self {
        Self {
            sync_start_version: 2,
            unknown4: Some(3),
            peer_version: Some(1),
            peer_minimum_version: None,
            send_connect_first: true,
            is_migrating: false,
            send_sync_start: true,
            heartbeat_after_handshake: false,
            cloud_seq_id: Some(1),
            heartbeat_after_rpc: true,
            heartbeat_interval_millis: None,
            peer_timeout_millis: None,
            rpc_generation: 1,
            max_outbound_piece_size: None,
            handshake_timeout_millis: Some(30_000),
        }
    }
}

/// Zero means "off", as an empty value does.
fn millis(value: Option<u64>) -> Option<Duration> {
    value.filter(|v| *v > 0).map(Duration::from_millis)
}

impl HandshakeConfig {
    pub fn connect(&self, identity: &NodeIdentity) -> Connect {
        Connect {
            peer_android_id: Some(identity.peer_android_id),
            unknown4: self.unknown4,
            peer_version: self.peer_version,
            peer_minimum_version: self.peer_minimum_version,
            network_id: Some(identity.network_id.clone().unwrap_or_else(|| identity.node_id.clone())),
            // A stock phone leaves the field out of a normal session.
            is_migrating: self.is_migrating.then_some(true),
            ..microg_connect(&identity.node_id, &identity.name)
        }
    }

    pub fn connection_config(&self, identity: &NodeIdentity) -> ConnectionConfig {
        ConnectionConfig {
            send_connect_first: self.send_connect_first,
            send_sync_start: self.send_sync_start,
            sync_start_version: self.sync_start_version,
            heartbeat_after_handshake: self.heartbeat_after_handshake,
            cloud_seq_id: self.cloud_seq_id,
            heartbeat_after_rpc: self.heartbeat_after_rpc,
            heartbeat_interval: millis(self.heartbeat_interval_millis),
            peer_timeout: millis(self.peer_timeout_millis),
            rpc_generation: self.rpc_generation,
            max_outbound_piece: self.max_outbound_piece_size.filter(|n| *n > 0),
            ..ConnectionConfig::new(self.connect(identity))
        }
    }
}

/// When a session tries again. The wait doubles with each failure in a row.
#[derive(Clone, Debug, PartialEq)]
pub struct ReconnectPolicy {
    pub enabled: bool,
    pub initial_delay: Duration,
    pub multiplier: f64,
    pub max_delay: Duration,
    /// Give up after this many failures in a row.
    pub max_attempts: Option<u32>,
    /// A connection that lasted this long ends the row.
    pub stable_after: Duration,
}

impl Default for ReconnectPolicy {
    fn default() -> Self {
        Self {
            enabled: true,
            initial_delay: Duration::from_secs(1),
            multiplier: 2.0,
            max_delay: Duration::from_secs(60),
            max_attempts: None,
            stable_after: Duration::from_secs(10),
        }
    }
}

impl ReconnectPolicy {
    /// The wait after this many failures in a row.
    pub fn delay_after(&self, failures: u32) -> Duration {
        let factor = self.multiplier.max(1.0).powi(failures.saturating_sub(1).min(1000) as i32);
        let seconds = self.initial_delay.as_secs_f64() * factor;
        // Written so that infinity and "not a number" give the maximum.
        if seconds < self.max_delay.as_secs_f64() {
            Duration::from_secs_f64(seconds)
        } else {
            self.max_delay
        }
    }
}

/// The settings of one run.
#[derive(Clone, Debug)]
pub struct ConnectOptions {
    pub handshake: HandshakeConfig,
    pub reconnect: ReconnectPolicy,
    /// The accounts the user entered: this run takes the watch over from another phone.
    pub transfer_accounts: Option<BTreeSet<String>>,
    /// False: the run ends when its first attempt fails.
    pub retry_first: bool,
}

impl Default for ConnectOptions {
    fn default() -> Self {
        Self {
            handshake: HandshakeConfig::default(),
            reconnect: ReconnectPolicy::default(),
            transfer_accounts: None,
            retry_first: true,
        }
    }
}

/// What a session works with, for all its runs.
pub struct SessionConfig {
    /// Read at each attempt.
    pub identity: Arc<dyn Fn() -> NodeIdentity + Send + Sync>,
    /// The sequence id to tell the watch for a node.
    pub seq_ids: SeqIdFn,
    /// A stock watch needs one.
    pub rpc_sequence: Option<Arc<RpcSequence>>,
    pub listener: Arc<dyn Listener>,
    /// Hears each new state, in order and one at a time. It may call the session.
    pub on_state: Arc<dyn Fn(&SessionState) + Send + Sync>,
    pub log: LogFn,
}

// ---- the session

/// The reasons are sentences for a person.
#[derive(Clone, Debug, PartialEq)]
pub enum SessionState {
    /// Nothing runs.
    Idle,
    /// `handshake`: the link is open, and the watch has not said hello yet.
    Connecting {
        attempt: u32,
        handshake: bool,
    },
    Connected {
        peer_node: Option<String>,
        remote: Connect,
    },
    /// Waits for `delay` before the attempt with this number.
    Reconnecting {
        attempt: u32,
        delay: Duration,
        reason: String,
    },
    /// The run gave up.
    Failed {
        reason: String,
        /// The watch and this run disagreed about a phone transfer. `Some(true)`: the watch waits for one, and
        /// only a run with accounts can connect. `Some(false)`: this run was one, and the watch is not in
        /// that mode, so a usual run can connect.
        watch_in_transfer: Option<bool>,
    },
}

impl SessionState {
    /// A run is connecting, connected, or waiting to reconnect.
    pub fn is_active(&self) -> bool {
        !matches!(self, Self::Idle | Self::Failed { .. })
    }
}

enum Command {
    Stop,
    Bounce(Duration),
    RetryNow,
    /// Of the connection with this session number.
    Connection(u32, ConnectionEvent),
}

struct Run {
    factory: Arc<dyn LinkFactory>,
    stopped: AtomicBool,
    commands: Sender<Command>,
}

struct Current {
    state: SessionState,
    run: Option<Arc<Run>>,
    /// The states that `on_state` has not heard yet, and whether a thread is telling it.
    untold: VecDeque<SessionState>,
    telling: bool,
}

struct Inner {
    config: SessionConfig,
    current: Mutex<Current>,
    changed: Condvar,
    connection: Mutex<Option<Conn>>,
    taps: Arc<Taps>,
    /// Counts the links of this process. It numbers the frame dumps.
    sessions: AtomicU32,
}

/// The session with one watch. Dropping it disconnects.
pub struct Session(Arc<Inner>);

impl Drop for Session {
    fn drop(&mut self) {
        self.disconnect();
    }
}

impl Session {
    pub fn new(config: SessionConfig) -> Self {
        Self(Arc::new(Inner {
            config,
            current: Mutex::new(Current {
                state: SessionState::Idle,
                run: None,
                untold: VecDeque::new(),
                telling: false,
            }),
            changed: Condvar::new(),
            connection: Mutex::new(None),
            taps: Arc::default(),
            sessions: AtomicU32::new(0),
        }))
    }

    pub fn state(&self) -> SessionState {
        lock(&self.0.current).state.clone()
    }

    /// The connection, from the end of the handshake (the listener has handled it) to the end of the link.
    pub fn connection(&self) -> Option<Conn> {
        lock(&self.0.connection).clone().filter(|c| c.is_open())
    }

    /// Connects through `factory`, and again whenever the link drops, until [`Session::disconnect`]. False
    /// when a run is still there.
    pub fn connect(&self, factory: Arc<dyn LinkFactory>, options: ConnectOptions) -> bool {
        let (commands, inbox) = channel();
        let run = Arc::new(Run {
            factory,
            stopped: AtomicBool::new(false),
            commands,
        });
        {
            let mut current = lock(&self.0.current);
            if current.run.is_some() {
                return false;
            }
            current.run = Some(run.clone());
            self.0.set(
                &mut current,
                SessionState::Connecting {
                    attempt: 1,
                    handshake: false,
                },
            );
        }
        let inner = self.0.clone();
        let spawned = thread::Builder::new().name("openbridge-session".into()).spawn(move || {
            let worker = Worker {
                inner: &inner,
                run: &run,
                inbox,
                accounts: options.transfer_accounts.clone(),
                options,
            };
            let last = catch_unwind(AssertUnwindSafe(|| worker.run()));
            inner.end(last.unwrap_or_else(|panic| failed(CloseReason::Internal(panic_text(&*panic)).to_string())));
        });
        if let Err(e) = spawned {
            self.0.end(failed(CloseReason::Internal(e.to_string()).to_string()));
        }
        self.0.tell();
        true
    }

    /// Ends the run and returns at once. The state is `Idle` when it has ended, after at most about two seconds
    /// on an open link: the open channels are closed first. It also clears a `Failed` state.
    pub fn disconnect(&self) {
        let run = {
            let mut current = lock(&self.0.current);
            if current.run.is_none() && current.state != SessionState::Idle {
                self.0.set(&mut current, SessionState::Idle);
            }
            // Set in the lock: the end of the run looks at it there.
            current.run.clone().filter(|run| !run.stopped.swap(true, Ordering::SeqCst))
        };
        self.0.tell();
        let Some(run) = run else { return };
        let _ = run.commands.send(Command::Stop);
        if catch_unwind(AssertUnwindSafe(|| run.factory.cancel())).is_err() {
            (self.0.config.log)(LogLevel::Error, "Cancelling the connection attempt failed");
        }
    }

    /// Closes the link and opens a new one after `pause`, in the same run. It does nothing between two
    /// attempts, since the next one is new anyway, and during a phone transfer, which the watch would have to
    /// start again.
    pub fn bounce(&self, pause: Duration) {
        self.command(Command::Bounce(pause));
    }

    /// Ends the wait before the next attempt. During an attempt that then fails, it skips the wait after it.
    pub fn retry_now(&self) {
        self.command(Command::RetryNow);
    }

    fn command(&self, command: Command) {
        if let Some(run) = &lock(&self.0.current).run {
            let _ = run.commands.send(command);
        }
    }

    /// Hears every frame of every session but those of a phone transfer, whose account check names the user's
    /// accounts. Returns the number for [`Session::remove_frame_listener`].
    pub fn add_frame_listener(&self, listener: FrameListener) -> u64 {
        self.0.taps.add(listener)
    }

    pub fn remove_frame_listener(&self, id: u64) {
        self.0.taps.remove(id);
    }

    /// Waits for a state. `None` after `timeout`. A state that passes quickly can be missed: use `on_state`
    /// to see them all.
    pub fn wait_for(&self, timeout: Duration, wanted: impl Fn(&SessionState) -> bool) -> Option<SessionState> {
        let current = lock(&self.0.current);
        let (current, _) = self
            .0
            .changed
            .wait_timeout_while(current, timeout, |c| !wanted(&c.state))
            .unwrap_or_else(PoisonError::into_inner);
        Some(current.state.clone()).filter(|s| wanted(s))
    }
}

fn failed(reason: String) -> SessionState {
    SessionState::Failed {
        reason,
        watch_in_transfer: None,
    }
}

impl Inner {
    fn set(&self, current: &mut Current, state: SessionState) {
        if current.state != state {
            current.state = state.clone();
            current.untold.push_back(state);
            self.changed.notify_all();
        }
    }

    fn publish(&self, state: SessionState) {
        self.set(&mut lock(&self.current), state);
        self.tell();
    }

    fn end(&self, state: SessionState) {
        {
            let mut current = lock(&self.current);
            let stopped = current.run.take().is_some_and(|run| run.stopped.load(Ordering::SeqCst));
            self.set(&mut current, if stopped { SessionState::Idle } else { state });
        }
        self.tell();
    }

    /// Tells `on_state` what it has not heard. One thread at a time does, without a lock, so the order holds
    /// and the callback may call the session.
    fn tell(&self) {
        let mut current = lock(&self.current);
        if current.telling {
            return;
        }
        while let Some(state) = current.untold.pop_front() {
            current.telling = true;
            drop(current);
            if let Err(panic) = catch_unwind(AssertUnwindSafe(|| (self.config.on_state)(&state))) {
                (self.config.log)(LogLevel::Error, &format!("A state listener failed: {}", panic_text(&*panic)));
            }
            current = lock(&self.current);
            current.telling = false;
        }
    }

    fn log(&self, message: &str) {
        (self.config.log)(LogLevel::Info, message);
    }
}

enum Outcome {
    Stopped,
    /// The watch is, or is not, in transfer mode, against what this run expected.
    TransferMode {
        watch: bool,
        reason: String,
    },
    /// No other attempt can help.
    Fatal(String),
    Bounced {
        pause: Duration,
        lasted: Duration,
    },
    Dropped {
        reason: String,
        /// Since the handshake. `None` before it.
        lasted: Option<Duration>,
        /// The watch had said hello, and the link then closed without a refusal.
        after_hello: bool,
    },
}

impl Outcome {
    fn no_link(reason: String) -> Self {
        Self::Dropped {
            reason,
            lasted: None,
            after_hello: false,
        }
    }
}

/// The thread of one run.
struct Worker<'a> {
    inner: &'a Arc<Inner>,
    run: &'a Run,
    inbox: Receiver<Command>,
    options: ConnectOptions,
    /// Until the phone transfer is done.
    accounts: Option<BTreeSet<String>>,
}

impl Worker<'_> {
    /// Returns the state that the run ends with.
    fn run(mut self) -> SessionState {
        let policy = self.options.reconnect.clone();
        let mut failures = 0;
        let mut transfer_repeated = false;
        let mut leftovers = 0;
        for attempt in 1.. {
            let (delay, reason, may_skip) = match self.attempt(attempt) {
                Outcome::Stopped => break,
                Outcome::Fatal(reason) => {
                    (self.inner.config.log)(LogLevel::Error, &format!("The session failed: {reason}"));
                    return failed(reason);
                }
                // The watch removes its transfer configuration a moment after the transfer. A link that comes
                // back before that still meets it.
                Outcome::TransferMode { watch: true, reason }
                    if self.options.transfer_accounts.is_some() && leftovers < TRANSFER_LEFTOVERS =>
                {
                    leftovers += 1;
                    (policy.initial_delay * 2, reason, false)
                }
                Outcome::TransferMode { watch, reason } => {
                    (self.inner.config.log)(LogLevel::Error, &format!("The session failed: {reason}"));
                    return SessionState::Failed {
                        reason,
                        watch_in_transfer: Some(watch),
                    };
                }
                Outcome::Bounced { pause, lasted } => {
                    if lasted >= policy.stable_after {
                        failures = 0;
                    }
                    (pause, "The connection is starting again.".to_string(), false)
                }
                Outcome::Dropped {
                    reason,
                    lasted,
                    after_hello,
                } => {
                    self.inner.log(&reason);
                    if self.accounts.is_some() {
                        // The Galaxy Watch6 Classic drops the first connection of a phone transfer after its
                        // hello (2026-11-28, 23:22). The second one works.
                        if !after_hello || transfer_repeated {
                            return failed(reason);
                        }
                        transfer_repeated = true;
                        self.inner
                            .log("The watch closed the phone transfer before the sync. Trying once more.");
                    } else if attempt == 1 && lasted.is_none() && !self.options.retry_first {
                        return failed(reason);
                    }
                    if lasted.is_some_and(|d| d >= policy.stable_after) {
                        failures = 0;
                    }
                    failures += 1;
                    if !policy.enabled {
                        return failed(reason);
                    }
                    if policy.max_attempts.is_some_and(|max| failures >= max) {
                        let times = if failures == 1 {
                            "1 attempt".into()
                        } else {
                            format!("{failures} attempts")
                        };
                        return failed(format!("{reason} OpenBridge gave up after {times}."));
                    }
                    (policy.delay_after(failures), reason, true)
                }
            };
            self.inner.log(&format!("Attempt {} in {} ms", attempt + 1, delay.as_millis()));
            self.inner.publish(SessionState::Reconnecting {
                attempt: attempt + 1,
                delay,
                reason,
            });
            if self.wait(delay, may_skip) {
                break;
            }
        }
        SessionState::Idle
    }

    fn stopped(&self) -> bool {
        self.run.stopped.load(Ordering::SeqCst)
    }

    /// Waits between two attempts. True when the run must stop.
    fn wait(&self, delay: Duration, may_skip: bool) -> bool {
        let until = Instant::now() + delay;
        // Something changed while the attempt was failing, such as Bluetooth coming on: try again at once.
        // Several such calls count once.
        let mut skip = false;
        while let Ok(command) = self.inbox.try_recv() {
            skip |= matches!(command, Command::RetryNow);
        }
        if skip && may_skip {
            return self.stopped();
        }
        while !self.stopped() {
            match self.inbox.recv_timeout(until.saturating_duration_since(Instant::now())) {
                Ok(Command::RetryNow) if may_skip => return self.stopped(),
                Ok(_) => {}
                Err(_) => return self.stopped(),
            }
        }
        true
    }

    fn attempt(&mut self, attempt: u32) -> Outcome {
        let config = &self.inner.config;
        let factory = &self.run.factory;
        let session = self.inner.sessions.fetch_add(1, Ordering::Relaxed) + 1;
        self.inner.publish(SessionState::Connecting { attempt, handshake: false });
        self.inner.log(&format!(
            "Connecting to {} (attempt {attempt}, session s{session})",
            factory.describe()
        ));

        let mut handshake = self.options.handshake.clone();
        if self.options.transfer_accounts.is_some() {
            handshake.is_migrating = self.accounts.is_some();
        }
        let identity = (config.identity)();
        if !identity.is_valid() {
            return Outcome::Fatal("The node id or the name of this phone is not valid.".into());
        }
        if self.stopped() {
            return Outcome::Stopped;
        }
        let stream = match factory.open() {
            Ok(stream) if self.stopped() => {
                (stream.closer)();
                return Outcome::Stopped;
            }
            Ok(stream) => stream,
            Err(_) if self.stopped() => return Outcome::Stopped,
            Err(e) if e.kind() == io::ErrorKind::PermissionDenied => {
                return Outcome::Fatal(format!("OpenBridge does not have the permission to connect ({e})."));
            }
            Err(e) => {
                self.inner.log(&format!("The link did not open: {e}"));
                return Outcome::no_link(open_error(&e));
            }
        };

        let commands = self.run.commands.clone();
        let started = WearConnection::start(
            stream,
            ConnectionConfig {
                seq_ids: config.seq_ids.clone(),
                rpc_sequence: config.rpc_sequence.clone(),
                transfer_accounts: self.accounts.clone(),
                log: config.log.clone(),
                on_event: Arc::new(move |event| {
                    let _ = commands.send(Command::Connection(session, event));
                }),
                // The watch's answer to the account check holds the names of its accounts.
                tap: self.accounts.is_none().then(|| LinkTap::new(self.inner.taps.clone(), session)),
                ..handshake.connection_config(&identity)
            },
            config.listener.clone(),
        );
        let conn = match started {
            Ok(conn) => CloseOnDrop { conn, inner: self.inner },
            Err(e) => return Outcome::no_link(CloseReason::Internal(e.to_string()).to_string()),
        };
        self.inner.publish(SessionState::Connecting { attempt, handshake: true });
        self.follow(&conn.conn, session, millis(handshake.handshake_timeout_millis))
    }

    /// Follows a connection to its end.
    fn follow(&mut self, conn: &Arc<WearConnection>, session: u32, timeout: Option<Duration>) -> Outcome {
        let deadline = timeout.map(|t| Instant::now() + t);
        let mut since: Option<Instant> = None;
        loop {
            let command = match deadline.filter(|_| since.is_none()) {
                Some(deadline) => self.inbox.recv_timeout(deadline.saturating_duration_since(Instant::now())),
                None => self.inbox.recv().map_err(|_| RecvTimeoutError::Disconnected),
            };
            if self.stopped() {
                return self.stop(conn);
            }
            match command {
                Err(RecvTimeoutError::Disconnected) | Ok(Command::Stop) => return self.stop(conn),
                Err(RecvTimeoutError::Timeout) => {
                    let what = match conn.remote() {
                        Some(_) => "The watch did not finish the phone transfer",
                        None => "The watch did not answer the greeting",
                    };
                    let seconds = timeout.unwrap_or_default().as_secs_f32();
                    return Outcome::no_link(format!("{what} within {seconds} seconds."));
                }
                Ok(Command::Bounce(_)) if self.accounts.is_some() => {
                    self.inner.log("A phone transfer is running, so the connection stays.");
                }
                Ok(Command::Bounce(pause)) => {
                    self.forget_connection();
                    conn.close_gracefully(GRACEFUL_CLOSE);
                    return Outcome::Bounced {
                        pause,
                        lasted: since.map_or(Duration::ZERO, |t| t.elapsed()),
                    };
                }
                Ok(Command::Connection(of, ConnectionEvent::Handshake(remote))) if of == session && since.is_none() => {
                    since = Some(Instant::now());
                    self.accounts = None;
                    self.inner.log(&format!(
                        "Connected to node {} ({})",
                        remote.id.as_deref().unwrap_or("without id"),
                        remote.name.as_deref().unwrap_or("without name"),
                    ));
                    *lock(&self.inner.connection) = Some(conn.clone());
                    self.inner.publish(SessionState::Connected {
                        peer_node: remote.id.clone(),
                        remote,
                    });
                }
                Ok(Command::Connection(of, ConnectionEvent::Closed(reason))) if of == session => {
                    self.forget_connection();
                    if let (None, CloseReason::TransferMode { peer }) = (since, &reason) {
                        return Outcome::TransferMode {
                            watch: *peer,
                            reason: reason.to_string(),
                        };
                    }
                    let text = match reason {
                        CloseReason::PeerClosed if since.is_none() => {
                            "The watch closed the connection before the handshake was complete.".into()
                        }
                        _ => reason.to_string(),
                    };
                    let refused = matches!(reason, CloseReason::TransferRefused(_));
                    return Outcome::Dropped {
                        reason: text,
                        lasted: since.map(|t| t.elapsed()),
                        after_hello: conn.remote().is_some() && !refused,
                    };
                }
                Ok(_) => {}
            }
        }
    }

    fn stop(&self, conn: &WearConnection) -> Outcome {
        self.forget_connection();
        conn.close_gracefully(GRACEFUL_CLOSE);
        self.inner.log("The session is closed.");
        Outcome::Stopped
    }

    fn forget_connection(&self) {
        *lock(&self.inner.connection) = None;
    }
}

/// A connection must not outlive its attempt, however that ends.
struct CloseOnDrop<'a> {
    conn: Arc<WearConnection>,
    inner: &'a Inner,
}

impl Drop for CloseOnDrop<'_> {
    fn drop(&mut self) {
        *lock(&self.inner.connection) = None;
        self.conn.close();
        // The listener hears of this end before the next connection starts.
        self.conn.wait_closed(GRACEFUL_CLOSE);
    }
}

fn open_error(e: &io::Error) -> String {
    use io::ErrorKind::*;
    // Android's only message for an RFCOMM connection that failed, whatever the cause.
    let android = "read failed, socket might closed or timeout";
    match e.kind() {
        TimedOut | ConnectionRefused | HostUnreachable | NetworkUnreachable => {}
        _ if e.to_string().contains(android) => {}
        // The factory says it in words for a person.
        _ => return e.to_string(),
    }
    "The watch did not answer. It may be off or out of range.".into()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::MemoryStore;

    fn store(entries: &[(&str, &str)]) -> Arc<MemoryStore> {
        let store = MemoryStore::default();
        entries.iter().for_each(|(k, v)| store.put(k, Some(v)));
        Arc::new(store)
    }

    #[test]
    fn a_node_id_is_made_once() {
        let kv = store(&[]);
        let first = NodeIdentityStore::new(kv.clone()).load();
        assert!(first.is_valid() && first.node_id.len() == 8);
        assert_eq!(
            (first.name.as_str(), first.peer_android_id, &first.network_id),
            ("OpenBridge", 0, &None)
        );
        assert_eq!(NodeIdentityStore::new(kv.clone()).load(), first);
        assert_eq!(kv.get("node_id"), Some(first.node_id));
        assert_ne!(random_node_id(64), random_node_id(64));
    }

    #[test]
    fn a_stored_node_id_is_normalized_or_replaced() {
        let kv = store(&[("node_id", " ABCDEF01 ")]);
        assert_eq!(NodeIdentityStore::new(kv.clone()).load().node_id, "abcdef01");
        assert_eq!(kv.get("node_id").as_deref(), Some("abcdef01"));
        let kv = store(&[("node_id", "123e4567-e89b-12d3-a456-426614174000")]);
        let id = NodeIdentityStore::new(kv.clone()).load().node_id;
        assert!(valid_node_id(&id));
        assert_eq!(kv.get("node_id"), Some(id));
        assert_eq!(normalize_node_id("not-hex"), None);
        assert_eq!(normalize_node_id("  AB12 ").as_deref(), Some("ab12"));
    }

    #[test]
    fn an_edited_identity_is_kept() {
        let kv = store(&[]);
        let identities = NodeIdentityStore::new(kv.clone());
        let edited = NodeIdentity {
            name: "Pixel 9".into(),
            peer_android_id: 0x1234,
            network_id: Some("cafe".into()),
            ..identities.load()
        };
        assert!(identities.save(&edited));
        assert_eq!(kv.get("peer_android_id").as_deref(), Some("4660"));
        assert_eq!(NodeIdentityStore::new(kv.clone()).load(), edited);
        assert!(!identities.save(&NodeIdentity::new("XYZ")));
        assert!(!identities.save(&NodeIdentity {
            name: String::new(),
            ..edited.clone()
        }));
        let new = identities.regenerate(16);
        assert_eq!((new.node_id.len(), new.name.as_str()), (16, "Pixel 9"));
        assert_eq!(identities.load(), new);
        assert!(identities.save(&NodeIdentity { network_id: None, ..new }));
        assert_eq!(kv.get("network_id"), None);
    }

    #[test]
    fn sequence_ids_only_rise() {
        let kv = store(&[("seq_id:bad", "not a number"), ("seq_id:negative", "-7"), ("seq_id:c", "12")]);
        let ids = SeqIdStore::new(kv.clone());
        assert_eq!(
            (ids.current("a"), ids.next("a", 0), ids.next("a", 0), ids.current("a")),
            (0, 1, 2, 2)
        );
        assert_eq!((ids.next("a", 40), ids.next("a", 5), ids.next("a", 99)), (41, 42, 100));
        assert_eq!((ids.current("bad"), ids.current("negative"), ids.current("c")), (0, 0, 12));
        assert_eq!(ids.next("bad", 0), 1);
        // After a restart.
        assert_eq!(SeqIdStore::new(kv.clone()).next("a", 0), 101);
        assert_eq!(kv.get("seq_id:a").as_deref(), Some("101"));
    }

    #[test]
    #[should_panic(expected = "used up")]
    fn sequence_ids_do_not_wrap() {
        SeqIdStore::new(store(&[("seq_id:a", "9223372036854775807")])).next("a", 0);
    }

    #[test]
    fn each_process_takes_the_next_generation_and_counts_from_one() {
        let kv = store(&[]);
        let first = RpcSequence::new(&*kv);
        assert_eq!((first.generation(), first.next_id(), first.next_id()), (2, 1, 2));
        let second = RpcSequence::new(&*kv);
        assert_eq!((second.generation(), second.next_id(), first.next_id()), (3, 1, 3));
        assert_eq!(kv.get("rpc_generation").as_deref(), Some("3"));
        for (stored, next) in [("not a number", 2), ("-3", 2), ("9", 10), ("2147483647", 2)] {
            assert_eq!(
                RpcSequence::new(&*store(&[("rpc_generation", stored)])).generation(),
                next,
                "{stored}"
            );
        }
    }

    #[test]
    fn the_default_handshake_is_the_one_the_watch_accepted() {
        let c = HandshakeConfig::default();
        assert_eq!(c.handshake_timeout_millis, Some(30_000));
        let config = c.connection_config(&NodeIdentity::new("0b1d9e00"));
        assert_eq!(config.connect, microg_connect("0b1d9e00", "OpenBridge"));
        assert_eq!(
            (config.sync_start_version, config.cloud_seq_id, config.rpc_generation),
            (2, Some(1), 1)
        );
        assert!(config.send_connect_first && config.send_sync_start && config.heartbeat_after_rpc);
        assert!(!config.heartbeat_after_handshake);
        assert_eq!(
            (config.heartbeat_interval, config.peer_timeout, config.max_outbound_piece),
            (None, None, None)
        );
    }

    #[test]
    fn every_handshake_setting_reaches_the_connection() {
        let c = HandshakeConfig {
            sync_start_version: 9,
            unknown4: None,
            peer_version: Some(4),
            peer_minimum_version: Some(2),
            send_connect_first: false,
            is_migrating: true,
            send_sync_start: false,
            heartbeat_after_handshake: true,
            cloud_seq_id: None,
            heartbeat_after_rpc: false,
            heartbeat_interval_millis: Some(5_000),
            peer_timeout_millis: Some(0),
            rpc_generation: 3,
            max_outbound_piece_size: Some(1_024),
            handshake_timeout_millis: None,
        };
        let identity = NodeIdentity {
            peer_android_id: 42,
            network_id: Some("net".into()),
            name: "Watchless".into(),
            ..NodeIdentity::new("ff")
        };
        let config = c.connection_config(&identity);
        let expected = Connect {
            id: Some("ff".into()),
            name: Some("Watchless".into()),
            peer_android_id: Some(42),
            unknown4: None,
            peer_version: Some(4),
            peer_minimum_version: Some(2),
            network_id: Some("net".into()),
            is_migrating: Some(true),
        };
        assert_eq!(config.connect, expected);
        assert_eq!(
            (config.sync_start_version, config.cloud_seq_id, config.rpc_generation),
            (9, None, 3)
        );
        assert!(!config.send_connect_first && !config.send_sync_start && !config.heartbeat_after_rpc);
        assert!(config.heartbeat_after_handshake);
        assert_eq!(config.heartbeat_interval, Some(Duration::from_secs(5)));
        assert_eq!((config.peer_timeout, config.max_outbound_piece), (None, Some(1_024)));
    }

    #[test]
    fn the_wait_doubles_up_to_a_minute() {
        let policy = ReconnectPolicy::default();
        let seconds: Vec<_> = (1..=8).map(|n| policy.delay_after(n).as_secs()).collect();
        assert_eq!(seconds, [1, 2, 4, 8, 16, 32, 60, 60]);
        assert_eq!(policy.delay_after(u32::MAX).as_secs(), 60);
        let none = ReconnectPolicy {
            initial_delay: Duration::ZERO,
            ..policy
        };
        assert_eq!(none.delay_after(3), Duration::ZERO);
    }

    #[test]
    fn a_link_error_reads_as_a_sentence() {
        let no_answer = "The watch did not answer. It may be off or out of range.";
        let android = "read failed, socket might closed or timeout, read ret: -1";
        assert_eq!(open_error(&io::Error::other(android)), no_answer);
        assert_eq!(open_error(&io::ErrorKind::TimedOut.into()), no_answer);
        assert_eq!(open_error(&io::Error::other("odd")), "odd");
    }
}
