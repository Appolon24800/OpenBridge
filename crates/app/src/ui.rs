//! Puts the engine's [`View`] on the screen and turns taps into events.
//!
//! The window lives on a thread of its own and may come and go while the engine runs. The page stack
//! outlives it, so that a window that comes back shows the same page.

use std::cell::RefCell;
use std::collections::HashMap;
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};

use base64::Engine as _;
use openbridge_datalayer::watchinfo::{Edit, SettingGroup as WatchGroup};
use openbridge_media::Action;
use slint::{ComponentHandle, Image, ModelRc, Rgba8Pixel, SharedPixelBuffer, SharedString, VecModel, Weak};

use crate::developer::{HandshakeText, IdentityText};
use crate::engine::{Engine, Event, FaceChange, Page, Switch};
use crate::platform::Phone;
use crate::view::*;
use crate::{text, theme};

mod generated {
    #![allow(clippy::all)]
    slint::include_modules!();
}
pub use generated::*;

/// How many frames count as drawn. The first ones may still show the window while it lays itself out.
const DRAWN: u32 = 3;
const QUEUE_ROWS: usize = 100;

static WINDOW: Mutex<Option<Weak<AppWindow>>> = Mutex::new(None);
static STACK: Mutex<Vec<Screen>> = Mutex::new(Vec::new());
static DIALOG: AtomicBool = AtomicBool::new(false);
static FRAMES: AtomicU32 = AtomicU32::new(0);
static SAFE_AREA: Mutex<(u32, u32)> = Mutex::new((0, 0));

thread_local! {
    static SHOWN: RefCell<Option<Shown>> = const { RefCell::new(None) };
}

/// The models and what was last put in them.
struct Shown {
    view: Arc<View>,
    apps: Rc<VecModel<AppRow>>,
    filter: String,
    icons: HashMap<String, Image>,
    /// By digest.
    pictures: HashMap<String, Image>,
    art: (String, Option<Image>),
}

fn on_window(f: impl FnOnce(&AppWindow) + Send + 'static) {
    let window = WINDOW.lock().unwrap().clone();
    if let Some(window) = window {
        // Fails when the window has just closed: there is nothing to do then.
        let _ = window.upgrade_in_event_loop(move |window| f(&window));
    }
}

/// Shows each new view of the engine.
pub fn follow(engine: &Arc<Engine>) {
    engine.on_view(|view| on_window(move |window| show(window, view)));
}

pub fn safe_area(top: u32, bottom: u32) {
    *SAFE_AREA.lock().unwrap() = (top, bottom);
    on_window(apply_safe_area);
}

fn apply_safe_area(window: &AppWindow) {
    let (top, bottom) = *SAFE_AREA.lock().unwrap();
    let scale = window.window().scale_factor();
    window.global::<SafeArea>().set_top(top as f32 / scale);
    window.global::<SafeArea>().set_bottom(bottom as f32 / scale);
}

/// The colors, dark mode, or the animation setting changed.
pub fn theme_changed() {
    on_window(|window| {
        if let Some(engine) = crate::android::engine() {
            apply_look(window, engine.phone());
        }
    });
}

#[derive(Default, serde::Deserialize)]
#[serde(default)]
struct Look {
    /// The wallpaper's color, 0xRRGGBB. `None` before Android 12.
    seed: Option<u32>,
    dark: bool,
    animations: bool,
}

fn apply_look(window: &AppWindow, phone: &Phone) {
    let look: Look = phone.read("look", &[]).unwrap_or_default();
    theme::apply(window, look.seed.unwrap_or(theme::DEFAULT_SEED), look.dark);
    window.global::<Motion>().set_reduced(!look.animations);
}

/// The system's back: closes a dialog, or the page. False at the home screen, where Android leaves the app.
pub fn back() -> bool {
    if STACK.lock().unwrap().is_empty() && !DIALOG.load(Ordering::SeqCst) {
        return false;
    }
    on_window(|window| {
        let overlay = window.global::<Overlay>();
        if overlay.get_dialog() != DialogKind::None {
            overlay.set_dialog(DialogKind::None);
        } else {
            window.global::<App>().invoke_back();
        }
    });
    true
}

pub fn frames_drawn() -> bool {
    FRAMES.load(Ordering::SeqCst) >= DRAWN
}

/// Runs the window until Android closes it.
pub fn run(engine: &'static Arc<Engine>) -> Result<(), slint::PlatformError> {
    FRAMES.store(0, Ordering::SeqCst);
    DIALOG.store(false, Ordering::SeqCst);
    let window = AppWindow::new()?;
    count_frames(&window);
    apply_look(&window, engine.phone());
    apply_safe_area(&window);
    connect(&window, engine);
    SHOWN.set(Some(Shown {
        view: Arc::default(),
        apps: Rc::default(),
        filter: String::new(),
        icons: HashMap::new(),
        pictures: HashMap::new(),
        art: Default::default(),
    }));
    *WINDOW.lock().unwrap() = Some(window.as_weak());
    show(&window, engine.view());
    go(&window, engine);
    let result = window.run();
    *WINDOW.lock().unwrap() = None;
    SHOWN.set(None);
    result
}

fn count_frames(window: &AppWindow) {
    let weak = window.as_weak();
    let result = window.window().set_rendering_notifier(move |state, _| match state {
        slint::RenderingState::RenderingSetup => FRAMES.store(0, Ordering::SeqCst),
        // Nothing moves after the first frame, so each of the next ones is asked for.
        slint::RenderingState::AfterRendering if FRAMES.fetch_add(1, Ordering::SeqCst) < DRAWN => {
            if let Some(window) = weak.upgrade() {
                window.window().request_redraw();
            }
        }
        _ => {}
    });
    if let Err(e) = result {
        log::error!("frames cannot be counted: {e}");
        FRAMES.store(DRAWN, Ordering::SeqCst);
    }
}

/// Shows the page on top of the stack.
fn go(window: &AppWindow, engine: &Engine) {
    let top = STACK.lock().unwrap().last().copied();
    let app = window.global::<App>();
    app.set_can_go_back(top.is_some());
    app.set_screen(top.unwrap_or(Screen::Watch));
    engine.send(Event::Page(match top {
        Some(Screen::Notifications) => Page::Notifications,
        Some(Screen::Media) => Page::Media,
        Some(Screen::Faces) => Page::Faces,
        Some(Screen::Developer) => Page::Developer,
        _ => Page::Other,
    }));
}

fn connect(window: &AppWindow, engine: &'static Arc<Engine>) {
    let app = window.global::<App>();
    let weak = window.as_weak();
    macro_rules! on {
        ($set:ident, || $event:expr) => {
            app.$set(move || engine.send($event));
        };
        ($set:ident, |$arg:ident| $event:expr) => {
            app.$set(move |$arg| engine.send($event));
        };
        ($set:ident, |$one:ident, $two:ident| $event:expr) => {
            app.$set(move |$one, $two| engine.send($event));
        };
    }
    let w = weak.clone();
    app.on_open(move |screen| {
        {
            let mut stack = STACK.lock().unwrap();
            match stack.iter().position(|s| *s == screen) {
                _ if screen == Screen::Watch => stack.clear(),
                Some(at) => stack.truncate(at + 1),
                None => stack.push(screen),
            }
        }
        if let Some(window) = w.upgrade() {
            go(&window, engine);
        }
    });
    let w = weak.clone();
    app.on_back(move || {
        STACK.lock().unwrap().pop();
        if let Some(window) = w.upgrade() {
            go(&window, engine);
        }
    });
    let w = weak.clone();
    app.on_filter_apps(move |filter| {
        SHOWN.with_borrow_mut(|shown| shown.as_mut().unwrap().filter = filter.trim().to_lowercase());
        if let Some(window) = w.upgrade() {
            show_apps(&window);
        }
    });

    app.on_dialog_open(|open| DIALOG.store(open, Ordering::SeqCst));
    on!(on_tap_version, || Event::TapVersion);
    // The setup ends with Connect. The home screen then shows how it goes.
    let w = weak.clone();
    let connected = move |event: Event| {
        engine.send(event);
        STACK.lock().unwrap().retain(|s| *s != Screen::Setup);
        if let Some(window) = w.upgrade() {
            go(&window, engine);
        }
    };
    app.on_connect(move || connected(Event::Connect));
    on!(on_send_log, || Event::SendLog);
    on!(on_disconnect, || Event::Disconnect);
    on!(on_choose_watch, |address| Event::ChooseWatch(address.into()));
    on!(on_forget_watch, || Event::ForgetWatch);
    on!(on_allow_nearby, || Event::AllowNearby);
    app.on_allow_notification_access(|| engine.phone().act("openNotificationAccess", &[]));
    app.on_open_bluetooth_settings(|| engine.phone().act("openBluetoothSettings", &[]));
    app.on_open_health_settings(|| engine.phone().act("openHealthSettings", &[]));
    on!(on_set_notifications, |on| Event::Set(Switch::Notifications, on));
    on!(on_set_alarms, |on| Event::Set(Switch::Alarms, on));
    on!(on_set_app, |package, on| Event::SetApp(package.into(), on));
    on!(on_open_store, || Event::OpenStore);
    on!(on_ring_watch, |on| Event::Ring(on));
    on!(on_change_setting, |path, choice| Event::ChangeSetting(
        path.into(),
        choice.max(0) as usize
    ));
    on!(on_show_face, |id| Event::Face(FaceChange::Show(id)));
    on!(on_remove_face, |id| Event::Face(FaceChange::Remove(id)));
    on!(on_add_face, |component| Event::Face(FaceChange::Add(component.into())));
    on!(on_set_media, |on| Event::Set(Switch::Media, on));
    app.on_media_command(|command| {
        let action = match command.as_str() {
            "play" => Action::Play,
            "pause" => Action::Pause,
            "next" => Action::Next,
            "previous" => Action::Previous,
            "volume-up" => Action::VolumeUp,
            "volume-down" => Action::VolumeDown,
            other => return log::error!("unknown media command {other}"),
        };
        engine.send(Event::Media(action));
    });
    app.on_play_queue_item(|index| {
        let view = engine.view();
        let item = view
            .players
            .first()
            .and_then(|p| p.queue_window(QUEUE_ROWS))
            .and_then(|(_, items)| items.get(index.max(0) as usize).map(|i| i.id));
        if let Some(id) = item {
            engine.send(Event::Media(Action::QueueItem(id)));
        }
    });
    on!(on_set_internet, |on| Event::Set(Switch::Internet, on));
    on!(on_set_health, |on| Event::Set(Switch::Health, on));
    on!(on_set_health_write, |on| Event::Set(Switch::HealthWrite, on));
    on!(on_allow_health, || Event::AllowHealth);
    on!(on_sync_health, |everything| Event::SyncHealth { everything });
    on!(on_remove_health, || Event::RemoveHealth);
    on!(on_save_identity, |i| Event::SaveIdentity(IdentityText {
        node_id: i.node_id.into(),
        name: i.name.into(),
        android_id: i.android_id.into(),
        network_id: i.network_id.into(),
        seq_start: i.seq_start.into(),
    }));
    on!(on_regenerate_node_id, || Event::RegenerateNode);
    on!(on_save_handshake, |h| Event::SaveHandshake(HandshakeText {
        sync_version: h.sync_version.into(),
        unknown4: h.unknown4.into(),
        peer_version: h.peer_version.into(),
        peer_min_version: h.peer_min_version.into(),
        cloud_seq_id: h.cloud_seq_id.into(),
        heartbeat_ms: h.heartbeat_ms.into(),
        peer_timeout_ms: h.peer_timeout_ms.into(),
        handshake_timeout_ms: h.handshake_timeout_ms.into(),
        max_piece: h.max_piece.into(),
        connect_first: h.connect_first,
        migrating: h.migrating,
        send_sync_start: h.send_sync_start,
        heartbeat_after_rpc: h.heartbeat_after_rpc,
        single_attempt: h.single_attempt,
    }));
    on!(on_reset_handshake, || Event::ResetHandshake);
    on!(on_set_companion_identity, |on| Event::Set(Switch::CompanionIdentity, on));
    on!(on_set_plugin_handshake, |on| Event::Set(Switch::PluginHandshake, on));
    on!(on_save_phone_name, |name| Event::SavePhoneName(name.into()));
    on!(on_set_frame_log, |on| Event::Set(Switch::FrameLog, on));
    on!(on_set_alarm_alert, |on| Event::Set(Switch::AlarmAlert, on));
    on!(on_set_alarm_notification, |on| Event::Set(Switch::AlarmCard, on));
    on!(on_clear_log, || Event::ClearLog);
    on!(on_scan, |on| Event::Scan(on));
    on!(on_set_scan_all, |all| Event::ScanAll(all));
    on!(on_pair_watch, || Event::PairWatch);
    on!(on_ask_transfer, || Event::AskTransfer);
    on!(on_associate, || Event::Associate);
}

fn model<T: Clone + 'static>(rows: impl IntoIterator<Item = T>) -> ModelRc<T> {
    ModelRc::new(VecModel::from_iter(rows))
}

/// Puts `new` in place, and touches only the rows that changed: the list keeps its scroll position.
fn sync<T: Clone + PartialEq + 'static>(model: &VecModel<T>, new: Vec<T>) {
    use slint::Model;
    if model.row_count() != new.len() {
        return model.set_vec(new);
    }
    for (i, row) in new.into_iter().enumerate() {
        if model.row_data(i).as_ref() != Some(&row) {
            model.set_row_data(i, row);
        }
    }
}

fn picture(data: &[u8]) -> Option<Image> {
    let image = image::load_from_memory(data).ok()?.into_rgba8();
    let buffer = SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(&image, image.width(), image.height());
    Some(Image::from_rgba8(buffer))
}

fn show(window: &AppWindow, new: Arc<View>) {
    let Some(old) = SHOWN.with_borrow_mut(|s| s.as_mut().map(|s| std::mem::replace(&mut s.view, new.clone()))) else {
        return;
    };
    let app = window.global::<App>();
    let v = &*new;
    // Each part is set only when it changed. The first view differs from the empty one in what matters, and
    // the empty one is what the window starts with.
    macro_rules! part {
        ($field:ident, $set:ident, $make:expr) => {
            if old.$field != v.$field {
                app.$set($make(&v.$field));
            }
        };
    }
    part!(version, set_version, SharedString::from);
    part!(developer_unlocked, set_developer_unlocked, |b: &bool| *b);
    part!(watch, set_watch, watch);
    part!(bonded, set_bonded, devices);
    part!(scanned, set_scanned, devices);
    part!(scan_all, set_scan_all, |b: &bool| *b);
    part!(notifications, set_notifications, service);
    part!(alarms, set_alarms, service);
    part!(apps_loading, set_apps_loading, |b: &bool| *b);
    part!(media, set_media, service);
    part!(internet, set_internet, service);
    part!(internet_rows, set_internet_rows, rows);
    part!(health, set_health, service);
    part!(health_state, set_health_state, health);
    part!(health_records, set_health_records, rows);
    part!(watch_settings, set_watch_settings, setting_groups);
    part!(ring, set_ring, |line: &&str| SharedString::from(*line));
    part!(about, set_about, groups);
    part!(developer, set_developer, developer);
    part!(log, set_log, |lines: &Vec<crate::applog::Line>| model(lines.iter().map(|l| {
        LogRow {
            time: (&l.time).into(),
            text: (&l.text).into(),
            error: l.error,
        }
    })));
    part!(toast, set_toast, SharedString::from);
    if old.permissions != v.permissions || old.can_connect != v.can_connect {
        let p = &v.permissions;
        app.set_setup(SetupState {
            nearby_allowed: p.nearby,
            bluetooth_on: p.bluetooth_on,
            notification_access: p.notification_access,
            post_notifications: p.post_notifications,
            can_connect: v.can_connect,
        });
    }
    if old.faces != v.faces || old.more_faces != v.more_faces || old.pictures != v.pictures {
        app.set_faces(faces(&v.faces, v));
        app.set_more_faces(faces(&v.more_faces, v));
    }
    if old.players != v.players {
        show_queue(&app, v);
    }
    // The position moves on its own, so it is set each time.
    app.set_playing(playing(v));
    if old.apps != v.apps || !Arc::ptr_eq(&old.icons, &v.icons) {
        show_apps(window);
    }
}

fn watch(w: &WatchView) -> Watch {
    Watch {
        chosen: w.chosen,
        name: (&w.name).into(),
        link: match w.link {
            LinkView::None => LinkState::None,
            LinkView::Off => LinkState::Off,
            LinkView::Connecting => LinkState::Connecting,
            LinkView::Connected => LinkState::Connected,
            LinkView::Failed => LinkState::Failed,
        },
        status: (&w.status).into(),
        detail: (&w.detail).into(),
        detail_is_error: w.detail_is_error,
        battery: w.battery.map_or(-1, i32::from),
        charging: w.charging,
        power: (&w.power).into(),
        states: (&w.states).into(),
        fix: w.fix.into(),
    }
}

/// The side of a picture of a face on the page, in pixels of a dense screen.
const FACE_PIXELS: u32 = 330;

fn faces(list: &[FaceView], view: &View) -> ModelRc<FaceRow> {
    let picture = |digest: &str| {
        SHOWN.with_borrow_mut(|shown| {
            let shown = shown.as_mut()?;
            if !shown.pictures.contains_key(digest) {
                let image = image::load_from_memory(view.pictures.get(digest)?).ok()?;
                let image = image.thumbnail(FACE_PIXELS, FACE_PIXELS).into_rgba8();
                let buffer = SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(&image, image.width(), image.height());
                shown.pictures.insert(digest.into(), Image::from_rgba8(buffer));
            }
            shown.pictures.get(digest).cloned()
        })
    };
    model(list.iter().map(|f| {
        let picture = picture(&f.picture);
        FaceRow {
            id: f.id.unwrap_or(-1),
            component: (&f.component).into(),
            name: (&f.name).into(),
            has_picture: picture.is_some(),
            picture: picture.unwrap_or_default(),
            active: f.active,
            busy: f.busy,
        }
    }))
}

fn setting_groups(list: &Vec<WatchGroup>) -> ModelRc<SettingGroup> {
    model(list.iter().map(|group| SettingGroup {
        title: group.title.into(),
        rows: model(group.rows.iter().map(|r| {
            let (kind, choices, current) = match &r.edit {
                Edit::Nothing => (SettingKind::Fixed, &[][..], 0),
                Edit::Switch(on) => (SettingKind::Toggle, &[][..], i32::from(*on)),
                Edit::Choice(names, current) => (SettingKind::Choice, &names[..], *current as i32),
            };
            SettingRow {
                path: r.path.into(),
                label: r.label.into(),
                value: (&r.value).into(),
                kind,
                choices: model(choices.iter().map(SharedString::from)),
                current,
            }
        })),
    }))
}

fn service(s: &ServiceView) -> Service {
    Service {
        enabled: s.enabled,
        line: (&s.line).into(),
        attention: s.attention,
    }
}

fn row((label, value): &(String, String)) -> Row {
    Row {
        label: label.into(),
        value: value.into(),
    }
}

fn rows(list: &Rows) -> ModelRc<Row> {
    model(list.iter().map(row))
}

fn groups(list: &Vec<(String, Rows)>) -> ModelRc<RowGroup> {
    model(list.iter().map(|(title, list)| RowGroup {
        title: title.into(),
        rows: rows(list),
    }))
}

fn devices(list: &Vec<DeviceView>) -> ModelRc<DeviceRow> {
    model(list.iter().map(|d| DeviceRow {
        address: (&d.address).into(),
        name: (&d.name).into(),
        detail: (&d.detail).into(),
        selected: d.selected,
        usable: d.usable,
    }))
}

fn health(h: &HealthView) -> HealthState {
    HealthState {
        provider: h.provider.into(),
        write: h.write,
        granted: h.granted,
        needed: h.needed,
        request_unchanged: h.request_unchanged,
        last_sync: (&h.last_sync).into(),
        waiting: h.waiting,
        busy: h.busy,
        error: (&h.error).into(),
        can_sync: h.can_sync,
    }
}

fn developer(d: &DeveloperView) -> Developer {
    let (i, h) = (&d.identity, &d.handshake);
    Developer {
        session: (&d.session).into(),
        identity: Identity {
            node_id: (&i.node_id).into(),
            name: (&i.name).into(),
            android_id: (&i.android_id).into(),
            network_id: (&i.network_id).into(),
            seq_start: (&i.seq_start).into(),
        },
        handshake: Handshake {
            sync_version: (&h.sync_version).into(),
            unknown4: (&h.unknown4).into(),
            peer_version: (&h.peer_version).into(),
            peer_min_version: (&h.peer_min_version).into(),
            cloud_seq_id: (&h.cloud_seq_id).into(),
            heartbeat_ms: (&h.heartbeat_ms).into(),
            peer_timeout_ms: (&h.peer_timeout_ms).into(),
            handshake_timeout_ms: (&h.handshake_timeout_ms).into(),
            max_piece: (&h.max_piece).into(),
            connect_first: h.connect_first,
            migrating: h.migrating,
            send_sync_start: h.send_sync_start,
            heartbeat_after_rpc: h.heartbeat_after_rpc,
            single_attempt: h.single_attempt,
        },
        companion_identity: d.companion_identity,
        plugin_handshake: d.plugin_handshake,
        alarm_alert: d.alarm_alert,
        alarm_card: d.alarm_card,
        phone_name: (&d.phone_name).into(),
        frame_log: d.frame_log,
        dump_file: (&d.dump_file).into(),
        scanning: d.scanning,
        scan_error: (&d.scan_error).into(),
        transfer: d.transfer.into(),
        transfer_running: d.transfer_running,
        associations: (&d.associations).into(),
        error: (&d.error).into(),
    }
}

fn show_queue(app: &App, v: &View) {
    // The first one has the card of its own.
    app.set_players(model(v.players.iter().skip(1).map(|p| Player {
        package: (&p.package).into(),
        app: (&p.label).into(),
        title: (&p.title).into(),
        artist: (&p.artist).into(),
        playing: p.is_playing(),
    })));
    let queue = v.players.first().and_then(|p| p.queue_window(QUEUE_ROWS));
    let rows: Vec<QueueRow> = queue.map_or_else(Vec::new, |(current, items)| {
        let row = |(i, item): (usize, &openbridge_media::player::QueueItem)| QueueRow {
            title: (&item.title).into(),
            subtitle: (&item.subtitle).into(),
            current: i == current,
        };
        items.iter().enumerate().map(row).collect()
    });
    app.set_queue(model(rows));
}

fn playing(v: &View) -> Playing {
    let Some(p) = v.players.first() else {
        return Playing {
            volume: v.audio.volume,
            max_volume: v.audio.max,
            ..Default::default()
        };
    };
    let art = SHOWN.with_borrow_mut(|shown| {
        let art = &mut shown.as_mut()?.art;
        if art.0 != p.art {
            let bytes = base64::engine::general_purpose::STANDARD.decode(&p.art).ok();
            *art = (p.art.clone(), bytes.and_then(|b| picture(&b)));
        }
        art.1.clone()
    });
    let mut position = p.position.max(0);
    if p.is_playing() && p.updated > 0 {
        position += ((elapsed_realtime() - p.updated).max(0) as f64 * f64::from(p.speed)) as i64;
    }
    if p.duration > 0 {
        position = position.min(p.duration);
    }
    Playing {
        active: true,
        title: (&p.title).into(),
        artist: (&p.artist).into(),
        app: (&p.label).into(),
        has_art: art.is_some(),
        art: art.unwrap_or_default(),
        playing: p.is_playing(),
        position: text::duration(position).into(),
        duration: if p.duration > 0 {
            text::duration(p.duration).into()
        } else {
            SharedString::new()
        },
        progress: if p.duration > 0 { position as f32 / p.duration as f32 } else { 0.0 },
        can_previous: p.can_skip_previous(),
        can_next: p.can_skip_next(),
        volume: v.audio.volume,
        max_volume: v.audio.max,
    }
}

/// `SystemClock.elapsedRealtime`: milliseconds since the start of the phone, with its sleep.
fn elapsed_realtime() -> i64 {
    let mut now = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    // SAFETY: the call writes to `now`, which is valid and ours.
    unsafe { libc::clock_gettime(libc::CLOCK_BOOTTIME, &mut now) };
    now.tv_sec * 1000 + now.tv_nsec / 1_000_000
}

fn show_apps(window: &AppWindow) {
    let list = SHOWN.with_borrow_mut(|shown| {
        let shown = shown.as_mut()?;
        for (package, data) in shown.view.icons.iter() {
            if !shown.icons.contains_key(package) {
                shown.icons.insert(package.clone(), picture(data).unwrap_or_default());
            }
        }
        let wanted =
            |a: &&AppView| shown.filter.is_empty() || a.label.to_lowercase().contains(&shown.filter) || a.package.contains(&shown.filter);
        let rows = shown.view.apps.iter().filter(wanted).map(|a| {
            let icon = shown.icons.get(&a.package).cloned();
            AppRow {
                package: (&a.package).into(),
                label: (&a.label).into(),
                has_icon: icon.is_some(),
                icon: icon.unwrap_or_default(),
                allowed: a.allowed,
                posted: a.posted,
            }
        });
        let rows = rows.collect();
        sync(&shown.apps, rows);
        Some(shown.apps.clone())
    });
    if let Some(list) = list {
        window.global::<App>().set_apps(ModelRc::from(list));
    }
}
