//! The whole engine with a fake phone and a fake watch: what the user does and what the watch gets.

use std::collections::HashMap;
use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use openbridge_datalayer::alarm::{self, DISMISS, SNOOZE};
use openbridge_datalayer::bundle::{Read, Writer};
use openbridge_datalayer::control;
use openbridge_transport::api::apps;
use openbridge_transport::fakewatch::{link, FakeWatch};
use openbridge_transport::proto::{DataBundle, RootMessage, SetDataItem};
use openbridge_transport::Stream;
use prost::Message as _;
use serde_json::{json, Value};

use crate::engine::{Engine, Event, FaceChange, Page, Switch};
use crate::platform::{Arg, Platform, PlatformError, Result};
use crate::view::{LinkView, View};

const WATCH: &str = "AA:BB:CC:DD:EE:FF";
const FLOW: &str = "fafbdd20-83f0-4389-addf-917ac9dae5b2";

#[derive(Default)]
struct State {
    answers: HashMap<&'static str, Value>,
    calls: Vec<String>,
    streams: HashMap<i32, Stream>,
    /// The watch's ends of the data-layer links, in order.
    watches: Vec<Stream>,
    /// The listening sockets by service, and the peers that wait to be accepted.
    listening: HashMap<i32, String>,
    peers: Vec<(String, i32)>,
    refuse_service: bool,
}

#[derive(Default)]
struct FakePhone {
    state: Mutex<State>,
    changed: Condvar,
    handles: AtomicI32,
    engine: Mutex<Option<Arc<Engine>>>,
}

impl FakePhone {
    fn new() -> Arc<Self> {
        let phone = Arc::new(Self::default());
        for (name, answer) in [
            (
                "permissions",
                json!({"nearby": true, "scan": true, "postNotifications": true, "notificationAccess": true, "bluetoothOn": true}),
            ),
            (
                "phone",
                json!({"model": "Pixel", "ownPackage": "dev.appolon.openbridge", "language": "en", "country": "US", "sdk": 36}),
            ),
            (
                "timeZone",
                json!({"id": "Europe/Paris", "rawOffset": 3_600_000, "offsetNow": 3_600_000, "offsetInTenDays": 3_600_000}),
            ),
            (
                "bonded",
                json!([{"address": WATCH, "name": "Galaxy Watch6"}, {"address": "11:22:33:44:55:66", "name": "Buds"}]),
            ),
            ("associations", json!([])),
            ("mediaSessions", json!([])),
            ("audio", json!({"volume": 5, "max": 25})),
            ("appInfo", json!({"label": "Chat", "version": "1"})),
            (
                "installedApps",
                json!([{"package": "chat", "label": "Chat", "launcher": true}, {"package": "sys", "label": "System", "launcher": false}]),
            ),
            ("healthStatus", json!({"provider": "missing"})),
        ] {
            phone.answer(name, answer);
        }
        phone
    }
    fn answer(&self, name: &'static str, value: Value) {
        self.state.lock().unwrap().answers.insert(name, value);
    }
    fn handle(&self) -> i32 {
        self.handles.fetch_add(1, Ordering::SeqCst) + 1
    }
    fn wait<T>(&self, what: &str, mut take: impl FnMut(&mut State) -> Option<T>) -> T {
        let end = Instant::now() + Duration::from_secs(5);
        let mut state = self.state.lock().unwrap();
        loop {
            if let Some(found) = take(&mut state) {
                return found;
            }
            let left = end.saturating_duration_since(Instant::now());
            assert!(!left.is_zero(), "waited for {what}; calls: {:?}", state.calls);
            state = self.changed.wait_timeout(state, left).unwrap().0;
        }
    }
    fn watch(&self) -> FakeWatch {
        FakeWatch::new(self.wait("a link", |s| (!s.watches.is_empty()).then(|| s.watches.remove(0))))
    }
    fn called(&self, call: &str) {
        self.wait(call, |s| {
            s.calls.iter().position(|c| c.starts_with(call)).map(|i| s.calls.remove(i))
        });
    }
    fn count(&self, call: &str) -> usize {
        self.state.lock().unwrap().calls.iter().filter(|c| c.starts_with(call)).count()
    }
    fn tell(&self, event: Event) {
        let engine = self.engine.lock().unwrap().clone();
        if let Some(engine) = engine {
            engine.send(event);
        }
    }
}

impl Platform for FakePhone {
    fn act(&self, name: &str, args: &[Arg]) -> Result<()> {
        let handle = if let Some(Arg::Int(h)) = args.first() { *h } else { 0 };
        let refuse = {
            let mut state = self.state.lock().unwrap();
            state.calls.push(format!("{name} {args:?}"));
            if name == "close" {
                state.listening.remove(&handle);
                if let Some(stream) = state.streams.remove(&handle) {
                    (stream.closer)();
                }
            }
            state.refuse_service
        };
        self.changed.notify_all();
        match name {
            "startService" if refuse => self.tell(Event::ServiceFailed("not allowed in the background".into())),
            "startService" => self.tell(Event::ServiceUp),
            "stopService" => self.tell(Event::ServiceGone),
            _ => {}
        }
        Ok(())
    }
    fn ask(&self, name: &str, args: &[Arg]) -> Result<bool> {
        self.act(name, args).map(|()| true)
    }
    fn text(&self, name: &str, _args: &[Arg]) -> Result<String> {
        if name == "remoteAddress" {
            return Ok(WATCH.to_lowercase());
        }
        let state = self.state.lock().unwrap();
        state
            .answers
            .get(name)
            .map(Value::to_string)
            .ok_or_else(|| PlatformError::new(format!("no answer for {name}")))
    }
    fn number(&self, name: &str, args: &[Arg]) -> Result<i32> {
        match (name, args) {
            ("openRfcomm", _) => {
                let (ours, theirs) = link();
                let handle = self.handle();
                let mut state = self.state.lock().unwrap();
                state.streams.insert(handle, ours);
                state.watches.push(theirs);
                self.changed.notify_all();
                Ok(handle)
            }
            ("listenRfcomm", [_, Arg::Text(uuid)]) => {
                let handle = self.handle();
                self.state.lock().unwrap().listening.insert(handle, uuid.to_string());
                self.changed.notify_all();
                Ok(handle)
            }
            ("accept", [Arg::Int(handle)]) => {
                let mut state = self.state.lock().unwrap();
                loop {
                    let Some(uuid) = state.listening.get(handle).cloned() else {
                        return Err(PlatformError::new("closed"));
                    };
                    if let Some(i) = state.peers.iter().position(|(u, _)| *u == uuid) {
                        return Ok(state.peers.remove(i).1);
                    }
                    state = self.changed.wait(state).unwrap();
                }
            }
            _ => Err(PlatformError::new("unknown")),
        }
    }
    fn bytes(&self, _name: &str, _args: &[Arg]) -> Result<Option<Vec<u8>>> {
        Ok(None)
    }
    fn stream(self: Arc<Self>, handle: i32) -> Stream {
        self.state.lock().unwrap().streams.remove(&handle).expect("a connected socket")
    }
}

struct Rig {
    phone: Arc<FakePhone>,
    engine: Arc<Engine>,
    /// The files of the engine, removed with the rig unless the test brought its own.
    _dir: Option<tempfile::TempDir>,
}

const SAVED: &str = r#"{"openbridge":{"target_address":"AA:BB:CC:DD:EE:FF","target_label":"Galaxy Watch6","connection_enabled":true},
    "cw_node":{"node_id":"0b1d9e00"},"openbridge_seq":{"seq_id:0b1d9e00":"41","rpc_generation":"7"}}"#;

fn rig(legacy: &str) -> Rig {
    start(FakePhone::new(), legacy)
}

fn start(phone: Arc<FakePhone>, legacy: &str) -> Rig {
    let dir = tempfile::tempdir().unwrap();
    let mut rig = start_in(phone, dir.path(), legacy);
    rig._dir = Some(dir);
    rig
}

/// An engine on files that exist already: a restart keeps its settings.
fn start_in(phone: Arc<FakePhone>, files: &std::path::Path, legacy: &str) -> Rig {
    let info = serde_json::from_value(json!({"model": "Pixel", "ownPackage": "dev.appolon.openbridge", "version": "0.4.0"})).unwrap();
    // Held during the start: the engine may ask for the service at once, and the answer must find it.
    let mut known = phone.engine.lock().unwrap();
    let engine = Engine::start(phone.clone(), files, &files.join("databases"), legacy, info).unwrap();
    *known = Some(engine.clone());
    drop(known);
    engine.send(Event::Window(true));
    Rig { phone, engine, _dir: None }
}

impl Rig {
    fn see(&self, what: &str, wanted: impl Fn(&View) -> bool) -> Arc<View> {
        let end = Instant::now() + Duration::from_secs(5);
        loop {
            let view = self.engine.view();
            if wanted(&view) {
                return view;
            }
            assert!(Instant::now() < end, "waited for {what}; watch: {:?}", view.watch);
            std::thread::sleep(Duration::from_millis(2));
        }
    }
    fn see_link(&self, link: LinkView) -> Arc<View> {
        self.see(&format!("{link:?}"), |v| v.watch.link == link)
    }
    /// Reads what the watch gets until `done` holds of it.
    fn until(&self, watch: &FakeWatch, done: impl Fn(&Wire) -> bool) -> Wire {
        let mut wire = Wire::default();
        let end = Instant::now() + Duration::from_secs(5);
        while !done(&wire) {
            let left = end.saturating_duration_since(Instant::now());
            assert!(!left.is_zero(), "waited for the watch, which got {wire:?}");
            if let Some(message) = watch.try_read(left) {
                wire.take(&message);
            }
        }
        wire
    }
}

impl Drop for Rig {
    fn drop(&mut self) {
        self.engine.send(Event::Stop);
        *self.phone.engine.lock().unwrap() = None;
    }
}

#[test]
fn a_new_user_chooses_a_watch_and_connects() {
    let r = rig("{}");
    let view = r.see("the paired devices", |v| v.bonded.len() == 2);
    assert_eq!(
        (view.watch.chosen, view.bonded[0].name.as_str(), view.can_connect),
        (false, "Galaxy Watch6", false)
    );
    r.engine.send(Event::Connect);
    r.engine.send(Event::ChooseWatch(WATCH.into()));
    r.see("the choice", |v| v.watch.chosen && v.can_connect && v.bonded[0].selected);
    assert_eq!(r.phone.count("startService"), 0);
    r.engine.send(Event::Connect);
    let mut watch = r.phone.watch();
    watch.handshake();
    r.see_link(LinkView::Connected);
    r.phone.called("updateService [Text(\"Watch6\"), Text(\"Connected\")]");
    let battery = |level| json!({"msgId": "feature_exchange", "msgType": 4, "data": {"batteryLevel": level}}).to_string();
    let path = "/wcs_extension/internal/feature";
    watch.rpc(path, battery(78).as_bytes(), &apps::watch_extension());
    r.phone.called("updateService [Text(\"Watch6\"), Text(\"Battery 78%\")]");
    // The same level again changes nothing.
    watch.rpc(path, battery(78).as_bytes(), &apps::watch_extension());
    watch.rpc(path, battery(77).as_bytes(), &apps::watch_extension());
    r.phone.called("updateService [Text(\"Watch6\"), Text(\"Battery 77%\")]");
    assert_eq!(r.phone.count("updateService [Text(\"Watch6\"), Text(\"Battery"), 0);
}

#[test]
fn an_update_keeps_the_identity_of_the_old_app_and_connects_by_itself() {
    let r = rig(SAVED);
    r.engine.send(Event::Resume);
    let mut watch = r.phone.watch();
    let (connect, sync) = watch.handshake();
    assert_eq!(connect.id.as_deref(), Some("0b1d9e00"));
    let ours = sync.sync_table.iter().find(|e| e.key.as_deref() == Some("0b1d9e00")).unwrap();
    assert_eq!(ours.value, Some(41));
    // A new generation for this process, and the records go above the old sequence ids.
    let rpc = watch.read_rpc();
    assert_eq!((rpc.generation, rpc.request_id), (Some(8), Some(1)));
    let item = watch.read_until(|m| m.set_data_item.clone());
    assert_eq!(item.seq_id, Some(42));
}

#[test]
fn the_watch_hears_of_the_phone_its_features_and_its_notifications() {
    let r = rig(SAVED);
    let posted = json!({"package": "chat", "id": 7, "tag": null, "key": "0|chat|7", "postTime": 1000, "groupKey": "g", "when": 1000,
        "title": {"plain": "Ann"}, "text": {"plain": "Hello"}});
    r.engine.send(Event::ListenerConnected(json!([posted]).to_string(), vec![]));
    r.phone.called("forgetActions [Text(\"[\\\"0|chat|7\\\"]\")]");
    let mut watch = r.phone.watch();
    watch.handshake();
    // Six capabilities, the trusted packages, the two records of the alarms, then the notification.
    let items: Vec<SetDataItem> = (0..10).map(|_| watch.read_until(|m| m.set_data_item.clone())).collect();
    let uris: Vec<&str> = items.iter().map(SetDataItem::uri).collect();
    assert!(uris[0].contains("/capabilities/com.samsung.wearable.watch6plugin/"), "{uris:?}");
    assert!(uris.iter().any(|u| u.contains("com.sec.android.app.shealth")), "{uris:?}");
    assert!(uris[5].ends_with("%252Fc_alarm%252Fcapability"), "{uris:?}");
    assert!(uris[6].ends_with("/trusted_packages"), "{uris:?}");
    assert!(uris[7].ends_with("/c_alarm/clockpackage_info"), "{uris:?}");
    // Without a clock app the record says so; `noti_map` is the stock one for this watch.
    let info = DataBundle::decode(items[7].data()).unwrap();
    assert_eq!((info.boolean("install"), info.int("v")), (Some(false), Some(-1)));
    assert_eq!(items[8].data(), alarm::noti_map("73be8fe4", true));
    assert!(uris[9].contains("/bridger/stream_item:0b1d9e00:chat:7"), "{uris:?}");
    // Dismissed on the watch, it goes on the phone.
    let uri = uris[9].to_string();
    watch.data_item(openbridge_transport::proto::SetDataItem {
        uri: Some(uri),
        deleted: Some(true),
        ..Default::default()
    });
    r.phone.called("cancelNotification [Text(\"0|chat|7\")]");
}

#[test]
fn an_app_that_is_switched_off_sends_nothing() {
    let r = rig(SAVED);
    assert!(r.engine.wants_notification("chat", 0, None, None));
    r.engine.send(Event::Page(Page::Notifications));
    // The system app without an icon is not offered until it posts.
    let view = r.see("the apps", |v| v.apps.len() == 1);
    assert_eq!((view.apps[0].label.as_str(), view.apps[0].allowed), ("Chat", true));
    r.engine.send(Event::SetApp("chat".into(), false));
    r.see("the switch", |v| !v.apps[0].allowed);
    r.phone.called("refreshNotifications");
    assert!(!r.engine.wants_notification("chat", 0, None, None));
    r.engine.send(Event::Set(Switch::Notifications, false));
    r.see("the switch of all", |v| !v.notifications.enabled);
    assert!(!r.engine.wants_notification("other", 0, None, None));
}

#[test]
fn a_disconnect_stops_everything_and_a_connect_right_after_it_connects() {
    let r = rig(SAVED);
    // The watch must live as long as its link: dropping it closes the link.
    let mut first = r.phone.watch();
    first.handshake();
    r.see_link(LinkView::Connected);
    r.engine.send(Event::Disconnect);
    r.phone.called("stopService");
    r.see_link(LinkView::Off);
    r.engine.send(Event::Connect);
    let _second = {
        let mut w = r.phone.watch();
        w.handshake();
        w
    };
    r.see_link(LinkView::Connected);
    // Both in one breath. The engine either saw only the end of it, and the session stays, or it ended the
    // session and opens the next one.
    r.engine.send(Event::Disconnect);
    r.engine.send(Event::Connect);
    std::thread::sleep(Duration::from_millis(100));
    let _third = (r.engine.view().watch.link != LinkView::Connected).then(|| {
        let mut w = r.phone.watch();
        w.handshake();
        w
    });
    r.see_link(LinkView::Connected);
}

#[test]
fn a_lost_link_comes_back() {
    let r = rig(SAVED);
    let mut first = r.phone.watch();
    first.handshake();
    r.see_link(LinkView::Connected);
    drop(first);
    let mut second = r.phone.watch();
    second.handshake();
    r.see_link(LinkView::Connected);
    assert_eq!(r.phone.count("stopService"), 0);
}

#[test]
fn a_missing_permission_is_shown_and_the_link_goes_on_once_it_is_given() {
    let phone = FakePhone::new();
    phone.answer("permissions", json!({"nearby": false, "bluetoothOn": true}));
    let r = start(phone, SAVED);
    let view = r.see_link(LinkView::Failed);
    assert_eq!(view.watch.detail, "Allow Nearby devices");
    r.phone.answer("permissions", json!({"nearby": true, "bluetoothOn": true}));
    r.engine.send(Event::PermissionsChanged);
    r.phone.watch().handshake();
    r.see("the connection", |v| v.watch.link != LinkView::Failed);
}

#[test]
fn a_start_refused_in_the_background_waits_for_the_user() {
    let phone = FakePhone::new();
    phone.state.lock().unwrap().refuse_service = true;
    let r = start(phone, SAVED);
    let view = r.see_link(LinkView::Failed);
    assert!(view.watch.detail.contains("Open OpenBridge"), "{}", view.watch.detail);
    assert_eq!(r.phone.count("startService"), 1);
    r.phone.state.lock().unwrap().refuse_service = false;
    r.engine.send(Event::Resume);
    r.phone.watch().handshake();
}

#[test]
fn the_watch_gets_the_internet_through_its_own_socket() {
    use std::io::{Read, Write};
    let server = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let port = server.local_addr().unwrap().port();
    std::thread::spawn(move || {
        let (mut socket, _) = server.accept().unwrap();
        let mut ask = [0; 4];
        socket.read_exact(&mut ask).unwrap();
        socket.write_all(b"pong").unwrap();
    });
    let r = rig(SAVED);
    let mut watch = r.phone.watch();
    watch.handshake();
    r.see_link(LinkView::Connected);
    r.engine.send(Event::Network(1, false));

    let (ours, mut theirs) = link();
    let handle = r.phone.handle();
    r.phone
        .wait("the listener", |s| s.listening.values().any(|u| u == FLOW).then_some(()));
    {
        let mut state = r.phone.state.lock().unwrap();
        state.streams.insert(handle, ours);
        state.peers.push((FLOW.into(), handle));
    }
    r.phone.changed.notify_all();
    let mut read = |n: usize| {
        let mut bytes = vec![0; n];
        theirs.reader.read_exact(&mut bytes).unwrap();
        bytes
    };
    // The older Flow service starts with the phone's network.
    assert_eq!(read(6)[0], 0x0B);
    let mut open = vec![0x01, 0, 0, 0, 9, 127, 0, 0, 1];
    open.extend(port.to_be_bytes());
    open.extend([0, 0, 0x03, 0, 0, 0, 9, 0, 4]);
    open.extend(b"ping");
    theirs.writer.write_all(&open).unwrap();
    theirs.writer.flush().unwrap();
    let mut got = Vec::new();
    while !got.windows(4).any(|w| w == b"pong") {
        got.extend(read(1));
    }
    // The relay counts just after it hands the bytes on.
    let view = r.see("the amount", |v| v.internet.line == "In use, 8 B");
    assert_eq!(view.internet_rows[2].1, "Wi-Fi");
    r.engine.send(Event::Set(Switch::Internet, false));
    r.see("the switch", |v| v.internet.line == "Off" && v.internet_rows[0].1 == "8 B");
}

#[test]
fn a_bluetooth_restart_listens_again() {
    let r = rig(SAVED);
    r.phone.watch().handshake();
    r.phone.wait("both listeners", |s| (s.listening.len() == 2).then_some(()));
    r.engine.send(Event::Bluetooth(false));
    r.phone.wait("no listener", |s| s.listening.is_empty().then_some(()));
    r.see("the state", |v| v.watch.status == "Waiting for Bluetooth");
    r.engine.send(Event::Bluetooth(true));
    r.phone.wait("both listeners again", |s| (s.listening.len() == 2).then_some(()));
}

#[test]
fn the_watch_says_what_it_is_and_it_is_kept_for_later() {
    let r = rig(SAVED);
    let mut watch = r.phone.watch();
    watch.handshake();
    let feature = json!({"msgId": "feature_exchange", "msgType": 4, "data": {"modelNumber": "SM-R960", "battery": "81"}});
    watch.rpc(
        "/wcs_extension/internal/feature",
        feature.to_string().as_bytes(),
        &apps::watch_extension(),
    );
    r.see("the model", |v| {
        v.about
            .iter()
            .any(|(_, rows)| rows.iter().any(|(_, value)| value.contains("SM-R960")))
    });
    // Another watch does not inherit it.
    r.engine.send(Event::ChooseWatch("11:22:33:44:55:66".into()));
    r.see("the other watch", |v| {
        v.watch.name == "Buds" && v.about.iter().all(|(_, rows)| rows.iter().all(|(_, x)| !x.contains("SM-R960")))
    });
}

#[test]
fn seven_taps_open_the_developer_page_and_wrong_input_is_refused() {
    let r = rig(SAVED);
    for _ in 0..6 {
        r.engine.send(Event::TapVersion);
    }
    assert!(!r.see("a view", |v| v.watch.chosen).developer_unlocked);
    r.engine.send(Event::TapVersion);
    r.see("the page", |v| v.developer_unlocked);
    r.engine.send(Event::Page(Page::Developer));
    let mut identity = r
        .see("the fields", |v| !v.developer.identity.node_id.is_empty())
        .developer
        .identity
        .clone();
    identity.node_id = "not hex".into();
    r.engine.send(Event::SaveIdentity(identity.clone()));
    r.see("the refusal", |v| v.developer.error.contains("hexadecimal"));
    identity.node_id = "abcd".into();
    r.engine.send(Event::SaveIdentity(identity));
    r.see("the new id", |v| {
        v.developer.identity.node_id == "abcd" && v.developer.error.is_empty()
    });
}

// ---- alarms

const CLOCK: &str = "com.bnyro.clock";
/// Every alarm of Clock You posts with the id 5.
const ALARM_KEY: &str = "0|com.bnyro.clock|5|null";

/// A ringing alarm of Clock You, as the shell reports it: the notification of a foreground service,
/// with Snooze when the alarm has one, then Dismiss.
fn alarm(label: &str, time: u32, posted: i64, snooze: bool) -> Value {
    let mut actions = Vec::new();
    if snooze {
        actions.push(json!({"title": {"plain": "Snooze"}}));
    }
    actions.push(json!({"title": {"plain": "Dismiss"}}));
    json!({
        "package": CLOCK, "id": 5, "key": ALARM_KEY, "postTime": posted, "category": "alarm",
        "flags": 0x40, "priority": 2, "template": "android.app.Notification$BigTextStyle",
        "channel": {"id": "alarm_silent", "importance": 4, "vibrates": false, "sound": false},
        "title": {"plain": format!("{label} alarm at {}:{:02} is ringing", time / 100, time % 100)},
        "text": {"plain": "Tap to dismiss"}, "bigText": {"plain": "Tap to dismiss"},
        "actions": actions,
    })
}

fn removed() -> String {
    json!({"package": CLOCK, "id": 5, "key": ALARM_KEY}).to_string()
}

/// What the watch got about the alarms.
#[derive(Default, Debug)]
struct Wire {
    started: Vec<Value>,
    stopped: usize,
    /// The card of the alarm each time it went out (`true`) or went from the watch (`false`).
    cards: Vec<bool>,
    card_uri: Option<String>,
    /// The records under `/c_alarm/`, and what `noti_map` says.
    records: Vec<(&'static str, Option<bool>)>,
    /// `install` and `v` of `clockpackage_info`.
    clock: Option<(bool, i32)>,
    capabilities: usize,
}

impl Wire {
    fn take(&mut self, message: &RootMessage) {
        if let Some(rpc) = &message.rpc_request {
            match rpc.path() {
                alarm::STARTED => self.started.push(serde_json::from_slice(rpc.raw_data()).unwrap()),
                alarm::STOPPED => self.stopped += 1,
                _ => {}
            }
        }
        let Some(item) = &message.set_data_item else { return };
        let uri = item.uri();
        if uri.contains("/bridger/") {
            self.card_uri = Some(uri.to_string());
            self.cards.push(!item.deleted());
        } else if uri.ends_with("%252Fc_alarm%252Fcapability") {
            self.capabilities += 1;
        } else if let Some(name) = uri.strip_prefix("wear://0b1d9e00/c_alarm/") {
            let bundle = DataBundle::decode(item.data()).unwrap();
            if name == "noti_map" {
                let data: Value = serde_json::from_str(bundle.string("noti_data").unwrap()).unwrap();
                self.records.push(("noti_map", data["noti_map"]["73be8fe4"].as_bool()));
            } else {
                self.clock = Some((bundle.boolean("install") == Some(true), bundle.int("v").unwrap_or(-1)));
                self.records.push(("clockpackage_info", None));
            }
        }
    }

    fn count(&self) -> usize {
        self.started.len() + self.stopped + self.cards.len() + self.records.len() + self.capabilities
    }

    fn is_empty(&self) -> bool {
        self.count() == 0
    }
}

/// What the watch gets from now on, until 400 ms pass without a message.
fn quiet(watch: &FakeWatch) -> Wire {
    let mut wire = Wire::default();
    while let Some(message) = watch.try_read(Duration::from_millis(400)) {
        wire.take(&message);
    }
    wire
}

/// A rig with an alarm that rings and a watch that was told of it.
fn ringing(label: &str, time: u32, snooze: bool) -> (Rig, FakeWatch, Wire) {
    let r = rig(SAVED);
    r.phone
        .answer("appInfo", json!({"label": "Clock You", "version": "13.0", "versionCode": 26}));
    r.engine.send(Event::ListenerConnected(
        json!([alarm(label, time, 1_000, snooze)]).to_string(),
        vec![],
    ));
    let line = format!("Ringing: {label} at {}:{:02}", time / 100, time % 100);
    let view = r.see("the ring", |v| v.alarms.line == line);
    assert!(view.alarms.enabled && !view.alarms.attention);
    let mut watch = r.phone.watch();
    watch.handshake();
    let wire = r.until(&watch, |w| w.started.len() == 1 && w.cards == [true] && w.records.len() == 2);
    (r, watch, wire)
}

fn dismiss_call() -> String {
    format!("runAction [Text(\"{ALARM_KEY}\"), Int(1), Text(\"{{}}\")]")
}

#[test]
fn an_alarm_rings_on_the_watch_and_its_end_is_heard() {
    let (r, watch, wire) = ringing("Work", 705, true);
    let [started] = wire.started.as_slice() else {
        panic!("{:?}", wire.started)
    };
    let item = &started["alarmItem"];
    assert_eq!(
        (item["alarmName"].as_str(), item["alarmTime"].as_i64(), item["alertTime"].as_i64()),
        (Some("Work"), Some(705), Some(1_000))
    );
    assert_eq!((item["snz"].as_i64(), started["wearingState"].as_bool()), (Some(1), Some(true)));
    assert!(
        wire.card_uri
            .as_deref()
            .unwrap()
            .starts_with("wear://0b1d9e00/bridger/stream_item:0b1d9e00:com.bnyro.clock:5"),
        "{:?}",
        wire.card_uri
    );
    assert_eq!(wire.cards, [true]);
    assert_eq!(wire.capabilities, 1);
    // The records say that Clock You is installed, and that the alarms alert on this watch.
    assert_eq!(wire.clock, Some((true, 26)));
    assert_eq!(wire.records, [("clockpackage_info", None), ("noti_map", Some(true))]);

    // The alarm is dismissed on the phone.
    r.engine.send(Event::NotificationRemoved(removed()));
    let wire = r.until(&watch, |w| w.stopped == 1 && w.cards == [false]);
    assert!(wire.started.is_empty());
    assert!(r.see("the end", |v| v.alarms.line == "On").alarms.enabled);
    let cancels = (r.phone.count("runAction"), r.phone.count("cancelNotification ["));
    assert_eq!(cancels, (0, 0), "the phone ended it by itself");
}

#[test]
fn the_watch_ends_the_alarm_with_its_dismiss() {
    let (r, mut watch, _) = ringing("Work", 705, true);
    watch.rpc(DISMISS, b"", &apps::plugin());
    r.phone.called(&dismiss_call());
    // Nothing goes out before the phone says that the alarm ended.
    r.engine.send(Event::NotificationRemoved(removed()));
    let wire = r.until(&watch, |w| w.stopped == 1 && w.cards == [false]);
    assert!(wire.started.is_empty());
    // The look that comes later finds no alarm to cancel.
    std::thread::sleep(Duration::from_millis(300));
    assert_eq!(
        (r.phone.count("cancelNotification ["), r.phone.count("cancelNotificationNow [")),
        (0, 0)
    );
}

#[test]
fn a_dismiss_from_the_watch_that_changes_nothing_cancels_the_notification() {
    let (r, mut watch, _) = ringing("Work", 705, true);
    watch.rpc(DISMISS, b"", &apps::plugin());
    r.phone.called(&dismiss_call());
    r.phone.called(&format!("cancelNotificationNow [Text(\"{ALARM_KEY}\")]"));
    // The alert stays: the alarm may ring still.
    assert!(quiet(&watch).is_empty());
    assert_eq!(
        r.phone.count("cancelNotification [Text"),
        0,
        "a cancel could be kept for a listener that is not bound"
    );
}

#[test]
fn a_swipe_on_the_card_dismisses_the_alarm() {
    let (r, mut watch, wire) = ringing("Work", 705, true);
    watch.data_item(SetDataItem {
        uri: wire.card_uri,
        deleted: Some(true),
        ..Default::default()
    });
    r.phone.called(&dismiss_call());
    // The watch dropped the card itself: the phone sends no deletion.
    r.engine.send(Event::NotificationRemoved(removed()));
    r.until(&watch, |w| w.stopped == 1);
    std::thread::sleep(Duration::from_millis(300));
    // A cancel would only hide the notification.
    assert_eq!(r.phone.count("cancelNotification ["), 0);
}

#[test]
fn the_watch_snoozes_the_alarm_and_the_next_ring_is_a_new_alert() {
    let (r, mut watch, _) = ringing("Work", 705, true);
    watch.rpc(SNOOZE, b"", &apps::plugin());
    r.phone
        .called(&format!("runAction [Text(\"{ALARM_KEY}\"), Int(0), Text(\"{{}}\")]"));
    assert!(quiet(&watch).is_empty());
    // The app ends this ring, then rings again: the same key, another time.
    r.engine.send(Event::NotificationRemoved(removed()));
    r.until(&watch, |w| w.stopped == 1 && w.cards == [false]);
    r.engine
        .send(Event::NotificationPosted(alarm("Work", 755, 2_000, true).to_string(), vec![]));
    let wire = r.until(&watch, |w| w.started.len() == 1 && w.cards == [true]);
    assert_eq!(
        (
            wire.started[0]["alarmItem"]["alarmTime"].as_i64(),
            wire.started[0]["alarmItem"]["alertTime"].as_i64()
        ),
        (Some(755), Some(2_000))
    );
}

#[test]
fn an_alarm_without_snooze_is_dismissed_by_its_only_action() {
    let (r, mut watch, wire) = ringing("Gym", 630, false);
    assert_eq!(
        (
            wire.started[0]["alarmItem"]["alarmName"].as_str(),
            wire.started[0]["alarmItem"]["snz"].as_i64()
        ),
        (Some("Gym"), Some(0))
    );
    watch.rpc(DISMISS, b"", &apps::plugin());
    r.phone
        .called(&format!("runAction [Text(\"{ALARM_KEY}\"), Int(0), Text(\"{{}}\")]"));
    watch.rpc(SNOOZE, b"", &apps::plugin());
    assert!(quiet(&watch).is_empty());
    assert_eq!(r.phone.count("runAction"), 0, "the alarm has no snooze");
}

#[test]
fn a_repost_of_the_alarm_says_nothing_again() {
    let (r, watch, _) = ringing("Work", 705, true);
    // The alert screen of the app shows: the same alarm, posted again without sound.
    let mut again = alarm("Work", 705, 1_500, true);
    again["flags"] = json!(0x40 | 0x8);
    again["group"] = json!("silent");
    again["groupAlertBehavior"] = json!(1);
    r.engine.send(Event::NotificationPosted(again.to_string(), vec![]));
    assert!(quiet(&watch).is_empty());
    assert_eq!(r.engine.view().alarms.line, "Ringing: Work at 7:05");
    // Another alarm that reuses the notification is a new ring, and the watch hears of it.
    r.engine
        .send(Event::NotificationPosted(alarm("Gym", 630, 1_600, true).to_string(), vec![]));
    let wire = r.until(&watch, |w| w.started.len() == 1 && w.cards == [true]);
    assert_eq!(wire.started[0]["alarmItem"]["alarmName"], "Gym");
    assert_eq!(
        r.see("the other alarm", |v| v.alarms.line == "Ringing: Gym at 6:30").alarms.line,
        "Ringing: Gym at 6:30"
    );
}

#[test]
fn the_alarms_go_on_while_the_notifications_are_off() {
    let (r, watch, _) = ringing("Work", 705, true);
    r.engine.send(Event::Set(Switch::Notifications, false));
    let view = r.see("the bridge off", |v| !v.notifications.enabled);
    assert!(view.alarms.enabled);
    // The shell lists again: the card of the alarm stays, and nothing else moves.
    r.engine.send(Event::ListenerConnected(
        json!([alarm("Work", 705, 1_000, true)]).to_string(),
        vec![],
    ));
    let wire = quiet(&watch);
    assert!(wire.is_empty(), "the card stays: {wire:?}");
    assert!(r.engine.wants_notification(CLOCK, 0x40, None, Some("alarm")));
    assert!(!r.engine.wants_notification("chat", 0, None, None));
    // The end still reaches the watch, and so does a ring that starts now.
    r.engine.send(Event::NotificationRemoved(removed()));
    r.until(&watch, |w| w.stopped == 1 && w.cards == [false]);
    r.engine
        .send(Event::NotificationPosted(alarm("Gym", 630, 2_000, true).to_string(), vec![]));
    r.until(&watch, |w| w.started.len() == 1 && w.cards == [true]);
}

#[test]
fn the_switches_change_what_the_watch_gets_while_an_alarm_rings() {
    let (r, watch, _) = ringing("Work", 705, true);
    // The stock alert off: the alert ends, the card stays.
    r.engine.send(Event::Set(Switch::AlarmAlert, false));
    let wire = r.until(&watch, |w| w.stopped == 1);
    assert!(wire.cards.is_empty() && wire.started.is_empty());
    // On again: the watch hears of the ring again.
    r.engine.send(Event::Set(Switch::AlarmAlert, true));
    r.until(&watch, |w| w.started.len() == 1);
    // The card off: it goes from the watch, the alert stays.
    r.engine.send(Event::Set(Switch::AlarmCard, false));
    let wire = r.until(&watch, |w| w.cards == [false]);
    assert_eq!(wire.stopped, 0);
    r.engine.send(Event::Set(Switch::AlarmCard, true));
    r.until(&watch, |w| w.cards == [true]);

    // Alarms off: the alert ends, the card goes, and the watch hears that nothing alerts on it.
    let listings = r.phone.count("refreshNotifications");
    r.engine.send(Event::Set(Switch::Alarms, false));
    let wire = r.until(&watch, |w| {
        w.stopped == 1 && w.cards == [false] && w.records == [("noti_map", Some(false))]
    });
    assert!(wire.capabilities == 0 && wire.started.is_empty());
    assert_eq!(
        r.phone.count("refreshNotifications"),
        listings,
        "the shell has nothing to list again"
    );
    assert!(!r.see("the alarms off", |v| v.alarms.line == "Off").alarms.enabled);

    // Alarms on: the capability and the two records, then the shell lists, which brings the alarm.
    r.engine.send(Event::Set(Switch::Alarms, true));
    let wire = r.until(&watch, |w| w.capabilities == 1 && w.records.len() == 2);
    assert_eq!(wire.records, [("clockpackage_info", None), ("noti_map", Some(true))]);
    assert_eq!(wire.clock, Some((true, 26)));
    r.phone.called("refreshNotifications");
    r.engine.send(Event::ListenerConnected(
        json!([alarm("Work", 705, 1_000, true)]).to_string(),
        vec![],
    ));
    r.until(&watch, |w| w.started.len() == 1 && w.cards == [true]);
    assert_eq!(
        r.see("the alarm again", |v| v.alarms.line == "Ringing: Work at 7:05").alarms.line,
        "Ringing: Work at 7:05"
    );
    assert!(quiet(&watch).is_empty());
}

#[test]
fn an_alert_that_waits_for_a_link_goes_out_on_the_next_one() {
    let r = rig(SAVED);
    // The alarm rings before the watch is connected.
    r.engine.send(Event::ListenerConnected(
        json!([alarm("Work", 705, 1_000, true)]).to_string(),
        vec![],
    ));
    r.see("the ring", |v| v.alarms.line == "Ringing: Work at 7:05");
    let mut watch = r.phone.watch();
    watch.handshake();
    let wire = r.until(&watch, |w| w.started.len() == 1 && w.cards == [true] && w.records.len() == 2);
    assert_eq!(wire.records, [("clockpackage_info", None), ("noti_map", Some(true))]);

    // The link drops, and the alarm ends before the watch is back.
    watch.close();
    r.see("the lost link", |v| v.watch.link != LinkView::Connected);
    r.engine.send(Event::NotificationRemoved(removed()));
    r.see("the end", |v| v.alarms.line == "On");
    let mut next = r.phone.watch();
    next.handshake();
    let wire = r.until(&next, |w| w.stopped == 1 && w.cards == [false] && w.records.len() == 2);
    assert!(wire.started.is_empty(), "{wire:?}");
}

#[test]
fn a_ring_that_goes_on_through_a_dropped_link_is_told_again_on_the_next_one() {
    let (r, watch, _) = ringing("Work", 705, true);
    watch.close();
    r.see("the lost link", |v| v.watch.link != LinkView::Connected);
    let mut next = r.phone.watch();
    next.handshake();
    // The records again, and the alert of the ring that goes on. The card comes again like any
    // notification: the watch said it has nothing of this phone.
    let wire = r.until(&next, |w| w.started.len() == 1 && w.records.len() == 2);
    assert_eq!(wire.stopped, 0);
    assert_eq!(wire.started[0]["alarmItem"]["alarmName"], "Work");
}

#[test]
fn a_restart_after_the_alert_sends_stopped_once_the_listener_lists() {
    let dir = tempfile::tempdir().unwrap();
    let phone = FakePhone::new();
    // OpenBridge was killed after `started` went out.
    {
        let r = start_in(phone.clone(), dir.path(), SAVED);
        let mut watch = r.phone.watch();
        watch.handshake();
        r.engine.send(Event::ListenerConnected(
            json!([alarm("Work", 705, 1_000, true)]).to_string(),
            vec![],
        ));
        r.until(&watch, |w| w.started.len() == 1);
    }
    let r = start_in(phone, dir.path(), SAVED);
    let mut watch = r.phone.watch();
    watch.handshake();
    let wire = quiet(&watch);
    assert_eq!((wire.started.len(), wire.stopped), (0, 0), "nobody knows what rings: {wire:?}");
    assert_eq!(wire.records.len(), 2);
    // The alarm ended while OpenBridge was away.
    r.engine.send(Event::ListenerConnected("[]".into(), vec![]));
    let wire = r.until(&watch, |w| w.stopped == 1);
    assert!(wire.started.is_empty());
    assert_eq!(r.engine.view().alarms.line, "On");
}

#[test]
fn the_alarms_need_notification_access() {
    let phone = FakePhone::new();
    phone.answer(
        "permissions",
        json!({"nearby": true, "scan": true, "postNotifications": true, "notificationAccess": false, "bluetoothOn": true}),
    );
    let r = start(phone, SAVED);
    let view = r.see("the access", |v| v.alarms.attention);
    assert_eq!(
        (view.alarms.enabled, view.alarms.line.as_str()),
        (true, "Needs notification access")
    );
    r.engine.send(Event::ListenerConnected("[]".into(), vec![]));
    assert_eq!(r.see("the access given", |v| !v.alarms.attention).alarms.line, "On");
}

/// The watch's side of a whole phone transfer.
fn transfer(watch: &mut FakeWatch) {
    use openbridge_transport::proto::{AccountMatch, Connect, ControlMessage, Operation, RootMessage, SyncStart, WatchAccount};
    watch.send(RootMessage {
        connect: Some(Connect {
            is_migrating: Some(true),
            ..FakeWatch::hello()
        }),
        ..Default::default()
    });
    assert_eq!(watch.read().connect.unwrap().is_migrating, Some(true));
    let answer = |operation: Operation, accounts| RootMessage {
        control_message: Some(ControlMessage {
            r#type: Some(5),
            account_match: Some(AccountMatch {
                operation: Some(operation as i32),
                accounts,
            }),
        }),
        ..Default::default()
    };
    watch.read_until(|m| m.control_message.clone());
    let account = WatchAccount {
        name: Some("ann@example.com".into()),
    };
    watch.send(answer(Operation::AccountsResponse, vec![account]));
    watch.read_until(|m| m.control_message.clone());
    watch.send(answer(Operation::RemoveAccountsConfirm, vec![]));
    watch.send(RootMessage {
        sync_start: Some(SyncStart::default()),
        ..Default::default()
    });
}

#[test]
fn a_watch_that_waits_for_a_transfer_is_taken_over_without_the_user() {
    let r = rig(SAVED);
    let mut watch = r.phone.watch();
    transfer(&mut watch);
    r.see_link(LinkView::Connected);
    setup_complete(&mut watch);
    // The watch drops the link after a transfer. It may have missed the first message, so the next link has it too.
    watch.close();
    let mut next = r.phone.watch();
    next.handshake();
    setup_complete(&mut next);
}

#[test]
fn a_watch_that_is_paired_again_is_connected_also_after_the_app_gave_up() {
    let r = rig(r#"{"openbridge":{"target_address":"AA:BB:CC:DD:EE:FF","target_label":"Galaxy Watch6"}}"#);
    r.phone.answer("bonded", json!([]));
    r.engine.send(Event::BondedChanged);
    r.engine.send(Event::Connect);
    let view = r.see("the lost pairing", |v| !v.watch.fix.is_empty());
    assert_eq!((view.watch.status.as_str(), view.watch.fix), ("Not paired", "Pair the watch"));
    r.phone.called("createBond [Text(\"AA:BB:CC:DD:EE:FF\")]");
    // The watch deletes its half of the old pairing after the first request.
    r.phone.called("createBond");
    r.engine.send(Event::PairWatch);
    r.phone.called("createBond");
    std::thread::sleep(Duration::from_millis(100));
    assert_eq!(r.phone.count("openRfcomm"), 0);
    assert!(
        r.phone.state.lock().unwrap().watches.is_empty(),
        "no attempt opens a pairing dialog"
    );
    r.engine.send(Event::Disconnect);
    r.see_link(LinkView::Off);
    // The new pairing has another address than before.
    r.phone.answer(
        "bonded",
        json!([{"address": "10:20:30:40:50:60", "name": "Galaxy Watch6", "fixed": true}]),
    );
    r.engine.send(Event::BondedChanged);
    let mut watch = r.phone.watch();
    watch.handshake();
    let view = r.see_link(LinkView::Connected);
    assert!(view.watch.fix.is_empty() && view.bonded.iter().any(|d| d.selected && d.address == "10:20:30:40:50:60"));
}

#[test]
fn a_returning_watch_ends_the_wait_and_a_lost_key_is_said() {
    let r = rig(SAVED);
    // Two failures make the pause two seconds long.
    for _ in 0..2 {
        r.phone.watch().close();
    }
    r.engine.send(Event::Page(Page::Developer));
    r.see("the second pause", |v| v.developer.session.starts_with("Attempt 3 after 2 s"));
    r.engine.send(Event::KeyMissing("11:22:33:44:55:66".into()));
    r.engine.send(Event::KeyMissing(WATCH.into()));
    let view = r.see("the lost key", |v| !v.watch.fix.is_empty());
    assert!(view.watch.detail.contains("lost its pairing"));
    r.engine.send(Event::PairWatch);
    r.phone.called("openBluetoothSettings");
    let start = Instant::now();
    r.engine.send(Event::Near(WATCH.into()));
    let mut watch = r.phone.watch();
    watch.handshake();
    assert!(start.elapsed() < Duration::from_millis(1500), "{:?}", start.elapsed());
    r.see("the connection", |v| v.watch.link == LinkView::Connected && v.watch.fix.is_empty());
}

#[test]
fn the_links_of_failed_attempts_do_not_keep_the_attempts_going() {
    let r = rig(SAVED);
    for _ in 0..2 {
        r.phone.watch().close();
    }
    r.engine.send(Event::Page(Page::Developer));
    r.see("the second pause", |v| v.developer.session.starts_with("Attempt 3 after 2 s"));
    // Android reports the link that the attempt itself opened. The first one may be the watch, so it counts.
    r.engine.send(Event::Near(WATCH.into()));
    r.phone.watch().close();
    r.see("the pause after it", |v| v.developer.session.starts_with("Attempt 4 after 1 s"));
    r.engine.send(Event::Near(WATCH.into()));
    std::thread::sleep(Duration::from_millis(400));
    assert!(r.phone.state.lock().unwrap().watches.is_empty(), "the pause was cut short");
}

/// The advert of the watch while it is away, as in the capture of 2026-11-27.
fn advert(name: Option<&str>) -> Event {
    Event::WatchHeard {
        address: "5A:00:00:00:00:01".into(),
        name: name.map(Into::into),
        rssi: -70,
        record: vec![
            2, 1, 2, 0x14, 0xFF, 0x75, 0, 1, 0, 2, 0, 1, 3, 0xFF, 0, 0, 0x43, 0x1E, 0, 0x24, 3, 0x19, 0xC0, 0,
        ],
    }
}

fn no_attempt(r: &Rig, wait: u64) {
    std::thread::sleep(Duration::from_millis(wait));
    assert!(r.phone.state.lock().unwrap().watches.is_empty(), "an attempt for nothing");
}

#[test]
fn an_advert_of_the_watch_connects_it_and_then_the_attempts_rest() {
    let r = rig(SAVED);
    r.engine.send(Event::Page(Page::Developer));
    let lose = |times: usize| (0..times).for_each(|_| r.phone.watch().close());
    lose(2);
    r.phone.called("listenForWatch [Bool(true)]");
    // Not ours, and one that does not say. The second gets one attempt.
    r.engine.send(advert(Some("Galaxy Watch7 (ABCD)")));
    no_attempt(&r, 200);
    let start = Instant::now();
    r.engine.send(advert(Some("Galaxy Watch6")));
    let mut watch = r.phone.watch();
    assert!(start.elapsed() < Duration::from_millis(500), "{:?}", start.elapsed());
    r.phone.called("listenForWatch [Bool(false)]");
    r.phone.called("stayAwake [Long(15000)]");
    watch.handshake();
    r.see_link(LinkView::Connected);
    r.phone.called("stayAwake [Long(0)]");

    // The advert of this watch is known now, so nothing pages it while the phone listens.
    // The end of the link is the first failure.
    drop(watch);
    lose(1);
    r.phone.called("listenForWatch [Bool(true)]");
    no_attempt(&r, 2_500);
    r.engine.send(advert(None));
    no_attempt(&r, 300);
    r.engine.send(advert(Some("Galaxy Watch6")));
    // It is there and refuses: the phone does not listen again at once.
    lose(2);
    r.phone.called("wakeIn");
    assert_eq!(r.phone.count("listenForWatch [Bool(true)]"), 0);
}

#[test]
fn without_the_scan_the_attempts_go_on() {
    let mut legacy: Value = serde_json::from_str(SAVED).unwrap();
    legacy["openbridge"]["watch_advertises"] = json!(true);
    let r = rig(&legacy.to_string());
    (0..2).for_each(|_| r.phone.watch().close());
    r.phone.called("listenForWatch [Bool(true)]");
    r.engine.send(Event::ListenFailed("Error 2".into()));
    // One at once, then after 4 seconds, and none waits for an hour.
    r.phone.watch().close();
    r.engine.send(Event::Page(Page::Developer));
    r.see("the usual pause", |v| v.developer.session.starts_with("Attempt 4 after 4 s"));
}

#[test]
fn an_empty_battery_is_named_and_ends_with_the_next_advert() {
    let r = rig(SAVED);
    let mut watch = r.phone.watch();
    watch.handshake();
    watch.data_item(SetDataItem {
        uri: Some(format!(
            "wear://{}/batterystate/data/batterystate",
            openbridge_transport::testkit::WATCH
        )),
        data: Some(vec![8, 2, 0x10, 2]),
        last_modified: Some(crate::applog::now_ms()),
        ..Default::default()
    });
    r.see("the level", |v| v.watch.battery == Some(2));
    drop(watch);
    r.phone.watch().close();
    let view = r.see("the state", |v| v.watch.status == "Battery probably empty");
    assert_eq!(view.watch.detail, "It was at 2%, just now.");
    r.phone.called("updateService [Text(\"Watch6\"), Text(\"Battery probably empty\")]");
    r.engine.send(advert(Some("Galaxy Watch6")));
    let mut watch = r.phone.watch();
    watch.handshake();
    r.see_link(LinkView::Connected);
}

#[test]
fn an_unlock_makes_one_attempt_and_the_pauses_go_on() {
    let r = rig(SAVED);
    r.engine.send(Event::Page(Page::Developer));
    for _ in 0..3 {
        r.phone.watch().close();
    }
    r.see("the third pause", |v| v.developer.session.starts_with("Attempt 4 after 4 s"));
    r.engine.send(Event::Unlocked);
    std::thread::sleep(Duration::from_millis(120));
    assert!(r.phone.state.lock().unwrap().watches.is_empty(), "an attempt has just failed");
    r.engine.send(Event::Unlocked);
    r.phone.watch().close();
    r.see("a longer pause", |v| v.developer.session.starts_with("Attempt 5 after 8 s"));
}

/// What the watch's setup wizard waits for after a transfer.
fn setup_complete(watch: &mut FakeWatch) {
    let request = watch.read_until(|m| {
        m.rpc_request
            .clone()
            .filter(|r| r.path() == "/end_of_setup/rpc/companion_setup_complete")
    });
    assert_eq!(request.package_name(), "com.samsung.wearable.watch6plugin");
    assert!(request.raw_data().is_empty());
}

#[test]
fn a_watch_that_belongs_to_another_phone_is_named_as_such() {
    let r = rig(SAVED);
    for _ in 0..3 {
        // It reads the greeting, finds another node id than its phone's, and closes the link.
        r.phone.watch().handshake();
    }
    let view = r.see("the refusal", |v| v.watch.status == "The watch refuses the connection");
    assert_eq!(view.watch.fix, "Open Bluetooth settings");
    // Forgotten in the settings, and paired again in the transfer mode.
    r.phone.answer("bonded", json!([]));
    r.engine.send(Event::BondedChanged);
    r.see("the missing pairing", |v| v.watch.fix == "Pair the watch");
    r.phone.answer("bonded", json!([{"address": WATCH, "name": "Galaxy Watch6"}]));
    r.engine.send(Event::BondedChanged);
    let mut watch = r.phone.watch();
    transfer(&mut watch);
    r.see_link(LinkView::Connected);
}

#[test]
fn a_silent_watch_is_named_as_such_and_the_log_tells_the_story() {
    let mut legacy: Value = serde_json::from_str(SAVED).unwrap();
    legacy["openbridge"]["hs_handshake_timeout_ms"] = json!("40");
    let r = rig(&legacy.to_string());
    r.phone.answer("snapshot", json!("the state of the phone"));
    let links: Vec<FakeWatch> = (0..2).map(|_| r.phone.watch()).collect();
    let view = r.see("the silence", |v| v.watch.status == "The watch does not answer");
    assert!(view.watch.detail.contains("Restart the watch"));
    r.phone.called("fetchServices [Text(\"AA:BB:CC:DD:EE:FF\")]");
    drop(links);

    let mut watch = r.phone.watch();
    watch.handshake();
    // The log has a message before it is sent.
    watch.read_rpc();
    r.engine.send(Event::Diagnostic("Bluetooth ACL_DISCONNECTED reason=19".into()));
    r.engine.send(Event::SendLog);
    r.see("the end", |v| v.toast == "The log is in Downloads");
    let path = r.phone.wait("shareLog", |s| {
        s.calls
            .iter()
            .find_map(|c| Some(c.strip_prefix("shareLog [Text(\"")?.strip_suffix("\")]")?.to_string()))
    });
    let log = std::fs::read_to_string(path).unwrap();
    for part in [
        "OpenBridge 0.4.0 log",
        "identity: NodeIdentity",
        "the state of the phone",
        "Android openRfcomm",
        "session Connecting",
        "did not answer the greeting",
        "0 received",
        "RX connect Connect",
        "TX sync_start v2",
        "rpc #",
        "Bluetooth ACL_DISCONNECTED reason=19",
        "XX:XX:XX:XX:EE:FF",
    ] {
        assert!(log.contains(part), "no {part:?} in\n{log}");
    }
    assert!(!log.contains("AA:BB:CC"), "{log}");
}

fn watch_item(watch: &mut FakeWatch, path: &str, data: Vec<u8>) {
    watch.data_item(SetDataItem {
        uri: Some(format!("wear://{}{path}", openbridge_transport::testkit::WATCH)),
        data: Some(data),
        deleted: Some(false),
        last_modified: Some(1),
        ..Default::default()
    });
}

#[test]
fn the_user_sees_the_state_of_the_watch_and_changes_it() {
    let r = rig(SAVED);
    r.engine.send(Event::Resume);
    let mut watch = r.phone.watch();
    watch.handshake();
    r.see_link(LinkView::Connected);
    let rpc = |watch: &FakeWatch, path: &str| {
        watch
            .read_until(|m| m.rpc_request.clone().filter(|q| q.path() == path))
            .raw_data()
            .to_vec()
    };
    rpc(&watch, control::BATTERY_REQUEST);
    // 60 %, charging, 40 minutes to go.
    let mut battery = vec![8, 60, 0x10, 1, 0x40];
    prost::encoding::encode_varint(40 * 60_000, &mut battery);
    watch_item(&mut watch, "/batterystate/data/batterystate", battery);
    let view = r.see("the charger", |v| v.watch.charging);
    assert_eq!(
        (view.watch.battery, view.watch.power.as_str()),
        (Some(60), "Charging, full in 40 min")
    );
    r.phone.called("updateService [Text(\"Watch6\"), Text(\"Battery 60%, charging\")]");

    let mode = Writer::new()
        .string("from", "watch")
        .string("key", "stringMode")
        .string("stringMode", "sound");
    let path = "/w_module_sec_watch_setting/sound_settings/sound_mode";
    watch_item(&mut watch, path, mode.int("type", 0).encode());
    r.see("the sound mode", |v| !v.watch_settings.is_empty());
    r.engine.send(Event::ChangeSetting("sound_settings/sound_mode".into(), 2));
    let item = watch.read_until(|m| m.set_data_item.clone().filter(|i| i.uri().ends_with(path)));
    let written = DataBundle::decode(item.data()).unwrap();
    assert_eq!(
        (written.string("stringMode"), written.string("from")),
        (Some("mute"), Some("phone"))
    );
    r.see("the new mode", |v| v.watch.states == "Muted");

    r.engine.send(Event::Page(Page::Faces));
    for id in [2u8, 3] {
        watch_item(
            &mut watch,
            &format!("/favorites/data/favorite/{id}/"),
            vec![0x0a, 2, 8, id, 0x12, 5, 0x0a, 3, b'a', b'/', b'b'],
        );
    }
    watch_item(&mut watch, "/active/data/active_watch_face", vec![0x12, 2, 8, 2]);
    r.see("the faces", |v| v.faces.len() == 2 && v.faces[0].active);
    r.engine.send(Event::Face(FaceChange::Show(3)));
    let request = rpc(&watch, control::CHANGE_FACE);
    assert_eq!(request[4..], [0x12, 2, 8, 3]);
    watch.rpc(control::FACE_ANSWER, &request[..4], &apps::watch_extension());
    r.see("the new face", |v| v.faces[1].active && !v.faces[1].busy);
    // The next one stays without an answer.
    r.engine.send(Event::Face(FaceChange::Show(2)));
    r.see("the silence", |v| {
        v.toast == "The watch did not answer" && v.faces[1].active && !v.faces[0].busy
    });

    r.engine.send(Event::Ring(true));
    rpc(&watch, control::FIND_WATCH);
    watch.rpc(
        control::FIND_WATCH,
        br#"{"msg_id":"fmw-startalert-rsp","result":true}"#,
        &apps::watch_extension(),
    );
    r.see("the ring", |v| v.ring == "Ringing");
    watch.rpc(
        control::FIND_WATCH,
        br#"{"msg_id":"fmw-finishalert-req","type":"found_device"}"#,
        &apps::watch_extension(),
    );
    r.see("the end of the ring", |v| v.ring.is_empty());
}
