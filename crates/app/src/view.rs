//! What the window shows, as plain values. The engine builds it, `ui.rs` puts it on the screen.

use std::collections::HashMap;
use std::sync::Arc;

use openbridge_datalayer::watchinfo::{PictureMap, SettingGroup};
use openbridge_media::player::{Audio, Session as Player};

use crate::applog::Line;
use crate::developer::{HandshakeText, IdentityText};
use crate::platform::Permissions;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum LinkView {
    #[default]
    None,
    Off,
    Connecting,
    Connected,
    Failed,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct WatchView {
    pub chosen: bool,
    pub name: String,
    pub link: LinkView,
    pub status: String,
    pub detail: String,
    pub detail_is_error: bool,
    pub battery: Option<u8>,
    pub charging: bool,
    /// "Charging, full in 40 min", "About 7 h left". Empty when unknown.
    pub power: String,
    /// "Muted, Do not disturb". Empty most of the time.
    pub states: String,
    /// The button that repairs the pairing. Empty when it needs none.
    pub fix: &'static str,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct FaceView {
    /// `None` for an installed face that is no favorite.
    pub id: Option<i32>,
    pub component: String,
    pub name: String,
    pub picture: String,
    pub active: bool,
    /// The watch has not answered yet.
    pub busy: bool,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ServiceView {
    pub enabled: bool,
    pub line: String,
    pub attention: bool,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct AppView {
    pub package: String,
    pub label: String,
    pub allowed: bool,
    pub posted: bool,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct DeviceView {
    pub address: String,
    pub name: String,
    pub detail: String,
    pub selected: bool,
    pub usable: bool,
    pub watch: bool,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct HealthView {
    pub provider: &'static str,
    pub write: bool,
    pub granted: i32,
    pub needed: i32,
    pub request_unchanged: bool,
    pub last_sync: String,
    pub waiting: i32,
    pub busy: bool,
    pub error: String,
    pub can_sync: bool,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct DeveloperView {
    pub session: String,
    pub identity: IdentityText,
    pub handshake: HandshakeText,
    pub companion_identity: bool,
    pub plugin_handshake: bool,
    pub alarm_alert: bool,
    pub alarm_card: bool,
    pub phone_name: String,
    pub frame_log: bool,
    pub dump_file: String,
    pub scanning: bool,
    pub scan_error: String,
    pub transfer: &'static str,
    pub transfer_running: bool,
    pub associations: String,
    pub error: String,
}

pub type Rows = Vec<(String, String)>;

#[derive(Clone, Debug, Default, PartialEq)]
pub struct View {
    pub version: String,
    pub developer_unlocked: bool,
    pub watch: WatchView,
    pub permissions: Permissions,
    pub can_connect: bool,
    pub bonded: Vec<DeviceView>,
    pub scanned: Vec<DeviceView>,
    pub scan_all: bool,
    pub notifications: ServiceView,
    pub alarms: ServiceView,
    pub apps_loading: bool,
    pub apps: Arc<Vec<AppView>>,
    /// PNG images by package.
    pub icons: Arc<HashMap<String, Vec<u8>>>,
    pub media: ServiceView,
    pub players: Arc<Vec<Player>>,
    pub audio: Audio,
    pub internet: ServiceView,
    pub internet_rows: Rows,
    pub health: ServiceView,
    pub health_state: HealthView,
    pub health_records: Rows,
    pub watch_settings: Vec<SettingGroup>,
    pub faces: Vec<FaceView>,
    pub more_faces: Vec<FaceView>,
    pub pictures: PictureMap,
    /// What the ring that finds the watch does. Empty while it is off.
    pub ring: &'static str,
    pub about: Vec<(String, Rows)>,
    pub developer: DeveloperView,
    pub log: Vec<Line>,
    pub toast: String,
}
