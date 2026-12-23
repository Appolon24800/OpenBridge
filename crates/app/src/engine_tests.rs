//! The whole engine with a fake phone and a fake watch: what the user does and what the watch gets.

use std::collections::HashMap;
use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use openbridge_transport::api::apps;
use openbridge_transport::fakewatch::{link, FakeWatch};
use openbridge_transport::Stream;
use serde_json::{json, Value};

use crate::engine::{Engine, Event, Page, Switch};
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
    _dir: tempfile::TempDir,
}

const SAVED: &str = r#"{"openbridge":{"target_address":"AA:BB:CC:DD:EE:FF","target_label":"Galaxy Watch6","connection_enabled":true},
    "cw_node":{"node_id":"0b1d9e00"},"openbridge_seq":{"seq_id:0b1d9e00":"41","rpc_generation":"7"}}"#;

fn rig(legacy: &str) -> Rig {
    start(FakePhone::new(), legacy)
}

fn start(phone: Arc<FakePhone>, legacy: &str) -> Rig {
    let dir = tempfile::tempdir().unwrap();
    let info = serde_json::from_value(json!({"model": "Pixel", "ownPackage": "dev.appolon.openbridge", "version": "0.4.0"})).unwrap();
    // Held during the start: the engine may ask for the service at once, and the answer must find it.
    let mut known = phone.engine.lock().unwrap();
    let engine = Engine::start(phone.clone(), dir.path(), &dir.path().join("databases"), legacy, info).unwrap();
    *known = Some(engine.clone());
    drop(known);
    engine.send(Event::Window(true));
    Rig { phone, engine, _dir: dir }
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
    let uris: Vec<String> = (0..6).map(|_| watch.read_until(|m| m.set_data_item.clone()).uri.unwrap()).collect();
    assert!(uris[0].contains("/capabilities/com.samsung.wearable.watch6plugin/"), "{uris:?}");
    assert!(uris.iter().any(|u| u.contains("com.sec.android.app.shealth")), "{uris:?}");
    assert!(uris[4].ends_with("/trusted_packages"), "{uris:?}");
    assert!(uris[5].contains("/bridger/stream_item:0b1d9e00:chat:7"), "{uris:?}");
    // Dismissed on the watch, it goes on the phone.
    let uri = uris[5].clone();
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
    assert!(r.engine.wants_notification("chat", 0, None));
    r.engine.send(Event::Page(Page::Notifications));
    // The system app without an icon is not offered until it posts.
    let view = r.see("the apps", |v| v.apps.len() == 1);
    assert_eq!((view.apps[0].label.as_str(), view.apps[0].allowed), ("Chat", true));
    r.engine.send(Event::SetApp("chat".into(), false));
    r.see("the switch", |v| !v.apps[0].allowed);
    r.phone.called("refreshNotifications");
    assert!(!r.engine.wants_notification("chat", 0, None));
    r.engine.send(Event::Set(Switch::Notifications, false));
    r.see("the switch of all", |v| !v.notifications.enabled);
    assert!(!r.engine.wants_notification("other", 0, None));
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
