//! The settings and everything else that must survive a restart, in one SQLite file.
//!
//! The Kotlin app (up to 0.3.2) kept four preference files. Their values are imported once, under the
//! same names, so an update keeps the watch, the node id and the sequence ids. The watch holds on to
//! the last two: a new node id or a lower sequence id would need a new phone switch.

use std::path::Path;
use std::sync::{Arc, Mutex};

use openbridge_transport::Store;
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::Value;

/// The groups are the names of the old preference files.
pub const APP: &str = "openbridge";
pub const NODE: &str = "cw_node";
pub const SEQUENCES: &str = "openbridge_seq";
pub const NOTIFICATIONS: &str = "openbridge_bridger";
pub const ALARMS: &str = "openbridge_alarms";

pub struct Settings {
    db: Mutex<Connection>,
}

impl Settings {
    pub fn open(path: &Path) -> rusqlite::Result<Self> {
        Self::with(Connection::open(path)?)
    }

    #[cfg(test)]
    pub fn in_memory() -> Self {
        Self::with(Connection::open_in_memory().unwrap()).unwrap()
    }

    fn with(db: Connection) -> rusqlite::Result<Self> {
        // FULL: a sequence id is on disk before it goes on the wire.
        db.execute_batch(
            "PRAGMA journal_mode = WAL; PRAGMA synchronous = FULL;
             CREATE TABLE IF NOT EXISTS settings
                 (grp TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY (grp, key)) WITHOUT ROWID;",
        )?;
        Ok(Self { db: Mutex::new(db) })
    }

    /// Takes the preferences of the Kotlin app over, once. `{"file": {"key": value}}`.
    pub fn import_legacy(&self, json: &str) -> rusqlite::Result<bool> {
        if self.get(APP, "imported").is_some() {
            return Ok(false);
        }
        let files: Value = serde_json::from_str(json).unwrap_or_default();
        let mut db = self.db.lock().unwrap();
        let tx = db.transaction()?;
        for (group, values) in files.as_object().into_iter().flatten() {
            for (key, value) in values.as_object().into_iter().flatten() {
                let text = match value {
                    Value::String(s) => s.clone(),
                    Value::Null => continue,
                    other => other.to_string(),
                };
                tx.execute("INSERT OR IGNORE INTO settings VALUES (?, ?, ?)", params![group, key, text])?;
            }
        }
        tx.execute("INSERT OR REPLACE INTO settings VALUES (?, 'imported', '1')", params![APP])?;
        tx.commit()?;
        Ok(true)
    }

    pub fn get(&self, group: &str, key: &str) -> Option<String> {
        self.db
            .lock()
            .unwrap()
            .query_row("SELECT value FROM settings WHERE grp = ? AND key = ?", params![group, key], |r| {
                r.get(0)
            })
            .optional()
            .unwrap_or_else(|e| {
                log::error!("reading {group}/{key}: {e}");
                None
            })
    }

    pub fn put(&self, group: &str, key: &str, value: Option<&str>) {
        let db = self.db.lock().unwrap();
        let done = match value {
            Some(v) => db.execute("INSERT OR REPLACE INTO settings VALUES (?, ?, ?)", params![group, key, v]),
            None => db.execute("DELETE FROM settings WHERE grp = ? AND key = ?", params![group, key]),
        };
        if let Err(e) = done {
            log::error!("writing {group}/{key}: {e}");
        }
    }

    pub fn flag(&self, key: &str, default: bool) -> bool {
        self.get(APP, key).map_or(default, |v| v == "true")
    }

    pub fn set_flag(&self, key: &str, value: bool) {
        self.put(APP, key, Some(if value { "true" } else { "false" }));
    }

    pub fn number(&self, key: &str) -> i64 {
        self.get(APP, key).and_then(|v| v.parse().ok()).unwrap_or(0)
    }

    pub fn set_number(&self, key: &str, value: i64) {
        self.put(APP, key, Some(&value.to_string()));
    }

    /// One group as the store of a feature.
    pub fn group(self: &Arc<Self>, name: &'static str) -> Arc<dyn Store> {
        Arc::new(Group {
            settings: self.clone(),
            name,
        })
    }
}

struct Group {
    settings: Arc<Settings>,
    name: &'static str,
}

impl Store for Group {
    fn get(&self, key: &str) -> Option<String> {
        self.settings.get(self.name, key)
    }
    fn put(&self, key: &str, value: Option<&str>) {
        self.settings.put(self.name, key, value);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn values_come_back() {
        let s = Settings::in_memory();
        assert!(s.flag("a", true) && !s.flag("a", false));
        s.set_flag("a", false);
        s.set_number("n", 1 << 40);
        assert!(!s.flag("a", true));
        assert_eq!(s.number("n"), 1 << 40);
        s.put(APP, "n", None);
        assert_eq!(s.number("n"), 0);
    }

    #[test]
    fn the_old_preferences_are_imported_once() {
        let s = Arc::new(Settings::in_memory());
        let old = r#"{"cw_node":{"node_id":"0b1d9e00"},"openbridge_seq":{"seq_id:0b1d9e00":"41","rpc_generation":"7"},
                      "openbridge":{"connection_enabled":true,"proxy_bytes_relayed":123456789012,"target_label":"Watch"}}"#;
        assert!(s.import_legacy(old).unwrap());
        assert_eq!(s.group(NODE).get("node_id").unwrap(), "0b1d9e00");
        assert_eq!(s.group(SEQUENCES).get("seq_id:0b1d9e00").unwrap(), "41");
        assert!(s.flag("connection_enabled", false));
        assert_eq!(s.number("proxy_bytes_relayed"), 123456789012);
        s.group(SEQUENCES).put("seq_id:0b1d9e00", Some("50"));
        assert!(!s.import_legacy(old).unwrap());
        assert_eq!(s.group(SEQUENCES).get("seq_id:0b1d9e00").unwrap(), "50");
    }

    #[test]
    fn a_fresh_install_has_nothing_to_import() {
        let s = Settings::in_memory();
        assert!(s.import_legacy("{}").unwrap());
        assert_eq!(s.get(NODE, "node_id"), None);
    }
}
