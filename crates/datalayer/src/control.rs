//! What the phone asks of the watch: another face, a changed setting, a ring to find it, its battery.
//!
//! The requests are those of the stock plugin 2.2.13, and the answers those of the watch's own services.
//! Record with the sources of each: docs/samsung/watch-control.md.

use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::Arc;

use openbridge_transport::proto::{DataBundle, Request, SetDataItem};
use openbridge_transport::{apps, Closed, Conn, Listener};
use prost::Message;
use serde_json::{json, Value};

use crate::bundle::{Read, Writer};
use crate::companion::{Capability, Profile};
use crate::watchinfo::{Int, SettingForm, Text};
use crate::{Clock, SeqIds};

pub const BATTERY_REQUEST: &str = "/batterystate/rpc/batterystate_request";
pub const CHANGE_FACE: &str = "/favorites/rpc/change_active_watch_face";
pub const ADD_FACE: &str = "/favorites/rpc/add_favorite";
pub const REMOVE_FACE: &str = "/favorites/rpc/remove_favorite";
pub const FACE_ANSWER: &str = "/favorites/rpc/favorites_operation_response";
pub const FIND_WATCH: &str = "/w_apps_find_my_watch";
pub const OPEN: &str = "/remote_intent/rpc";
const OPENED: &str = "/remote_intent/result";
const GALAXY_STORE: &str = "com.sec.android.app.samsungapps";

const CALLBACK: &str = "com.google.android.clockwork.actions.RpcWithCallback";

/// The watch rings this long by itself (`ALERT_TIME_DEFAULT_VALUE` of the plugin).
pub const RING_SECONDS: u64 = 180;

/// Tells the watch that this phone hears what its finder answers.
pub fn profile() -> Profile {
    Profile {
        capabilities: vec![Capability {
            app: apps::plugin(),
            name: "w_apps_find_my_watch/find_my_watch_for_mobile".into(),
        }],
        trust: Vec::new(),
    }
}

/// What the watch says to a request.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Answer {
    /// The request with this number: done, or why not.
    Face(i32, Result<(), &'static str>),
    /// The watch rings, or says why it does not.
    Ringing(Result<(), &'static str>),
    /// It stopped: the user found it, or the time was over.
    RingEnded,
    /// The store opened on the watch, or not.
    Opened(bool),
}

#[derive(Clone, PartialEq, Message)]
struct FavoriteRequest {
    #[prost(message, optional, tag = "1")]
    request: Option<Int>,
    #[prost(message, optional, tag = "2")]
    favorite: Option<Int>,
}

#[derive(Clone, PartialEq, Message)]
struct AddRequest {
    #[prost(message, optional, tag = "1")]
    request: Option<Int>,
    #[prost(message, optional, tag = "2")]
    component: Option<Text>,
}

#[derive(Clone, PartialEq, Message)]
struct FaceAnswer {
    #[prost(message, optional, tag = "1")]
    request: Option<Int>,
    #[prost(int32, tag = "2")]
    status: i32,
}

pub struct WatchControl {
    next: AtomicI32,
    seq_ids: SeqIds,
    clock: Clock,
    heard: Box<dyn Fn(Answer) + Send + Sync>,
}

impl WatchControl {
    /// `heard` runs on the connection's reader thread.
    pub fn new(seq_ids: SeqIds, clock: Clock, heard: impl Fn(Answer) + Send + Sync + 'static) -> Arc<Self> {
        Arc::new(Self {
            next: AtomicI32::new(1),
            seq_ids,
            clock,
            heard: Box::new(heard),
        })
    }

    fn number(&self) -> Int {
        Int {
            value: self.next.fetch_add(1, Ordering::Relaxed),
        }
    }

    /// The watch answers by writing its battery item again.
    pub fn ask_battery(&self, conn: &Conn) -> Result<(), Closed> {
        conn.send_rpc(BATTERY_REQUEST, &[], &apps::plugin(), None).map(drop)
    }

    /// Shows a favorite. Returns the number of the request, which the answer repeats.
    pub fn change_face(&self, conn: &Conn, favorite: i32) -> Result<i32, Closed> {
        self.favorite(conn, CHANGE_FACE, favorite)
    }

    /// Removes a favorite that the watch does not show now: for that one the watch wants a replacement.
    pub fn remove_face(&self, conn: &Conn, favorite: i32) -> Result<i32, Closed> {
        self.favorite(conn, REMOVE_FACE, favorite)
    }

    fn favorite(&self, conn: &Conn, path: &str, favorite: i32) -> Result<i32, Closed> {
        let request = self.number();
        let body = FavoriteRequest {
            request: Some(request),
            favorite: Some(Int { value: favorite }),
        };
        conn.send_rpc(path, &body.encode_to_vec(), &apps::plugin(), None)?;
        Ok(request.value)
    }

    /// Makes an installed face a favorite.
    pub fn add_face(&self, conn: &Conn, component: &str) -> Result<i32, Closed> {
        let request = self.number();
        let body = AddRequest {
            request: Some(request),
            component: Some(Text { value: component.into() }),
        };
        conn.send_rpc(ADD_FACE, &body.encode_to_vec(), &apps::plugin(), None)?;
        Ok(request.value)
    }

    pub fn ring(&self, conn: &Conn, on: bool) -> Result<(), Closed> {
        let id = if on { "fmw-startalert-req" } else { "fmw-stopalert-req" };
        self.finder(conn, &json!({ "msg_id": id }))
    }

    fn finder(&self, conn: &Conn, body: &Value) -> Result<(), Closed> {
        conn.send_rpc(FIND_WATCH, body.to_string().as_bytes(), &apps::plugin(), None)
            .map(drop)
    }

    /// Opens the Galaxy Store on the watch, as a tap on its icon does. The start mode 0 is a plain
    /// `startActivity`. The mode of the stock phone, 4, reads the scheme of a link that this has not.
    pub fn open_store(&self, conn: &Conn) -> Result<(), Closed> {
        let body = Writer::new()
            .string("action", "android.intent.action.MAIN")
            .bundle(
                "activity_options",
                Writer::new().boolean("activity_options_wake_phone", true).build(),
            )
            .strings("categories", vec!["android.intent.category.LAUNCHER".into()])
            .string("package_name", GALAXY_STORE)
            .int("start_mode", 0);
        conn.send_rpc(OPEN, &body.encode(), &apps::plugin(), None).map(drop)
    }

    /// Writes a setting in the watch's own item, as the stock phone does.
    pub fn set(&self, conn: &Conn, path: &str, form: &SettingForm, value: &Value) -> Result<(), Closed> {
        let (node, now) = (conn.local_node_id(), (self.clock)());
        let Some(data) = setting(form, value, now) else { return Ok(()) };
        let owner = apps::plugin();
        conn.send_data_item(SetDataItem {
            package_name: owner.package_name,
            signature_digest: owner.signature_digest,
            uri: Some(format!("wear://{}{path}", conn.peer_node_id().unwrap_or_default())),
            data: Some(data),
            seq_id: Some((self.seq_ids)(&node, conn.advertised_seq_id(&node))),
            deleted: Some(false),
            source: Some(node),
            last_modified: Some(now),
            ..Default::default()
        })
    }
}

/// The bytes of a setting. The stock phone sorts the members by name.
fn setting(form: &SettingForm, value: &Value, now: i64) -> Option<Vec<u8>> {
    let key = form.key.as_str();
    let value = match value {
        Value::Bool(on) => Writer::new().boolean(key, *on),
        Value::Number(n) => Writer::new().int(key, i32::try_from(n.as_i64()?).ok()?),
        Value::String(text) => Writer::new().string(key, text.as_str()),
        _ => return None,
    };
    let rest = Writer::new()
        .string("from", "phone")
        .string("key", key)
        .long("time", now)
        .int("type", form.kind);
    let mut field = value.build().field;
    field.extend(rest.build().field);
    field.sort_by(|a, b| a.name.cmp(&b.name));
    Some(DataBundle { field }.encode_to_vec())
}

impl Listener for WatchControl {
    fn on_rpc(&self, conn: &Conn, request: &Request) -> bool {
        match request.path() {
            FACE_ANSWER => {
                let Ok(answer) = FaceAnswer::decode(request.raw_data()) else {
                    return true;
                };
                let result = match answer.status {
                    0 => Ok(()),
                    3 => Err("This face can be a favorite only once"),
                    _ => Err("The watch refused"),
                };
                (self.heard)(Answer::Face(answer.request.unwrap_or_default().value, result));
                true
            }
            OPENED => {
                let result = DataBundle::decode(request.raw_data())
                    .ok()
                    .and_then(|b| b.bundle(&format!("{CALLBACK}.result")));
                if let Some(result) = result {
                    (self.heard)(Answer::Opened(result.boolean(&format!("{CALLBACK}.successful")).unwrap_or(false)));
                }
                true
            }
            FIND_WATCH => {
                let body: Value = serde_json::from_slice(request.raw_data()).unwrap_or_default();
                match body["msg_id"].as_str() {
                    Some("fmw-startalert-rsp") if body["result"] == json!(false) => {
                        let call = body["reason"] == json!("during_call");
                        let reason = if call {
                            "The watch is in a call"
                        } else {
                            "The watch cannot ring now"
                        };
                        (self.heard)(Answer::Ringing(Err(reason)));
                    }
                    Some("fmw-startalert-rsp") => (self.heard)(Answer::Ringing(Ok(()))),
                    Some("fmw-stopalert-rsp") => (self.heard)(Answer::RingEnded),
                    Some("fmw-finishalert-req") => {
                        // A closed link has no use for the receipt.
                        let _ = self.finder(conn, &json!({"msg_id": "fmw-finishalert-rsp", "result": true}));
                        (self.heard)(Answer::RingEnded);
                    }
                    _ => {}
                }
                true
            }
            _ => false,
        }
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Mutex;

    use openbridge_transport::testkit::{rpc, FakeConnection, PHONE, WATCH};
    use openbridge_transport::MemoryStore;

    use super::*;
    use crate::testing::{hex, seq_ids};

    const NOW: i64 = 1_795_801_387_025;

    fn control() -> (Arc<WatchControl>, Arc<Mutex<Vec<Answer>>>) {
        let heard: Arc<Mutex<Vec<Answer>>> = Arc::default();
        let sink = heard.clone();
        let ids = seq_ids(Arc::new(MemoryStore::default()));
        let control = WatchControl::new(ids, Arc::new(|| NOW), move |a| sink.lock().unwrap().push(a));
        (control, heard)
    }

    /// Packet 2711 of captures/2026-11-27_stock-transfer: the S21 writes "Sync Do not disturb".
    #[test]
    fn a_setting_is_byte_identical_to_the_stock_phone() {
        const S21: &str = "0a1a0a10626f6f6c65616e4973436865636b656412060808120240000a130a0466726f6d120b08021207120570686f6e650a1d0a036b65791216080212121210626f6f6c65616e4973436865636b65640a130a0474696d65120b080512072891a0eaf0a1340a0e0a04747970651206080612023000";
        let form = SettingForm {
            key: "booleanIsChecked".into(),
            kind: 0,
        };
        let time = {
            let bytes: Vec<u8> = (0..S21.len())
                .step_by(2)
                .map(|i| u8::from_str_radix(&S21[i..i + 2], 16).unwrap())
                .collect();
            DataBundle::decode(&bytes[..]).unwrap().long("time").unwrap()
        };
        assert_eq!(hex(&setting(&form, &json!(false), time).unwrap()), S21);

        let (control, _) = control();
        let conn = FakeConnection::new();
        let path = "/w_module_sec_watch_setting/phone/dnd/sync_do_not_disturb/enabled";
        control.set(&conn.conn(), path, &form, &json!(true)).unwrap();
        let item = &conn.items()[0];
        assert_eq!(item.uri(), format!("wear://{WATCH}{path}"), "the item of the watch");
        assert_eq!((item.source(), item.seq_id()), (PHONE, 1), "with an id of this phone");
        assert_eq!(item.package_name(), "com.samsung.wearable.watch6plugin");
    }

    #[test]
    fn a_text_setting_keeps_the_order_of_the_names() {
        let form = SettingForm {
            key: "stringMode".into(),
            kind: 0,
        };
        let data = DataBundle::decode(&setting(&form, &json!("mute"), NOW).unwrap()[..]).unwrap();
        let names: Vec<_> = data.field.iter().map(|f| f.name()).collect();
        assert_eq!(names, ["from", "key", "stringMode", "time", "type"]);
        assert_eq!(setting(&form, &json!([1]), NOW), None);
    }

    #[test]
    fn the_faces_are_asked_for_by_number_and_the_answer_names_it() {
        let (control, heard) = control();
        let conn = FakeConnection::new();
        assert_eq!(control.change_face(&conn.conn(), 3), Ok(1));
        assert_eq!(control.add_face(&conn.conn(), "a.b/a.b.C"), Ok(2));
        assert_eq!(control.remove_face(&conn.conn(), 4), Ok(3));
        let sent: Vec<_> = conn.rpcs().iter().map(|r| (r.path().to_string(), hex(r.raw_data()))).collect();
        assert_eq!(
            sent,
            [
                (CHANGE_FACE.to_string(), "0a02080112020803".to_string()),
                (ADD_FACE.to_string(), "0a020802120b0a09612e622f612e622e43".to_string()),
                (REMOVE_FACE.to_string(), "0a02080312020804".to_string()),
            ]
        );
        // Success is the default value, which protobuf leaves out.
        for body in [&[0x0a, 2, 8, 1][..], &[0x0a, 2, 8, 2, 0x10, 3], &[0x0a, 2, 8, 3, 0x10, 1]] {
            assert!(control.on_rpc(&conn.conn(), &rpc(FACE_ANSWER, body)));
        }
        assert_eq!(
            heard.lock().unwrap()[..],
            [
                Answer::Face(1, Ok(())),
                Answer::Face(2, Err("This face can be a favorite only once")),
                Answer::Face(3, Err("The watch refused")),
            ]
        );
        conn.close();
        assert_eq!(control.change_face(&conn.conn(), 3), Err(Closed));
    }

    #[test]
    fn the_store_opens_on_the_watch() {
        let (control, heard) = control();
        let conn = FakeConnection::new();
        control.open_store(&conn.conn()).unwrap();
        let sent = DataBundle::decode(conn.rpcs()[0].raw_data()).unwrap();
        assert_eq!((sent.string("package_name"), sent.int("start_mode")), (Some(GALAXY_STORE), Some(0)));
        assert_eq!(sent.string("uri_data"), None);
        for successful in [true, false] {
            let result = Writer::new().boolean(&format!("{CALLBACK}.successful"), successful);
            let body = Writer::new().bundle(&format!("{CALLBACK}.result"), result.build()).encode();
            assert!(control.on_rpc(&conn.conn(), &rpc(OPENED, &body)));
        }
        assert_eq!(heard.lock().unwrap()[..], [Answer::Opened(true), Answer::Opened(false)]);
    }

    #[test]
    fn the_watch_rings_until_it_is_found() {
        let (control, heard) = control();
        let conn = FakeConnection::new();
        control.ring(&conn.conn(), true).unwrap();
        control.ring(&conn.conn(), false).unwrap();
        for body in [
            r#"{"msg_id":"fmw-startalert-rsp","result":true,"reason":"unknown"}"#,
            r#"{"msg_id":"fmw-startalert-rsp","result":false,"reason":"during_call"}"#,
            r#"{"msg_id":"fmw-finishalert-req","type":"found_device"}"#,
            r#"{"msg_id":"fmw-lockdevice-rsp"}"#,
        ] {
            assert!(control.on_rpc(&conn.conn(), &rpc(FIND_WATCH, body.as_bytes())));
        }
        let sent: Vec<_> = conn
            .rpcs()
            .iter()
            .map(|r| String::from_utf8(r.raw_data().to_vec()).unwrap())
            .collect();
        assert_eq!(
            sent,
            [
                r#"{"msg_id":"fmw-startalert-req"}"#,
                r#"{"msg_id":"fmw-stopalert-req"}"#,
                r#"{"msg_id":"fmw-finishalert-rsp","result":true}"#,
            ]
        );
        assert_eq!(
            heard.lock().unwrap()[..],
            [
                Answer::Ringing(Ok(())),
                Answer::Ringing(Err("The watch is in a call")),
                Answer::RingEnded
            ]
        );
        assert!(!control.on_rpc(&conn.conn(), &rpc("/other", b"")));
    }
}
