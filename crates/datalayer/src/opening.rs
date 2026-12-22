//! The messages the stock Galaxy Watch6 plugin sends when the connection is up, in its order (S21 capture
//! of 2026-11-27, packets 1748 to 1796; docs/samsung/companion-identity.md, section 8).
//!
//! They announce the phone. The watch keeps `deviceName` as the name of its phone, which is why a watch
//! that last saw a Galaxy S21 shows that name until this exchange. The rest are requests and feature
//! exchanges the watch's extension answers on its own.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use openbridge_transport::apps;
use openbridge_transport::proto::Connect;
use openbridge_transport::{Conn, Listener, LogFn, LogLevel};
use serde_json::json;

use crate::bundle::Writer;
use crate::{lock, Clock};

/// Plugin 2.2.13.26071051, the build of the S21 capture. The watch gates features on it.
pub const PLUGIN_VERSION: &str = "2.2.13.26071051";

/// Tells the watch's setup wizard that the phone is done, with an empty body. After a phone transfer the wizard
/// shows "Check your phone to complete setup" until this arrives, and ignores it in any other state. The
/// stock plugin sends it [`SETUP_COMPLETE_TIMES`] times, [`SETUP_COMPLETE_PAUSE`] apart: the wizard also
/// ignores one that arrives before the watch has finished the transfer on its side.
/// Record: docs/samsung/transfer-channel.md, section 5.0.
pub const SETUP_COMPLETE: &str = "/end_of_setup/rpc/companion_setup_complete";
pub const SETUP_COMPLETE_TIMES: u32 = 3;
pub const SETUP_COMPLETE_PAUSE: Duration = Duration::from_secs(10);

/// `Locale.getDefault()`. The watch switches to this locale when it differs from its own.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Locale {
    pub language: String,
    pub country: String,
    pub variant: String,
    pub script: String,
    /// The extension without its `u-` prefix, as in `va-posix`. The watch compares it that way.
    pub unicode_extension: String,
}

/// `TimeZone.getDefault()`, offsets and times in ms. The watch switches to this zone.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct TimeZone {
    pub id: String,
    pub raw_offset: i32,
    pub offset_now: i32,
    /// The stock plugin reads the offset after the next time change ten days ahead.
    pub offset_in_ten_days: i32,
    /// The next offset change, or `None` when the zone has none.
    pub next_transition: Option<i64>,
}

/// This phone as the messages describe it. The comments give what the phone of the capture sent.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Phone {
    /// The name the watch keeps for its phone. "Galaxy S21 5G".
    pub name: String,
    /// `Build.MODEL`. "SM-G991U1".
    pub model: String,
    /// `Build.BRAND`. "samsung".
    pub brand: String,
    /// `Build.VERSION.RELEASE`. "15".
    pub release: String,
    /// `Build.VERSION.SDK_INT`. 35, a string on the wire.
    pub sdk: i32,
    /// `Build.ID`.
    pub build_id: String,
    pub locale: Locale,
    pub time_zone: TimeZone,
    /// 70000. Inferred: 0 for a phone without One UI.
    pub one_ui_version: i32,
    /// "fr", the country of its SIM. Inferred: empty is accepted.
    pub sim_country: String,
}

/// The messages for `phone` in wire order, as (path, body). `watch` is the watch's node, `now` the clock
/// in ms, and `watch_address` its Bluetooth address, which it echoes as `deviceId` in its answers.
pub fn messages(phone: &Phone, watch: &str, now: i64, watch_address: &str) -> Vec<(&'static str, Vec<u8>)> {
    let (locale, zone) = (&phone.locale, &phone.time_zone);
    let feature = json!({
        "data": {
            "deviceBtName": watch_address,
            // Inferred: a fixed size. None of the decompiled watch apps reads these two.
            "screenWidth": "1080",
            "screenHeight": "2340",
            "deviceName": phone.name,
            "modelNumber": phone.model,
            "vender": phone.brand,
            "isTablet": "false",
            // Inferred: a phone without One UI has no sales code. The capture's phone sent "XAA".
            "csc": "",
            "locale": format!("{}_{}", locale.language, locale.country),
            "timezone": zone.id,
            "time": now.to_string(),
            "sepLiteDevice": "false",
        },
        "deviceId": watch,
        "msgId": "feature_exchange",
        "msgType": 2,
        "reason": 0,
        "result": 0,
    });
    let status = json!({
        "data": {
            "localeLanguage": locale.language,
            "localeRegion": locale.country,
            "localeVariant": locale.variant,
            "localeUnicodeExtension": locale.unicode_extension,
            "localeScript": locale.script,
            // File-based encryption.
            "fbeMode": true,
            "pluginVersion": PLUGIN_VERSION,
            "mcc": "",
            "mnc": "",
            "devicePlatform": "android",
            "devicePlatformVersion": phone.release,
            "oneUiVersion": phone.one_ui_version,
            "swVersion": phone.build_id,
            // A string: the watch stores each value by its JSON type.
            "SDKVersion": phone.sdk.to_string(),
            "timezone": zone.id,
            "time": now,
            "simCountry": phone.sim_country,
            // True makes the watch show a roaming popup.
            "roamingStatus": false,
        },
        "deviceId": watch,
        "msgId": "status_exchange",
        "msgType": 2,
        "reason": 0,
        "result": 0,
    });
    let time_zone = Writer::new()
        .int("settings.CURRENT_UTC_OFFSET", zone.offset_now)
        .int("settings.OFFSET_AFTER_TIME_CHANGE", zone.offset_in_ten_days)
        .long("settings.OFFSET_CALC_DATE", now)
        .int("settings.RAW_UTC_OFFSET", zone.raw_offset)
        .long("settings.TIME_CHANGE_DATE", zone.next_transition.unwrap_or(i64::MAX))
        .string("settings.TIME_ZONE", zone.id.as_str());
    let text = |json: &str| json.as_bytes().to_vec();
    vec![
        ("/settings/rpc", Writer::new().int("settings.COMMAND", 0).encode()),
        ("/timezone/rpc", time_zone.encode()),
        ("/wcs_extension/internal/feature", text(&feature.to_string())),
        (
            "/wcs_extension/quickaction/info",
            text(r#"{"msgId":"quick_settings","msgType":0,"data":{}}"#),
        ),
        (
            "/wcs_extension/internal/packages",
            text(r#"{"data":"","msgId":"wappslist","msgType":0}"#),
        ),
        (
            "/wcs_extension/internal/status",
            text(
                r#"{"data":{"isSupportLaunchAddQuickResponses":true,"maximumQuickResponsesItem":30},"msgId":"active_info","msgType":4,"reason":0,"result":0}"#,
            ),
        ),
        ("/wcs_extension/internal/status", text(&status.to_string())),
        (
            "/wcs_extension/internal/connection",
            text(r#"{"msgId":"set_device_activation","msgType":1,"data":{"enable":true}}"#),
        ),
        ("/wcs_extension/sysui/widget", text(r#"{"msgId":"addable_tile_info","msgType":0}"#)),
        (
            "/wcs_extension/sysui/notification/bridge",
            text(
                r#"{"msgId":"notification_feature_exchange","msgType":0,"data":{"version":"1.0.0","voip":true,"mutePending":true,"multiUser":true,"phoneActiveStatus":false}}"#,
            ),
        ),
        ("/battery/refresh", Writer::new().long("request_id", now).encode()),
        (
            "/wcs_extension/sysui/nowbar/settings",
            text(r#"{"msgId":"request_package_list_update","sender":"mobile","msgType":0,"data":{}}"#),
        ),
    ]
}

/// Sends the [`messages`] as the plugin, once per connection, when the handshake is complete.
pub struct OpeningMessages {
    phone: Box<dyn Fn() -> Result<Phone, String> + Send + Sync>,
    watch_address: Box<dyn Fn() -> Option<String> + Send + Sync>,
    enabled: Box<dyn Fn() -> bool + Send + Sync>,
    clock: Clock,
    log: LogFn,
    /// The last connection the messages went out on: the watch may repeat its `Connect`.
    sent: Mutex<Option<u64>>,
}

impl OpeningMessages {
    /// The closures are read for each connection, so a change of the settings applies on the next one.
    pub fn new(
        phone: impl Fn() -> Result<Phone, String> + Send + Sync + 'static,
        watch_address: impl Fn() -> Option<String> + Send + Sync + 'static,
        enabled: impl Fn() -> bool + Send + Sync + 'static,
        clock: Clock,
        log: LogFn,
    ) -> Arc<Self> {
        let (phone, watch_address, enabled) = (Box::new(phone), Box::new(watch_address), Box::new(enabled));
        Arc::new(Self {
            phone,
            watch_address,
            enabled,
            clock,
            log,
            sent: Mutex::default(),
        })
    }
}

impl Listener for OpeningMessages {
    fn on_handshake(&self, conn: &Conn, remote: &Connect) {
        if !(self.enabled)() || !conn.is_open() || *lock(&self.sent) == Some(conn.id()) {
            return;
        }
        let phone = match (self.phone)() {
            Ok(phone) => phone,
            Err(e) => return (self.log)(LogLevel::Error, &format!("Plugin handshake: not sent: {e}")),
        };
        *lock(&self.sent) = Some(conn.id());
        let watch = remote.id.clone().or_else(|| conn.peer_node_id()).unwrap_or_default();
        let address = (self.watch_address)().unwrap_or_default();
        for (path, body) in messages(&phone, &watch, (self.clock)(), &address) {
            if conn.send_rpc(path, &body, &apps::plugin(), None).is_err() {
                return;
            }
            (self.log)(LogLevel::Info, &format!("Plugin handshake: {path} ({} bytes)", body.len()));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bundle::Read;
    use crate::testing::{hex, log};
    use openbridge_transport::proto::DataBundle;
    use openbridge_transport::testkit::{FakeConnection, PHONE, WATCH};
    use prost::Message;

    const NOW: i64 = 1_795_800_000_000;
    const ADDRESS: &str = "AA:BB:CC:DD:EE:FF";
    const HOUR: i32 = 3_600_000;

    const PATHS: [&str; 12] = [
        "/settings/rpc",
        "/timezone/rpc",
        "/wcs_extension/internal/feature",
        "/wcs_extension/quickaction/info",
        "/wcs_extension/internal/packages",
        "/wcs_extension/internal/status",
        "/wcs_extension/internal/status",
        "/wcs_extension/internal/connection",
        "/wcs_extension/sysui/widget",
        "/wcs_extension/sysui/notification/bridge",
        "/battery/refresh",
        "/wcs_extension/sysui/nowbar/settings",
    ];

    // RPC bodies of the stock Galaxy S21 (captures/2026-11-27_stock-transfer, packets 1748 to 1796). They
    // hold settings keys, offsets, dates and public firmware versions only.
    const S21_SETTINGS: &str = "0a1a0a1073657474696e67732e434f4d4d414e441206080612023000";
    const S21_TIMEZONE: &str = "0a280a1b73657474696e67732e43555252454e545f5554435f4f46465345541209080612053080dddb010a2e0a2173657474696e67732e4f46465345545f41465445525f54494d455f4348414e47451209080612053080dddb010a280a1973657474696e67732e4f46465345545f43414c435f44415445120b0805120728c1f5e9f0a1340a240a1773657474696e67732e5241575f5554435f4f46465345541209080612053080dddb010a280a1973657474696e67732e54494d455f4348414e47455f44415445120b080512072880d596cdc8340a280a1273657474696e67732e54494d455f5a4f4e4512120802120e120c4575726f70652f5061726973";
    const S21_QUICKACTION: &str = "7b226d73674964223a22717569636b5f73657474696e6773222c226d736754797065223a302c2264617461223a7b7d7d";
    const S21_PACKAGES: &str = "7b2264617461223a22222c226d73674964223a2277617070736c697374222c226d736754797065223a307d";
    const S21_ACTIVE_INFO: &str = "7b2264617461223a7b226973537570706f72744c61756e6368416464517569636b526573706f6e736573223a747275652c226d6178696d756d517569636b526573706f6e7365734974656d223a33307d2c226d73674964223a226163746976655f696e666f222c226d736754797065223a342c22726561736f6e223a302c22726573756c74223a307d";
    const S21_STATUS_EXCHANGE: &str = "7b2264617461223a7b226c6f63616c654c616e6775616765223a22656e222c226c6f63616c65526567696f6e223a225553222c226c6f63616c6556617269616e74223a22222c226c6f63616c65556e69636f6465457874656e73696f6e223a22222c226c6f63616c65536372697074223a22222c226662654d6f6465223a747275652c22706c7567696e56657273696f6e223a22322e322e31332e3236303731303531222c226d6363223a22222c226d6e63223a22222c22646576696365506c6174666f726d223a22616e64726f6964222c22646576696365506c6174666f726d56657273696f6e223a223135222c226f6e65556956657273696f6e223a37303030302c22737756657273696f6e223a22415033412e3234303930352e3031352e41322e4739393155315545534a485a4231222c2253444b56657273696f6e223a223335222c2274696d657a6f6e65223a224575726f70652f5061726973222c2274696d65223a313739353830313338313830392c2273696d436f756e747279223a226672222c22726f616d696e67537461747573223a66616c73657d2c226465766963654964223a223733626538666534222c226d73674964223a227374617475735f65786368616e6765222c226d736754797065223a322c22726561736f6e223a302c22726573756c74223a307d";
    const S21_CONNECTION: &str = "7b226d73674964223a227365745f6465766963655f61637469766174696f6e222c226d736754797065223a312c2264617461223a7b22656e61626c65223a747275657d7d";
    const S21_WIDGET: &str = "7b226d73674964223a2261646461626c655f74696c655f696e666f222c226d736754797065223a307d";
    const S21_NOTIFICATION_BRIDGE: &str = "7b226d73674964223a226e6f74696669636174696f6e5f666561747572655f65786368616e6765222c226d736754797065223a302c2264617461223a7b2276657273696f6e223a22312e302e30222c22766f6970223a747275652c226d75746550656e64696e67223a747275652c226d756c746955736572223a747275652c2270686f6e65416374697665537461747573223a66616c73657d7d";
    const S21_NOWBAR: &str = "7b226d73674964223a22726571756573745f7061636b6167655f6c6973745f757064617465222c2273656e646572223a226d6f62696c65222c226d736754797065223a302c2264617461223a7b7d7d";

    fn paris() -> TimeZone {
        TimeZone {
            id: "Europe/Paris".into(),
            raw_offset: HOUR,
            offset_now: HOUR,
            offset_in_ten_days: HOUR,
            next_transition: Some(1_806_195_600_000), // 2027-03-28T01:00:00Z
        }
    }

    fn pixel() -> Phone {
        Phone {
            name: "Pixel 10a".into(),
            model: "Pixel 10a".into(),
            brand: "google".into(),
            release: "16".into(),
            sdk: 36,
            build_id: "BP2A.250605.031".into(),
            locale: Locale {
                language: "en".into(),
                country: "US".into(),
                ..Default::default()
            },
            time_zone: paris(),
            ..Default::default()
        }
    }

    /// The phone of the capture, as packets 1752 and 1772 describe it.
    fn s21() -> Phone {
        Phone {
            name: "Galaxy S21 5G".into(),
            model: "SM-G991U1".into(),
            brand: "samsung".into(),
            release: "15".into(),
            sdk: 35,
            build_id: "AP3A.240905.015.A2.G991U1UESJHZB1".into(),
            one_ui_version: 70_000,
            sim_country: "fr".into(),
            ..pixel()
        }
    }

    fn body(phone: &Phone, index: usize) -> String {
        String::from_utf8(messages(phone, WATCH, NOW, ADDRESS).swap_remove(index).1).unwrap()
    }

    #[test]
    fn the_constant_bodies_are_the_stock_bytes_in_the_stock_order() {
        let burst = messages(&pixel(), WATCH, NOW, ADDRESS);
        assert_eq!(burst.iter().map(|m| m.0).collect::<Vec<_>>(), PATHS);
        for (index, golden) in [
            (0, S21_SETTINGS),
            (3, S21_QUICKACTION),
            (4, S21_PACKAGES),
            (5, S21_ACTIVE_INFO),
            (7, S21_CONNECTION),
            (8, S21_WIDGET),
            (9, S21_NOTIFICATION_BRIDGE),
            (11, S21_NOWBAR),
        ] {
            assert_eq!(hex(&burst[index].1), golden, "{}", burst[index].0);
        }
    }

    #[test]
    fn the_feature_exchange_carries_the_phone_name() {
        assert_eq!(
            body(&pixel(), 2),
            concat!(
                r#"{"data":{"deviceBtName":"AA:BB:CC:DD:EE:FF","screenWidth":"1080","screenHeight":"2340","#,
                r#""deviceName":"Pixel 10a","modelNumber":"Pixel 10a","vender":"google","isTablet":"false","csc":"","#,
                r#""locale":"en_US","timezone":"Europe/Paris","time":"1795800000000","sepLiteDevice":"false"},"#,
                r#""deviceId":"73be8fe4","msgId":"feature_exchange","msgType":2,"reason":0,"result":0}"#
            )
        );
        let quoted = Phone {
            name: "A \"b\" \\ é\n".into(),
            ..pixel()
        };
        assert!(body(&quoted, 2).contains(r#""deviceName":"A \"b\" \\ é\n""#));
    }

    #[test]
    fn the_status_exchange_is_the_stock_one() {
        // Packet 1772, at the clock it carries.
        let burst = messages(&s21(), WATCH, 1_795_801_381_809, ADDRESS);
        assert_eq!(hex(&burst[6].1), S21_STATUS_EXCHANGE);
        let mut posix = pixel();
        posix.locale.unicode_extension = "va-posix".into();
        assert!(body(&posix, 6).contains(r#""localeUnicodeExtension":"va-posix""#));
    }

    #[test]
    fn the_time_zone_body_is_the_stock_one() {
        // Packet 1749, at the clock it carries.
        assert_eq!(hex(&messages(&s21(), WATCH, 1_795_801_381_569, ADDRESS)[1].1), S21_TIMEZONE);

        let new_york = TimeZone {
            id: "America/New_York".into(),
            raw_offset: -5 * HOUR,
            offset_now: -5 * HOUR,
            offset_in_ten_days: -4 * HOUR,
            next_transition: None,
        };
        let burst = messages(
            &Phone {
                time_zone: new_york,
                ..pixel()
            },
            WATCH,
            NOW,
            ADDRESS,
        );
        let b = DataBundle::decode(&burst[1].1[..]).unwrap();
        assert_eq!(b.int("settings.CURRENT_UTC_OFFSET"), Some(-5 * HOUR));
        assert_eq!(b.int("settings.OFFSET_AFTER_TIME_CHANGE"), Some(-4 * HOUR));
        assert_eq!(b.long("settings.OFFSET_CALC_DATE"), Some(NOW));
        assert_eq!(b.int("settings.RAW_UTC_OFFSET"), Some(-5 * HOUR));
        assert_eq!(b.long("settings.TIME_CHANGE_DATE"), Some(i64::MAX), "a zone without changes");
        assert_eq!(b.string("settings.TIME_ZONE"), Some("America/New_York"));
        assert_eq!(DataBundle::decode(&burst[10].1[..]).unwrap().long("request_id"), Some(NOW));
    }

    fn opening(phone: Result<Phone, String>, enabled: bool, log: LogFn) -> Arc<OpeningMessages> {
        OpeningMessages::new(
            move || phone.clone(),
            || Some(ADDRESS.into()),
            move || enabled,
            Arc::new(|| NOW),
            log,
        )
    }

    fn connect() -> Connect {
        Connect {
            id: Some("77a7c400".into()),
            ..Default::default()
        }
    }

    #[test]
    fn the_watch_gets_the_messages_once_per_connection_from_the_plugin() {
        let (log, lines) = log();
        let opening = opening(Ok(pixel()), true, log);
        let first = FakeConnection::new();
        opening.on_handshake(&first.conn(), &connect());
        opening.on_handshake(&first.conn(), &connect());
        let rpcs = first.rpcs();
        assert_eq!(rpcs.iter().map(|r| r.path()).collect::<Vec<_>>(), PATHS);
        for rpc in &rpcs {
            assert_eq!(rpc.package_name(), "com.samsung.wearable.watch6plugin");
            assert_eq!(rpc.signature_digest(), "9ca5170f381919dfe0446fcdab18b19a143b3163");
            assert_eq!((rpc.source_node_id(), rpc.target_node_id()), (PHONE, WATCH));
        }
        let feature = String::from_utf8_lossy(rpcs[2].raw_data()).into_owned();
        assert!(
            feature.contains(r#""deviceId":"77a7c400""#),
            "the node of the watch's Connect: {feature}"
        );
        assert_eq!(lines.lock().unwrap().len(), PATHS.len());
        assert_eq!(lines.lock().unwrap()[0], "Plugin handshake: /settings/rpc (28 bytes)");

        let second = FakeConnection::new();
        opening.on_handshake(&second.conn(), &connect());
        assert_eq!(second.rpcs().len(), PATHS.len());
    }

    #[test]
    fn a_disabled_exchange_or_an_unreadable_phone_sends_nothing() {
        let conn = FakeConnection::new();
        opening(Ok(pixel()), false, log().0).on_handshake(&conn.conn(), &connect());
        let (log, lines) = log();
        opening(Err("no phone here".into()), true, log).on_handshake(&conn.conn(), &connect());
        assert!(conn.rpcs().is_empty());
        assert_eq!(lines.lock().unwrap()[..], ["Plugin handshake: not sent: no phone here"]);
    }
}
