//! The engine: one thread that owns the state and decides, and the features it joins.
//!
//! Everything that happens is an [`Event`]: a tap, a report of Android, a state of the session. The
//! engine handles them one at a time, so there is no lock around its state and no order of events it
//! has to fear. It sleeps while nothing happens: a timer exists only while something is due. What can
//! block (Bluetooth sends, Android's lists, icons) runs on workers that report back with an event.

use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{channel, Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::{Duration, Instant};

use openbridge_datalayer::alarm::rule;
use openbridge_datalayer::alarm::{Alarms, Bridge, Change, Config};
use openbridge_datalayer::companion::{CompanionAdvertiser, Profile};
use openbridge_datalayer::control::{self, Answer, WatchControl};
use openbridge_datalayer::notifications::{wanted, AppRules, Publisher, Source};
use openbridge_datalayer::opening::{
    Locale, OpeningMessages, Phone as OpeningPhone, TimeZone, SETUP_COMPLETE, SETUP_COMPLETE_PAUSE, SETUP_COMPLETE_TIMES,
};
use openbridge_datalayer::watchinfo::{Face, WatchInfo, WatchObserver};
use openbridge_datalayer::{system_clock, SeqIds};
use openbridge_health::{Availability, CaptureLog, HealthSync, Host as HealthHost, Importer, ImporterConfig, SyncConfig};
use openbridge_media::player::Audio;
use openbridge_media::{Action, Media, Phone as MediaPhone, Session as Player};
use openbridge_proxy::{Event as RelayEvent, NetworkState, ProxyWatchdog, Relay};
use openbridge_transport::{
    apps, session::NO_ANSWER, ConnectOptions, CsvDump, Direction, HandshakeConfig, NodeIdentity, NodeIdentityStore, ReconnectPolicy,
    Router, RpcSequence, SeqIdStore, Session, SessionConfig, SessionState,
};

use crate::adapters::{AlarmPhone, HealthConnect, Notifications, Players, WatchLink, Worker, GETTING_READY};
use crate::advert::Transfer;
use crate::applog::{now_ms, AppLog};
use crate::developer::{load_handshake, save_handshake, HandshakeText, IdentityText};
use crate::devices::{Device, Devices};
use crate::diagnostics::{self, Logged};
use crate::internet::Internet;
use crate::link::{Link, Service, Session as SessionPhase, Step};
use crate::platform::{Arg, Bonded, InstalledApp, Permissions, Phone, PhoneInfo, Platform, PlatformError};
use crate::presence::{empty, who, Heard, Presence};
use crate::settings::{Settings, ALARMS, APP, NODE, NOTIFICATIONS, SEQUENCES};
use crate::view::*;
use crate::{text, transfer};

/// After the last change of a burst, before the watch hears of it.
const MEDIA_PAUSE: Duration = Duration::from_millis(250);
/// The watch drops its Bluetooth link about half a second after the data layer closes. A session opened
/// before that would die with the link.
const BOUNCE_PAUSE: Duration = Duration::from_millis(2500);
const TRANSFER_LIMIT: Duration = Duration::from_secs(60);
/// From a new pairing or link of the watch to the next attempt. The watch needs about a second after a pairing
/// to enter its transfer mode (2026-11-29), and a connection before that would miss it.
const RETURN_PAUSE: Duration = Duration::from_millis(if cfg!(test) { 50 } else { 3_000 });
/// A watch that has another phone, or another installation of this app, closes each link right after the greeting.
const REFUSED_WITHIN: Duration = Duration::from_secs(5);
/// The watch also drops a single link now and then (2026-11-28).
const REFUSALS: u32 = 3;
/// Two silences are a watch that is stuck. A restart of the watch ended that on 2026-11-27 and 2026-11-28.
const SILENCES: u32 = 2;
/// The look asks the watch for its services, which pages it once more.
const LOOK_AGAIN: Duration = Duration::from_secs(30 * 60);
const PAIR_AGAIN: Duration = Duration::from_millis(if cfg!(test) { 50 } else { 5_000 });
/// Between two links of the watch that end a wait, in ms.
const NEAR_AGAIN: i64 = 30_000;
/// A link this soon after a failed attempt is most likely the one that attempt opened, in ms. The pause before
/// the next one counts doubles each time, up to [`NEAR_MOST`]: the attempts would keep themselves going.
const OWN_LINK: i64 = 10_000;
const NEAR_MOST: i64 = 15 * 60_000;
/// From a failed attempt to one that an unlock of the phone starts, in ms.
const UNLOCK_AGAIN: i64 = if cfg!(test) { 100 } else { 5 * 60_000 };
/// Each save is a write to the flash that waits for the disk. The watch sends all of it again when it connects.
const SAVE_WATCH_INFO: Duration = Duration::from_secs(5 * 60);
const SAVE_BYTES: Duration = Duration::from_secs(10 * 60);
/// After the Dismiss action of an alarm ran for the watch. The alarm rings still, so its notification
/// is cancelled (docs/samsung/alarm-bridge.md, section 10).
const ALARM_FALLBACK: Duration = Duration::from_millis(if cfg!(test) { 150 } else { 1_500 });
/// While the window is open. The watch writes its battery by itself only when the level or the charger changes.
const BATTERY_AGAIN: Duration = Duration::from_secs(60);
const FACE_LIMIT: Duration = Duration::from_millis(if cfg!(test) { 300 } else { 15_000 });
const RING_ANSWER: Duration = Duration::from_millis(if cfg!(test) { 300 } else { 10_000 });
const KEEP_DUMPS: usize = 30;
/// A pause this long means that the watch did not just drop its link. The phone listens for it from then on.
const LISTEN_FROM: Duration = Duration::from_millis(if cfg!(test) { 2_000 } else { 8_000 });
/// From this pause on, the attempts rest while the phone listens: they would only page a watch that is not there.
const REST_FROM: Duration = Duration::from_secs(if cfg!(test) { 2 } else { 60 });
const REST: Duration = Duration::from_secs(60 * 60);
/// From a watch that does not say its name to one attempt. The chosen one, if it is there too, comes first.
const UNKNOWN_PAUSE: Duration = Duration::from_millis(if cfg!(test) { 100 } else { 12_000 });
/// For a connection to a watch that came back.
const AWAKE: i64 = 15_000;
const UNLOCK_TAPS: u32 = 7;
/// The setting that says that the advert of the chosen watch was heard once.
const ADVERTISES: &str = "watch_advertises";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Switch {
    Notifications,
    Media,
    Internet,
    Health,
    HealthWrite,
    CompanionIdentity,
    PluginHandshake,
    FrameLog,
    Alarms,
    /// Developer: the stock alert of the watch's Clock.
    AlarmAlert,
    /// Developer: the alarm's notification as a card.
    AlarmCard,
}

/// The pages whose content costs something to keep up.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Page {
    #[default]
    Other,
    Notifications,
    Media,
    Faces,
    Developer,
}

/// What the user does with a watch face. A favorite has a number, an installed face its component.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum FaceChange {
    Show(i32),
    Remove(i32),
    Add(String),
}

/// The ring that finds the watch.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
enum Ring {
    #[default]
    Off,
    Asked,
    On,
}

#[derive(Debug)]
pub enum Event {
    // From Android.
    Resume,
    ServiceUp,
    ServiceFailed(String),
    ServiceGone,
    Network(i32, bool),
    Bluetooth(bool),
    PermissionsChanged,
    Window(bool),
    ListenerConnected(String, Vec<Vec<u8>>),
    ListenerGone,
    NotificationPosted(String, Vec<Vec<u8>>),
    NotificationRemoved(String),
    MediaChanged,
    AudioChanged(bool),
    BondedChanged,
    /// A Bluetooth link with this device opened, from either side.
    Near(String),
    /// The user unlocked the phone.
    Unlocked,
    /// This device no longer has the keys of its pairing.
    KeyMissing(String),
    /// A line for the log, of what only Android's side sees.
    Diagnostic(String),
    Heard {
        address: String,
        name: Option<String>,
        rssi: i32,
        record: Vec<u8>,
    },
    ScanFailed(String),
    /// The advert of a watch, while the phone listens for the one that is away.
    WatchHeard {
        address: String,
        name: Option<String>,
        rssi: i32,
        record: Vec<u8>,
    },
    ListenFailed(String),
    Woken,
    Gatt(String, Vec<u8>),
    HealthAnswered(i32),
    // From the features.
    Session(SessionState),
    Relay(RelayEvent),
    Listening(Option<PlatformError>),
    WatchInfo,
    Answer(Answer),
    HealthChanged,
    /// An alarm started to ring or ended on the phone.
    AlarmsChanged,
    /// The Dismiss action of the first alarm ran, asked by the watch.
    AlarmDismiss,
    Playing(Vec<Player>, Audio),
    Apps(Vec<InstalledApp>),
    Icons(Vec<(String, Vec<u8>)>),
    // From the window.
    Page(Page),
    TapVersion,
    Connect,
    Disconnect,
    ChooseWatch(String),
    ForgetWatch,
    AllowNearby,
    Set(Switch, bool),
    SetApp(String, bool),
    Face(FaceChange),
    Ring(bool),
    OpenStore,
    /// A setting of the watch by its path, and the index of the choice: 1 and 0 for a switch.
    ChangeSetting(String, usize),
    Media(Action),
    AllowHealth,
    SyncHealth {
        everything: bool,
    },
    RemoveHealth,
    SaveIdentity(IdentityText),
    RegenerateNode,
    SaveHandshake(HandshakeText),
    ResetHandshake,
    SavePhoneName(String),
    ClearLog,
    SendLog,
    LogSent(std::result::Result<(), String>),
    Scan(bool),
    ScanAll(bool),
    PairWatch,
    AskTransfer,
    Associate,
    Stop,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
enum Timer {
    MediaPush,
    AudioPush,
    SaveBytes,
    /// Refreshes what the open window shows of running things.
    Tick,
    SaveWatchInfo,
    Watchdog,
    Adverts,
    TransferLimit,
    Toast,
    Taps,
    SetupComplete,
    Returned,
    PairAgain,
    /// A watch without a name was heard.
    UnknownWatch,
    /// The phone may listen for the watch again.
    Listen,
    AlarmDismiss,
    AskBattery,
    FaceAnswer,
    RingEnd,
}

/// The switches, read by the features on their own threads.
struct Switches {
    settings: Arc<Settings>,
    on: HashMap<&'static str, AtomicBool>,
}

const ALL_SWITCHES: [Switch; 11] = {
    use Switch::*;
    [
        Notifications,
        Media,
        Internet,
        Health,
        HealthWrite,
        CompanionIdentity,
        PluginHandshake,
        FrameLog,
        Alarms,
        AlarmAlert,
        AlarmCard,
    ]
};

fn switch_key(switch: Switch) -> (&'static str, bool) {
    match switch {
        Switch::Notifications => ("bridger_enabled", true),
        Switch::Media => ("media_enabled", true),
        Switch::Internet => ("proxy_enabled", true),
        Switch::Health => ("health_enabled", true),
        Switch::HealthWrite => ("health_write", true),
        Switch::CompanionIdentity => ("companion_identity", true),
        Switch::PluginHandshake => ("plugin_handshake", true),
        // Off: it decodes every frame and writes private data to disk.
        Switch::FrameLog => ("frame_log", false),
        Switch::Alarms => ("alarms_enabled", true),
        Switch::AlarmAlert => ("alarm_alert", true),
        Switch::AlarmCard => ("alarm_notification", true),
    }
}

impl Switches {
    fn load(settings: Arc<Settings>) -> Self {
        let on = ALL_SWITCHES
            .map(switch_key)
            .map(|(key, default)| (key, AtomicBool::new(settings.flag(key, default))))
            .into();
        Self { settings, on }
    }
    fn get(&self, switch: Switch) -> bool {
        self.on[switch_key(switch).0].load(Ordering::SeqCst)
    }
    fn set(&self, switch: Switch, on: bool) {
        let key = switch_key(switch).0;
        self.on[key].store(on, Ordering::SeqCst);
        self.settings.set_flag(key, on);
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct Watch {
    address: String,
    name: String,
}

type OnView = Box<dyn Fn(Arc<View>) + Send + Sync>;

/// The handle of the engine.
pub struct Engine {
    events: Mutex<Sender<Event>>,
    view: Mutex<Arc<View>>,
    on_view: OnceLock<OnView>,
    rules: Arc<AppRules>,
    switches: Arc<Switches>,
    own_package: String,
    phone: Phone,
}

impl Engine {
    pub fn start(
        platform: Arc<dyn Platform>,
        files: &Path,
        databases: &Path,
        legacy: &str,
        info: PhoneInfo,
    ) -> Result<Arc<Self>, Box<dyn std::error::Error + Send + Sync>> {
        let log = AppLog::default();
        log.keep_in(&files.join("logs"));
        log.info(&format!(
            "OpenBridge {} starts on {} {}, Android {} ({})",
            info.version, info.brand, info.model, info.release, info.sdk
        ));
        let crash = log.clone();
        let hook = std::panic::take_hook();
        std::panic::set_hook(Box::new(move |panic| {
            crash.crash(&format!("Panic: {panic}"));
            hook(panic);
        }));
        std::fs::create_dir_all(databases)?;
        let settings = Arc::new(Settings::open(&databases.join("openbridge.db"))?);
        settings.import_legacy(legacy)?;
        let (events, inbox) = channel();
        let switches = Arc::new(Switches::load(settings.clone()));
        let rules = Arc::new(AppRules::new(settings.group(APP)));
        let engine = Arc::new(Self {
            events: Mutex::new(events.clone()),
            view: Mutex::default(),
            on_view: OnceLock::new(),
            rules: rules.clone(),
            switches: switches.clone(),
            own_package: info.own_package.clone(),
            phone: Phone(Arc::new(Logged {
                inner: platform,
                log: log.clone(),
            })),
        });
        let core = Core::new(Setup {
            phone: engine.phone.clone(),
            files,
            databases,
            info,
            settings,
            switches,
            rules,
            events,
            log,
        })?;
        let weak = Arc::downgrade(&engine);
        std::thread::Builder::new()
            .name("engine".into())
            .spawn(move || core.run(inbox, weak))?;
        Ok(engine)
    }

    pub fn send(&self, event: Event) {
        let _ = self.events.lock().unwrap().send(event);
    }

    /// The phone, for a page of the settings that the window opens.
    pub fn phone(&self) -> &Phone {
        &self.phone
    }

    /// The last thing to show.
    pub fn view(&self) -> Arc<View> {
        self.view.lock().unwrap().clone()
    }

    /// `f` hears each new [`View`] while the window is visible, on the engine's thread.
    pub fn on_view(&self, f: impl Fn(Arc<View>) + Send + Sync + 'static) {
        let _ = self.on_view.set(Box::new(f));
    }

    /// Android asks before it draws the images of a notification.
    /// Every app that posts is remembered here, because one that is refused is not reported again.
    /// The notification of a ringing alarm is read while Alarms is on, whatever the switch of the
    /// bridge says: the worker applies the rule of the alarms.
    pub fn wants_notification(&self, package: &str, flags: i32, template: Option<&str>, category: Option<&str>) -> bool {
        if package != self.own_package {
            self.rules.note_seen([package]);
        }
        let bridged = self.switches.get(Switch::Notifications) && wanted(package, flags, template, &self.own_package, &self.rules);
        bridged || (self.switches.get(Switch::Alarms) && rule::gate(package, &self.own_package, category, template))
    }
}

struct Setup<'a> {
    phone: Phone,
    files: &'a Path,
    databases: &'a Path,
    info: PhoneInfo,
    settings: Arc<Settings>,
    switches: Arc<Switches>,
    rules: Arc<AppRules>,
    events: Sender<Event>,
    log: AppLog,
}

struct Core {
    phone: Phone,
    settings: Arc<Settings>,
    switches: Arc<Switches>,
    rules: Arc<AppRules>,
    log: AppLog,
    events: Sender<Event>,
    dumps: PathBuf,
    version: String,

    // The features.
    session: Arc<Session>,
    publisher: Arc<Publisher>,
    source: Arc<Source>,
    alarms: Arc<Alarms>,
    bridge: Arc<Bridge>,
    media: Arc<Media>,
    health: Arc<HealthSync>,
    importer: Arc<Importer>,
    observer: Arc<WatchObserver>,
    control: Arc<WatchControl>,
    identities: NodeIdentityStore,
    identity: Arc<Mutex<NodeIdentity>>,
    phone_name: Arc<Mutex<String>>,
    /// Sends to the watch, in the order of what happened.
    notify: Worker,
    media_worker: Worker,
    slow: Worker,

    // The connection.
    link: Link,
    state: SessionState,
    watch: Option<Watch>,
    watch_address: Arc<Mutex<Option<String>>>,
    permissions: Permissions,
    problem: Option<String>,
    /// The title and the text of the service's notification, as Android has them.
    notice: (String, String),
    /// The change of a face that the watch has not answered, with its number there.
    face: Option<(i32, FaceChange)>,
    ring: Ring,
    /// How often this connection still tells the watch that its setup is complete.
    setup_notices: u32,
    /// The chosen watch is among the paired devices. `None` until they were read.
    paired: Option<bool>,
    /// From a new pairing until [`RETURN_PAUSE`] later, no link is opened.
    settling: Arc<AtomicBool>,
    /// The user paired the chosen watch, so it is to be connected, also after the app gave up on it.
    paired_again: bool,
    /// The watch lost the keys of its pairing, and the phone still has them.
    forgotten: bool,
    /// When the current link opened, and how many in a row the watch closed at once.
    opened: Option<Instant>,
    refusals: u32,
    /// How many links in a row the watch left without a word.
    silent: u32,
    /// When the state of the phone's Bluetooth last went to the log because of a failure.
    looked: Option<Instant>,
    /// When a link of the watch last ended a wait, and when the last attempt failed. By the wall clock, because
    /// the monotonic one stops while the phone sleeps.
    near: i64,
    failed: i64,
    /// How long a link that an attempt of ours may have opened does not count after `near`.
    near_pause: i64,
    presence: Presence,
    /// Why the last link ended.
    lost: String,

    // The internet.
    internet: Option<Internet>,
    listening: Option<Result<(), String>>,
    proxy_sessions: usize,
    network: Arc<Mutex<Option<(i32, bool)>>>,
    relayed_before: i64,
    watchdog: ProxyWatchdog,
    told_gave_up: bool,

    // The transfer request.
    devices: Devices,
    scanning: bool,
    scan_error: String,
    reply: transfer::Reply,

    // The window.
    timers: BTreeMap<Timer, Instant>,
    visible: bool,
    page: Page,
    taps: u32,
    outputs_changed: bool,
    following: bool,
    players: Arc<Vec<Player>>,
    audio: Audio,
    installed: Option<Vec<InstalledApp>>,
    loading_apps: bool,
    icons: Arc<HashMap<String, Vec<u8>>>,
    health_asked: Option<i32>,
    health_unchanged: bool,
    handshake: HandshakeConfig,
    single_attempt: bool,
    scan_all: bool,
    refused_input: String,
    frame_tap: Option<(u64, Arc<CsvDump>)>,
    associations: Vec<String>,
    toast: String,
}

impl Core {
    fn new(setup: Setup) -> Result<Self, Box<dyn std::error::Error + Send + Sync>> {
        let Setup {
            phone,
            files,
            databases,
            info,
            settings,
            switches,
            rules,
            events,
            log,
        } = setup;
        let say = log.function();
        let clock = system_clock();
        let on = |switch: Switch| {
            let switches = switches.clone();
            move || switches.get(switch)
        };
        let tell = |event: fn() -> Event| {
            let events = Mutex::new(events.clone());
            move || {
                let _ = events.lock().unwrap().send(event());
            }
        };

        let identities = NodeIdentityStore::new(settings.group(NODE));
        let identity = Arc::new(Mutex::new(identities.load()));
        let node = {
            let identity = identity.clone();
            move || identity.lock().unwrap().node_id.clone()
        };
        let sequence = Arc::new(SeqIdStore::new(settings.group(SEQUENCES)));
        let next_id: SeqIds = {
            let sequence = sequence.clone();
            Arc::new(move |node, floor| sequence.next(node, floor))
        };

        let notify = Worker::new("notifications");
        let host = Arc::new(Notifications::new(phone.clone()));
        let publisher = Publisher::new(
            host.clone(),
            node.clone(),
            next_id.clone(),
            settings.group(NOTIFICATIONS),
            clock.clone(),
            say.clone(),
        );
        // The version of the clock app, read each time the watch is told of it: it may be installed since.
        let version_of = {
            let phone = phone.clone();
            move || {
                phone
                    .0
                    .text("appInfo", &[Arg::Text(rule::clock_app())])
                    .ok()
                    .and_then(|text| serde_json::from_str::<serde_json::Value>(&text).ok())
                    .and_then(|info| info["versionCode"].as_i64())
            }
        };
        // The alarms and their listener need the session, which needs the listener: they find it here.
        let slot: Arc<OnceLock<Arc<Session>>> = Arc::default();
        let connection = {
            let slot = slot.clone();
            move || slot.get().and_then(|session| session.connection())
        };
        let alarm_events = Mutex::new(events.clone());
        let alarm_zone = phone.clone();
        let alarms = Alarms::new(Config {
            publisher: publisher.clone(),
            host: Arc::new(AlarmPhone(phone.clone())),
            executor: Arc::new(notify.clone()),
            connection: Box::new(connection.clone()),
            store: settings.group(ALARMS),
            clock: clock.clone(),
            offset: Box::new(move || alarm_zone.zone().offset_now / 1000),
            on: Box::new(on(Switch::Alarms)),
            alert: Box::new(on(Switch::AlarmAlert)),
            card: Box::new(on(Switch::AlarmCard)),
            node: Box::new(node.clone()),
            log: say.clone(),
            changed: Box::new(move |change| {
                let event = match change {
                    Change::Rings => Event::AlarmsChanged,
                    Change::Dismiss => Event::AlarmDismiss,
                };
                let _ = alarm_events.lock().unwrap().send(event);
            }),
        });
        // A swipe on the card of a ringing alarm dismisses the alarm.
        host.follow(&alarms);
        let labels = phone.clone();
        let source = Arc::new(Source {
            publisher: publisher.clone(),
            alarms: alarms.clone(),
            rules: rules.clone(),
            own_package: info.own_package.clone(),
            enabled: Box::new(on(Switch::Notifications)),
            node: Box::new(node),
            app_name: Box::new(move |package| Some(Players(labels.clone()).app(package).label).filter(|l| !l.is_empty())),
        });
        let media = Arc::new(Media::new(Arc::new(Players(phone.clone())), on(Switch::Media), say.clone()));
        let zone = phone.clone();
        let importer = Arc::new(Importer::open(ImporterConfig {
            files_dir: files.into(),
            database_dir: databases.into(),
            provider: Box::new(HealthConnect(phone.clone())),
            sync_enabled: Arc::new(on(Switch::Health)),
            write_enabled: Arc::new(on(Switch::HealthWrite)),
            zone_offset: Arc::new(move || zone.zone().offset_now / 1000),
            changed: Arc::new(tell(|| Event::HealthChanged)),
            log: say.clone(),
        })?);
        let health = Arc::new(HealthSync::new(SyncConfig {
            model: info.model.clone(),
            enabled: Arc::new(on(Switch::Health)),
            host: importer.clone(),
            capture: CaptureLog::new(files.join("health"), Arc::new(on(Switch::FrameLog))),
            changed: Arc::new(tell(|| Event::HealthChanged)),
            log: say.clone(),
        }));
        let saved = settings
            .get(APP, "watch_info")
            .and_then(|t| serde_json::from_str::<WatchInfo>(&t).ok())
            .unwrap_or_default();
        let observer = WatchObserver::new(saved, Some(files.join("faces")), clock.clone(), tell(|| Event::WatchInfo));
        // Before a connection brings new ones.
        observer.prune_pictures();
        let answers = Mutex::new(events.clone());
        let control = WatchControl::new(next_id.clone(), clock.clone(), move |answer| {
            let _ = answers.lock().unwrap().send(Event::Answer(answer));
        });

        let (health_on, alarms_on) = (on(Switch::Health), on(Switch::Alarms));
        let advertiser = CompanionAdvertiser::new(
            Profile::plugin(),
            next_id.clone(),
            on(Switch::CompanionIdentity),
            move || {
                let mut extra = control::profile();
                for (on, profile) in [(health_on(), Profile::health()), (alarms_on(), Profile::alarm())] {
                    if on {
                        extra.capabilities.extend(profile.capabilities);
                        extra.trust.extend(profile.trust);
                    }
                }
                extra
            },
            clock.clone(),
            say.clone(),
        );
        let phone_name = Arc::new(Mutex::new(settings.get(APP, "phone_name").unwrap_or_default()));
        let watch_address = Arc::new(Mutex::new(None));
        let opening = {
            let (phone, name, address) = (phone.clone(), phone_name.clone(), watch_address.clone());
            OpeningMessages::new(
                move || opening_phone(&phone, &name.lock().unwrap()),
                move || address.lock().unwrap().clone(),
                on(Switch::PluginHandshake),
                clock.clone(),
                say.clone(),
            )
        };

        let bridge = Bridge::new(
            alarms.clone(),
            advertiser.clone(),
            next_id.clone(),
            version_of,
            connection,
            clock.clone(),
            say.clone(),
        );
        // The order on the wire after a handshake. The alarm records go out on the reader thread,
        // before the cards of the notifications, which take their ids from the same counter.
        let router = Router::new(vec![
            advertiser,
            opening,
            bridge.clone(),
            publisher.clone(),
            media.clone(),
            health.clone(),
            control.clone(),
            observer.clone(),
        ]);
        let start = settings.clone();
        let states = Mutex::new(events.clone());
        let current = identity.clone();
        let session = Arc::new(Session::new(SessionConfig {
            identity: Arc::new(move || current.lock().unwrap().clone()),
            // A published record raises the stored id above the start the user entered. Then it counts.
            seq_ids: Arc::new(move |node| match sequence.current(node) {
                0 => start.number("sync_seq_id_start"),
                id => id,
            }),
            rpc_sequence: Some(Arc::new(RpcSequence::new(&*settings.group(SEQUENCES)))),
            listener: Arc::new(router),
            on_state: Arc::new(move |state| {
                let _ = states.lock().unwrap().send(Event::Session(state.clone()));
            }),
            log: say,
        }));
        let _ = slot.set(session.clone());

        let frames = log.clone();
        session.add_frame_listener(Arc::new(move |event| {
            // The watch sends large files in many pieces.
            if event.seq <= 300 || !event.is_bulk() {
                frames.detail(&format!(
                    "s{} #{} {} {}",
                    event.session,
                    event.seq,
                    event.direction,
                    event.summary()
                ));
            }
        }));

        // The accounts that older versions asked for.
        settings.put(APP, "last_transfer_accounts", None);
        let watch = settings.get(APP, "target_address").map(|address| Watch {
            name: settings.get(APP, "target_label").unwrap_or_else(|| address.clone()),
            address,
        });
        *watch_address.lock().unwrap() = watch.as_ref().map(|w| w.address.clone());
        let link = Link {
            wanted: settings.flag("connection_enabled", false),
            has_watch: watch.is_some(),
            ..Default::default()
        };
        let mut core = Self {
            handshake: load_handshake(&settings),
            single_attempt: settings.flag("hs_single_attempt", false),
            relayed_before: settings.number("proxy_bytes_relayed"),
            phone,
            settings,
            switches,
            rules,
            log,
            events,
            dumps: files.join("sessions"),
            version: info.version,
            session,
            media,
            health,
            importer,
            observer,
            control,
            identities,
            identity,
            phone_name,
            publisher,
            source,
            alarms,
            bridge,
            notify,
            media_worker: Worker::new("media"),
            slow: Worker::new("lists"),
            link,
            state: SessionState::Idle,
            watch,
            watch_address,
            permissions: Permissions::default(),
            problem: None,
            notice: Default::default(),
            face: None,
            ring: Ring::Off,
            setup_notices: 0,
            paired: None,
            settling: Arc::default(),
            paired_again: false,
            forgotten: false,
            opened: None,
            refusals: 0,
            silent: 0,
            looked: None,
            near: 0,
            failed: 0,
            near_pause: NEAR_AGAIN,
            presence: Presence::default(),
            lost: String::new(),
            internet: None,
            listening: None,
            proxy_sessions: 0,
            network: Arc::default(),
            watchdog: ProxyWatchdog::default(),
            told_gave_up: false,
            devices: Devices::default(),
            scanning: false,
            scan_error: String::new(),
            reply: transfer::Reply::default(),
            timers: BTreeMap::new(),
            visible: false,
            page: Page::Other,
            taps: 0,
            outputs_changed: false,
            following: false,
            players: Arc::default(),
            audio: Audio::default(),
            installed: None,
            loading_apps: false,
            icons: Arc::default(),
            health_asked: None,
            health_unchanged: false,
            scan_all: false,
            refused_input: String::new(),
            frame_tap: None,
            associations: Vec::new(),
            toast: String::new(),
        };
        core.update_frame_log();
        Ok(core)
    }

    fn run(mut self, inbox: Receiver<Event>, engine: Weak<Engine>) {
        self.read_permissions();
        loop {
            let next = self.timers.values().min().copied();
            let first = match next {
                None => inbox.recv().map_err(|_| RecvTimeoutError::Disconnected),
                Some(at) => inbox.recv_timeout(at.saturating_duration_since(Instant::now())),
            };
            // Everything that waits is handled before the window is drawn once.
            let mut event = match first {
                Ok(event) => Some(event),
                Err(RecvTimeoutError::Timeout) => None,
                Err(RecvTimeoutError::Disconnected) => return,
            };
            while let Some(e) = event {
                if matches!(e, Event::Stop) {
                    self.session.disconnect();
                    return;
                }
                if let Some(text) = diagnostics::describe(&e) {
                    self.log.detail(&text);
                }
                self.handle(e);
                event = inbox.try_recv().ok();
            }
            self.fire();
            self.reconcile();
            self.update_notice();
            let Some(engine) = engine.upgrade() else { return };
            self.show(&engine);
        }
    }

    fn after(&mut self, timer: Timer, wait: Duration) {
        self.timers.insert(timer, Instant::now() + wait);
    }

    fn fire(&mut self) {
        let now = Instant::now();
        let due: Vec<Timer> = self.timers.iter().filter(|(_, at)| **at <= now).map(|(t, _)| *t).collect();
        for timer in due {
            self.timers.remove(&timer);
            match timer {
                Timer::MediaPush => self.push_media(),
                Timer::AudioPush => self.push_audio(),
                Timer::SaveBytes => self.save_bytes(),
                Timer::Tick => {}
                Timer::SaveWatchInfo => self.save_watch_info(),
                Timer::Watchdog => self.watchdog_due(),
                Timer::Adverts => self.expire_adverts(),
                Timer::TransferLimit => self.end_transfer(Err("The watch did not answer")),
                Timer::Toast => self.toast.clear(),
                Timer::Taps => self.taps = 0,
                Timer::SetupComplete => self.send_setup_complete(),
                Timer::UnknownWatch => self.watch_heard(Heard::Unknown, "without a name"),
                // It only wakes the engine, which listens again when it may.
                Timer::Listen => {}
                Timer::AskBattery => self.ask_battery(),
                Timer::FaceAnswer => {
                    self.face = None;
                    self.say("The watch did not answer");
                }
                Timer::RingEnd => {
                    if std::mem::take(&mut self.ring) == Ring::Asked {
                        self.say("The watch did not answer");
                    }
                }
                Timer::AlarmDismiss => {
                    let alarms = self.alarms.clone();
                    self.notify.run(move || alarms.fallback());
                }
                // Nothing happens when the first request already asks the user.
                Timer::PairAgain => {
                    if let Some(watch) = self.watch.as_ref().filter(|_| self.paired == Some(false)) {
                        let started = self.phone.ask("createBond", &[Arg::Text(&watch.address)]);
                        self.log.info(&format!("Pairing asked again: {started}"));
                    }
                }
                Timer::Returned => {
                    self.settling.store(false, Ordering::SeqCst);
                    if std::mem::take(&mut self.paired_again) {
                        self.link.refused = false;
                        self.problem = None;
                        self.want(true);
                    }
                    self.session.retry_now();
                }
            }
        }
    }

    fn handle(&mut self, event: Event) {
        match event {
            Event::Resume => {
                self.link.refused = false;
                self.read_permissions();
                self.load_bonded();
            }
            Event::ServiceUp => {
                self.link.service = Service::Up;
                self.link.refused = false;
                self.follow_media();
            }
            Event::ServiceFailed(message) => {
                self.log.error(&format!("The service could not start: {message}"));
                self.link.service = Service::Off;
                self.link.refused = true;
                self.problem = Some("Android stopped the connection in the background. Open OpenBridge to connect.".into());
            }
            Event::ServiceGone => {
                // The end of a service we stopped may arrive after we asked for the next one.
                if self.link.service == Service::Up {
                    self.link.service = Service::Off;
                    self.follow_media();
                }
            }
            Event::Network(kind, metered) => {
                *self.network.lock().unwrap() = Some((kind, metered));
                if let Some(internet) = &self.internet {
                    internet.network_changed();
                }
            }
            Event::Bluetooth(on) => {
                self.permissions.bluetooth_on = on;
                if let Some(internet) = &self.internet {
                    internet.bluetooth(on);
                }
                if on {
                    self.session.retry_now();
                    self.load_bonded();
                } else {
                    self.stop_scan();
                }
            }
            Event::PermissionsChanged => {
                self.read_permissions();
                self.load_bonded();
                self.importer.refresh();
            }
            Event::Window(visible) => self.window(visible),
            Event::ListenerConnected(json, images) => {
                self.permissions.notification_access = true;
                let (source, phone, log) = (self.source.clone(), self.phone.clone(), self.log.clone());
                self.notify.run(move || match source.listener_connected(&json, &shared(images)) {
                    Ok(keys) => phone.act("forgetActions", &[Arg::Text(&serde_json::json!(keys).to_string())]),
                    Err(e) => log.error(&format!("Notifications: {e}")),
                });
            }
            Event::ListenerGone => {
                // What rings is not known any more until the listener is back.
                let alarms = self.alarms.clone();
                self.notify.run(move || alarms.listener_gone());
            }
            Event::NotificationPosted(json, images) => {
                let (source, log) = (self.source.clone(), self.log.clone());
                self.notify.run(move || {
                    if let Err(e) = source.posted(&json, &shared(images)) {
                        log.error(&format!("Notification: {e}"));
                    }
                });
            }
            Event::NotificationRemoved(json) => {
                let (source, log) = (self.source.clone(), self.log.clone());
                self.notify.run(move || {
                    if let Err(e) = source.removed(&json) {
                        log.error(&format!("Notification: {e}"));
                    }
                });
            }
            Event::MediaChanged => self.after(Timer::MediaPush, MEDIA_PAUSE),
            Event::AudioChanged(outputs) => {
                self.outputs_changed |= outputs;
                self.after(Timer::AudioPush, MEDIA_PAUSE);
            }
            Event::BondedChanged => self.load_bonded(),
            Event::Near(address) => self.watch_is_near(&address),
            // In case the watch came back and Android said nothing of its link.
            Event::WatchHeard {
                address,
                name,
                rssi,
                record,
            } => {
                let Some(watch) = self.watch.as_ref().filter(|_| self.presence.listening) else {
                    return;
                };
                match who(&address, name.as_deref(), &record, (&watch.address, &watch.name)) {
                    Some(Heard::Ours) => self.watch_heard(Heard::Ours, &format!("{rssi} dBm")),
                    // Ours is known by its name or its address, so this one is another.
                    Some(Heard::Unknown) if self.settings.flag(ADVERTISES, false) => {}
                    Some(Heard::Unknown) if !self.timers.contains_key(&Timer::UnknownWatch) => {
                        self.after(Timer::UnknownWatch, UNKNOWN_PAUSE)
                    }
                    _ => {}
                }
            }
            Event::ListenFailed(message) => self.listen_failed(&message),
            // An alarm that woke the phone: a timer may be over that did not run while it slept.
            Event::Woken => {}
            Event::Unlocked => {
                let waits = matches!(self.state, SessionState::Reconnecting { .. });
                if waits && !(0..UNLOCK_AGAIN).contains(&(now_ms() - self.failed)) {
                    self.session.try_once();
                }
            }
            Event::Diagnostic(text) => self.log.detail(&text),
            Event::KeyMissing(address) => self.forgotten |= self.is_chosen(&address),
            Event::Heard {
                address,
                name,
                rssi,
                record,
            } => {
                self.devices.heard(address, name, rssi, &record, Instant::now());
                self.expire_adverts();
            }
            Event::ScanFailed(message) => {
                self.scanning = false;
                self.scan_error = message;
            }
            Event::Gatt(event, data) => self.gatt(&event, &data),
            Event::HealthAnswered(granted) => {
                self.health_unchanged = self.health_asked.take() == Some(granted);
                self.importer.refresh();
            }
            Event::Session(state) => self.session_state(state),
            Event::Relay(event) => self.relay(event),
            Event::Listening(result) => {
                self.listening = Some(match result {
                    None => {
                        self.watchdog.listening();
                        Ok(())
                    }
                    Some(e) => {
                        self.watchdog.not_listening();
                        self.log.error(&format!("Internet: {e}"));
                        Err(e.message)
                    }
                });
                self.arm_watchdog();
            }
            Event::WatchInfo => {
                if !self.timers.contains_key(&Timer::SaveWatchInfo) {
                    self.after(Timer::SaveWatchInfo, SAVE_WATCH_INFO);
                }
            }
            Event::Answer(answer) => self.answered(answer),
            Event::HealthChanged => {}
            // The rings are read for each view; the event wakes the engine.
            Event::AlarmsChanged => {}
            Event::AlarmDismiss => self.after(Timer::AlarmDismiss, ALARM_FALLBACK),
            Event::Playing(players, audio) => {
                self.players = Arc::new(players);
                self.audio = audio;
            }
            Event::Apps(apps) => self.apps_loaded(apps),
            Event::Icons(icons) => Arc::make_mut(&mut self.icons).extend(icons),
            Event::Page(page) => {
                self.page = page;
                self.refused_input.clear();
                if page != Page::Developer {
                    self.stop_scan();
                } else {
                    self.associations = self.phone.read("associations", &[]).unwrap_or_default();
                }
                if page == Page::Notifications {
                    self.load_apps();
                }
                self.follow_media();
                if page == Page::Media {
                    self.after(Timer::MediaPush, Duration::ZERO);
                }
            }
            Event::TapVersion => self.tap_version(),
            Event::Connect => {
                self.connect();
                if self.paired == Some(false) && self.permissions.nearby {
                    self.pair_watch();
                }
            }
            Event::Disconnect => {
                self.want(false);
                self.problem = None;
            }
            Event::ChooseWatch(address) => self.choose_watch(&address),
            Event::ForgetWatch => {
                self.want(false);
                self.set_watch(None);
            }
            Event::AllowNearby => self.phone.act("requestNearby", &[]),
            Event::Set(switch, on) => self.set_switch(switch, on),
            Event::SetApp(package, allowed) => {
                if self.rules.set_allowed(&package, allowed) {
                    self.phone.act("refreshNotifications", &[]);
                }
            }
            Event::Face(change) => self.change_face(change),
            Event::Ring(on) => self.ring_watch(on),
            Event::OpenStore => self.open_store(),
            Event::ChangeSetting(path, choice) => self.change_setting(&path, choice),
            Event::Media(action) => {
                let media = self.media.clone();
                let token = self.players.first().map(|p| p.token);
                self.media_worker.run(move || {
                    media.command(token, action);
                });
                self.after(Timer::MediaPush, MEDIA_PAUSE);
            }
            Event::AllowHealth => {
                self.health_asked = Some(self.importer.status().provider.granted as i32);
                self.health_unchanged = false;
                self.phone.act("requestHealthPermissions", &[]);
            }
            Event::SyncHealth { everything } => self.sync_health(everything),
            Event::RemoveHealth => self.importer.remove_all(),
            Event::SaveIdentity(text) => match text.identity() {
                Ok((identity, start)) => {
                    self.identities.save(&identity);
                    self.settings.set_number("sync_seq_id_start", start);
                    *self.identity.lock().unwrap() = identity;
                    self.refused_input.clear();
                    self.say("Saved. It applies on the next connection.");
                }
                Err(e) => self.refused_input = e,
            },
            Event::RegenerateNode => {
                *self.identity.lock().unwrap() = self.identities.regenerate(8);
                self.say("New node id. It applies on the next connection.");
            }
            Event::SaveHandshake(text) => match text.config() {
                Ok(config) => {
                    self.single_attempt = text.single_attempt;
                    self.settings.set_flag("hs_single_attempt", text.single_attempt);
                    self.set_handshake(config);
                }
                Err(e) => self.refused_input = e,
            },
            Event::ResetHandshake => self.set_handshake(HandshakeConfig::default()),
            Event::SavePhoneName(name) => {
                let name = name.trim().to_string();
                self.settings.put(APP, "phone_name", Some(&name));
                *self.phone_name.lock().unwrap() = name;
                self.say("Saved. It applies on the next connection.");
            }
            Event::SendLog => self.send_log(),
            Event::LogSent(Ok(())) => self.say("The log is in Downloads"),
            Event::LogSent(Err(e)) => {
                self.log.error(&format!("The log could not be sent: {e}"));
                self.say("The log could not be saved");
            }
            Event::ClearLog => self.log.clear(),
            Event::Scan(true) => self.start_scan(),
            Event::Scan(false) => self.stop_scan(),
            Event::ScanAll(all) => self.scan_all = all,
            Event::PairWatch if self.paired != Some(false) => self.phone.act("openBluetoothSettings", &[]),
            Event::PairWatch => self.pair_watch(),
            Event::AskTransfer => self.ask_transfer(),
            Event::Associate => {
                let address = self.watch.as_ref().map(|w| w.address.clone());
                self.phone.act("associate", &[address.as_deref().map_or(Arg::Null, Arg::Text)]);
            }
            Event::Stop => {}
        }
    }

    // ---- the connection

    fn read_permissions(&mut self) {
        self.permissions = self.phone.permissions();
        self.link.nearby = self.permissions.nearby;
    }

    fn want(&mut self, wanted: bool) {
        self.link.wanted = wanted;
        self.settings.set_flag("connection_enabled", wanted);
    }

    fn connect(&mut self) {
        if self.watch.is_none() {
            return;
        }
        self.problem = None;
        self.link.refused = false;
        self.want(true);
        self.read_permissions();
        if !self.permissions.nearby {
            self.phone.act("requestNearby", &[]);
        } else if !self.permissions.post_notifications {
            self.phone.act("requestPostNotifications", &[]);
        }
    }

    /// Pairs by the saved address. A watch that still has its half of an old pairing is not visible to a search. It
    /// refuses the first request, and then deletes its half (`KeyMissingReceiver` of its WearServices), so the
    /// second one succeeds.
    fn pair_watch(&mut self) {
        let Some(watch) = self.watch.clone() else { return };
        if self.phone.ask("createBond", &[Arg::Text(&watch.address)]) {
            self.say("Compare the code on the phone and the watch");
            self.after(Timer::PairAgain, PAIR_AGAIN);
        } else {
            self.say("Pairing did not start. Pair the watch in the Bluetooth settings.");
        }
    }

    fn end_session(&mut self) {
        self.link.session = SessionPhase::Ending;
        self.session.disconnect();
    }

    /// Takes the steps the link asks for, until it asks for none.
    fn reconcile(&mut self) {
        while let Some(step) = self.link.next() {
            match step {
                Step::StartService => {
                    self.link.service = Service::Starting;
                    let (title, text) = self.notice();
                    let started = self.phone.0.act("startService", &[Arg::Text(&title), Arg::Text(&text)]);
                    self.notice = (title, text);
                    if let Err(e) = started {
                        self.handle(Event::ServiceFailed(e.message));
                    }
                }
                Step::StopService => {
                    self.link.service = Service::Off;
                    self.phone.act("stopService", &[]);
                    self.follow_media();
                }
                Step::Connect => self.start_session(),
                Step::Disconnect => self.end_session(),
            }
        }
        self.reconcile_internet();
        self.reconcile_presence();
        if self.link.transfer && self.link.service == Service::Up && !self.timers.contains_key(&Timer::TransferLimit) {
            self.start_transfer();
        }
    }

    fn start_session(&mut self) {
        let Some(watch) = &self.watch else { return };
        let link = WatchLink::new(self.phone.clone(), watch.address.clone(), self.settling.clone(), self.log.clone());
        let reconnect = ReconnectPolicy {
            max_attempts: self.single_attempt.then_some(1),
            ..Default::default()
        };
        let options = ConnectOptions {
            handshake: self.handshake.clone(),
            reconnect,
            retry_first: true,
        };
        // A run that is still there reports its end, and the next step connects.
        let started = self.session.connect(Arc::new(link), options);
        self.link.session = if started { SessionPhase::Running } else { SessionPhase::Ending };
    }

    fn session_state(&mut self, state: SessionState) {
        match &state {
            SessionState::Idle => self.link.session = SessionPhase::Idle,
            SessionState::Failed { reason } => {
                // A run that was asked to end did not fail.
                if self.link.session != SessionPhase::Ending {
                    self.log.error(&format!("The session failed: {reason}"));
                    self.problem = Some(reason.clone());
                    // Without the permission the link waits for it. Anything else needs the user.
                    self.read_permissions();
                    if self.permissions.nearby {
                        self.want(false);
                    }
                }
                self.link.session = SessionPhase::Idle;
            }
            SessionState::Connecting {
                handshake: true,
                transfer: false,
                ..
            } => self.opened = Some(Instant::now()),
            SessionState::Reconnecting { reason, delay, attempt } => {
                // With an empty battery, one more attempt after the first failure is enough.
                self.presence.away |= *delay >= LISTEN_FROM || (*attempt > 2 && self.empty().is_some());
                let long = *delay >= REST_FROM || self.empty().is_some();
                if self.presence.away && long && self.may_rest() {
                    self.session.rest(REST);
                }
                self.lost = reason.clone();
                self.failed = now_ms();
                if self.timers.remove(&Timer::SaveWatchInfo).is_some() {
                    self.save_watch_info();
                }
                self.silent = if reason.starts_with(NO_ANSWER) { self.silent + 1 } else { 0 };
                self.look_at_the_link();
                if let Some(opened) = self.opened.take() {
                    let refused = opened.elapsed() < REFUSED_WITHIN;
                    self.refusals = if refused { self.refusals + 1 } else { 0 };
                }
            }
            SessionState::Connected { .. } => {
                self.setup_notices = SETUP_COMPLETE_TIMES;
                self.after(Timer::SetupComplete, Duration::ZERO);
                self.after(Timer::AskBattery, Duration::ZERO);
                self.settings.set_number("last_connected", now_ms());
                self.problem = None;
                self.forgotten = false;
                self.silent = 0;
                self.near_pause = NEAR_AGAIN;
            }
            _ => {}
        }
        if matches!(
            state,
            SessionState::Connected { .. } | SessionState::Idle | SessionState::Failed { .. }
        ) {
            if self.presence.alive {
                self.phone.act("stayAwake", &[Arg::Long(0)]);
            }
            self.presence.over();
        }
        if matches!(state, SessionState::Connected { .. }) {
            self.watchdog.session_up();
        } else {
            // The answers of a link that ended do not come any more.
            (self.face, self.ring) = (None, Ring::Off);
            self.timers.remove(&Timer::FaceAnswer);
            self.timers.remove(&Timer::RingEnd);
            self.watchdog.session_down();
        }
        self.arm_watchdog();
        self.state = state;
    }

    /// After a failure: what Android says about the watch, and which services the watch offers now.
    fn look_at_the_link(&mut self) {
        let Some(watch) = &self.watch else { return };
        if self.looked.is_some_and(|at| at.elapsed() < LOOK_AGAIN) {
            return;
        }
        self.looked = Some(Instant::now());
        let (phone, log, address) = (self.phone.clone(), self.log.clone(), watch.address.clone());
        self.slow.run(move || {
            log.detail(&format!(
                "The phone after a failure:\n{}",
                phone.0.text("snapshot", &[]).unwrap_or_default()
            ));
            // Its answer comes as a diagnostic.
            let _ = phone.0.ask("fetchServices", &[Arg::Text(&address)]);
        });
    }

    fn send_log(&mut self) {
        self.say("Preparing the log");
        let settings: Vec<String> = ALL_SWITCHES.iter().map(|s| format!("{s:?}={}", self.switches.get(*s))).collect();
        let identity = self.identity.lock().unwrap().clone();
        let watch = self.watch_view();
        let head = format!(
            "OpenBridge {} log\nshown: {} / {}\nwatch: {:?}\nsession: {:?}\nlink: {:?}\npaired {:?}, key lost {}, refusals {}, silent {}\nidentity: {identity:?}, first sequence id {}\nhandshake: {:?}\nswitches: {}\npermissions: {:?}",
            self.version,
            watch.status,
            watch.detail,
            self.watch,
            self.state,
            self.link,
            self.paired,
            self.forgotten,
            self.refusals,
            self.silent,
            self.settings.number("sync_seq_id_start"),
            self.handshake,
            settings.join(", "),
            self.permissions,
        );
        let (phone, log, events) = (self.phone.clone(), self.log.clone(), self.events.clone());
        self.slow.run(move || {
            let read = |name| phone.0.text(name, &[]).unwrap_or_else(|e| format!("not read: {e}"));
            let head = format!("{head}\n\n==== the phone\n{}", read("snapshot"));
            let sent = log.export(&head, &read("systemLog")).map_err(|e| e.to_string()).and_then(|path| {
                phone
                    .0
                    .act("shareLog", &[Arg::Text(&path.to_string_lossy())])
                    .map_err(|e| e.to_string())
            });
            let _ = events.send(Event::LogSent(sent));
        });
    }

    fn send_setup_complete(&mut self) {
        let Some(conn) = self.session.connection() else { return };
        if !self.switches.get(Switch::PluginHandshake) || conn.send_rpc(SETUP_COMPLETE, &[], &apps::plugin(), None).is_err() {
            return;
        }
        self.setup_notices = self.setup_notices.saturating_sub(1);
        if self.setup_notices > 0 {
            self.after(Timer::SetupComplete, SETUP_COMPLETE_PAUSE);
        }
    }

    // ---- what the user asks of the watch

    fn ask_battery(&mut self) {
        let Some(conn) = self.session.connection() else { return };
        if self.control.ask_battery(&conn).is_ok() && self.visible {
            self.after(Timer::AskBattery, BATTERY_AGAIN);
        }
    }

    fn change_face(&mut self, change: FaceChange) {
        // One at a time: the watch takes a second or two for each.
        if self.face.is_some() {
            return;
        }
        let Some(conn) = self.session.connection() else {
            return self.say("Connect the watch first");
        };
        let sent = match &change {
            FaceChange::Show(id) => self.control.change_face(&conn, *id),
            FaceChange::Remove(id) => self.control.remove_face(&conn, *id),
            FaceChange::Add(component) => self.control.add_face(&conn, component),
        };
        if let Ok(request) = sent {
            self.face = Some((request, change));
            self.after(Timer::FaceAnswer, FACE_LIMIT);
        }
    }

    fn ring_watch(&mut self, on: bool) {
        let Some(conn) = self.session.connection() else {
            return self.say("Connect the watch first");
        };
        if self.control.ring(&conn, on).is_err() {
            return;
        }
        if on {
            self.ring = Ring::Asked;
            self.after(Timer::RingEnd, RING_ANSWER);
        } else {
            self.ring = Ring::Off;
            self.timers.remove(&Timer::RingEnd);
        }
    }

    fn open_store(&mut self) {
        let Some(conn) = self.session.connection() else {
            return self.say("Connect the watch first");
        };
        if self.control.open_store(&conn).is_ok() {
            self.say("Look at the watch");
        }
    }

    fn change_setting(&mut self, path: &str, choice: usize) {
        let Some(conn) = self.session.connection() else {
            return self.say("Connect the watch first");
        };
        let Some((item, form, value)) = self.observer.change(path, choice) else {
            return;
        };
        if self.control.set(&conn, &item, &form, &value).is_ok() {
            self.log.info(&format!("Watch setting written: {path}"));
            self.observer.setting_changed(path, value);
        }
    }

    fn answered(&mut self, answer: Answer) {
        match answer {
            Answer::Face(request, result) => {
                let Some((_, change)) = self.face.take_if(|(asked, _)| *asked == request) else {
                    return;
                };
                self.timers.remove(&Timer::FaceAnswer);
                match (result, change) {
                    (Ok(()), FaceChange::Show(id)) => self.observer.face_changed(id),
                    // The lists follow with the items of the watch.
                    (Ok(()), _) => {}
                    (Err(reason), _) => self.say(reason),
                }
            }
            // An answer after the user stopped it is an old one.
            Answer::Ringing(Ok(())) if self.ring == Ring::Asked => {
                self.ring = Ring::On;
                self.after(Timer::RingEnd, Duration::from_secs(control::RING_SECONDS));
            }
            Answer::Ringing(Ok(())) => {}
            Answer::Ringing(Err(reason)) => {
                self.ring = Ring::Off;
                self.timers.remove(&Timer::RingEnd);
                self.say(reason);
            }
            Answer::Opened(true) => {}
            Answer::Opened(false) => self.say("The watch could not open the Galaxy Store"),
            Answer::RingEnded => {
                self.ring = Ring::Off;
                self.timers.remove(&Timer::RingEnd);
            }
        }
    }

    /// The title and the text of the notification: the watch, and its battery while it is connected.
    fn notice(&self) -> (String, String) {
        let title = self.watch.as_ref().map_or("Watch", |w| text::short_name(&w.name));
        if self.link.transfer {
            return (title.into(), "Asking the watch for a transfer".into());
        }
        let watch = self.watch_view();
        let text = match (watch.link, watch.battery) {
            (LinkView::Connected, Some(level)) if watch.charging => format!("Battery {level}%, charging"),
            (LinkView::Connected, Some(level)) => format!("Battery {level}%"),
            // While the service starts, the session has not begun.
            (LinkView::Off, _) => "Connecting".into(),
            _ => watch.status,
        };
        (title.into(), text)
    }

    fn update_notice(&mut self) {
        if self.link.service != Service::Up || !(self.link.wanted || self.link.transfer) {
            return;
        }
        let notice = self.notice();
        if notice != self.notice {
            self.phone.act("updateService", &[Arg::Text(&notice.0), Arg::Text(&notice.1)]);
            self.notice = notice;
        }
    }

    fn choose_watch(&mut self, address: &str) {
        let Some(device) = self.devices.find(address) else { return };
        if !device.usable() {
            self.say("Pair the watch first, then choose it from the paired devices");
            return;
        }
        let watch = Watch {
            address: device.classic().to_uppercase(),
            name: device.label(),
        };
        self.set_watch(Some(watch));
    }

    fn set_watch(&mut self, watch: Option<Watch>) {
        if self.watch.as_ref().map(|w| &w.address) == watch.as_ref().map(|w| &w.address) {
            return;
        }
        if self.link.session == SessionPhase::Running {
            self.end_session();
        }
        self.settings.put(APP, "target_address", watch.as_ref().map(|w| w.address.as_str()));
        self.settings.put(APP, "target_label", watch.as_ref().map(|w| w.name.as_str()));
        self.settings.set_number("last_connected", 0);
        self.settings.set_flag(ADVERTISES, false);
        // What the other watch said about itself is not true of this one.
        self.observer.reset();
        self.save_watch_info();
        self.internet = None;
        *self.watch_address.lock().unwrap() = watch.as_ref().map(|w| w.address.clone());
        self.link.has_watch = watch.is_some();
        self.problem = None;
        self.watch = watch;
        self.paired = None;
        self.forgotten = false;
        self.refusals = 0;
        self.load_bonded();
    }

    fn set_handshake(&mut self, config: HandshakeConfig) {
        save_handshake(&self.settings, &config);
        self.handshake = config;
        self.refused_input.clear();
        self.say("Saved. It applies on the next connection.");
    }

    // ---- the internet

    /// The listeners run while the service is up for a session and the switch is on.
    fn reconcile_internet(&mut self) {
        let run = self.link.service == Service::Up && self.link.wanted && self.switches.get(Switch::Internet);
        if run && self.internet.is_none() {
            let Some(watch) = &self.watch else { return };
            let network = self.network.clone();
            let state = move || {
                let (network_type, metered) = network.lock().unwrap().unwrap_or((-1, false));
                NetworkState {
                    network_type: if network_type > 4 { -1 } else { network_type },
                    metered,
                }
            };
            // Each piece of traffic is an event. The engine hears of the first one after it looked.
            let noticed = Arc::new(AtomicBool::new(false));
            let relay_events = Mutex::new(self.events.clone());
            let seen = noticed.clone();
            let relay = Relay::new(state, move |event| {
                if matches!(event, RelayEvent::BytesRelayed { .. }) && seen.swap(true, Ordering::Relaxed) {
                    return;
                }
                let _ = relay_events.lock().unwrap().send(Event::Relay(event));
            });
            let listening = Mutex::new(self.events.clone());
            let bluetooth = self.permissions.bluetooth_on;
            let internet = Internet::start(
                self.phone.clone(),
                watch.address.clone(),
                bluetooth,
                relay,
                noticed,
                move |result| {
                    let _ = listening.lock().unwrap().send(Event::Listening(result));
                },
            );
            self.internet = Some(internet);
        } else if !run && self.internet.is_some() {
            self.save_bytes();
            if let Some(internet) = self.internet.take() {
                self.relayed_before += internet.relayed();
            }
            self.listening = None;
            self.proxy_sessions = 0;
            self.watchdog.not_listening();
            self.arm_watchdog();
        }
    }

    fn relay(&mut self, event: RelayEvent) {
        match event {
            RelayEvent::SessionAccepted { active, .. } => {
                self.proxy_sessions = active;
                self.told_gave_up = false;
                self.watchdog.proxy_session();
                self.arm_watchdog();
                self.log.info(&format!("Internet: the watch attached ({active} open)"));
            }
            RelayEvent::SessionClosed { active, .. } => {
                self.proxy_sessions = active;
                self.log.info(&format!("Internet: the watch detached ({active} open)"));
            }
            RelayEvent::SessionRejected { reason } => self.log.error(&format!("Internet: refused, {reason}")),
            RelayEvent::BytesRelayed { .. } => {
                if !self.timers.contains_key(&Timer::SaveBytes) {
                    self.after(Timer::SaveBytes, SAVE_BYTES);
                }
            }
        }
    }

    fn relayed(&self) -> i64 {
        self.relayed_before + self.internet.as_ref().map_or(0, Internet::relayed)
    }

    fn save_bytes(&mut self) {
        self.timers.remove(&Timer::SaveBytes);
        if let Some(internet) = &self.internet {
            internet.notice_traffic();
        }
        self.settings.set_number("proxy_bytes_relayed", self.relayed());
    }

    fn arm_watchdog(&mut self) {
        match self.watchdog.deadline() {
            Some(at) => {
                self.timers.insert(Timer::Watchdog, at);
            }
            None => {
                self.timers.remove(&Timer::Watchdog);
                if self.watchdog.gave_up() && !self.told_gave_up {
                    self.told_gave_up = true;
                    self.log
                        .error("Internet: the watch does not attach. Turn its Bluetooth off and on, or restart it.");
                }
            }
        }
    }

    fn watchdog_due(&mut self) {
        if self.watchdog.take_bounce() {
            self.log
                .error("Internet: the watch did not attach. Reconnecting, so that it starts its proxy again.");
            self.session.bounce(BOUNCE_PAUSE);
        }
        self.arm_watchdog();
    }

    // ---- the switches

    fn set_switch(&mut self, switch: Switch, on: bool) {
        if self.switches.get(switch) == on {
            return;
        }
        self.switches.set(switch, on);
        match switch {
            // What is on the watch stays there until it is dismissed. The phone forgets that it sent it.
            Switch::Notifications if !on => {
                let publisher = self.publisher.clone();
                self.notify.run(move || publisher.clear());
            }
            Switch::Notifications => self.phone.act("refreshNotifications", &[]),
            Switch::Media => {
                self.follow_media();
                self.after(Timer::MediaPush, Duration::ZERO);
            }
            Switch::Health | Switch::HealthWrite => self.importer.refresh(),
            Switch::FrameLog => self.update_frame_log(),
            Switch::Internet | Switch::CompanionIdentity | Switch::PluginHandshake => {}
            // Both on the worker, in the order of the switches. Off: the rings end first, so `stopped`
            // goes before `noti_map` false. On: the capability and the records, then the shell lists
            // the notifications again, which brings the alarms after both.
            Switch::Alarms => {
                let (alarms, bridge) = (self.alarms.clone(), self.bridge.clone());
                self.notify.run(move || {
                    alarms.switched(on);
                    bridge.switched(on);
                });
                if on {
                    self.phone.act("refreshNotifications", &[]);
                }
            }
            // Both on the worker, in the order of the rings.
            Switch::AlarmAlert => {
                let alarms = self.alarms.clone();
                self.notify.run(move || alarms.alert_switched());
            }
            Switch::AlarmCard => {
                let alarms = self.alarms.clone();
                self.notify.run(move || alarms.card_switched());
            }
        }
    }

    // ---- media

    fn follow_media(&mut self) {
        let for_watch = self.link.service == Service::Up && self.switches.get(Switch::Media);
        let follow = for_watch || (self.visible && self.page == Page::Media);
        if follow != self.following {
            self.following = follow;
            self.phone.act("followMedia", &[Arg::Bool(follow)]);
            if follow {
                self.after(Timer::MediaPush, Duration::ZERO);
            } else {
                self.players = Arc::default();
            }
        }
    }

    fn push_media(&mut self) {
        self.timers.remove(&Timer::AudioPush);
        let outputs = std::mem::take(&mut self.outputs_changed);
        let (media, session, phone) = (self.media.clone(), self.session.clone(), self.phone.clone());
        let window = (self.visible && self.following).then(|| Mutex::new(self.events.clone()));
        self.media_worker.run(move || {
            if let Some(conn) = session.connection() {
                media.changed(&conn);
                if outputs {
                    media.audio_changed(&conn, true);
                }
            }
            if let Some(events) = window {
                read_players(&media, &phone, &events);
            }
        });
    }

    fn push_audio(&mut self) {
        let outputs = std::mem::take(&mut self.outputs_changed);
        let (media, session, phone) = (self.media.clone(), self.session.clone(), self.phone.clone());
        let window = (self.visible && self.following).then(|| Mutex::new(self.events.clone()));
        self.media_worker.run(move || {
            if let Some(conn) = session.connection() {
                media.audio_changed(&conn, outputs);
            }
            if let Some(events) = window {
                read_players(&media, &phone, &events);
            }
        });
    }

    // ---- health

    fn sync_health(&mut self, everything: bool) {
        let since = if everything { 0 } else { self.importer.last_sync_time() };
        let asked = self.session.connection().is_some_and(|conn| self.health.request(&conn, since));
        self.say(if asked {
            "The watch was asked for its data"
        } else {
            "Connect the watch first"
        });
    }

    // ---- the apps of the notifications page

    fn load_apps(&mut self) {
        if self.loading_apps {
            return;
        }
        self.loading_apps = true;
        let (phone, events) = (self.phone.clone(), self.events.clone());
        self.slow.run(move || {
            let _ = events.send(Event::Apps(phone.installed_apps()));
        });
    }

    fn apps_loaded(&mut self, apps: Vec<InstalledApp>) {
        self.loading_apps = false;
        // An empty list is a failure, not a phone without apps.
        if apps.is_empty() {
            return;
        }
        let installed: BTreeSet<&str> = apps.iter().map(|a| a.package.as_str()).collect();
        let known: Vec<String> = self.rules.seen_apps().into_iter().chain(self.rules.apps_off()).collect();
        self.rules
            .forget(known.iter().map(String::as_str).filter(|p| !installed.contains(p)));
        self.installed = Some(apps);
        let missing: Vec<String> = self
            .app_rows()
            .into_iter()
            .map(|a| a.package)
            .filter(|p| !self.icons.contains_key(p))
            .collect();
        let (phone, events) = (self.phone.clone(), self.events.clone());
        self.slow.run(move || {
            for some in missing.chunks(24) {
                let icons = some.iter().filter_map(|p| Some((p.clone(), phone.icon(p, 96, "png")?))).collect();
                if events.send(Event::Icons(icons)).is_err() {
                    return;
                }
            }
        });
    }

    /// The apps that posted, then the others with a launcher icon, each part by name.
    fn app_rows(&self) -> Vec<AppView> {
        let (seen, off) = (self.rules.seen_apps(), self.rules.apps_off());
        let mut rows: Vec<AppView> = match &self.installed {
            None => return Vec::new(),
            Some(apps) => apps
                .iter()
                .filter(|a| a.package != self.source.own_package)
                .filter(|a| a.launcher || seen.contains(&a.package) || off.contains(&a.package))
                .map(|a| AppView {
                    posted: seen.contains(&a.package),
                    allowed: !off.contains(&a.package),
                    package: a.package.clone(),
                    label: a.label.clone(),
                })
                .collect(),
        };
        rows.sort_by_cached_key(|a| (!a.posted, a.label.to_lowercase()));
        rows
    }

    // ---- devices and the transfer request

    fn load_bonded(&mut self) {
        if !self.permissions.nearby {
            return;
        }
        let bonded = match self.phone.bonded() {
            Ok(bonded) => bonded,
            Err(e) => return self.log.error(&format!("The paired devices: {e}")),
        };
        self.follow_pairing(&bonded);
        let bonded = bonded.into_iter().map(|b| (b.address, b.name)).collect();
        self.devices.set_bonded(bonded, Instant::now());
    }

    fn is_chosen(&self, address: &str) -> bool {
        self.watch.as_ref().is_some_and(|w| w.address.eq_ignore_ascii_case(address))
    }

    /// Keeps the chosen watch when it was paired again: it may have another address then.
    fn follow_pairing(&mut self, bonded: &[Bonded]) {
        // Android lists nothing while Bluetooth is off.
        let Some(watch) = self.watch.as_ref().filter(|_| self.permissions.bluetooth_on) else {
            return;
        };
        let is = |address: &str| watch.address.eq_ignore_ascii_case(address);
        let named = |b: &&Bonded| b.name.as_ref() == Some(&watch.name);
        // Listed under a private address, the name has to do, and the saved address stays the one to use.
        let mut paired = bonded.iter().any(|b| is(&b.address) || (!b.fixed && named(&b)));
        if !paired {
            let named: Vec<_> = bonded.iter().filter(named).collect();
            if let [found] = named[..] {
                self.log.info(&format!("{} is paired as {} now", watch.name, found.address));
                let address = found.address.to_uppercase();
                self.settings.put(APP, "target_address", Some(&address));
                *self.watch_address.lock().unwrap() = Some(address.clone());
                self.watch = Some(Watch {
                    address,
                    name: watch.name.clone(),
                });
                if self.link.session == SessionPhase::Running {
                    self.end_session();
                }
                paired = true;
            }
        }
        let before = self.paired.replace(paired);
        if before != Some(paired) {
            self.forgotten = false;
            self.refusals = 0;
            if before == Some(false) {
                self.paired_again = true;
                self.settling.store(true, Ordering::SeqCst);
                self.lost = GETTING_READY.into();
                self.after(Timer::Returned, RETURN_PAUSE);
            }
        }
    }

    /// The watch came back by itself: do not let it wait for the end of a pause.
    fn watch_is_near(&mut self, address: &str) {
        let waits = matches!(self.state, SessionState::Reconnecting { .. });
        if !waits || !self.is_chosen(address) {
            return;
        }
        let now = now_ms();
        // A clock that was set back makes nothing recent.
        let within = |since: i64, limit: i64| (0..limit).contains(&(now - since));
        let ours = within(self.failed, OWN_LINK);
        // Its advert says better than our own link that it is back.
        if ours && self.may_rest() {
            return;
        }
        let pause = if ours { self.near_pause } else { NEAR_AGAIN };
        if within(self.near, pause) {
            return;
        }
        self.near_pause = if ours { (pause * 2).min(NEAR_MOST) } else { NEAR_AGAIN };
        self.near = now;
        self.after(Timer::Returned, RETURN_PAUSE);
    }

    /// The level at which the battery of the watch most likely ran out, while the watch is away.
    fn empty(&self) -> Option<u8> {
        if self.presence.alive || matches!(self.state, SessionState::Connected { .. }) {
            return None;
        }
        empty(
            self.observer.battery(),
            &self.observer.power(),
            self.observer.battery_time(),
            now_ms(),
        )
    }

    fn can_listen(&self) -> bool {
        self.permissions.scan && self.permissions.bluetooth_on && self.paired != Some(false) && !self.forgotten
    }

    /// The attempts rest only when listening is known to find this watch.
    fn may_rest(&self) -> bool {
        self.can_listen() && !self.presence.refused && self.settings.flag(ADVERTISES, false)
    }

    /// Listens while the watch is away, and only then.
    fn reconcile_presence(&mut self) {
        let away = self.presence.away && self.link.service == Service::Up && self.link.wanted;
        let listen = away && self.can_listen();
        if !listen {
            self.timers.remove(&Timer::UnknownWatch);
            self.timers.remove(&Timer::Listen);
            self.stop_listening();
        } else if !self.presence.listening {
            let now = now_ms();
            let wait = self.presence.wait(now);
            if wait > 0 {
                if !self.timers.contains_key(&Timer::Listen) {
                    self.after(Timer::Listen, Duration::from_millis(wait as u64));
                    self.phone.act("wakeIn", &[Arg::Long(wait)]);
                }
                return;
            }
            match self.phone.0.act("listenForWatch", &[Arg::Bool(true)]) {
                Ok(()) => self.presence.started(now),
                Err(e) => self.listen_failed(&e.message),
            }
        }
    }

    fn stop_listening(&mut self) {
        if std::mem::take(&mut self.presence.listening) {
            self.phone.act("listenForWatch", &[Arg::Bool(false)]);
        }
    }

    fn listen_failed(&mut self, message: &str) {
        self.log.error(&format!("The phone cannot listen for the watch: {message}"));
        self.presence.failed(now_ms());
        // The attempts may rest because of the listening.
        self.session.try_once();
    }

    /// The watch is there, so it is connected now.
    fn watch_heard(&mut self, heard: Heard, how: &str) {
        self.log.info(&format!("The watch is back ({how})"));
        self.timers.remove(&Timer::UnknownWatch);
        self.stop_listening();
        let first = self.presence.heard(heard, now_ms());
        self.phone.act("stayAwake", &[Arg::Long(AWAKE)]);
        match heard {
            Heard::Ours => {
                if !self.settings.flag(ADVERTISES, false) {
                    self.settings.set_flag(ADVERTISES, true);
                }
                // Several attempts, because the data layer of a watch that starts comes after its advert. One that
                // refused them all gets a single one each time.
                if first {
                    self.session.retry_now();
                } else {
                    self.session.try_once();
                }
            }
            Heard::Unknown => self.session.try_once(),
        }
    }

    fn expire_adverts(&mut self) {
        match self.devices.expire(Instant::now()) {
            Some(at) => {
                self.timers.insert(Timer::Adverts, at);
            }
            None => {
                self.timers.remove(&Timer::Adverts);
            }
        }
    }

    fn start_scan(&mut self) {
        self.read_permissions();
        if !self.permissions.scan {
            self.phone.act("requestNearby", &[]);
            return;
        }
        self.devices.clear_live();
        self.scan_error.clear();
        self.load_bonded();
        match self.phone.0.act("startScan", &[]) {
            Ok(()) => self.scanning = true,
            Err(e) => self.scan_error = e.message,
        }
    }

    fn stop_scan(&mut self) {
        if std::mem::take(&mut self.scanning) {
            self.phone.act("stopScan", &[]);
        }
    }

    fn chosen_device(&self) -> Option<&Device> {
        self.devices.find(&self.watch.as_ref()?.address)
    }

    fn transfer_now(&self) -> Option<Transfer> {
        self.chosen_device()?.advert.as_ref()?.transfer()
    }

    fn ask_transfer(&mut self) {
        if self.link.session != SessionPhase::Idle || self.link.transfer || self.transfer_now() != Some(Transfer::Ask) {
            self.say("The watch must be disconnected, near, and ready for a transfer");
            return;
        }
        self.stop_scan();
        self.want(false);
        self.link.refused = false;
        self.link.transfer = true;
    }

    fn start_transfer(&mut self) {
        let Some(address) = self.chosen_device().map(|d| d.address.clone()) else {
            return self.end_transfer(Err("The watch is no longer near"));
        };
        self.reply = transfer::Reply::default();
        self.after(Timer::TransferLimit, TRANSFER_LIMIT);
        let request = transfer::request();
        let args = [
            Arg::Text(&address),
            Arg::Text(transfer::SERVICE),
            Arg::Text(transfer::CHARACTERISTIC),
            Arg::Int(transfer::MTU),
            Arg::Bytes(&request),
        ];
        if let Err(e) = self.phone.0.act("gattStart", &args) {
            self.log.error(&format!("Transfer: {e}"));
            self.end_transfer(Err("The request could not be sent"));
        }
    }

    fn gatt(&mut self, event: &str, data: &[u8]) {
        if !self.link.transfer {
            return;
        }
        match event {
            "data" => {
                if let Some(end) = self.reply.feed(data) {
                    self.end_transfer(end);
                }
            }
            "failed" => {
                self.log.error(&format!("Transfer: {}", String::from_utf8_lossy(data)));
                self.end_transfer(Err("The request to the watch failed"));
            }
            other => self.log.info(&format!("Transfer: {other}")),
        }
    }

    fn end_transfer(&mut self, end: Result<&'static str, &'static str>) {
        self.timers.remove(&Timer::TransferLimit);
        self.link.transfer = false;
        self.phone.act("gattStop", &[]);
        match end {
            Ok(text) => self.log.info(text),
            Err(text) => self.log.error(text),
        }
        self.say(end.unwrap_or_else(|e| e));
    }

    // ---- the window

    fn window(&mut self, visible: bool) {
        self.visible = visible;
        if visible {
            self.read_permissions();
            self.load_bonded();
            // The user looks: do not let them wait for the end of a pause.
            if !self.timers.contains_key(&Timer::Returned) {
                self.session.retry_now();
            }
            self.after(Timer::MediaPush, Duration::ZERO);
            self.after(Timer::AskBattery, Duration::ZERO);
            if self.page == Page::Notifications {
                self.load_apps();
            }
        } else {
            self.stop_scan();
            self.timers.remove(&Timer::Tick);
            self.timers.remove(&Timer::AskBattery);
        }
        self.follow_media();
    }

    fn tap_version(&mut self) {
        if self.unlocked() {
            return;
        }
        self.taps += 1;
        self.after(Timer::Taps, Duration::from_secs(4));
        if self.taps >= UNLOCK_TAPS {
            self.taps = 0;
            self.settings.set_flag("developer_mode", true);
            self.say("Developer page unlocked");
        }
    }

    fn unlocked(&self) -> bool {
        self.settings.flag("developer_mode", false)
    }

    fn say(&mut self, text: &str) {
        self.toast = text.into();
        self.after(Timer::Toast, Duration::from_secs(5));
    }

    fn save_watch_info(&mut self) {
        match serde_json::to_string(&self.observer.snapshot()) {
            Ok(text) => self.settings.put(APP, "watch_info", Some(&text)),
            Err(e) => self.log.error(&format!("The watch's settings could not be kept: {e}")),
        }
    }

    fn update_frame_log(&mut self) {
        let on = self.switches.get(Switch::FrameLog);
        match (&self.frame_tap, on) {
            (None, true) => {
                prune(&self.dumps, KEEP_DUMPS - 1);
                let dump = Arc::new(CsvDump::new(self.dumps.clone(), "rfcomm"));
                let (file, log) = (dump.clone(), self.log.clone());
                let id = self.session.add_frame_listener(Arc::new(move |event| {
                    if let Err(e) = file.write(event) {
                        log.error(&format!("The frame file: {e}"));
                    }
                    let arrow = if event.direction == Direction::Tx { "OUT" } else { "IN" };
                    log.keep(&format!("{arrow} {} B  {}", event.length, event.describe(300)), false);
                }));
                self.frame_tap = Some((id, dump));
            }
            (Some(_), false) => {
                if let Some((id, dump)) = self.frame_tap.take() {
                    self.session.remove_frame_listener(id);
                    dump.close();
                }
            }
            _ => {}
        }
    }

    // ---- the view

    fn show(&mut self, engine: &Engine) {
        if !self.visible {
            return;
        }
        let view = self.view(engine);
        let changed = *engine.view() != view;
        if changed {
            let view = Arc::new(view);
            *engine.view.lock().unwrap() = view.clone();
            if let Some(on_view) = engine.on_view.get() {
                on_view(view);
            }
        }
        // Positions, amounts and "minutes ago" move on their own. Only an open window needs them.
        let playing = self.page == Page::Media && self.players.first().is_some_and(Player::is_playing);
        let wait = if playing || self.proxy_sessions > 0 { 1 } else { 30 };
        let due = Instant::now() + Duration::from_secs(wait);
        let at = self.timers.entry(Timer::Tick).or_insert(due);
        *at = (*at).min(due);
    }

    fn view(&self, engine: &Engine) -> View {
        let previous = engine.view();
        let developer = self.page == Page::Developer;
        let (internet, internet_rows) = self.internet_view();
        let (health, health_state, health_records) = self.health_view();
        let apps = if self.page == Page::Notifications {
            Arc::new(self.app_rows())
        } else {
            previous.apps.clone()
        };
        let (faces, more_faces, pictures) = if self.page == Page::Faces {
            let (faces, more) = self.observer.faces();
            (self.face_views(faces), self.face_views(more), self.observer.pictures())
        } else {
            (previous.faces.clone(), previous.more_faces.clone(), previous.pictures.clone())
        };
        let groups = |groups: Vec<openbridge_datalayer::watchinfo::Group>| {
            let rows = |rows: Vec<(&str, String)>| rows.into_iter().map(|(l, v)| (l.to_string(), v)).collect();
            groups.into_iter().map(|g| (g.title.to_string(), rows(g.rows))).collect()
        };
        View {
            version: self.version.clone(),
            developer_unlocked: self.unlocked(),
            watch: self.watch_view(),
            permissions: self.permissions.clone(),
            can_connect: self.watch.is_some() && self.permissions.nearby,
            bonded: self.devices.paired().into_iter().map(|d| self.device_view(d, false)).collect(),
            scanned: if developer { self.scanned() } else { Vec::new() },
            scan_all: self.scan_all,
            notifications: self.notifications_view(),
            alarms: self.alarms_view(),
            apps_loading: self.loading_apps && self.installed.is_none(),
            apps,
            icons: self.icons.clone(),
            media: self.media_view(),
            players: self.players.clone(),
            audio: self.audio.clone(),
            internet,
            internet_rows,
            health,
            health_state,
            health_records,
            watch_settings: self.observer.settings_rows(),
            faces,
            more_faces,
            pictures,
            ring: match self.ring {
                Ring::Off => "",
                Ring::Asked => "Asking the watch",
                Ring::On => "Ringing",
            },
            about: groups(self.observer.about_groups()),
            developer: if developer {
                self.developer_view()
            } else {
                previous.developer.clone()
            },
            log: if developer { self.log.lines() } else { Vec::new() },
            toast: self.toast.clone(),
        }
    }

    fn face_views(&self, faces: Vec<Face>) -> Vec<FaceView> {
        let busy = |face: &Face| match &self.face {
            Some((_, FaceChange::Show(id) | FaceChange::Remove(id))) => face.id == Some(*id),
            Some((_, FaceChange::Add(component))) => face.id.is_none() && face.component == *component,
            None => false,
        };
        let view = |face: Face| FaceView {
            busy: busy(&face),
            id: face.id,
            component: face.component,
            name: face.name,
            picture: face.picture,
            active: face.active,
        };
        faces.into_iter().map(view).collect()
    }

    fn watch_view(&self) -> WatchView {
        let Some(watch) = &self.watch else { return WatchView::default() };
        let last = text::ago(self.settings.number("last_connected"), now_ms());
        let last = if last.is_empty() { last } else { format!("Last connected {last}") };
        let view = |link, status: &str, detail: String, detail_is_error| WatchView {
            chosen: true,
            name: watch.name.clone(),
            link,
            status: status.into(),
            detail,
            detail_is_error,
            battery: self.observer.battery(),
            charging: false,
            power: String::new(),
            states: String::new(),
            fix: "",
        };
        if self.link.wanted && !self.permissions.nearby {
            return view(LinkView::Failed, "Not connected", "Allow Nearby devices".into(), true);
        }
        if self.link.wanted && !self.permissions.bluetooth_on {
            return view(LinkView::Connecting, "Waiting for Bluetooth", String::new(), false);
        }
        let connected = matches!(self.state, SessionState::Connected { .. });
        if self.link.wanted && !connected && (self.forgotten || self.paired == Some(false)) {
            let (detail, fix) = if self.forgotten {
                let detail = "The watch lost its pairing. If Android asks, confirm the code. Otherwise forget the watch and pair it again.";
                (detail, "Open Bluetooth settings")
            } else {
                ("This phone has no pairing with the watch.", "Pair the watch")
            };
            return WatchView {
                fix,
                ..view(LinkView::Connecting, "Not paired", detail.into(), false)
            };
        }
        if self.link.wanted && !connected && self.refusals >= REFUSALS {
            let detail = "The watch belongs to another phone or app. Forget it in the Bluetooth settings. On the watch, open Settings, General, Transfer watch. Then come back here and pair it.";
            return WatchView {
                fix: "Open Bluetooth settings",
                ..view(LinkView::Connecting, "The watch refuses the connection", detail.into(), false)
            };
        }
        if self.link.wanted && !connected && self.silent >= SILENCES {
            let detail = "It is paired and in range, but says nothing. Restart the watch.";
            return view(LinkView::Connecting, "The watch does not answer", detail.into(), false);
        }
        if let Some(level) = self.empty().filter(|_| self.link.wanted && self.presence.away) {
            let told = text::ago(self.observer.battery_time(), now_ms());
            let detail = format!("It was at {level}%, {told}.");
            return view(LinkView::Connecting, "Battery probably empty", detail, false);
        }
        match &self.state {
            _ if self.link.session == SessionPhase::Ending => view(LinkView::Off, "Disconnecting", String::new(), false),
            SessionState::Connected { .. } => WatchView {
                charging: self.observer.power().charging,
                power: text::power(&self.observer.power()),
                states: self.observer.states().join(", "),
                ..view(LinkView::Connected, "Connected", String::new(), false)
            },
            SessionState::Connecting { transfer: true, .. } => view(LinkView::Connecting, "Setting up the watch", String::new(), false),
            // The reason stays during the next attempt, so that the page does not move with each one.
            SessionState::Connecting { attempt, .. } if *attempt > 1 => {
                view(LinkView::Connecting, "Reconnecting", self.lost.clone(), false)
            }
            SessionState::Connecting { .. } => view(LinkView::Connecting, "Connecting", String::new(), false),
            SessionState::Reconnecting { .. } => view(LinkView::Connecting, "Reconnecting", self.lost.clone(), false),
            _ if self.link.service == Service::Starting => view(LinkView::Connecting, "Connecting", String::new(), false),
            _ => match &self.problem {
                Some(problem) => view(LinkView::Failed, "Not connected", problem.clone(), true),
                None => view(LinkView::Off, "Not connected", last, false),
            },
        }
    }

    fn notifications_view(&self) -> ServiceView {
        let enabled = self.switches.get(Switch::Notifications);
        let attention = enabled && !self.permissions.notification_access;
        let off = self.rules.apps_off().len();
        let line = match (enabled, attention, off) {
            (false, ..) => "Off".into(),
            (_, true, _) => "Needs notification access".into(),
            (.., 0) => "All apps".into(),
            (.., 1) => "All apps but one".into(),
            (.., n) => format!("All apps but {n}"),
        };
        ServiceView { enabled, line, attention }
    }

    fn alarms_view(&self) -> ServiceView {
        let enabled = self.switches.get(Switch::Alarms);
        let attention = enabled && !self.permissions.notification_access;
        let line = match (enabled, attention, self.alarms.ringing()) {
            (false, ..) => "Off".into(),
            (_, true, _) => "Needs notification access".into(),
            (_, _, Some(ringing)) => format!("Ringing: {ringing}"),
            _ => "On".into(),
        };
        ServiceView { enabled, line, attention }
    }

    fn media_view(&self) -> ServiceView {
        let enabled = self.switches.get(Switch::Media);
        let line = match self.players.first() {
            _ if !enabled => "Off".into(),
            Some(p) => {
                let what = if p.title.is_empty() { &p.label } else { &p.title };
                format!("{} {what}", if p.is_playing() { "Playing" } else { "Paused:" })
            }
            None => "Nothing playing".into(),
        };
        ServiceView {
            enabled,
            line,
            attention: false,
        }
    }

    fn internet_view(&self) -> (ServiceView, Rows) {
        let enabled = self.switches.get(Switch::Internet);
        let connected = matches!(self.state, SessionState::Connected { .. });
        let relayed = text::bytes(self.relayed());
        let (line, attention) = match &self.listening {
            _ if !enabled => ("Off".into(), false),
            Some(Err(_)) if connected => ("Bluetooth refuses to listen".into(), true),
            Some(Ok(())) if self.proxy_sessions > 0 => (format!("In use, {relayed}"), false),
            Some(Ok(())) if connected && self.watchdog.gave_up() => ("The watch does not attach. Restart it.".into(), true),
            _ if connected => ("Ready".into(), false),
            _ => ("Starts with the connection".into(), false),
        };
        let network = *self.network.lock().unwrap();
        let mut rows = vec![("Shared so far".to_string(), relayed)];
        if let Some(internet) = &self.internet {
            rows.push(("Since connecting".into(), text::bytes(internet.relayed())));
        }
        // Android reports it while the service runs.
        if self.link.service == Service::Up && network.is_some() {
            rows.push(("Phone network".into(), text::network(network).into()));
        }
        (ServiceView { enabled, line, attention }, rows)
    }

    fn health_view(&self) -> (ServiceView, HealthView, Rows) {
        let enabled = self.switches.get(Switch::Health);
        let status = self.importer.status();
        let ready = status.provider.provider == Availability::Available;
        let missing = ready && status.provider.granted < status.provider.needed;
        let last_sync = text::ago(status.last_sync_time, now_ms());
        let line = if !enabled {
            "Off".into()
        } else if !ready {
            "Needs Health Connect".into()
        } else if missing {
            "Needs permissions".into()
        } else if last_sync.is_empty() {
            "No data yet".into()
        } else {
            format!("Synced {last_sync}")
        };
        let attention = enabled && status.write_enabled && (!ready || missing);
        let state = HealthView {
            provider: match status.provider.provider {
                Availability::Available => "available",
                Availability::Update => "update",
                Availability::Missing => "missing",
            },
            write: status.write_enabled,
            granted: status.provider.granted as i32,
            needed: status.provider.needed as i32,
            request_unchanged: self.health_unchanged && missing,
            last_sync,
            waiting: status.pending as i32,
            busy: status.busy,
            error: status.last_error.clone().unwrap_or_default(),
            can_sync: enabled && matches!(self.state, SessionState::Connected { .. }),
        };
        let records = RECORDS.iter().filter_map(|(kind, label)| {
            let count = status.counts.get(*kind).filter(|c| **c > 0)?;
            Some((label.to_string(), count.to_string()))
        });
        (ServiceView { enabled, line, attention }, state, records.collect())
    }

    fn device_view(&self, d: &Device, detail: bool) -> DeviceView {
        let address = d.classic().to_string();
        let mut parts = vec![address.clone()];
        if detail {
            if d.address != address {
                parts.push(format!("heard from {}", d.address));
            }
            parts.extend(d.rssi.map(|r| format!("{r} dBm")));
            if d.bonded.is_some() {
                parts.push("paired".into());
            }
            parts.extend(d.advert.as_ref().map(|a| a.describe()));
        }
        DeviceView {
            selected: self.watch.as_ref().is_some_and(|w| w.address.eq_ignore_ascii_case(&address)),
            name: d.label(),
            detail: if detail { parts.join(", ") } else { String::new() },
            usable: d.usable(),
            watch: d.looks_like_a_watch(),
            address,
        }
    }

    fn scanned(&self) -> Vec<DeviceView> {
        let all = self.scan_all;
        self.devices
            .iter()
            .filter(|d| all || d.bonded.is_some() || d.looks_like_a_watch())
            .map(|d| self.device_view(d, true))
            .collect()
    }

    fn developer_view(&self) -> DeveloperView {
        let session = match &self.state {
            SessionState::Idle => "Idle".into(),
            SessionState::Connecting { transfer: true, .. } => "Taking the watch over".into(),
            SessionState::Connecting { attempt, handshake, .. } => {
                format!(
                    "Connecting, attempt {attempt}, {}",
                    if *handshake { "waiting for the watch" } else { "opening the link" }
                )
            }
            SessionState::Connected { peer_node, .. } => format!("Connected to node {}", peer_node.as_deref().unwrap_or("?")),
            SessionState::Reconnecting { attempt, delay, reason } => {
                format!("Attempt {attempt} after {} s. {reason}", delay.as_secs())
            }
            SessionState::Failed { reason, .. } => format!("Failed. {reason}"),
        };
        let file = self.frame_tap.as_ref().and_then(|(_, dump)| dump.current_file());
        DeveloperView {
            session,
            identity: IdentityText::of(&self.identity.lock().unwrap(), self.settings.number("sync_seq_id_start")),
            handshake: HandshakeText::of(&self.handshake, self.single_attempt),
            companion_identity: self.switches.get(Switch::CompanionIdentity),
            plugin_handshake: self.switches.get(Switch::PluginHandshake),
            alarm_alert: self.switches.get(Switch::AlarmAlert),
            alarm_card: self.switches.get(Switch::AlarmCard),
            phone_name: self.phone_name.lock().unwrap().clone(),
            frame_log: self.switches.get(Switch::FrameLog),
            dump_file: file
                .and_then(|f| Some(f.file_name()?.to_string_lossy().into_owned()))
                .unwrap_or_default(),
            scanning: self.scanning,
            scan_error: self.scan_error.clone(),
            transfer: match self.transfer_now() {
                Some(Transfer::Ask) => "ask",
                Some(Transfer::Pair) => "pair",
                None => "",
            },
            transfer_running: self.link.transfer,
            associations: self.associations.join(", "),
            error: self.refused_input.clone(),
        }
    }
}

/// The record types of Health Connect with the names the page gives them, in its order.
const RECORDS: [(&str, &str); 15] = [
    ("StepsRecord", "Steps"),
    ("DistanceRecord", "Distance"),
    ("ActiveCaloriesBurnedRecord", "Active calories"),
    ("HeartRateRecord", "Heart rate"),
    ("HeartRateVariabilityRmssdRecord", "Heart rate variability"),
    ("OxygenSaturationRecord", "Oxygen saturation"),
    ("RespiratoryRateRecord", "Respiratory rate"),
    ("SleepSessionRecord", "Sleep"),
    ("ExerciseSessionRecord", "Workouts"),
    ("FloorsClimbedRecord", "Floors"),
    ("WeightRecord", "Weight"),
    ("BodyFatRecord", "Body fat"),
    ("BasalMetabolicRateRecord", "Basal metabolic rate"),
    ("HeightRecord", "Height"),
    ("SkinTemperatureRecord", "Skin temperature"),
];

fn shared(images: Vec<Vec<u8>>) -> Vec<Arc<[u8]>> {
    images.into_iter().map(Into::into).collect()
}

/// The players for the window, the one the watch shows first.
fn read_players(media: &Media, phone: &Phone, events: &Mutex<Sender<Event>>) {
    let phone = Players(phone.clone());
    let mut players = phone.sessions();
    let first = media.now().map(|p| p.token);
    players.sort_by_key(|p| Some(p.token) != first);
    let _ = events.lock().unwrap().send(Event::Playing(players, phone.audio()));
}

/// This phone as the opening messages describe it, read for each connection.
fn opening_phone(phone: &Phone, name: &str) -> Result<OpeningPhone, String> {
    let info: PhoneInfo = phone.read("phone", &[]).map_err(|e| e.to_string())?;
    let zone: crate::platform::Zone = phone.read("timeZone", &[]).map_err(|e| e.to_string())?;
    Ok(OpeningPhone {
        name: if name.is_empty() { info.model.clone() } else { name.into() },
        model: info.model,
        brand: info.brand,
        release: info.release,
        sdk: info.sdk,
        build_id: info.build_id,
        locale: Locale {
            language: info.language,
            country: info.country,
            variant: info.variant,
            script: info.script,
            unicode_extension: info.unicode_extension,
        },
        time_zone: TimeZone {
            id: zone.id,
            raw_offset: zone.raw_offset,
            offset_now: zone.offset_now,
            offset_in_ten_days: zone.offset_in_ten_days,
            next_transition: zone.next_transition,
        },
        one_ui_version: 0,
        sim_country: String::new(),
    })
}

/// Keeps the newest `keep` frame files.
fn prune(dir: &Path, keep: usize) {
    let mut files: Vec<PathBuf> = std::fs::read_dir(dir)
        .into_iter()
        .flatten()
        .filter_map(|f| Some(f.ok()?.path()))
        .filter(|p| p.to_string_lossy().ends_with(".frames.csv"))
        .collect();
    files.sort();
    for old in files.iter().rev().skip(keep) {
        let _ = std::fs::remove_file(old);
    }
}
