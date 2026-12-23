//! What the watch says about itself, for the two read-only screens of the app.
//!
//! The watch's extension answers the opening messages with its model, its software and its battery, and
//! the sync brings its settings and its apps as data items. Only what a screen shows is kept: accounts,
//! serial numbers, addresses and keyboard contents are never stored.
//!
//! Seen on the wire in the captures of 2026-11-27 (stock phone) to 2026-11-29 (OpenBridge).

mod faces;
mod settings;

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use openbridge_transport::proto::{Connect, DataBundle, FetchAsset, Request, RootMessage, SetDataItem, TypedValue};
use openbridge_transport::{apps, Conn, Listener};
use prost::Message;
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::bundle::Read;
use crate::{lock, Clock};
pub use faces::{Face, PictureMap};
use faces::{Faces, Pictures};
pub(crate) use faces::{Int, Text};
pub use settings::{Edit, SettingForm, SettingGroup, SettingRow};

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
    pub power: Power,
    faces: Faces,
    /// The apps by package.
    pub apps: BTreeMap<String, App>,
    /// The settings a screen shows, by the short path of `settings.rs`.
    settings: BTreeMap<String, Value>,
    /// How the watch writes the settings that the app can change, by the same path.
    forms: BTreeMap<String, SettingForm>,
}

/// What the battery does, from the last message that said it.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct Power {
    pub charging: bool,
    pub full: bool,
    pub saving: bool,
    /// Until it is full while it charges, until it is empty otherwise. `None` when the watch does not know.
    pub minutes: Option<i64>,
}

impl Power {
    /// `status` is Android's: 2 charging, 5 full. The times are in ms, and 0 or less when unknown.
    fn new(status: i32, saving: bool, to_full: i64, to_empty: i64) -> Self {
        let (charging, full) = (status == 2, status == 5);
        let ms = if charging { to_full } else { to_empty };
        Self {
            charging,
            full,
            saving,
            minutes: Some(ms / 60_000).filter(|m| *m > 0 && !full),
        }
    }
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

    /// The level with the state, from a message that has both.
    fn set_power(&mut self, level: Option<i32>, power: Power, time: i64) {
        if time >= self.battery_time {
            self.power = power;
        }
        self.set_battery(level.map(i64::from), time);
    }

    fn label(&self, package: &str) -> Option<String> {
        self.apps.get(package).map(|a| a.label.clone())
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
            let google = key.starts_with("wear/");
            let value = if item.deleted() { None } else { settings::read(google, data) };
            match settings::form(data).filter(|_| !google && !item.deleted()) {
                Some(form) => self.forms.insert(key.clone(), form),
                None => self.forms.remove(&key),
            };
            match value {
                Some(value) => self.settings.insert(key, value),
                None => self.settings.remove(&key),
            };
        } else if self.faces.read_item(path, item) {
        } else if item.deleted() {
            // The last known values below stay.
        } else if path == "/batterystate/data/batterystate" {
            if let Ok(b) = BatteryState::decode(data) {
                // The numbers of `ChargingStatus` in the watch's WearServices.
                let status = [1, 2, 3, 4, 5].get(b.charging() as usize).copied().unwrap_or(1);
                let power = Power::new(status, b.saver() != 0, b.to_full(), b.to_empty());
                self.set_power(b.level, power, time);
            }
        } else if path == "/c_devicecare/battery/change" || path == "/c_devicecare/battery/base_info" {
            let data = DataBundle::decode(data).ok().and_then(|b| b.bundle("data"));
            // The first has the level itself, the second has it one map deeper.
            if let Some(d) = data.map(|d| d.bundle("battery_info").unwrap_or(d)) {
                let power = Power::new(
                    d.int("status").unwrap_or(1),
                    d.boolean("psm_status").unwrap_or(false),
                    d.long("time_remaining").unwrap_or(0),
                    i64::from(d.int("rut_psm_off").unwrap_or(0)) * 60_000,
                );
                self.set_power(d.int("battery_level"), power, time);
            }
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
    /// 1 charging, 2 discharging, 3 not charging, 4 full.
    #[prost(int32, optional, tag = "2")]
    charging: Option<i32>,
    #[prost(int32, optional, tag = "6")]
    saver: Option<i32>,
    #[prost(int64, optional, tag = "8")]
    to_full: Option<i64>,
    #[prost(int64, optional, tag = "9")]
    to_empty: Option<i64>,
}

/// Remembers the [`WatchInfo`] from what passes by. It takes no message from the other features.
pub struct WatchObserver {
    info: Mutex<WatchInfo>,
    pictures: Pictures,
    clock: Clock,
    on_change: Box<dyn Fn() + Send + Sync>,
}

impl WatchObserver {
    /// `saved` is the last [`snapshot`](Self::snapshot). `on_change` runs on the connection's reader
    /// thread after each change, many times during a first sync: gather the calls before a slow step.
    ///
    /// The pictures of the faces are kept in `pictures`, a folder of their own.
    pub fn new(saved: WatchInfo, pictures: Option<PathBuf>, clock: Clock, on_change: impl Fn() + Send + Sync + 'static) -> Arc<Self> {
        Arc::new(Self {
            info: Mutex::new(saved),
            pictures: Pictures::new(pictures),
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

    /// When the watch gave its level, in ms. 0 when that is not known.
    pub fn battery_time(&self) -> i64 {
        lock(&self.info).battery_time
    }

    pub fn power(&self) -> Power {
        lock(&self.info).power
    }

    /// The states a user should know of, in a few words each: "Muted", "Do not disturb".
    pub fn states(&self) -> Vec<&'static str> {
        settings::states(&lock(&self.info))
    }

    /// The favorites, and the installed faces that can become one.
    pub fn faces(&self) -> (Vec<Face>, Vec<Face>) {
        let info = lock(&self.info);
        let label = |package: &str| info.label(package);
        (info.faces.favorites(label), info.faces.addable(label))
    }

    /// The watch said that it shows this favorite now.
    pub fn face_changed(&self, id: i32) {
        self.update(|info| info.faces.set_active(id));
    }

    /// The pictures of the faces that are here.
    pub fn pictures(&self) -> PictureMap {
        let faces = lock(&self.info).faces.clone();
        self.pictures.load(&faces)
    }

    pub fn prune_pictures(&self) {
        let faces = lock(&self.info).faces.clone();
        self.pictures.prune(&faces);
    }

    /// The whole path of a setting, its form and the value to write, or `None` when the app cannot write it.
    pub fn change(&self, path: &str, choice: usize) -> Option<(String, SettingForm, Value)> {
        settings::change(&lock(&self.info), path, choice)
    }

    /// The value was sent to the watch: the screens show it before the watch repeats it.
    pub fn setting_changed(&self, path: &str, value: Value) {
        self.update(|info| {
            info.settings.insert(path.into(), value);
        });
    }

    pub fn settings_rows(&self) -> Vec<SettingGroup> {
        settings::rows(&lock(&self.info))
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
        self.pictures.new_connection();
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
    fn on_data_item(&self, conn: &Conn, item: &SetDataItem) {
        let Some((node, path)) = item.uri().strip_prefix("wear://").and_then(|rest| rest.split_once('/')) else {
            return;
        };
        let path = format!("/{path}");
        if !is_observed(&path) || lock(&self.info).node != node {
            return;
        }
        self.update(|info| info.read_item(&path, item));
        if !item.assets.is_empty() && faces::PREFIXES.iter().any(|p| path.starts_with(p)) {
            let faces = lock(&self.info).faces.clone();
            let digests: Vec<_> = item.assets.iter().filter_map(|a| a.value.as_ref()?.digest.clone()).collect();
            for digest in self
                .pictures
                .missing(&faces)
                .into_iter()
                .filter(|d| digests.contains(d) && self.pictures.ask(d))
            {
                // As the stock phone asks, in the name of the app that owns the item.
                let owner = apps::watch_extension();
                let fetch = FetchAsset {
                    package_name: owner.package_name,
                    asset_name: Some(digest),
                    permission: Some(false),
                    signature_digest: owner.signature_digest,
                };
                // A closed link brings the item again with the next one.
                let _ = conn.send(RootMessage {
                    fetch_asset: Some(fetch),
                    ..Default::default()
                });
            }
        }
    }

    fn on_asset(&self, _conn: &Conn, digest: &str, data: &[u8]) {
        let faces = lock(&self.info).faces.clone();
        if self.pictures.keep(&faces, digest, data) {
            (self.on_change)();
        }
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
    .chain(&faces::PREFIXES)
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
