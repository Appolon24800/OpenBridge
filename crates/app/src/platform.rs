//! What the engine asks of Android. The shell answers it over JNI (`android.rs`); the tests answer it
//! with a fake. docs/rust/contracts.md describes every call.

use std::io;
use std::sync::Arc;

use openbridge_transport::Stream;
use serde::de::DeserializeOwned;
use serde::Deserialize;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PlatformError {
    /// A permission is missing: trying again does not help.
    pub denied: bool,
    pub message: String,
}

impl PlatformError {
    pub fn new(message: impl Into<String>) -> Self {
        Self {
            denied: false,
            message: message.into(),
        }
    }
}

impl std::fmt::Display for PlatformError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl From<PlatformError> for io::Error {
    fn from(e: PlatformError) -> Self {
        io::Error::new(
            if e.denied {
                io::ErrorKind::PermissionDenied
            } else {
                io::ErrorKind::Other
            },
            e.message,
        )
    }
}

pub type Result<T> = std::result::Result<T, PlatformError>;

/// One argument of a call.
#[derive(Clone, Copy, Debug)]
pub enum Arg<'a> {
    Int(i32),
    Long(i64),
    Bool(bool),
    Text(&'a str),
    Null,
    Bytes(&'a [u8]),
}

/// The calls that take plain values and give nothing, a text, a number or bytes. The four functions
/// are the four return types; `name` is the method of `Platform`.
pub trait Platform: Send + Sync {
    fn act(&self, name: &str, args: &[Arg]) -> Result<()>;
    fn ask(&self, name: &str, args: &[Arg]) -> Result<bool>;
    fn text(&self, name: &str, args: &[Arg]) -> Result<String>;
    fn number(&self, name: &str, args: &[Arg]) -> Result<i32>;
    fn bytes(&self, name: &str, args: &[Arg]) -> Result<Option<Vec<u8>>>;
    /// The two directions of a socket handle.
    fn stream(self: Arc<Self>, handle: i32) -> Stream;
}

/// The typed calls.
#[derive(Clone)]
pub struct Phone(pub Arc<dyn Platform>);

#[derive(Clone, Debug, Default, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct Permissions {
    pub nearby: bool,
    pub scan: bool,
    pub post_notifications: bool,
    pub notification_access: bool,
    pub bluetooth_on: bool,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct PhoneInfo {
    pub model: String,
    pub brand: String,
    pub release: String,
    pub sdk: i32,
    pub build_id: String,
    pub own_package: String,
    pub language: String,
    pub country: String,
    pub script: String,
    pub variant: String,
    pub unicode_extension: String,
    pub version: String,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Zone {
    pub id: String,
    pub raw_offset: i32,
    pub offset_now: i32,
    pub offset_in_ten_days: i32,
    pub next_transition: Option<i64>,
}

#[derive(Clone, Debug, Deserialize)]
pub struct Bonded {
    pub address: String,
    /// The address takes a classic connection. False when Android cannot tell.
    #[serde(default)]
    pub fixed: bool,
    #[serde(default)]
    pub name: Option<String>,
}

#[derive(Clone, Debug, Default, Deserialize)]
pub struct InstalledApp {
    pub package: String,
    pub label: String,
    #[serde(default)]
    pub launcher: bool,
}

#[derive(Clone, Debug, Default, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct HealthStatus {
    pub provider: String,
    pub granted: i32,
    pub needed: i32,
    pub skin_temperature: bool,
}

impl Phone {
    /// Runs a call whose failure only the log needs to know.
    pub fn act(&self, name: &str, args: &[Arg]) {
        if let Err(e) = self.0.act(name, args) {
            log::error!("{name}: {e}");
        }
    }
    pub fn ask(&self, name: &str, args: &[Arg]) -> bool {
        self.0.ask(name, args).unwrap_or_else(|e| {
            log::error!("{name}: {e}");
            false
        })
    }
    pub fn read<T: DeserializeOwned>(&self, name: &str, args: &[Arg]) -> Result<T> {
        let text = self.0.text(name, args)?;
        serde_json::from_str(&text).map_err(|e| PlatformError::new(format!("{name}: {e}")))
    }
    fn read_or_default<T: DeserializeOwned + Default>(&self, name: &str) -> T {
        self.read(name, &[]).unwrap_or_else(|e| {
            log::error!("{name}: {e}");
            T::default()
        })
    }
    pub fn permissions(&self) -> Permissions {
        self.read_or_default("permissions")
    }
    pub fn info(&self) -> PhoneInfo {
        self.read_or_default("phone")
    }
    pub fn zone(&self) -> Zone {
        self.read_or_default("timeZone")
    }
    /// An error is not an empty list: the watch may well be paired.
    pub fn bonded(&self) -> Result<Vec<Bonded>> {
        self.read("bonded", &[])
    }
    pub fn installed_apps(&self) -> Vec<InstalledApp> {
        self.read_or_default("installedApps")
    }
    pub fn health_status(&self) -> HealthStatus {
        self.read_or_default("healthStatus")
    }
    pub fn icon(&self, package: &str, pixels: i32, format: &str) -> Option<Vec<u8>> {
        self.0
            .bytes("appIcon", &[Arg::Text(package), Arg::Int(pixels), Arg::Text(format)])
            .ok()
            .flatten()
    }
    pub fn close(&self, handle: i32) {
        self.act("close", &[Arg::Int(handle)]);
    }
}
