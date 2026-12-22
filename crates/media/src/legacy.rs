//! The older media control of Samsung's plugin (`com.samsung.android.companionapps.mediacontrol`).
//!
//! The watch's media controller uses it next to the adaptive bridge for the volume, the list of the
//! phone's outputs, and the "resume playback" of its source picker (docs/samsung/media-bridge.md,
//! section 5). It sends to the node it last found with the capability `w_apps_media_controller`, on
//! `/w_apps_media_controller/<msgId>`, and reads answers under the same prefix only.
//!
//! Every message is `{msgId, msgType, result, reason, deviceId, data}`. The stock phone writes its values
//! as strings, except in the list of outputs, and the member order here is the order it writes.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use openbridge_transport::apps;
use openbridge_transport::proto::Request;
use openbridge_transport::Conn;
use serde_json::{json, Map, Value};

use crate::player::android::*;
use crate::player::{Audio, Session, VolumeScale};
use crate::{lock, Command, Host, IconFormat};

const ROOT: &str = "/w_apps_media_controller/";

/// The values of `msgType`. "0" is a get and "2" an exchange.
const SET: &str = "1";
const RESPONSE: &str = "3";
const NOTIFY: &str = "4";

/// The stock plugin draws 36 pixels, and the watch scales what it gets to 36.
const ICON_PIXELS: u32 = 72;
/// The stock plugin sends the first 1000 items.
const QUEUE_ITEMS: usize = 1000;

/// A message of the watch.
struct Message {
    id: String,
    kind: String,
    device: String,
    data: Map<String, Value>,
}

/// `None` without an id, a type or a node: the stock plugin drops those too.
fn decode(bytes: &[u8]) -> Option<Message> {
    let mut root: Value = serde_json::from_slice(bytes).ok()?;
    let data = match root.get_mut("data").map(Value::take) {
        Some(Value::Object(data)) => data,
        _ => Map::new(),
    };
    let text = |key| root.get(key).and_then(Value::as_str).map(str::to_string);
    Some(Message {
        id: text("msgId").filter(|id| !id.is_empty())?,
        kind: text("msgType")?,
        device: text("deviceId").filter(|device| !device.is_empty())?,
        data,
    })
}

fn encode(id: &str, kind: &str, device: &str, data: &Value) -> Vec<u8> {
    json!({"msgId": id, "msgType": kind, "result": "0", "reason": "0", "deviceId": device, "data": data})
        .to_string()
        .into_bytes()
}

fn text<'a>(data: &'a Map<String, Value>, key: &str) -> &'a str {
    data.get(key).and_then(Value::as_str).unwrap_or_default()
}

/// A whole number, written as a number or as a string: the watch does both.
fn number(data: &Map<String, Value>, key: &str) -> Option<i64> {
    match data.get(key)? {
        Value::Number(number) => number.as_i64(),
        Value::String(text) => text.trim().parse().ok(),
        _ => None,
    }
}

fn int(data: &Map<String, Value>, key: &str) -> Option<i32> {
    number(data, key).and_then(|value| value.try_into().ok())
}

fn bit(value: bool) -> &'static str {
    if value {
        "1"
    } else {
        "0"
    }
}

/// An object that starts with the app of `session`, empty strings without one.
fn about(session: Option<&Session>, version: &str, rest: Value) -> Value {
    let (package, label) = session.map_or(("", ""), |session| (&session.package, &session.label));
    let mut data = json!({"appId": package, "appTitle": label, "appVersion": version});
    if let (Value::Object(data), Value::Object(rest)) = (&mut data, rest) {
        data.extend(rest);
    }
    data
}

fn volume(session: Option<&Session>, version: &str, audio: &Audio) -> Value {
    let scale = VolumeScale::new(audio.max);
    let headset = audio.outputs.iter().any(|output| output.is_headset());
    let rest = json!({
        "playbackType": session.map_or(1, |session| session.playback_type).to_string(),
        "volume": scale.to_wire(audio.volume).to_string(),
        "headsetConnected": bit(headset),
        "btOutput": bit(audio.outputs.iter().any(|output| output.is_bluetooth())),
        "maxVolume": scale.wire_max().to_string(),
        // As the stock plugin on a phone without One UI: two thirds of the range, with a headset only.
        "warningVolume": if headset { scale.wire_max() * 2 / 3 } else { 0 }.to_string(),
        "dndModeOn": bit(audio.dnd_blocks_media),
        "muteAllSoundsOn": "0",
    });
    // The one message that leaves the app out when there is no session.
    if session.is_none() {
        return rest;
    }
    about(session, version, rest)
}

fn playback(session: Option<&Session>, version: &str) -> Value {
    // Without a session the stock plugin sends an empty `PlaybackState`: these defaults.
    let none = Session::default();
    let shown = session.unwrap_or(&none);
    let custom = shown.custom.iter().enumerate().map(|(index, custom)| {
        json!({
            "index": index.to_string(),
            "name": custom.name,
            "action": custom.action,
            "showOnWear": custom.show_on_wear.map_or("", bit),
            "iconId": "0",
            // The watch drops an action without this member (`V0.b` decodes it first).
            "icon": "",
        })
    });
    let rest = json!({
        "queueItemId": shown.queue_id.to_string(),
        "state": shown.state.to_string(),
        "position": shown.position.max(0).to_string(),
        "actions": shown.actions.to_string(),
        // "1.0", as Java writes a float.
        "speed": format!("{:?}", shown.speed),
        "reserveSlotPrev": bit(shown.reserve_previous),
        "reserveSlotNext": bit(shown.reserve_next),
        "customActions": custom.collect::<Vec<_>>(),
    });
    about(session, version, rest)
}

fn track(session: Option<&Session>, version: &str) -> Value {
    let none = Session::default();
    let shown = session.unwrap_or(&none);
    let rest = json!({
        "mediaId": shown.media_id,
        "title": shown.title,
        "artist": shown.artist,
        "album": shown.album,
        "duration": shown.duration.max(0).to_string(),
        "albumArt": shown.art,
    });
    about(session, version, rest)
}

fn queue(session: Option<&Session>, version: &str) -> Value {
    let items = session.map_or(&[][..], |session| &session.queue);
    let list = items.iter().take(QUEUE_ITEMS).map(|item| {
        json!({
            "queueItemId": item.id.to_string(),
            "mediaId": item.media_id,
            "title": item.title,
            "subtitle": item.subtitle,
            "description": item.description,
            "mediaUri": item.uri,
        })
    });
    let rest = json!({"queueTitle": "", "queueCount": items.len().to_string(), "queue": list.collect::<Vec<_>>()});
    about(session, version, rest)
}

fn outputs(audio: &Audio) -> Value {
    let listed: Vec<_> = audio.outputs.iter().filter(|output| output.is_listed()).collect();
    // Media goes to a connected Bluetooth headset, else to the speaker. Android has no public call for the
    // output of another app's player.
    let bluetooth = listed.iter().position(|output| output.is_bluetooth());
    let list = listed.iter().enumerate().map(|(index, output)| {
        json!({
            "id": output.id,
            "type": output.kind,
            "address": output.address,
            "isActive": bluetooth.map_or(output.kind == 2, |active| active == index),
            "productName": output.name,
            "isAudioOutputConnected": true,
            // Android has no public battery level of a Bluetooth device.
            "bluetoothDeviceBatteryLevel": -1,
        })
    });
    json!({"audioOutputs": list.collect::<Vec<_>>()})
}

/// The media key of a `remote_action`, a `PlaybackState` action bit, as the stock plugin converts it.
fn key_of(action: i64) -> Option<i32> {
    Some(match action {
        ACTION_STOP => KEY_STOP,
        ACTION_PAUSE => KEY_PAUSE,
        ACTION_PLAY => KEY_PLAY,
        ACTION_REWIND => KEY_REWIND,
        ACTION_SKIP_TO_PREVIOUS => KEY_PREVIOUS,
        ACTION_SKIP_TO_NEXT => KEY_NEXT,
        ACTION_FAST_FORWARD => KEY_FAST_FORWARD,
        ACTION_PLAY_PAUSE => KEY_PLAY_PAUSE,
        _ => return None,
    })
}

/// The session of `app`, or the one the watch shows when it names none.
fn find<'a>(sessions: &'a [Session], app: &str) -> Option<&'a Session> {
    sessions.iter().find(|session| app.is_empty() || session.package == app)
}

fn named(app: &str) -> &str {
    if app.is_empty() {
        "the active app"
    } else {
        app
    }
}

#[derive(Clone, Copy, Default, PartialEq)]
enum Screen {
    #[default]
    Off,
    AlwaysOn,
    On,
}

/// What the watch last said about itself with `request_data`.
#[derive(Default)]
struct Watch {
    screen: Screen,
    /// The message ids it wants pushed, in lower case.
    requested: Vec<String>,
    /// Until when that holds, in ms. The watch says it again every 59 s while its controller is up.
    until: u64,
    /// The last notify by message id. The stock plugin sends one only when it differs from the last.
    notified: HashMap<&'static str, Value>,
}

impl Watch {
    fn wants(&self, id: &str, now: u64) -> bool {
        self.screen != Screen::Off && now < self.until && self.requested.iter().any(|wanted| id.contains(wanted.as_str()))
    }
}

/// The node a message goes back to.
struct Peer<'a> {
    conn: &'a Conn,
    node: Option<&'a str>,
}

impl Peer<'_> {
    fn send(&self, id: &str, kind: &str, data: &Value) {
        let bytes = encode(id, kind, &self.conn.local_node_id(), data);
        // A closed connection is forgotten in `on_disconnected`.
        let _ = self.conn.send_rpc(&format!("{ROOT}{id}"), &bytes, &apps::plugin(), self.node);
    }
}

pub(crate) struct Legacy {
    host: Arc<Host>,
    watches: Mutex<HashMap<u64, Watch>>,
    /// Held while a notify is read and queued, so the last volume sent is the newest.
    notifying: Mutex<()>,
    /// The volume before the watch muted the phone, 0 for none.
    before_mute: Mutex<i32>,
    versions: Mutex<HashMap<String, String>>,
    clock: Box<dyn Fn() -> u64 + Send + Sync>,
}

impl Legacy {
    pub fn new(host: Arc<Host>) -> Self {
        // The wall clock, because the monotonic clock of Android stops while the phone sleeps.
        let clock = || SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |now| now.as_millis() as u64);
        Self {
            host,
            watches: Mutex::default(),
            notifying: Mutex::default(),
            before_mute: Mutex::default(),
            versions: Mutex::default(),
            clock: Box::new(clock),
        }
    }

    pub fn on_rpc(&self, conn: &Conn, request: &Request) -> bool {
        let Some(path) = request.path.as_deref().filter(|path| path.starts_with(ROOT)) else {
            return false;
        };
        let Some(message) = decode(request.raw_data.as_deref().unwrap_or_default()) else {
            self.host.info(&format!("Ignoring {path}: not a media control message"));
            return true;
        };
        if message.kind == RESPONSE {
            return true;
        }
        if !(self.host.enabled)() {
            self.host
                .info(&format!("Media control is off: {} from the watch is not answered", message.id));
            return true;
        }
        let source = request.source_node_id.as_deref().filter(|node| !node.is_empty());
        self.answer(
            &Peer {
                conn,
                node: Some(source.unwrap_or(&message.device)),
            },
            &message,
        );
        true
    }

    pub fn on_disconnected(&self, conn: &Conn) {
        lock(&self.watches).remove(&conn.id());
    }

    /// Tells the watch the phone's volume when it is on, asked for it, and does not know it yet.
    pub fn push_volume(&self, conn: &Conn) {
        self.push(conn, "volume", || self.volume());
    }

    /// The same for the phone's audio outputs.
    pub fn push_outputs(&self, conn: &Conn) {
        self.push(conn, "audio_output", || outputs(&self.host.phone.audio()));
    }

    fn push(&self, conn: &Conn, id: &'static str, read: impl FnOnce() -> Value) {
        if !(self.host.enabled)() || !conn.is_open() {
            return;
        }
        let _notifying = lock(&self.notifying);
        let now = (self.clock)();
        if !lock(&self.watches).get(&conn.id()).is_some_and(|watch| watch.wants(id, now)) {
            return;
        }
        let data = read();
        // Android announces one volume change more than once.
        if self.is_news(conn, id, &data) {
            Peer { conn, node: None }.send(id, NOTIFY, &data);
        }
    }

    /// Whether `data` differs from the last notify, which it replaces.
    fn is_news(&self, conn: &Conn, id: &'static str, data: &Value) -> bool {
        let mut watches = lock(&self.watches);
        let last = &mut watches.entry(conn.id()).or_default().notified;
        last.insert(id, data.clone()).as_ref() != Some(data)
    }

    fn answer(&self, peer: &Peer, message: &Message) {
        let data = &message.data;
        let app = text(data, "appId");
        match message.id.as_str() {
            "request_data" => self.request_data(peer, data),
            "volume" => peer.send("volume", RESPONSE, &self.volume()),
            "control_volume" => self.control_volume(peer, data),
            "audio_output" => {
                if message.kind == SET {
                    // Android lets only the system route another app's player, and the stock plugin does
                    // nothing here on a phone without One UI. The watch gets the unchanged list again.
                    let (kind, address) = (int(data, "audioDeviceType").unwrap_or(-1), text(data, "audioDeviceAddress"));
                    self.host
                        .info(&format!("Audio output {kind} {address} from the watch: not changed"));
                }
                peer.send("audio_output", NOTIFY, &outputs(&self.host.phone.audio()));
            }
            "oneui_version" => {
                peer.send(
                    "oneui_version",
                    RESPONSE,
                    &json!({"oneUIVersion": self.host.phone.one_ui_version()}),
                );
            }
            "playbackstate" => self.info(peer, "playbackstate", app, playback),
            "mediametadata" => self.info(peer, "mediametadata", app, track),
            "queue" => self.info(peer, "queue", app, queue),
            "media_app" => {
                // The stock plugin does not answer for an app it does not know.
                if let Some(session) = find(&self.host.sessions(), app) {
                    let icon = self.host.phone.icon(&session.package, ICON_PIXELS, IconFormat::Png);
                    let rest = json!({"appIcon": STANDARD.encode(icon.unwrap_or_default())});
                    peer.send("media_app", RESPONSE, &about(Some(session), &self.version(session), rest));
                }
            }
            "remote_control" => self.resume(peer, app, int(data, "keyCode")),
            "remote_action" => {
                self.send_key(&self.host.sessions(), app, number(data, "action").and_then(key_of));
            }
            "custom_action" => self.custom_action(app, text(data, "action"), number(data, "index")),
            // `block_list` too: without an answer the watch keeps its own list.
            other => self.host.info(&format!("Ignoring {other} from the watch: not handled")),
        }
    }

    /// The watch says whether it is on, for how long, and what it wants pushed. When it woke, the stock
    /// plugin sends the volume, whether it asked for it or not.
    fn request_data(&self, peer: &Peer, data: &Map<String, Value>) {
        let state = text(data, "watchState");
        let screen = match state {
            "" => return,
            "off" => Screen::Off,
            "aod" => Screen::AlwaysOn,
            _ => Screen::On,
        };
        let time = number(data, "timeOut").unwrap_or(0);
        let requested: Vec<_> = data
            .get("request")
            .and_then(Value::as_array)
            .into_iter()
            .flatten()
            .filter_map(|id| Some(id.as_str()?.to_lowercase()))
            .collect();
        self.host
            .info(&format!("The watch is {state} for {time} ms and asks for {}", requested.join(", ")));
        let woke = {
            let mut watches = lock(&self.watches);
            let watch = watches.entry(peer.conn.id()).or_default();
            let before = std::mem::replace(&mut watch.screen, screen);
            watch.requested = requested;
            watch.until = (self.clock)().saturating_add(time.max(0) as u64);
            matches!(
                (before, screen),
                (Screen::Off, Screen::AlwaysOn | Screen::On) | (Screen::AlwaysOn, Screen::On)
            )
        };
        if woke {
            peer.send("volume", RESPONSE, &self.volume());
        }
    }

    fn control_volume(&self, peer: &Peer, data: &Map<String, Value>) {
        let command = text(data, "command");
        if command.is_empty() {
            return;
        }
        let value = int(data, "value").unwrap_or(0);
        let applied = self.run_volume(command, value);
        let result = if applied { "applied" } else { "refused" };
        self.host
            .info(&format!("Volume command {command} {value} from the watch: {result}"));
        if applied {
            // The stock plugin sends the new volume from its listener on the phone's volume.
            let _notifying = lock(&self.notifying);
            let volume = self.volume();
            self.is_news(peer.conn, "volume", &volume);
            peer.send("volume", NOTIFY, &volume);
        }
    }

    fn run_volume(&self, command: &str, value: i32) -> bool {
        let phone = &self.host.phone;
        match command {
            // The position of the dial, on the scale of the last `volume` message.
            "0" => phone.set_volume(VolumeScale::new(phone.audio().max).to_phone(value)),
            "1" => phone.adjust_volume(-1),
            "2" => phone.adjust_volume(1),
            "3" => {
                *lock(&self.before_mute) = phone.audio().volume;
                phone.mute(true)
            }
            "4" => {
                let before = std::mem::take(&mut *lock(&self.before_mute));
                // Unmuting gives Android's own last volume back. The watch may have known another.
                phone.mute(false) && (before <= 0 || phone.set_volume(before))
            }
            _ => false,
        }
    }

    /// Answers a get for a session. Without a name it is the session shown, with empty values when there is
    /// none. An app without a session gets no answer.
    fn info(&self, peer: &Peer, id: &str, app: &str, body: fn(Option<&Session>, &str) -> Value) {
        let sessions = self.host.sessions();
        let session = find(&sessions, app);
        if session.is_none() && !app.is_empty() {
            self.host.info(&format!("No session of {app}: {id} is not answered"));
            return;
        }
        let version = session.map(|session| self.version(session)).unwrap_or_default();
        peer.send(id, RESPONSE, &body(session, &version));
    }

    /// The source picker resumes the phone with a play key and the app it last controlled there. Then it
    /// waits for `app_response`. The stock plugin answers "0" for every player that is not Samsung's, six
    /// seconds later, and the watch goes on at once on "0". So it is sent as soon as the key is out.
    fn resume(&self, peer: &Peer, app: &str, key: Option<i32>) {
        let sessions = self.host.sessions();
        self.send_key(&sessions, app, key.filter(|&key| key != 0));
        let app = if app.is_empty() {
            sessions.first().map_or("", |session| &session.package)
        } else {
            app
        };
        peer.send("app_response", RESPONSE, &json!({"appId": app, "response": "0"}));
        self.push_volume(peer.conn);
    }

    fn send_key(&self, sessions: &[Session], app: &str, key: Option<i32>) {
        let sent = key
            .zip(find(sessions, app))
            .is_some_and(|(key, session)| self.host.phone.command(session.token, Command::Key(key)));
        let result = if sent { "sent" } else { "no session took it" };
        self.host.info(&format!(
            "Media key {} for {} from the watch: {result}",
            key.unwrap_or(0),
            named(app)
        ));
    }

    /// Runs a custom action, found by its id or else by its index.
    fn custom_action(&self, app: &str, action: &str, index: Option<i64>) {
        let sessions = self.host.sessions();
        let run = find(&sessions, app).is_some_and(|session| {
            let by_index = || session.custom.get(usize::try_from(index?).ok()?);
            let custom = session.custom.iter().find(|custom| custom.action == action).or_else(by_index);
            custom.is_some_and(|custom| self.host.phone.command(session.token, Command::Custom(custom.action.clone())))
        });
        let result = if run { "applied" } else { "not run" };
        self.host
            .info(&format!("Custom action {action} for {} from the watch: {result}", named(app)));
    }

    fn volume(&self) -> Value {
        let sessions = self.host.sessions();
        let session = sessions.first();
        let version = session.map(|session| self.version(session)).unwrap_or_default();
        volume(session, &version, &self.host.phone.audio())
    }

    /// The version of the session's app, read once.
    fn version(&self, session: &Session) -> String {
        if let Some(version) = lock(&self.versions).get(&session.package) {
            return version.clone();
        }
        let version = self.host.phone.app(&session.package).version;
        lock(&self.versions).insert(session.package.clone(), version.clone());
        version
    }
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicU64, Ordering};

    use openbridge_transport::testkit::{rpc, PHONE, WATCH};
    use openbridge_transport::Listener;

    use super::*;
    use crate::player::{CustomAction, Output, QueueItem};
    use crate::testing::*;

    fn resonus() -> Session {
        Session {
            token: 1,
            package: "com.juananzzz.resonus".into(),
            label: "Resonus".into(),
            title: "Waited All Night".into(),
            artist: "Jamie xx".into(),
            duration: 208_334,
            media_id: "m1".into(),
            ..Default::default()
        }
    }

    fn output(id: i32, kind: i32, address: &str, name: &str) -> Output {
        Output {
            id,
            kind,
            address: address.into(),
            name: name.into(),
        }
    }

    fn audio(volume: i32, max: i32, outputs: Vec<Output>) -> Audio {
        Audio {
            volume,
            max,
            outputs,
            ..Default::default()
        }
    }

    // What the stock plugin's builders write (`SMediaMessageHead`, `SMedia*Data.toJSON`).

    #[test]
    fn a_volume_is_written_as_the_stock_plugin_writes_it() {
        let headset = audio(4, 15, vec![output(3, 3, "", "Headset")]);
        assert_eq!(
            String::from_utf8(encode("volume", "3", "23e5c93d", &volume(Some(&resonus()), "1.9.4", &headset))).unwrap(),
            concat!(
                r#"{"msgId":"volume","msgType":"3","result":"0","reason":"0","deviceId":"23e5c93d","data":{"#,
                r#""appId":"com.juananzzz.resonus","appTitle":"Resonus","appVersion":"1.9.4","playbackType":"1","volume":"4","#,
                r#""headsetConnected":"1","btOutput":"0","maxVolume":"15","warningVolume":"10","dndModeOn":"0","muteAllSoundsOn":"0"}}"#
            )
        );
        let mut quiet = audio(10, 25, Vec::new());
        quiet.dnd_blocks_media = true;
        assert_eq!(
            volume(None, "", &quiet).to_string(),
            concat!(
                r#"{"playbackType":"1","volume":"6","headsetConnected":"0","btOutput":"0","maxVolume":"15","#,
                r#""warningVolume":"0","dndModeOn":"1","muteAllSoundsOn":"0"}"#
            )
        );
    }

    #[test]
    fn a_missing_playback_state_is_the_empty_one_of_the_stock_plugin() {
        assert_eq!(
            playback(None, "").to_string(),
            concat!(
                r#"{"appId":"","appTitle":"","appVersion":"","queueItemId":"-1","state":"0","position":"0","actions":"0","#,
                r#""speed":"1.0","reserveSlotPrev":"0","reserveSlotNext":"0","customActions":[]}"#
            )
        );
    }

    #[test]
    fn a_playback_state_carries_its_custom_actions_with_an_icon_member() {
        let session = Session {
            state: STATE_PLAYING,
            position: 33277,
            actions: 950,
            speed: 0.0,
            queue_id: 12,
            reserve_previous: true,
            custom: vec![CustomAction {
                name: "Skip Next".into(),
                action: "expo.modules.audio.action.SKIP_NEXT".into(),
                show_on_wear: Some(true),
            }],
            ..resonus()
        };
        assert_eq!(
            playback(Some(&session), "1.9.4").to_string(),
            concat!(
                r#"{"appId":"com.juananzzz.resonus","appTitle":"Resonus","appVersion":"1.9.4","queueItemId":"12","state":"3","#,
                r#""position":"33277","actions":"950","speed":"0.0","reserveSlotPrev":"1","reserveSlotNext":"0","customActions":["#,
                r#"{"index":"0","name":"Skip Next","action":"expo.modules.audio.action.SKIP_NEXT","showOnWear":"1","iconId":"0","icon":""}]}"#
            )
        );
    }

    #[test]
    fn a_track_and_a_queue_name_their_app_and_items() {
        let mut session = Session {
            art: "/9g=".into(),
            ..resonus()
        };
        assert_eq!(
            track(Some(&session), "1.9.4").to_string(),
            concat!(
                r#"{"appId":"com.juananzzz.resonus","appTitle":"Resonus","appVersion":"1.9.4","mediaId":"m1","#,
                r#""title":"Waited All Night","artist":"Jamie xx","album":"","duration":"208334","albumArt":"/9g="}"#
            )
        );
        let bare = track(Some(&Session::default()), "");
        assert_eq!((&bare["duration"], &bare["albumArt"]), (&json!("0"), &json!("")));

        let item = |id, media: &str, title: &str, subtitle: &str| QueueItem {
            id,
            media_id: media.into(),
            title: title.into(),
            subtitle: subtitle.into(),
            ..Default::default()
        };
        session.queue = vec![item(12, "m1", "Waited All Night", ""), item(13, "m2", "Loud Places", "Jamie xx")];
        assert_eq!(
            queue(Some(&session), "1.9.4").to_string(),
            concat!(
                r#"{"appId":"com.juananzzz.resonus","appTitle":"Resonus","appVersion":"1.9.4","queueTitle":"","queueCount":"2","queue":["#,
                r#"{"queueItemId":"12","mediaId":"m1","title":"Waited All Night","subtitle":"","description":"","mediaUri":""},"#,
                r#"{"queueItemId":"13","mediaId":"m2","title":"Loud Places","subtitle":"Jamie xx","description":"","mediaUri":""}]}"#
            )
        );
    }

    #[test]
    fn outputs_are_numbers_and_booleans_as_the_stock_plugin_puts_them() {
        let speaker = output(2, 2, "", "Pixel 10a Speaker");
        let earpiece = output(1, 1, "", "Pixel 10a");
        let mut state = audio(4, 25, vec![earpiece, speaker]);
        assert_eq!(
            outputs(&state).to_string(),
            concat!(
                r#"{"audioOutputs":[{"id":2,"type":2,"address":"","isActive":true,"productName":"Pixel 10a Speaker","#,
                r#""isAudioOutputConnected":true,"bluetoothDeviceBatteryLevel":-1}]}"#
            )
        );
        state.outputs.push(output(9, 8, "AA:BB:CC:DD:EE:FF", "Pixel Buds"));
        let list = outputs(&state);
        assert_eq!(list["audioOutputs"][0]["isActive"], false);
        assert_eq!(list["audioOutputs"][1]["isActive"], true);
        assert_eq!(volume(None, "", &state)["btOutput"], "1");
    }

    #[test]
    fn strings_are_escaped_as_the_kotlin_writer_did() {
        assert_eq!(json!("\" \\ \n \t \u{7} é 😀 /").to_string(), r#""\" \\ \n \t \u0007 é 😀 /""#);
    }

    #[test]
    fn a_message_is_read_with_its_header_and_data() {
        let message = decode(
            br#"{"msgId":"control_volume","msgType":"1","deviceId":"73be8fe4","data":{"appId":"","command":"0","value":"12","n":8,"f":0.5,"big":4294967296}}"#,
        )
        .unwrap();
        assert_eq!(
            (message.id.as_str(), message.kind.as_str(), message.device.as_str()),
            ("control_volume", "1", "73be8fe4")
        );
        assert_eq!(text(&message.data, "command"), "0");
        // A number where a string was expected, and the reverse.
        assert_eq!((int(&message.data, "value"), int(&message.data, "n")), (Some(12), Some(8)));
        assert_eq!(
            [int(&message.data, "f"), int(&message.data, "big"), int(&message.data, "missing")],
            [None; 3]
        );
        assert!(decode(br#"{"msgId":"volume","msgType":"0","deviceId":"73be8fe4"}"#)
            .unwrap()
            .data
            .is_empty());
    }

    #[test]
    fn a_message_without_its_id_type_or_node_is_dropped() {
        for text in [
            r#"{"msgType":"1","deviceId":"73be8fe4","data":{}}"#,
            r#"{"msgId":"volume","deviceId":"73be8fe4","data":{}}"#,
            r#"{"msgId":"volume","msgType":"0","data":{}}"#,
            r#"{"msgId":"volume","msgType":"0","deviceId":"73be8fe4"} x"#,
            "not json",
            "[]",
            "",
        ] {
            assert!(decode(text.as_bytes()).is_none(), "{text}");
        }
        assert!(decode("[".repeat(100_000).as_bytes()).is_none());
    }

    // The conversation, with the requests the watch sent on 2026-11-29 (its log of 17:05).

    struct Talk {
        rig: Rig,
        now: Arc<AtomicU64>,
    }

    impl Talk {
        /// Resonus paused on a phone with 15 volume steps at 7.
        fn new() -> Self {
            let mut rig = Rig::new();
            let mut session = Session {
                state: STATE_PAUSED,
                position: 33277,
                actions: 950,
                queue_id: 12,
                ..resonus()
            };
            session.queue = vec![QueueItem {
                id: 12,
                title: "Waited All Night".into(),
                ..Default::default()
            }];
            rig.phone.set_sessions(vec![session]);
            let now = Arc::new(AtomicU64::new(1_000_000));
            let clock = now.clone();
            rig.media.legacy.clock = Box::new(move || clock.load(Ordering::SeqCst));
            Self { rig, now }
        }
        fn say(&self, id: &str, kind: &str, data: &str) {
            let json = format!(r#"{{"msgId":"{id}","msgType":"{kind}","deviceId":"{WATCH}","data":{data}}}"#);
            self.say_raw(id, &json);
        }
        fn say_raw(&self, id: &str, json: &str) {
            assert!(self
                .rig
                .media
                .on_rpc(&self.rig.conn(), &rpc(&format!("{ROOT}{id}"), json.as_bytes())));
        }
        fn wake(&self, state: &str, request: &str) {
            self.say(
                "request_data",
                "4",
                &format!(r#"{{"request":{request},"timeOut":"60000","watchState":"{state}"}}"#),
            );
        }
        fn wake_on(&self) {
            self.wake("on", r#"["volume","audio_output","oneui_version"]"#);
        }
        fn push_volume(&self) {
            self.rig.media.audio_changed(&self.rig.conn(), false);
        }
        /// The messages sent since the last look, as id, type and data.
        fn heard(&self) -> Vec<(String, String, Value)> {
            let rpcs = self.rig.watch.rpcs();
            self.rig.watch.clear();
            rpcs.iter()
                .map(|request| {
                    assert_eq!(request.package_name, apps::plugin().package_name);
                    assert_eq!(request.target_node_id.as_deref(), Some(WATCH));
                    let message = decode(request.raw_data.as_deref().unwrap()).unwrap();
                    assert_eq!(request.path.as_deref(), Some(format!("{ROOT}{}", message.id).as_str()));
                    assert_eq!(message.device, PHONE, "this phone is the device that answers");
                    (message.id, message.kind, Value::Object(message.data))
                })
                .collect()
        }
        fn hear(&self, id: &str, kind: &str) -> Value {
            let mut heard = self.heard();
            assert_eq!(heard.len(), 1, "one message");
            let (got, got_kind, data) = heard.remove(0);
            assert_eq!((got.as_str(), got_kind.as_str()), (id, kind));
            data
        }
        fn silent(&self) {
            assert_eq!(self.heard(), []);
        }
    }

    #[test]
    fn the_watch_waking_gets_the_volume_and_is_pushed_to_while_it_is_on() {
        let talk = Talk::new();
        talk.wake_on();
        let volume = talk.hear("volume", RESPONSE);
        assert_eq!((&volume["volume"], &volume["maxVolume"]), (&json!("7"), &json!("15")));
        assert_eq!(
            (&volume["appId"], &volume["appVersion"]),
            (&json!("com.juananzzz.resonus"), &json!("1.9.4"))
        );
        assert_eq!(
            talk.rig.last_line(),
            "The watch is on for 60000 ms and asks for volume, audio_output, oneui_version"
        );

        talk.rig.phone.set_volume_now(9);
        talk.push_volume();
        assert_eq!(talk.hear("volume", NOTIFY)["volume"], "9");
        // The phone announces one volume change more than once.
        talk.push_volume();
        talk.silent();
        talk.rig.phone.set_volume_now(11);
        talk.push_volume();
        talk.hear("volume", NOTIFY);
    }

    #[test]
    fn the_watch_is_on_only_for_as_long_as_it_said() {
        let talk = Talk::new();
        talk.wake_on();
        talk.hear("volume", RESPONSE);
        talk.now.fetch_add(20_000, Ordering::SeqCst);
        talk.wake_on();
        talk.silent();
        talk.now.fetch_add(59_000, Ordering::SeqCst);
        talk.push_volume();
        talk.hear("volume", NOTIFY);

        talk.now.fetch_add(2_000, Ordering::SeqCst);
        talk.rig.phone.set_volume_now(1);
        talk.push_volume();
        talk.silent();
    }

    #[test]
    fn a_watch_that_went_off_is_pushed_nothing_until_it_wakes() {
        let talk = Talk::new();
        talk.wake_on();
        talk.hear("volume", RESPONSE);
        talk.wake("off", "[]");
        talk.rig.media.audio_changed(&talk.rig.conn(), true);
        talk.silent();

        // To the always-on display counts as waking, and so does on from there. Staying on does not.
        talk.wake("aod", "[]");
        talk.hear("volume", RESPONSE);
        talk.wake("on", "[]");
        talk.hear("volume", RESPONSE);
        talk.wake("on", "[]");
        talk.silent();
    }

    #[test]
    fn nothing_is_pushed_that_the_watch_did_not_ask_for() {
        let talk = Talk::new();
        talk.wake("on", r#"["audio_output"]"#);
        talk.hear("volume", RESPONSE);
        talk.rig.media.audio_changed(&talk.rig.conn(), true);
        assert_eq!(talk.hear("audio_output", NOTIFY)["audioOutputs"].as_array().unwrap().len(), 1);
    }

    #[test]
    fn a_volume_command_runs_and_the_new_volume_follows() {
        let talk = Talk::new();
        talk.rig.phone.audio.lock().unwrap().max = 25;
        talk.say("control_volume", "1", r#"{"appId":"","command":"0","value":"12"}"#);
        assert_eq!(talk.hear("volume", NOTIFY)["volume"], "12", "the dial stays where the watch put it");
        assert_eq!(talk.rig.phone.calls(), ["volume 20"]);

        // The phone's own broadcast follows: the watch knows that volume.
        talk.wake_on();
        talk.hear("volume", RESPONSE);
        talk.push_volume();
        talk.silent();

        talk.rig.phone.refuse.store(true, Ordering::SeqCst);
        talk.say("control_volume", "1", r#"{"appId":"","command":"3","value":""}"#);
        talk.silent();
        assert_eq!(talk.rig.last_line(), "Volume command 3 0 from the watch: refused");
    }

    #[test]
    fn mute_and_unmute_give_the_volume_back() {
        let talk = Talk::new();
        for command in ["1", "2", "3"] {
            talk.say("control_volume", "1", &format!(r#"{{"command":"{command}"}}"#));
        }
        talk.rig.phone.set_volume_now(0);
        talk.say("control_volume", "1", r#"{"command":"4"}"#);
        assert_eq!(
            talk.rig.phone.calls(),
            ["adjust -1", "adjust 1", "mute true", "mute false", "volume 7"]
        );
        // Only once.
        talk.say("control_volume", "1", r#"{"command":"4"}"#);
        assert_eq!(talk.rig.phone.calls(), ["mute false"]);
        talk.heard();
        talk.say("control_volume", "1", r#"{"command":"9"}"#);
        talk.silent();
        assert!(talk.rig.phone.calls().is_empty());
    }

    #[test]
    fn the_outputs_are_sent_on_request_and_after_a_pick() {
        let talk = Talk::new();
        talk.say("audio_output", "4", r#"{"appId":""}"#);
        assert_eq!(talk.hear("audio_output", NOTIFY)["audioOutputs"][0]["type"], 2);
        talk.say(
            "audio_output",
            "1",
            r#"{"appId":"","audioDeviceType":8,"audioDeviceAddress":"AA:BB:CC:DD:EE:FF"}"#,
        );
        talk.hear("audio_output", NOTIFY);
        assert_eq!(talk.rig.last_line(), "Audio output 8 AA:BB:CC:DD:EE:FF from the watch: not changed");
    }

    #[test]
    fn gets_are_answered_for_the_shown_app_and_nothing_for_an_app_without_a_session() {
        let talk = Talk::new();
        talk.say("volume", "0", r#"{"appId":""}"#);
        assert_eq!(talk.hear("volume", RESPONSE)["volume"], "7");
        talk.say("oneui_version", "0", r#"{"appId":""}"#);
        assert_eq!(talk.hear("oneui_version", RESPONSE).to_string(), r#"{"oneUIVersion":""}"#);
        talk.say("mediametadata", "0", r#"{"appId":""}"#);
        assert_eq!(talk.hear("mediametadata", RESPONSE)["title"], "Waited All Night");
        talk.say("playbackstate", "0", r#"{"appId":""}"#);
        let playback = talk.hear("playbackstate", RESPONSE);
        assert_eq!((&playback["state"], &playback["position"]), (&json!("2"), &json!("33277")));
        talk.say("queue", "0", r#"{"appId":"com.juananzzz.resonus"}"#);
        assert_eq!(talk.hear("queue", RESPONSE)["queueCount"], "1");
        talk.say("media_app", "0", r#"{"appId":"com.juananzzz.resonus"}"#);
        assert_eq!(
            talk.hear("media_app", RESPONSE).to_string(),
            r#"{"appId":"com.juananzzz.resonus","appTitle":"Resonus","appVersion":"1.9.4","appIcon":"iVBORw0K"}"#
        );

        talk.say("media_app", "0", r#"{"appId":"org.example.other"}"#);
        talk.say("mediametadata", "0", r#"{"appId":"org.example.other"}"#);
        talk.silent();
        assert_eq!(
            talk.rig.last_line(),
            "No session of org.example.other: mediametadata is not answered"
        );
    }

    #[test]
    fn a_named_app_is_found_among_all_the_sessions() {
        let talk = Talk::new();
        talk.rig.phone.sessions.lock().unwrap().push(player_session());
        talk.say("mediametadata", "0", r#"{"appId":""}"#);
        assert_eq!(talk.hear("mediametadata", RESPONSE)["appId"], APP, "the one that plays");
        talk.say("mediametadata", "0", r#"{"appId":"com.juananzzz.resonus"}"#);
        assert_eq!(talk.hear("mediametadata", RESPONSE)["title"], "Waited All Night");
    }

    #[test]
    fn a_phone_without_a_session_answers_empty_values() {
        let talk = Talk::new();
        talk.rig.phone.set_sessions(Vec::new());
        talk.say("playbackstate", "0", r#"{"appId":""}"#);
        let playback = talk.hear("playbackstate", RESPONSE);
        assert_eq!((&playback["state"], &playback["appId"]), (&json!("0"), &json!("")));
        talk.say("queue", "0", "{}");
        assert_eq!(talk.hear("queue", RESPONSE)["queueCount"], "0");
        talk.say("remote_control", "1", r#"{"appId":"","keyCode":"126"}"#);
        assert_eq!(talk.hear("app_response", RESPONSE).to_string(), r#"{"appId":"","response":"0"}"#);
        assert_eq!(
            talk.rig.last_line(),
            "Media key 126 for the active app from the watch: no session took it"
        );
    }

    #[test]
    fn resume_sends_the_key_and_the_answer_that_lets_the_watch_go_on() {
        let talk = Talk::new();
        talk.wake_on();
        talk.hear("volume", RESPONSE);
        talk.say(
            "remote_control",
            "1",
            r#"{"appId":"com.juananzzz.resonus","keyCode":"126","extra":""}"#,
        );
        let heard = talk.heard();
        assert_eq!((heard[0].0.as_str(), heard[0].1.as_str()), ("app_response", RESPONSE));
        assert_eq!(heard[0].2.to_string(), r#"{"appId":"com.juananzzz.resonus","response":"0"}"#);
        assert_eq!((heard[1].0.as_str(), heard[1].1.as_str(), heard.len()), ("volume", NOTIFY, 2));

        // An action bit instead of a key: 32 is next. It is not answered.
        talk.say("remote_action", "1", r#"{"appId":"","action":"32","extra":""}"#);
        talk.silent();
        talk.say("remote_action", "1", r#"{"appId":"","action":"3"}"#);
        assert_eq!(talk.rig.phone.calls(), ["1 key 126", "1 key 87"]);
    }

    #[test]
    fn a_custom_action_runs_by_its_id_or_its_index() {
        let talk = Talk::new();
        let custom = |id: &str| CustomAction {
            action: id.into(),
            ..Default::default()
        };
        talk.rig.phone.sessions.lock().unwrap()[0].custom = vec![custom("back"), custom("like")];
        talk.say(
            "custom_action",
            "1",
            r#"{"appId":"com.juananzzz.resonus","index":"0","action":"like"}"#,
        );
        talk.say("custom_action", "1", r#"{"appId":"","index":"0","action":"gone"}"#);
        talk.say("custom_action", "1", r#"{"appId":"","index":"7","action":"gone"}"#);
        assert_eq!(talk.rig.phone.calls(), ["1 custom like", "1 custom back"]);
        assert_eq!(
            talk.rig.last_line(),
            "Custom action gone for the active app from the watch: not run"
        );
        talk.silent();
    }

    #[test]
    fn an_off_control_answers_nothing_and_runs_nothing() {
        let talk = Talk::new();
        talk.rig.enabled.store(false, Ordering::SeqCst);
        talk.wake_on();
        talk.say("control_volume", "1", r#"{"command":"0","value":"12"}"#);
        talk.rig.media.audio_changed(&talk.rig.conn(), true);
        talk.silent();
        assert!(talk.rig.phone.calls().is_empty());
    }

    #[test]
    fn messages_the_stock_plugin_drops_are_dropped() {
        let talk = Talk::new();
        talk.say("volume", "3", "{}");
        talk.say_raw("request_data", "not json");
        talk.say_raw("volume", r#"{"msgId":"volume","msgType":"0","data":{}}"#);
        talk.say("block_list", "0", r#"{"version":"1"}"#);
        talk.silent();
        assert_eq!(
            *talk.rig.lines.lock().unwrap(),
            [
                "Ignoring /w_apps_media_controller/request_data: not a media control message",
                "Ignoring /w_apps_media_controller/volume: not a media control message",
                "Ignoring block_list from the watch: not handled",
            ]
        );
    }

    #[test]
    fn after_a_disconnect_nothing_is_pushed() {
        let talk = Talk::new();
        talk.wake_on();
        talk.hear("volume", RESPONSE);
        talk.rig.media.on_disconnected(&talk.rig.conn());
        talk.push_volume();
        talk.silent();
    }
}
