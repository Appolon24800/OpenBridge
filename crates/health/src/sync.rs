//! The phone side of Samsung Health's data sync (docs/health/samsung-health-sync.md).
//!
//! 1. When a node advertises the sync's capability, the watch sends its capability JSON as a request. The
//!    answer makes this phone the watch's phone.
//! 2. A run starts only when the watch's sync manager exists, and a message for it creates the manager. So
//!    the phone sends `CHECK_STATUS` until the watch answers.
//! 3. The watch sends `REQUEST_DATA`, chunks of rows as `SYNC_DATA`, then `LOG_DATA`. Each waits for a
//!    response with the same sequence. `SUCCESS` makes the watch commit the chunk, so it goes out only
//!    once the chunk is saved.
//!
//! A chunk over 92160 characters travels in a channel the watch opens on the message path.

use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex, MutexGuard, Weak};
use std::time::{Duration, Instant};

use openbridge_transport::proto::{DataBundle, Request, SetDataItem, SyncStart, Value};
use openbridge_transport::{apps, ChannelInfo, ChannelKey, Conn, Listener, LogFn, LogLevel};
use prost::Message;

use crate::messages::{self as wire, Body, Capability, Envelope};
use crate::{CaptureLog, Exchange, Switch};

/// What the sync needs from the app's store. [`crate::Importer`] is the real one.
pub trait Host: Send + Sync {
    /// Saves a chunk of rows. False when it could not be saved: the watch then gets no answer and keeps
    /// its rows for the next run.
    fn save_chunk(&self, message: &Envelope, body: &Body) -> bool;
    /// The time the next run asks from. 0 resets the marking table of the watch, which then sends its whole
    /// window again (`fd2.java:100-121`).
    fn last_sync_time(&self) -> i64;
    /// The watch named its model, such as `SM-R960`.
    fn watch_model(&self, model: &str);
}

pub struct SyncConfig {
    /// `Build.MODEL` of this phone.
    pub model: String,
    /// Off: nothing is answered and nothing is sent.
    pub enabled: Switch,
    pub host: Arc<dyn Host>,
    pub capture: CaptureLog,
    /// [`HealthSync::status`] changed. Called on the connection's reader thread.
    pub changed: Arc<dyn Fn() + Send + Sync>,
    pub log: LogFn,
}

/// What the sync did since the process started.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct SyncStatus {
    /// The watch as its Samsung Health named it.
    pub watch: Option<String>,
    pub messages: u32,
    /// The kind and the type of the last message, such as `REQUEST DATA`.
    pub last_message: Option<String>,
    /// When it arrived, in ms. 0 when none did.
    pub last_at: i64,
}

#[derive(Clone, Copy)]
struct Timing {
    /// When no capability came this long after the sync started, the phone asks for the watch's. The watch
    /// sends no request when it kept our capability from an earlier connection.
    probe: Duration,
    poll: Duration,
    polls: u32,
    /// Between the answer to a chunk that does not end its run and the request for the next.
    next_chunk: Duration,
}

const TIMING: Timing = Timing {
    probe: Duration::from_secs(5),
    poll: Duration::from_secs(5),
    polls: 24,
    next_chunk: Duration::from_secs(2),
};

/// The [`Listener`] of the sync.
pub struct HealthSync(Arc<Inner>);

struct Inner {
    config: SyncConfig,
    timing: Timing,
    /// The watch counts its sequences from 10001 (`jmf.java:26`). The phone's start at 1.
    sequence: AtomicI32,
    session: Mutex<Option<Session>>,
    /// The content of the watch's channels until it is done writing, by connection.
    channels: Mutex<HashMap<(u64, ChannelKey), Vec<u8>>>,
    status: Mutex<SyncStatus>,
}

/// The state of one connection. Dropping it ends the timer thread.
struct Session {
    conn: u64,
    timers: Sender<(Instant, Timer)>,
    /// The watch sent its capability.
    described: bool,
    /// The nodes our capability was sent to.
    answered: HashSet<String>,
    polls: u32,
    poll_answered: bool,
}

#[derive(Clone, Copy, PartialEq)]
enum Timer {
    Probe,
    Poll,
    NextChunk(i64),
}

impl Session {
    fn schedule(&self, delay: Duration, timer: Timer) {
        // It fails only when the thread could not start, which is logged.
        let _ = self.timers.send((Instant::now() + delay, timer));
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|e| e.into_inner())
}

impl HealthSync {
    pub fn new(config: SyncConfig) -> Self {
        Self::with_timing(config, TIMING)
    }

    fn with_timing(config: SyncConfig, timing: Timing) -> Self {
        Self(Arc::new(Inner {
            config,
            timing,
            sequence: AtomicI32::new(1),
            session: Mutex::default(),
            channels: Mutex::default(),
            status: Mutex::default(),
        }))
    }

    pub fn status(&self) -> SyncStatus {
        lock(&self.0.status).clone()
    }

    /// Asks the watch for a run with its data since a time, or for its whole window with 0. False when the
    /// sync is off or the watch is not connected.
    pub fn request(&self, conn: &Conn, since: i64) -> bool {
        self.0.request(conn, wire::REQUEST_DATA, since)
    }
}

impl Drop for HealthSync {
    fn drop(&mut self) {
        *lock(&self.0.session) = None;
    }
}

impl Listener for HealthSync {
    fn on_sync_start(&self, conn: &Conn, _sync: &SyncStart) {
        if !self.0.enabled() {
            return;
        }
        // What the watch sent on the last connection says nothing about this one.
        *lock(&self.0.session) = None;
        self.0.session(conn, |s| s.schedule(self.0.timing.probe, Timer::Probe));
    }

    fn on_rpc(&self, conn: &Conn, request: &Request) -> bool {
        let Some(path) = request.path.as_deref().filter(|path| path.starts_with(wire::PREFIX)) else {
            return false;
        };
        let source = request.source_node_id.clone().or_else(|| conn.peer_node_id()).unwrap_or_default();
        let bytes = request.raw_data.as_deref().unwrap_or_default();
        self.0.capture(false, "message", &source, path, bytes);
        self.0.receive(conn, &source, path, bytes);
        true
    }

    fn on_data_item(&self, conn: &Conn, item: &SetDataItem) {
        let uri = item.uri.as_deref().unwrap_or_default();
        let Some(path) = wire::path_of_uri(uri) else { return };
        let host = uri["wear://".len()..].split('/').next().unwrap_or_default();
        let source = item.source.as_deref().unwrap_or(host);
        let bytes = item.data.as_deref().unwrap_or_default();
        self.0.capture(false, "data_item", source, path, bytes);
        if item.deleted == Some(true) {
            return;
        }
        match payload(bytes) {
            Some(text) => self.0.receive(conn, source, path, text.as_bytes()),
            None => self
                .0
                .info(format!("Samsung Health item {path} carries no text ({} bytes)", bytes.len())),
        }
    }

    fn on_channel_opened(&self, conn: &Conn, channel: &ChannelInfo) -> bool {
        if !channel.path.starts_with(wire::PREFIX) {
            return false;
        }
        if self.0.enabled() {
            lock(&self.0.channels).insert((conn.id(), channel.key), Vec::new());
        } else {
            let _ = conn.close_channel(channel.key, 0);
        }
        true
    }

    fn on_channel_data(&self, conn: &Conn, channel: &ChannelInfo, data: &[u8], last: bool) {
        let mut channels = lock(&self.0.channels);
        let key = (conn.id(), channel.key);
        let Some(content) = channels.get_mut(&key) else { return };
        let too_long = content.len() + data.len() > wire::MAX_BYTES;
        if too_long || !self.0.enabled() {
            channels.remove(&key);
            drop(channels);
            if too_long {
                self.0
                    .error(format!("Samsung Health sent more than {} MiB in a channel", wire::MAX_BYTES >> 20));
            }
            let _ = conn.close_channel(channel.key, 0);
            return;
        }
        content.extend_from_slice(data);
        drop(channels);
        if last {
            self.0.channel_done(conn, channel);
        }
    }

    fn on_channel_closed(&self, conn: &Conn, channel: &ChannelInfo) {
        self.0.channel_done(conn, channel);
    }

    fn on_disconnected(&self, conn: &Conn) {
        // The next connection may be up already.
        lock(&self.0.session).take_if(|s| s.conn == conn.id());
        lock(&self.0.channels).retain(|(id, _), _| *id != conn.id());
        self.0.config.capture.end();
    }
}

impl Inner {
    fn enabled(&self) -> bool {
        (self.config.enabled)()
    }

    fn info(&self, text: String) {
        (self.config.log)(LogLevel::Info, &text);
    }

    fn error(&self, text: String) {
        (self.config.log)(LogLevel::Error, &text);
    }

    fn capture(&self, outgoing: bool, carrier: &str, node: &str, path: &str, bytes: &[u8]) {
        self.config.capture.record(&Exchange {
            outgoing,
            carrier,
            node,
            path,
            bytes,
        });
    }

    /// Runs `f` on the state of an open connection, which starts with its first use.
    fn session<R>(self: &Arc<Self>, conn: &Conn, f: impl FnOnce(&mut Session) -> R) -> Option<R> {
        if !conn.is_open() {
            return None;
        }
        let mut slot = lock(&self.session);
        if slot.as_ref().is_none_or(|s| s.conn != conn.id()) {
            let (timers, due) = mpsc::channel();
            let (inner, link) = (Arc::downgrade(self), conn.clone());
            let thread = std::thread::Builder::new().name("health-sync".into());
            if let Err(e) = thread.spawn(move || run_timers(&inner, &link, &due)) {
                self.error(format!("Samsung Health sync has no timers: {e}"));
            }
            *slot = Some(Session {
                conn: conn.id(),
                timers,
                described: false,
                answered: HashSet::new(),
                polls: 0,
                poll_answered: false,
            });
        }
        slot.as_mut().map(f)
    }

    /// Runs `f` on the state of a connection that has not ended.
    fn current<R>(&self, conn: &Conn, f: impl FnOnce(&mut Session) -> R) -> Option<R> {
        lock(&self.session).as_mut().filter(|s| s.conn == conn.id()).map(f)
    }

    // What arrives.

    fn channel_done(self: &Arc<Self>, conn: &Conn, channel: &ChannelInfo) {
        let Some(bytes) = lock(&self.channels).remove(&(conn.id(), channel.key)) else {
            return;
        };
        if bytes.is_empty() {
            return;
        }
        let source = conn.peer_node_id().unwrap_or_default();
        self.capture(false, "channel", &source, &channel.path, &bytes);
        self.receive(conn, &source, &channel.path, &bytes);
    }

    fn receive(self: &Arc<Self>, conn: &Conn, source: &str, path: &str, bytes: &[u8]) {
        if bytes.len() > wire::MAX_BYTES {
            self.error(format!("Samsung Health message on {path} is too long ({} bytes)", bytes.len()));
        } else if path.starts_with(wire::PATH_CAPABILITY) {
            self.capability(conn, source, bytes);
        } else if path.starts_with(wire::PATH_MESSAGE) {
            self.message(conn, source, path, bytes);
        }
        // The other paths are those of the kids mode, which gets no answer.
    }

    fn capability(self: &Arc<Self>, conn: &Conn, source: &str, bytes: &[u8]) {
        let Some(watch) = Capability::decode(bytes) else {
            self.info(format!("Samsung Health capability from {source} is not a JSON object"));
            return;
        };
        let mut names: Vec<&str> = [&watch.model_number, &watch.model_name]
            .into_iter()
            .flatten()
            .map(String::as_str)
            .collect();
        names.dedup();
        let name = names.join(" ");
        let version = watch.health_version.as_deref().unwrap_or("unknown");
        self.info(format!(
            "Samsung Health capability from {source} ({}): {name}, version {version}",
            watch.kind
        ));
        if let Some(model) = watch.model_number.as_deref().filter(|m| !m.trim().is_empty()) {
            self.config.host.watch_model(model);
        }
        lock(&self.status).watch = Some(name).filter(|n| !n.is_empty());
        (self.config.changed)();
        if !self.enabled() {
            return;
        }
        // A watch that connected from a capability it kept sends no request. It gets ours once.
        let asked = watch.kind == wire::REQUEST_CAPABILITY;
        let known = self.session(conn, |s| {
            s.described = true;
            s.answered.contains(source)
        });
        let answer = !source.is_empty() && (asked || known == Some(false));
        if answer && self.send_capability(conn, source, wire::RESPONSE_CAPABILITY) {
            self.session(conn, |s| {
                s.answered.insert(source.to_owned());
                s.polls = 0;
                s.poll_answered = false;
                s.schedule(self.timing.poll, Timer::Poll);
            });
        }
    }

    fn message(self: &Arc<Self>, conn: &Conn, source: &str, path: &str, bytes: &[u8]) {
        let Some(message) = Envelope::decode(bytes) else {
            self.error(format!("Samsung Health message on {path} cannot be read ({} bytes)", bytes.len()));
            return;
        };
        let body = Body::parse(&message.body);
        let action = body.as_ref().and_then(Body::action);
        self.info(format!(
            "Samsung Health message from {source}: {} {} sequence {} from {}, body of {} bytes",
            message.message,
            action.unwrap_or("without action"),
            message.sequence,
            message.sender,
            message.body.len()
        ));
        if !self.enabled() {
            return;
        }
        {
            let mut status = lock(&self.status);
            status.messages += 1;
            let line = format!("{} {}", message.message, message.kind);
            status.last_message = Some(line.trim().to_owned()).filter(|l| !l.is_empty());
            status.last_at = crate::now();
        }
        (self.config.changed)();

        let (Some(body), Some(action)) = (&body, action) else { return };
        if message.message == wire::RESPONSE && action == wire::CHECK_STATUS {
            // The answer reset the marking table of the watch. Only a request of this phone starts a run on
            // a filled table (`y38.java:1602-1607`): the run the watch starts by itself at the connect finds
            // the table empty and sends nothing. A second answer, to a poll that crossed the first one, asks
            // for nothing more.
            if self.session(conn, |s| std::mem::replace(&mut s.poll_answered, true)) == Some(false) {
                self.request(conn, wire::REQUEST_DATA, self.config.host.last_sync_time());
            }
            return;
        }
        // Other modules of the watch's app speak on the same path, each to its own address. They get no answer.
        let ours = message.message == wire::REQUEST
            && message.receiver == wire::PHONE_ADDRESS
            && message.sequence >= 0
            && [wire::REQUEST_DATA, wire::SYNC_DATA, wire::LOG_DATA].contains(&action);
        if !ours || source.is_empty() {
            return;
        }
        if action == wire::SYNC_DATA && !self.config.host.save_chunk(&message, body) {
            return;
        }
        let since = body.last_sync_time().unwrap_or(0);
        let answer = Envelope {
            message: wire::RESPONSE.into(),
            sender: wire::PHONE_ADDRESS.into(),
            receiver: if message.sender.is_empty() {
                wire::WATCH_ADDRESS.into()
            } else {
                message.sender.clone()
            },
            sequence: message.sequence,
            kind: "DATA".into(),
            source_node: conn.local_node_id(),
            destination_node: source.to_owned(),
            body: wire::answer_body(action, &self.config.model, since),
        };
        self.send(conn, &wire::message_path(message.sequence), &answer.text(), source);
        // A run the phone asked for sends one chunk per request.
        if action == wire::SYNC_DATA && !body.is_last_chunk() {
            self.session(conn, |s| s.schedule(self.timing.next_chunk, Timer::NextChunk(since)));
        }
    }

    // What this phone sends.

    fn send(&self, conn: &Conn, path: &str, text: &str, target: &str) -> bool {
        let sent = conn.send_rpc(path, text.as_bytes(), &apps::health_phone(), Some(target)).is_ok();
        if sent {
            self.capture(true, "message", &conn.local_node_id(), path, text.as_bytes());
        } else {
            self.info(format!("Samsung Health message on {path} not sent: the connection is closed"));
        }
        sent
    }

    fn send_capability(&self, conn: &Conn, target: &str, kind: &str) -> bool {
        let text = wire::phone_capability(&conn.local_node_id(), &self.config.model, kind);
        self.send(conn, wire::PATH_CAPABILITY, &text, target)
    }

    fn request(&self, conn: &Conn, action: &str, since: i64) -> bool {
        let Some(watch) = conn.peer_node_id().filter(|_| self.enabled()) else {
            return false;
        };
        let request = Envelope {
            message: wire::REQUEST.into(),
            sender: wire::PHONE_ADDRESS.into(),
            receiver: wire::WATCH_ADDRESS.into(),
            sequence: self.sequence.fetch_add(1, Ordering::Relaxed),
            kind: "DATA".into(),
            source_node: conn.local_node_id(),
            destination_node: watch.clone(),
            body: wire::request_body(action, &self.config.model, since),
        };
        let sent = self.send(conn, &wire::message_path(request.sequence), &request.text(), &watch);
        if sent {
            self.info(format!("Samsung Health request {} sent: {action} since {since}", request.sequence));
        }
        sent
    }

    /// Runs a timer that is due. True when it runs again.
    fn fire(&self, conn: &Conn, timer: Timer) -> bool {
        match timer {
            Timer::Probe => {
                let silent = self.current(conn, |s| !s.described) == Some(true);
                if let Some(watch) = conn.peer_node_id().filter(|_| silent && self.enabled()) {
                    self.send_capability(conn, &watch, wire::REQUEST_CAPABILITY);
                }
                false
            }
            Timer::Poll => {
                let due = self.current(conn, |s| {
                    let due = !s.poll_answered && s.polls < self.timing.polls;
                    s.polls += u32::from(due);
                    due
                });
                if due != Some(true) {
                    return false;
                }
                self.request(conn, wire::CHECK_STATUS, self.config.host.last_sync_time());
                true
            }
            Timer::NextChunk(since) => {
                if self.current(conn, |_| ()).is_some() {
                    self.request(conn, wire::REQUEST_DATA, since);
                }
                false
            }
        }
    }
}

/// The timer thread of a connection. It ends when its [`Session`] is dropped.
fn run_timers(inner: &Weak<Inner>, conn: &Conn, timers: &Receiver<(Instant, Timer)>) {
    let mut due: Vec<(Instant, Timer)> = Vec::new();
    loop {
        due.sort_by_key(|(at, _)| *at);
        let received = match due.first() {
            Some((at, _)) => timers.recv_timeout(at.saturating_duration_since(Instant::now())),
            None => timers.recv().map_err(|_| RecvTimeoutError::Disconnected),
        };
        match received {
            Ok((at, timer)) => {
                // A poll or a probe that starts again replaces the one that waits.
                due.retain(|(_, waiting)| *waiting != timer);
                due.push((at, timer));
            }
            Err(RecvTimeoutError::Disconnected) => return,
            Err(RecvTimeoutError::Timeout) => {
                let (_, timer) = due.remove(0);
                let Some(inner) = inner.upgrade() else { return };
                if inner.fire(conn, timer) {
                    due.push((Instant::now() + inner.timing.poll, timer));
                }
            }
        }
    }
}

/// The text of a data item: `data_payload_key`. `None` when the item carries an asset instead.
fn payload(bytes: &[u8]) -> Option<String> {
    let bundle = DataBundle::decode(bytes).ok()?;
    let value = |name: &str| -> Option<&Value> {
        bundle
            .field
            .iter()
            .find(|f| f.name.as_deref() == Some(name))?
            .typed_value
            .as_ref()?
            .value
            .as_ref()
    };
    if value("is_support_data_asset_key").and_then(|v| v.value_boolean) == Some(true) {
        return None;
    }
    value("data_payload_key")?.value_string.clone()
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::AtomicBool;

    use openbridge_transport::proto::{Field, TypedValue};
    use openbridge_transport::testkit::{rpc, FakeConnection, PHONE, WATCH};

    use super::*;
    use crate::testing::{chunk_text, files, wait_for, TempDir};

    const CAPABILITY: &str = r#"{"capability_type":"com.samsung.shealth.REQUEST_CAPABILITY","model_name":"Galaxy Watch6 Classic","model_number":"SM-R960","wearable_health_version":"7.1.4.001"}"#;
    const LONG: Duration = Duration::from_secs(600);

    #[derive(Default)]
    struct FakeHost {
        broken: AtomicBool,
        chunks: Mutex<Vec<String>>,
        models: Mutex<Vec<String>>,
        /// The connection, to see what was sent when a chunk is saved.
        conn: Mutex<Option<Arc<FakeConnection>>>,
        sent_at_save: Mutex<Vec<usize>>,
    }

    impl Host for FakeHost {
        fn save_chunk(&self, message: &Envelope, _body: &Body) -> bool {
            lock(&self.chunks).push(message.body.clone());
            let sent = lock(&self.conn).as_ref().map_or(0, |c| c.rpcs().len());
            lock(&self.sent_at_save).push(sent);
            !self.broken.load(Ordering::SeqCst)
        }
        fn last_sync_time(&self) -> i64 {
            77
        }
        fn watch_model(&self, model: &str) {
            lock(&self.models).push(model.into());
        }
    }

    struct Rig {
        sync: HealthSync,
        host: Arc<FakeHost>,
        fake: Arc<FakeConnection>,
        conn: Conn,
        enabled: Arc<AtomicBool>,
        dir: TempDir,
    }

    /// Without `timing`, no timer fires during a test.
    fn rig(timing: Option<Timing>) -> Rig {
        let dir = TempDir::new();
        let host = Arc::new(FakeHost::default());
        let enabled = Arc::new(AtomicBool::new(true));
        let switch = enabled.clone();
        let config = SyncConfig {
            model: "Pixel 10a".into(),
            enabled: Arc::new(move || switch.load(Ordering::SeqCst)),
            host: host.clone(),
            capture: CaptureLog::new(dir.join("health"), Arc::new(|| true)),
            changed: Arc::new(|| {}),
            log: Arc::new(|_, _| {}),
        };
        let fake = FakeConnection::new();
        *lock(&host.conn) = Some(fake.clone());
        let sync = HealthSync::with_timing(
            config,
            timing.unwrap_or(Timing {
                probe: LONG,
                poll: LONG,
                polls: 4,
                next_chunk: LONG,
            }),
        );
        Rig {
            sync,
            host,
            conn: fake.conn(),
            fake,
            enabled,
            dir,
        }
    }

    impl Rig {
        fn watch_sends(&self, path: &str, text: &str) {
            assert!(self.sync.on_rpc(&self.conn, &rpc(path, text.as_bytes())));
        }
        fn sent(&self) -> Vec<(Envelope, Body)> {
            let rpcs = self.fake.rpcs();
            let messages = rpcs.iter().filter(|r| r.path.as_deref().unwrap().starts_with(wire::PATH_MESSAGE));
            messages
                .map(|r| {
                    let envelope = Envelope::decode(r.raw_data.as_ref().unwrap()).unwrap();
                    let body = Body::parse(&envelope.body).unwrap();
                    (envelope, body)
                })
                .collect()
        }
        fn actions(&self) -> Vec<String> {
            self.sent().iter().map(|(_, body)| body.action().unwrap().to_owned()).collect()
        }
        fn captured(&self) -> Vec<serde_json::Value> {
            let dir = self.dir.join("health");
            let read = |name: &String| std::fs::read_to_string(dir.join(name)).unwrap();
            files(&dir)
                .iter()
                .flat_map(|n| read(n).lines().map(|l| serde_json::from_str(l).unwrap()).collect::<Vec<_>>())
                .collect()
        }
    }

    fn from_watch(message: &str, sequence: i32, body: String) -> String {
        Envelope {
            message: message.into(),
            sender: wire::WATCH_ADDRESS.into(),
            receiver: wire::PHONE_ADDRESS.into(),
            sequence,
            kind: "DATA".into(),
            source_node: WATCH.into(),
            destination_node: "com.sec.android.app.shealth".into(),
            body,
        }
        .text()
    }

    fn chunk(sequence: i32, last: bool) -> String {
        from_watch(wire::REQUEST, sequence, chunk_text(50, last, &[]))
    }

    fn item(path: &str, fields: Vec<(&str, Value)>) -> SetDataItem {
        let field = |(name, value): (&str, Value)| Field {
            name: Some(name.into()),
            typed_value: Some(Box::new(TypedValue {
                value: Some(value),
                ..Default::default()
            })),
        };
        SetDataItem {
            uri: Some(format!("wear://{WATCH}{path}")),
            source: Some(WATCH.into()),
            data: Some(
                DataBundle {
                    field: fields.into_iter().map(field).collect(),
                }
                .encode_to_vec(),
            ),
            ..Default::default()
        }
    }

    fn string(text: &str) -> Value {
        Value {
            value_string: Some(text.into()),
            ..Default::default()
        }
    }

    #[test]
    fn answers_the_capability_request_as_the_phones_samsung_health() {
        let rig = rig(None);
        rig.watch_sends(wire::PATH_CAPABILITY, CAPABILITY);
        let answer = &rig.fake.rpcs()[0];
        assert_eq!(answer.path.as_deref(), Some(wire::PATH_CAPABILITY));
        assert_eq!(answer.target_node_id.as_deref(), Some(WATCH));
        assert_eq!(answer.package_name, apps::health_phone().package_name);
        assert_eq!(answer.signature_digest, apps::health_phone().signature_digest);
        let expected = wire::phone_capability(PHONE, "Pixel 10a", wire::RESPONSE_CAPABILITY);
        assert_eq!(answer.raw_data.as_deref(), Some(expected.as_bytes()));

        assert_eq!(*lock(&rig.host.models), ["SM-R960"]);
        assert_eq!(rig.sync.status().watch.as_deref(), Some("SM-R960 Galaxy Watch6 Classic"));
        // Both exchanges are kept, in order.
        let captured = rig.captured();
        assert_eq!(captured.len(), 2);
        assert_eq!((&captured[0]["direction"], &captured[0]["node"]), (&"in".into(), &WATCH.into()));
        assert_eq!((&captured[1]["direction"], &captured[1]["node"]), (&"out".into(), &PHONE.into()));
    }

    #[test]
    fn a_capability_that_is_no_request_is_answered_once() {
        let rig = rig(None);
        let kept = CAPABILITY.replace("REQUEST_", "RESPONSE_");
        rig.watch_sends(wire::PATH_CAPABILITY, &kept);
        rig.watch_sends(wire::PATH_CAPABILITY, &kept);
        assert_eq!(rig.fake.rpcs().len(), 1);
        // A request is answered each time.
        rig.watch_sends(wire::PATH_CAPABILITY, CAPABILITY);
        assert_eq!(rig.fake.rpcs().len(), 2);
    }

    #[test]
    fn without_a_capability_the_phone_asks_for_the_watchs() {
        let rig = rig(Some(Timing {
            probe: Duration::ZERO,
            poll: LONG,
            polls: 4,
            next_chunk: LONG,
        }));
        rig.sync.on_sync_start(&rig.conn, &SyncStart::default());
        wait_for("the probe", || !rig.fake.rpcs().is_empty());
        let probe = Capability::decode(rig.fake.rpcs()[0].raw_data.as_ref().unwrap()).unwrap();
        assert_eq!(probe.kind, wire::REQUEST_CAPABILITY);
    }

    #[test]
    fn a_disabled_sync_takes_its_messages_and_answers_nothing() {
        let rig = rig(None);
        rig.enabled.store(false, Ordering::SeqCst);
        rig.sync.on_sync_start(&rig.conn, &SyncStart::default());
        rig.watch_sends(wire::PATH_CAPABILITY, CAPABILITY);
        rig.watch_sends(&wire::message_path(10001), &chunk(10001, true));
        assert!(!rig.sync.request(&rig.conn, 0));
        assert!(rig.fake.rpcs().is_empty());
        assert!(lock(&rig.host.chunks).is_empty());
        assert_eq!(rig.sync.status().messages, 0);
        // A channel is closed.
        let channel = channel(wire::PATH_MESSAGE);
        assert!(rig.sync.on_channel_opened(&rig.conn, &channel));
        assert_eq!(*rig.fake.closed_channels.lock().unwrap(), [channel.key]);
    }

    #[test]
    fn answers_each_request_with_success_and_its_sequence() {
        let rig = rig(None);
        rig.watch_sends(
            &wire::message_path(10001),
            &from_watch(wire::REQUEST, 10001, wire::request_body(wire::REQUEST_DATA, "SM-R960", 50)),
        );
        rig.watch_sends(&wire::message_path(10002), &chunk(10002, true));
        rig.watch_sends(
            &wire::message_path(10003),
            &from_watch(wire::REQUEST, 10003, wire::request_body(wire::LOG_DATA, "SM-R960", 50)),
        );

        // The chunk was saved before its answer: only the first answer was out then.
        assert_eq!(*lock(&rig.host.chunks), [chunk_text(50, true, &[])]);
        assert_eq!(*lock(&rig.host.sent_at_save), [1]);

        let expected = [(10001, wire::REQUEST_DATA), (10002, wire::SYNC_DATA), (10003, wire::LOG_DATA)];
        let sent = rig.sent();
        assert_eq!(sent.len(), 3);
        for (((sequence, action), (envelope, _)), rpc) in expected.into_iter().zip(sent).zip(rig.fake.rpcs()) {
            assert_eq!(rpc.path, Some(wire::message_path(sequence)));
            assert_eq!(
                envelope,
                Envelope {
                    message: wire::RESPONSE.into(),
                    sender: wire::PHONE_ADDRESS.into(),
                    receiver: wire::WATCH_ADDRESS.into(),
                    sequence,
                    kind: "DATA".into(),
                    source_node: PHONE.into(),
                    destination_node: WATCH.into(),
                    // The watch's last sync time goes back.
                    body: wire::answer_body(action, "Pixel 10a", 50),
                }
            );
        }
        let status = rig.sync.status();
        assert_eq!((status.messages, status.last_message.as_deref()), (3, Some("REQUEST DATA")));
    }

    #[test]
    fn a_chunk_that_was_not_saved_gets_no_answer() {
        let rig = rig(Some(Timing {
            probe: LONG,
            poll: LONG,
            polls: 4,
            next_chunk: Duration::ZERO,
        }));
        rig.host.broken.store(true, Ordering::SeqCst);
        rig.watch_sends(&wire::message_path(10001), &chunk(10001, false));
        std::thread::sleep(Duration::from_millis(30));
        assert_eq!(lock(&rig.host.chunks).len(), 1);
        assert!(rig.fake.rpcs().is_empty());
    }

    #[test]
    fn asks_for_the_chunk_after_one_that_does_not_end_its_run() {
        let rig = rig(Some(Timing {
            probe: LONG,
            poll: LONG,
            polls: 4,
            next_chunk: Duration::from_millis(5),
        }));
        rig.watch_sends(&wire::message_path(10001), &chunk(10001, false));
        wait_for("the next request", || rig.sent().len() == 2);
        assert_eq!(rig.actions(), [wire::SYNC_DATA, wire::REQUEST_DATA]);
        let (request, body) = &rig.sent()[1];
        assert_eq!((request.message.as_str(), body.last_sync_time()), (wire::REQUEST, Some(50)));
        rig.watch_sends(&wire::message_path(10002), &chunk(10002, true));
        std::thread::sleep(Duration::from_millis(30));
        assert_eq!(rig.sent().len(), 3);
    }

    #[test]
    fn the_status_poll_runs_until_the_watch_answers_and_then_asks_for_a_run() {
        let rig = rig(Some(Timing {
            probe: LONG,
            poll: Duration::from_millis(10),
            polls: 1_000,
            next_chunk: LONG,
        }));
        rig.watch_sends(wire::PATH_CAPABILITY, CAPABILITY);
        wait_for("two polls", || rig.sent().len() >= 2);
        let (first, body) = &rig.sent()[0];
        assert_eq!((first.message.as_str(), first.sequence), (wire::REQUEST, 1));
        assert_eq!(first.receiver, wire::WATCH_ADDRESS);
        assert_eq!((body.action(), body.last_sync_time()), (Some(wire::CHECK_STATUS), Some(77)));

        let answer = from_watch(wire::RESPONSE, 1, wire::answer_body(wire::CHECK_STATUS, "SM-R960", 0));
        rig.watch_sends(&wire::message_path(1), &answer);
        // The answer to a second poll that was under way.
        rig.watch_sends(&wire::message_path(2), &answer);
        std::thread::sleep(Duration::from_millis(40));
        let actions = rig.actions();
        assert_eq!(actions.iter().filter(|a| *a == wire::REQUEST_DATA).count(), 1);
        let (_, run) = rig
            .sent()
            .into_iter()
            .find(|(_, b)| b.action() == Some(wire::REQUEST_DATA))
            .unwrap();
        assert_eq!(run.last_sync_time(), Some(77));
        std::thread::sleep(Duration::from_millis(40));
        assert_eq!(rig.actions(), actions, "no poll after the answer");
    }

    #[test]
    fn the_status_poll_stops_after_its_attempts() {
        let rig = rig(Some(Timing {
            probe: LONG,
            poll: Duration::from_millis(2),
            polls: 4,
            next_chunk: LONG,
        }));
        rig.watch_sends(wire::PATH_CAPABILITY, CAPABILITY);
        wait_for("four polls", || rig.sent().len() == 4);
        std::thread::sleep(Duration::from_millis(30));
        assert_eq!(rig.sent().len(), 4);
    }

    #[test]
    fn the_timers_end_with_their_connection() {
        let rig = rig(Some(Timing {
            probe: LONG,
            poll: Duration::from_millis(5),
            polls: 100_000,
            next_chunk: LONG,
        }));
        rig.watch_sends(wire::PATH_CAPABILITY, CAPABILITY);
        wait_for("a poll", || !rig.sent().is_empty());
        rig.sync.on_disconnected(&rig.conn);
        // A poll that was under way may still go out.
        std::thread::sleep(Duration::from_millis(30));
        let sent = rig.sent().len();
        std::thread::sleep(Duration::from_millis(30));
        assert_eq!(rig.sent().len(), sent);

        // The end of an old connection leaves the next one alone.
        let next = FakeConnection::new();
        rig.sync.on_rpc(&next.conn(), &rpc(wire::PATH_CAPABILITY, CAPABILITY.as_bytes()));
        rig.sync.on_disconnected(&rig.conn);
        wait_for("a poll on the next connection", || next.rpcs().len() > 1);
    }

    fn channel(path: &str) -> ChannelInfo {
        ChannelInfo {
            key: ChannelKey { id: 5, ours: false },
            path: path.into(),
            package_name: None,
            signature_digest: None,
        }
    }

    #[test]
    fn a_chunk_in_a_channel_is_read_to_its_end() {
        let rig = rig(None);
        let channel = channel(&wire::message_path(10005));
        let text = chunk(10005, true);
        let (head, tail) = text.as_bytes().split_at(100);
        assert!(rig.sync.on_channel_opened(&rig.conn, &channel));
        rig.sync.on_channel_data(&rig.conn, &channel, head, false);
        assert!(rig.sent().is_empty());
        rig.sync.on_channel_data(&rig.conn, &channel, tail, true);
        rig.sync.on_channel_closed(&rig.conn, &channel);
        assert_eq!(rig.sent()[0].0.sequence, 10005);
        assert_eq!(lock(&rig.host.chunks).len(), 1);
        assert_eq!(rig.captured()[0]["carrier"], "channel");
    }

    #[test]
    fn a_channel_that_ends_early_or_grows_too_long_is_dropped() {
        let rig = rig(None);
        let channel = channel(wire::PATH_MESSAGE);
        rig.sync.on_channel_opened(&rig.conn, &channel);
        rig.sync
            .on_channel_data(&rig.conn, &channel, &chunk(1, true).as_bytes()[..100], false);
        rig.sync.on_channel_closed(&rig.conn, &channel);
        assert!(lock(&rig.host.chunks).is_empty());

        rig.sync.on_channel_opened(&rig.conn, &channel);
        rig.sync.on_channel_data(&rig.conn, &channel, &vec![b' '; wire::MAX_BYTES], false);
        assert!(rig.fake.closed_channels.lock().unwrap().is_empty());
        rig.sync.on_channel_data(&rig.conn, &channel, b" ", false);
        assert_eq!(rig.fake.closed_channels.lock().unwrap().len(), 1);
        assert!(lock(&rig.sync.0.channels).is_empty());
    }

    #[test]
    fn requests_of_other_modules_are_left_alone() {
        let rig = rig(None);
        let other = Envelope {
            receiver: "com.samsung.tizengear.app.shealth.pedometer".into(),
            ..Envelope::decode(chunk(10006, true).as_bytes()).unwrap()
        };
        rig.watch_sends(&wire::message_path(10006), &other.text());
        rig.watch_sends(
            &wire::message_path(10007),
            &from_watch(wire::REQUEST, 10007, r#"{"action":"wearing_status"}"#.into()),
        );
        rig.watch_sends("/samsung_health/restricted_message", "{}");
        rig.watch_sends(wire::PATH_MESSAGE, "not json");
        assert!(rig.fake.rpcs().is_empty());
        assert!(lock(&rig.host.chunks).is_empty());
    }

    #[test]
    fn reads_the_payload_of_data_items() {
        let rig = rig(None);
        rig.sync.on_data_item(
            &rig.conn,
            &item(
                "/samsung_health/capability/mobile_to_wearable",
                vec![("data_payload_key", string(CAPABILITY))],
            ),
        );
        assert_eq!(rig.fake.rpcs()[0].path.as_deref(), Some(wire::PATH_CAPABILITY));
        rig.sync.on_data_item(
            &rig.conn,
            &item(wire::PATH_MESSAGE, vec![("data_payload_key", string(&chunk(10001, true)))]),
        );
        assert_eq!(rig.actions(), [wire::SYNC_DATA]);
        assert_eq!(rig.captured()[0]["carrier"], "data_item");

        // An item with an asset, a removed one and one that is no bundle are not read.
        let asset = Value {
            value_boolean: Some(true),
            ..Default::default()
        };
        let fields = vec![("is_support_data_asset_key", asset), ("data_payload_key", string(CAPABILITY))];
        rig.sync.on_data_item(&rig.conn, &item(wire::PATH_CAPABILITY, fields));
        let removed = item(wire::PATH_CAPABILITY, vec![("data_payload_key", string(CAPABILITY))]);
        rig.sync.on_data_item(
            &rig.conn,
            &SetDataItem {
                deleted: Some(true),
                ..removed.clone()
            },
        );
        rig.sync.on_data_item(
            &rig.conn,
            &SetDataItem {
                data: Some(b"not a bundle".to_vec()),
                ..removed
            },
        );
        assert_eq!(rig.fake.rpcs().len(), 2);
    }

    #[test]
    fn everything_else_reaches_the_rest_of_the_chain() {
        let rig = rig(None);
        assert!(!rig.sync.on_rpc(&rig.conn, &rpc("/bridger/rpc", b"{}")));
        assert!(!rig.sync.on_channel_opened(&rig.conn, &channel("/openbridge/test")));
        rig.sync.on_channel_data(&rig.conn, &channel("/openbridge/test"), b"x", true);
        rig.sync.on_data_item(
            &rig.conn,
            &SetDataItem {
                uri: Some(format!("wear://{WATCH}/w_stf")),
                ..Default::default()
            },
        );
        assert!(rig.fake.rpcs().is_empty());
        assert!(rig.captured().is_empty());
    }
}
