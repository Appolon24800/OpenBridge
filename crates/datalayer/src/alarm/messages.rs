//! The paths and the bytes of the plugin's alarm module: the two records of the phone, the alert and
//! its end. Evidence and wire format: docs/samsung/alarm-bridge.md.

use openbridge_transport::apps;
use openbridge_transport::proto::SetDataItem;
use serde_json::{json, Value};

use crate::bundle::Writer;
use crate::companion::Capability;

/// The capability by which the watch's Clock knows that the phone sends alerts (capture, packets 1819
/// and 1913).
pub const CAPABILITY: &str = "/c_alarm/capability";
/// The records of the phone, under `wear://<phone>/c_alarm/`.
const CLOCK_PACKAGE_INFO: &str = "/c_alarm/clockpackage_info";
const NOTI_MAP: &str = "/c_alarm/noti_map";
/// Phone to watch: an alarm starts and stops ringing.
pub const STARTED: &str = "/c_alarm/started";
pub const STOPPED: &str = "/c_alarm/stopped";
/// Every message of the watch's Clock starts with this.
pub const WATCH_PREFIX: &str = "/w_alarm/";
pub const DISMISS: &str = "/w_alarm/dismiss";
pub const SNOOZE: &str = "/w_alarm/snooze";

/// `msgId` of `stopped` (`AlarmModel.ALARM_ALERT_IND`), and the id the plugin sends when it stops an
/// alert without naming an alarm.
const ALERT_INDICATOR: &str = "alarm-alert-ind";

/// `water_p_cap` of the stock records of the capture, on the phone and on the watch. Its meaning is not
/// known.
const WATER_P_CAP: i64 = 2;

// How the Clock of the watch reads the next four: docs/samsung/alarm-bridge.md, section 11.

/// The snooze length the watch shows: 1000 and the minutes, because a value below 1000 is not a number
/// of minutes. 10 is the default of Clock You, which tells no other app the length of an alarm.
pub const SNOOZE_DURATION: i64 = 1000 + 10;
/// How often an alarm may snooze: 4 is "forever".
pub const SNOOZE_REPEAT: i64 = 4;
/// The snoozes that are left. With 0 the Clock hides its Snooze button. With more than 1 it ends the
/// alert within the minute it started, with 1 it goes on for about five.
pub const SNOOZES_LEFT: i64 = 1;
/// The bits of `dailyBr`. Their meaning is not known: 1 is the value that rang on a watch.
const DAILY_BRIEFING: i64 = 1;
/// `rep` of an alarm for one day: the only value the plugin's own check accepts (`rep & 15 == 1`).
const ONE_DAY: i64 = 1;

/// What the plugin knows of a clock app, as the phone publishes it: whether it is installed, its
/// version codes, and when this was last read. The fields go in the order of the watch's own record.
pub fn clock_package_info(installed: bool, version: Option<i64>, now: i64) -> Vec<u8> {
    let version = version.unwrap_or(-1);
    Writer::new()
        .boolean("install", installed)
        .long("last_sync_t", now)
        .long("long_v", version)
        .int("v", i32::try_from(version).unwrap_or(-1))
        .long("water_p_cap", WATER_P_CAP)
        .encode()
}

/// Whether the alarms of the phone alert on `node`. The plugin builds it from its per-watch switch for
/// the Clock, and sends `false` for a watch it switched off.
pub fn noti_map(node: &str, enabled: bool) -> Vec<u8> {
    let data = json!({ "noti_map": { node: enabled } }).to_string();
    Writer::new().string("noti_data", data.as_str()).encode()
}

/// A record of the phone under `/c_alarm/`, signed by the plugin as the S21's `noti_map` is.
pub fn record(node: &str, path: &str, data: Vec<u8>, seq_id: i64, last_modified: i64) -> SetDataItem {
    let owner = apps::plugin();
    SetDataItem {
        package_name: owner.package_name,
        uri: Some(format!("wear://{node}{path}")),
        data: Some(data),
        seq_id: Some(seq_id),
        deleted: Some(false),
        source: Some(node.into()),
        signature_digest: owner.signature_digest,
        last_modified: Some(last_modified),
        ..Default::default()
    }
}

/// The two records, in the order of the plugin: what clock app the phone has, then that its alarms
/// alert on the watch.
pub fn records(watch: &str, version: Option<i64>, now: i64) -> Vec<(String, Vec<u8>)> {
    vec![
        (CLOCK_PACKAGE_INFO.into(), clock_package_info(version.is_some(), version, now)),
        (NOTI_MAP.into(), noti_map(watch, true)),
    ]
}

/// `noti_map` alone, as the plugin sends it when the Clock is removed: nothing alerts on the watch.
pub fn noti_map_record(node: &str, watch: &str, enabled: bool, seq_id: i64, now: i64) -> SetDataItem {
    record(node, NOTI_MAP, noti_map(watch, enabled), seq_id, now)
}

/// The capability of the alarm module, advertised by the plugin.
pub fn capability() -> Capability {
    Capability {
        app: apps::plugin(),
        name: CAPABILITY.into(),
    }
}

/// An alarm as the plugin's `AlarmItemModel` writes it: every field a number but the name. The reader of
/// the plugin takes each one as required.
pub fn alarm_item(id: i32, name: &str, time: Option<(u32, u32)>, snoozes: bool, first_post: i64, now: i64) -> Value {
    let (hour, minute) = time.unwrap_or((0, 0));
    json!({
        "id": id,
        "alarmName": name,
        "alarmTime": i64::from(hour) * 100 + i64::from(minute),
        "bedAlarmTime": -1,
        "active": 1,
        "snz": i64::from(snoozes),
        "alertTime": first_post,
        "snzDuration": SNOOZE_DURATION,
        "snzRepeat": SNOOZE_REPEAT,
        "snzCount": if snoozes { SNOOZES_LEFT } else { 0 },
        "alarmSoundType": 0,
        "dailyBr": DAILY_BRIEFING,
        "rep": ONE_DAY,
        "order": 0,
        "currentTime": now,
        "group_id": 0,
    })
}

/// `/c_alarm/started`: the alarm, and whether the watch is worn. The plugin sends true when it cannot
/// know, and so does OpenBridge.
pub fn started(item: &Value) -> Vec<u8> {
    json!({ "alarmItem": item, "wearingState": true }).to_string().into_bytes()
}

/// `/c_alarm/stopped` with no alarm named, as the plugin sends it for an alert it ends itself.
pub fn stopped() -> Vec<u8> {
    json!({ "msgId": ALERT_INDICATOR, "id": -1 }).to_string().into_bytes()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bundle::Read;
    use crate::testing::hex;
    use openbridge_transport::proto::DataBundle;
    use prost::Message;

    /// Packet 1965 of captures/2026-11-27_stock-transfer: the watch's own record, with no clock app.
    const WATCH_CLOCK_PACKAGE_INFO: &str = "0a110a07696e7374616c6c12060808120240000a1a0a0b6c6173745f73796e635f74120b080512072886cb9e8f9a340a190a066c6f6e675f76120f0805120b28ffffffffffffffffff010a140a0176120f0806120b30ffffffffffffffffff010a150a0b77617465725f705f6361701206080512022802";
    /// Packet 3584, the S21's `noti_map` for the watch `73be8fe4`.
    const S21_NOTI_MAP: &str = "0a310a096e6f74695f64617461122408021220121e7b226e6f74695f6d6170223a7b223733626538666534223a747275657d7d";

    #[test]
    fn the_records_are_byte_identical_to_the_stock_ones() {
        let info = clock_package_info(false, None, 1_793_717_675_398);
        assert_eq!(hex(&info), WATCH_CLOCK_PACKAGE_INFO);
        assert_eq!(hex(&noti_map("73be8fe4", true)), S21_NOTI_MAP);
    }

    #[test]
    fn the_clock_package_info_has_the_five_fields_of_the_plugin() {
        let b = DataBundle::decode(&clock_package_info(true, Some(26), 5)[..]).unwrap();
        let fields: Vec<_> = b.field.iter().map(|f| f.name.clone().unwrap()).collect();
        assert_eq!(fields, ["install", "last_sync_t", "long_v", "v", "water_p_cap"]);
        assert_eq!(
            (b.boolean("install"), b.long("long_v"), b.int("v"), b.long("last_sync_t")),
            (Some(true), Some(26), Some(26), Some(5))
        );
        assert_eq!(b.long("water_p_cap"), Some(2));
        let b = DataBundle::decode(&clock_package_info(true, Some(i64::from(i32::MAX) + 7), 0)[..]).unwrap();
        assert_eq!(
            (b.long("long_v"), b.int("v")),
            (Some(i64::from(i32::MAX) + 7), Some(-1)),
            "a version without an int form"
        );
    }

    #[test]
    fn the_noti_map_names_the_watch_and_the_switch() {
        let b = DataBundle::decode(&noti_map("2a83c3b1", false)[..]).unwrap();
        assert_eq!(b.string("noti_data"), Some(r#"{"noti_map":{"2a83c3b1":false}}"#));
        assert_eq!(b.field.len(), 1);
    }

    #[test]
    fn the_records_are_signed_by_the_plugin_under_the_phone_node() {
        let items = records("73be8fe4", Some(26), 9);
        let [(info_path, info_data), (map_path, _)] = &items[..] else {
            unreachable!()
        };
        assert_eq!(info_path, "/c_alarm/clockpackage_info");
        assert_eq!(map_path, "/c_alarm/noti_map");
        let item = record("a1b2c3d4", info_path, info_data.clone(), 12, 3_000);
        assert_eq!(item.uri(), "wear://a1b2c3d4/c_alarm/clockpackage_info");
        assert_eq!((item.seq_id(), item.last_modified(), item.source()), (12, 3_000, "a1b2c3d4"));
        assert_eq!(item.package_name(), "com.samsung.wearable.watch6plugin");
        assert_eq!(item.signature_digest, apps::plugin().signature_digest);
        assert!(!item.deleted());
        let item = noti_map_record("a1b2c3d4", "73be8fe4", false, 13, 4_000);
        assert_eq!(item.uri(), "wear://a1b2c3d4/c_alarm/noti_map");
        assert_eq!(
            DataBundle::decode(item.data()).unwrap().string("noti_data"),
            Some(r#"{"noti_map":{"73be8fe4":false}}"#)
        );
        // With the watch of the capture and the switch on, it is the S21's own record.
        let item = noti_map_record("b289a3f5", "73be8fe4", true, 691, 1_795_801_391_190);
        assert_eq!(
            (item.uri(), item.seq_id(), item.last_modified()),
            ("wear://b289a3f5/c_alarm/noti_map", 691, 1_795_801_391_190)
        );
        assert_eq!(hex(item.data()), S21_NOTI_MAP);
    }

    #[test]
    fn the_capability_is_the_plugins() {
        let capability = capability();
        assert_eq!(capability.name, "/c_alarm/capability");
        assert_eq!(capability.app, apps::plugin());
    }

    #[test]
    fn the_alert_is_the_json_of_the_plugin() {
        let item = alarm_item(5, "Work", Some((7, 5)), true, 1_000, 2_000);
        assert_eq!(
            started(&item),
            br#"{"alarmItem":{"id":5,"alarmName":"Work","alarmTime":705,"bedAlarmTime":-1,"active":1,"snz":1,"alertTime":1000,"snzDuration":1010,"snzRepeat":4,"snzCount":1,"alarmSoundType":0,"dailyBr":1,"rep":1,"order":0,"currentTime":2000,"group_id":0},"wearingState":true}"#
        );
        assert_eq!(stopped(), br#"{"msgId":"alarm-alert-ind","id":-1}"#);
        let nameless = alarm_item(5, "Alarm", None, false, 1, 2);
        assert_eq!(
            (
                nameless["alarmTime"].as_i64(),
                nameless["snz"].as_i64(),
                nameless["snzCount"].as_i64()
            ),
            (Some(0), Some(0), Some(0))
        );
        assert_eq!(nameless.as_object().unwrap().len(), 16, "every number the plugin's reader requires");
        for (key, value) in nameless.as_object().unwrap() {
            assert!(value.is_i64() || key == "alarmName", "{key}");
        }
    }
}
