//! Draws every screen and state of OpenBridge into PNG files.
//!
//! `openbridge-preview FOLDER [WORD]` keeps only the pictures whose name contains WORD.

mod data;
mod headless;
mod theme;
// The generated code is not ours to lint.
#[allow(clippy::all)]
mod ui {
    slint::include_modules!();
}

use std::error::Error;
use std::path::PathBuf;

use slint::platform::{PointerEventButton, WindowEvent};
use slint::{ComponentHandle, LogicalPosition, ModelRc};

use data::{list, rows, service, watch};
use headless::Preview;
use ui::*;

type Prepare = fn(&Preview);

/// The everyday state: a connected watch and everything on. Each scene starts from here.
fn everyday(preview: &Preview) {
    let app = preview.ui.global::<App>();
    preview.keyboard(0.0);
    preview.ui.global::<Overlay>().set_dialog(DialogKind::None);
    app.set_toast("".into());
    app.set_version("0.4.0".into());
    app.set_developer_unlocked(false);
    app.set_can_go_back(true);
    app.set_watch(watch(LinkState::Connected, "Connected", "", 78));
    app.set_setup(SetupState {
        nearby_allowed: true,
        bluetooth_on: true,
        notification_access: true,
        post_notifications: true,
        can_connect: true,
    });
    app.set_bonded(list(vec![
        DeviceRow {
            address: "1".into(),
            name: "Galaxy Watch6 Classic".into(),
            selected: true,
            usable: true,
            ..Default::default()
        },
        DeviceRow {
            address: "2".into(),
            name: "Sample watch".into(),
            usable: true,
            ..Default::default()
        },
    ]));
    app.set_notifications(service(true, "38 apps"));
    app.set_alarms(service(true, "On"));
    app.set_media(service(true, "Harbour Lights at Dawn"));
    app.set_internet(service(true, "Ready, 12.4 MB shared"));
    app.set_health(service(true, "Synced 5 minutes ago"));
    app.set_apps_loading(false);
    app.set_app_filter("".into());
    app.set_apps(data::apps(400));
    app.set_playing(data::playing());
    app.set_players(list(vec![Player {
        package: "org.example.video".into(),
        app: "Sample Video".into(),
        title: "How to fold a map".into(),
        artist: "Outdoor Club".into(),
        playing: false,
    }]));
    app.set_queue(data::queue(300));
    app.set_internet_rows(rows(&[
        ("Phone network", "Wi-Fi"),
        ("Open connections", "3"),
        ("This session", "12.4 MB"),
        ("In total", "1.8 GB"),
    ]));
    app.set_health_state(HealthState {
        provider: "available".into(),
        write: true,
        granted: 15,
        needed: 15,
        last_sync: "Today, 14:05".into(),
        can_sync: true,
        ..Default::default()
    });
    app.set_health_records(rows(&[
        ("Steps", "1,204"),
        ("Distance", "1,198"),
        ("Active calories", "864"),
        ("Heart rate", "2,310"),
        ("Heart rate variability", "96"),
        ("Sleep", "14"),
        ("Workouts", "6"),
    ]));
    let group = |title: &str, pairs| RowGroup {
        title: title.into(),
        rows: rows(pairs),
    };
    let settings = |title: &str, rows| SettingGroup {
        title: title.into(),
        rows: list(rows),
    };
    app.set_watch_settings(list(vec![
        settings(
            "Sound and vibration",
            vec![
                data::setting("Sound mode", "Vibrate", &["Sound", "Vibrate", "Mute"]),
                data::setting("Ringtone", "Sample tune", &[]),
                data::setting("Touch sounds", "Off", &[]),
            ],
        ),
        settings(
            "Display",
            vec![
                data::setting("Brightness", "70%", &[]),
                data::setting("Always on display", "On", &[]),
                data::setting("Screen timeout", "15 seconds", &["15 seconds", "30 seconds", "1 minute"]),
            ],
        ),
    ]));
    app.set_faces(data::faces(
        &["Simple analog", "Stretch index", "Perpetual", "Health modular"],
        true,
    ));
    app.set_more_faces(data::faces(
        &["Bold index", "Flower garden with a long name", "Gradient font"],
        false,
    ));
    app.set_ring("".into());
    app.set_about(list(vec![
        group(
            "",
            &[
                ("Model", "SM-R960"),
                ("Wear OS", "6"),
                ("Build", "SAMPLE.250101.001"),
                ("Security update", "1 November 2026"),
            ],
        ),
        group("Storage", &[("Used", "9.1 GB of 16 GB")]),
        group("Battery", &[("Level", "78%"), ("Charging", "No")]),
    ]));
    app.set_developer(data::developer());
    app.set_scanned(data::scanned());
    app.set_log(data::log());
}

fn show(preview: &Preview, screen: Screen) {
    preview.ui.global::<App>().set_screen(screen);
    preview.advance(400);
}

fn change<T>(value: T, edit: impl FnOnce(&mut T)) -> T {
    let mut value = value;
    edit(&mut value);
    value
}

fn wheel(preview: &Preview, y: f32) {
    let position = LogicalPosition::new(preview.width() / 2.0, 400.0);
    preview.send(WindowEvent::PointerMoved { position });
    preview.send(WindowEvent::PointerScrolled {
        position,
        delta_x: 0.0,
        delta_y: -y,
    });
    preview.send(WindowEvent::PointerExited);
}

fn tap(preview: &Preview, x: f32, y: f32) {
    let position = LogicalPosition::new(x, y);
    let button = PointerEventButton::Left;
    preview.send(WindowEvent::PointerPressed { position, button });
    preview.advance(150);
    preview.send(WindowEvent::PointerReleased { position, button });
    preview.send(WindowEvent::PointerExited);
}

fn no_watch(preview: &Preview) {
    let app = preview.ui.global::<App>();
    app.set_watch(Watch {
        battery: -1,
        ..Default::default()
    });
    app.set_setup(SetupState {
        bluetooth_on: true,
        ..Default::default()
    });
    let bonded: Vec<DeviceRow> = vec![
        DeviceRow {
            address: "1".into(),
            name: "Galaxy Watch6 Classic".into(),
            usable: true,
            ..Default::default()
        },
        DeviceRow {
            address: "2".into(),
            name: "Sample watch".into(),
            usable: true,
            ..Default::default()
        },
    ];
    app.set_bonded(list(bonded));
}

const SCENES: &[(&str, Prepare)] = &[
    ("home-connected", |p| show(p, Screen::Watch)),
    ("home-charging", |p| {
        let mut w = watch(LinkState::Connected, "Connected", "", 64);
        w.charging = true;
        w.power = "Charging, full in 40 min".into();
        w.states = "Do not disturb, Muted".into();
        p.ui.global::<App>().set_watch(w);
        p.ui.global::<App>().set_ring("Ringing".into());
        show(p, Screen::Watch);
    }),
    ("home-scrolled", |p| {
        p.ui.global::<App>().set_ring("Ringing".into());
        show(p, Screen::Watch);
        wheel(p, 4000.0);
        p.advance(300);
    }),
    ("faces", |p| show(p, Screen::Faces)),
    ("faces-empty", |p| {
        let app = p.ui.global::<App>();
        app.set_faces(ModelRc::default());
        app.set_more_faces(ModelRc::default());
        show(p, Screen::Faces);
    }),
    ("faces-remove-dialog", |p| {
        show(p, Screen::Faces);
        let overlay = p.ui.global::<Overlay>();
        overlay.set_face_name("Perpetual".into());
        overlay.set_dialog(DialogKind::RemoveFace);
        p.advance(300);
    }),
    ("watch-settings-away", |p| {
        p.ui.global::<App>().set_watch(watch(LinkState::Off, "Not connected", "", -1));
        show(p, Screen::WatchSettings);
    }),
    ("home-no-watch", |p| {
        no_watch(p);
        show(p, Screen::Watch);
    }),
    ("home-off", |p| {
        let app = p.ui.global::<App>();
        app.set_watch(watch(LinkState::Off, "Not connected", "Last connected today at 14:05", -1));
        app.set_internet(service(false, "Off"));
        app.set_health(service(false, "Off"));
        app.set_developer_unlocked(true);
        show(p, Screen::Watch);
    }),
    ("home-connecting", |p| {
        let app = p.ui.global::<App>();
        app.set_watch(watch(LinkState::Connecting, "Reconnecting in 8 s", "The link was lost", -1));
        app.set_notifications(Service {
            enabled: true,
            line: "Allow notification access".into(),
            attention: true,
        });
        show(p, Screen::Watch);
    }),
    ("home-alarms-off", |p| {
        p.ui.global::<App>().set_alarms(service(false, "Off"));
        show(p, Screen::Watch);
    }),
    ("home-alarms-access", |p| {
        p.ui.global::<App>().set_alarms(Service {
            enabled: true,
            line: "Needs notification access".into(),
            attention: true,
        });
        show(p, Screen::Watch);
    }),
    ("home-alarms-ringing", |p| {
        p.ui.global::<App>().set_alarms(service(true, "Ringing: Work at 7:05"));
        show(p, Screen::Watch);
    }),
    ("home-failed", |p| {
        p.ui.global::<App>()
            .set_watch(watch(LinkState::Failed, "Not connected", "The watch is not reachable", -1));
        show(p, Screen::Watch);
    }),
    ("home-pair", |p| {
        let mut w = watch(LinkState::Connecting, "Not paired", "This phone has no pairing with the watch.", -1);
        w.fix = "Pair the watch".into();
        p.ui.global::<App>().set_watch(w);
        show(p, Screen::Watch);
    }),
    ("home-no-battery-toast", |p| {
        let app = p.ui.global::<App>();
        app.set_watch(watch(LinkState::Connected, "Connected", "", -1));
        app.set_toast("Developer unlocked".into());
        show(p, Screen::Watch);
    }),
    ("setup-1-nearby", |p| {
        no_watch(p);
        show(p, Screen::Setup);
    }),
    ("setup-2-watch", |p| {
        no_watch(p);
        let app = p.ui.global::<App>();
        app.set_setup(change(app.get_setup(), |s| s.nearby_allowed = true));
        show(p, Screen::Setup);
    }),
    ("setup-2-none", |p| {
        no_watch(p);
        let app = p.ui.global::<App>();
        app.set_setup(change(app.get_setup(), |s| s.nearby_allowed = true));
        app.set_bonded(ModelRc::default());
        show(p, Screen::Setup);
    }),
    ("setup-2-bluetooth-off", |p| {
        no_watch(p);
        let app = p.ui.global::<App>();
        app.set_setup(SetupState {
            nearby_allowed: true,
            ..Default::default()
        });
        show(p, Screen::Setup);
    }),
    ("setup-3-access", |p| {
        no_watch(p);
        let app = p.ui.global::<App>();
        app.set_setup(change(app.get_setup(), |s| s.nearby_allowed = true));
        show(p, Screen::Setup);
        app.set_watch(watch(LinkState::Off, "Not connected", "", -1));
        p.advance(200);
    }),
    ("setup-4-connect", |p| {
        no_watch(p);
        let app = p.ui.global::<App>();
        app.set_setup(change(app.get_setup(), |s| s.nearby_allowed = true));
        show(p, Screen::Setup);
        app.set_watch(watch(LinkState::Off, "Not connected", "", -1));
        app.set_setup(SetupState {
            nearby_allowed: true,
            bluetooth_on: true,
            notification_access: true,
            post_notifications: true,
            can_connect: true,
        });
        p.advance(200);
    }),
    ("setup-change", |p| show(p, Screen::Setup)),
    ("setup-transfer-dialog", |p| {
        show(p, Screen::Setup);
        p.ui.global::<Overlay>().set_dialog(DialogKind::Transfer);
        p.advance(300);
    }),
    ("developer-keyboard", |p| {
        show(p, Screen::Developer);
        tap(p, 200.0, 760.0);
        p.advance(100);
        p.keyboard(300.0);
        p.advance(400);
    }),
    ("notifications", |p| show(p, Screen::Notifications)),
    ("notifications-no-access", |p| {
        let app = p.ui.global::<App>();
        app.set_setup(change(app.get_setup(), |s| s.notification_access = false));
        show(p, Screen::Notifications);
    }),
    ("notifications-scrolled", |p| {
        show(p, Screen::Notifications);
        wheel(p, 9000.0);
        p.advance(300);
    }),
    ("notifications-off-loading", |p| {
        let app = p.ui.global::<App>();
        app.set_notifications(service(false, "Off"));
        app.set_apps_loading(true);
        app.set_apps(data::apps(5));
        show(p, Screen::Notifications);
    }),
    ("notifications-no-match", |p| {
        let app = p.ui.global::<App>();
        app.set_app_filter("zebra".into());
        app.set_apps(ModelRc::default());
        show(p, Screen::Notifications);
    }),
    ("media", |p| show(p, Screen::Media)),
    ("media-scrolled", |p| {
        show(p, Screen::Media);
        wheel(p, 4000.0);
        p.advance(300);
    }),
    ("media-paused-no-art", |p| {
        let app = p.ui.global::<App>();
        app.set_playing(change(data::playing(), |s| {
            s.has_art = false;
            s.playing = false;
            s.can_previous = false;
            s.title = "A very long title of a podcast episode that cannot fit on the line".into();
        }));
        app.set_players(ModelRc::default());
        app.set_queue(ModelRc::default());
        show(p, Screen::Media);
    }),
    ("media-idle", |p| {
        let app = p.ui.global::<App>();
        app.set_playing(Playing::default());
        app.set_players(ModelRc::default());
        app.set_queue(ModelRc::default());
        show(p, Screen::Media);
    }),
    ("internet", |p| show(p, Screen::Internet)),
    ("internet-error", |p| {
        let app = p.ui.global::<App>();
        app.set_internet(Service {
            enabled: true,
            line: "The phone has no network".into(),
            attention: true,
        });
        app.set_internet_rows(rows(&[("Phone network", "None"), ("In total", "1.8 GB")]));
        show(p, Screen::Internet);
    }),
    ("health", |p| show(p, Screen::Health)),
    ("health-permissions-busy", |p| {
        let app = p.ui.global::<App>();
        app.set_health_state(change(app.get_health_state(), |s| {
            s.granted = 4;
            s.busy = true;
            s.waiting = 1204;
        }));
        show(p, Screen::Health);
    }),
    ("health-settings-error", |p| {
        let app = p.ui.global::<App>();
        app.set_health_state(change(app.get_health_state(), |s| {
            s.granted = 4;
            s.request_unchanged = true;
            s.can_sync = false;
            s.error = "Health Connect refused 12 records".into();
        }));
        show(p, Screen::Health);
    }),
    ("health-missing", |p| {
        let app = p.ui.global::<App>();
        app.set_health_state(HealthState {
            provider: "missing".into(),
            needed: 15,
            ..Default::default()
        });
        app.set_health_records(ModelRc::default());
        show(p, Screen::Health);
    }),
    ("health-update", |p| {
        let app = p.ui.global::<App>();
        app.set_health_state(HealthState {
            provider: "update".into(),
            needed: 15,
            ..Default::default()
        });
        app.set_health_records(ModelRc::default());
        show(p, Screen::Health);
    }),
    ("health-remove-dialog", |p| {
        show(p, Screen::Health);
        p.ui.global::<Overlay>().set_dialog(DialogKind::RemoveHealth);
        p.advance(300);
    }),
    ("watch-settings", |p| show(p, Screen::WatchSettings)),
    ("watch-settings-empty", |p| {
        p.ui.global::<App>().set_watch_settings(ModelRc::default());
        show(p, Screen::WatchSettings);
    }),
    ("about", |p| show(p, Screen::About)),
    ("developer-1", |p| show(p, Screen::Developer)),
    ("developer-2", |p| {
        show(p, Screen::Developer);
        wheel(p, 760.0);
        p.advance(300);
    }),
    ("developer-3", |p| {
        show(p, Screen::Developer);
        wheel(p, 1500.0);
        p.advance(300);
    }),
    ("developer-4", |p| {
        let app = p.ui.global::<App>();
        app.set_watch(watch(LinkState::Off, "Not connected", "", -1));
        show(p, Screen::Developer);
        wheel(p, 9000.0);
        p.advance(300);
    }),
    ("transition", |p| {
        show(p, Screen::Watch);
        p.ui.global::<App>().set_screen(Screen::Notifications);
        p.advance(112);
    }),
];

/// The size of the window, what the system bars cover of it, and the text size of the system.
const SIZES: [(&str, u32, u32, f32, f32, f32); 4] = [
    ("412x915", 412, 915, 32.0, 24.0, 1.0),
    ("360x640", 360, 640, 24.0, 16.0, 1.0),
    ("320x640-large-text", 320, 640, 24.0, 16.0, 1.3),
    ("wide", 1100, 760, 0.0, 0.0, 1.0),
];

#[cfg(test)]
mod tests;

fn main() -> Result<(), Box<dyn Error>> {
    let mut args = std::env::args().skip(1);
    let folder = PathBuf::from(args.next().ok_or("usage: openbridge-preview FOLDER [WORD]")?);
    let word = args.next().unwrap_or_default();
    std::fs::create_dir_all(&folder)?;

    let preview = Preview::new(2.0)?;
    for (size, width, height, top, bottom, text) in SIZES {
        preview.resize(width, height);
        let safe = preview.ui.global::<SafeArea>();
        safe.set_top(top);
        safe.set_bottom(bottom);
        preview.ui.global::<Type>().set_scale(text);
        for dark in [false, true] {
            theme::apply(&preview.ui, theme::DEFAULT_SEED, dark);
            let mode = if dark { "dark" } else { "light" };
            for (name, prepare) in SCENES {
                let file = format!("{name}-{size}-{mode}.png");
                // The scene taps a field where it is in the first size.
                if *name == "developer-keyboard" && size != SIZES[0].0 {
                    continue;
                }
                if !file.contains(&word) {
                    continue;
                }
                // Through home, so that each page starts new.
                everyday(&preview);
                preview.ui.global::<Motion>().set_reduced(*name != "transition");
                show(&preview, Screen::Watch);
                prepare(&preview);
                preview.save(&folder.join(file))?;
            }
        }
    }
    Ok(())
}
