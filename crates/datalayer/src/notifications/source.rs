//! From what the Android shell reports to what goes to the watch. The JSON is the one of
//! docs/rust/contracts.md. The mapping follows the plugin's parser (`C0888fr`). The actions of the
//! wearable extender are left out on purpose.

use std::collections::HashMap;
use std::sync::Arc;

use serde::Deserialize;
use serde_json::Value;

use super::content::{Action, Content, Image, Message, RemoteInput, Style, Text};
use super::paths::item_path;
use super::payload::{assets, item_payload};
use super::publisher::{ActionTarget, Item, Publisher, Targets};
use super::rules::AppRules;
use crate::alarm::{rule, Actions, Alarms};

/// What the watch sends back for the content intent, and for an action before its index.
pub(super) const CONTENT_INTENT_ID: &str = "content";
pub(super) const ACTION_INTENT_PREFIX: &str = "a";

// Flags of `android.app.Notification`.
const ONGOING_EVENT: i32 = 0x2;
const ONLY_ALERT_ONCE: i32 = 0x8;
const FOREGROUND_SERVICE: i32 = 0x40;
const LOCAL_ONLY: i32 = 0x100;
const GROUP_SUMMARY: i32 = 0x200;

/// `NotificationManager.IMPORTANCE_DEFAULT`. A channel below it is silent on the phone.
const IMPORTANCE_DEFAULT: i32 = 3;

/// Whether a notification goes to the watch. Not ours, not ongoing, not one its app keeps on the phone,
/// not one of an app that is switched off, and not the controls of a media session, which the watch has
/// from the media bridge.
pub fn wanted(package: &str, flags: i32, template: Option<&str>, own_package: &str, rules: &AppRules) -> bool {
    let media = template.is_some_and(|t| t.ends_with("MediaStyle") || t.contains("MediaCustomViewStyle"));
    package != own_package && flags & (ONGOING_EVENT | FOREGROUND_SERVICE | LOCAL_ONLY) == 0 && !media && rules.allows(package)
}

/// A notification as the shell reports it. A removal has only the first four members.
#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Notification {
    pub package: String,
    pub id: i32,
    pub tag: Option<String>,
    pub key: String,
    pub post_time: i64,
    pub user_id: i32,
    pub work_profile: bool,
    pub flags: i32,
    pub template: Option<String>,
    group_key: String,
    group: Option<String>,
    category: Option<String>,
    color: i32,
    priority: i32,
    group_alert_behavior: i32,
    when: i64,
    vibrate: Option<Vec<i64>>,
    channel: Option<Channel>,
    title: RawText,
    text: RawText,
    sub_text: RawText,
    big_text: RawText,
    summary: RawText,
    lines: Vec<RawText>,
    conversation_title: RawText,
    is_group_conversation: bool,
    show_when: bool,
    chronometer: bool,
    chronometer_down: bool,
    progress: i32,
    progress_max: i32,
    progress_indeterminate: bool,
    content_intent: bool,
    actions: Vec<RawAction>,
    messages: Vec<RawMessage>,
    images: Images,
    small_is_vector: bool,
    app_color: Option<AppColor>,
}

#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(default)]
struct Channel {
    id: String,
    importance: i32,
    vibrates: bool,
    sound: bool,
    vibration: Option<Vec<i64>>,
}

/// `{html}` for a text with spans, `{plain}` for one without.
#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(default)]
struct RawText {
    html: Option<String>,
    plain: Option<String>,
}

impl RawText {
    fn text(&self) -> Option<Text> {
        let filled = |t: &&String| !t.is_empty();
        self.html
            .as_ref()
            .filter(filled)
            .map(|t| Text::styled(t))
            .or(self.plain.as_ref().filter(filled).map(|t| Text::plain(t)))
    }
}

#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct RawAction {
    title: RawText,
    intent: bool,
    allow_generated_replies: bool,
    inputs: Vec<RawInput>,
}

#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct RawInput {
    result_key: Option<String>,
    label: RawText,
    allow_free_form: bool,
    choices: Vec<String>,
}

#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct RawMessage {
    sender: RawText,
    sender_key: Option<String>,
    text: RawText,
    time: i64,
}

/// Each is an index in the images of the call.
#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(default)]
struct Images {
    app: Option<usize>,
    small: Option<usize>,
    large: Option<usize>,
    picture: Option<usize>,
}

/// The dominant color of the app's icon, or the ARGB pixels to find it in.
#[derive(Clone, Debug, PartialEq, Deserialize)]
#[serde(untagged)]
enum AppColor {
    Color(i64),
    Pixels(Vec<i64>),
}

/// One notification, posted or removed.
pub fn parse(json: &str) -> Result<Notification, serde_json::Error> {
    read(serde_json::from_str(json)?)
}

/// The array of every notification on the phone. One that does not read is left out, so it cannot hide
/// the others.
pub fn parse_all(json: &str) -> Result<Vec<Notification>, serde_json::Error> {
    let all: Vec<Value> = serde_json::from_str(json)?;
    Ok(all.into_iter().filter_map(|value| read(value).ok()).collect())
}

/// A null member means the same as a missing one.
fn read(mut value: Value) -> Result<Notification, serde_json::Error> {
    drop_nulls(&mut value);
    serde_json::from_value(value)
}

fn drop_nulls(value: &mut Value) {
    match value {
        Value::Object(members) => {
            members.retain(|_, v| !v.is_null());
            members.values_mut().for_each(drop_nulls);
        }
        Value::Array(items) => {
            items.retain(|v| !v.is_null());
            items.iter_mut().for_each(drop_nulls);
        }
        _ => {}
    }
}

impl Notification {
    /// [`wanted`] for this notification.
    pub fn wanted(&self, own_package: &str, rules: &AppRules) -> bool {
        wanted(&self.package, self.flags, self.template.as_deref(), own_package, rules)
    }

    /// The path of its item under this phone's node.
    pub fn path(&self, node: &str) -> String {
        item_path(node, &self.package, self.id, self.tag.as_deref(), Some(&self.key))
    }

    /// The category Android gives it (`Notification.category`).
    pub fn category(&self) -> Option<&str> {
        self.category.as_deref()
    }

    /// The id of its channel, when the listener could read one.
    pub fn channel_id(&self) -> Option<&str> {
        self.channel.as_ref().map(|c| c.id.as_str())
    }

    /// Its title as plain text, or its HTML when it has spans.
    pub fn title_text(&self) -> Option<String> {
        self.title.text().map(|t| t.raw.unwrap_or(t.html))
    }

    /// Whether an action takes a reply.
    pub fn takes_text(&self) -> bool {
        self.actions.iter().any(|a| !a.inputs.is_empty())
    }

    pub fn action_count(&self) -> usize {
        self.actions.len()
    }

    fn style(&self, messages: &[Message]) -> Style {
        match self.template.as_deref() {
            _ if !messages.is_empty() => Style::Messaging,
            Some("android.app.Notification$BigTextStyle") => Style::BigText,
            Some("android.app.Notification$InboxStyle") => Style::Inbox,
            Some("android.app.Notification$BigPictureStyle") => Style::BigPicture,
            _ if self.progress != 0 || self.progress_max != 0 || self.progress_indeterminate => Style::Progress,
            _ => Style::Standard,
        }
    }

    /// What goes to the watch. `images` are the images of the call, and `app_name` the app's label.
    pub fn content(&self, images: &[Image], app_name: &str) -> Content {
        let image = |index: Option<usize>| index.and_then(|i| images.get(i)).cloned();
        let messages: Vec<_> = self.messages.iter().filter_map(RawMessage::message).collect();
        let style = self.style(&messages);
        // The big styles put their big title in the title, and the stock writer sends it as both.
        let expanded = matches!(style, Style::BigText | Style::Inbox | Style::BigPicture);
        let title = self.title.text();

        let channel = self.channel.as_ref();
        let audible = channel.is_none_or(|c| c.importance >= IMPORTANCE_DEFAULT);
        let vibrates = channel.map_or(self.vibrate.is_some(), |c| c.vibrates);
        let vibration = self.vibrate.clone().or_else(|| channel.and_then(|c| c.vibration.clone()));

        Content {
            app_name: app_name.into(),
            style,
            big_title: title.clone().filter(|_| expanded),
            title,
            text: self.text.text(),
            sub_text: self.sub_text.text(),
            big_text: self.big_text.text().filter(|_| style == Style::BigText),
            summary: self.summary.text(),
            inbox_lines: self.lines.iter().filter_map(RawText::text).collect(),
            app_icon: image(self.images.app),
            small_icon: image(self.images.small),
            small_icon_is_vector: self.small_is_vector,
            large_icon: image(self.images.large),
            big_picture: image(self.images.picture).filter(|_| style == Style::BigPicture),
            app_icon_color: match &self.app_color {
                Some(AppColor::Color(color)) => *color as i32,
                Some(AppColor::Pixels(pixels)) => dominant_color(pixels.iter().map(|p| *p as u32)),
                None => 0,
            },
            when: if self.show_when { self.when } else { self.post_time },
            post_time: self.post_time,
            user_id: self.user_id,
            flags: self.flags,
            priority: self.priority,
            category: self.category.clone(),
            color: self.color,
            group_key: self.group_key.clone(),
            group: self.group.clone(),
            is_group_summary: self.flags & GROUP_SUMMARY != 0,
            group_alert_behavior: self.group_alert_behavior,
            only_alert_once: self.flags & ONLY_ALERT_ONCE != 0,
            vibrate: audible && vibrates,
            vibration: vibration.unwrap_or_default(),
            sound: audible && channel.is_some_and(|c| c.sound),
            chronometer: self.chronometer,
            chronometer_down: self.chronometer_down,
            is_work_profile: self.work_profile,
            content_intent_id: self.content_intent.then(|| CONTENT_INTENT_ID.into()),
            actions: self.actions.iter().enumerate().map(|(index, a)| a.action(index)).collect(),
            conversation_title: self.conversation_title.text(),
            is_group_conversation: self.is_group_conversation,
            messages,
            progress: Some(self.progress).filter(|p| *p > 0),
            progress_max: self.progress_max,
            progress_indeterminate: self.progress_indeterminate,
        }
    }

    fn targets(&self) -> Targets {
        let target = |a: &RawAction| ActionTarget {
            intent: a.intent,
            inputs: !a.inputs.is_empty(),
        };
        Targets {
            content_intent: self.content_intent,
            actions: self.actions.iter().map(target).collect(),
        }
    }
}

/// The item of a notification under this phone's node.
pub fn item(notification: &Notification, images: &[Image], node: &str, app_name: &str) -> Item {
    build(notification, images, node, app_name, false, notification.post_time)
}

/// The item of a ringing alarm, as of `first_post`, the first time the phone posted it. The card must
/// alert on the watch, whatever the clock app asked Android for: Clock You rings on a channel without
/// sound or vibration, and posts the alarm again as silent when its alert screen shows.
pub fn alarm_item(notification: &Notification, images: &[Image], node: &str, app_name: &str, first_post: i64) -> Item {
    build(notification, images, node, app_name, true, first_post)
}

fn build(notification: &Notification, images: &[Image], node: &str, app_name: &str, alarm: bool, post_time: i64) -> Item {
    let mut content = notification.content(images, app_name);
    if alarm {
        if !notification.show_when {
            content.when = post_time;
        }
        alert_always(&mut content, post_time);
    }
    Item {
        path: notification.path(node),
        payload: item_payload(&content, post_time),
        assets: assets(&content),
        targets: notification.targets(),
        alarm,
    }
}

/// A ringing alarm as a card: no group and no alert behavior, which the watch mutes for a silent post
/// (`GroupAlertBehaviorFilter`); no flags, so the card can be swiped away; a vibration, the one of the
/// watch's own settings, because the pattern of the phone is ignored for a notification that vibrates
/// (`WatchBridgedItemsController.shouldVibrate`); no sound, since the phone rings. `only_alert_once`
/// keeps a repost from alerting again.
fn alert_always(content: &mut Content, first_post: i64) {
    content.group = None;
    content.group_alert_behavior = 0;
    content.only_alert_once = true;
    content.is_group_summary = false;
    content.flags = 0;
    content.vibrate = true;
    content.vibration.clear();
    content.sound = false;
    content.post_time = first_post;
}

/// Looks up the label of a package.
pub type AppName = Box<dyn Fn(&str) -> Option<String> + Send + Sync>;

/// Feeds the [`Publisher`] with what the notification listener of the shell reports, and the
/// [`Alarms`](crate::alarm::Alarms) with the alarms among them.
pub struct Source {
    pub publisher: Arc<Publisher>,
    pub alarms: Arc<Alarms>,
    pub rules: Arc<AppRules>,
    pub own_package: String,
    /// The switch of the whole bridge. While it is off the apps that post are still remembered.
    pub enabled: Box<dyn Fn() -> bool + Send + Sync>,
    /// This phone's node.
    pub node: Box<dyn Fn() -> String + Send + Sync>,
    /// The label of an app, or `None` when the phone does not know it.
    pub app_name: AppName,
}

impl Source {
    /// Every notification now on the phone. Returns the keys of those that went to the watch: the shell
    /// keeps the actions of these only. The rule of each one is the normal rule, or the rule of the
    /// alarm table, which also counts while the bridge is off.
    pub fn listener_connected(&self, json: &str, images: &[Image]) -> Result<Vec<String>, serde_json::Error> {
        let all = parse_all(json)?;
        self.rules
            .note_seen(all.iter().map(|n| n.package.as_str()).filter(|p| *p != self.own_package));
        let (mut keys, mut live, mut alarms) = (Vec::new(), Vec::new(), Vec::new());
        for notification in all {
            match self.alarm(&notification) {
                Some(actions) => alarms.push((notification, actions)),
                None if (self.enabled)() && notification.wanted(&self.own_package, &self.rules) => {
                    keys.push(notification.key.clone());
                    live.push(self.item(&notification, images));
                }
                None => {}
            }
        }
        let now = self.alarms.listener_connected(alarms, images, &|package| self.name(package));
        keys.extend(now.keys);
        if (self.enabled)() {
            live.extend(now.cards);
            self.publisher.listener_ready(live);
        } else {
            // The bridge is off: what is on the watch stays there, the alarms alone follow the phone.
            self.publisher.alarms_ready(now.cards);
        }
        Ok(keys)
    }

    /// A notification was posted or updated. One that is not bridged, or not any more, goes from the watch.
    pub fn posted(&self, json: &str, images: &[Image]) -> Result<(), serde_json::Error> {
        let notification = parse(json)?;
        if notification.package == self.own_package {
            return Ok(());
        }
        self.rules.note_seen([notification.package.as_str()]);
        if let Some(actions) = self.alarm(&notification) {
            self.alarms
                .posted(&notification, actions, images, &self.name(&notification.package));
            return Ok(());
        }
        // One that rang is not an alarm any more.
        self.alarms.ended(&notification.key);
        if (self.enabled)() && notification.wanted(&self.own_package, &self.rules) {
            self.publisher.posted(self.item(&notification, images));
        } else {
            self.publisher.removed(&notification.path(&(self.node)()));
        }
        Ok(())
    }

    /// A notification was removed on the phone.
    pub fn removed(&self, json: &str) -> Result<(), serde_json::Error> {
        let notification = parse(json)?;
        self.alarms.ended(&notification.key);
        if (self.enabled)() {
            self.publisher.removed(&notification.path(&(self.node)()));
        }
        Ok(())
    }

    /// A ringing alarm of a known app, while Alarms is on.
    fn alarm(&self, notification: &Notification) -> Option<Actions> {
        self.alarms.is_on().then(|| rule::alarm(notification)).flatten()
    }

    fn item(&self, notification: &Notification, images: &[Image]) -> Item {
        item(notification, images, &(self.node)(), &self.name(&notification.package))
    }

    fn name(&self, package: &str) -> String {
        (self.app_name)(package).unwrap_or_else(|| package.into())
    }
}

impl RawMessage {
    fn message(&self) -> Option<Message> {
        let text = Some(self.text.text()?);
        Some(Message {
            sender: self.sender.text(),
            sender_key: self.sender_key.clone(),
            text,
            time: self.time,
        })
    }
}

impl RawAction {
    fn action(&self, index: usize) -> Action {
        let input = |i: &RawInput| {
            Some(RemoteInput {
                result_key: i.result_key.clone()?,
                label: i.label.text(),
                allow_free_form: i.allow_free_form,
                choices: i.choices.clone(),
            })
        };
        Action {
            title: self.title.text(),
            intent_id: self.intent.then(|| format!("{ACTION_INTENT_PREFIX}{index}")),
            remote_inputs: self.inputs.iter().filter_map(input).collect(),
            allow_generated_replies: self.allow_generated_replies,
        }
    }
}

/// The color most of the ARGB `pixels` share, with 5 bits to a channel so that shades of a color count
/// together. See-through pixels do not count. 0 when there is none, which the watch takes as no color.
pub fn dominant_color(pixels: impl IntoIterator<Item = u32>) -> i32 {
    let mut counts = HashMap::new();
    let mut best = (0, 0);
    for pixel in pixels.into_iter().filter(|p| p >> 24 >= 128) {
        let shade = pixel & 0xf8f8f8;
        let count = counts.entry(shade).or_insert(0);
        *count += 1;
        if *count > best.0 {
            best = (*count, shade);
        }
    }
    // The high bits of a channel fill its low ones, so that white stays white.
    (best.1 | (best.1 >> 5 & 0x070707)) as i32
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bundle::Read;
    use openbridge_transport::proto::DataBundle;
    use openbridge_transport::MemoryStore;
    use prost::Message as _;
    use serde_json::json;

    fn notification(members: Value) -> Notification {
        let mut value = json!({
            "package": "org.example", "id": 7, "key": "0|org.example|7|null|10123", "postTime": 10,
            "groupKey": "g", "title": {"plain": "Title"}, "text": {"plain": "Text"}, "tag": null,
        });
        value.as_object_mut().unwrap().extend(members.as_object().unwrap().clone());
        parse(&value.to_string()).unwrap()
    }

    fn content(members: Value) -> Content {
        notification(members).content(&[], "Example")
    }

    fn style(name: &str) -> String {
        format!("android.app.Notification${name}")
    }

    #[test]
    fn some_notifications_stay_on_the_phone() {
        let rules = AppRules::new(Arc::new(MemoryStore::default()));
        rules.set_allowed("org.example.off", false);
        let wanted = |package: &str, flags, template: Option<&str>| wanted(package, flags, template, "org.openbridge", &rules);
        assert!(wanted(
            "org.example",
            0x10 | GROUP_SUMMARY | ONLY_ALERT_ONCE,
            Some(&style("BigTextStyle"))
        ));
        assert!(!wanted("org.openbridge", 0, None));
        assert!(!wanted("org.example.off", 0, None));
        for flag in [ONGOING_EVENT, FOREGROUND_SERVICE, LOCAL_ONLY] {
            assert!(!wanted("org.example", flag, None), "{flag:#x}");
        }
        for media in [style("MediaStyle"), style("DecoratedMediaCustomViewStyle")] {
            assert!(!wanted("org.example", 0, Some(&media)), "{media}");
        }
        assert!(!notification(json!({"flags": 2})).wanted("org.openbridge", &rules));
    }

    #[test]
    fn the_style_follows_the_messages_the_template_and_the_progress() {
        let message = json!([{"sender": {"plain": "Ann"}, "senderKey": "ann", "text": {"plain": "hello"}, "time": 99}]);
        let big_text = style("BigTextStyle");
        let chat = content(json!({"messages": message, "template": big_text, "bigText": {"plain": "long"}}));
        assert_eq!((chat.style, chat.messages.len(), chat.big_text), (Style::Messaging, 1, None));
        assert_eq!(chat.messages[0].sender, Some(Text::plain("Ann")));
        let picture_only = json!([{"sender": {"plain": "Ann"}, "text": null, "time": 1}]);
        assert_eq!(
            content(json!({"messages": picture_only})).style,
            Style::Standard,
            "a message without a text"
        );

        let big = content(json!({"template": big_text, "bigText": {"html": "<b>long</b>"}}));
        assert_eq!((big.style, big.big_text), (Style::BigText, Some(Text::styled("<b>long</b>"))));
        assert_eq!((big.title.clone(), big.big_title), (big.title.clone(), big.title));
        let inbox = content(json!({"template": style("InboxStyle"), "lines": [{"plain": "a"}, {"plain": ""}, null]}));
        assert_eq!((inbox.style, inbox.inbox_lines), (Style::Inbox, vec![Text::plain("a")]));
        assert_eq!(content(json!({"template": style("BigPictureStyle")})).style, Style::BigPicture);

        let progress = content(json!({"progress": 20, "progressMax": 100}));
        assert_eq!(
            (progress.style, progress.progress, progress.progress_max),
            (Style::Progress, Some(20), 100)
        );
        let endless = content(json!({"progressIndeterminate": true}));
        assert_eq!((endless.style, endless.progress), (Style::Progress, None));
        let standard = content(json!({"bigText": {"plain": "long"}}));
        assert_eq!(
            (standard.style, standard.big_text, standard.big_title),
            (Style::Standard, None, None)
        );
    }

    #[test]
    fn the_watch_is_as_loud_as_the_phone() {
        let alert = |members| {
            let c = content(members);
            (c.vibrate, c.sound, c.vibration)
        };
        let channel = |importance: i32, vibrates: bool, sound: bool| json!({"channel": {"importance": importance, "vibrates": vibrates, "sound": sound, "vibration": [0, 50]}});
        assert_eq!(alert(channel(3, true, true)), (true, true, vec![0, 50]));
        assert_eq!(alert(channel(4, false, true)), (false, true, vec![0, 50]));
        assert_eq!(alert(channel(2, true, true)), (false, false, vec![0, 50]), "a silent channel");
        // Without a channel only a pattern of the notification itself vibrates.
        assert_eq!(alert(json!({"channel": null, "vibrate": [0, 9]})), (true, false, vec![0, 9]));
        assert_eq!(alert(json!({"vibrate": null})), (false, false, vec![]));
        let both = json!({"vibrate": [1, 2], "channel": {"importance": 3, "vibrates": true, "vibration": null}});
        assert_eq!(alert(both), (true, false, vec![1, 2]));
    }

    #[test]
    fn the_flags_the_time_and_the_intents_are_taken_over() {
        let c = content(json!({
            "flags": GROUP_SUMMARY | ONLY_ALERT_ONCE, "when": 5, "showWhen": true, "contentIntent": true,
            "workProfile": true, "userId": 10, "color": -65536, "category": "msg",
            "actions": [
                {"title": {"plain": "Reply"}, "intent": true, "allowGeneratedReplies": true,
                 "inputs": [{"resultKey": "r", "label": {"plain": "Say it"}, "allowFreeForm": true, "choices": ["Yes", null]}, {"resultKey": null}]},
                {"title": null, "intent": false, "inputs": null}
            ],
        }));
        assert!(c.is_group_summary && c.only_alert_once && c.is_work_profile);
        assert_eq!((c.when, c.post_time, c.user_id, c.color), (5, 10, 10, -65536));
        assert_eq!(c.content_intent_id.as_deref(), Some("content"));
        assert_eq!(c.actions[0].intent_id.as_deref(), Some("a0"));
        assert_eq!(c.actions[0].remote_inputs.len(), 1);
        assert_eq!(c.actions[0].remote_inputs[0].choices, ["Yes"]);
        assert_eq!(c.actions[1], Action::default());
        let hidden = content(json!({"when": 5, "showWhen": false}));
        assert_eq!((hidden.when, hidden.content_intent_id), (10, None), "the post time");
    }

    #[test]
    fn the_item_has_its_path_images_and_targets() {
        let n = notification(json!({
            "tag": "t:1", "images": {"app": 1, "small": 0, "large": 9, "picture": 2}, "appColor": 0xff0033,
            "smallIsVector": true, "contentIntent": true, "actions": [{"intent": true, "inputs": [{"resultKey": "r"}]}],
        }));
        let images: Vec<Image> = [b"small", b"app  ", b"photo"].map(|i| Image::from(&i[..])).into();
        let item = item(&n, &images, "a1b2c3d4", "Example");
        assert_eq!(
            item.path,
            "/bridger/stream_item:a1b2c3d4:org.example:7:t~3A1:0~7Corg.example~7C7~7Cnull~7C10123"
        );
        assert_eq!(
            item.assets,
            [images[1].clone(), images[0].clone()],
            "no picture without the picture style"
        );
        let b = DataBundle::decode(&item.payload[..]).unwrap();
        assert_eq!(
            (b.asset("app_icon"), b.asset("icon"), b.asset("large_icon")),
            (Some(0), Some(1), None)
        );
        assert_eq!(b.int("appIconDominantColor"), Some(0xff0033));
        assert_eq!((b.long("revision"), b.string("app_name")), (Some(10), Some("Example")));
        let targets = Targets {
            content_intent: true,
            actions: vec![ActionTarget {
                intent: true,
                inputs: true,
            }],
        };
        assert_eq!(item.targets, targets);
    }

    #[test]
    fn a_removal_names_the_item_of_the_post() {
        let removed = parse(r#"{"package":"org.example","id":7,"tag":null,"key":"0|org.example|7|null|10123"}"#);
        assert_eq!(removed.unwrap().path("n"), notification(json!({})).path("n"));
    }

    #[test]
    fn one_unreadable_notification_does_not_hide_the_others() {
        let all = parse_all(r#"[{"package":"a"},{"package":5},{"package":"b"}]"#).unwrap();
        assert_eq!(all.iter().map(|n| n.package.as_str()).collect::<Vec<_>>(), ["a", "b"]);
        assert!(parse_all("{}").is_err());
    }

    #[test]
    fn the_dominant_color_is_the_most_frequent_opaque_one() {
        let (red, near_red, blue, clear) = (0xffff0000, 0xfff80408, 0xff0000ff, 0x000000ff);
        assert_eq!(
            dominant_color([red, near_red, blue, clear, clear]),
            0xff0000,
            "shades count together"
        );
        assert_eq!(dominant_color([blue, blue, red]), 0x0000ff);
        assert_eq!(dominant_color([0xffffffff]), 0xffffff);
        assert_eq!(dominant_color([clear, clear]), 0);
        assert_eq!(dominant_color([]), 0);
        // The shell may send the pixels, signed as Kotlin has them.
        let c = content(json!({"appColor": [-65536, -65536, 255]}));
        assert_eq!(c.app_icon_color, 0xff0000);
    }

    struct NoHost;

    impl crate::notifications::Host for NoHost {
        fn dismiss(&self, _key: &str) {}
        fn run_action(&self, _key: &str, _index: i32, _inputs: &[(String, String)]) -> bool {
            false
        }
    }

    struct NoAlarmHost;

    impl crate::alarm::Host for NoAlarmHost {
        fn run_action(&self, _key: &str, _index: i32) -> bool {
            false
        }
        fn cancel(&self, _key: &str) {}
    }

    #[test]
    fn the_reports_of_the_shell_reach_the_watch() {
        use crate::alarm::{Alarms, Config, Job};
        use crate::testing::{log, seq_ids};
        use openbridge_transport::proto::SyncStart;
        use openbridge_transport::testkit::{FakeConnection, PHONE};
        use openbridge_transport::Listener;
        use std::sync::atomic::{AtomicBool, Ordering::SeqCst};

        let store = Arc::new(MemoryStore::default());
        let on = Arc::new(AtomicBool::new(true));
        let switch = on.clone();
        let publisher = Publisher::new(
            Arc::new(NoHost),
            || PHONE.into(),
            seq_ids(store.clone()),
            store.clone(),
            Arc::new(|| 1),
            log().0,
        );
        let alarms = Alarms::new(Config {
            publisher: publisher.clone(),
            host: Arc::new(NoAlarmHost),
            executor: Arc::new(|job: Job| job()),
            connection: Box::new(|| None),
            store: store.clone(),
            clock: Arc::new(|| 1),
            offset: Box::new(|| 0),
            on: Box::new(|| true),
            alert: Box::new(|| true),
            card: Box::new(|| true),
            node: Box::new(|| PHONE.into()),
            log: log().0,
            changed: Box::new(|_| {}),
        });
        let source = Source {
            publisher: publisher.clone(),
            alarms,
            rules: Arc::new(AppRules::new(store)),
            own_package: "org.openbridge".into(),
            enabled: Box::new(move || switch.load(SeqCst)),
            node: Box::new(|| PHONE.into()),
            app_name: Box::new(|package| (package == "org.example.a").then(|| "App A".into())),
        };
        let conn = FakeConnection::new();
        publisher.on_sync_start(&conn.conn(), &SyncStart::default());
        let sent = || {
            let items = conn.items();
            conn.clear();
            let name = |data: &[u8]| DataBundle::decode(data).unwrap().string("app_name").map(String::from);
            items.iter().map(|i| (i.deleted(), name(i.data()))).collect::<Vec<_>>()
        };
        let post = |package: &str, flags: i32| json!({"package": package, "key": package, "flags": flags}).to_string();

        let (a, b) = (post("org.example.a", 0), post("org.example.b", 0));
        let own = post("org.openbridge", 0);
        let keys = source.listener_connected(&format!("[{a},{b},{own}]"), &[]).unwrap();
        assert_eq!(keys, ["org.example.a", "org.example.b"]);
        assert_eq!(sent(), [(false, Some("App A".into())), (false, Some("org.example.b".into()))]);

        // It turned into an ongoing one, which stays on the phone.
        source.posted(&post("org.example.b", ONGOING_EVENT), &[]).unwrap();
        assert_eq!(sent(), [(true, None)]);
        // The app was switched off: the next list goes without it.
        assert!(source.rules.set_allowed("org.example.a", false));
        assert!(source.listener_connected(&format!("[{a}]"), &[]).unwrap().is_empty());
        assert_eq!(sent(), [(true, None)]);

        source.posted(&post("org.example.c", 0), &[]).unwrap();
        source.removed(&post("org.example.c", 0)).unwrap();
        assert_eq!(sent().len(), 2);
        source.posted(&own, &[]).unwrap();
        on.store(false, SeqCst);
        source.posted(&post("org.example.d", 0), &[]).unwrap();
        assert!(sent().is_empty());
        let seen: Vec<_> = source.rules.seen_apps().into_iter().collect();
        assert_eq!(seen, ["org.example.a", "org.example.b", "org.example.c", "org.example.d"]);
        assert!(source.posted("junk", &[]).is_err());
    }
}
