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
}

const fn row(label: &'static str, path: &'static str, show: Show) -> Setting {
    Setting { label, path, show }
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
            row("Sound mode", "sound_settings/sound_mode", |_, v| {
                named(v, &[("sound", "Sound"), ("vibrate", "Vibrate"), ("mute", "Mute")])
            }),
            row("Vibrate with sound", "sound_settings/vibration_with_sound", switch),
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
            row("Vibration intensity", "sound_settings/vibration_intensity", |i, v| {
                item_of(i, "sound_settings/vibration_intensity/list", v)
            }),
            row("Vibration duration", "sound_settings/vibration_type", |i, v| {
                item_of(i, "sound_settings/vibration_type/list", v)
            }),
            row("Vibration feedback", "sound_settings/vibration_feedback", switch),
            row("Touch sounds", "sound_settings/system_sounds/touch_sound", switch),
            row("Ticking sound", "sound_settings/system_sounds/ticking_sound", switch),
            row("Hourly chime", "sound_settings/system_sounds/hourly_chime", switch),
            row("Charging sound", "sound_settings/system_sounds/charging_sound", switch),
            row("Unlock sound", "sound_settings/system_sounds/unlock_sound", switch),
            row("Dialing keypad tone", "sound_settings/system_sounds/dialing_keypad_tone", switch),
        ],
    ),
    (
        "Display",
        &[
            row("Brightness", "display/brightness", brightness),
            row("Auto brightness", "display/auto_low_brightness", switch),
            row("Always on display", "display/always_on_display", switch),
            row("Raise wrist to wake", "display/wake_on_wrist_raised", switch),
            row("Touch screen to wake", "display/wake_on_touch_screen", switch),
            row("Turn bezel to wake", "display/wake_on_turning_bezel", switch),
            row("Screen timeout", "display/screen_time_out/selected_item", screen_timeout),
            row("Show last app", "display/show_last_app/selected_value", |_, v| {
                Some(format!("Within {}", duration(v)?))
            }),
            row("Status indicator", "advanced/status_indicator/selected_item", |_, v| {
                named(v, &[("show", "Always"), ("hide2", "Hide after 2 seconds")])
            }),
            row("Font style", "display/font_style/selected_item", text),
            row("Bold font", "display/bold_font", switch),
            row("Touch sensitivity", "display/touch_sensitivity", switch),
            row("Show charging info", "display/show_charging_info", switch),
        ],
    ),
    (
        "Notifications",
        &[
            row("Sync Do not disturb with phone", "phone/dnd/sync_do_not_disturb/enabled", switch),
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
            row("Double pinch", "advanced/gestures/quick_action", switch),
            row("Shake to dismiss", "advanced/gestures/dismiss_alerts_and_reject_calls", switch),
            row("Answer calls", "advanced/gestures/answer_calls", switch),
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
            row("Show media controls", "advanced/media_control/auto_launch_media_controls", switch),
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

pub(super) fn groups(info: &WatchInfo) -> Vec<Group> {
    let value = |s: &Setting| Some((s.label, (s.show)(info, info.settings.get(s.path)?)?));
    GROUPS
        .iter()
        .map(|(title, rows)| Group {
            title,
            rows: rows.iter().filter_map(value).collect(),
        })
        .filter(|group| !group.rows.is_empty())
        .collect()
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
    (shown || LISTS.contains(&short.as_str())).then_some(short)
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
