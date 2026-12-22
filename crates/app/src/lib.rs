//! OpenBridge: the engine, the interface, and the calls to and from Android.

mod adapters;
mod advert;
mod applog;
mod developer;
mod devices;
pub mod engine;
mod internet;
mod link;
pub mod platform;
mod settings;
mod text;
mod transfer;
pub mod view;

#[cfg(target_os = "android")]
mod android;

#[cfg(test)]
mod engine_tests;
