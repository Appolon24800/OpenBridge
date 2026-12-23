//! OpenBridge: the engine, the interface, and the calls to and from Android.

mod adapters;
mod advert;
mod applog;
mod developer;
mod devices;
mod diagnostics;
pub mod engine;
mod internet;
mod link;
pub mod platform;
mod presence;
mod settings;
mod text;
mod transfer;
pub mod view;

#[cfg(target_os = "android")]
mod android;
#[cfg(target_os = "android")]
#[path = "../../preview/src/theme.rs"]
mod theme;
#[cfg(target_os = "android")]
mod ui;

#[cfg(test)]
mod engine_tests;
