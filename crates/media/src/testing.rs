//! A phone that records what it is asked, and a connection to a recording watch.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use openbridge_transport::testkit::FakeConnection;
use openbridge_transport::Conn;

use crate::player::android::{ACTION_PLAY_PAUSE, ACTION_SEEK_TO, STATE_PLAYING};
use crate::player::Output;
use crate::{AppInfo, Audio, Command, IconFormat, Media, Phone, Session};

pub const APP: &str = "org.example.player";

#[derive(Default)]
pub struct FakePhone {
    pub sessions: Mutex<Vec<Session>>,
    pub audio: Mutex<Audio>,
    /// The WebP icon of every app.
    pub icon: Mutex<Option<Vec<u8>>>,
    pub refuse: AtomicBool,
    calls: Mutex<Vec<String>>,
    pub icons_drawn: Mutex<Vec<String>>,
}

impl FakePhone {
    pub fn set_sessions(&self, sessions: Vec<Session>) {
        *self.sessions.lock().unwrap() = sessions;
    }
    pub fn set_volume_now(&self, volume: i32) {
        self.audio.lock().unwrap().volume = volume;
    }
    /// The calls since the last time this was read.
    pub fn calls(&self) -> Vec<String> {
        std::mem::take(&mut self.calls.lock().unwrap())
    }
    fn call(&self, line: String) -> bool {
        self.calls.lock().unwrap().push(line);
        !self.refuse.load(Ordering::SeqCst)
    }
}

impl Phone for FakePhone {
    fn sessions(&self) -> Vec<Session> {
        self.sessions.lock().unwrap().clone()
    }
    fn audio(&self) -> Audio {
        self.audio.lock().unwrap().clone()
    }
    fn command(&self, token: i64, command: Command) -> bool {
        let value = command.value().map(|v| format!(" {v}")).unwrap_or_default();
        self.call(format!("{token} {}{value}", command.name()))
    }
    fn set_volume(&self, volume: i32) -> bool {
        let done = self.call(format!("volume {volume}"));
        if done {
            self.set_volume_now(volume);
        }
        done
    }
    fn adjust_volume(&self, direction: i32) -> bool {
        self.call(format!("adjust {direction}"))
    }
    fn mute(&self, muted: bool) -> bool {
        self.call(format!("mute {muted}"))
    }
    fn app(&self, _package: &str) -> AppInfo {
        AppInfo {
            label: "Player".into(),
            version: "1.9.4".into(),
        }
    }
    fn icon(&self, package: &str, pixels: u32, format: IconFormat) -> Option<Vec<u8>> {
        self.icons_drawn
            .lock()
            .unwrap()
            .push(format!("{package} {pixels} {}", format.name()));
        match format {
            IconFormat::Png => Some(b"\x89PNG\r\n".to_vec()),
            IconFormat::Webp => self.icon.lock().unwrap().clone(),
        }
    }
}

pub struct Rig {
    pub phone: Arc<FakePhone>,
    pub media: Media,
    pub watch: Arc<FakeConnection>,
    pub enabled: Arc<AtomicBool>,
    pub lines: Arc<Mutex<Vec<String>>>,
}

impl Rig {
    /// A phone with 15 volume steps at 7, its speaker, and no session.
    pub fn new() -> Self {
        let phone = Arc::new(FakePhone::default());
        let speaker = Output {
            id: 2,
            kind: 2,
            name: "Pixel 10a Speaker".into(),
            ..Default::default()
        };
        *phone.audio.lock().unwrap() = Audio {
            volume: 7,
            max: 15,
            outputs: vec![speaker],
            ..Default::default()
        };
        let enabled = Arc::new(AtomicBool::new(true));
        let lines = Arc::new(Mutex::new(Vec::new()));
        let (on, log) = (enabled.clone(), lines.clone());
        let media = Media::new(
            phone.clone(),
            move || on.load(Ordering::SeqCst),
            Arc::new(move |_, line| log.lock().unwrap().push(line.to_string())),
        );
        Self {
            phone,
            media,
            watch: FakeConnection::new(),
            enabled,
            lines,
        }
    }
    /// [`Rig::new`] with [`player_session`].
    pub fn playing() -> Self {
        let rig = Self::new();
        rig.phone.set_sessions(vec![player_session()]);
        rig
    }
    pub fn conn(&self) -> Conn {
        self.watch.conn()
    }
    pub fn last_line(&self) -> String {
        self.lines.lock().unwrap().last().cloned().unwrap_or_default()
    }
}

pub fn player_session() -> Session {
    Session {
        token: 1,
        package: APP.into(),
        label: "Player".into(),
        state: STATE_PLAYING,
        position: 30_000,
        actions: ACTION_PLAY_PAUSE | ACTION_SEEK_TO,
        title: "Song".into(),
        artist: "Artist".into(),
        album: "Album".into(),
        duration: 240_000,
        ..Default::default()
    }
}
