//! One data-layer connection over a byte stream.
//!
//! A reader thread decodes the messages and calls the listener, in wire order. A writer thread is the only
//! one that writes, so frames never mix. Senders put encoded batches in a bounded queue between the two.

use std::any::Any;
use std::collections::{HashMap, VecDeque};
use std::io::{self, Read, Write};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock, PoisonError, Weak};
use std::thread::{self, ThreadId};
use std::time::{Duration, Instant};

use crate::assets::{file_pieces, Asset};
use crate::channels::{self, Action, Channels};
use crate::digest::digest;
use crate::frame::{frames, Frame, FrameError, FrameReader, MAX_FRAME, MAX_SKIPPED_FRAME};
use crate::lock;
use crate::pieces::{encode_root, Assemblies, PieceEncoder, Problem, ProblemKind};
use crate::proto::{
    AccountMatch, AckAsset, AppKey, AppKeys, ChannelRequest, Connect, ControlMessage, Heartbeat, Operation, Request, RootMessage, SetAsset,
    SyncStart, SyncTableEntry,
};
use crate::session::RpcSequence;
use crate::tap::{Direction, LinkTap};
use crate::{ChannelInfo, ChannelKey, Closed, Conn, Connection, Listener, LogFn, LogLevel, Stream};

/// Senders wait while more than this is queued.
pub const MAX_QUEUED_BYTES: usize = 4 * 1024 * 1024;
pub const MAX_QUEUED_BATCHES: usize = 256;
/// The reader thread never waits (see [`WearConnection::enqueue`]). Past this limit the peer has stopped
/// reading, and the connection ends.
const MAX_QUEUED_BY_READER: usize = 64 * 1024 * 1024;
const MAX_BATCHES_BY_READER: usize = 65_536;

/// `ControlMessage.type` of the account check of a phone transfer.
const ACCOUNT_MATCHING: i32 = 5;
/// `Request.priority` of a stock node for ordinary work.
const PRIORITY_NORMAL: i32 = 1;

type ThreadBody = Box<dyn FnOnce(&Arc<WearConnection>) + Send>;

static NEXT_ID: AtomicU64 = AtomicU64::new(1);

/// Why a connection ended. Its text is for a person.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CloseReason {
    /// This side closed it.
    Local,
    PeerClosed,
    /// The link failed, with the system's message.
    Lost(String),
    /// A frame claimed this impossible length.
    OutOfStep(u32),
    PeerSilent(Duration),
    /// The peer does not read what we send.
    PeerStuck,
    /// The two sides disagree about whether this is a phone transfer.
    TransferMode {
        peer: bool,
    },
    /// The peer refused the phone transfer. The same exchange again cannot change its answer.
    TransferRefused(&'static str),
    Internal(String),
}

impl std::fmt::Display for CloseReason {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Local => f.write_str("The connection was closed."),
            Self::PeerClosed => f.write_str("The watch closed the connection."),
            Self::Lost(e) => write!(f, "The connection to the watch was lost ({e})."),
            Self::OutOfStep(n) => write!(f, "The watch sent data that cannot be read (a frame of {n} bytes)."),
            Self::PeerSilent(d) => write!(f, "The watch sent nothing for {} seconds.", d.as_secs_f32()),
            Self::PeerStuck => f.write_str("The watch stopped reading."),
            Self::TransferMode { peer: true } => f.write_str("The watch is waiting for a phone transfer."),
            Self::TransferMode { peer: false } => f.write_str("The watch is not in phone transfer mode."),
            Self::TransferRefused(why) => f.write_str(why),
            Self::Internal(e) => write!(f, "OpenBridge had an internal error ({e})."),
        }
    }
}

/// What the owner of a connection hears, besides the listener.
#[derive(Clone, Debug)]
pub enum ConnectionEvent {
    /// The watch waits for a phone transfer, and it has begun.
    Transfer,
    /// The listener has handled the handshake, so its messages are queued before any other.
    Handshake(Connect),
    Problem(Problem),
    /// The last event. The listener has heard of the end.
    Closed(CloseReason),
}

pub type SeqIdFn = Arc<dyn Fn(&str) -> i64 + Send + Sync>;

/// The settings of one connection. The defaults are microG's where it has a value, and "off" elsewhere.
pub struct ConnectionConfig {
    /// Our hello. Its id is the local node.
    pub connect: Connect,
    /// Speak first, in the transfer mode of [`Self::connect`]. False: wait for the peer's `Connect` and answer in
    /// its mode. A watch that waits for a phone transfer gives it up, and forgets this phone, when it is
    /// greeted in the other mode.
    pub send_connect_first: bool,
    pub send_sync_start: bool,
    pub sync_start_version: i32,
    pub heartbeat_after_handshake: bool,
    /// The value of the leading `cloud` entry of the sync table. `None` leaves the entry out.
    pub cloud_seq_id: Option<i64>,
    /// The sequence id to tell the peer for a node.
    pub seq_ids: SeqIdFn,
    /// Answer every RPC with an empty `Heartbeat`.
    pub heartbeat_after_rpc: bool,
    /// Send a `Heartbeat` after this long without sending.
    pub heartbeat_interval: Option<Duration>,
    /// Close the link after this long without receiving.
    pub peer_timeout: Option<Duration>,
    /// Numbers the RPCs over every connection. `None` is microG's counter from 1 on each connection with the
    /// generation `rpc_generation`; a stock watch takes that only once.
    pub rpc_sequence: Option<Arc<RpcSequence>>,
    pub rpc_generation: i32,
    /// Split messages into pieces of at most this many bytes.
    pub max_outbound_piece: Option<usize>,
    pub max_frame: u32,
    pub max_skipped_frame: u32,
    pub log: LogFn,
    pub on_event: Arc<dyn Fn(ConnectionEvent) + Send + Sync>,
    pub tap: Option<LinkTap>,
}

impl ConnectionConfig {
    pub fn new(connect: Connect) -> Self {
        Self {
            connect,
            send_connect_first: true,
            send_sync_start: true,
            sync_start_version: 2,
            heartbeat_after_handshake: false,
            cloud_seq_id: Some(1),
            seq_ids: Arc::new(|_| 0),
            heartbeat_after_rpc: true,
            heartbeat_interval: None,
            peer_timeout: None,
            rpc_sequence: None,
            rpc_generation: 1,
            max_outbound_piece: None,
            max_frame: MAX_FRAME,
            max_skipped_frame: MAX_SKIPPED_FRAME,
            log: Arc::new(|_, _| {}),
            on_event: Arc::new(|_| {}),
            tap: None,
        }
    }
}

/// The hello of microG: the values a stock watch accepted on 2026-11-28.
pub fn microg_connect(node: &str, name: &str) -> Connect {
    Connect {
        id: Some(node.into()),
        name: Some(name.into()),
        peer_android_id: Some(0),
        unknown4: Some(3),
        peer_version: Some(1),
        network_id: Some(node.into()),
        ..Default::default()
    }
}

/// The batches that wait for the writer. A batch is the frames of one message.
#[derive(Default)]
struct Outbox {
    batches: VecDeque<Vec<u8>>,
    bytes: usize,
    /// How many batches were ever queued and written.
    queued: u64,
    written: u64,
    /// The reader thread queued more than a peer that reads could leave.
    stuck: bool,
    closed: bool,
    reason: Option<CloseReason>,
}

/// See the module. It lives until it is closed: its threads hold it.
pub struct WearConnection {
    id: u64,
    me: Weak<WearConnection>,
    config: ConnectionConfig,
    listener: Arc<dyn Listener>,
    encoder: PieceEncoder,
    outbox: Mutex<Outbox>,
    /// The writer waits here for a batch.
    ready: Condvar,
    /// Senders wait here for room, and [`WearConnection::close_gracefully`] for the last write.
    progress: Condvar,
    channels: Mutex<Channels>,
    peer: OnceLock<Connect>,
    advertised: Mutex<HashMap<String, i64>>,
    /// Our `Connect` is sent, in this transfer mode.
    greeted: OnceLock<bool>,
    /// The frames of this link hold the names of accounts: the taps do not hear them.
    private: AtomicBool,
    established: AtomicBool,
    rpc_ids: AtomicI32,
    channel_ids: AtomicI32,
    reader: OnceLock<ThreadId>,
    started: Instant,
    /// Milliseconds after `started`.
    last_received: AtomicU64,
    bytes_in: AtomicU64,
    bytes_out: AtomicU64,
    closer: Arc<dyn Fn() + Send + Sync>,
    /// How many of the two threads have not ended.
    unfinished: Mutex<u8>,
    finished: Condvar,
}

impl WearConnection {
    /// Starts the two threads. Our `Connect` goes first when the settings say so. After an error the link is
    /// closed, and the listener hears nothing.
    pub fn start(stream: Stream, config: ConnectionConfig, listener: Arc<dyn Listener>) -> io::Result<Arc<Self>> {
        let Stream { reader, writer, closer } = stream;
        let conn = Arc::new_cyclic(|me| Self {
            id: NEXT_ID.fetch_add(1, Ordering::Relaxed),
            me: me.clone(),
            listener,
            encoder: PieceEncoder::new(config.max_outbound_piece),
            outbox: Mutex::default(),
            ready: Condvar::new(),
            progress: Condvar::new(),
            channels: Mutex::default(),
            peer: OnceLock::new(),
            advertised: Mutex::default(),
            greeted: OnceLock::new(),
            private: AtomicBool::new(false),
            established: AtomicBool::new(false),
            rpc_ids: AtomicI32::new(0),
            channel_ids: AtomicI32::new(0),
            reader: OnceLock::new(),
            started: Instant::now(),
            last_received: AtomicU64::new(0),
            bytes_in: AtomicU64::new(0),
            bytes_out: AtomicU64::new(0),
            closer,
            unfinished: Mutex::new(2),
            finished: Condvar::new(),
            config,
        });
        if conn.config.send_connect_first {
            conn.greet();
        }
        let spawn = |name: &str, body: ThreadBody| {
            let c = conn.clone();
            let result = thread::Builder::new().name(name.into()).spawn(move || {
                if let Err(panic) = catch_unwind(AssertUnwindSafe(|| body(&c))) {
                    c.shutdown(CloseReason::Internal(panic_text(&*panic)));
                }
                if c.reader.get() == Some(&thread::current().id()) {
                    // The last thing the reader does, so no callback comes after it.
                    let _ = catch_unwind(AssertUnwindSafe(|| c.tell_end()));
                }
                *lock(&c.unfinished) -= 1;
                c.finished.notify_all();
            });
            result.map(|_| ())
        };
        let started = spawn("wear-writer", Box::new(move |c| c.write_loop(writer)))
            .and_then(|()| spawn("wear-reader", Box::new(move |c| c.read_loop(reader))));
        if let Err(e) = started {
            conn.shutdown(CloseReason::Internal(e.to_string()));
            return Err(e);
        }
        Ok(conn)
    }

    /// The peer's `Connect`, once it arrived.
    pub fn remote(&self) -> Option<&Connect> {
        self.peer.get()
    }

    /// Sends our `Connect` if it is not sent yet, for a peer that says nothing.
    pub fn greet(&self) {
        self.send_connect(self.config.connect.is_migrating == Some(true));
    }

    /// The handshake is complete and the link is open.
    pub fn is_established(&self) -> bool {
        self.established.load(Ordering::Acquire) && self.is_open()
    }

    pub fn channels(&self) -> Vec<ChannelInfo> {
        lock(&self.channels).list()
    }

    /// Opens a channel to the peer.
    pub fn open_channel(&self, path: &str, app: &AppKey) -> Result<ChannelInfo, Closed> {
        let info = lock(&self.channels).open(path, app);
        let control = crate::proto::ChannelControlRequest {
            package_name: app.package_name.clone(),
            signature_digest: app.signature_digest.clone(),
            path: Some(path.into()),
            ..channels::control(&info, channels::OPEN)
        };
        let sent = self.send_channel(&info, 0, || Some(channels::control_request(control)));
        if sent.is_err() {
            lock(&self.channels).remove(info.key);
        }
        sent.map(|()| info)
    }

    /// Sends data on a channel. `last` ends our side of it. A stock peer takes at most 65536 bytes in one
    /// message, and the next message only after its answer to this one.
    pub fn send_channel_data(&self, channel: ChannelKey, data: &[u8], last: bool) -> Result<(), Closed> {
        let info = lock(&self.channels).list().into_iter().find(|c| c.key == channel).ok_or(Closed)?;
        let mut open = true;
        self.send_channel(&info, data.len(), || {
            // Numbered in the queue's lock, so the order on the wire is the order of the numbers.
            let next = lock(&self.channels).next_data(channel, last);
            open = next.is_some();
            next.map(|(info, id)| channels::data_request(&info, id, data.to_vec(), last))
        })?;
        if open {
            Ok(())
        } else {
            Err(Closed)
        }
    }

    /// Closes the link. What is still queued is lost.
    pub fn close(&self) {
        self.shutdown(CloseReason::Local);
    }

    /// Closes the open channels, waits for the writer to send that, and closes the link. The data layer has
    /// no goodbye message.
    pub fn close_gracefully(&self, timeout: Duration) {
        let deadline = Instant::now() + timeout;
        let open = self.channels();
        for channel in &open {
            // Without waiting for room: a peer that does not read must not hold up the end. The listener
            // hears of the close at the end of the link.
            let _ = self.enqueue(false, 0, || Some(self.channel_batch(channel, close_request(channel, 0))));
        }
        if !open.is_empty() {
            let outbox = lock(&self.outbox);
            let last = outbox.queued;
            let left = deadline.saturating_duration_since(Instant::now());
            let _unused = self.progress.wait_timeout_while(outbox, left, |o| !o.closed && o.written < last);
        }
        self.close();
        self.wait_closed(deadline.saturating_duration_since(Instant::now()));
    }

    /// Waits until the threads ended and the listener heard of the end. False after `timeout`.
    pub fn wait_closed(&self, timeout: Duration) -> bool {
        let unfinished = lock(&self.unfinished);
        let (left, _) = self
            .finished
            .wait_timeout_while(unfinished, timeout, |n| *n > 0)
            .unwrap_or_else(PoisonError::into_inner);
        *left == 0
    }

    // ---- sending

    /// Queues the batch that `build` makes, which runs in the queue's lock once there is room for about
    /// `size` bytes. A number that `build` takes is thus in wire order, and none is lost on a closed link.
    /// `build` may answer `None` for "nothing to send".
    ///
    /// `wait` is whether the caller may wait for room. The reader thread never does. The peer may read again
    /// only once we read what it sent: if both sides waited for the other to read, neither would. What a
    /// callback sends is bounded by [`MAX_QUEUED_BY_READER`] instead. Past it, sends fail, and the reader
    /// ends the connection once the callback has returned. It cannot end it here, because the listener may
    /// hold a lock that its `on_disconnected` takes.
    fn enqueue(&self, wait: bool, size: usize, build: impl FnOnce() -> Option<Vec<u8>>) -> Result<(), Closed> {
        let mut outbox = lock(&self.outbox);
        if !wait || self.reader.get() == Some(&thread::current().id()) {
            let bytes = outbox.bytes > 0 && outbox.bytes + size > MAX_QUEUED_BY_READER;
            outbox.stuck |= bytes || outbox.batches.len() >= MAX_BATCHES_BY_READER;
            if outbox.stuck {
                return Err(Closed);
            }
        } else {
            let full = |o: &mut Outbox| {
                let bytes = o.bytes > 0 && o.bytes + size > MAX_QUEUED_BYTES;
                !o.closed && (bytes || o.batches.len() >= MAX_QUEUED_BATCHES)
            };
            outbox = self.progress.wait_while(outbox, full).unwrap_or_else(PoisonError::into_inner);
        }
        if outbox.closed {
            return Err(Closed);
        }
        if let Some(batch) = build() {
            outbox.bytes += batch.len();
            outbox.queued += 1;
            outbox.batches.push_back(batch);
            self.ready.notify_one();
        }
        Ok(())
    }

    fn send_channel(&self, info: &ChannelInfo, size: usize, body: impl FnOnce() -> Option<ChannelRequest>) -> Result<(), Closed> {
        self.enqueue(true, size, || body().map(|b| self.channel_batch(info, b)))
    }

    /// A channel message as the watch's Play services sends its own: the six fields it requires are there
    /// even when empty, and the generation 0 makes the peer deliver it at once instead of through its
    /// reordering queue. Called in the queue's lock, for the order of the ids.
    fn channel_batch(&self, info: &ChannelInfo, body: ChannelRequest) -> Vec<u8> {
        let request_id = match &self.config.rpc_sequence {
            Some(sequence) => sequence.next_id(),
            None => self.channel_ids.fetch_add(1, Ordering::Relaxed) + 1,
        };
        let request = Request {
            request: Some(body),
            request_id: Some(request_id),
            package_name: Some(info.package_name.clone().unwrap_or_default()),
            signature_digest: Some(info.signature_digest.clone().unwrap_or_default()),
            target_node_id: Some(self.peer_node_id().unwrap_or_default()),
            unknown5: Some(0),
            path: Some(String::new()),
            source_node_id: Some(self.local_node_id()),
            priority: Some(PRIORITY_NORMAL),
            generation: Some(0),
            raw_data: None,
        };
        self.encoder.encode(RootMessage {
            channel_request: Some(request),
            ..Default::default()
        })
    }

    // The sends of the connection itself ignore a closed link: the reader notices it on its own.

    /// Returns the mode our `Connect` went out in, now or before.
    fn send_connect(&self, migrating: bool) -> bool {
        *self.greeted.get_or_init(|| {
            let mut connect = self.config.connect.clone();
            if migrating != (connect.is_migrating == Some(true)) {
                connect.is_migrating = migrating.then_some(true);
            }
            let _ = self.send(RootMessage {
                connect: Some(connect),
                ..Default::default()
            });
            migrating
        })
    }

    fn tap(&self) -> Option<&LinkTap> {
        self.config.tap.as_ref().filter(|_| !self.private.load(Ordering::Relaxed))
    }

    fn send_heartbeat(&self) {
        let _ = self.send(heartbeat());
    }

    fn send_account_match(&self, operation: Operation) {
        let account_match = AccountMatch {
            operation: Some(operation as i32),
            accounts: Vec::new(),
        };
        let control = ControlMessage {
            r#type: Some(ACCOUNT_MATCHING),
            account_match: Some(account_match),
        };
        let _ = self.send(RootMessage {
            control_message: Some(control),
            ..Default::default()
        });
    }

    fn sync_start(&self, peer: &str) -> SyncStart {
        let local = self.local_node_id();
        let mut nodes = vec![local.as_str()];
        if !peer.is_empty() && peer != local {
            nodes.push(peer);
        }
        let entry = |key: &str, value| SyncTableEntry {
            key: Some(key.into()),
            value: Some(value),
        };
        let mut table: Vec<_> = self.config.cloud_seq_id.map(|v| entry("cloud", v)).into_iter().collect();
        for node in nodes {
            let value = (self.config.seq_ids)(node);
            lock(&self.advertised).insert(node.into(), value);
            table.push(entry(node, value));
        }
        SyncStart {
            received_seq_id: Some(-1),
            sync_table: table,
            version: Some(self.config.sync_start_version),
        }
    }

    // ---- the writer thread

    fn write_loop(&self, mut writer: Box<dyn Write + Send>) {
        let mut last_sent = Instant::now();
        while let Some(batch) = self.next_batch(last_sent) {
            if let Some(tap) = self.tap() {
                frames(&batch).for_each(|f| tap.frame(Direction::Tx, f));
            }
            if let Err(e) = writer.write_all(&batch).and_then(|()| writer.flush()) {
                self.shutdown(CloseReason::Lost(e.to_string()));
                return;
            }
            last_sent = Instant::now();
            self.bytes_out.fetch_add(batch.len() as u64, Ordering::Relaxed);
            lock(&self.outbox).written += 1;
            self.progress.notify_all();
        }
    }

    /// Waits for a batch, and for the heartbeat and the peer timeout in between. `None` ends the writer.
    fn next_batch(&self, last_sent: Instant) -> Option<Vec<u8>> {
        let mut outbox = lock(&self.outbox);
        loop {
            if outbox.closed {
                return None;
            }
            let mut wait = Duration::MAX;
            if let Some(timeout) = self.config.peer_timeout {
                let received = self.started + Duration::from_millis(self.last_received.load(Ordering::Relaxed));
                wait = timeout.saturating_sub(received.elapsed());
                if wait.is_zero() {
                    drop(outbox);
                    self.shutdown(CloseReason::PeerSilent(timeout));
                    return None;
                }
            }
            if let Some(batch) = outbox.batches.pop_front() {
                outbox.bytes -= batch.len();
                self.progress.notify_all();
                return Some(batch);
            }
            if let Some(interval) = self.config.heartbeat_interval {
                let idle = interval.saturating_sub(last_sent.elapsed());
                if self.established.load(Ordering::Acquire) {
                    if idle.is_zero() {
                        // It does not pass through the queue, so it counts as queued here.
                        outbox.queued += 1;
                        return Some(self.encoder.encode(heartbeat()));
                    }
                    wait = wait.min(idle);
                } else {
                    wait = wait.min(interval);
                }
            }
            outbox = if wait == Duration::MAX {
                self.ready.wait(outbox).unwrap_or_else(PoisonError::into_inner)
            } else {
                self.ready.wait_timeout(outbox, wait).unwrap_or_else(PoisonError::into_inner).0
            };
        }
    }

    // ---- the reader thread

    fn read_loop(self: &Arc<Self>, input: Box<dyn Read + Send>) {
        let _ = self.reader.set(thread::current().id());
        let input = Counted { conn: self, input };
        let mut frames = FrameReader::with_limits(input, self.config.max_frame, self.config.max_skipped_frame);
        let mut inbound = Inbound {
            conn: self,
            parts: Assemblies::default(),
            stage: None,
        };
        let reason = loop {
            let frame = match frames.read() {
                Ok(frame) => frame,
                Err(FrameError::End) => break CloseReason::PeerClosed,
                Err(FrameError::OutOfStep(length)) => break CloseReason::OutOfStep(length),
                Err(FrameError::Io(e)) => break CloseReason::Lost(e.to_string()),
            };
            self.last_received
                .store(self.started.elapsed().as_millis() as u64, Ordering::Relaxed);
            if !self.is_open() {
                break CloseReason::Local;
            }
            if let Err(reason) = inbound.frame(frame) {
                break reason;
            }
            if lock(&self.outbox).stuck {
                break CloseReason::PeerStuck;
            }
        };
        self.shutdown(reason);
    }

    /// Calls the listener. Its panic is reported and goes no further.
    fn call<R>(&self, body: impl FnOnce(&dyn Listener, &Conn) -> R) -> Option<R> {
        let conn: Conn = self.me.upgrade()?;
        catch_unwind(AssertUnwindSafe(|| body(&*self.listener, &conn)))
            .map_err(|panic| {
                self.report(Problem::new(
                    ProblemKind::ListenerPanic,
                    format!("A listener failed: {}", panic_text(&*panic)),
                ));
            })
            .ok()
    }

    fn report(&self, problem: Problem) {
        (self.config.log)(LogLevel::Error, &problem.to_string());
        (self.config.on_event)(ConnectionEvent::Problem(problem));
    }

    fn log(&self, message: &str) {
        (self.config.log)(LogLevel::Info, message);
    }

    // ---- the end

    /// Closes the link, which ends both threads. The first reason counts.
    fn shutdown(&self, reason: CloseReason) {
        {
            let mut outbox = lock(&self.outbox);
            if outbox.closed {
                return;
            }
            outbox.closed = true;
            outbox.reason = Some(reason.clone());
            outbox.batches.clear();
            outbox.bytes = 0;
        }
        self.ready.notify_all();
        self.progress.notify_all();
        self.log(&format!(
            "Connection closed: {reason} It lasted {:.1} s, with {} bytes sent and {} received.",
            self.started.elapsed().as_secs_f32(),
            self.bytes_out.load(Ordering::Relaxed),
            self.bytes_in.load(Ordering::Relaxed),
        ));
        if let Err(panic) = catch_unwind(AssertUnwindSafe(|| (self.closer)())) {
            self.log(&format!("Closing the link failed: {}", panic_text(&*panic)));
        }
    }

    fn tell_end(&self) {
        let open = lock(&self.channels).clear();
        for channel in &open {
            self.call(|l, conn| l.on_channel_closed(conn, channel));
        }
        self.call(|l, conn| l.on_disconnected(conn));
        let reason = lock(&self.outbox).reason.clone().unwrap_or(CloseReason::Local);
        (self.config.on_event)(ConnectionEvent::Closed(reason));
    }
}

impl Connection for WearConnection {
    fn id(&self) -> u64 {
        self.id
    }

    fn is_open(&self) -> bool {
        !lock(&self.outbox).closed
    }

    fn local_node_id(&self) -> String {
        self.config.connect.id.clone().unwrap_or_default()
    }

    fn peer_node_id(&self) -> Option<String> {
        self.peer.get()?.id.clone()
    }

    fn advertised_seq_id(&self, node: &str) -> i64 {
        let told = lock(&self.advertised).get(node).copied();
        told.unwrap_or_else(|| (self.config.seq_ids)(node))
    }

    fn send(&self, message: RootMessage) -> Result<(), Closed> {
        let batch = self.encoder.encode(message);
        self.enqueue(true, batch.len(), || Some(batch))
    }

    /// Fails before the peer's `Connect` when `target` is `None`: the watch closes the link over a request
    /// without a target.
    fn send_rpc(&self, path: &str, data: &[u8], app: &AppKey, target: Option<&str>) -> Result<Request, Closed> {
        let mut request = Request {
            package_name: Some(app.package_name.clone().unwrap_or_default()),
            signature_digest: Some(app.signature_digest.clone().unwrap_or_default()),
            target_node_id: Some(target.map(Into::into).or_else(|| self.peer_node_id()).ok_or(Closed)?),
            // The watch requires this field and closes the link without it (seen on 2026-11-29).
            unknown5: Some(0),
            path: Some(path.into()),
            raw_data: Some(data.to_vec()),
            source_node_id: Some(self.local_node_id()),
            ..Default::default()
        };
        self.enqueue(true, data.len(), || {
            let (id, generation) = match &self.config.rpc_sequence {
                Some(sequence) => (sequence.next_id(), sequence.generation()),
                None => (self.rpc_ids.fetch_add(1, Ordering::Relaxed) + 1, self.config.rpc_generation),
            };
            (request.request_id, request.generation) = (Some(id), Some(generation));
            Some(self.encoder.encode(RootMessage {
                rpc_request: Some(request.clone()),
                ..Default::default()
            }))
        })?;
        Ok(request)
    }

    fn send_asset(&self, data: &[u8], owners: &[AppKey]) -> Result<String, Closed> {
        let digest = digest(data);
        let set_asset = SetAsset {
            digest: Some(digest.clone()),
            data: None,
            appkeys: Some(AppKeys { app_keys: owners.to_vec() }),
        };
        let announce = RootMessage {
            set_asset: Some(set_asset),
            has_asset: Some(true),
            ..Default::default()
        };
        let name = crate::digest::digest(&encode_root(announce.clone()));
        self.send(announce)?;
        for piece in file_pieces(&name, &digest, data) {
            self.send(RootMessage {
                file_piece: Some(piece),
                ..Default::default()
            })?;
        }
        Ok(digest)
    }

    fn close_channel(&self, channel: ChannelKey, error_code: i32) -> Result<(), Closed> {
        let removed = lock(&self.channels).remove(channel);
        match removed {
            Some(info) => self.send_channel(&info, 0, || Some(close_request(&info, error_code))),
            // The peer closed it first, or the link is gone.
            None if self.is_open() => Ok(()),
            None => Err(Closed),
        }
    }
}

/// Counts what arrives, whole frames or not.
struct Counted<'a> {
    conn: &'a WearConnection,
    input: Box<dyn Read + Send>,
}

impl Read for Counted<'_> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        let read = self.input.read(buffer)?;
        if self.conn.bytes_in.fetch_add(read as u64, Ordering::Relaxed) == 0 && read > 0 {
            let after = self.conn.started.elapsed().as_millis();
            self.conn.log(&format!("The watch sent its first {read} bytes after {after} ms."));
        }
        Ok(read)
    }
}

/// Where a phone transfer is. The sync starts only after the watch confirmed the accounts.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Stage {
    Accounts,
    Confirmation,
    Sync,
}

/// The state of the reader thread.
struct Inbound<'a> {
    conn: &'a WearConnection,
    parts: Assemblies,
    /// `None` outside a phone transfer, and once its account check is done.
    stage: Option<Stage>,
}

impl Inbound<'_> {
    fn frame(&mut self, frame: Frame) -> Result<(), CloseReason> {
        let conn = self.conn;
        let tap = conn.tap();
        let bytes = match frame {
            Frame::Data(bytes) => bytes,
            Frame::Skipped(length) => {
                if let Some(tap) = tap {
                    tap.skipped(length);
                }
                conn.report(Problem::new(
                    ProblemKind::OversizedFrame,
                    format!("Skipped a frame of {length} bytes"),
                ));
                return Ok(());
            }
        };
        if let Some(tap) = tap {
            tap.frame(Direction::Rx, &bytes);
        }
        let mut problems = Vec::new();
        let message = self.parts.message(&bytes, &mut problems);
        problems.into_iter().for_each(|p| conn.report(p));
        message.map_or(Ok(()), |m| self.message(m))
    }

    fn message(&mut self, message: RootMessage) -> Result<(), CloseReason> {
        let conn = self.conn;
        if let Some(stage) = self.stage {
            if let Some(control) = &message.control_message {
                self.transfer(stage, control)?;
            } else if message.sync_start.is_some() && stage == Stage::Sync {
                self.stage = None;
                self.complete_handshake(&conn.peer.get().cloned().unwrap_or_default());
            }
            // The first `SyncStart` goes on to the listener. Nothing before it does.
            if self.stage.is_some() || message.sync_start.is_none() {
                return Ok(());
            }
        }
        if let Some(fetch) = &message.fetch_asset {
            conn.call(|l, c| l.on_fetch_asset(c, fetch));
        } else if let Some(connect) = &message.connect {
            self.connect(connect)?;
        } else if let Some(sync) = &message.sync_start {
            conn.call(|l, c| l.on_sync_start(c, sync));
        } else if let Some(item) = &message.set_data_item {
            conn.call(|l, c| l.on_data_item(c, item));
        } else if let Some(request) = &message.rpc_request {
            // An RPC for another node is not relayed.
            let target = request.target_node_id.as_deref().unwrap_or_default();
            if target.is_empty() || Some(target) == conn.config.connect.id.as_deref() {
                conn.call(|l, c| l.on_rpc(c, request));
            }
            if conn.config.heartbeat_after_rpc {
                conn.send_heartbeat();
            }
        } else if let Some(piece) = &message.file_piece {
            let mut problems = Vec::new();
            let asset = self.parts.file_piece(piece, &mut problems);
            problems.into_iter().for_each(|p| conn.report(p));
            if let Some(Asset { digest, data }) = asset {
                let ack = AckAsset {
                    digest: Some(digest.clone()),
                };
                let _ = conn.send(RootMessage {
                    ack_asset: Some(ack),
                    ..Default::default()
                });
                conn.call(|l, c| l.on_asset(c, &digest, &data));
            }
        } else if let Some(request) = message.channel_request {
            self.channel(request);
        }
        Ok(())
    }

    fn connect(&mut self, connect: &Connect) -> Result<(), CloseReason> {
        let conn = self.conn;
        let peer = connect.is_migrating == Some(true);
        // Before the answer, whose copy in the queue the writer shows to the taps.
        conn.private.fetch_or(peer, Ordering::Relaxed);
        if conn.send_connect(peer) != peer {
            return Err(CloseReason::TransferMode { peer });
        }
        let _ = conn.peer.set(connect.clone());
        if peer && !conn.established.load(Ordering::Acquire) {
            self.stage = Some(Stage::Accounts);
            (conn.config.on_event)(ConnectionEvent::Transfer);
            conn.log("The watch waits for a phone transfer. Taking it over.");
            conn.send_account_match(Operation::GetAccounts);
        } else {
            self.complete_handshake(connect);
        }
        Ok(())
    }

    fn transfer(&mut self, stage: Stage, control: &ControlMessage) -> Result<(), CloseReason> {
        let refused = |why| Err(CloseReason::TransferRefused(why));
        if control.r#type != Some(ACCOUNT_MATCHING) {
            return refused("The watch ended the phone transfer.");
        }
        // Which accounts the watch has does not matter: it offers a transfer only to a phone that its user has
        // just paired with it.
        let Some(answer) = &control.account_match else {
            return refused("The watch sent an incomplete account check.");
        };
        // Their number only: the names stay out of every log.
        self.conn.log(&format!(
            "The transfer: operation {:?} with {} account(s)",
            answer.operation,
            answer.accounts.len()
        ));
        match (stage, answer.operation.and_then(|o| Operation::try_from(o).ok())) {
            (Stage::Accounts, Some(Operation::AccountsResponse)) => {
                self.stage = Some(Stage::Confirmation);
                // As in the stock exchange, an empty list to remove keeps every account of the watch.
                self.conn.send_account_match(Operation::RemoveAccounts);
            }
            (Stage::Confirmation, Some(Operation::RemoveAccountsConfirm)) => {
                self.stage = Some(Stage::Sync);
                self.conn.log("The watch confirmed the accounts. Waiting for its data.");
            }
            _ => return refused("The watch refused or cancelled the phone transfer."),
        }
        Ok(())
    }

    fn complete_handshake(&mut self, connect: &Connect) {
        let conn = self.conn;
        if conn.config.send_sync_start {
            let sync = conn.sync_start(connect.id.as_deref().unwrap_or_default());
            let _ = conn.send(RootMessage {
                sync_start: Some(sync),
                ..Default::default()
            });
            if conn.config.heartbeat_after_handshake {
                conn.send_heartbeat();
            }
        }
        conn.established.store(true, Ordering::Release);
        // The writer starts to count the idle time.
        conn.ready.notify_all();
        conn.call(|l, c| l.on_handshake(c, connect));
        (conn.config.on_event)(ConnectionEvent::Handshake(connect.clone()));
    }

    fn channel(&mut self, request: Request) {
        let conn = self.conn;
        let actions = lock(&conn.channels).receive(request);
        let actions = match actions {
            Ok(actions) => actions,
            Err(message) => return conn.report(Problem::new(ProblemKind::Channel, message)),
        };
        for action in actions {
            match action {
                Action::Opened { info, new } => {
                    // The answer goes first: the peer's `openChannel` waits for it.
                    let answer = channels::control(&info, channels::OPEN_ACK);
                    let _ = conn.send_channel(&info, 0, || Some(channels::control_request(answer)));
                    if new {
                        conn.call(|l, c| l.on_channel_opened(c, &info));
                    }
                }
                Action::Data {
                    info,
                    payload,
                    last,
                    request_id,
                } => {
                    conn.call(|l, c| l.on_channel_data(c, &info, &payload, last));
                    let _ = conn.send_channel(&info, 0, || Some(channels::ack_request(&info, request_id, last)));
                }
                Action::Closed(info) => {
                    conn.call(|l, c| l.on_channel_closed(c, &info));
                }
                Action::Nothing => {}
            }
        }
    }
}

fn close_request(info: &ChannelInfo, error_code: i32) -> ChannelRequest {
    let mut control = channels::control(info, channels::CLOSE);
    control.close_error_code = Some(error_code);
    channels::control_request(control)
}

fn heartbeat() -> RootMessage {
    RootMessage {
        heartbeat: Some(Heartbeat {}),
        ..Default::default()
    }
}

pub(crate) fn panic_text(panic: &(dyn Any + Send)) -> String {
    let text = panic.downcast_ref::<&str>().map(|s| s.to_string());
    text.or_else(|| panic.downcast_ref::<String>().cloned())
        .unwrap_or_else(|| "unknown panic".into())
}
