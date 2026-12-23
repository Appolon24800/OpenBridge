//! The watch of the emulator test (`docs/samsung/alarm-bridge.md`, section 10).
//!
//! The emulator with OpenBridge pairs with a second one that runs the shim of `tools/emulator-shim`.
//! The shim passes the data-layer socket to this program, which plays the Clock of the watch: it says
//! hello, writes down what the phone sends, and does what it is told on a second TCP port.
//!
//! ```sh
//! cargo run -p openbridge-datalayer --example fakewatch -- --port 8701 --control 8702
//! adb -s emulator-5556 reverse tcp:8701 tcp:8701
//! echo dismiss | nc -N 127.0.0.1 8702
//! ```
//!
//! It also has a battery, three favorite faces, one more installed face and a few settings, and answers what
//! `docs/samsung/watch-control.md` describes. `--pictures DIR` gives the faces the files `0.png` to `3.png`.
//!
//! A command is one line on the control port: `status`, `dismiss`, `snooze`, `action N` (the Nth action
//! of the last card, from 0), `swipe` (the user swipes the last card away), `close` (the watch goes out
//! of reach), `battery LEVEL STATUS MINUTES` (status 1 charging, 2 discharging, 4 full), `found` (the user
//! ends the ring), `rpc PATH TEXT` and `stop`. The answer is one line.

use std::io::{BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc::{channel, Sender, TryRecvError};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use openbridge_datalayer::alarm::{DISMISS, SNOOZE};
use openbridge_datalayer::bundle::Writer;
use openbridge_datalayer::control;
use openbridge_datalayer::notifications::{path_of_uri, ITEM_PREFIX, RPC_PATH};
use openbridge_transport::apps;
use openbridge_transport::fakewatch::{tcp_stream, FakeWatch};
use openbridge_transport::proto::{Asset, AssetEntry, DataBundle, RootMessage, SetDataItem, TypedValue};
use openbridge_transport::testkit::WATCH;
use prost::Message as _;
use serde_json::Value;

const INVOCATION: &str = "com.google.android.clockwork.actions.RpcWithCallback.invocation_id";
const STARTED: &str = "/c_alarm/started";
const STOPPED: &str = "/c_alarm/stopped";

/// A command, and where its answer goes. It is sent to the link that is open now.
type Ask = (String, Sender<String>);
/// The pictures of the faces, read once.
static PICTURES: std::sync::OnceLock<Vec<Vec<u8>>> = std::sync::OnceLock::new();

const FACES: [&str; 4] = ["simplebasic", "stretchindex", "perpetual", "flowergarden"];
const NAMES: [&str; 4] = ["Simple analog", "Stretch index", "Perpetual", "Flower garden"];

/// What this watch holds, for as long as a link is open.
struct Body {
    favorites: Vec<(u8, usize)>,
    active: u8,
}

fn component(face: usize) -> String {
    format!("org.example.{0}/org.example.{0}.Face", FACES[face])
}

fn put(watch: &mut FakeWatch, path: &str, data: Vec<u8>, assets: Vec<AssetEntry>, deleted: bool) {
    let owner = apps::watch_extension();
    watch.data_item(SetDataItem {
        package_name: owner.package_name,
        signature_digest: owner.signature_digest,
        uri: Some(format!("wear://{WATCH}{path}")),
        data: Some(data),
        assets,
        deleted: Some(deleted),
        source: Some(WATCH.into()),
        last_modified: Some(SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_millis() as i64),
        ..Default::default()
    });
}

/// A field of protobuf with bytes, all shorter than 128.
fn field(number: u8, data: &[u8]) -> Vec<u8> {
    [&[number << 3 | 2, data.len() as u8], data].concat()
}

impl Body {
    fn new() -> Self {
        Self {
            favorites: vec![(2, 0), (3, 1), (4, 2)],
            active: 3,
        }
    }

    fn picture(&self, key: String, face: usize) -> Vec<AssetEntry> {
        let Some(data) = PICTURES.get().and_then(|p| p.get(face)) else {
            return vec![];
        };
        vec![AssetEntry {
            key: Some(key),
            value: Some(Asset {
                digest: Some(openbridge_transport::digest::digest(data)),
            }),
            unknown3: Some(4),
        }]
    }

    fn publish_favorites(&self, watch: &mut FakeWatch) {
        for (id, face) in &self.favorites {
            let key = format!("{id}-preview");
            let data = [
                field(1, &[8, *id]),
                field(2, &field(1, component(*face).as_bytes())),
                field(5, &field(1, key.as_bytes())),
            ];
            put(
                watch,
                &format!("/favorites/data/favorite/{id}/"),
                data.concat(),
                self.picture(key, *face),
                false,
            );
        }
        let order: Vec<u8> = self.favorites.iter().map(|f| f.0).collect();
        put(watch, "/favorites/data/favorites_order", field(1, &order), vec![], false);
        self.publish_active(watch);
    }

    fn publish_active(&self, watch: &mut FakeWatch) {
        put(watch, "/active/data/active_watch_face", field(2, &[8, self.active]), vec![], false);
    }

    fn publish(&self, watch: &mut FakeWatch) {
        for (face, name) in NAMES.iter().enumerate() {
            let data = Writer::new()
                .string("KEY_WATCH_FACE_DISPLAYED_NAME", *name)
                .boolean("KEY_WATCH_FACE_MULTIPLE_FAVORITES_OPT_IN", false)
                .asset("KEY_WATCH_FACE_PREVIEW", 0);
            let path = format!("/watch_face/{}", component(face));
            put(watch, &path, data.encode(), self.picture("0".into(), face), false);
        }
        self.publish_favorites(watch);
        let settings = "/w_module_sec_watch_setting";
        let form = |key: &str| Writer::new().string("from", "watch").string("key", key).int("type", 0);
        let mode = form("stringMode").string("stringMode", "vibrate");
        put(
            watch,
            &format!("{settings}/sound_settings/sound_mode"),
            mode.encode(),
            vec![],
            false,
        );
        for (path, on) in [("display/always_on_display", false), ("display/wake_on_wrist_raised", true)] {
            let switch = form("booleanIsChecked").boolean("booleanIsChecked", on);
            put(watch, &format!("{settings}/{path}"), switch.encode(), vec![], false);
        }
        battery(watch, 64, 1, 40);
    }

    /// Does what an RPC of the phone asks for.
    fn answer(&mut self, watch: &mut FakeWatch, path: &str, body: &[u8]) {
        match path {
            control::CHANGE_FACE | control::REMOVE_FACE | control::ADD_FACE => {
                // {1: {1: request}, 2: {1: favorite or component}}, all shorter than 128.
                let request = &body[..2 + body[1] as usize];
                let last = body[body.len() - 1];
                match path {
                    control::CHANGE_FACE => self.active = last,
                    control::REMOVE_FACE => {
                        self.favorites.retain(|f| f.0 != last);
                        put(watch, &format!("/favorites/data/favorite/{last}/"), vec![], vec![], true);
                    }
                    _ => {
                        let name = String::from_utf8_lossy(&body[request.len() + 4..]).into_owned();
                        let face = (0..FACES.len()).find(|f| component(*f) == name);
                        let id = self.favorites.iter().map(|f| f.0).max().unwrap_or(0) + 1;
                        self.favorites.extend(face.map(|f| (id, f)));
                    }
                }
                watch.rpc(control::FACE_ANSWER, request, &apps::watch_extension());
                self.publish_favorites(watch);
            }
            control::FIND_WATCH if body.windows(10).any(|w| w == b"startalert") => {
                watch.rpc(
                    control::FIND_WATCH,
                    br#"{"msg_id":"fmw-startalert-rsp","result":true}"#,
                    &apps::watch_extension(),
                );
            }
            _ => {}
        }
    }
}

fn battery(watch: &mut FakeWatch, level: u8, status: u8, minutes: u64) {
    let mut data = vec![8, level, 0x10, status, if status == 1 { 0x40 } else { 0x48 }];
    prost::encoding::encode_varint(minutes * 60_000, &mut data);
    put(watch, "/batterystate/data/batterystate", data, vec![], false);
}

type Current = Arc<Mutex<Option<Sender<Ask>>>>;

#[derive(Default)]
struct Tally {
    started: AtomicUsize,
    stopped: AtomicUsize,
}

impl Tally {
    fn line(&self) -> String {
        format!(
            "started {}, stopped {}",
            self.started.load(Ordering::SeqCst),
            self.stopped.load(Ordering::SeqCst)
        )
    }

    fn count(&self, path: &str) {
        match path {
            STARTED => {
                self.started.fetch_add(1, Ordering::SeqCst);
            }
            STOPPED => {
                self.stopped.fetch_add(1, Ordering::SeqCst);
            }
            _ => {}
        }
    }
}

fn main() {
    let mut port = 8701u16;
    let mut control = 8702u16;
    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--port" => port = args.next().expect("a number after --port").parse().expect("a port"),
            "--pictures" => {
                let dir = std::path::PathBuf::from(args.next().expect("a folder after --pictures"));
                let read = |i| std::fs::read(dir.join(format!("{i}.png"))).expect("the pictures 0.png to 3.png");
                let _ = PICTURES.set((0..FACES.len()).map(read).collect());
            }
            "--control" => control = args.next().expect("a number after --control").parse().expect("a port"),
            other => panic!("unknown argument {other}"),
        }
    }
    let links = TcpListener::bind(("127.0.0.1", port)).expect("the port of the shim");
    let orders = TcpListener::bind(("127.0.0.1", control)).expect("the port of the commands");
    let current: Current = Arc::default();
    let tally = Arc::new(Tally::default());
    say(&format!("the fake watch {WATCH} listens on {port}, its commands on {control}"));

    let (links_of, tally_of) = (Arc::clone(&current), Arc::clone(&tally));
    thread::spawn(move || {
        for stream in links.incoming() {
            let (stream, current, tally) = (stream.expect("a link"), Arc::clone(&links_of), Arc::clone(&tally_of));
            thread::spawn(move || serve(stream, &current, &tally));
        }
    });

    for client in orders.incoming() {
        let mut client = client.expect("a command");
        let mut line = String::new();
        if BufReader::new(client.try_clone().expect("a handle to write on"))
            .read_line(&mut line)
            .is_err()
        {
            continue;
        }
        let answer = answer(line.trim(), &current, &tally);
        let _ = writeln!(client, "{answer}");
    }
}

fn answer(command: &str, current: &Current, tally: &Tally) -> String {
    if command == "stop" {
        say("stop");
        std::process::exit(0);
    }
    let Some(orders) = current.lock().unwrap().clone() else {
        return if command == "status" {
            format!("no link. {}", tally.line())
        } else {
            "no link".to_string()
        };
    };
    let (reply, inbox) = channel();
    if orders.send((command.to_string(), reply)).is_err() {
        return "the link just ended".to_string();
    }
    inbox
        .recv_timeout(Duration::from_secs(5))
        .unwrap_or_else(|_| "no answer in five seconds".to_string())
}

/// A link whose thread ends any way at all is no longer the open link. One that closes before its hello
/// fails in the handshake, which before this wrapper ended the thread of the link with a panic and left
/// its sender in place.
fn serve(stream: TcpStream, current: &Current, tally: &Tally) {
    let link = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| hold(stream, current, tally)));
    if link.is_err() {
        say("the link ended before its handshake");
    }
    *current.lock().unwrap() = None;
}

/// One link, as the watch holds it: the handshake, then what comes and what is asked, until the link ends.
fn hold(stream: TcpStream, current: &Current, tally: &Tally) {
    let mut watch = FakeWatch::new(tcp_stream(stream).expect("a stream"));
    let (orders, inbox) = channel::<Ask>();
    // Ours, so that an answer never reads as the end of the command channel.
    let _keeper = orders.clone();
    *current.lock().unwrap() = Some(orders);
    let (phone, _) = watch.handshake();
    say(&format!(
        "the phone {} ({}) said hello, version {}",
        phone.name(),
        phone.id(),
        phone.peer_version.unwrap_or(0)
    ));
    let mut card = None;
    let mut body = Body::new();
    body.publish(&mut watch);
    let mut beats = 0usize;
    loop {
        // A link that ended answers at once, and one that waits takes its time.
        let before = Instant::now();
        let message = watch.try_read(Duration::from_millis(100));
        if message.is_none() && before.elapsed() < Duration::from_millis(50) {
            say("the link ended");
            break;
        }
        if let Some(message) = message {
            if message.heartbeat.is_some() {
                beats += 1;
                if beats % 120 == 1 {
                    say("the phone's heartbeats go on");
                }
                continue;
            }
            if let Some(item) = message
                .set_data_item
                .as_ref()
                .filter(|i| !i.deleted() && i.uri().contains(ITEM_PREFIX))
            {
                card = Some(item.uri().to_string());
            }
            if let Some(rpc) = &message.rpc_request {
                tally.count(rpc.path());
                body.answer(&mut watch, rpc.path(), rpc.raw_data());
            }
            if let Some(fetch) = &message.fetch_asset {
                let pictures = PICTURES.get().map(Vec::as_slice).unwrap_or_default();
                if let Some(data) = pictures
                    .iter()
                    .find(|p| openbridge_transport::digest::digest(p) == fetch.asset_name())
                {
                    watch.asset(data, &[apps::plugin()]);
                }
            }
            say(&describe(&message));
        }
        match inbox.try_recv() {
            Ok((command, reply)) => drop(reply.send(run(&command, &mut watch, card.as_deref(), tally))),
            Err(TryRecvError::Empty) => {}
            // `_keeper` is open, so this does not happen.
            Err(TryRecvError::Disconnected) => break,
        }
    }
}

/// Does what the command says, as the Clock of the watch or its notification stream would.
fn run(command: &str, watch: &mut FakeWatch, card: Option<&str>, tally: &Tally) -> String {
    let (word, rest) = command.split_once(' ').unwrap_or((command, ""));
    let rest = rest.trim();
    match word {
        "status" => format!("link open. {}. Last card: {}", tally.line(), card.unwrap_or("none")),
        "dismiss" => {
            watch.rpc(DISMISS, b"", &apps::plugin());
            format!("sent {DISMISS}")
        }
        "snooze" => {
            watch.rpc(SNOOZE, b"", &apps::plugin());
            format!("sent {SNOOZE}")
        }
        "action" => {
            let Ok(index) = rest.parse::<i32>() else {
                return format!("action takes a number, got {rest:?}");
            };
            let Some(card) = card else { return "no card came".to_string() };
            let path = path_of_uri(card).unwrap_or_else(|| card.to_string());
            let (intent, invocation) = (format!("a{index}"), format!("fake-watch-{index}"));
            // As the watch's `WatchBridgerHandler` builds it (docs/samsung/notification-bridge.md, section 6).
            let body = Writer::new()
                .string("rpc_command", "bridged_action")
                .string("remote_stream_item_id", path.as_str())
                .int("action_index", index)
                .boolean("is_wearable_action", false)
                .string("intent_id", intent.as_str())
                .string(INVOCATION, invocation.as_str())
                .encode();
            watch.rpc(RPC_PATH, &body, &apps::plugin());
            format!("sent action {index} of {path}")
        }
        "swipe" => {
            let Some(card) = card else { return "no card came".to_string() };
            watch.data_item(SetDataItem {
                uri: Some(card.to_string()),
                deleted: Some(true),
                ..Default::default()
            });
            format!("sent the dismissal of {card}")
        }
        "close" => {
            watch.close();
            "the link is closed".to_string()
        }
        "battery" => {
            let numbers: Vec<u64> = rest.split(' ').filter_map(|n| n.parse().ok()).collect();
            let [level, status, minutes] = numbers[..] else {
                return "battery takes LEVEL STATUS MINUTES".to_string();
            };
            battery(watch, level as u8, status as u8, minutes);
            format!("sent the battery {level} %")
        }
        "found" => {
            let body = br#"{"msg_id":"fmw-finishalert-req","type":"found_device"}"#;
            watch.rpc(control::FIND_WATCH, body, &apps::watch_extension());
            "sent the end of the ring".to_string()
        }
        "rpc" => {
            let (path, text) = rest.split_once(' ').unwrap_or((rest, ""));
            watch.rpc(path, text.as_bytes(), &apps::plugin());
            format!("sent rpc {path} {text}")
        }
        other => format!("unknown command {other}: status, dismiss, snooze, action N, swipe, close, battery LEVEL STATUS MINUTES, found, rpc PATH TEXT, stop"),
    }
}

fn say(line: &str) {
    let seconds = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs() % 86_400;
    let mut out = std::io::stdout().lock();
    // Flushed, because a file takes the lines by blocks.
    let _ = writeln!(out, "{:02}:{:02}:{:02} {line}", seconds / 3600, seconds % 3600 / 60, seconds % 60);
    let _ = out.flush();
}

/// One line for a message, with the payload of an RPC or of an item under it.
fn describe(message: &RootMessage) -> String {
    if let Some(phone) = &message.connect {
        return format!("the phone said hello: {} ({})", phone.name(), phone.id());
    }
    if message.sync_start.is_some() {
        return "the phone's SyncStart".to_string();
    }
    if let Some(rpc) = &message.rpc_request {
        return format!("rpc {} {}", rpc.path(), payload(rpc.raw_data()));
    }
    if let Some(item) = &message.set_data_item {
        if item.deleted() {
            return format!("item {} DELETED", item.uri());
        }
        return format!("item {} seq {} {}", item.uri(), item.seq_id.unwrap_or(0), payload(item.data()));
    }
    if let Some(piece) = &message.file_piece {
        return format!("a file piece of {} ({} bytes)", piece.file_name(), piece.piece().len());
    }
    if let Some(asset) = &message.set_asset {
        return format!("an asset {} ({} bytes)", asset.digest(), asset.data().len());
    }
    if message.fetch_asset.is_some() {
        return "the phone asks for an asset".to_string();
    }
    if message.ack_asset.is_some() {
        return "the phone has an asset".to_string();
    }
    if message.channel_request.is_some() {
        return "a channel request".to_string();
    }
    if message.control_message.is_some() {
        return "a control message".to_string();
    }
    "a message of another kind".to_string()
}

/// The bytes of a message as text: JSON when they are, the fields of a `DataBundle` when they are
/// one, and the length and the first bytes otherwise.
fn payload(data: &[u8]) -> String {
    if data.first().is_some_and(|b| *b == b'{' || *b == b'[') {
        if let Ok(json) = serde_json::from_slice::<Value>(data) {
            return serde_json::to_string(&json).unwrap_or_default();
        }
    }
    if let Ok(bundle) = DataBundle::decode(data) {
        if !bundle.field.is_empty() {
            return bundle_text(&bundle, 0);
        }
    }
    let shown: Vec<String> = data.iter().take(48).map(|b| format!("{b:02x}")).collect();
    format!("{} bytes {}", data.len(), shown.join(""))
}

fn bundle_text(bundle: &DataBundle, depth: usize) -> String {
    let inner = "  ".repeat(depth + 1);
    let fields: Vec<String> = bundle
        .field
        .iter()
        .map(|field| {
            format!(
                "{} = {}",
                field.name(),
                field
                    .typed_value
                    .as_deref()
                    .map_or_else(|| "null".into(), |v| value_text(v, depth + 1))
            )
        })
        .collect();
    format!("{{\n{inner}{}\n{}}}", fields.join(&format!("\n{inner}")), "  ".repeat(depth))
}

fn value_text(typed: &TypedValue, depth: usize) -> String {
    let Some(value) = &typed.value else { return "null".to_string() };
    match typed.r#type.unwrap_or(0) {
        1 => format!("{} bytes", value.value_byte_array.as_ref().map_or(0, Vec::len)),
        2 => clip(value.value_string.as_deref().unwrap_or("")),
        3 => value.value_double.unwrap_or(0.0).to_string(),
        4 => value.value_float.unwrap_or(0.0).to_string(),
        5 => value.value_long.unwrap_or(0).to_string(),
        6 => value.value_int.unwrap_or(0).to_string(),
        7 => value.value_byte.unwrap_or(0).to_string(),
        8 => value.value_boolean.unwrap_or(false).to_string(),
        9 => bundle_text(
            &DataBundle {
                field: value.value_data_bundle.clone(),
            },
            depth,
        ),
        10 => {
            let items: Vec<String> = value.value_array_list.iter().map(|v| value_text(v, depth + 1)).collect();
            format!("[{}]", items.join(", "))
        }
        11 => format!("{:?}", value.value_string_array),
        12 => format!("{:?}", value.value_long_array),
        13 => format!("asset {}", value.value_asset_index.unwrap_or(0)),
        14 => "null".to_string(),
        15 => format!("{:?}", value.value_float_array),
        other => format!("a value of type {other}"),
    }
}

fn clip(text: &str) -> String {
    let mut out: String = text.chars().take(240).collect();
    if out.len() < text.len() {
        out.push('\u{2026}');
    }
    out
}
