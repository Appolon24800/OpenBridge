//! The phone's media sessions and audio state, and the rules that do not depend on a protocol.

use std::cmp::Reverse;
use std::collections::HashSet;

use serde::de::{DeserializeOwned, IgnoredAny};
use serde::{Deserialize, Deserializer};
use serde_json::Value;

/// `android.media.session.PlaybackState`, its states and actions.
pub mod android {
    pub const STATE_NONE: i32 = 0;
    pub const STATE_STOPPED: i32 = 1;
    pub const STATE_PAUSED: i32 = 2;
    pub const STATE_PLAYING: i32 = 3;
    pub const STATE_FAST_FORWARDING: i32 = 4;
    pub const STATE_REWINDING: i32 = 5;
    pub const STATE_BUFFERING: i32 = 6;
    pub const STATE_ERROR: i32 = 7;
    pub const STATE_CONNECTING: i32 = 8;
    pub const STATE_SKIPPING_TO_PREVIOUS: i32 = 9;
    pub const STATE_SKIPPING_TO_NEXT: i32 = 10;

    pub const ACTION_STOP: i64 = 1;
    pub const ACTION_PAUSE: i64 = 1 << 1;
    pub const ACTION_PLAY: i64 = 1 << 2;
    pub const ACTION_REWIND: i64 = 1 << 3;
    pub const ACTION_SKIP_TO_PREVIOUS: i64 = 1 << 4;
    pub const ACTION_SKIP_TO_NEXT: i64 = 1 << 5;
    pub const ACTION_FAST_FORWARD: i64 = 1 << 6;
    pub const ACTION_SEEK_TO: i64 = 1 << 8;
    pub const ACTION_PLAY_PAUSE: i64 = 1 << 9;

    pub const KEY_PLAY_PAUSE: i32 = 85;
    pub const KEY_STOP: i32 = 86;
    pub const KEY_NEXT: i32 = 87;
    pub const KEY_PREVIOUS: i32 = 88;
    pub const KEY_REWIND: i32 = 89;
    pub const KEY_FAST_FORWARD: i32 = 90;
    pub const KEY_PLAY: i32 = 126;
    pub const KEY_PAUSE: i32 = 127;
}
use android::*;

/// One active media session of the phone, as `Platform.mediaSessions()` reports it.
#[derive(Clone, Debug, PartialEq, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Session {
    /// Numbers the controller for the life of the process.
    pub token: i64,
    pub package: String,
    pub label: String,
    /// `PlaybackState.getState()`.
    pub state: i32,
    /// In ms, -1 when unknown.
    pub position: i64,
    pub speed: f32,
    /// When the state or the metadata last changed (elapsedRealtime).
    pub updated: i64,
    /// The `PlaybackState.ACTION_*` bits.
    pub actions: i64,
    /// `getActiveQueueItemId()`, -1 for none.
    pub queue_id: i64,
    /// `PlaybackInfo.getPlaybackType()`: 1 the phone itself, 2 a remote group such as a cast speaker.
    pub playback_type: i32,
    pub title: String,
    pub artist: String,
    pub album: String,
    /// In ms, -1 when unknown.
    pub duration: i64,
    pub media_id: String,
    /// The album art as a Base64 JPEG of at most 400 pixels and 32 KiB. Empty for none.
    pub art: String,
    pub custom: Vec<CustomAction>,
    /// The player asked a watch to keep a button free for a skip, whatever its actions say.
    pub reserve_previous: bool,
    pub reserve_next: bool,
    pub queue: Vec<QueueItem>,
}

impl Default for Session {
    fn default() -> Self {
        Self {
            token: 0,
            package: String::new(),
            label: String::new(),
            state: STATE_NONE,
            position: -1,
            speed: 1.0,
            updated: 0,
            actions: 0,
            queue_id: -1,
            playback_type: 1,
            title: String::new(),
            artist: String::new(),
            album: String::new(),
            duration: -1,
            media_id: String::new(),
            art: String::new(),
            custom: Vec::new(),
            reserve_previous: false,
            reserve_next: false,
            queue: Vec::new(),
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct CustomAction {
    pub name: String,
    pub action: String,
    /// Whether a watch shows it, `None` when the player said nothing.
    #[serde(deserialize_with = "flag")]
    pub show_on_wear: Option<bool>,
}

#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct QueueItem {
    /// `QueueItem.getQueueId()`.
    pub id: i64,
    pub media_id: String,
    pub title: String,
    pub subtitle: String,
    pub description: String,
    pub uri: String,
}

/// The media stream and the outputs, as `Platform.audio()` reports them.
#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Audio {
    pub volume: i32,
    pub max: i32,
    pub muted: bool,
    pub dnd_blocks_media: bool,
    pub outputs: Vec<Output>,
}

/// A connected audio output.
#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(default)]
pub struct Output {
    pub id: i32,
    /// `AudioDeviceInfo.getType()`: 2 the speaker, 3 a wired headset, 4 wired headphones, 8 Bluetooth
    /// A2DP, 22 a USB headset, 26 a BLE headset.
    #[serde(rename = "type")]
    pub kind: i32,
    pub address: String,
    pub name: String,
}

impl Output {
    pub fn is_bluetooth(&self) -> bool {
        matches!(self.kind, 8 | 26)
    }
    /// What the stock plugin counts as a headset for its loudness warning.
    pub fn is_headset(&self) -> bool {
        matches!(self.kind, 3 | 4 | 8 | 22 | 26)
    }
    /// What the stock plugin lists (`SMediaAudioHelper.isSupportAudioOutputDevice`) and the watch names.
    pub fn is_listed(&self) -> bool {
        matches!(self.kind, 2 | 3 | 8 | 22 | 26)
    }
}

/// `Platform.appInfo()`.
#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(default)]
pub struct AppInfo {
    pub label: String,
    pub version: String,
}

/// Reads one of the types above. The shell writes null for "unknown", which is the same as absent.
pub fn from_json<T: DeserializeOwned>(text: &str) -> serde_json::Result<T> {
    let mut value: Value = serde_json::from_str(text)?;
    drop_nulls(&mut value);
    serde_json::from_value(value)
}

fn drop_nulls(value: &mut Value) {
    match value {
        Value::Object(members) => {
            members.retain(|_, member| !member.is_null());
            members.values_mut().for_each(drop_nulls);
        }
        Value::Array(items) => items.iter_mut().for_each(drop_nulls),
        _ => {}
    }
}

/// A boolean, also when it is written as "1" or "0".
fn flag<'de, D: Deserializer<'de>>(from: D) -> Result<Option<bool>, D::Error> {
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum Flag {
        Bool(bool),
        Text(String),
        Other(IgnoredAny),
    }
    Ok(match Flag::deserialize(from)? {
        Flag::Bool(value) => Some(value),
        Flag::Text(text) => match text.as_str() {
            "1" | "true" => Some(true),
            "0" | "false" => Some(false),
            _ => None,
        },
        Flag::Other(_) => None,
    })
}

/// A call on one controller: `Platform.mediaCommand(token, name, value)`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Command {
    Play,
    Pause,
    Next,
    Previous,
    /// To a position in ms.
    Seek(i64),
    /// A custom action by its id.
    Custom(String),
    /// A queue item by its queue id.
    Queue(i64),
    /// A media key, an `android.view.KeyEvent` code.
    Key(i32),
}

impl Command {
    pub fn name(&self) -> &'static str {
        match self {
            Command::Play => "play",
            Command::Pause => "pause",
            Command::Next => "next",
            Command::Previous => "previous",
            Command::Seek(_) => "seek",
            Command::Custom(_) => "custom",
            Command::Queue(_) => "queue",
            Command::Key(_) => "key",
        }
    }
    pub fn value(&self) -> Option<String> {
        match self {
            Command::Seek(value) | Command::Queue(value) => Some(value.to_string()),
            Command::Key(code) => Some(code.to_string()),
            Command::Custom(action) => Some(action.clone()),
            _ => None,
        }
    }
}

/// What the watch or the app's Media screen asks for.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Action {
    Play,
    Pause,
    Next,
    Previous,
    SeekTo(i64),
    SeekForward,
    SeekBack,
    Custom(String),
    QueueItem(i64),
    /// On the phone's own scale.
    SetVolume(i32),
    VolumeUp,
    VolumeDown,
    Mute(bool),
}

impl Session {
    /// It plays, buffers, winds or skips now.
    pub fn is_playing(&self) -> bool {
        matches!(
            self.state,
            STATE_PLAYING | STATE_BUFFERING | STATE_FAST_FORWARDING | STATE_REWINDING | STATE_SKIPPING_TO_NEXT | STATE_SKIPPING_TO_PREVIOUS
        )
    }

    /// Whether next works: the player declares the action, or offers a custom action for it.
    pub fn can_skip_next(&self) -> bool {
        self.actions & ACTION_SKIP_TO_NEXT != 0 || self.custom.iter().any(CustomAction::is_next)
    }

    pub fn can_skip_previous(&self) -> bool {
        self.actions & ACTION_SKIP_TO_PREVIOUS != 0 || self.custom.iter().any(CustomAction::is_previous)
    }

    /// The session's own action when it declares one, else its custom action for it, else the media key.
    pub fn next(&self) -> Command {
        self.skip(ACTION_SKIP_TO_NEXT, Command::Next, CustomAction::is_next, KEY_NEXT)
    }

    pub fn previous(&self) -> Command {
        self.skip(ACTION_SKIP_TO_PREVIOUS, Command::Previous, CustomAction::is_previous, KEY_PREVIOUS)
    }

    fn skip(&self, action: i64, standard: Command, matches: fn(&CustomAction) -> bool, key: i32) -> Command {
        if self.actions & action != 0 {
            return standard;
        }
        match self.custom.iter().find(|custom| matches(custom)) {
            Some(custom) => Command::Custom(custom.action.clone()),
            None => Command::Key(key),
        }
    }

    /// The part of the queue for the wire, at most `most` items around the current one, and the index of
    /// the current item in it. `None` when the playback state names no item of the queue.
    pub fn queue_window(&self, most: usize) -> Option<(usize, &[QueueItem])> {
        if most == 0 {
            return None;
        }
        let current = self.queue.iter().position(|item| item.id == self.queue_id)?;
        let start = current.saturating_sub(most / 2).min(self.queue.len().saturating_sub(most));
        let end = (start + most).min(self.queue.len());
        Some((current - start, &self.queue[start..end]))
    }
}

impl CustomAction {
    /// Skips to the next item, by its id or its name: `expo.modules.audio.action.SKIP_NEXT`, "Skip Next",
    /// "next_track".
    pub fn is_next(&self) -> bool {
        self.is_skip(&["skipnext", "nexttrack", "tracknext"], &["next"])
    }

    pub fn is_previous(&self) -> bool {
        self.is_skip(&["skipprevious", "previoustrack", "trackprevious"], &["previous", "prev"])
    }

    fn is_skip(&self, endings: &[&str], whole: &[&str]) -> bool {
        [&self.action, &self.name].into_iter().any(|text| {
            let text: String = text.chars().filter(|c| c.is_alphanumeric()).flat_map(char::to_lowercase).collect();
            endings.iter().any(|ending| text.ends_with(ending)) || whole.contains(&text.as_str())
        })
    }
}

/// Puts the session the watch shows first and keeps Android's order for the others.
///
/// It is the one that plays, else the one that changed last, else the first. Several players can be
/// active at once and stay so while paused (2026-11-29: Resonus and YouTube), and Android announces a
/// change of the list's members only, not that one of them started to play.
///
/// The sessions are named by package on the wire, so only one of each app stays.
pub fn shown_first(mut sessions: Vec<Session>) -> Vec<Session> {
    let shown = (0..sessions.len()).max_by_key(|&i| (sessions[i].is_playing(), sessions[i].updated, Reverse(i)));
    if let Some(shown) = shown {
        sessions[..=shown].rotate_right(1);
    }
    let mut seen = HashSet::new();
    sessions.retain(|session| seen.insert(session.package.clone()));
    sessions
}

/// The phone's media volume on the scale of the watch's volume dial, for the older media control.
///
/// The dial (`VolumeControlViewModel`) has 15 positions. While the maximum it was told is 15 or less, a
/// position is a step of the phone. Above that, a position is worth `max / 15` steps, and the watch sends
/// that product truncated (`A1.d`: `(int) (position * max / 15f)`). With the 25 steps of a Pixel,
/// position 7 sends 11, 11 is position 6 again, and the dial springs back after each turn. So a phone
/// with more than 15 steps is shown with 15.
#[derive(Clone, Copy, Debug)]
pub struct VolumeScale {
    phone_max: i32,
}

impl VolumeScale {
    const STEPS: i32 = 15;

    pub fn new(phone_max: i32) -> Self {
        Self {
            phone_max: phone_max.max(0),
        }
    }
    /// The maximum the watch is told.
    pub fn wire_max(self) -> i32 {
        self.phone_max.min(Self::STEPS)
    }
    pub fn to_wire(self, phone: i32) -> i32 {
        Self::convert(phone, self.phone_max, self.wire_max())
    }
    pub fn to_phone(self, wire: i32) -> i32 {
        Self::convert(wire, self.wire_max(), self.phone_max)
    }
    fn convert(value: i32, from: i32, to: i32) -> i32 {
        let value = value.clamp(0, from);
        if from == to {
            return value;
        }
        (value as f32 * to as f32 / from as f32).round() as i32
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn custom(name: &str, action: &str) -> CustomAction {
        CustomAction {
            name: name.into(),
            action: action.into(),
            show_on_wear: None,
        }
    }

    fn items(count: i64) -> Vec<QueueItem> {
        (0..count)
            .map(|id| QueueItem {
                id,
                title: format!("T{id}"),
                ..Default::default()
            })
            .collect()
    }

    #[test]
    fn the_contract_json_is_read_and_null_means_unknown() {
        let sessions: Vec<Session> = from_json(
            r#"[{"token":7,"package":"org.example.player","label":"Player","state":3,"position":null,"speed":1.5,
            "updated":99,"actions":7339981,"queueId":12,"playbackType":2,"title":"Song","artist":null,"mediaId":"m1",
            "custom":[{"name":"A","action":"a","showOnWear":true},{"name":"B","action":"b","showOnWear":"0"},
            {"name":"C","action":"c","showOnWear":null}],"reservePrevious":true,
            "queue":[{"id":12,"mediaId":"m1","title":null,"uri":"song://1"}]},{}]"#,
        )
        .unwrap();
        let first = &sessions[0];
        assert_eq!((first.token, first.position, first.duration, first.queue_id), (7, -1, -1, 12));
        assert_eq!((first.speed, first.playback_type, first.artist.as_str()), (1.5, 2, ""));
        assert!(first.reserve_previous && !first.reserve_next);
        assert_eq!(
            first.custom.iter().map(|c| c.show_on_wear).collect::<Vec<_>>(),
            [Some(true), Some(false), None]
        );
        assert_eq!((first.queue[0].id, first.queue[0].uri.as_str()), (12, "song://1"));
        assert_eq!(sessions[1], Session::default());

        let audio: Audio = from_json(
            r#"{"volume":4,"max":25,"muted":false,"dndBlocksMedia":true,"outputs":[{"id":2,"type":2,"address":null,"name":"Speaker"}]}"#,
        )
        .unwrap();
        assert!(audio.dnd_blocks_media);
        assert_eq!((audio.outputs[0].kind, audio.outputs[0].address.as_str()), (2, ""));
    }

    #[test]
    fn commands_cross_to_the_shell_by_name_and_value() {
        assert_eq!((Command::Play.name(), Command::Play.value()), ("play", None));
        assert_eq!(
            (Command::Seek(90_000).name(), Command::Seek(90_000).value()),
            ("seek", Some("90000".into()))
        );
        assert_eq!(Command::Custom("like".into()).value(), Some("like".into()));
    }

    #[test]
    fn the_session_that_plays_wins_over_the_others() {
        // Resonus and YouTube both active and paused, 2026-11-29. Android's list puts YouTube first.
        let order = |youtube: (i32, i64), resonus: (i32, i64)| {
            let session = |package: &str, (state, updated)| Session {
                package: package.into(),
                state,
                updated,
                ..Default::default()
            };
            shown_first(vec![session("youtube", youtube), session("resonus", resonus)])
                .remove(0)
                .package
        };
        assert_eq!(
            order((STATE_PAUSED, 10), (STATE_PAUSED, 20)),
            "resonus",
            "none plays: the last change"
        );
        assert_eq!(order((STATE_PLAYING, 30), (STATE_PAUSED, 40)), "youtube", "the one that plays");
        assert_eq!(
            order((STATE_PLAYING, 30), (STATE_PLAYING, 50)),
            "resonus",
            "both play: the last change"
        );
        assert_eq!(
            order((STATE_PAUSED, 0), (STATE_PAUSED, 0)),
            "youtube",
            "nothing changed: Android's order"
        );
        assert!(shown_first(Vec::new()).is_empty());

        let state = |state| {
            Session {
                state,
                ..Default::default()
            }
            .is_playing()
        };
        assert!(state(STATE_PLAYING) && state(STATE_BUFFERING));
        assert!(!state(STATE_PAUSED) && !state(STATE_NONE));
    }

    #[test]
    fn the_others_keep_their_order_and_an_app_appears_once() {
        let session = |package: &str, updated| Session {
            package: package.into(),
            updated,
            ..Default::default()
        };
        let sessions = shown_first(vec![session("a", 1), session("b", 2), session("c", 1), session("c", 9)]);
        let order: Vec<_> = sessions.iter().map(|s| (s.package.as_str(), s.updated)).collect();
        assert_eq!(order, [("c", 9), ("a", 1), ("b", 2)]);
    }

    #[test]
    fn a_custom_action_for_a_skip_is_found_by_its_id_or_its_name() {
        assert!(custom("Suivant", "com.example.player.action.NEXT_TRACK").is_next());
        assert!(custom("Next", "custom-7").is_next());
        assert!(custom("skip next", "custom-7").is_next());
        assert!(custom("Précédent", "track.previous").is_previous());
        assert!(custom("Previous track", "custom-8").is_previous());
        assert!(!custom("Next up", "queue.open").is_next());
        let favorite = custom("Add to favorites", "expo.modules.audio.action.FAVORITE");
        assert!(!favorite.is_next() && !favorite.is_previous());
    }

    #[test]
    fn a_skip_uses_the_action_then_the_custom_action_then_the_key() {
        let mut session = Session::default();
        assert_eq!((session.next(), session.previous()), (Command::Key(87), Command::Key(88)));
        session.custom = vec![custom("Skip Previous", "x.SKIP_PREVIOUS"), custom("Skip Next", "x.SKIP_NEXT")];
        assert_eq!(session.next(), Command::Custom("x.SKIP_NEXT".into()));
        assert_eq!(session.previous(), Command::Custom("x.SKIP_PREVIOUS".into()));
        session.actions = ACTION_SKIP_TO_NEXT | ACTION_SKIP_TO_PREVIOUS;
        assert_eq!((session.next(), session.previous()), (Command::Next, Command::Previous));
    }

    #[test]
    fn a_long_queue_is_cut_to_a_window_around_the_current_item() {
        let mut session = Session {
            queue: items(1000),
            queue_id: 900,
            ..Default::default()
        };
        let (index, window) = session.queue_window(100).unwrap();
        assert_eq!((index, window.len(), window[0].id), (50, 100, 850));

        session.queue_id = 3;
        let (index, window) = session.queue_window(100).unwrap();
        assert_eq!((index, window.len(), window[0].id), (3, 100, 0));

        session.queue_id = 999;
        let (index, window) = session.queue_window(100).unwrap();
        assert_eq!((index, window.len(), window[0].id), (99, 100, 900));

        session.queue_id = -1;
        assert!(session.queue_window(100).is_none());
    }

    #[test]
    fn a_phone_with_more_steps_than_the_dial_is_shown_with_fifteen() {
        let pixel = VolumeScale::new(25);
        assert_eq!(pixel.wire_max(), 15);
        assert_eq!([1, 10, 24, 25].map(|v| pixel.to_wire(v)), [1, 6, 14, 15]);
        // Every position stays where the watch put it.
        for position in 0..=15 {
            assert_eq!(pixel.to_wire(pixel.to_phone(position)), position);
        }
        let phone: Vec<_> = (0..=15).map(|p| pixel.to_phone(p)).collect();
        assert_eq!(phone, [0, 2, 3, 5, 7, 8, 10, 12, 13, 15, 17, 18, 20, 22, 23, 25]);
    }

    #[test]
    fn a_phone_with_at_most_fifteen_steps_keeps_them() {
        let samsung = VolumeScale::new(15);
        assert_eq!((samsung.wire_max(), samsung.to_wire(11), samsung.to_phone(11)), (15, 11, 11));
        let quiet = VolumeScale::new(10);
        assert_eq!((quiet.wire_max(), quiet.to_wire(12), quiet.to_phone(-1)), (10, 10, 0));
        assert_eq!(VolumeScale::new(0).to_wire(5), 0);
    }
}
