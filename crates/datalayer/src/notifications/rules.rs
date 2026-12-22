//! The per-app switches of the notifications, and the apps that posted one.

use std::collections::BTreeSet;
use std::sync::{Arc, Mutex};

use openbridge_transport::Store;

use crate::lock;

const APPS_OFF: &str = "notification_apps_off";
const SEEN_APPS: &str = "notification_apps_seen";

/// An app is on until the user switches it off. Both sets are stored as sorted package names, one per
/// line, under the keys of the Kotlin app.
pub struct AppRules {
    store: Arc<dyn Store>,
    sets: Mutex<Sets>,
}

#[derive(Default)]
struct Sets {
    off: BTreeSet<String>,
    seen: BTreeSet<String>,
}

impl AppRules {
    pub fn new(store: Arc<dyn Store>) -> Self {
        let read = |key| decode(store.get(key).as_deref().unwrap_or_default());
        let sets = Mutex::new(Sets {
            off: read(APPS_OFF),
            seen: read(SEEN_APPS),
        });
        Self { store, sets }
    }

    pub fn allows(&self, package: &str) -> bool {
        !lock(&self.sets).off.contains(package)
    }

    /// The packages that are switched off.
    pub fn apps_off(&self) -> BTreeSet<String> {
        lock(&self.sets).off.clone()
    }

    /// The packages that posted a notification since OpenBridge was installed.
    pub fn seen_apps(&self) -> BTreeSet<String> {
        lock(&self.sets).seen.clone()
    }

    /// Returns whether the switch changed. The caller then lists the phone's notifications again, which
    /// removes on the watch what is no longer allowed.
    pub fn set_allowed(&self, package: &str, allowed: bool) -> bool {
        let mut sets = lock(&self.sets);
        let changed = if allowed {
            sets.off.remove(package)
        } else {
            sets.off.insert(package.into())
        };
        if changed {
            self.store.put(APPS_OFF, Some(&encode(&sets.off)));
        }
        changed
    }

    /// These packages have or had a notification.
    pub fn note_seen<'a>(&self, packages: impl IntoIterator<Item = &'a str>) {
        let mut sets = lock(&self.sets);
        let before = sets.seen.len();
        sets.seen
            .extend(packages.into_iter().filter(|p| !p.trim().is_empty()).map(String::from));
        if sets.seen.len() != before {
            self.store.put(SEEN_APPS, Some(&encode(&sets.seen)));
        }
    }

    /// Forgets the switch and the record of apps that are no longer installed.
    pub fn forget<'a>(&self, uninstalled: impl IntoIterator<Item = &'a str>) {
        let mut sets = lock(&self.sets);
        let before = (sets.off.len(), sets.seen.len());
        for package in uninstalled {
            sets.off.remove(package);
            sets.seen.remove(package);
        }
        if sets.off.len() != before.0 {
            self.store.put(APPS_OFF, Some(&encode(&sets.off)));
        }
        if sets.seen.len() != before.1 {
            self.store.put(SEEN_APPS, Some(&encode(&sets.seen)));
        }
    }
}

fn encode(packages: &BTreeSet<String>) -> String {
    packages.iter().map(String::as_str).collect::<Vec<_>>().join("\n")
}

fn decode(text: &str) -> BTreeSet<String> {
    text.lines().map(str::trim).filter(|l| !l.is_empty()).map(String::from).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use openbridge_transport::MemoryStore;

    const CHAT: &str = "org.example.chat";
    const MAIL: &str = "org.example.mail";

    #[test]
    fn an_app_is_on_until_it_is_switched_off() {
        let store = Arc::new(MemoryStore::default());
        let rules = AppRules::new(store.clone());
        assert!(rules.allows(CHAT));
        assert!(!rules.set_allowed(CHAT, true), "it was on");

        assert!(rules.set_allowed(CHAT, false));
        assert!(!rules.set_allowed(CHAT, false));
        assert!(!rules.allows(CHAT) && rules.allows(MAIL));
        assert_eq!(store.get("notification_apps_off").as_deref(), Some(CHAT));
        assert!(!AppRules::new(store.clone()).allows(CHAT), "after a restart");

        assert!(rules.set_allowed(CHAT, true));
        assert_eq!(store.get("notification_apps_off").as_deref(), Some(""));
    }

    #[test]
    fn the_apps_that_posted_are_remembered() {
        let store = Arc::new(MemoryStore::default());
        let rules = AppRules::new(store.clone());
        rules.note_seen([MAIL]);
        rules.note_seen([CHAT, MAIL, ""]);
        assert_eq!(
            store.get("notification_apps_seen").as_deref(),
            Some("org.example.chat\norg.example.mail")
        );
        assert_eq!(AppRules::new(store).seen_apps(), BTreeSet::from([CHAT.into(), MAIL.into()]));
    }

    #[test]
    fn an_uninstalled_app_is_forgotten() {
        let store = Arc::new(MemoryStore::default());
        let rules = AppRules::new(store.clone());
        rules.note_seen([MAIL]);
        rules.set_allowed(MAIL, false);
        rules.set_allowed(CHAT, false);
        rules.forget([MAIL, "org.example.never"]);
        assert_eq!(AppRules::new(store.clone()).apps_off(), BTreeSet::from([CHAT.into()]));
        assert!(AppRules::new(store).seen_apps().is_empty());
    }

    #[test]
    fn stored_lines_may_be_untidy() {
        assert!(decode("\n  \n").is_empty());
        assert_eq!(encode(&decode("b\r\na\nb\n")), "a\nb");
    }
}
