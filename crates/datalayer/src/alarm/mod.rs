//! The alarm module of the plugin on the phone: what the watch is told when an alarm rings, and what
//! the phone does with what the watch answers. Record: docs/samsung/alarm-bridge.md.
//!
//! [`rule`] says which notification is a ringing alarm, [`rings`] which ones ring now, and [`bridge`]
//! decides what the watch hears and does. [`messages`] holds the paths and the bytes.

pub mod bridge;
pub mod messages;
pub mod rings;
pub mod rule;

pub use bridge::{Alarms, Bridge, Change, Config, Executor, Host, Job, Now};
pub use messages::{
    alarm_item, capability, clock_package_info, noti_map, noti_map_record, record, records, started, stopped, CAPABILITY, DISMISS, SNOOZE,
    STARTED, STOPPED, WATCH_PREFIX,
};
pub use rings::{Ring, Rings};
pub use rule::{gate, Actions, CATEGORY};
