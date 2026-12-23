use std::cell::RefCell;
use std::rc::Rc;

use super::*;

/// WCAG contrast of two opaque colors.
fn contrast(a: slint::Color, b: slint::Color) -> f32 {
    let light = |c: slint::Color| {
        let part = |v: u8| {
            let v = v as f32 / 255.0;
            if v <= 0.04045 {
                v / 12.92
            } else {
                ((v + 0.055) / 1.055).powf(2.4)
            }
        };
        0.2126 * part(c.red()) + 0.7152 * part(c.green()) + 0.0722 * part(c.blue())
    };
    let (a, b) = (light(a) + 0.05, light(b) + 0.05);
    a.max(b) / a.min(b)
}

// One test: a thread has one Slint platform.
#[test]
fn controls_and_contrast() {
    let p = Preview::new(1.0).unwrap();
    p.resize(412, 915);
    // The same bars as in the 412x915 pictures, where the positions below come from.
    p.ui.global::<SafeArea>().set_top(32.0);
    p.ui.global::<SafeArea>().set_bottom(24.0);
    everyday(&p);
    p.ui.global::<Motion>().set_reduced(true);
    let app = p.ui.global::<App>();

    let calls = Rc::new(RefCell::new(Vec::<String>::new()));
    let note = |calls: &Rc<RefCell<Vec<String>>>| {
        let calls = calls.clone();
        move |text: String| calls.borrow_mut().push(text)
    };
    let took = || std::mem::take(&mut *calls.borrow_mut());
    let log = note(&calls);
    app.on_open(move |s| log(format!("open {s:?}")));
    let log = note(&calls);
    app.on_set_alarms(move |on| log(format!("alarms {on}")));
    let log = note(&calls);
    app.on_set_alarm_alert(move |on| log(format!("alert {on}")));
    let log = note(&calls);
    app.on_set_alarm_notification(move |on| log(format!("card {on}")));
    let log = note(&calls);
    app.on_set_media(move |on| log(format!("media {on}")));
    let log = note(&calls);
    app.on_disconnect(move || log("disconnect".into()));
    let log = note(&calls);
    app.on_tap_version(move || log("version".into()));
    let log = note(&calls);
    app.on_send_log(move || log("log".into()));
    let log = note(&calls);
    app.on_back(move || log("back".into()));
    let log = note(&calls);
    app.on_set_app(move |id, on| log(format!("{id} {on}")));
    let log = note(&calls);
    app.on_play_queue_item(move |i| log(format!("song {i}")));
    let log = note(&calls);
    app.on_media_command(move |c| log(c.into()));
    let log = note(&calls);
    app.on_save_identity(move |i| log(format!("node {}", i.node_id)));
    let log = note(&calls);
    app.on_remove_health(move || log("remove".into()));
    let press = |x, y| {
        tap(&p, x, y);
        p.advance(64);
    };

    show(&p, Screen::Watch);
    // A feature without a page is a switch as a whole: the row turns it off, the switch on again.
    press(150.0, 578.0);
    // What the engine answers.
    app.set_alarms(service(false, "Off"));
    p.advance(64);
    press(370.0, 578.0);
    // The row opens, only the switch toggles.
    press(150.0, 642.0);
    press(370.0, 642.0);
    press(206.0, 398.0);
    // The end of the page is under the window.
    wheel(&p, 1000.0);
    p.advance(300);
    press(150.0, 797.0);
    press(206.0, 860.0);
    assert_eq!(
        took(),
        [
            "alarms false",
            "alarms true",
            "open Media",
            "media false",
            "disconnect",
            "log",
            "version"
        ]
    );

    show(&p, Screen::Notifications);
    press(28.0, 64.0);
    press(150.0, 200.0);
    assert_eq!(took(), ["back", "org.example.app0 false"]);

    show(&p, Screen::Media);
    press(206.0, 297.0);
    press(286.0, 297.0);
    press(150.0, 670.0);
    assert_eq!(took(), ["pause", "next", "song 1"]);
    wheel(&p, 4000.0);
    p.advance(300);
    press(150.0, 400.0);
    let song: usize = took()[0].strip_prefix("song ").unwrap().parse().unwrap();
    assert!(song > 50, "the scrolled queue answers with its own row, not {song}");

    // Editing a field and saving sends the new value.
    show(&p, Screen::Developer);
    press(300.0, 764.0);
    p.send(WindowEvent::KeyPressed { text: "9".into() });
    p.send(WindowEvent::KeyReleased { text: "9".into() });
    p.advance(64);
    wheel(&p, 400.0);
    p.advance(300);
    let mut y = 100.0;
    while calls.borrow().is_empty() && y < 900.0 {
        press(60.0, y);
        y += 30.0;
    }
    assert!(took()[0].contains('9'));

    // The two ways of an alarm to the watch have a switch each.
    show(&p, Screen::Watch);
    show(&p, Screen::Developer);
    wheel(&p, 760.0);
    p.advance(300);
    press(370.0, 698.0);
    press(150.0, 755.0);
    assert_eq!(took(), ["alert false", "card false"]);

    // Nothing under a dialog reacts, and Escape closes the dialog before the page.
    show(&p, Screen::Health);
    p.ui.global::<Overlay>().set_dialog(DialogKind::RemoveHealth);
    p.advance(300);
    let escape = slint::SharedString::from(slint::platform::Key::Escape);
    p.send(WindowEvent::KeyPressed { text: escape.clone() });
    p.advance(64);
    assert_eq!(p.ui.global::<Overlay>().get_dialog(), DialogKind::None);
    assert!(took().is_empty());
    p.send(WindowEvent::KeyPressed { text: escape });
    assert_eq!(took(), ["back"]);
    p.ui.global::<Overlay>().set_dialog(DialogKind::RemoveHealth);
    p.advance(300);
    press(28.0, 64.0);
    assert!(took().is_empty(), "the back arrow is under the dialog");

    for seed in [theme::DEFAULT_SEED, 0xB3261E, 0xFFD600, 0x00C853, 0x808080] {
        for dark in [false, true] {
            theme::apply(&p.ui, seed, dark);
            let c = p.ui.global::<Palette>();
            for (name, ink, paper) in [
                ("text", c.get_on_surface(), c.get_surface()),
                ("second line", c.get_on_surface_variant(), c.get_surface()),
                ("card", c.get_on_surface_variant(), c.get_surface_container()),
                ("search", c.get_on_surface_variant(), c.get_surface_container_high()),
                ("group", c.get_primary(), c.get_surface()),
                ("dialog button", c.get_primary(), c.get_surface_container_high()),
                ("button", c.get_on_primary(), c.get_primary()),
                ("tonal", c.get_on_secondary_container(), c.get_secondary_container()),
                ("error", c.get_error(), c.get_surface()),
                ("log error", c.get_error(), c.get_surface_container_low()),
                ("dialog error", c.get_error(), c.get_surface_container_high()),
                ("message", c.get_inverse_on_surface(), c.get_inverse_surface()),
            ] {
                let ratio = contrast(ink, paper);
                assert!(ratio >= 4.5, "{name}, seed {seed:06x}, dark {dark}: {ratio:.2}");
            }
        }
    }
}
