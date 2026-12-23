//! The phone as each feature sees it, over [`Phone`].

use std::io;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock, Weak};

use openbridge_datalayer::alarm::Alarms;
use openbridge_datalayer::alarm::{Executor, Host as AlarmHost};
use openbridge_datalayer::notifications::Host as NotificationHost;
use openbridge_health::{Provider, ProviderStatus, Record};
use openbridge_media::player::from_json;
use openbridge_media::{AppInfo, Audio, Command, IconFormat, Phone as MediaPhone, Session as Player};
use openbridge_transport::{LinkFactory, Stream};
use serde_json::{json, Value};

use crate::applog::AppLog;
use crate::platform::{Arg, Bonded, Phone};

/// The data layer of the watch, a Bluetooth service it offers (docs/protocol/bt-surfaces.md).
pub const DATA_LAYER: &str = "5e8945b0-9525-11e3-a5e2-0800200c9a66";

/// Why the link did not open while Android has a Bluetooth connection with the watch.
pub const NOT_ACCEPTED: &str = "The watch is in range, but does not accept OpenBridge. Restart the watch.";
/// Why no link is opened right after a pairing.
pub const GETTING_READY: &str = "The watch is getting ready";

/// Opens the data-layer link: one secure try for each attempt of the session, which owns the waiting.
pub struct WatchLink {
    phone: Phone,
    address: String,
    /// The watch was paired a moment ago, and is not ready for a link yet.
    settling: Arc<AtomicBool>,
    log: AppLog,
    state: Mutex<(Option<i32>, bool)>,
}

impl WatchLink {
    pub fn new(phone: Phone, address: String, settling: Arc<AtomicBool>, log: AppLog) -> Self {
        Self {
            phone,
            address,
            settling,
            log,
            state: Mutex::default(),
        }
    }

    fn check(&self, socket: Option<i32>) -> io::Result<()> {
        let mut state = self.state.lock().unwrap();
        if state.1 {
            if let Some(socket) = socket {
                self.phone.close(socket);
            }
            return Err(io::Error::other("cancelled"));
        }
        state.0 = socket;
        Ok(())
    }
}

impl LinkFactory for WatchLink {
    fn describe(&self) -> String {
        format!("the watch at {}", self.address)
    }

    fn open(&self) -> io::Result<Stream> {
        self.check(None)?;
        let permissions = self.phone.permissions();
        if !permissions.nearby {
            return Err(io::Error::new(io::ErrorKind::PermissionDenied, "Nearby devices is not allowed"));
        }
        if !permissions.bluetooth_on {
            return Err(io::Error::other("Bluetooth is off"));
        }
        // Without a pairing, each attempt would open Android's pairing dialog.
        let ours = |b: &Bonded| !b.fixed || b.address.eq_ignore_ascii_case(&self.address);
        if self.phone.bonded().is_ok_and(|list| !list.iter().any(ours)) {
            return Err(io::Error::other("Not paired"));
        }
        if self.settling.load(Ordering::SeqCst) {
            return Err(io::Error::other(GETTING_READY));
        }
        let socket = self
            .phone
            .0
            .number("openRfcomm", &[Arg::Text(&self.address), Arg::Text(DATA_LAYER)])?;
        self.check(Some(socket))?;
        let connected = self.phone.0.act("connectRfcomm", &[Arg::Int(socket)]);
        let cancelled = {
            let mut state = self.state.lock().unwrap();
            state.0 = None;
            state.1
        };
        match connected {
            Ok(()) if !cancelled => Ok(self.phone.0.clone().stream(socket)),
            Err(e) if e.denied => {
                self.phone.close(socket);
                Err(e.into())
            }
            other => {
                self.phone.close(socket);
                // Android's own words ("read failed, socket might closed or timeout") help nobody.
                if let Err(e) = other {
                    self.log.info(&format!("Bluetooth: {e}"));
                }
                let linked = !cancelled && self.phone.ask("isLinked", &[Arg::Text(&self.address)]);
                Err(io::Error::other(if linked { NOT_ACCEPTED } else { "Out of reach" }))
            }
        }
    }

    fn cancel(&self) {
        let mut state = self.state.lock().unwrap();
        state.1 = true;
        if let Some(socket) = state.0.take() {
            self.phone.close(socket);
        }
    }
}

/// What the notification bridge asks of the phone. A ringing alarm is left to the alarms: a swipe on
/// its card dismisses the alarm, and a cancel would only hide the notification.
pub struct Notifications {
    phone: Phone,
    alarms: OnceLock<Weak<Alarms>>,
}

impl Notifications {
    pub fn new(phone: Phone) -> Self {
        Self {
            phone,
            alarms: OnceLock::new(),
        }
    }

    /// The alarms, once they exist. They hold the publisher, which holds this, so the link is weak.
    pub fn follow(&self, alarms: &Arc<Alarms>) {
        let _ = self.alarms.set(Arc::downgrade(alarms));
    }
}

impl NotificationHost for Notifications {
    fn dismiss(&self, key: &str) {
        if let Some(alarms) = self.alarms.get().and_then(Weak::upgrade).filter(|alarms| alarms.holds(key)) {
            // The Dismiss action runs on the worker of the notifications, which owns the rings.
            let job = alarms.clone();
            return alarms.queue(move || job.dismiss("the card"));
        }
        self.phone.act("cancelNotification", &[Arg::Text(key)]);
    }
    fn run_action(&self, key: &str, index: i32, inputs: &[(String, String)]) -> bool {
        let inputs: serde_json::Map<String, Value> = inputs.iter().map(|(k, v)| (k.clone(), json!(v))).collect();
        self.phone.ask(
            "runAction",
            &[Arg::Text(key), Arg::Int(index), Arg::Text(&Value::Object(inputs).to_string())],
        )
    }
}

/// What the alarms ask of the phone. Called on the worker of the notifications, one call at a time.
pub struct AlarmPhone(pub Phone);

impl AlarmHost for AlarmPhone {
    fn run_action(&self, key: &str, index: i32) -> bool {
        self.0.ask("runAction", &[Arg::Text(key), Arg::Int(index), Arg::Text("{}")])
    }
    /// Now, and never kept for a listener that is not bound: the next alarm of the app has the same key.
    fn cancel(&self, key: &str) {
        self.0.act("cancelNotificationNow", &[Arg::Text(key)])
    }
}

pub struct Players(pub Phone);

impl Players {
    fn read<T: serde::de::DeserializeOwned + Default>(&self, name: &str, args: &[Arg]) -> T {
        let text = self.0 .0.text(name, args).unwrap_or_default();
        from_json(&text).unwrap_or_else(|e| {
            log::error!("{name}: {e}");
            T::default()
        })
    }
}

impl MediaPhone for Players {
    fn sessions(&self) -> Vec<Player> {
        self.read("mediaSessions", &[])
    }
    fn audio(&self) -> Audio {
        self.read("audio", &[])
    }
    fn command(&self, token: i64, command: Command) -> bool {
        let value = command.value();
        self.0.ask(
            "mediaCommand",
            &[
                Arg::Long(token),
                Arg::Text(command.name()),
                value.as_deref().map_or(Arg::Null, Arg::Text),
            ],
        )
    }
    fn set_volume(&self, volume: i32) -> bool {
        self.0 .0.act("setVolume", &[Arg::Int(volume)]).is_ok()
    }
    fn adjust_volume(&self, direction: i32) -> bool {
        self.0 .0.act("adjustVolume", &[Arg::Int(direction)]).is_ok()
    }
    fn mute(&self, muted: bool) -> bool {
        self.adjust_volume(if muted { 100 } else { -100 })
    }
    fn app(&self, package: &str) -> AppInfo {
        self.read("appInfo", &[Arg::Text(package)])
    }
    fn icon(&self, package: &str, pixels: u32, format: IconFormat) -> Option<Vec<u8>> {
        self.0.icon(package, pixels as i32, format.name())
    }
}

pub struct HealthConnect(pub Phone);

impl HealthConnect {
    /// The answer of a call, or the member `error` in it.
    fn call(&self, name: &str, args: &[Arg]) -> Result<Value, String> {
        let answer: Value = self.0.read(name, args).map_err(|e| e.to_string())?;
        match answer.get("error").and_then(Value::as_str) {
            Some(error) => Err(error.into()),
            None => Ok(answer),
        }
    }
}

impl Provider for HealthConnect {
    fn status(&self) -> ProviderStatus {
        self.0.read("healthStatus", &[]).unwrap_or_default()
    }
    fn insert(&self, records: &[Record]) -> Result<Vec<Option<String>>, String> {
        let text = serde_json::to_string(records).map_err(|e| e.to_string())?;
        let answer: Value = self.0.read("healthInsert", &[Arg::Text(&text)]).map_err(|e| e.to_string())?;
        let ids: Vec<Option<String>> = serde_json::from_value(answer["ids"].clone()).unwrap_or_default();
        let Some(error) = answer["error"].as_str() else { return Ok(ids) };
        // Health Connect failed half way. What went in is taken out again, so that the next try writes
        // every record once.
        for (record, id) in records.iter().zip(ids) {
            if let (Some(id), Ok(value)) = (id, serde_json::to_value(record)) {
                let _ = self.delete(value["type"].as_str().unwrap_or_default(), &[id]);
            }
        }
        Err(error.into())
    }
    fn delete(&self, kind: &str, ids: &[String]) -> Result<(), String> {
        // Versions 0.3.0 to 0.3.2 stored the types under names that their build had shortened. Nothing can
        // be deleted by those, and an error here would hold back everything that waits.
        if !kind.ends_with("Record") {
            log::warn!("records of the unknown type {kind} stay in Health Connect");
            return Ok(());
        }
        self.call("healthDelete", &[Arg::Text(kind), Arg::Text(&json!(ids).to_string())])
            .map(drop)
    }
    fn delete_all(&self) -> Result<(), String> {
        self.call("healthDeleteAll", &[]).map(drop)
    }
}

/// A thread for calls that can block, in order.
#[derive(Clone)]
pub struct Worker(Arc<Mutex<std::sync::mpsc::Sender<Job>>>);

type Job = Box<dyn FnOnce() + Send>;

impl Worker {
    pub fn new(name: &str) -> Self {
        let (sender, jobs) = std::sync::mpsc::channel::<Job>();
        let run = move || {
            for job in jobs {
                // A bug in one job must not end the others.
                if std::panic::catch_unwind(std::panic::AssertUnwindSafe(job)).is_err() {
                    log::error!("a job panicked");
                }
            }
        };
        std::thread::Builder::new().name(name.into()).spawn(run).expect("a thread");
        Self(Arc::new(Mutex::new(sender)))
    }
    pub fn run(&self, job: impl FnOnce() + Send + 'static) {
        let _ = self.0.lock().unwrap().send(Box::new(job));
    }
}

/// The worker of the notifications owns the rings of the alarms (docs/samsung/alarm-bridge.md, 10).
impl Executor for Worker {
    fn run(&self, job: openbridge_datalayer::alarm::Job) {
        Worker::run(self, job);
    }
}
