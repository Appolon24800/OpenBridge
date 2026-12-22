//! What the watch says about itself, for the two read-only screens of the app.
//!
//! The watch's extension answers the opening messages with its model, its software and its battery, and
//! the sync brings its settings and its apps as data items. Only what a screen shows is kept: accounts,
//! serial numbers, addresses and keyboard contents are never stored.
//!
//! Seen on the wire in the captures of 2026-11-27 (stock phone) to 2026-11-29 (OpenBridge).

mod settings;

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};

use openbridge_transport::proto::{Connect, DataBundle, Request, SetDataItem, TypedValue};
use openbridge_transport::{Conn, Listener};
use prost::Message;
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::bundle::Read;
use crate::{lock, Clock};

/// What is known of the watch. The app stores it as JSON for when the watch is away.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct WatchInfo {
    /// The node of the watch. Another watch starts from nothing.
    pub node: String,
    pub name: String,
    pub model: String,
    pub model_number: String,
    /// The firmware, as in `R000XXU1AAA1`.
    pub software: String,
    pub wear_os: String,
    pub play_services: String,
    /// In percent, with the time the watch gave it in ms.
    pub battery: Option<u8>,
    pub battery_time: i64,
    /// The apps by package.
    pub apps: BTreeMap<String, App>,
    /// The settings a screen shows, by the short path of `settings.rs`.
    settings: BTreeMap<String, Value>,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct App {
    pub label: String,
    /// It has an icon in the watch's app list. The rest are watch faces and parts of the system.
    pub launcher: bool,
}

/// A titled list of (label, value), ready to show.
#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Group {
    pub title: &'static str,
    pub rows: Vec<(&'static str, String)>,
}

impl WatchInfo {
    /// The settings of the watch in English. A group or a row the watch said nothing about is left out.
    pub fn settings_groups(&self) -> Vec<Group> {
        settings::groups(self)
    }

    /// The watch itself, in the same form.
    pub fn about_groups(&self) -> Vec<Group> {
        let model = match (self.model.as_str(), self.model_number.as_str()) {
            (model, "") => model.into(),
            ("", number) => number.into(),
            (model, number) => format!("{model} ({number})"),
        };
        let apps = self.apps.values().filter(|a| a.launcher).count();
        let watch = vec![
            ("Name", self.name.clone()),
            ("Model", model),
            ("Battery", self.battery.map(|b| format!("{b}%")).unwrap_or_default()),
            ("Apps", if apps == 0 { String::new() } else { apps.to_string() }),
        ];
        let software = vec![("Software", self.software.clone()), ("Wear OS", self.wear_os.clone())];
        let filled = |rows: Vec<(_, String)>| rows.into_iter().filter(|r| !r.1.is_empty()).collect::<Vec<_>>();
        [("Watch", filled(watch)), ("Software", filled(software))]
            .into_iter()
            .filter(|(_, rows)| !rows.is_empty())
            .map(|(title, rows)| Group { title, rows })
            .collect()
    }

    /// Several messages carry the battery. The newest counts, whatever order the sync brings them in.
    fn set_battery(&mut self, level: Option<i64>, time: i64) {
        if let Some(level) = level.filter(|l| (0..=100).contains(l) && time >= self.battery_time) {
            self.battery = Some(level as u8);
            self.battery_time = time;
        }
    }

    /// Takes over the filled members of `data` in a JSON message of the watch's extension.
    fn read_message(&mut self, path: &str, body: &[u8], now: i64) {
        let Ok(body) = serde_json::from_slice::<Value>(body) else { return };
        let data = &body["data"];
        let set = |field: &mut String, key: &str| {
            if let Some(text) = data[key].as_str().filter(|t| !t.is_empty()) {
                *field = text.into();
            }
        };
        match (path, body["msgId"].as_str().or(body["msg_id"].as_str())) {
            (FEATURE, Some("feature_exchange")) => {
                set(&mut self.model, "modelName");
                set(&mut self.model_number, "modelNumber");
                set(&mut self.software, "softwareVersion");
                set(&mut self.wear_os, "wearos");
                self.set_battery(data["batteryLevel"].as_i64(), now);
            }
            (STATUS, Some("status_exchange")) => {
                set(&mut self.wear_os, "wearos");
                set(&mut self.play_services, "googlePlayServices");
                // "26.45.31 (240300-1020418964)": the rest names the build.
                self.play_services
                    .truncate(self.play_services.find(' ').unwrap_or(self.play_services.len()));
            }
            // The data of this one is JSON in a string.
            (BATTERY_STF, Some("stf_battery_rsp")) => {
                let data: Value = data.as_str().and_then(|d| serde_json::from_str(d).ok()).unwrap_or_default();
                self.set_battery(data["batteryLevel"].as_i64(), now);
            }
            _ => {}
        }
    }

    /// `path` is the item's path on the watch's node.
    fn read_item(&mut self, path: &str, item: &SetDataItem) {
        let (data, time) = (item.data(), item.last_modified());
        if let Some(package) = path.strip_prefix("/installed_apps/data/installed_apps/") {
            if item.deleted() {
                self.apps.remove(package);
            } else if let Ok(app) = InstalledApp::decode(data) {
                let known = self.apps.remove(package).unwrap_or_default().label;
                let label = Some(app.label().to_string()).filter(|l| !l.is_empty()).unwrap_or(known);
                self.apps.insert(
                    package.into(),
                    App {
                        label,
                        launcher: app.launcher(),
                    },
                );
            }
        } else if let Some(package) = path.strip_prefix("/friendlyappnames/") {
            // Plain text, for the apps with notifications. The app list has a label for nearly all of them.
            let app = self.apps.entry(package.into()).or_default();
            if app.label.is_empty() && !item.deleted() {
                app.label = String::from_utf8_lossy(data).into_owned();
            }
        } else if let Some(key) = settings::short_path(path, &self.node) {
            let value = if item.deleted() {
                None
            } else {
                settings::read(key.starts_with("wear/"), data)
            };
            match value {
                Some(value) => self.settings.insert(key, value),
                None => self.settings.remove(&key),
            };
        } else if item.deleted() {
            // The last known values below stay.
        } else if path == "/batterystate/data/batterystate" {
            self.set_battery(BatteryState::decode(data).ok().and_then(|b| b.level).map(i64::from), time);
        } else if path == "/c_devicecare/battery/change" || path == "/c_devicecare/battery/base_info" {
            let data = DataBundle::decode(data).ok().and_then(|b| b.bundle("data"));
            // The first has the level itself, the second has it one map deeper.
            let level = data.and_then(|d| d.bundle("battery_info").unwrap_or(d).int("battery_level"));
            self.set_battery(level.map(i64::from), time);
        } else if path == "/w_module_sec_watch_setting/info/setting_info/watch_name" {
            if let Some(Value::String(name)) = settings::read(false, data) {
                self.name = name;
            }
        } else if path == "/setup/oem_setup_info" && self.model_number.is_empty() {
            let info = DataBundle::decode(data).unwrap_or_default();
            self.model_number = info.string("product_name").unwrap_or_default().into();
        }
    }
}

const FEATURE: &str = "/wcs_extension/internal/feature";
const STATUS: &str = "/wcs_extension/internal/status";
const BATTERY_STF: &str = "/w_stf";

#[derive(Clone, PartialEq, Message)]
struct InstalledApp {
    #[prost(string, optional, tag = "2")]
    label: Option<String>,
    #[prost(bool, optional, tag = "4")]
    launcher: Option<bool>,
}

#[derive(Clone, PartialEq, Message)]
struct BatteryState {
    #[prost(int32, optional, tag = "1")]
    level: Option<i32>,
}

/// Remembers the [`WatchInfo`] from what passes by. It takes no message from the other features.
pub struct WatchObserver {
    info: Mutex<WatchInfo>,
    clock: Clock,
    on_change: Box<dyn Fn() + Send + Sync>,
}

impl WatchObserver {
    /// `saved` is the last [`snapshot`](Self::snapshot). `on_change` runs on the connection's reader
    /// thread after each change, many times during a first sync: gather the calls before a slow step.
    pub fn new(saved: WatchInfo, clock: Clock, on_change: impl Fn() + Send + Sync + 'static) -> Arc<Self> {
        Arc::new(Self {
            info: Mutex::new(saved),
            clock,
            on_change: Box::new(on_change),
        })
    }

    /// Forgets what it knows: another watch was chosen.
    pub fn reset(&self) {
        *lock(&self.info) = WatchInfo::default();
    }

    pub fn snapshot(&self) -> WatchInfo {
        lock(&self.info).clone()
    }

    /// The last known level in percent.
    pub fn battery(&self) -> Option<u8> {
        lock(&self.info).battery
    }

    pub fn settings_groups(&self) -> Vec<Group> {
        lock(&self.info).settings_groups()
    }

    pub fn about_groups(&self) -> Vec<Group> {
        lock(&self.info).about_groups()
    }

    fn update(&self, change: impl FnOnce(&mut WatchInfo)) {
        let mut info = lock(&self.info);
        let before = info.clone();
        change(&mut info);
        let changed = *info != before;
        drop(info);
        if changed {
            (self.on_change)();
        }
    }
}

impl Listener for WatchObserver {
    fn on_handshake(&self, _conn: &Conn, remote: &Connect) {
        self.update(|info| {
            if info.node != remote.id() {
                *info = WatchInfo {
                    node: remote.id().into(),
                    ..Default::default()
                };
            }
            if !remote.name().is_empty() {
                info.name = remote.name().into();
            }
            // The clock of the phone or the watch may have been wrong: the time only orders the messages
            // of one connection.
            info.battery_time = 0;
        });
    }

    fn on_rpc(&self, _conn: &Conn, request: &Request) -> bool {
        if [FEATURE, STATUS, BATTERY_STF].contains(&request.path()) {
            let now = (self.clock)();
            self.update(|info| info.read_message(request.path(), request.raw_data(), now));
        }
        false
    }

    /// The watch also replays items of its former phones. Only those of its own node are about it.
    fn on_data_item(&self, _conn: &Conn, item: &SetDataItem) {
        let Some((node, path)) = item.uri().strip_prefix("wear://").and_then(|rest| rest.split_once('/')) else {
            return;
        };
        let path = format!("/{path}");
        if !is_observed(&path) || lock(&self.info).node != node {
            return;
        }
        self.update(|info| info.read_item(&path, item));
    }
}

/// Spares the rest of a sync the comparison in `update`.
fn is_observed(path: &str) -> bool {
    [
        "/installed_apps/",
        "/friendlyappnames/",
        "/w_module_sec_watch_setting",
        "/protogensettings/",
        "/batterystate/",
        "/c_devicecare/battery/",
        "/setup/oem_setup_info",
    ]
    .iter()
    .any(|prefix| path.starts_with(prefix))
}

/// A value of a DataMap as JSON: a text, a number, a switch or a list of them.
fn plain_value(typed: &TypedValue) -> Option<Value> {
    let v = typed.value.as_ref()?;
    None.or(v.value_string.clone().map(Value::from))
        .or(v.value_boolean.map(Value::from))
        .or(v.value_int.map(Value::from))
        .or(v.value_long.map(Value::from))
        .or_else(
            || match (&v.value_array_list[..], &v.value_string_array[..], &v.value_long_array[..]) {
                ([], [], []) => None,
                ([], [], longs) => Some(longs.into()),
                ([], strings, _) => Some(strings.into()),
                (list, _, _) => Some(list.iter().filter_map(plain_value).collect()),
            },
        )
}

#[cfg(test)]
mod tests;
