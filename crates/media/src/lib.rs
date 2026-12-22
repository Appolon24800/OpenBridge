//! Media control from the watch.
//!
//! The watch uses two protocols of Samsung's phone plugin side by side (docs/samsung/media-bridge.md):
//! the adaptive media bridge for the sessions, and an older one for the volume, the outputs and
//! "resume playback". [`Media`] answers both from what the app's [`Phone`] reports.

mod adaptive;
mod legacy;
pub mod player;
#[cfg(test)]
mod testing;

use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use openbridge_transport::proto::Request;
use openbridge_transport::{Conn, Listener, LogFn, LogLevel};

pub use player::{Action, AppInfo, Audio, Command, Session};

/// An image format of [`Phone::icon`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum IconFormat {
    Png,
    Webp,
}

impl IconFormat {
    /// The name `Platform.appIcon` takes.
    pub fn name(self) -> &'static str {
        match self {
            IconFormat::Png => "png",
            IconFormat::Webp => "webp",
        }
    }
}

/// What the Android side does for media. Called from any thread. A read that fails gives the empty value,
/// a command that is refused gives false. No call may wait for a call into [`Media`].
pub trait Phone: Send + Sync {
    /// The active sessions, in Android's order.
    fn sessions(&self) -> Vec<Session>;
    fn audio(&self) -> Audio;
    /// Runs a command on the controller `token`.
    fn command(&self, token: i64, command: Command) -> bool;
    /// Sets the media volume, on the phone's scale.
    fn set_volume(&self, volume: i32) -> bool;
    /// One step up (1) or down (-1).
    fn adjust_volume(&self, direction: i32) -> bool;
    fn mute(&self, muted: bool) -> bool;
    fn app(&self, package: &str) -> AppInfo;
    /// The icon of an app, at most `pixels` on a side.
    fn icon(&self, package: &str, pixels: u32, format: IconFormat) -> Option<Vec<u8>>;
    /// Empty on a phone without One UI, as the stock plugin sends.
    fn one_ui_version(&self) -> String {
        String::new()
    }
}

/// What both protocols use.
struct Host {
    phone: Arc<dyn Phone>,
    enabled: Box<dyn Fn() -> bool + Send + Sync>,
    log: LogFn,
}

impl Host {
    /// The active sessions, the one the watch shows first.
    fn sessions(&self) -> Vec<Session> {
        player::shown_first(self.phone.sessions())
    }

    fn run(&self, session: &Session, action: Action) -> bool {
        let command = match action {
            Action::SetVolume(volume) => return self.phone.set_volume(volume.clamp(0, self.phone.audio().max.max(0))),
            Action::VolumeUp => return self.phone.adjust_volume(1),
            Action::VolumeDown => return self.phone.adjust_volume(-1),
            Action::Mute(muted) => return self.phone.mute(muted),
            Action::Play => Command::Play,
            Action::Pause => Command::Pause,
            Action::Next => session.next(),
            Action::Previous => session.previous(),
            Action::SeekTo(position) => Command::Seek(position),
            Action::SeekForward => Command::Key(player::android::KEY_FAST_FORWARD),
            Action::SeekBack => Command::Key(player::android::KEY_REWIND),
            Action::Custom(action) => Command::Custom(action),
            Action::QueueItem(id) => Command::Queue(id),
        };
        self.phone.command(session.token, command)
    }

    fn info(&self, line: &str) {
        (self.log)(LogLevel::Info, line);
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Media control on a connection: the [`Listener`] of both protocols, and the app's own controls.
pub struct Media {
    host: Arc<Host>,
    adaptive: adaptive::Adaptive,
    legacy: legacy::Legacy,
}

impl Media {
    /// While `enabled` says no, the watch gets an empty session list and nothing runs.
    pub fn new(phone: Arc<dyn Phone>, enabled: impl Fn() -> bool + Send + Sync + 'static, log: LogFn) -> Self {
        let host = Arc::new(Host {
            phone,
            enabled: Box::new(enabled),
            log,
        });
        Self {
            adaptive: adaptive::Adaptive::new(host.clone()),
            legacy: legacy::Legacy::new(host.clone()),
            host,
        }
    }

    /// A session, its state, its metadata or its queue changed. The caller waits for the end of a burst.
    pub fn changed(&self, conn: &Conn) {
        self.adaptive.push(conn);
        // The volume message names the app of the session.
        self.legacy.push_volume(conn);
    }

    /// The phone's volume changed, and with `outputs` also the audio outputs.
    pub fn audio_changed(&self, conn: &Conn, outputs: bool) {
        self.legacy.push_volume(conn);
        if outputs {
            self.legacy.push_outputs(conn);
        }
    }

    /// The session the watch shows, for the app's Media screen.
    pub fn now(&self) -> Option<Session> {
        self.host.sessions().into_iter().next()
    }

    /// Runs a button of the app's Media screen on the session [`Media::now`] gave, or on the one shown now
    /// when it is gone. The volume actions need no session.
    pub fn command(&self, token: Option<i64>, action: Action) -> bool {
        let mut sessions = self.host.sessions();
        let index = sessions.iter().position(|session| Some(session.token) == token).unwrap_or(0);
        let volume = matches!(
            action,
            Action::SetVolume(_) | Action::VolumeUp | Action::VolumeDown | Action::Mute(_)
        );
        if sessions.is_empty() && volume {
            sessions.push(Session::default());
        }
        sessions.get(index).is_some_and(|session| self.host.run(session, action))
    }
}

impl Listener for Media {
    fn on_rpc(&self, conn: &Conn, request: &Request) -> bool {
        self.adaptive.on_rpc(conn, request) || self.legacy.on_rpc(conn, request)
    }

    fn on_disconnected(&self, conn: &Conn) {
        self.adaptive.on_disconnected(conn);
        self.legacy.on_disconnected(conn);
    }
}

#[cfg(test)]
mod tests {
    use super::testing::*;
    use super::*;
    use openbridge_transport::testkit::rpc;

    #[test]
    fn the_apps_screen_shows_and_controls_the_watchs_session() {
        let rig = Rig::new();
        assert_eq!(rig.media.now(), None);
        assert!(!rig.media.command(None, Action::Play));
        assert!(rig.media.command(None, Action::VolumeUp), "the volume needs no session");

        let paused = Session {
            token: 8,
            package: "org.youtube".into(),
            state: 2,
            ..Default::default()
        };
        rig.phone.set_sessions(vec![paused, player_session()]);
        assert_eq!(rig.media.now().unwrap().token, 1);
        assert!(rig.media.command(None, Action::Pause));
        assert!(rig.media.command(Some(8), Action::Play));
        assert!(rig.media.command(Some(1), Action::SetVolume(99)));
        assert_eq!(rig.phone.calls(), ["adjust 1", "1 pause", "8 play", "volume 15"]);
    }

    #[test]
    fn a_request_of_another_feature_is_not_taken() {
        let rig = Rig::new();
        for path in ["/w_media_control/volume", "/some/other/path"] {
            assert!(!rig.media.on_rpc(&rig.conn(), &rpc(path, b"{}")));
        }
        assert!(rig.watch.rpcs().is_empty());
    }
}
