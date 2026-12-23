//! The phone's notifications on the watch, over Google's notification bridge ("bridger").
//! Evidence and wire format: docs/samsung/notification-bridge.md.
//!
//! The Android shell reports notifications as JSON to [`Source`]. It turns each one into an [`Item`],
//! and the [`Publisher`] keeps the items on the watch and brings back what the user does there.

mod content;
mod paths;
mod payload;
mod publisher;
mod rules;
mod source;

pub use content::{Action, Content, Image, Message, RemoteInput, Style, Text};
pub use paths::{decode, encode, item_path, parse_path, path_of_uri, percent_decode, ItemRef, ITEM_PREFIX};
pub use payload::{action_result, assets, item_payload, parse_action, ActionRequest};
pub use publisher::{ActionTarget, Host, Item, Publisher, Targets, RESULT_PATH, RPC_PATH};
pub use rules::AppRules;
pub use source::{alarm_item, dominant_color, item, parse, parse_all, wanted, AppName, Notification, Source};
