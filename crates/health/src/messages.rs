//! The messages of Samsung Health's data sync, as the watch's app writes them.
//!
//! Every message is one JSON object as UTF-8 text. The same object travels in an RPC, in the
//! `data_payload_key` string of a data item, or in a channel. Evidence and field meanings:
//! docs/health/samsung-health-sync.md, section 3.

use std::io::{Read, Write};

use base64::alphabet::STANDARD as ALPHABET;
use base64::engine::general_purpose::STANDARD;
use base64::engine::{DecodePaddingMode, GeneralPurpose, GeneralPurposeConfig};
use base64::Engine;
use serde::Serialize;
use serde_json::{json, Map, Value};

/// The prefix of every path of the sync.
pub const PREFIX: &str = "/samsung_health/";
/// The capability JSON, both directions. A data item adds `/mobile_to_wearable`.
pub const PATH_CAPABILITY: &str = "/samsung_health/capability";
/// Every other message. An RPC or a channel adds `/<sequence>`.
pub const PATH_MESSAGE: &str = "/samsung_health/wearable_message";

/// The address the watch sends its sync messages from, and listens on (`y38.java:1638`).
pub const WATCH_ADDRESS: &str = "com.samsung.android.wear.shealth.wearable.syncmanager";
/// The address of this phone in the sync. The watch takes it from `sync_address.common_sync` of the
/// phone's capability.
pub const PHONE_ADDRESS: &str = "org.openbridge.shealth.sync";

pub const REQUEST_CAPABILITY: &str = "com.samsung.shealth.REQUEST_CAPABILITY";
pub const RESPONSE_CAPABILITY: &str = "com.samsung.shealth.RESPONSE_CAPABILITY";

pub const REQUEST: &str = "REQUEST";
pub const RESPONSE: &str = "RESPONSE";

/// Asks for a run. The watch sends it too, with its last sync time.
pub const REQUEST_DATA: &str = "REQUEST_DATA";
/// A chunk of rows. The answer `SUCCESS` makes the watch commit the chunk.
pub const SYNC_DATA: &str = "SYNC_DATA";
/// The analytics rows of the watch.
pub const LOG_DATA: &str = "LOG_DATA";
/// A request of the phone that makes the watch create its sync manager and answer.
pub const CHECK_STATUS: &str = "CHECK_STATUS";

/// The largest message, compressed body and inflated body accepted from a watch.
pub const MAX_BYTES: usize = 32 * 1024 * 1024;

/// The envelope version of the watch's app 7.1.4.001 (`gmf.java:21`).
const ENVELOPE_VERSION: f64 = 5.03;
/// The protocol version of the same app (`ry6.java:483`).
const PROTOCOL_VERSION: f64 = 4.51;

const GZIP_MAGIC: [u8; 2] = [0x1f, 0x8b];
const LENIENT: GeneralPurpose = GeneralPurpose::new(
    &ALPHABET,
    GeneralPurposeConfig::new()
        .with_decode_padding_mode(DecodePaddingMode::Indifferent)
        .with_decode_allow_trailing_bits(true),
);

/// One message. A text the wire does not have is empty.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Envelope {
    /// `REQUEST`, `RESPONSE` or `ERROR`.
    pub message: String,
    /// The tracker address of the sender.
    pub sender: String,
    /// The tracker address of the receiver: both sides dispatch by it.
    pub receiver: String,
    /// The number the answer repeats. -1 when the wire has none.
    pub sequence: i32,
    /// What the body is about, `DATA` for the data sync.
    pub kind: String,
    pub source_node: String,
    pub destination_node: String,
    /// The body, inflated when it was compressed on the wire.
    pub body: String,
}

impl Envelope {
    /// Reads a message. `None` when it is not a JSON object, or when its body is a gzip stream that is
    /// broken or over [`MAX_BYTES`].
    pub fn decode(bytes: &[u8]) -> Option<Self> {
        let fields: Map<String, Value> = serde_json::from_slice(bytes).ok()?;
        let text = |name| text(&fields, name).unwrap_or_default().to_owned();
        let wire = text("body");
        Some(Self {
            message: text("message"),
            sender: text("sender"),
            receiver: text("receiver"),
            sequence: integer(&fields, "sequence_num").map_or(-1, |n| n as i32),
            kind: text("type"),
            source_node: text("source_node"),
            destination_node: text("destination_node"),
            body: match inflate(&wire) {
                Blob::Text(body) => body,
                Blob::NotGzip => wire,
                Blob::Broken => return None,
            },
        })
    }

    /// The text for the wire, with the body compressed and the fields in the watch's own order.
    pub fn text(&self) -> String {
        #[derive(Serialize)]
        struct Wire<'a> {
            message: &'a str,
            sender: &'a str,
            receiver: &'a str,
            version: f64,
            sequence_num: i32,
            r#type: &'a str,
            source_node: &'a str,
            destination_node: &'a str,
            body: String,
        }
        serde_json::to_string(&Wire {
            message: &self.message,
            sender: &self.sender,
            receiver: &self.receiver,
            version: ENVELOPE_VERSION,
            sequence_num: self.sequence,
            r#type: &self.kind,
            source_node: &self.source_node,
            destination_node: &self.destination_node,
            body: deflate(&self.body),
        })
        .expect("strings and numbers always serialize")
    }
}

/// What a text that may be gzip over Base64 holds.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Blob {
    Text(String),
    NotGzip,
    /// Gzip, but damaged or over [`MAX_BYTES`].
    Broken,
}

pub fn inflate(text: &str) -> Blob {
    if text.len() > MAX_BYTES * 2 {
        return Blob::Broken;
    }
    let symbols: Vec<u8> = text
        .bytes()
        .filter(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'/'))
        .collect();
    let Ok(gzip) = LENIENT.decode(symbols) else { return Blob::NotGzip };
    if !gzip.starts_with(&GZIP_MAGIC) {
        return Blob::NotGzip;
    }
    if gzip.len() > MAX_BYTES {
        return Blob::Broken;
    }
    let mut inflated = Vec::new();
    match flate2::read::MultiGzDecoder::new(&gzip[..])
        .take(MAX_BYTES as u64 + 1)
        .read_to_end(&mut inflated)
    {
        Ok(size) if size <= MAX_BYTES => Blob::Text(match String::from_utf8(inflated) {
            Ok(text) => text,
            Err(e) => String::from_utf8_lossy(e.as_bytes()).into_owned(),
        }),
        _ => Blob::Broken,
    }
}

/// Gzip, then Base64 without line breaks, as the watch does (`nwf.java:1100-1133`).
pub fn deflate(text: &str) -> String {
    let mut gzip = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
    let bytes = gzip
        .write_all(text.as_bytes())
        .and_then(|()| gzip.finish())
        .expect("a write to memory does not fail");
    STANDARD.encode(bytes)
}

/// The parsed body of a message of the data sync: an array whose elements each hold one thing under one
/// key. `message_info` and `device_info` hold an array with one object, and each data type an array of
/// its rows (`j49.java:1375-1385`).
#[derive(Clone, Debug, PartialEq)]
pub struct Body(Value);

impl Body {
    /// `None` when the text is not a JSON array.
    pub fn parse(text: &str) -> Option<Self> {
        serde_json::from_str(text).ok().filter(Value::is_array).map(Self)
    }

    fn elements(&self) -> impl Iterator<Item = &Map<String, Value>> {
        self.0.as_array().into_iter().flatten().filter_map(Value::as_object)
    }

    fn first(&self, name: &str) -> Option<&Map<String, Value>> {
        self.elements().find_map(|e| e.get(name))?.as_array()?.first()?.as_object()
    }

    /// Such as `SYNC_DATA`.
    pub fn action(&self) -> Option<&str> {
        text(self.first("message_info")?, "action")
    }

    /// The result an answer names, such as `SUCCESS`.
    pub fn result(&self) -> Option<&str> {
        text(self.first("message_info")?, "result")
    }

    pub fn last_sync_time(&self) -> Option<i64> {
        integer(self.first("device_info")?, "last_sync_time")
    }

    /// The chunk ends its run.
    pub fn is_last_chunk(&self) -> bool {
        self.first("device_info")
            .and_then(|d| d.get("is_last_chunk"))
            .and_then(Value::as_bool)
            .unwrap_or(false)
    }

    /// The data types of the chunk and their rows, empty ones included, in the order of the body.
    pub fn tables(&self) -> impl Iterator<Item = (&str, impl Iterator<Item = &Map<String, Value>>)> {
        self.elements().filter(|e| e.len() == 1).filter_map(|e| {
            let (name, rows) = e.iter().next()?;
            if name == "message_info" || name == "device_info" {
                return None;
            }
            Some((name.as_str(), rows.as_array()?.iter().filter_map(Value::as_object)))
        })
    }
}

/// The body of a request of this phone.
pub fn request_body(action: &str, model: &str, last_sync_time: i64) -> String {
    body(json!({ "action": action }), model, last_sync_time)
}

/// The body of an answer. `last_sync_time` is the one the watch sent.
pub fn answer_body(action: &str, model: &str, last_sync_time: i64) -> String {
    // `action` comes first: the watch's parser reads the first key of `message_info[0]` only
    // (`dr.java:138-147`).
    body(json!({ "action": action, "result": "SUCCESS" }), model, last_sync_time)
}

fn body(info: Value, model: &str, last_sync_time: i64) -> String {
    json!([
        { "device_info": [{
            "device": model,
            "device_type": 0,
            "version": PROTOCOL_VERSION,
            "last_sync_time": last_sync_time,
        }] },
        { "message_info": [info] },
    ])
    .to_string()
}

/// The capability JSON of this phone. `kind` is [`RESPONSE_CAPABILITY`], or [`REQUEST_CAPABILITY`] to get
/// the watch's.
///
/// The watch reads the identity of the node and `sync_address.common_sync`, the address it sends its sync
/// messages to (`v7c.java:884-916`, `y38.java:1646-1660`). Without the address it sends nothing. It keeps
/// the text by node and compares it on reconnect, so the text stays the same between connections. There is
/// no `temp_device_id`: with one the watch takes the connection id for the node (`v7c.java:901-905`).
/// `blob_compression` true keeps the blob columns as gzip over Base64 and cuts a run into chunks of 6 MB
/// instead of 40 MB.
pub fn phone_capability(node: &str, model: &str, kind: &str) -> String {
    json!({
        "capability_type": kind,
        "sender": "shealth",
        "receiver": "wearable",
        "data_sync_support": true,
        "protocol_version": PROTOCOL_VERSION,
        "model_name": model,
        "model_number": model,
        "device_id": node,
        "connection_id": node,
        "wearable_message": {
            "message_support": true,
            "message_version": ENVELOPE_VERSION,
            "message_compression": true,
            "message_compression_format": "gzip",
            "message_size": 6144,
        },
        "protocol_feature": { "sync_duration": 30, "wm_body_key": false, "blob_compression": true },
        "sync_address": { "common_sync": PHONE_ADDRESS },
    })
    .to_string()
}

/// What the watch's capability JSON says about it.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Capability {
    /// [`REQUEST_CAPABILITY`] or [`RESPONSE_CAPABILITY`].
    pub kind: String,
    /// Such as `SM-R960`.
    pub model_number: Option<String>,
    pub model_name: Option<String>,
    /// The version of the watch's Samsung Health.
    pub health_version: Option<String>,
}

impl Capability {
    pub fn decode(bytes: &[u8]) -> Option<Self> {
        let fields: Map<String, Value> = serde_json::from_slice(bytes).ok()?;
        let text = |name| text(&fields, name).map(str::to_owned);
        Some(Self {
            kind: text("capability_type").unwrap_or_default(),
            model_number: text("model_number"),
            model_name: text("model_name"),
            health_version: text("wearable_health_version"),
        })
    }
}

/// The path of a data item under [`PREFIX`], such as `wear://<node>/samsung_health/wearable_message`.
pub fn path_of_uri(uri: &str) -> Option<&str> {
    let rest = uri.strip_prefix("wear://")?;
    Some(&rest[rest.find('/')?..]).filter(|path| path.starts_with(PREFIX))
}

/// The path a message with this sequence travels on.
pub fn message_path(sequence: i32) -> String {
    format!("{PATH_MESSAGE}/{sequence}")
}

pub(crate) fn text<'a>(object: &'a Map<String, Value>, name: &str) -> Option<&'a str> {
    object.get(name)?.as_str()
}

pub(crate) fn number(object: &Map<String, Value>, name: &str) -> Option<f64> {
    object.get(name)?.as_f64().filter(|n| n.is_finite())
}

/// A number without its fraction.
pub(crate) fn integer(object: &Map<String, Value>, name: &str) -> Option<i64> {
    let value = object.get(name)?;
    value
        .as_i64()
        .or_else(|| value.as_f64().filter(|n| n.is_finite()).map(|n| n as i64))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_the_envelope_of_the_watch() {
        let text = r#"{"message":"REQUEST","sender":"wearable","receiver":"shealth","version":5.03,"sequence_num":7,"type":"com.samsung.shealth.sleep","source_node":"73be8fe4","destination_node":"shealth.phone","body":"{\"a\":1}","extra":"ignored"}"#;
        let envelope = Envelope::decode(text.as_bytes()).unwrap();
        assert_eq!(
            envelope,
            Envelope {
                message: "REQUEST".into(),
                sender: "wearable".into(),
                receiver: "shealth".into(),
                sequence: 7,
                kind: "com.samsung.shealth.sleep".into(),
                source_node: "73be8fe4".into(),
                destination_node: "shealth.phone".into(),
                body: r#"{"a":1}"#.into(),
            }
        );
    }

    #[test]
    fn a_body_that_is_not_json_stays_text() {
        let envelope = Envelope::decode(br#"{"message":"ERROR","body":"not json"}"#).unwrap();
        assert_eq!(envelope.body, "not json");
        assert_eq!(envelope.sequence, -1);
        assert_eq!(Body::parse(&envelope.body), None);
        // A body that is not a string is an empty one.
        assert_eq!(Envelope::decode(br#"{"body":5}"#).unwrap().body, "");
        assert_eq!(Envelope::decode(b"[1,2]"), None);
        assert_eq!(Envelope::decode(b"plain text"), None);
    }

    #[test]
    fn a_compressed_body_is_inflated() {
        let body = "x".repeat(5_000) + r#"{"type":"éà"}"#;
        let compressed = deflate(&body);
        assert!(!compressed.contains('\n'));
        assert_eq!(inflate(&compressed), Blob::Text(body.clone()));
        // Line breaks in the Base64 do not matter.
        let (a, b) = compressed.split_at(10);
        assert_eq!(inflate(&format!("{a}\r\n{b}\n")), Blob::Text(body.clone()));
        let message = json!({ "message": "NOTIFY", "body": compressed }).to_string();
        assert_eq!(Envelope::decode(message.as_bytes()).unwrap().body, body);
        assert_eq!(inflate(&deflate("")), Blob::Text(String::new()));
    }

    #[test]
    fn base64_that_is_not_gzip_stays_what_it_was() {
        let plain = STANDARD.encode("hello");
        assert_eq!(inflate(&plain), Blob::NotGzip);
        assert_eq!(inflate(""), Blob::NotGzip);
        assert_eq!(
            Envelope::decode(json!({ "body": plain }).to_string().as_bytes()).unwrap().body,
            plain
        );
    }

    #[test]
    fn a_damaged_or_oversized_body_is_rejected() {
        let oversized = deflate(&"x".repeat(MAX_BYTES + 1));
        assert_eq!(inflate(&oversized), Blob::Broken);
        assert_eq!(Envelope::decode(json!({ "body": oversized }).to_string().as_bytes()), None);
        let cut = &deflate(r#"[{"message_info":[{"action":"SYNC_DATA"}]}]"#)[..40];
        assert_eq!(inflate(cut), Blob::Broken);
    }

    #[test]
    fn the_check_status_message_of_the_protocol_document() {
        // docs/health/samsung-health-sync.md, section 3: the body and the whole message.
        let body = r#"[{"device_info":[{"device":"Pixel 10a","device_type":0,"version":4.51,"last_sync_time":0}]},{"message_info":[{"action":"CHECK_STATUS"}]}]"#;
        let head = r#"{"message":"REQUEST","sender":"org.openbridge.shealth.sync","receiver":"com.samsung.android.wear.shealth.wearable.syncmanager","version":5.03,"sequence_num":1,"type":"DATA","source_node":"PHONE","destination_node":"WATCH","body":""#;
        let documented = format!("{head}H4sIAAAAAAAC/4uuVkpJLctMTo3PzEvLV7KKhvGVrJQCMitScxQMDRKVdGCKSioLgDIGOkplqUXFmfl5SlYmeqaGOko5icUl8cWVecnxJZm5IBW1sbU61Uq5qcXFielIZicml4B1KTl7uDp7xweHOIaEBisBFccCADSklliJAAAA\"}}");

        let decoded = Envelope::decode(documented.as_bytes()).unwrap();
        assert_eq!(decoded.body, body);
        assert_eq!(request_body(CHECK_STATUS, "Pixel 10a", 0), body);
        let parsed = Body::parse(body).unwrap();
        assert_eq!(parsed.action(), Some(CHECK_STATUS));
        assert_eq!(parsed.last_sync_time(), Some(0));

        // This phone writes the same text up to the gzip bytes, which differ between encoders.
        let built = decoded.text();
        assert!(built.starts_with(head), "{built}");
        assert_eq!(Envelope::decode(built.as_bytes()).unwrap(), decoded);
    }

    #[test]
    fn the_answer_of_the_protocol_document() {
        let documented = r#"[{"device_info":[{"device":"Pixel 10a","device_type":0,"version":4.51,"last_sync_time":1796000000000}]},{"message_info":[{"action":"SYNC_DATA","result":"SUCCESS"}]}]"#;
        assert_eq!(answer_body(SYNC_DATA, "Pixel 10a", 1_796_000_000_000), documented);
        let body = Body::parse(documented).unwrap();
        assert_eq!(body.action(), Some(SYNC_DATA));
        assert_eq!(body.result(), Some("SUCCESS"));
        assert_eq!(body.last_sync_time(), Some(1_796_000_000_000));
        assert!(!body.is_last_chunk());
        assert_eq!(body.tables().count(), 0);
    }

    #[test]
    fn the_tables_of_a_chunk() {
        let body = Body::parse(
            r#"[{"message_info":[{"action":"SYNC_DATA"}]},
                {"device_info":[{"device":"SM-R960","last_sync_time":100,"is_last_chunk":true}]},
                {"heart":[{"datauuid":"a"},{"datauuid":"b"},7]},{"stress":[]},{"two":[],"keys":[]},{"odd":5}]"#,
        )
        .unwrap();
        let tables: Vec<_> = body.tables().map(|(name, rows)| (name, rows.count())).collect();
        assert_eq!(tables, [("heart", 2), ("stress", 0)]);
        assert!(body.is_last_chunk());
        assert_eq!(body.last_sync_time(), Some(100));
        assert_eq!(Body::parse("\"text\""), None);
        assert_eq!(Body::parse("{}"), None);
    }

    #[test]
    fn the_capability_of_this_phone() {
        assert_eq!(
            phone_capability("23e5c93d", "Pixel 10a", RESPONSE_CAPABILITY),
            concat!(
                r#"{"capability_type":"com.samsung.shealth.RESPONSE_CAPABILITY","sender":"shealth","receiver":"wearable","#,
                r#""data_sync_support":true,"protocol_version":4.51,"model_name":"Pixel 10a","model_number":"Pixel 10a","#,
                r#""device_id":"23e5c93d","connection_id":"23e5c93d","wearable_message":{"message_support":true,"#,
                r#""message_version":5.03,"message_compression":true,"message_compression_format":"gzip","message_size":6144},"#,
                r#""protocol_feature":{"sync_duration":30,"wm_body_key":false,"blob_compression":true},"#,
                r#""sync_address":{"common_sync":"org.openbridge.shealth.sync"}}"#,
            )
        );
    }

    #[test]
    fn the_capability_of_the_watch() {
        let watch = Capability::decode(br#"{"capability_type":"com.samsung.shealth.REQUEST_CAPABILITY","model_number":"SM-R960","model_name":"Galaxy Watch6 Classic","wearable_health_version":"7.1.4.001"}"#).unwrap();
        assert_eq!(watch.kind, REQUEST_CAPABILITY);
        assert_eq!(watch.model_number.as_deref(), Some("SM-R960"));
        assert_eq!(watch.model_name.as_deref(), Some("Galaxy Watch6 Classic"));
        assert_eq!(watch.health_version.as_deref(), Some("7.1.4.001"));
        assert_eq!(Capability::decode(b"[]"), None);
    }

    #[test]
    fn the_paths_of_data_items() {
        assert_eq!(path_of_uri("wear://73be8fe4/samsung_health/wearable_message"), Some(PATH_MESSAGE));
        assert_eq!(path_of_uri("wear://73be8fe4/samsung_health/"), Some(PREFIX));
        assert_eq!(path_of_uri("wear://73be8fe4/capabilities/com.sec.android.app.shealth/x"), None);
        assert_eq!(path_of_uri("wear://73be8fe4"), None);
        assert_eq!(path_of_uri("/samsung_health/wearable_message"), None);
        assert_eq!(message_path(10001), "/samsung_health/wearable_message/10001");
    }
}
