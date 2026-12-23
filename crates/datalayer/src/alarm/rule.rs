//! What rings as an alarm, and what the title of a ringing alarm says. A notification counts only when
//! its app is in the table: the rule is read in the app's source or recorded on an emulator.
//! docs/samsung/alarm-bridge.md, section 10.

use crate::notifications::Notification;

/// The category Android gives a ringing alarm, and a ringing timer.
pub const CATEGORY: &str = "alarm";

/// Where the actions of a ringing alarm are.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Actions {
    /// The action that snoozes, when the alarm has one.
    pub snooze: Option<usize>,
    pub dismiss: usize,
}

/// How an app builds the actions of a ringing alarm.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Layout {
    /// Snooze then Dismiss, or Dismiss alone when the alarm has no snooze.
    SnoozeThenDismiss,
}

/// An alarm app OpenBridge knows, with the channel its ringing alarm posts on.
struct Known {
    package: &'static str,
    channel: &'static str,
    layout: Layout,
}

/// Clock You 13.0: `AlarmService.kt` posts the alarm on `alarm_silent` (`NotificationHelper.kt`), with
/// Snooze only when the alarm has snoozing on, then Dismiss.
const KNOWN: &[Known] = &[Known {
    package: "com.bnyro.clock",
    channel: "alarm_silent",
    layout: Layout::SnoozeThenDismiss,
}];

/// The clock app whose version the phone tells the watch in its record, and whose label stands for
/// "installed".
pub fn clock_app() -> &'static str {
    KNOWN[0].package
}

/// Whether the shell must read this notification for the alarm rule. It decides before the images are
/// drawn, so it sees the package, the category and the template only. The whole rule runs in [`alarm`].
pub fn gate(package: &str, own_package: &str, category: Option<&str>, template: Option<&str>) -> bool {
    let media = template.is_some_and(|t| t.ends_with("MediaStyle") || t.contains("MediaCustomViewStyle"));
    package != own_package && category == Some(CATEGORY) && !media
}

/// Whether this notification is a ringing alarm of a known app, and where its actions are. An action
/// that takes a text is never one of an alarm. The flags that keep other notifications on the phone
/// (ongoing, foreground service, local-only) do not count here: a ringing alarm is the notification of
/// a foreground service.
pub fn alarm(notification: &Notification) -> Option<Actions> {
    if notification.category() != Some(CATEGORY) || notification.takes_text() {
        return None;
    }
    let known = KNOWN
        .iter()
        .find(|k| k.package == notification.package && Some(k.channel) == notification.channel_id())?;
    let count = notification.action_count();
    match known.layout {
        Layout::SnoozeThenDismiss => match count {
            1 => Some(Actions { snooze: None, dismiss: 0 }),
            2 => Some(Actions {
                snooze: Some(0),
                dismiss: 1,
            }),
            _ => None,
        },
    }
}

/// The label and the time of a ringing alarm, read from the title of Clock You: `<label> alarm at
/// <time> is ringing`, or `Alarm at <time> is ringing`. The time is that of the phone's own format,
/// with 12 or 24 hours. A title of another form gives itself as the label and no time.
pub fn title(title: &str) -> (String, Option<(u32, u32)>) {
    const RINGING: &str = " is ringing";
    const NAMED: &str = " alarm at ";
    const ALARM_AT: &str = "Alarm at ";
    let plain = || (title.to_string(), None);
    let Some(rest) = title.strip_suffix(RINGING) else { return plain() };
    let (label, time) = match rest.rsplit_once(NAMED) {
        Some((label, time)) if !label.is_empty() => (label, time),
        None => match rest.strip_prefix(ALARM_AT) {
            Some(time) => ("Alarm", time),
            None => return plain(),
        },
        _ => return plain(),
    };
    match clock(time) {
        Some(time) => (label.to_string(), Some(time)),
        None => plain(),
    }
}

/// `7:05`, `07:05`, `7:05 PM` or `7:05 a.m.`: the hour on 24 hours and the minute.
fn clock(text: &str) -> Option<(u32, u32)> {
    let text = text.trim().to_ascii_lowercase().replace('.', "");
    let (time, half) = text.split_once(' ').unwrap_or((&text, ""));
    let (hour, minute) = time.split_once(':')?;
    if hour.is_empty() || hour.len() > 2 || minute.len() != 2 {
        return None;
    }
    let (mut hour, minute): (u32, u32) = (hour.parse().ok()?, minute.parse().ok()?);
    match half.trim() {
        "" => {}
        "am" => {
            if !(1..=12).contains(&hour) {
                return None;
            }
            hour %= 12;
        }
        "pm" => {
            if !(1..=12).contains(&hour) {
                return None;
            }
            hour += 12 * u32::from(hour != 12);
        }
        _ => return None,
    }
    (hour < 24 && minute < 60).then_some((hour, minute))
}

/// The hour and minute of a moment, in a zone `offset` seconds east of Greenwich. For a title that
/// told no time.
pub fn time_of(ms: i64, offset: i32) -> (u32, u32) {
    let seconds = ms.div_euclid(1000) + i64::from(offset);
    let minutes = seconds.rem_euclid(24 * 3600) / 60;
    ((minutes / 60) as u32, (minutes % 60) as u32)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::notifications::parse;
    use serde_json::{json, Value};

    const CLOCK_YOU: &str = "com.bnyro.clock";

    fn notification(members: Value) -> Notification {
        let mut value = json!({
            "package": CLOCK_YOU, "id": 5, "key": "0|com.bnyro.clock|5|null|10123", "category": "alarm",
            "flags": 0x40, "channel": {"id": "alarm_silent", "importance": 4, "vibrates": false, "sound": false},
            "actions": [{"title": {"plain": "Snooze"}}, {"title": {"plain": "Dismiss"}}],
        });
        value.as_object_mut().unwrap().extend(members.as_object().unwrap().clone());
        parse(&value.to_string()).unwrap()
    }

    #[test]
    fn the_alarm_of_clock_you_counts_with_the_flags_of_a_foreground_service() {
        assert_eq!(
            alarm(&notification(json!({}))),
            Some(Actions {
                snooze: Some(0),
                dismiss: 1
            })
        );
        assert_eq!(
            alarm(&notification(json!({"actions": [{"title": {"plain": "Dismiss"}}]}))),
            Some(Actions { snooze: None, dismiss: 0 }),
            "an alarm without snooze"
        );
        for flags in [0x2, 0x40, 0x100, 0x142] {
            assert!(alarm(&notification(json!({"flags": flags}))).is_some(), "{flags:#x}");
        }
    }

    #[test]
    fn timers_other_apps_and_other_channels_do_not_count() {
        // The timer of Clock You: another channel, and three actions.
        let timer = notification(json!({
            "channel": {"id": "timer_finished_silent"}, "id": 4, "key": "0|com.bnyro.clock|4|null|10123",
            "actions": [{"title": {"plain": "Stop"}}, {"title": {"plain": "+1"}}, {"title": {"plain": "Dismiss"}}],
        }));
        assert!(alarm(&timer).is_none());
        assert!(alarm(&notification(json!({"channel": null}))).is_none(), "no channel read");
        assert!(
            alarm(&notification(json!({"channel": {"id": "pre_alarm"}}))).is_none(),
            "the alarm before its time"
        );
        // The timer of the Google Clock, as it is remembered: the category alarm, Stop and "+1 min".
        let deskclock = notification(json!({
            "package": "com.google.android.deskclock", "channel": {"id": "alarm"},
            "actions": [{"title": {"plain": "Stop"}}, {"title": {"plain": "+1 min"}}],
        }));
        assert!(alarm(&deskclock).is_none(), "not in the table");
        // Three actions, or one that takes a text.
        assert!(alarm(&notification(json!({"actions": [{}, {}, {}]}))).is_none());
        assert!(alarm(&notification(json!({
            "actions": [{"title": {"plain": "Snooze"}, "inputs": [{"resultKey": "r"}]}, {"title": {"plain": "Dismiss"}}]
        })))
        .is_none());
        assert!(alarm(&notification(json!({"category": "timer"}))).is_none());
        assert!(alarm(&notification(json!({"category": null}))).is_none());
    }

    #[test]
    fn the_gate_lets_the_category_through_for_the_rule_to_decide() {
        assert!(gate(CLOCK_YOU, "org.openbridge", Some("alarm"), None));
        assert!(gate(
            CLOCK_YOU,
            "org.openbridge",
            Some("alarm"),
            Some("android.app.Notification$BigTextStyle")
        ));
        assert!(!gate("org.openbridge", "org.openbridge", Some("alarm"), None));
        assert!(!gate(CLOCK_YOU, "org.openbridge", Some("msg"), None));
        assert!(!gate(CLOCK_YOU, "org.openbridge", None, None));
        assert!(!gate(
            CLOCK_YOU,
            "org.openbridge",
            Some("alarm"),
            Some("android.app.Notification$MediaStyle")
        ));
    }

    #[test]
    fn the_title_gives_the_label_and_the_time() {
        assert_eq!(title("Work alarm at 7:05 is ringing"), ("Work".into(), Some((7, 5))));
        assert_eq!(title("Alarm at 07:05 is ringing"), ("Alarm".into(), Some((7, 5))));
        assert_eq!(title("Alarm at 12:30 AM is ringing"), ("Alarm".into(), Some((0, 30))));
        assert_eq!(title("Alarm at 12:30 PM is ringing"), ("Alarm".into(), Some((12, 30))));
        assert_eq!(title("Gym alarm at 6:45 pm is ringing"), ("Gym".into(), Some((18, 45))));
        assert_eq!(title("Alarm at 7:05 a.m. is ringing"), ("Alarm".into(), Some((7, 5))));
        assert_eq!(title("Alarm at 23:59 is ringing"), ("Alarm".into(), Some((23, 59))));
        // Another language or format: the whole title is the label.
        for other in [
            "Réveil à 7h05",
            "Work alarm at soon is ringing",
            "Alarm at 25:00 is ringing",
            "alarm at 7:05 is ringing",
            "Alarm at 7:5 is ringing",
            "Alarm at 7:05 foo is ringing",
            "",
        ] {
            assert_eq!(title(other), (other.to_string(), None), "{other}");
        }
        assert_eq!(
            title(" alarm at 7:05 is ringing"),
            (" alarm at 7:05 is ringing".into(), None),
            "no label"
        );
        assert_eq!(
            title("Work alarm at 7:05 is ringing "),
            ("Work alarm at 7:05 is ringing ".into(), None)
        );
        // The last " alarm at " is the one that splits, so a label may hold the time of another day.
        assert_eq!(
            title("Mono alarm at 5:30 alarm at 8:15 is ringing"),
            ("Mono alarm at 5:30".into(), Some((8, 15)))
        );
    }

    #[test]
    fn a_moment_has_an_hour_and_a_minute_in_its_zone() {
        assert_eq!(time_of(1_000, 0), (0, 0));
        assert_eq!(time_of(60_000, 0), (0, 1));
        assert_eq!(time_of(1_000, 3600), (1, 0), "one second past one in Paris");
        // 1970-01-01 00:30 UTC: 01:30 in Paris, 19:30 in New York.
        let ms = (30 * 60) * 1000;
        assert_eq!(time_of(ms, 3600), (1, 30));
        assert_eq!(time_of(ms, 0), (0, 30));
        assert_eq!(time_of(ms, -5 * 3600), (19, 30));
        assert_eq!(time_of(-1, 0), (23, 59));
    }
}
