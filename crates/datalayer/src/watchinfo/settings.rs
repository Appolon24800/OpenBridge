//! The settings of the watch that the app shows, with their names in English.
//!
//! Each is a data item of the watch. Samsung's are under `/w_module_sec_watch_setting/` and
//! `/w_module_sec_watch_setting_accessibility/`, as DataMaps `{from, key, time, type, <key>: value}`.
//! Google's are under `/protogensettings/`, as `{1: {1: int, 2: bool}, 2: time}`, most of them with the
//! watch's node at the end of the path.
//!
//! The names and values follow the strings and enums of the stock plugin 2.2.13. A setting whose values
//! are not clear from there is not in the table.

use openbridge_transport::proto::DataBundle;
use prost::Message;
use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::{plain_value, Group, WatchInfo};
use crate::bundle::Read;

/// Turns the value of a setting into what the screen shows. `None` leaves the row out.
type Show = fn(&WatchInfo, &Value) -> Option<String>;

struct Setting {
    label: &'static str,
    /// The short path: `accessibility/` and `wear/` stand for the second and third place above.
    path: &'static str,
    show: Show,
    write: Write,
}

/// How the app may change a setting. Only those the stock plugin 2.2.13 writes in the watch's own item with
/// a plain value (`DataOwner.WATCH`). Accessibility is left out: a wrong switch there can lock the user out.
#[derive(Clone, Copy)]
enum Write {
    No,
    Switch,
    /// One of these texts, with their names.
    Named(&'static [(&'static str, &'static str)]),
    /// An index into this list of the watch.
    List(&'static str),
}

const fn toggle(label: &'static str, path: &'static str) -> Setting {
    Setting {
        label,
        path,
        show: switch,
        write: Write::Switch,
    }
}

const fn pick(label: &'static str, path: &'static str, show: Show, write: Write) -> Setting {
    Setting { label, path, show, write }
}

const SOUND_MODES: &[(&str, &str)] = &[("sound", "Sound"), ("vibrate", "Vibrate"), ("mute", "Mute")];

const fn row(label: &'static str, path: &'static str, show: Show) -> Setting {
    Setting {
        label,
        path,
        show,
        write: Write::No,
    }
}

const GROUPS: &[(&str, &[Setting])] = &[
    (
        "Connections",
        &[
            row("Location", "wear/location/combined_location", switch),
            row("Google location accuracy", "wear/location/network_location_opt_in", switch),
            row("Disconnection alerts", "advanced/disconnection_alert/selected_item", |_, v| {
                choice(v, &["None", "Sound and vibration", "Full screen alert with sound and vibration"])
            }),
        ],
    ),
    (
        "Sound and vibration",
        &[
            pick(
                "Sound mode",
                "sound_settings/sound_mode",
                |_, v| named(v, SOUND_MODES),
                Write::Named(SOUND_MODES),
            ),
            toggle("Vibrate with sound", "sound_settings/vibration_with_sound"),
            row("Ringtone", "sound_settings/ringtone/selected_item", |i, v| {
                item_of(i, "sound_settings/ringtone/name/list", v)
            }),
            row("Notification sound", "sound_settings/notification_sound/selected_item", |i, v| {
                item_of(i, "sound_settings/notification_sound/list", v)
            }),
            row("Call vibration", "sound_settings/ringtone_vibration/selected_item", |i, v| {
                item_of(i, "sound_settings/ringtone_vibration/list", v)
            }),
            row(
                "Notification vibration",
                "sound_settings/notification_vibration/selected_item",
                |i, v| item_of(i, "sound_settings/notification_vibration/list", v),
            ),
            pick(
                "Vibration intensity",
                "sound_settings/vibration_intensity",
                |i, v| item_of(i, "sound_settings/vibration_intensity/list", v),
                Write::List("sound_settings/vibration_intensity/list"),
            ),
            pick(
                "Vibration duration",
                "sound_settings/vibration_type",
                |i, v| item_of(i, "sound_settings/vibration_type/list", v),
                Write::List("sound_settings/vibration_type/list"),
            ),
            toggle("Vibration feedback", "sound_settings/vibration_feedback"),
            toggle("Touch sounds", "sound_settings/system_sounds/touch_sound"),
            toggle("Ticking sound", "sound_settings/system_sounds/ticking_sound"),
            toggle("Hourly chime", "sound_settings/system_sounds/hourly_chime"),
            toggle("Charging sound", "sound_settings/system_sounds/charging_sound"),
            toggle("Unlock sound", "sound_settings/system_sounds/unlock_sound"),
            toggle("Dialing keypad tone", "sound_settings/system_sounds/dialing_keypad_tone"),
        ],
    ),
    (
        "Display",
        &[
            row("Brightness", "display/brightness", brightness),
            toggle("Auto brightness", "display/auto_low_brightness"),
            toggle("Always on display", "display/always_on_display"),
            toggle("Raise wrist to wake", "display/wake_on_wrist_raised"),
            toggle("Touch screen to wake", "display/wake_on_touch_screen"),
            toggle("Turn bezel to wake", "display/wake_on_turning_bezel"),
            pick(
                "Screen timeout",
                "display/screen_time_out/selected_item",
                screen_timeout,
                Write::List(TIMEOUTS),
            ),
            row("Show last app", "display/show_last_app/selected_value", |_, v| {
                Some(format!("Within {}", duration(v)?))
            }),
            row("Status indicator", "advanced/status_indicator/selected_item", |_, v| {
                named(v, &[("show", "Always"), ("hide2", "Hide after 2 seconds")])
            }),
            row("Font style", "display/font_style/selected_item", text),
            toggle("Bold font", "display/bold_font"),
            toggle("Touch sensitivity", "display/touch_sensitivity"),
            toggle("Show charging info", "display/show_charging_info"),
        ],
    ),
    (
        "Notifications",
        &[
            toggle("Sync Do not disturb with phone", "phone/dnd/sync_do_not_disturb/enabled"),
            row("Notification indicator", "wear/unread_dot/show_unread_dot", switch),
            row(
                "Notification cooldown",
                "wear/notification_settings/notification_cooldown_enabled",
                switch,
            ),
        ],
    ),
    (
        "Gestures and buttons",
        &[
            toggle("Double pinch", "advanced/gestures/quick_action"),
            toggle("Shake to dismiss", "advanced/gestures/dismiss_alerts_and_reject_calls"),
            toggle("Answer calls", "advanced/gestures/answer_calls"),
            row("Raise to talk", "advanced/gestures/raise_to_talk/enabled", switch),
            row("Quick launch", "advanced/labs/quicklaunch/enabled", switch),
            row("Double press Home", "advanced/double_press/selected_package", component),
            row("Press and hold Home", "advanced/press_and_hold/selected_item", |i, v| {
                item_of(i, "advanced/press_and_hold/list", v)
            }),
            row("Back button", "advanced/recents_key/selected_name", |_, v| {
                named(v, &[("recent", "Recent apps")])
            }),
        ],
    ),
    (
        "General",
        &[
            row("Orientation", "wear/wrist_orientation/wrist_orientation_mode", |_, v| {
                // `wear_wrist_orientation_mode` in the watch's Play services. A turned screen has its
                // buttons on the left.
                choice(
                    v,
                    &[
                        "Left wrist, buttons on right",
                        "Left wrist, buttons on left",
                        "Right wrist, buttons on right",
                        "Right wrist, buttons on left",
                    ],
                )
            }),
            row("Wrist detection", "securitysetting/wrist_detection", |_, v| {
                // The value says whether it is disabled.
                v.as_bool().map(|disabled| on_off(!disabled))
            }),
            row("Digital assistant", "advanced/digital_assistant/selected_name", component),
            toggle("Show media controls", "advanced/media_control/auto_launch_media_controls"),
            row(
                "Text-to-speech engine",
                "general/languages/tts_selected_preferred_engine",
                |i, v| item_of(i, "general/languages/tts_preferred_engine_list", v),
            ),
        ],
    ),
    (
        "Accessibility",
        &[
            row("TalkBack", "accessibility/talkback", switch),
            row("Magnification", "accessibility/triple_tap_magnify", switch),
            row("High contrast fonts", "accessibility/high_contrast_fonts", switch),
            row("Color inversion", "accessibility/negative_colors", switch),
            row("Color correction", "accessibility/color_correction_enabled", switch),
            row("Color lens", "accessibility/color_lens_enabled", switch),
            row("Grayscale", "accessibility/grayscale", switch),
            row("Remove animations", "accessibility/remove_animations", switch),
            row("Reduce transparency and blur", "accessibility/reduce_transparency_and_blur", switch),
            row("Mute all sounds", "accessibility/mute_all_sound", switch),
            row("Mono audio", "accessibility/mono_audio", switch),
            row("Universal gestures", "accessibility/universal_gestures", switch),
        ],
    ),
];

/// What the rows above look up beside their own value.
const LISTS: &[&str] = &[
    "sound_settings/ringtone/name/list",
    "sound_settings/notification_sound/list",
    "sound_settings/ringtone_vibration/list",
    "sound_settings/notification_vibration/list",
    "sound_settings/vibration_intensity/list",
    "sound_settings/vibration_type/list",
    MAX_BRIGHTNESS,
    TIMEOUTS,
    "advanced/press_and_hold/list",
    "general/languages/tts_preferred_engine_list",
];
const MAX_BRIGHTNESS: &str = "display/brightness_max_level";
const TIMEOUTS: &str = "display/screen_time_out/list";

/// Read for the line of states, on no row.
const DO_NOT_DISTURB: &str = "phone/dnd/dnd_turn_on_now";
const THEATER: &str = "advanced/theater_mode/enabled";
const SOUND_MODE: &str = "sound_settings/sound_mode";

/// How the watch writes a setting: the member with the value, and the number under `type`.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct SettingForm {
    pub key: String,
    pub kind: i32,
}

/// What a row lets the user do.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Edit {
    Nothing,
    Switch(bool),
    /// The names to choose from, and the current one.
    Choice(Vec<String>, usize),
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SettingRow {
    pub label: &'static str,
    pub path: &'static str,
    pub value: String,
    pub edit: Edit,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SettingGroup {
    pub title: &'static str,
    pub rows: Vec<SettingRow>,
}

pub(super) fn rows(info: &WatchInfo) -> Vec<SettingGroup> {
    let row = |s: &Setting| {
        let value = info.settings.get(s.path)?;
        Some(SettingRow {
            label: s.label,
            path: s.path,
            value: (s.show)(info, value)?,
            edit: edit(info, s, value),
        })
    };
    GROUPS
        .iter()
        .map(|(title, rows)| SettingGroup {
            title,
            rows: rows.iter().filter_map(row).collect(),
        })
        .filter(|group| !group.rows.is_empty())
        .collect()
}

fn edit(info: &WatchInfo, setting: &Setting, value: &Value) -> Edit {
    // Without the form of the watch there is nothing to write it with.
    if !info.forms.contains_key(setting.path) {
        return Edit::Nothing;
    }
    let choice = |names: Option<Vec<String>>, current: Option<usize>| match (names, current) {
        (Some(names), Some(current)) if current < names.len() => Edit::Choice(names, current),
        _ => Edit::Nothing,
    };
    match setting.write {
        Write::No => Edit::Nothing,
        Write::Switch => value.as_bool().map_or(Edit::Nothing, Edit::Switch),
        Write::Named(names) => choice(
            Some(names.iter().map(|(_, name)| name.to_string()).collect()),
            names.iter().position(|(raw, _)| value == raw),
        ),
        Write::List(list) => {
            let count = info.settings.get(list).and_then(|l| l.as_array()).map_or(0, Vec::len);
            let names = (0..count).map(|i| (setting.show)(info, &i.into())).collect();
            choice(names, value.as_u64().map(|v| v as usize))
        }
    }
}

/// `choice` is the index of a name, or 1 and 0 for a switch.
pub(super) fn change(info: &WatchInfo, path: &str, choice: usize) -> Option<(String, SettingForm, Value)> {
    let setting = GROUPS.iter().flat_map(|(_, rows)| rows.iter()).find(|s| s.path == path)?;
    let value = match (edit(info, setting, info.settings.get(path)?), setting.write) {
        (Edit::Switch(_), _) => Value::from(choice != 0),
        (Edit::Choice(names, _), _) if choice >= names.len() => return None,
        (Edit::Choice(..), Write::Named(names)) => names[choice].0.into(),
        (Edit::Choice(..), _) => choice.into(),
        (Edit::Nothing, _) => return None,
    };
    let form = info.forms.get(path)?.clone();
    Some((format!("/w_module_sec_watch_setting/{path}"), form, value))
}

pub(super) fn states(info: &WatchInfo) -> Vec<&'static str> {
    let on = |path: &str| info.settings.get(path).and_then(Value::as_bool).unwrap_or(false);
    let sound = match info.settings.get(SOUND_MODE).and_then(Value::as_str) {
        Some("mute") => Some("Muted"),
        Some("vibrate") => Some("Vibrates"),
        _ => None,
    };
    [
        info.power.saving.then_some("Power saving"),
        on(DO_NOT_DISTURB).then_some("Do not disturb"),
        on(THEATER).then_some("Theater mode"),
        sound,
    ]
    .into_iter()
    .flatten()
    .collect()
}

pub(super) fn groups(info: &WatchInfo) -> Vec<Group> {
    let plain = |g: SettingGroup| Group {
        title: g.title,
        rows: g.rows.into_iter().map(|r| (r.label, r.value)).collect(),
    };
    rows(info).into_iter().map(plain).collect()
}

/// The short path of an item the table needs, or `None` for any other.
pub(super) fn short_path(path: &str, node: &str) -> Option<String> {
    let short = if let Some(rest) = path.strip_prefix("/w_module_sec_watch_setting/") {
        rest.to_string()
    } else if let Some(rest) = path.strip_prefix("/w_module_sec_watch_setting_accessibility/") {
        format!("accessibility/{rest}")
    } else {
        let rest = path.strip_prefix("/protogensettings/")?;
        format!("wear/{}", rest.strip_suffix(node).and_then(|r| r.strip_suffix('/')).unwrap_or(rest))
    };
    let shown = GROUPS.iter().any(|(_, rows)| rows.iter().any(|s| s.path == short));
    (shown || LISTS.contains(&short.as_str()) || [DO_NOT_DISTURB, THEATER].contains(&short.as_str())).then_some(short)
}

#[derive(Clone, PartialEq, Message)]
struct GoogleSetting {
    #[prost(message, optional, tag = "1")]
    value: Option<GoogleValue>,
}

#[derive(Clone, PartialEq, Message)]
struct GoogleValue {
    #[prost(int64, optional, tag = "1")]
    number: Option<i64>,
    #[prost(bool, optional, tag = "2")]
    switch: Option<bool>,
}

/// The form of a Samsung setting that names its value.
pub(super) fn form(data: &[u8]) -> Option<SettingForm> {
    let bundle = DataBundle::decode(data).ok()?;
    let key = bundle.string("key").filter(|key| bundle.value(key).is_some())?;
    Some(SettingForm {
        key: key.into(),
        kind: bundle.int("type").unwrap_or(0),
    })
}

/// The value of a setting item.
pub(super) fn read(google: bool, data: &[u8]) -> Option<Value> {
    if google {
        let value = GoogleSetting::decode(data).ok()?.value?;
        return value.switch.map(Value::from).or(value.number.map(Value::from));
    }
    let bundle = DataBundle::decode(data).ok()?;
    // `key` names the member with the value. Some items have no `key`: the value is what else there is.
    let named = bundle.string("key").and_then(|key| bundle.value(key));
    let other = || bundle.field.iter().find(|f| !["from", "key", "time", "type"].contains(&f.name()));
    plain_value(named.or_else(|| other()?.typed_value.as_deref())?)
}

fn on_off(on: bool) -> String {
    if on { "On" } else { "Off" }.into()
}

fn switch(_: &WatchInfo, value: &Value) -> Option<String> {
    value.as_bool().map(on_off)
}

fn text(_: &WatchInfo, value: &Value) -> Option<String> {
    value.as_str().filter(|t| !t.is_empty()).map(Into::into)
}

/// The name of a value that is an index.
fn choice(value: &Value, names: &[&str]) -> Option<String> {
    names.get(value.as_u64()? as usize).map(|n| n.to_string())
}

fn named(value: &Value, names: &[(&str, &str)]) -> Option<String> {
    names.iter().find(|(raw, _)| value == raw).map(|(_, name)| name.to_string())
}

/// The entry of a list of the watch, in the watch's language, at an index.
fn item_of(info: &WatchInfo, list: &str, index: &Value) -> Option<String> {
    info.settings.get(list)?.get(index.as_u64()? as usize)?.as_str().map(Into::into)
}

/// An activity (`package/class`) or a package by the label of its app.
fn component(info: &WatchInfo, value: &Value) -> Option<String> {
    match value.as_str()?.split('/').next()? {
        "None" => Some("None".into()),
        package => info.apps.get(package).map(|a| a.label.clone()).filter(|l| !l.is_empty()),
    }
}

fn brightness(info: &WatchInfo, value: &Value) -> Option<String> {
    let max = info.settings.get(MAX_BRIGHTNESS)?.as_f64().filter(|m| *m > 0.0)?;
    let percent = value.as_f64()? / max * 100.0;
    (0.0..=100.0).contains(&percent).then(|| format!("{percent:.0}%"))
}

fn screen_timeout(info: &WatchInfo, index: &Value) -> Option<String> {
    duration(info.settings.get(TIMEOUTS)?.get(index.as_u64()? as usize)?)
}

/// A number of seconds as "30 seconds", "1 minute" or "2 hours".
fn duration(seconds: &Value) -> Option<String> {
    let seconds = seconds.as_u64().filter(|s| *s > 0)?;
    let (count, unit) = match seconds {
        s if s % 3600 == 0 => (s / 3600, "hour"),
        s if s % 60 == 0 => (s / 60, "minute"),
        s => (s, "second"),
    };
    Some(format!("{count} {unit}{}", if count == 1 { "" } else { "s" }))
}
