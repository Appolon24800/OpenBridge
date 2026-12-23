//! Samsung's "adaptive media bridging": the phone's sessions on the watch, and the watch's commands.
//!
//! The watch's media app looks for a phone node with the capability `adaptive_media_bridging`, then sends
//! a subscription on [`WATCH_REQUEST`]. Every update goes back on [`MEDIA_UPDATE`] with the token of that
//! subscription: at once, and after each change on the phone. Commands use the same request path.
//!
//! The wire format comes from the stock plugin (`AbstractC1388oS`) and from the watch's media app, which
//! keeps the field names (`A3`). The golden vectors are the three messages of the stock capture of
//! 2026-11-27. No capture holds a session or a command.

use std::collections::{BTreeMap, HashMap, HashSet};
use std::sync::{Arc, Mutex};

use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use openbridge_transport::apps;
use openbridge_transport::proto::Request;
use openbridge_transport::Conn;
use prost::Message;
use sha1::{Digest, Sha1};

use crate::player::android::*;
use crate::player::{Action, Audio, Session};
use crate::{lock, Host, IconFormat};
use wire::command::Kind;

pub const WATCH_REQUEST: &str = "/adaptive_media_bridging/rpc/watch_request";
pub const MEDIA_UPDATE: &str = "/adaptive_media_bridging/rpc/media_update";

/// The most queue items in one update. A choice, not a captured value.
const QUEUE_ITEMS: usize = 100;
/// The stock plugin draws the icon into at most 100 pixels.
const ICON_PIXELS: u32 = 100;
/// A Wear message takes 100 KB. This leaves room for the request around the update.
const UPDATE_BYTES: usize = 90 * 1024;

/// The messages. All fields are proto2 optional: the stock phone writes a false or a 0 it means to say.
mod wire {
    use std::collections::BTreeMap;

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct WatchRequest {
        #[prost(message, optional, tag = "1")]
        pub commands: Option<CommandRequest>,
        #[prost(message, optional, tag = "2")]
        pub subscription: Option<Subscription>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct CommandRequest {
        #[prost(message, repeated, tag = "1")]
        pub sessions: Vec<SessionCommands>,
        #[prost(string, optional, tag = "2")]
        pub token: Option<String>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct SessionCommands {
        /// Absent: the session the watch shows.
        #[prost(string, optional, tag = "1")]
        pub session_id: Option<String>,
        #[prost(message, repeated, tag = "2")]
        pub commands: Vec<Command>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Command {
        #[prost(oneof = "command::Kind", tags = "1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12")]
        pub kind: Option<command::Kind>,
    }

    /// The oneof `P`, named after the calls the watch's controller makes (`S3/b`, `R3/j`).
    pub mod command {
        use super::{Empty, Flag, Number, SeekTo, Text};

        #[derive(Clone, PartialEq, prost::Oneof)]
        pub enum Kind {
            #[prost(message, tag = "1")]
            Play(Flag),
            #[prost(message, tag = "2")]
            Next(Empty),
            #[prost(message, tag = "3")]
            Previous(Empty),
            #[prost(message, tag = "4")]
            SeekTo(SeekTo),
            #[prost(message, tag = "5")]
            SeekForward(Empty),
            #[prost(message, tag = "6")]
            SeekBack(Empty),
            #[prost(message, tag = "7")]
            SetVolume(Number),
            #[prost(message, tag = "8")]
            VolumeUp(Empty),
            #[prost(message, tag = "9")]
            VolumeDown(Empty),
            #[prost(message, tag = "10")]
            Mute(Flag),
            #[prost(message, tag = "11")]
            Custom(Text),
            #[prost(message, tag = "12")]
            QueueItem(Number),
        }
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Empty {}

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Flag {
        #[prost(bool, optional, tag = "1")]
        pub value: Option<bool>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Number {
        #[prost(int32, optional, tag = "1")]
        pub value: Option<i32>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Text {
        #[prost(string, optional, tag = "1")]
        pub value: Option<String>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct SeekTo {
        #[prost(message, optional, tag = "1")]
        pub position: Option<Duration>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Subscription {
        #[prost(string, optional, tag = "1")]
        pub token: Option<String>,
        #[prost(message, repeated, tag = "2")]
        pub parts: Vec<Text>,
        #[prost(message, optional, tag = "3")]
        pub options: Option<Options>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Options {
        #[prost(bool, optional, tag = "1")]
        pub state_lost: Option<bool>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Update {
        #[prost(string, optional, tag = "1")]
        pub subscription_token: Option<String>,
        /// Written even when it is empty: "no session" is a state, as the stock update shows.
        #[prost(message, optional, tag = "2")]
        pub sessions: Option<SessionList>,
        /// Images by the key a session names them with.
        #[prost(btree_map = "string, bytes", tag = "3")]
        pub assets: BTreeMap<String, Vec<u8>>,
        #[prost(message, optional, tag = "4")]
        pub options: Option<Options>,
        #[prost(string, optional, tag = "5")]
        pub command_token: Option<String>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct SessionList {
        #[prost(message, repeated, tag = "1")]
        pub sessions: Vec<SessionInfo>,
    }

    /// `MediaSessionInfo` (`C0015h`).
    #[derive(Clone, PartialEq, prost::Message)]
    pub struct SessionInfo {
        #[prost(string, optional, tag = "1")]
        pub session_id: Option<String>,
        #[prost(string, optional, tag = "2")]
        pub package_name: Option<String>,
        #[prost(string, optional, tag = "4")]
        pub application_label: Option<String>,
        #[prost(string, optional, tag = "5")]
        pub application_icon: Option<String>,
        #[prost(message, optional, tag = "7")]
        pub volume: Option<Volume>,
        #[prost(bool, optional, tag = "8")]
        pub play_when_ready: Option<bool>,
        /// 1 idle, 2 buffering, 3 ready, 4 ended.
        #[prost(int32, optional, tag = "9")]
        pub playback_state: Option<i32>,
        #[prost(message, optional, tag = "10")]
        pub position: Option<Position>,
        #[prost(int32, optional, tag = "12")]
        pub current_item: Option<i32>,
        #[prost(message, optional, tag = "13")]
        pub metadata: Option<Metadata>,
        #[prost(message, optional, tag = "14")]
        pub queue: Option<Queue>,
        #[prost(message, optional, tag = "16")]
        pub commands: Option<PlayerCommands>,
        #[prost(bool, optional, tag = "23")]
        pub is_playing: Option<bool>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Volume {
        #[prost(int32, optional, tag = "1")]
        pub min: Option<i32>,
        #[prost(int32, optional, tag = "2")]
        pub max: Option<i32>,
        #[prost(int32, optional, tag = "3")]
        pub volume: Option<i32>,
        #[prost(bool, optional, tag = "4")]
        pub muted: Option<bool>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Position {
        #[prost(message, optional, tag = "1")]
        pub position: Option<Duration>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Metadata {
        #[prost(string, optional, tag = "1")]
        pub title: Option<String>,
        #[prost(string, optional, tag = "2")]
        pub subtitle: Option<String>,
        #[prost(string, optional, tag = "3")]
        pub description: Option<String>,
        #[prost(string, optional, tag = "4")]
        pub artist: Option<String>,
        #[prost(message, optional, tag = "5")]
        pub duration: Option<Duration>,
        #[prost(string, optional, tag = "6")]
        pub artwork: Option<String>,
        #[prost(string, optional, tag = "8")]
        pub media_uri: Option<String>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Queue {
        #[prost(message, repeated, tag = "1")]
        pub items: Vec<QueueItem>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct QueueItem {
        #[prost(bool, optional, tag = "1")]
        pub seekable: Option<bool>,
        #[prost(bool, optional, tag = "2")]
        pub placeholder: Option<bool>,
        #[prost(message, optional, tag = "3")]
        pub metadata: Option<Metadata>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct PlayerCommands {
        #[prost(bool, optional, tag = "1")]
        pub play_pause: Option<bool>,
        #[prost(bool, optional, tag = "2")]
        pub seek_in_item: Option<bool>,
        #[prost(bool, optional, tag = "3")]
        pub previous_item: Option<bool>,
        #[prost(bool, optional, tag = "4")]
        pub previous: Option<bool>,
        #[prost(bool, optional, tag = "5")]
        pub next_item: Option<bool>,
        #[prost(bool, optional, tag = "6")]
        pub next: Option<bool>,
        #[prost(bool, optional, tag = "7")]
        pub seek_back: Option<bool>,
        #[prost(bool, optional, tag = "8")]
        pub seek_forward: Option<bool>,
        #[prost(bool, optional, tag = "9")]
        pub set_volume: Option<bool>,
        #[prost(bool, optional, tag = "10")]
        pub adjust_volume: Option<bool>,
    }

    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Duration {
        #[prost(int64, optional, tag = "1")]
        pub seconds: Option<i64>,
        #[prost(int32, optional, tag = "2")]
        pub nanos: Option<i32>,
    }

    impl Duration {
        pub fn of_millis(millis: i64) -> Self {
            Self {
                seconds: Some(millis.div_euclid(1000)),
                nanos: Some(millis.rem_euclid(1000) as i32 * 1_000_000),
            }
        }
        pub fn to_millis(&self) -> i64 {
            let millis = i64::from(self.nanos.unwrap_or(0) / 1_000_000);
            self.seconds.unwrap_or(0).saturating_mul(1000).saturating_add(millis)
        }
    }
}

/// Reads a `watch_request`. `None` when the bytes are not a message of this protocol.
fn decode(bytes: &[u8]) -> Option<wire::WatchRequest> {
    let request = wire::WatchRequest::decode(bytes).ok()?;
    (request.commands.is_some() || request.subscription.is_some()).then_some(request)
}

/// An image and its key on the wire.
struct Image {
    key: String,
    bytes: Vec<u8>,
}

impl Image {
    /// The key is the SHA-1 of the bytes in hex, so an image keeps its key. The watch also uses it as the
    /// last path segment of a content URI, so it may hold letters and digits only.
    fn new(bytes: Vec<u8>) -> Self {
        let key = Sha1::digest(&bytes).iter().map(|byte| format!("{byte:02x}")).collect();
        Self { key, bytes }
    }
}

/// What one update may hold.
#[derive(Clone, Copy)]
struct Limits {
    other_icons: bool,
    other_queues: usize,
    queue: usize,
    art: bool,
}

/// Tried in order until the update fits in [`UPDATE_BYTES`]: without the icons of the other sessions, with
/// shorter queues, the shown session's last, then without the art.
const LIMITS: [Limits; 9] = {
    const fn limits(other_icons: bool, other_queues: usize, queue: usize, art: bool) -> Limits {
        Limits {
            other_icons,
            other_queues,
            queue,
            art,
        }
    }
    [
        limits(true, QUEUE_ITEMS, QUEUE_ITEMS, true),
        limits(false, QUEUE_ITEMS, QUEUE_ITEMS, true),
        limits(false, 20, QUEUE_ITEMS, true),
        limits(false, 0, QUEUE_ITEMS, true),
        limits(false, 0, 50, true),
        limits(false, 0, 25, true),
        limits(false, 0, 10, true),
        limits(false, 0, 0, true),
        limits(false, 0, 0, false),
    ]
};

/// A position this far from where the last update leads to is a seek, in ms.
const SEEK: i64 = 1_500;

/// What an update said of the sessions. The watch moves a position on by itself, so an update that differs
/// from the last one only by the time that passed is not sent.
struct Said {
    /// Without their positions.
    sessions: Option<wire::SessionList>,
    /// The position, the time it was read at, and how fast it moves.
    positions: Vec<(i64, i64, f32)>,
}

impl Said {
    fn new(update: &wire::Update, sessions: &[Session]) -> Self {
        let mut list = update.sessions.clone();
        list.iter_mut().flat_map(|l| &mut l.sessions).for_each(|info| info.position = None);
        let speed = |s: &Session| if s.is_playing() { s.speed } else { 0.0 };
        Self {
            sessions: list,
            positions: sessions.iter().map(|s| (s.position, s.updated, speed(s))).collect(),
        }
    }

    fn leads_to(&self, now: &Said) -> bool {
        let goes_on = |(before, after): (&(i64, i64, f32), &(i64, i64, f32))| {
            let moved = ((after.1 - before.1) as f32 * before.2) as i64;
            before.2 == after.2 && (after.0 - before.0 - moved).abs() <= SEEK
        };
        self.sessions == now.sessions && self.positions.iter().zip(&now.positions).all(goes_on)
    }
}

/// What the watch holds, per connection.
#[derive(Default)]
struct Link {
    /// The token of the last subscription.
    token: Option<String>,
    /// The images the watch has. It drops an image that an update does not name (`R3/e`: `retainAll` of
    /// the needed ids), so an image that comes back must go again.
    images: HashSet<String>,
    /// The queue ids of the last update by session id. A pick on the watch is an index into them.
    queues: HashMap<String, Vec<i64>>,
    said: Option<Said>,
}

pub(crate) struct Adaptive {
    host: Arc<Host>,
    links: Mutex<HashMap<u64, Link>>,
    /// Held while an update is read, built and queued, so the last update sent is the newest.
    sending: Mutex<()>,
    icons: Mutex<HashMap<String, Arc<Image>>>,
}

impl Adaptive {
    pub fn new(host: Arc<Host>) -> Self {
        Self {
            host,
            links: Mutex::default(),
            sending: Mutex::default(),
            icons: Mutex::default(),
        }
    }

    pub fn on_rpc(&self, conn: &Conn, request: &Request) -> bool {
        if request.path.as_deref() != Some(WATCH_REQUEST) {
            return false;
        }
        let Some(watch) = decode(request.raw_data.as_deref().unwrap_or_default()) else {
            self.host.info(&format!("Ignoring {WATCH_REQUEST}: not a media request"));
            return true;
        };
        let source = request.source_node_id.as_deref();
        if !(self.host.enabled)() {
            // The watch learns that this phone shows no session, and nothing is remembered.
            if let Some(subscription) = watch.subscription {
                // The empty list makes the watch drop its images.
                if let Some(link) = lock(&self.links).get_mut(&conn.id()) {
                    link.images.clear();
                    link.queues.clear();
                    link.said = None;
                }
                let token = Some(subscription.token.unwrap_or_default());
                let update = wire::Update {
                    subscription_token: token,
                    sessions: Some(Default::default()),
                    ..Default::default()
                };
                self.send_update(conn, source, &update);
            }
            return true;
        }
        if let Some(subscription) = watch.subscription {
            let mut links = lock(&self.links);
            let link = links.entry(conn.id()).or_default();
            link.token = Some(subscription.token.unwrap_or_default());
            if subscription.options.and_then(|options| options.state_lost) == Some(true) {
                link.images.clear();
            }
            drop(links);
            let names: Vec<_> = subscription.parts.into_iter().filter_map(|part| part.value).collect();
            self.host
                .info(&format!("The watch subscribed to the phone's media state ({})", names.join(", ")));
        }
        let mut command_token = None;
        if let Some(commands) = watch.commands {
            self.run(conn, commands.sessions);
            command_token = commands.token;
        }
        self.send(conn, source, command_token, true);
        true
    }

    pub fn on_disconnected(&self, conn: &Conn) {
        lock(&self.links).remove(&conn.id());
    }

    /// Sends the sessions after a change on the phone, when the watch subscribed on this connection.
    pub fn push(&self, conn: &Conn) {
        let subscribed = lock(&self.links).get(&conn.id()).is_some_and(|link| link.token.is_some());
        if subscribed && conn.is_open() && (self.host.enabled)() {
            self.send(conn, None, None, false);
        }
    }

    fn run(&self, conn: &Conn, requests: Vec<wire::SessionCommands>) {
        let sessions = self.host.sessions();
        let (mut applied, mut failed) = (0, 0);
        for request in requests {
            let session = match &request.session_id {
                None => sessions.first(),
                Some(id) => sessions.iter().find(|session| session_id(session) == *id),
            };
            for command in request.commands {
                let action = session.and_then(|session| Some((session, self.action(conn, session, command.kind?)?)));
                if action.is_some_and(|(session, action)| self.host.run(session, action)) {
                    applied += 1;
                } else {
                    failed += 1;
                }
            }
        }
        self.host
            .info(&format!("Media commands from the watch: {applied} applied, {failed} failed"));
    }

    fn action(&self, conn: &Conn, session: &Session, command: Kind) -> Option<Action> {
        Some(match command {
            Kind::Play(play) if play.value == Some(true) => Action::Play,
            Kind::Play(_) => Action::Pause,
            Kind::Next(_) => Action::Next,
            Kind::Previous(_) => Action::Previous,
            Kind::SeekTo(seek) => Action::SeekTo(seek.position?.to_millis()),
            Kind::SeekForward(_) => Action::SeekForward,
            Kind::SeekBack(_) => Action::SeekBack,
            Kind::SetVolume(volume) => Action::SetVolume(volume.value.unwrap_or(0)),
            Kind::VolumeUp(_) => Action::VolumeUp,
            Kind::VolumeDown(_) => Action::VolumeDown,
            Kind::Mute(mute) => Action::Mute(mute.value == Some(true)),
            Kind::Custom(custom) => Action::Custom(custom.value?),
            Kind::QueueItem(index) => {
                let index = usize::try_from(index.value.unwrap_or(0)).ok()?;
                Action::QueueItem(self.queue_item(conn, session, index)?)
            }
        })
    }

    /// The queue id behind an index of the list the watch shows.
    fn queue_item(&self, conn: &Conn, session: &Session, index: usize) -> Option<i64> {
        let links = lock(&self.links);
        match links.get(&conn.id()).and_then(|link| link.queues.get(&session_id(session))) {
            Some(shown) => shown.get(index).copied(),
            None => session.queue_window(QUEUE_ITEMS)?.1.get(index).map(|item| item.id),
        }
    }

    /// `asked`: the watch waits for this update, also when it brings nothing new.
    fn send(&self, conn: &Conn, target: Option<&str>, command_token: Option<String>, asked: bool) {
        let _sending = lock(&self.sending);
        let sessions = self.host.sessions();
        let audio = self.host.phone.audio();
        let icons: Vec<_> = sessions.iter().map(|session| self.icon(&session.package)).collect();
        // One message holds every image, so only the session the watch shows carries its art.
        let art = sessions
            .first()
            .filter(|session| !session.art.is_empty())
            .and_then(|session| STANDARD.decode(&session.art).ok())
            .map(Image::new);

        let mut links = lock(&self.links);
        let link = links.entry(conn.id()).or_default();
        let mut update = wire::Update {
            subscription_token: link.token.clone(),
            command_token,
            ..Default::default()
        };
        for limits in LIMITS {
            (update.sessions, update.assets) = fill(&sessions, &audio, &icons, art.as_ref(), &link.images, limits);
            if update.encoded_len() <= UPDATE_BYTES {
                break;
            }
        }
        let said = Said::new(&update, &sessions);
        if !asked && update.assets.is_empty() && link.said.as_ref().is_some_and(|last| last.leads_to(&said)) {
            return;
        }
        link.said = Some(said);
        let named = update.sessions.iter().flat_map(|list| &list.sessions).flat_map(|info| {
            [
                info.application_icon.clone(),
                info.metadata.as_ref().and_then(|metadata| metadata.artwork.clone()),
            ]
        });
        link.images = named.flatten().collect();
        link.queues = sessions
            .iter()
            .zip(update.sessions.iter().flat_map(|list| &list.sessions))
            .map(|(session, info)| {
                let shown = info.queue.as_ref().map_or(0, |queue| queue.items.len());
                let ids = session
                    .queue_window(shown)
                    .map_or(Vec::new(), |(_, items)| items.iter().map(|item| item.id).collect());
                (session_id(session), ids)
            })
            .collect();
        drop(links);
        self.send_update(conn, target, &update);
    }

    fn send_update(&self, conn: &Conn, target: Option<&str>, update: &wire::Update) {
        // A closed connection is forgotten in `on_disconnected`.
        let _ = conn.send_rpc(MEDIA_UPDATE, &update.encode_to_vec(), &apps::plugin(), target);
    }

    /// The icon of an app, drawn once.
    ///
    /// The watch's Now Bar card shows it (`G4/m`, from `applicationIcon_`), and the media app's generic
    /// icon without it.
    fn icon(&self, package: &str) -> Option<Arc<Image>> {
        if let Some(icon) = lock(&self.icons).get(package) {
            return Some(icon.clone());
        }
        let bytes = self
            .host
            .phone
            .icon(package, ICON_PIXELS, IconFormat::Webp)
            .filter(|bytes| !bytes.is_empty())?;
        let icon = Arc::new(Image::new(bytes));
        lock(&self.icons).insert(package.to_string(), icon.clone());
        Some(icon)
    }
}

fn session_id(session: &Session) -> String {
    format!("phone:{}", session.package)
}

/// The sessions of an update within `limits`, and the images they name that the watch does not hold.
/// An image that is left out is not named either.
fn fill(
    sessions: &[Session],
    audio: &Audio,
    icons: &[Option<Arc<Image>>],
    art: Option<&Image>,
    held: &HashSet<String>,
    limits: Limits,
) -> (Option<wire::SessionList>, BTreeMap<String, Vec<u8>>) {
    let mut assets = BTreeMap::new();
    let mut name = |image: Option<&Image>, wanted: bool| {
        let image = image?;
        if !held.contains(&image.key) {
            if !wanted {
                return None;
            }
            assets.insert(image.key.clone(), image.bytes.clone());
        }
        Some(image.key.clone())
    };
    let list = sessions
        .iter()
        .enumerate()
        .map(|(index, session)| {
            let first = index == 0;
            let mut info = session_info(session, audio, if first { limits.queue } else { limits.other_queues });
            info.application_icon = name(icons[index].as_deref(), first || limits.other_icons);
            if let Some(metadata) = info.metadata.as_mut().filter(|_| first) {
                metadata.artwork = name(art, limits.art);
            }
            info
        })
        .collect();
    (Some(wire::SessionList { sessions: list }), assets)
}

/// One session in the words of the protocol, without its images.
fn session_info(session: &Session, audio: &Audio, queue_items: usize) -> wire::SessionInfo {
    // The watch shows a list only when the index lies inside it (`p081j2.E.o`), so the two go together.
    let queue = session.queue_window(queue_items);
    wire::SessionInfo {
        session_id: Some(session_id(session)),
        package_name: Some(session.package.clone()),
        application_label: text(&session.label),
        application_icon: None,
        volume: (audio.max > 0).then_some(wire::Volume {
            min: Some(0),
            max: Some(audio.max),
            volume: Some(audio.volume),
            muted: Some(audio.muted),
        }),
        play_when_ready: Some(session.is_playing()),
        playback_state: Some(playback_state(session.state)),
        position: (session.position >= 0).then(|| wire::Position {
            position: Some(wire::Duration::of_millis(session.position)),
        }),
        current_item: queue.map(|(current, _)| current as i32),
        metadata: Some(wire::Metadata {
            title: text(&session.title),
            artist: text(&session.artist),
            duration: (session.duration > 0).then(|| wire::Duration::of_millis(session.duration)),
            ..Default::default()
        }),
        queue: queue.map(|(_, items)| wire::Queue {
            items: items.iter().map(queue_item).collect(),
        }),
        commands: Some(player_commands(session)),
        is_playing: Some(session.is_playing()),
    }
}

fn queue_item(item: &crate::player::QueueItem) -> wire::QueueItem {
    wire::QueueItem {
        seekable: Some(true),
        placeholder: Some(false),
        metadata: Some(wire::Metadata {
            title: text(&item.title),
            subtitle: text(&item.subtitle),
            description: text(&item.description),
            media_uri: text(&item.uri),
            ..Default::default()
        }),
    }
}

fn text(value: &str) -> Option<String> {
    (!value.is_empty()).then(|| value.to_string())
}

/// The framework's playback state in the protocol's five states.
///
/// Inferred, not captured: the enum is media3's `Player` state. Paused, playing and seeking are ready
/// (`play_when_ready` tells play from pause), buffering and connecting are buffering, stopped is ended,
/// none and error are idle.
fn playback_state(state: i32) -> i32 {
    match state {
        STATE_NONE | STATE_ERROR => 1,
        STATE_BUFFERING | STATE_CONNECTING => 2,
        STATE_STOPPED => 4,
        _ => 3,
    }
}

/// What the watch shows as buttons. The volume is the phone's, so it is always offered.
///
/// Without next and previous the watch turns the two buttons into a seek of a few seconds (2026-11-29:
/// `seekCurrentMediaItemToPosition`, 10 s from the paused position). Seek back and forward are left out:
/// the stock phone's use of them is not captured.
fn player_commands(session: &Session) -> wire::PlayerCommands {
    let (next, previous) = (Some(session.can_skip_next()), Some(session.can_skip_previous()));
    wire::PlayerCommands {
        play_pause: Some(session.actions & (ACTION_PLAY_PAUSE | ACTION_PLAY | ACTION_PAUSE) != 0),
        seek_in_item: Some(session.actions & ACTION_SEEK_TO != 0),
        previous_item: previous,
        previous,
        next_item: next,
        next,
        seek_back: Some(false),
        seek_forward: Some(false),
        set_volume: Some(true),
        adjust_volume: Some(true),
    }
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::Ordering;

    use openbridge_transport::testkit::{rpc, FakeConnection, WATCH};
    use openbridge_transport::Listener;

    use super::wire::*;
    use super::*;
    use crate::player::{CustomAction, QueueItem as Item};
    use crate::testing::*;

    /// The watch's subscription request, 293 bytes (S21 capture of 2026-11-27, packet 4642).
    const SUBSCRIBE: &str = "\
        12a2020a2436306231666464662d346339372d343933332d383938642d383365396664343132323439124a0a024f4112\
        25080128013a1b3a06600360026004420230014202280142097a070a051a0308ac02600360021a170801100118012001\
        28014001480182010608012001300122041a02080112a9010a0b6175746f2d6c61756e6368123508013a1b3a06600360\
        026004420230014202280142097a070a051a0308ac0242087a060a041a02080542087a061a041a02080570011a5d0801\
        100118012001280130013801400148015001580160016a0e0801100118012001280130013801720c10011a0808011001\
        180120017a080801100118012001820114080110011801200128013001380140014801500188010190010122041a0208\
        011a020801";
    /// The S21 at connect: no subscription, state lost (packet 2657).
    const UPDATE_STATE_LOST: &str = "120022020801";
    /// The S21's answer to the subscription: the token, no session (packet 4646).
    const UPDATE_ANSWER: &str = "0a2436306231666464662d346339372d343933332d383938642d3833653966643431323234391200";
    const TOKEN: &str = "60b1fddf-4c97-4933-898d-83e9fd412249";

    fn unhex(text: &str) -> Vec<u8> {
        (0..text.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&text[i..i + 2], 16).unwrap())
            .collect()
    }
    fn hex(bytes: &[u8]) -> String {
        bytes.iter().map(|byte| format!("{byte:02x}")).collect()
    }

    fn ask(rig: &Rig, bytes: &[u8]) {
        assert!(rig.media.on_rpc(&rig.conn(), &rpc(WATCH_REQUEST, bytes)));
    }
    /// The updates sent since the last look.
    fn updates(rig: &Rig) -> Vec<Update> {
        let rpcs = rig.watch.rpcs();
        rig.watch.clear();
        rpcs.iter()
            .map(|request| {
                assert_eq!(request.path.as_deref(), Some(MEDIA_UPDATE));
                assert_eq!(request.package_name, apps::plugin().package_name);
                assert_eq!(request.signature_digest, apps::plugin().signature_digest);
                assert_eq!(request.target_node_id.as_deref(), Some(WATCH));
                Update::decode(request.raw_data.as_deref().unwrap()).unwrap()
            })
            .collect()
    }
    fn update(rig: &Rig) -> Update {
        let mut updates = updates(rig);
        assert_eq!(updates.len(), 1);
        updates.remove(0)
    }
    fn subscribe(rig: &Rig) -> Update {
        ask(rig, &unhex(SUBSCRIBE));
        update(rig)
    }
    fn push(rig: &Rig) -> Update {
        rig.media.changed(&rig.conn());
        update(rig)
    }
    fn infos(update: &Update) -> &[SessionInfo] {
        &update.sessions.as_ref().unwrap().sessions
    }
    fn artwork(info: &SessionInfo) -> Option<&String> {
        info.metadata.as_ref().unwrap().artwork.as_ref()
    }
    fn commands(session_id: Option<&str>, token: Option<&str>, kinds: Vec<Kind>) -> Vec<u8> {
        let commands = kinds.into_iter().map(|kind| Command { kind: Some(kind) }).collect();
        let session = SessionCommands {
            session_id: session_id.map(Into::into),
            commands,
        };
        let request = CommandRequest {
            sessions: vec![session],
            token: token.map(Into::into),
        };
        WatchRequest {
            commands: Some(request),
            subscription: None,
        }
        .encode_to_vec()
    }
    fn info(session: &Session) -> SessionInfo {
        session_info(
            session,
            &Audio {
                volume: 7,
                max: 15,
                ..Default::default()
            },
            QUEUE_ITEMS,
        )
    }
    fn with_art(session: Session, art: &[u8]) -> Session {
        Session {
            art: STANDARD.encode(art),
            ..session
        }
    }
    fn queue(count: i64) -> Vec<Item> {
        (0..count)
            .map(|i| Item {
                id: 10_000 + i,
                title: format!("Track {i}"),
                ..Default::default()
            })
            .collect()
    }

    #[test]
    fn the_watch_request_of_the_capture_decodes() {
        let request = decode(&unhex(SUBSCRIBE)).unwrap();
        assert!(request.commands.is_none());
        let subscription = request.subscription.unwrap();
        assert_eq!(subscription.token.as_deref(), Some(TOKEN));
        let names: Vec<_> = subscription.parts.iter().map(|part| part.value.as_deref().unwrap()).collect();
        assert_eq!(names, ["OA", "auto-launch"]);
    }

    #[test]
    fn the_two_updates_of_the_capture_encode_byte_for_byte() {
        let sessions = Some(SessionList::default());
        let options = Some(Options { state_lost: Some(true) });
        let lost = Update {
            sessions: sessions.clone(),
            options,
            ..Default::default()
        };
        assert_eq!(hex(&lost.encode_to_vec()), UPDATE_STATE_LOST);
        let answer = Update {
            subscription_token: Some(TOKEN.into()),
            sessions,
            ..Default::default()
        };
        assert_eq!(hex(&answer.encode_to_vec()), UPDATE_ANSWER);
    }

    #[test]
    fn what_is_not_a_media_request_is_dropped_and_logged() {
        for bytes in [&b""[..], b"junk", &[10; 4]] {
            assert!(decode(bytes).is_none());
        }
        let rig = Rig::playing();
        ask(&rig, b"junk");
        assert!(updates(&rig).is_empty());
        assert!(rig.last_line().contains("not a media request"));
    }

    #[test]
    fn a_position_that_only_moved_on_is_not_sent_again() {
        let rig = Rig::playing();
        subscribe(&rig);
        let at = |position, updated| Session {
            position,
            updated,
            ..player_session()
        };
        // A player that reports every second, a little late each time.
        for second in 1..=60 {
            rig.phone.set_sessions(vec![at(30_000 + second * 1_000, second * 1_010)]);
            rig.media.changed(&rig.conn());
        }
        assert!(updates(&rig).is_empty());
        // The watch asks, so it gets an answer.
        assert_eq!(subscribe(&rig).sessions.unwrap().sessions.len(), 1);

        rig.phone.set_sessions(vec![at(200_000, 61_000)]);
        assert_eq!(infos(&push(&rig)).len(), 1, "a seek");
        let paused = Session {
            state: STATE_PAUSED,
            ..at(201_000, 62_000)
        };
        rig.phone.set_sessions(vec![paused.clone()]);
        assert_eq!(infos(&push(&rig))[0].is_playing, Some(false));
        rig.phone.set_sessions(vec![Session { updated: 99_000, ..paused }]);
        rig.media.changed(&rig.conn());
        assert!(updates(&rig).is_empty(), "a paused player stays where it is");
        rig.phone.set_volume_now(9);
        assert_eq!(infos(&push(&rig)).len(), 1, "another volume");
    }

    #[test]
    fn durations_round_trip_and_saturate() {
        for millis in [0, 1, 999, 61_500, 3_600_000, -1] {
            assert_eq!(Duration::of_millis(millis).to_millis(), millis);
        }
        assert_eq!(
            Duration {
                seconds: Some(i64::MAX),
                nanos: None
            }
            .to_millis(),
            i64::MAX
        );
        assert_eq!(
            Duration {
                seconds: Some(i64::MIN),
                nanos: None
            }
            .to_millis(),
            i64::MIN
        );
    }

    #[test]
    fn a_session_becomes_the_fields_the_watch_reads() {
        let mut session = player_session();
        session.actions |= ACTION_SKIP_TO_NEXT | ACTION_SKIP_TO_PREVIOUS;
        let info = info(&session);
        assert_eq!(info.session_id.as_deref(), Some("phone:org.example.player"));
        assert_eq!(info.package_name.as_deref(), Some(APP));
        assert_eq!(info.application_label.as_deref(), Some("Player"));
        assert_eq!(
            info.volume,
            Some(Volume {
                min: Some(0),
                max: Some(15),
                volume: Some(7),
                muted: Some(false)
            })
        );
        assert_eq!(
            (info.play_when_ready, info.is_playing, info.playback_state),
            (Some(true), Some(true), Some(3))
        );
        assert_eq!(info.position.as_ref().unwrap().position.as_ref().unwrap().to_millis(), 30_000);
        let metadata = info.metadata.as_ref().unwrap();
        assert_eq!(
            (metadata.title.as_deref(), metadata.artist.as_deref()),
            (Some("Song"), Some("Artist"))
        );
        assert_eq!(metadata.duration.as_ref().unwrap().to_millis(), 240_000);
        let on = Some(true);
        let off = Some(false);
        let expected = PlayerCommands {
            play_pause: on,
            seek_in_item: on,
            previous_item: on,
            previous: on,
            next_item: on,
            next: on,
            seek_back: off,
            seek_forward: off,
            set_volume: on,
            adjust_volume: on,
        };
        assert_eq!(info.commands, Some(expected));
    }

    #[test]
    fn a_session_is_on_the_wire_under_the_field_numbers_of_the_watch() {
        // Written by hand from the names in docs/samsung/media-bridge.md. No stock capture holds a session.
        let session = Session {
            package: "p".into(),
            label: "L".into(),
            state: STATE_PLAYING,
            position: 1500,
            title: "T".into(),
            queue_id: 5,
            queue: vec![Item {
                id: 5,
                title: "Q".into(),
                uri: "u".into(),
                ..Default::default()
            }],
            ..Default::default()
        };
        let mut info = info(&session);
        info.application_icon = Some("i".into());
        info.metadata.as_mut().unwrap().artwork = Some("a".into());
        let expected = [
            "0a0770686f6e653a70",                             // 1 "phone:p"
            "120170",                                         // 2 "p"
            "22014c",                                         // 4 "L"
            "2a0169",                                         // 5 "i"
            "3a080800100f18072000",                           // 7 volume 0..15 at 7, not muted
            "4001",                                           // 8
            "4803",                                           // 9 ready
            "520a0a0808011080cab5ee01",                       // 10 1 s and 500,000,000 ns
            "6000",                                           // 12 item 0
            "6a060a0154320161",                               // 13 title, artwork
            "720e0a0c080110001a060a0151420175",               // 14 one item: seekable, not a placeholder, title, uri
            "8201140800100018002000280030003800400048015001", // 16
            "b80101",                                         // 23
        ];
        assert_eq!(hex(&info.encode_to_vec()), expected.concat());
    }

    #[test]
    fn a_session_without_media_and_without_volume_stays_minimal() {
        let info = session_info(
            &Session {
                package: APP.into(),
                ..Default::default()
            },
            &Audio::default(),
            QUEUE_ITEMS,
        );
        assert_eq!((info.play_when_ready, info.playback_state), (Some(false), Some(1)));
        assert_eq!((info.position, info.volume, info.application_label), (None, None, None));
        assert_eq!(info.metadata, Some(Metadata::default()));
        assert_eq!(info.commands.unwrap().play_pause, Some(false));
    }

    #[test]
    fn the_framework_states_map_to_those_of_the_protocol() {
        let states = [
            STATE_NONE,
            STATE_ERROR,
            STATE_STOPPED,
            STATE_PAUSED,
            STATE_PLAYING,
            STATE_BUFFERING,
            STATE_CONNECTING,
        ];
        assert_eq!(states.map(playback_state), [1, 1, 4, 3, 3, 2, 2]);
    }

    #[test]
    fn next_and_previous_count_when_a_custom_action_does_them() {
        // Resonus on the Pixel 10a, 2026-11-29: no bit for next or previous.
        let custom = |name: &str, id: &str| CustomAction {
            name: name.into(),
            action: format!("expo.modules.audio.action.{id}"),
            show_on_wear: None,
        };
        let favorite = custom("Add to favorites", "FAVORITE");
        let mut session = player_session();
        session.actions = 7_339_981;
        session.custom = vec![
            custom("Skip Previous", "SKIP_PREVIOUS"),
            custom("Skip Next", "SKIP_NEXT"),
            favorite.clone(),
        ];
        let commands = player_commands(&session);
        assert_eq!(
            [commands.next, commands.next_item, commands.previous, commands.previous_item],
            [Some(true); 4]
        );
        assert_eq!([commands.seek_forward, commands.seek_back], [Some(false); 2]);

        session.custom = vec![favorite];
        let commands = player_commands(&session);
        assert_eq!([commands.next, commands.previous], [Some(false); 2]);
    }

    #[test]
    fn the_queue_goes_with_the_index_of_its_current_item() {
        let mut session = Session {
            queue: queue(30),
            queue_id: 10_004,
            ..player_session()
        };
        let shown = info(&session);
        assert_eq!(shown.current_item, Some(4));
        let items = shown.queue.unwrap().items;
        assert_eq!(items.len(), 30);
        assert_eq!(items[0].metadata.as_ref().unwrap().title.as_deref(), Some("Track 0"));

        // No item named by the playback state: the watch shows the current track alone.
        session.queue_id = -1;
        let none = info(&session);
        assert_eq!((none.current_item, none.queue), (None, None));
    }

    #[test]
    fn the_stock_subscription_is_answered_and_changes_are_pushed_with_its_token() {
        let rig = Rig::new();
        rig.media.changed(&rig.conn());
        assert!(updates(&rig).is_empty(), "no subscription yet");

        let first = subscribe(&rig);
        assert_eq!(hex(&first.encode_to_vec()), UPDATE_ANSWER);

        rig.phone.set_sessions(vec![player_session()]);
        let pushed = push(&rig);
        assert_eq!(pushed.subscription_token.as_deref(), Some(TOKEN));
        assert_eq!(pushed.command_token, None);
        assert_eq!(infos(&pushed)[0].session_id.as_deref(), Some("phone:org.example.player"));

        // Another connection has no subscription.
        let other = FakeConnection::new();
        rig.media.changed(&other.conn());
        assert!(other.rpcs().is_empty());
    }

    #[test]
    fn commands_run_and_the_answer_carries_their_token() {
        let rig = Rig::playing();
        let play = Kind::Play(Flag { value: Some(true) });
        ask(&rig, &commands(None, None, vec![play.clone()]));
        let answer = update(&rig);
        assert_eq!((answer.subscription_token, answer.command_token), (None, None));

        subscribe(&rig);
        ask(&rig, &commands(None, Some("cmd-7"), vec![play, Kind::Next(Empty {})]));
        let answer = update(&rig);
        assert_eq!(answer.command_token.as_deref(), Some("cmd-7"));
        assert_eq!(answer.subscription_token.as_deref(), Some(TOKEN));
        assert_eq!(infos(&answer).len(), 1);
        assert_eq!(rig.phone.calls(), ["1 play", "1 play", "1 key 87"]);
    }

    #[test]
    fn every_command_reaches_the_player() {
        let rig = Rig::playing();
        let session = Session {
            queue: queue(4),
            queue_id: 10_000,
            actions: ACTION_SKIP_TO_NEXT,
            ..player_session()
        };
        rig.phone.set_sessions(vec![session]);
        let kinds = vec![
            Kind::Play(Flag { value: None }),
            Kind::Next(Empty {}),
            Kind::Previous(Empty {}),
            Kind::SeekTo(SeekTo {
                position: Some(Duration::of_millis(90_000)),
            }),
            Kind::SeekForward(Empty {}),
            Kind::SeekBack(Empty {}),
            Kind::SetVolume(Number { value: Some(25) }),
            Kind::VolumeUp(Empty {}),
            Kind::VolumeDown(Empty {}),
            Kind::Mute(Flag { value: Some(true) }),
            Kind::Custom(Text {
                value: Some("thumbs_up".into()),
            }),
            Kind::QueueItem(Number { value: Some(3) }),
        ];
        ask(&rig, &commands(Some("phone:org.example.player"), None, kinds));
        let expected = [
            "1 pause",
            "1 next",
            "1 key 88",
            "1 seek 90000",
            "1 key 90",
            "1 key 89",
            "volume 15",
            "adjust 1",
            "adjust -1",
            "mute true",
            "1 custom thumbs_up",
            "1 queue 10003",
        ];
        assert_eq!(rig.phone.calls(), expected);
        assert_eq!(rig.last_line(), "Media commands from the watch: 12 applied, 0 failed");
    }

    #[test]
    fn a_command_on_the_wire_is_read_by_its_field_number() {
        // Request { 1: { 1: { 2: command }, 2: "c" } } with a command of field 12 { 1: 3 }, then an unknown one.
        let request = decode(&unhex("0a0f0a0a12046202080312026a00120163")).unwrap().commands.unwrap();
        assert_eq!(request.token.as_deref(), Some("c"));
        let kinds: Vec<_> = request.sessions[0].commands.iter().map(|command| command.kind.clone()).collect();
        assert_eq!(kinds, [Some(Kind::QueueItem(Number { value: Some(3) })), None]);
    }

    #[test]
    fn a_command_goes_to_its_session_and_a_failure_does_not_stop_the_rest() {
        let rig = Rig::playing();
        let youtube = Session {
            token: 2,
            package: "org.youtube".into(),
            state: STATE_PAUSED,
            ..player_session()
        };
        rig.phone.set_sessions(vec![youtube, player_session()]);
        let play = || Kind::Play(Flag { value: Some(true) });
        ask(
            &rig,
            &commands(Some("phone:org.youtube"), None, vec![Kind::Custom(Text { value: None }), play()]),
        );
        assert_eq!(rig.phone.calls(), ["2 play"]);
        assert_eq!(rig.last_line(), "Media commands from the watch: 1 applied, 1 failed");

        ask(&rig, &commands(Some("phone:org.other"), None, vec![play()]));
        rig.phone.set_sessions(Vec::new());
        ask(&rig, &commands(None, None, vec![play()]));
        assert!(rig.phone.calls().is_empty());
    }

    #[test]
    fn a_queue_pick_is_an_index_into_the_list_the_watch_shows() {
        let rig = Rig::playing();
        let session = |queue_id| Session {
            queue: queue(1000),
            queue_id,
            ..player_session()
        };
        let pick = |index| commands(None, None, vec![Kind::QueueItem(Number { value: Some(index) })]);
        rig.phone.set_sessions(vec![session(10_900)]);
        subscribe(&rig);
        // The phone moved on, but the watch still shows the window around item 900.
        rig.phone.set_sessions(vec![session(10_910)]);
        ask(&rig, &pick(3));
        assert_eq!(rig.phone.calls(), ["1 queue 10853"]);
        // That answer showed the window around item 910.
        ask(&rig, &pick(3));
        assert_eq!(rig.phone.calls(), ["1 queue 10863"]);
        ask(&rig, &pick(100));
        ask(&rig, &pick(-1));
        assert!(rig.phone.calls().is_empty());
    }

    #[test]
    fn an_off_bridge_answers_an_empty_list_and_runs_nothing() {
        let rig = Rig::playing();
        rig.enabled.store(false, Ordering::SeqCst);
        assert_eq!(hex(&subscribe(&rig).encode_to_vec()), UPDATE_ANSWER);
        ask(&rig, &commands(None, None, vec![Kind::Next(Empty {})]));
        assert!(rig.phone.calls().is_empty());

        // Nothing was remembered.
        rig.enabled.store(true, Ordering::SeqCst);
        rig.media.changed(&rig.conn());
        assert!(updates(&rig).is_empty());
    }

    #[test]
    fn images_go_again_after_the_switch_was_off() {
        let rig = Rig::new();
        rig.phone.set_sessions(vec![with_art(player_session(), &[1])]);
        assert_eq!(subscribe(&rig).assets.len(), 1);
        rig.enabled.store(false, Ordering::SeqCst);
        assert!(infos(&subscribe(&rig)).is_empty());
        rig.enabled.store(true, Ordering::SeqCst);
        assert_eq!(push(&rig).assets.len(), 1);
    }

    #[test]
    fn every_session_goes_and_only_the_first_carries_its_art() {
        let rig = Rig::new();
        *rig.phone.icon.lock().unwrap() = Some(vec![9]);
        let youtube = Session {
            token: 2,
            package: "org.youtube".into(),
            state: STATE_PAUSED,
            ..player_session()
        };
        rig.phone
            .set_sessions(vec![with_art(youtube, &[8, 8]), with_art(player_session(), &[1, 2, 3])]);

        let update = subscribe(&rig);
        let infos = infos(&update);
        assert_eq!(infos[0].package_name.as_deref(), Some(APP));
        assert_eq!(infos[1].package_name.as_deref(), Some("org.youtube"));
        let key = "7037807198c22a7d2b0807371d763779a84fdfcf";
        assert_eq!(artwork(&infos[0]).map(String::as_str), Some(key));
        assert_eq!(update.assets[key], [1, 2, 3]);
        assert_eq!(artwork(&infos[1]), None);
        // The two apps have the same icon here, so it goes once.
        let icon = infos[0].application_icon.clone().unwrap();
        assert_eq!(infos[1].application_icon.as_ref(), Some(&icon));
        assert_eq!(update.assets[&icon], [9]);
        assert_eq!(update.assets.len(), 2);
        assert_eq!(
            *rig.phone.icons_drawn.lock().unwrap(),
            ["org.example.player 100 webp", "org.youtube 100 webp"]
        );
    }

    #[test]
    fn an_image_goes_again_only_when_the_watch_no_longer_holds_it() {
        let rig = Rig::new();
        *rig.phone.icon.lock().unwrap() = Some(vec![9]);
        let show = |art: &[u8]| rig.phone.set_sessions(vec![with_art(player_session(), art)]);
        show(&[1]);
        assert_eq!(subscribe(&rig).assets.len(), 2, "the icon and the art");
        rig.phone.set_volume_now(8);
        let again = push(&rig);
        assert!(again.assets.is_empty());
        assert!(artwork(&infos(&again)[0]).is_some() && infos(&again)[0].application_icon.is_some());

        // The watch drops the first cover when the second track names another.
        show(&[2]);
        assert_eq!(push(&rig).assets.into_values().collect::<Vec<_>>(), [[2]]);
        show(&[1]);
        assert_eq!(push(&rig).assets.into_values().collect::<Vec<_>>(), [[1]]);

        // The watch lost its state: everything goes again.
        let options = Some(Options { state_lost: Some(true) });
        let subscription = Some(Subscription {
            token: Some("lost-1".into()),
            parts: Vec::new(),
            options,
        });
        ask(
            &rig,
            &WatchRequest {
                commands: None,
                subscription,
            }
            .encode_to_vec(),
        );
        let lost = update(&rig);
        assert_eq!((lost.subscription_token.as_deref(), lost.assets.len()), (Some("lost-1"), 2));

        // So does a new connection.
        let other = FakeConnection::new();
        rig.media.on_rpc(&other.conn(), &rpc(WATCH_REQUEST, &unhex(SUBSCRIBE)));
        let first = Update::decode(other.rpcs()[0].raw_data.as_deref().unwrap()).unwrap();
        assert_eq!(first.assets.len(), 2);
        assert_eq!(rig.phone.icons_drawn.lock().unwrap().len(), 1, "the icon is drawn once");
    }

    #[test]
    fn an_icon_that_could_not_be_drawn_is_asked_for_again() {
        let rig = Rig::playing();
        assert_eq!(infos(&subscribe(&rig))[0].application_icon, None);
        *rig.phone.icon.lock().unwrap() = Some(vec![9]);
        assert_eq!(push(&rig).assets.len(), 1);
    }

    #[test]
    fn an_update_that_is_too_large_loses_icons_then_queue_then_art() {
        let session = |package: &str, updated, title: usize| Session {
            package: package.into(),
            updated,
            queue: (0..100)
                .map(|id| Item {
                    id,
                    title: "x".repeat(title),
                    ..Default::default()
                })
                .collect(),
            queue_id: 50,
            ..with_art(player_session(), &vec![7; 32 * 1024])
        };
        let sent = |icon: usize, sessions: Vec<Session>| {
            let rig = Rig::new();
            *rig.phone.icon.lock().unwrap() = None;
            // A different icon for each app, so each one counts.
            for (i, session) in sessions.iter().enumerate() {
                let icon = Arc::new(Image::new(vec![i as u8; icon]));
                lock(&rig.media.adaptive.icons).insert(session.package.clone(), icon);
            }
            rig.phone.set_sessions(sessions);
            let update = subscribe(&rig);
            assert!(update.encoded_len() <= UPDATE_BYTES);
            let infos = infos(&update);
            let items = |i: usize| {
                infos
                    .get(i)
                    .and_then(|info| info.queue.as_ref())
                    .map_or(0, |queue| queue.items.len())
            };
            let icon = |i: usize| infos.get(i).is_some_and(|info| info.application_icon.is_some());
            (icon(0), icon(1), items(0), items(1), artwork(&infos[0]).is_some())
        };
        assert_eq!(
            sent(5_000, vec![session("a", 2, 20), session("b", 1, 20)]),
            (true, true, 100, 100, true)
        );
        assert_eq!(
            sent(25_000, vec![session("a", 2, 200), session("b", 1, 200)]),
            (true, false, 100, 20, true)
        );
        assert_eq!(
            sent(5_000, vec![session("a", 2, 700), session("b", 1, 700)]),
            (true, false, 50, 0, true)
        );
        let mut large = session("a", 2, 20);
        large.art = STANDARD.encode(vec![7; 95 * 1024]);
        assert_eq!(sent(5_000, vec![large]), (true, false, 0, 0, false));
    }

    #[test]
    fn after_a_disconnect_nothing_is_pushed() {
        let rig = Rig::playing();
        subscribe(&rig);
        rig.media.on_disconnected(&rig.conn());
        rig.media.changed(&rig.conn());
        assert!(updates(&rig).is_empty());
    }
}
