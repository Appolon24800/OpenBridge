//! Made-up data for the pictures. Every name, number and song here is invented.

use slint::{Image, ModelRc, Rgba8Pixel, SharedPixelBuffer, SharedString, VecModel};

use crate::ui::*;

pub fn list<T: Clone + 'static>(rows: Vec<T>) -> ModelRc<T> {
    ModelRc::new(VecModel::from(rows))
}

pub fn rows(pairs: &[(&str, &str)]) -> ModelRc<Row> {
    list(
        pairs
            .iter()
            .map(|(label, value)| Row {
                label: (*label).into(),
                value: (*value).into(),
            })
            .collect(),
    )
}

pub fn watch(link: LinkState, status: &str, detail: &str, battery: i32) -> Watch {
    Watch {
        chosen: true,
        name: "Galaxy Watch6 Classic".into(),
        link,
        status: status.into(),
        detail: detail.into(),
        detail_is_error: link == LinkState::Failed,
        battery,
        charging: false,
        power: if link == LinkState::Connected {
            "About 22 h left".into()
        } else {
            "".into()
        },
        states: "".into(),
        fix: "".into(),
    }
}

pub fn service(enabled: bool, line: &str) -> Service {
    Service {
        enabled,
        line: line.into(),
        attention: false,
    }
}

fn picture(size: u32, pixel: impl Fn(f32, f32) -> [u8; 4]) -> Image {
    let mut buffer = SharedPixelBuffer::<Rgba8Pixel>::new(size, size);
    for (i, out) in buffer.make_mut_slice().iter_mut().enumerate() {
        let at = |v: u32| (v as f32 + 0.5) / size as f32 * 2.0 - 1.0;
        let [r, g, b, a] = pixel(at(i as u32 % size), at(i as u32 / size));
        *out = Rgba8Pixel { r, g, b, a };
    }
    Image::from_rgba8(buffer)
}

/// A round app icon: a color with a lighter shape in it.
fn icon(seed: usize) -> Image {
    const COLORS: [[u8; 3]; 8] = [
        [0x2E, 0x7D, 0x6B],
        [0xC2, 0x4D, 0x3A],
        [0x3D, 0x5A, 0xA8],
        [0xD6, 0x9A, 0x2D],
        [0x7A, 0x4E, 0x9E],
        [0x2B, 0x8C, 0xB5],
        [0x5B, 0x7F, 0x2F],
        [0x44, 0x4A, 0x55],
    ];
    let [r, g, b] = COLORS[seed % COLORS.len()];
    picture(96, |x, y| {
        let edge = ((1.0 - x.hypot(y)) * 48.0).clamp(0.0, 1.0);
        let inside = match seed % 3 {
            0 => x.hypot(y) - 0.42,
            1 => x.abs().max(y.abs()) - 0.36,
            _ => x.abs() + y.abs() - 0.5,
        };
        let mark = (-inside * 48.0).clamp(0.0, 1.0);
        let mix = |c: u8| (c as f32 + (255.0 - c as f32) * mark) as u8;
        [mix(r), mix(g), mix(b), (edge * 255.0) as u8]
    })
}

fn cover() -> Image {
    picture(256, |x, y| {
        let sun = (((0.45 - x.hypot(y + 0.15)) * 128.0).clamp(0.0, 1.0)) * if y < 0.3 { 1.0 } else { 0.0 };
        let base = [0x1F as f32 + 40.0 * (1.0 - y), 0x3A as f32 + 20.0 * (1.0 - y), 0x5F as f32];
        let mix = |i: usize, to: f32| (base[i] + (to - base[i]) * sun) as u8;
        [mix(0, 240.0), mix(1, 170.0), mix(2, 96.0), 255]
    })
}

pub fn apps(count: usize) -> ModelRc<AppRow> {
    const NAMES: [&str; 14] = [
        "Messages",
        "Calendar",
        "Mail",
        "Clock",
        "Phone",
        "Banking",
        "Bus times",
        "Camera",
        "Contacts",
        "Files with a rather long name that does not fit",
        "Maps",
        "Music",
        "Notes",
        "Weather",
    ];
    list(
        (0..count)
            .map(|i| AppRow {
                package: SharedString::from(format!("org.example.app{i}")),
                label: match NAMES.get(i) {
                    Some(name) => (*name).into(),
                    None => SharedString::from(format!("Sample app {i}")),
                },
                icon: icon(i),
                has_icon: i != 8,
                allowed: i % 5 != 3,
                posted: i < 5,
            })
            .collect(),
    )
}

pub fn playing() -> Playing {
    Playing {
        active: true,
        title: "Harbour Lights at Dawn".into(),
        artist: "The Paper Lanterns".into(),
        app: "Sample Player".into(),
        art: cover(),
        has_art: true,
        playing: true,
        position: "1:24".into(),
        duration: "3:52".into(),
        progress: 0.36,
        can_previous: true,
        can_next: true,
        volume: 9,
        max_volume: 15,
    }
}

pub fn queue(count: usize) -> ModelRc<QueueRow> {
    const SONGS: [&str; 6] = [
        "Harbour Lights at Dawn",
        "Slow Train",
        "Glass Garden",
        "Northbound",
        "Copper Sky",
        "Half a Mile",
    ];
    list(
        (0..count)
            .map(|i| QueueRow {
                title: SONGS[i % SONGS.len()].into(),
                subtitle: "The Paper Lanterns".into(),
                current: i == 0,
            })
            .collect(),
    )
}

pub fn developer() -> Developer {
    Developer {
        session: "Connected to 5e6f7081, attempt 1, node 1a2b3c4d".into(),
        identity: Identity {
            node_id: "1a2b3c4d".into(),
            name: "Sample phone".into(),
            android_id: "0".into(),
            network_id: "".into(),
            seq_start: "120000".into(),
        },
        handshake: Handshake {
            sync_version: "2".into(),
            send_sync_start: true,
            heartbeat_ms: "30000".into(),
            ..Default::default()
        },
        companion_identity: true,
        plugin_handshake: true,
        alarm_alert: true,
        alarm_card: true,
        phone_name: "Sample phone".into(),
        frame_log: true,
        dump_file: "session-2026-01-01-120000.csv".into(),
        transfer: "ask".into(),
        associations: "00:00:5E:00:53:01".into(),
        ..Default::default()
    }
}

pub fn scanned() -> ModelRc<DeviceRow> {
    let row = |name: &str, address: &str, detail: &str, selected, usable| DeviceRow {
        address: address.into(),
        name: name.into(),
        detail: detail.into(),
        selected,
        usable,
    };
    list(vec![
        row(
            "Galaxy Watch6 Classic",
            "00:00:5E:00:53:01",
            "00:00:5E:00:53:01, -54 dBm, bonded, mode 4",
            true,
            true,
        ),
        row(
            "Unknown device",
            "00:00:5E:00:53:7A",
            "00:00:5E:00:53:7A, -81 dBm, LE address only",
            false,
            false,
        ),
    ])
}

pub fn log() -> ModelRc<LogRow> {
    list(
        (0..60)
            .map(|i| LogRow {
                time: SharedString::from(format!("12:00:{:02}.{:03}", i, i * 37 % 1000)),
                text: match i % 4 {
                    0 => "IN  Heartbeat 12 B",
                    1 => "OUT SetDataItem /sample/path seq 120031, 248 B",
                    2 => "Link lost, next try in 8 s",
                    _ => "IN  RpcRequest /sample_capability/request 96 B",
                }
                .into(),
                error: i % 4 == 2,
            })
            .collect(),
    )
}

fn dial(seed: usize) -> Image {
    const INKS: [[f32; 3]; 5] = [
        [240.0, 240.0, 240.0],
        [250.0, 170.0, 60.0],
        [90.0, 200.0, 180.0],
        [230.0, 90.0, 100.0],
        [130.0, 160.0, 250.0],
    ];
    let ink = INKS[seed % INKS.len()];
    picture(240, |x, y| {
        let (r, turn) = (x.hypot(y), y.atan2(x) / std::f32::consts::TAU * 12.0);
        let hand = |angle: f32, length: f32| {
            let (c, s) = (angle.cos(), angle.sin());
            let along = x * c + y * s;
            (0.0..length).contains(&along) && (x * s - y * c).abs() < 0.03
        };
        let tick = r > 0.8 && r < 0.92 && (turn - turn.round()).abs() < 0.08;
        let lit = tick || hand(-0.6 + seed as f32, 0.7) || hand(-2.6 + seed as f32 * 2.0, 0.45) || r < 0.06;
        let c = |i: usize| if lit { ink[i] as u8 } else { 12 };
        [c(0), c(1), c(2), if r < 1.0 { 255 } else { 0 }]
    })
}

pub fn faces(names: &[&str], favorites: bool) -> ModelRc<FaceRow> {
    let row = |(i, name): (usize, &&str)| FaceRow {
        id: if favorites { i as i32 } else { -1 },
        component: SharedString::from(*name),
        name: (*name).into(),
        picture: dial(i + if favorites { 0 } else { 3 }),
        has_picture: *name != "Health modular",
        active: favorites && i == 1,
        busy: false,
    };
    list(names.iter().enumerate().map(row).collect())
}

pub fn setting(label: &str, value: &str, choices: &[&str]) -> SettingRow {
    SettingRow {
        path: label.into(),
        label: label.into(),
        value: value.into(),
        kind: match (value, choices) {
            ("On" | "Off", _) => SettingKind::Toggle,
            (_, []) => SettingKind::Fixed,
            _ => SettingKind::Choice,
        },
        current: if value == "On" {
            1
        } else {
            choices.iter().position(|c| *c == value).unwrap_or(0) as i32
        },
        choices: list(choices.iter().map(|c| SharedString::from(*c)).collect()),
    }
}
