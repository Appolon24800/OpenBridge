//! The values here are made up, in the form of the captures. The last test reads a capture when there is
//! one on this machine.

use std::sync::atomic::{AtomicUsize, Ordering};

use openbridge_transport::testkit::{rpc, FakeConnection, WATCH};

use super::*;
use crate::bundle::Writer;

const NOW: i64 = 1_800_000_000_000;

fn observer(saved: WatchInfo) -> (Arc<WatchObserver>, Arc<AtomicUsize>) {
    let changes = Arc::new(AtomicUsize::new(0));
    let counter = changes.clone();
    let count = move || {
        counter.fetch_add(1, Ordering::Relaxed);
    };
    (WatchObserver::new(saved, Arc::new(|| NOW), count), changes)
}

fn connect(observer: &WatchObserver, node: &str) {
    let remote = Connect {
        id: Some(node.into()),
        name: Some("My watch".into()),
        ..Default::default()
    };
    observer.on_handshake(&FakeConnection::new().conn(), &remote);
}

fn put(observer: &WatchObserver, path: &str, data: Vec<u8>, time: i64) {
    let item = SetDataItem {
        uri: Some(format!("wear://{WATCH}{path}")),
        data: Some(data),
        deleted: Some(false),
        last_modified: Some(time),
        ..Default::default()
    };
    observer.on_data_item(&FakeConnection::new().conn(), &item);
}

fn delete(observer: &WatchObserver, path: &str) {
    let item = SetDataItem {
        uri: Some(format!("wear://{WATCH}{path}")),
        deleted: Some(true),
        ..Default::default()
    };
    observer.on_data_item(&FakeConnection::new().conn(), &item);
}

/// A Samsung setting: the value under the member that `key` names.
fn setting(observer: &WatchObserver, path: &str, value: impl Fn(Writer, &str) -> Writer) {
    let w = Writer::new()
        .string("from", "watch")
        .string("key", "theValue")
        .long("time", 1)
        .int("type", 1);
    put(
        observer,
        &format!("/w_module_sec_watch_setting{path}"),
        value(w, "theValue").encode(),
        1,
    );
}

fn strings(list: &[&str]) -> Vec<String> {
    list.iter().map(|s| s.to_string()).collect()
}

fn receive(observer: &WatchObserver, path: &str, body: &str) {
    assert!(
        !observer.on_rpc(&FakeConnection::new().conn(), &rpc(path, body.as_bytes())),
        "left to the others"
    );
}

fn app(label: &str, launcher: bool) -> Vec<u8> {
    InstalledApp {
        label: Some(label.into()),
        launcher: Some(launcher),
    }
    .encode_to_vec()
}

fn rows(groups: &[Group], title: &str) -> Vec<(&'static str, String)> {
    groups.iter().find(|g| g.title == title).map(|g| g.rows.clone()).unwrap_or_default()
}

#[test]
fn the_messages_of_the_extension_tell_the_model_the_software_and_the_battery() {
    let (observer, changes) = observer(WatchInfo::default());
    connect(&observer, WATCH);
    receive(
        &observer,
        FEATURE,
        r#"{"msgId":"feature_exchange","msgType":4,"deviceId":"00:00:00:00:00:00","result":0,"reason":0,"data":{"batteryLevel":23,"modelName":"Galaxy Watch6 Classic","modelNumber":"SM-R000","serial":"SECRET","softwareVersion":"R000XXU1AAA1","wearos":"6.0"}}"#,
    );
    receive(
        &observer,
        STATUS,
        r#"{"msgId":"status_exchange","msgType":4,"result":0,"data":{"googlePlayServices":"26.45.31 (240300-100)","wearos":"6.0","iccid":""}}"#,
    );
    let info = observer.snapshot();
    assert_eq!((info.play_services.as_str(), info.battery), ("26.45.31", Some(23)));
    assert!(!serde_json::to_string(&info).unwrap().contains("SECRET"));
    assert_eq!(
        observer.about_groups(),
        [
            Group {
                title: "Watch",
                rows: vec![
                    ("Name", "My watch".into()),
                    ("Model", "Galaxy Watch6 Classic (SM-R000)".into()),
                    ("Battery", "23%".into())
                ]
            },
            Group {
                title: "Software",
                rows: vec![("Software", "R000XXU1AAA1".into()), ("Wear OS", "6.0".into())]
            },
        ]
    );
    assert_eq!(changes.load(Ordering::Relaxed), 3);

    receive(
        &observer,
        BATTERY_STF,
        r#"{"msg_id":"stf_battery_rsp","result":true,"data":"{\"batteryLevel\":22}"}"#,
    );
    assert_eq!(observer.battery(), Some(22));
    // Other messages on the paths, and broken ones, change nothing.
    let before = changes.load(Ordering::Relaxed);
    receive(&observer, STATUS, r#"{"msgId":"active_info","data":{"wearos":"9"}}"#);
    receive(&observer, FEATURE, r#"{"msgId":"feature_exchange","data":""}"#);
    receive(&observer, FEATURE, "junk");
    receive(&observer, "/other", "junk");
    assert_eq!(changes.load(Ordering::Relaxed), before);
}

#[test]
fn the_newest_battery_level_counts() {
    let (observer, _) = observer(WatchInfo::default());
    connect(&observer, WATCH);
    let change = |level| {
        Writer::new()
            .bundle("data", Writer::new().int("battery_level", level).build())
            .encode()
    };
    let level = Writer::new().int("battery_level", 63).build();
    let base = Writer::new()
        .bundle("data", Writer::new().bundle("battery_info", level).build())
        .encode();
    put(&observer, "/c_devicecare/battery/change", change(70), 300);
    put(&observer, "/c_devicecare/battery/base_info", base, 100);
    put(
        &observer,
        "/batterystate/data/batterystate",
        BatteryState { level: Some(73) }.encode_to_vec(),
        200,
    );
    assert_eq!(observer.battery(), Some(70));
    put(
        &observer,
        "/batterystate/data/batterystate",
        BatteryState { level: Some(68) }.encode_to_vec(),
        400,
    );
    assert_eq!(observer.battery(), Some(68));
    put(&observer, "/c_devicecare/battery/change", change(-1), 500);
    put(&observer, "/c_devicecare/battery/change", vec![0xff], 500);
    assert_eq!(observer.battery(), Some(68));

    // The time orders one connection only: a clock that was ahead does not freeze the level.
    connect(&observer, WATCH);
    assert_eq!(observer.battery(), Some(68), "still the last known one");
    put(&observer, "/c_devicecare/battery/change", change(50), 10);
    assert_eq!(observer.battery(), Some(50));
}

#[test]
fn the_settings_are_shown_in_words() {
    let (observer, _) = observer(WatchInfo::default());
    connect(&observer, WATCH);
    let int = |v| move |w: Writer, k: &str| w.int(k, v);
    let on = |v| move |w: Writer, k: &str| w.boolean(k, v);
    let text = |v: &'static str| move |w: Writer, k: &str| w.string(k, v);
    let list = |v: &'static [&'static str]| move |w: Writer, k: &str| w.strings(k, strings(v));

    setting(&observer, "/sound_settings/sound_mode", text("mute"));
    setting(&observer, "/sound_settings/vibration_intensity", int(1));
    setting(&observer, "/sound_settings/vibration_intensity/list", list(&["Light", "Strong"]));
    setting(&observer, "/sound_settings/ringtone/selected_item", int(3));
    setting(&observer, "/display/brightness", int(127));
    setting(&observer, "/display/brightness_max_level", int(254));
    setting(&observer, "/display/always_on_display", on(false));
    setting(&observer, "/display/screen_time_out/selected_item", int(1));
    setting(&observer, "/display/screen_time_out/list", |w, k| w.longs(k, vec![15, 30, 60]));
    setting(&observer, "/display/show_last_app/selected_value", int(120));
    setting(&observer, "/advanced/status_indicator/selected_item", text("hide2"));
    setting(&observer, "/advanced/disconnection_alert/selected_item", int(1));
    setting(
        &observer,
        "/advanced/double_press/selected_package",
        text("org.example.app/org.example.Main"),
    );
    setting(&observer, "/advanced/digital_assistant/selected_name", text("org.example.unknown"));
    setting(&observer, "/advanced/recents_key/selected_name", text("something new"));
    setting(&observer, "/securitysetting/wrist_detection", on(false));
    setting(&observer, "_accessibility/talkback", on(true));
    put(
        &observer,
        "/installed_apps/data/installed_apps/org.example.app",
        app("Example", true),
        1,
    );
    // Google's: a switch with the node in the path, one without, and a number.
    put(
        &observer,
        &format!("/protogensettings/location/combined_location/{WATCH}"),
        vec![0x0a, 2, 0x10, 0, 0x10, 1],
        1,
    );
    put(
        &observer,
        "/protogensettings/notification_settings/notification_cooldown_enabled",
        vec![0x0a, 2, 0x10, 1],
        1,
    );
    put(
        &observer,
        &format!("/protogensettings/wrist_orientation/wrist_orientation_mode/{WATCH}"),
        vec![0x0a, 2, 8, 2],
        1,
    );

    let groups = observer.settings_groups();
    assert_eq!(
        groups.iter().map(|g| g.title).collect::<Vec<_>>(),
        [
            "Connections",
            "Sound and vibration",
            "Display",
            "Notifications",
            "Gestures and buttons",
            "General",
            "Accessibility"
        ]
    );
    let row = |label, value: &str| (label, value.to_string());
    assert_eq!(
        rows(&groups, "Connections"),
        [row("Location", "Off"), row("Disconnection alerts", "Sound and vibration")]
    );
    // The ringtone has no list yet, so there is no name to show.
    assert_eq!(
        rows(&groups, "Sound and vibration"),
        [row("Sound mode", "Mute"), row("Vibration intensity", "Strong")]
    );
    assert_eq!(
        rows(&groups, "Display"),
        [
            row("Brightness", "50%"),
            row("Always on display", "Off"),
            row("Screen timeout", "30 seconds"),
            row("Show last app", "Within 2 minutes"),
            row("Status indicator", "Hide after 2 seconds")
        ]
    );
    assert_eq!(rows(&groups, "Notifications"), [row("Notification cooldown", "On")]);
    assert_eq!(
        rows(&groups, "Gestures and buttons"),
        [row("Double press Home", "Example")],
        "never a raw value"
    );
    assert_eq!(
        rows(&groups, "General"),
        [row("Orientation", "Right wrist, buttons on right"), row("Wrist detection", "On")]
    );
    assert_eq!(rows(&groups, "Accessibility"), [row("TalkBack", "On")]);

    delete(&observer, "/w_module_sec_watch_setting_accessibility/talkback");
    assert!(rows(&observer.settings_groups(), "Accessibility").is_empty());
}

#[test]
fn a_list_may_be_an_array_list_of_numbers() {
    // `display/screen_time_out/list` of the capture, without its other members.
    let hex = "0a2d0a0d61727261794974656d4c697374121c080a1218520608061202300f520608061202301e520608061202303c";
    let data: Vec<u8> = (0..hex.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
        .collect();
    assert_eq!(settings::read(false, &data), Some(serde_json::json!([15, 30, 60])));
}

#[test]
fn what_no_screen_shows_is_not_kept() {
    let (observer, changes) = observer(WatchInfo::default());
    connect(&observer, WATCH);
    let before = changes.load(Ordering::Relaxed);
    setting(&observer, "/account", |w, k| w.strings(k, strings(&["someone@example.org"])));
    setting(&observer, "/advanced/disconnection_alert/sa_place_address", |w, k| {
        w.string(k, "1 Example Street")
    });
    put(
        &observer,
        "/protogensettings/network_state/proxy_dns_servers",
        vec![0x0a, 2, 8, 1],
        1,
    );
    put(
        &observer,
        "/settings/home_info",
        Writer::new().string("SERIAL_NUMBER", "SECRET").encode(),
        1,
    );
    assert_eq!(changes.load(Ordering::Relaxed), before);
}

#[test]
fn the_apps_are_counted_and_named() {
    let (observer, _) = observer(WatchInfo::default());
    connect(&observer, WATCH);
    let path = |package: &str| format!("/installed_apps/data/installed_apps/{package}");
    put(&observer, "/friendlyappnames/org.example.a", b"Name of A".to_vec(), 1);
    put(&observer, &path("org.example.a"), app("", true), 1);
    put(&observer, &path("org.example.b"), app("B", true), 1);
    put(&observer, "/friendlyappnames/org.example.b", b"Other name".to_vec(), 1);
    put(&observer, &path("org.example.face"), app("A watch face", false), 1);
    let info = observer.snapshot();
    assert_eq!(
        info.apps["org.example.a"],
        App {
            label: "Name of A".into(),
            launcher: true
        }
    );
    assert_eq!(info.apps["org.example.b"].label, "B");
    assert_eq!(rows(&info.about_groups(), "Watch").last().unwrap(), &("Apps", "2".into()));
    delete(&observer, &path("org.example.b"));
    assert_eq!(rows(&observer.about_groups(), "Watch").last().unwrap(), &("Apps", "1".into()));
}

#[test]
fn the_snapshot_survives_a_restart_and_another_watch_starts_anew() {
    let (first, _) = observer(WatchInfo::default());
    connect(&first, WATCH);
    setting(&first, "/display/bold_font", |w, k| w.boolean(k, true));
    setting(&first, "/info/setting_info/watch_name", |w, k| w.string(k, "Renamed"));
    put(
        &first,
        "/setup/oem_setup_info",
        Writer::new().string("product_name", "SM-R000").encode(),
        1,
    );
    receive(&first, FEATURE, r#"{"msgId":"feature_exchange","data":{"batteryLevel":80}}"#);
    let json = serde_json::to_string(&first.snapshot()).unwrap();

    let (second, changes) = observer(serde_json::from_str(&json).unwrap());
    assert_eq!(second.snapshot(), first.snapshot());
    assert_eq!(
        rows(&second.about_groups(), "Watch")[..2],
        [("Name", "Renamed".into()), ("Model", "SM-R000".into())]
    );
    assert_eq!(second.battery(), Some(80));
    assert_eq!(changes.load(Ordering::Relaxed), 0);
    assert_eq!(
        serde_json::from_str::<WatchInfo>("{}").unwrap(),
        WatchInfo::default(),
        "an older record"
    );

    // An item of a former phone of the watch is not about the watch.
    let foreign = SetDataItem {
        uri: Some("wear://b289a3f5/batterystate/data/batterystate".into()),
        data: Some(BatteryState { level: Some(1) }.encode_to_vec()),
        ..Default::default()
    };
    second.on_data_item(&FakeConnection::new().conn(), &foreign);
    assert_eq!(second.battery(), Some(80));

    connect(&second, "0badcafe");
    let info = second.snapshot();
    assert_eq!((info.node.as_str(), info.battery), ("0badcafe", None));
    assert!(info.settings_groups().is_empty());
}

/// The messages of the watch in a `*.frames.csv` of the app: `seq,dir,len,hex`, one piece a line.
fn messages(csv: &str) -> Vec<openbridge_transport::proto::RootMessage> {
    use openbridge_transport::proto::{MessagePiece, RootMessage};
    let mut parts: BTreeMap<i32, Vec<u8>> = BTreeMap::new();
    let mut out = Vec::new();
    for line in csv.lines() {
        let columns: Vec<_> = line.split(',').collect();
        let [_, "RX", _, hex] = columns[..] else { continue };
        let bytes: Vec<u8> = (0..hex.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
            .collect();
        let piece = MessagePiece::decode(&bytes[..]).unwrap();
        let data = parts.entry(piece.queue_id()).or_default();
        data.extend(piece.data());
        if piece.this_piece() >= piece.total_pieces() {
            out.push(RootMessage::decode(&std::mem::take(data)[..]).unwrap());
        }
    }
    out
}

#[test]
fn a_real_session_fills_the_screens() {
    // Private data, never in the repository.
    let captures = std::path::PathBuf::from(std::env::var_os("HOME").unwrap_or_default()).join("Projects/OpenBridge/captures");
    let file = captures.join("2026-11-29_notification-bridge/20261129-004550_rfcomm_s01.frames.csv");
    let Ok(csv) = std::fs::read_to_string(file) else { return };
    let (observer, _) = observer(WatchInfo::default());
    let conn = FakeConnection::new().conn();
    for message in messages(&csv) {
        if let Some(remote) = &message.connect {
            observer.on_handshake(&conn, remote);
        }
        if let Some(item) = &message.set_data_item {
            observer.on_data_item(&conn, item);
        }
    }
    let settings = observer.settings_groups();
    if std::env::var_os("OPENBRIDGE_SHOW").is_some() {
        println!("{settings:#?}\n{:#?}", observer.about_groups());
    }
    assert_eq!(settings.len(), 7, "every group has rows");
    assert!(settings.iter().map(|g| g.rows.len()).sum::<usize>() >= 50);
    for (_, value) in settings.iter().flat_map(|g| &g.rows) {
        assert!(!value.is_empty() && !value.contains(['/', '_', '@', '{']), "a raw value");
    }
    assert_eq!(
        rows(&settings, "Display").iter().find(|r| r.0 == "Screen timeout").unwrap().1,
        "1 minute"
    );
    assert_eq!(observer.battery(), Some(56), "the last of the five battery items");
    let about = observer.about_groups();
    assert_eq!(
        rows(&about, "Watch").iter().map(|r| r.0).collect::<Vec<_>>(),
        ["Name", "Model", "Battery", "Apps"]
    );
    assert!(rows(&about, "Software").is_empty(), "this session has no feature exchange");
}
