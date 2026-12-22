//! The `DataBundle` payloads of the bridge: the item of a notification, the RPC of an action, its result.
//!
//! Keys and types follow the plugin's writer (`zzewl`, `C0333Pr`) and the watch's readers
//! (`WatchBridgedItemsController`, `DataMapToStreamItemConverter`, `WatchBridgerHandler`). Where the two
//! use different keys for one thing (inbox lines, progress, vibration), both are written.

use openbridge_transport::proto::DataBundle;
use prost::Message as _;

use super::content::{Action, Content, Image, RemoteInput, Style, Text};
use super::paths::{parse_path, ItemRef};
use crate::bundle::{Read, Writer};

const INVOCATION_ID: &str = "com.google.android.clockwork.actions.RpcWithCallback.invocation_id";
const RESULT: &str = "com.google.android.clockwork.actions.RpcWithCallback.result";
const SUCCESSFUL: &str = "com.google.android.clockwork.actions.RpcWithCallback.successful";
const MESSAGE_ID: &str = "com.google.android.clockwork.actions.RpcWithCallback.message_id";

/// `Notification.DEFAULT_VIBRATE`, the only bit of `defaults` the plugin writes.
const DEFAULT_VIBRATE: i32 = 2;

/// One pulse, for a notification that alerts without a pattern of its own.
const DEFAULT_VIBRATION: [i64; 2] = [0, 250];

/// The images of `content` in the order the payload refers to them. The payload names an image by its
/// index here, and the watch looks the asset up under that index as a decimal string.
pub fn assets(content: &Content) -> Vec<Image> {
    [&content.app_icon, &content.small_icon, &content.large_icon, &content.big_picture]
        .into_iter()
        .flatten()
        .cloned()
        .collect()
}

/// The payload of a notification. `revision` rises when it changes; the post time does that.
pub fn item_payload(c: &Content, revision: i64) -> Vec<u8> {
    let mut w = Writer::new()
        .long("when", c.when)
        .long("post_time_millis", c.post_time)
        .boolean("show_when", true)
        .string("app_name", c.app_name.as_str())
        .string("group_key", c.group_key.as_str())
        .boolean("is_group_summary", c.is_group_summary)
        .int("color", c.color)
        .boolean("has_content_intent", c.content_intent_id.is_some())
        .int("notification_flags", c.flags)
        .int("user_id", c.user_id)
        .string("group", c.group.as_deref())
        .boolean("only_alert_once", c.only_alert_once)
        .boolean("is_work_profile", c.is_work_profile)
        .boolean("is_emergency", false)
        .boolean("is_small_icon_vector_drawable", c.small_icon_is_vector)
        .long("revision", revision);
    w = text(w, "title", &c.title);
    w = text(w, "sub_text", &c.sub_text)
        .int("defaults", c.vibrate.then_some(DEFAULT_VIBRATE))
        .string("content_intent_id", c.content_intent_id.as_deref())
        .bundles("actions", c.actions.iter().map(action).collect())
        .bundles("wearable_actions", vec![]);
    let mut images = 0;
    for (key, image) in [("app_icon", &c.app_icon), ("icon", &c.small_icon), ("large_icon", &c.large_icon)] {
        if image.is_some() {
            w = w.asset(key, images);
            images += 1;
        }
    }
    w = w
        .int("group_alert_behavior", c.group_alert_behavior)
        .string("category", c.category.as_deref())
        .int("notification_style", c.style as i32);
    if c.style != Style::Messaging {
        w = text(w, "text", &c.text);
    }
    w = match c.style {
        Style::Standard => w,
        Style::BigText => text(text(w, "big_text", &c.big_text), "big_title", &c.big_title),
        Style::BigPicture => {
            text(text(w, "big_title", &c.big_title), "summary", &c.summary).asset("big_picture", c.big_picture.as_ref().map(|_| images))
        }
        Style::Inbox => {
            let html: Vec<_> = c.inbox_lines.iter().map(|l| l.html.clone()).collect();
            let raw: Vec<_> = c.inbox_lines.iter().map(|l| l.raw.as_deref().unwrap_or(&l.html)).collect();
            let w = w
                .string("big_text_html", html.join("<br><br>").as_str())
                .string("big_text_raw", raw.join("\n\n").as_str());
            text(w, "big_title", &c.big_title).strings("inbox_lines", html)
        }
        Style::Messaging => text(w, "conversation_title", &c.conversation_title)
            .boolean("is_group_conversation", c.is_group_conversation)
            .bundles("messages", c.messages.iter().map(message).collect()),
        Style::Progress => w
            .int("progress_int", c.progress)
            .int("progress_max", c.progress_max)
            .boolean("is_progress_indeterminate", c.progress_indeterminate)
            .boolean("is_styled_by_progress", false)
            .float("progress", c.progress.map(|p| p as f32))
            .boolean("progressIndeterminate", c.progress_indeterminate),
    };
    // Keys the watch reads and the plugin of the capture does not write.
    let vibration = if c.vibration.is_empty() {
        DEFAULT_VIBRATION.into()
    } else {
        c.vibration.clone()
    };
    w.int("priority", c.priority)
        .boolean("uses_chronometer", c.chronometer)
        .boolean("chronometer_count_down", c.chronometer_down)
        .boolean("has_sound", c.sound.then_some(true))
        .longs("vibrate", (c.vibrate || c.sound).then_some(vibration))
        .int(
            "appIconDominantColor",
            (c.app_icon.is_some() && c.app_icon_color != 0).then_some(c.app_icon_color),
        )
        .encode()
}

/// `<prefix>_html`, and `<prefix>_raw` when the text is plain.
fn text(w: Writer, prefix: &str, value: &Option<Text>) -> Writer {
    let Some(value) = value else { return w };
    w.string(&format!("{prefix}_html"), value.html.as_str())
        .string(&format!("{prefix}_raw"), value.raw.as_deref())
}

fn message(m: &super::content::Message) -> DataBundle {
    let w = text(Writer::new(), "message_sender", &m.sender).string("message_sender_key", m.sender_key.as_deref());
    text(w, "message_text", &m.text).long("message_timestamp", m.time).build()
}

fn html(text: &Option<Text>) -> Option<&str> {
    text.as_ref().map(|t| t.html.as_str())
}

fn action(a: &Action) -> DataBundle {
    Writer::new()
        .string("title_html", html(&a.title))
        .string("intent_id", a.intent_id.as_deref())
        .boolean("allow_generated_replies", a.allow_generated_replies)
        .bundles("remote_inputs", a.remote_inputs.iter().map(remote_input).collect())
        .boolean("action_inline", false)
        .boolean("action_launches_activity", false)
        .boolean("remote_content_intent", false)
        .build()
}

fn remote_input(input: &RemoteInput) -> DataBundle {
    Writer::new()
        .string("return_key", input.result_key.as_str())
        .boolean("allowFreeFormInput", input.allow_free_form)
        .strings("choices_html", (!input.choices.is_empty()).then(|| input.choices.clone()))
        .string("label_html", html(&input.label))
        .build()
}

/// An action the user tapped on the watch.
#[derive(Clone, Debug, PartialEq)]
pub struct ActionRequest {
    /// The path of the item, and its parts when it is one.
    pub path: String,
    pub item: Option<ItemRef>,
    pub intent_id: Option<String>,
    pub index: i32,
    /// An action of the wearable extender. OpenBridge sends none.
    pub is_wearable: bool,
    /// (result key, text typed on the watch).
    pub inputs: Vec<(String, String)>,
    pub invocation_id: Option<String>,
}

/// The body of a `/bridger/rpc`, or `None` when it is not a bridged action.
pub fn parse_action(data: &[u8]) -> Option<ActionRequest> {
    let bundle = DataBundle::decode(data).ok()?;
    if bundle.string("rpc_command") != Some("bridged_action") {
        return None;
    }
    let path = bundle.string("remote_stream_item_id").unwrap_or_default();
    let results = bundle.bundle("remote_input_results").unwrap_or_default();
    let input = |key: &str| {
        let value = results.bundle(key)?;
        let text = value.string("string_result").or(value.string("char_sequence_html"))?;
        Some((key.to_string(), text.to_string()))
    };
    Some(ActionRequest {
        path: path.into(),
        item: parse_path(path),
        intent_id: bundle.string("intent_id").map(Into::into),
        index: bundle.int("action_index").unwrap_or(0),
        is_wearable: bundle.boolean("is_wearable_action").unwrap_or(false),
        inputs: results.field.iter().filter_map(|f| input(f.name())).collect(),
        invocation_id: bundle.string(INVOCATION_ID).map(Into::into),
    })
}

/// The `/bridger/result` body for a request.
pub fn action_result(invocation_id: Option<&str>, successful: bool) -> Vec<u8> {
    let result = Writer::new().boolean(SUCCESSFUL, successful).int(MESSAGE_ID, 1).build();
    Writer::new().string(INVOCATION_ID, invocation_id).bundle(RESULT, result).encode()
}

#[cfg(test)]
mod tests {
    use super::super::content::Message;
    use super::super::paths::item_path;
    use super::*;

    fn image(byte: u8) -> Option<Image> {
        Some(Image::from([byte]))
    }

    fn payload(c: &Content) -> DataBundle {
        DataBundle::decode(&item_payload(c, 10)[..]).unwrap()
    }

    fn plain(text: &str) -> Option<Text> {
        Some(Text::plain(text))
    }

    #[test]
    fn an_image_is_named_by_its_index_among_the_assets() {
        let all = Content {
            app_icon: image(1),
            small_icon: image(2),
            small_icon_is_vector: true,
            large_icon: image(3),
            app_icon_color: 0xff0033,
            ..Default::default()
        };
        let b = payload(&all);
        assert_eq!(
            (b.asset("app_icon"), b.asset("icon"), b.asset("large_icon")),
            (Some(0), Some(1), Some(2))
        );
        assert_eq!(b.asset("big_picture"), None);
        assert_eq!(b.boolean("is_small_icon_vector_drawable"), Some(true));
        assert_eq!(b.int("appIconDominantColor"), Some(0xff0033));
        assert_eq!(assets(&all).iter().map(|i| i[0]).collect::<Vec<_>>(), [1, 2, 3]);

        // An image that is not there leaves no gap.
        let two = Content { app_icon: None, ..all };
        let b = payload(&two);
        assert_eq!(
            (b.asset("app_icon"), b.asset("icon"), b.asset("large_icon")),
            (None, Some(0), Some(1))
        );
        assert_eq!(b.int("appIconDominantColor"), None, "no color without an app icon");
        assert_eq!(assets(&two).len(), 2);

        let picture = Content {
            style: Style::BigPicture,
            app_icon: image(1),
            big_picture: image(4),
            ..Default::default()
        };
        assert_eq!(payload(&picture).asset("big_picture"), Some(1));
        assert_eq!(assets(&picture).iter().map(|i| i[0]).collect::<Vec<_>>(), [1, 4]);
    }

    #[test]
    fn the_payload_has_the_keys_the_watch_reads() {
        let reply = Action {
            title: plain("Reply"),
            intent_id: Some("a0".into()),
            remote_inputs: vec![RemoteInput {
                result_key: "reply".into(),
                label: plain("Say it"),
                allow_free_form: true,
                choices: vec!["Yes".into(), "No".into()],
            }],
            allow_generated_replies: true,
        };
        let b = payload(&Content {
            app_name: "Example".into(),
            title: plain("Hi\nthere"),
            text: plain("Body <b>"),
            sub_text: Some(Text::styled("<i>sub</i>")),
            when: 5,
            post_time: 10,
            flags: 8,
            priority: 1,
            category: Some("msg".into()),
            color: -0x10000,
            group_key: "0|org.example|g|null|10123".into(),
            group: Some("g".into()),
            is_group_summary: true,
            only_alert_once: true,
            vibrate: true,
            sound: true,
            content_intent_id: Some("content".into()),
            actions: vec![reply],
            ..Default::default()
        });
        for (key, value) in [("when", 5), ("post_time_millis", 10), ("revision", 10)] {
            assert_eq!(b.long(key), Some(value), "{key}");
        }
        for (key, value) in [
            ("color", -0x10000),
            ("notification_flags", 8),
            ("priority", 1),
            ("defaults", 2),
            ("notification_style", 1),
        ] {
            assert_eq!(b.int(key), Some(value), "{key}");
        }
        for (key, value) in [
            ("show_when", true),
            ("is_group_summary", true),
            ("has_content_intent", true),
            ("only_alert_once", true),
            ("has_sound", true),
            ("is_emergency", false),
            ("is_work_profile", false),
        ] {
            assert_eq!(b.boolean(key), Some(value), "{key}");
        }
        for (key, value) in [
            ("app_name", Some("Example")),
            ("group_key", Some("0|org.example|g|null|10123")),
            ("content_intent_id", Some("content")),
            ("category", Some("msg")),
            ("group", Some("g")),
            ("title_html", Some("Hi<br>there")),
            ("title_raw", Some("Hi\nthere")),
            ("text_html", Some("Body <b>")),
            ("text_raw", Some("Body <b>")),
            ("sub_text_html", Some("<i>sub</i>")),
            // The watch renders the HTML of a styled text only when there is no raw form.
            ("sub_text_raw", None),
        ] {
            assert_eq!(b.string(key), value, "{key}");
        }
        assert_eq!(b.longs("vibrate").unwrap(), [0, 250]);

        let action = &b.bundles("actions").unwrap()[0];
        assert_eq!(action.string("title_html"), Some("Reply"));
        assert_eq!(action.string("intent_id"), Some("a0"));
        assert_eq!(action.boolean("allow_generated_replies"), Some(true));
        assert_eq!(action.boolean("remote_content_intent"), Some(false));
        let input = &action.bundles("remote_inputs").unwrap()[0];
        assert_eq!(input.string("return_key"), Some("reply"));
        assert_eq!(input.boolean("allowFreeFormInput"), Some(true));
        assert_eq!(input.strings("choices_html").unwrap(), ["Yes", "No"]);
        assert_eq!(input.string("label_html"), Some("Say it"));
        assert_eq!(b.bundles("wearable_actions"), Some(vec![]));
    }

    /// The order of the Kotlin app, which is the stock writer's with the additions at the end.
    #[test]
    fn the_keys_are_in_the_order_of_the_stock_writer() {
        let b = payload(&Content {
            style: Style::BigPicture,
            title: Some(Text::styled("t")),
            text: Some(Text::styled("t")),
            sub_text: Some(Text::styled("t")),
            big_title: Some(Text::styled("t")),
            summary: Some(Text::styled("t")),
            app_icon: image(1),
            small_icon: image(2),
            large_icon: image(3),
            big_picture: image(4),
            app_icon_color: 1,
            category: Some("c".into()),
            group: Some("g".into()),
            content_intent_id: Some("content".into()),
            vibrate: true,
            sound: true,
            ..Default::default()
        });
        let expected = "when post_time_millis show_when app_name group_key is_group_summary color has_content_intent \
             notification_flags user_id group only_alert_once is_work_profile is_emergency \
             is_small_icon_vector_drawable revision title_html sub_text_html defaults content_intent_id actions \
             wearable_actions app_icon icon large_icon group_alert_behavior category notification_style text_html \
             big_title_html summary_html big_picture priority uses_chronometer chronometer_count_down has_sound \
             vibrate appIconDominantColor";
        let keys: Vec<_> = b.field.iter().map(|f| f.name()).collect();
        assert_eq!(keys, expected.split_whitespace().collect::<Vec<_>>());
    }

    #[test]
    fn a_silent_notification_has_no_vibration_keys() {
        let b = payload(&Content::default());
        for key in ["vibrate", "defaults", "has_sound", "content_intent_id"] {
            assert!(b.value(key).is_none(), "{key}");
        }
        let sound = payload(&Content {
            sound: true,
            ..Default::default()
        });
        assert_eq!(sound.longs("vibrate").unwrap(), [0, 250]);
        let own = payload(&Content {
            vibrate: true,
            vibration: vec![0, 10, 20],
            ..Default::default()
        });
        assert_eq!(own.longs("vibrate").unwrap(), [0, 10, 20]);
    }

    #[test]
    fn each_style_writes_its_keys() {
        let chat = payload(&Content {
            style: Style::Messaging,
            text: plain("not sent: the messages have it"),
            conversation_title: plain("Team"),
            is_group_conversation: true,
            messages: vec![Message {
                sender: plain("Ann"),
                sender_key: Some("ann".into()),
                text: plain("hello"),
                time: 99,
            }],
            ..Default::default()
        });
        assert_eq!(chat.int("notification_style"), Some(9));
        assert_eq!(chat.string("text_raw"), None);
        assert_eq!(chat.string("conversation_title_raw"), Some("Team"));
        assert_eq!(chat.boolean("is_group_conversation"), Some(true));
        let message = &chat.bundles("messages").unwrap()[0];
        assert_eq!(message.string("message_sender_raw"), Some("Ann"));
        assert_eq!(message.string("message_sender_key"), Some("ann"));
        assert_eq!(message.string("message_text_raw"), Some("hello"));
        assert_eq!(message.long("message_timestamp"), Some(99));

        let progress = payload(&Content {
            style: Style::Progress,
            progress: Some(20),
            progress_max: 100,
            ..Default::default()
        });
        assert_eq!(progress.int("notification_style"), Some(10));
        assert_eq!((progress.int("progress_int"), progress.int("progress_max")), (Some(20), Some(100)));
        assert_eq!(progress.float("progress"), Some(20.0));

        let inbox = payload(&Content {
            style: Style::Inbox,
            big_title: plain("Two"),
            inbox_lines: vec![Text::plain("one"), Text::styled("<b>two</b>")],
            ..Default::default()
        });
        assert_eq!(inbox.int("notification_style"), Some(7));
        assert_eq!(inbox.string("big_text_html"), Some("one<br><br><b>two</b>"));
        assert_eq!(inbox.string("big_text_raw"), Some("one\n\n<b>two</b>"));
        assert_eq!(inbox.strings("inbox_lines").unwrap(), ["one", "<b>two</b>"]);
        assert_eq!(inbox.string("big_title_raw"), Some("Two"));

        let big = payload(&Content {
            style: Style::BigText,
            big_text: plain("long"),
            ..Default::default()
        });
        assert_eq!((big.int("notification_style"), big.string("big_text_raw")), (Some(3), Some("long")));
    }

    #[test]
    fn an_action_is_read_as_the_watch_sends_it_and_answered() {
        let path = item_path("n", "org.example", 7, None, Some("k"));
        // As `WatchBridgerHandler` builds it.
        let reply = Writer::new().string("string_result", "ok").build();
        let styled = Writer::new().string("char_sequence_html", "<b>x</b>").build();
        let body = Writer::new()
            .string("rpc_command", "bridged_action")
            .string("remote_stream_item_id", path.as_str())
            .int("action_index", 1)
            .boolean("is_wearable_action", false)
            .string("intent_id", "a1")
            .string(INVOCATION_ID, "1f")
            .bundle(
                "remote_input_results",
                Writer::new().bundle("reply", reply).bundle("other", styled).build(),
            )
            .encode();
        let request = parse_action(&body).unwrap();
        assert_eq!(request.path, path);
        assert_eq!(request.item.unwrap().key.as_deref(), Some("k"));
        assert_eq!(
            (request.intent_id.as_deref(), request.index, request.is_wearable),
            (Some("a1"), 1, false)
        );
        assert_eq!(request.inputs, [("reply".into(), "ok".into()), ("other".into(), "<b>x</b>".into())]);

        let result = DataBundle::decode(&action_result(request.invocation_id.as_deref(), true)[..]).unwrap();
        assert_eq!(result.string(INVOCATION_ID), Some("1f"));
        let inner = result.bundle(RESULT).unwrap();
        assert_eq!((inner.boolean(SUCCESSFUL), inner.int(MESSAGE_ID)), (Some(true), Some(1)));

        assert_eq!(parse_action(&Writer::new().string("rpc_command", "something_else").encode()), None);
        assert_eq!(parse_action(&[0xff]), None);
    }
}
