//! One notification as plain data, before it becomes the payload of a data item.

use std::sync::Arc;

/// A small picture, PNG from the shell. The stock plugin sends lossless WebP, and the watch reads both.
pub type Image = Arc<[u8]>;

/// A text in the two forms the stock phone sends. The watch shows `raw` when it is there and renders
/// `html` otherwise.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Text {
    pub html: String,
    pub raw: Option<String>,
}

impl Text {
    /// A text without spans. Its HTML form breaks lines with `<br>`.
    pub fn plain(text: &str) -> Self {
        let html = text.replace("\r\n", "\n").replace(['\r', '\n'], "<br>");
        Self {
            html,
            raw: Some(text.into()),
        }
    }
    /// A styled text, already HTML.
    pub fn styled(html: &str) -> Self {
        Self {
            html: html.into(),
            raw: None,
        }
    }
}

/// The styles of the wire format, with their `notification_style`.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Style {
    #[default]
    Standard = 1,
    BigPicture = 2,
    BigText = 3,
    Inbox = 7,
    Messaging = 9,
    Progress = 10,
}

/// A reply field of an action.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct RemoteInput {
    pub result_key: String,
    pub label: Option<Text>,
    pub allow_free_form: bool,
    pub choices: Vec<String>,
}

/// An action. The watch sends `intent_id` back when the user taps it.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Action {
    pub title: Option<Text>,
    pub intent_id: Option<String>,
    pub remote_inputs: Vec<RemoteInput>,
    pub allow_generated_replies: bool,
}

/// One message of a conversation.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Message {
    pub sender: Option<Text>,
    pub sender_key: Option<String>,
    pub text: Option<Text>,
    pub time: i64,
}

/// What goes into the data item of one notification.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Content {
    /// The label of the app, which the watch shows as the source.
    pub app_name: String,
    pub style: Style,
    pub title: Option<Text>,
    pub text: Option<Text>,
    pub sub_text: Option<Text>,
    pub big_title: Option<Text>,
    pub big_text: Option<Text>,
    pub summary: Option<Text>,
    pub inbox_lines: Vec<Text>,
    /// At most 56 pixels on a side, as in the stock plugin.
    pub app_icon: Option<Image>,
    /// The status bar icon, at most 40 pixels.
    pub small_icon: Option<Image>,
    pub small_icon_is_vector: bool,
    /// At most 48 pixels.
    pub large_icon: Option<Image>,
    /// The picture of a big picture style, at most 320 pixels.
    pub big_picture: Option<Image>,
    /// The watch colors the notification with it. 0 is none.
    pub app_icon_color: i32,
    /// `Notification.when` when the notification shows it, else the post time.
    pub when: i64,
    pub post_time: i64,
    pub user_id: i32,
    pub flags: i32,
    pub priority: i32,
    pub category: Option<String>,
    pub color: i32,
    pub group_key: String,
    pub group: Option<String>,
    pub is_group_summary: bool,
    pub group_alert_behavior: i32,
    pub only_alert_once: bool,
    pub vibrate: bool,
    pub vibration: Vec<i64>,
    pub sound: bool,
    pub chronometer: bool,
    pub chronometer_down: bool,
    pub is_work_profile: bool,
    /// Set when a tap opens something on the phone.
    pub content_intent_id: Option<String>,
    pub actions: Vec<Action>,
    pub conversation_title: Option<Text>,
    pub is_group_conversation: bool,
    pub messages: Vec<Message>,
    pub progress: Option<i32>,
    pub progress_max: i32,
    pub progress_indeterminate: bool,
}
