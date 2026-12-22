//! What OpenBridge wrote into Health Connect, by the id of the watch's row.

use std::collections::BTreeMap;
use std::path::Path;
use std::sync::{Mutex, MutexGuard};

use rusqlite::{params, Connection, OptionalExtension, Result};

const COUNTER: &str = "counter:";
const LAST_SYNC: &str = "last_sync_time";
const WATCH_MODEL: &str = "watch_model";

/// The database `health_store.db`, with the schema of the Kotlin app: a file it left is opened as it is.
///
/// `written` keeps the records of a row as lines of `<record type>:<id>`, with the id Health Connect gave,
/// which a deletion needs. `meta` keeps the last sync time of the watch and, under `counter:<record type>`,
/// the number of records OpenBridge has in Health Connect.
pub struct Store(Mutex<Connection>);

/// What is known of one row.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Written {
    /// The `update_time` of the row, or [`Store::PARTIAL`].
    pub update_time: i64,
    /// `<record type>:<id>` of each record.
    pub records: Vec<String>,
}

impl Store {
    pub const FILE: &'static str = "health_store.db";

    /// The `update_time` of a row that was written only in part. It matches no row of the watch, so the row
    /// is replaced when it comes again. The counters leave its records out.
    pub const PARTIAL: i64 = -1;

    pub fn open(path: &Path) -> Result<Self> {
        let db = Connection::open(path)?;
        db.execute_batch(
            "CREATE TABLE IF NOT EXISTS written (datauuid TEXT PRIMARY KEY, update_time INTEGER NOT NULL, records TEXT NOT NULL);
             CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);",
        )?;
        Ok(Self(Mutex::new(db)))
    }

    fn db(&self) -> MutexGuard<'_, Connection> {
        self.0.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn written(&self, uuid: &str) -> Result<Option<Written>> {
        written(&self.db(), uuid)
    }

    /// Records these rows and moves the counters, all in one transaction. It replaces what was known of a row.
    pub fn put(&self, rows: &[(&str, Written)]) -> Result<()> {
        let mut db = self.db();
        let tx = db.transaction()?;
        for (uuid, row) in rows {
            count(&tx, written(&tx, uuid)?.as_ref(), -1)?;
            tx.prepare_cached("INSERT OR REPLACE INTO written (datauuid, update_time, records) VALUES (?, ?, ?)")?
                .execute(params![uuid, row.update_time, row.records.join("\n")])?;
            count(&tx, Some(row), 1)?;
        }
        tx.commit()
    }

    /// Forgets one row and takes its records off the counters.
    pub fn remove(&self, uuid: &str) -> Result<()> {
        let mut db = self.db();
        let tx = db.transaction()?;
        count(&tx, written(&tx, uuid)?.as_ref(), -1)?;
        tx.execute("DELETE FROM written WHERE datauuid = ?", [uuid])?;
        tx.commit()
    }

    /// Forgets every row and counter. The last sync time stays.
    pub fn clear(&self) -> Result<()> {
        let mut db = self.db();
        let tx = db.transaction()?;
        tx.execute("DELETE FROM written", [])?;
        tx.execute("DELETE FROM meta WHERE key LIKE ?", [format!("{COUNTER}%")])?;
        tx.commit()
    }

    /// The number of rows whose records are in Health Connect.
    pub fn rows(&self) -> Result<usize> {
        self.db()
            .query_row("SELECT COUNT(*) FROM written WHERE records <> ''", [], |row| row.get(0))
    }

    /// The number of records in Health Connect, by record type.
    pub fn counts(&self) -> Result<BTreeMap<String, i64>> {
        let db = self.db();
        let mut query = db.prepare_cached("SELECT key, value FROM meta WHERE key LIKE ?")?;
        let counts = query.query_map([format!("{COUNTER}%")], |row| {
            let (key, value): (String, String) = (row.get(0)?, row.get(1)?);
            Ok((key[COUNTER.len()..].to_owned(), value.parse().unwrap_or(0)))
        })?;
        counts.collect()
    }

    /// The `last_sync_time` of the last chunk written: what the next run asks from. 0 asks for everything.
    pub fn last_sync_time(&self) -> Result<i64> {
        Ok(get(&self.db(), LAST_SYNC)?.and_then(|time| time.parse().ok()).unwrap_or(0))
    }

    /// Moves the last sync time forward, never back.
    pub fn advance_last_sync(&self, time: i64) -> Result<()> {
        if time > self.last_sync_time()? {
            set(&self.db(), LAST_SYNC, &time.to_string())?;
        }
        Ok(())
    }

    /// The model the watch named, for chunks that are written before it connects again.
    pub fn watch_model(&self) -> Result<Option<String>> {
        get(&self.db(), WATCH_MODEL)
    }

    pub fn set_watch_model(&self, model: &str) -> Result<()> {
        set(&self.db(), WATCH_MODEL, model)
    }
}

fn written(db: &Connection, uuid: &str) -> Result<Option<Written>> {
    db.prepare_cached("SELECT update_time, records FROM written WHERE datauuid = ?")?
        .query_row([uuid], |row| {
            let records: String = row.get(1)?;
            Ok(Written {
                update_time: row.get(0)?,
                records: records.lines().map(str::to_owned).collect(),
            })
        })
        .optional()
}

/// Adds the records of a row to the counters, or takes them off. A counter never goes below zero.
fn count(db: &Connection, row: Option<&Written>, sign: i64) -> Result<()> {
    let Some(row) = row.filter(|row| row.update_time != Store::PARTIAL) else {
        return Ok(());
    };
    let mut counts: BTreeMap<&str, i64> = BTreeMap::new();
    for (kind, _) in row.records.iter().filter_map(|record| record.split_once(':')) {
        *counts.entry(kind).or_default() += sign;
    }
    for (kind, change) in counts {
        let key = format!("{COUNTER}{kind}");
        let old: i64 = get(db, &key)?.and_then(|n| n.parse().ok()).unwrap_or(0);
        set(db, &key, &(old + change).max(0).to_string())?;
    }
    Ok(())
}

fn get(db: &Connection, key: &str) -> Result<Option<String>> {
    db.prepare_cached("SELECT value FROM meta WHERE key = ?")?
        .query_row([key], |row| row.get(0))
        .optional()
}

fn set(db: &Connection, key: &str, value: &str) -> Result<()> {
    db.prepare_cached("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)")?
        .execute([key, value])
        .map(drop)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::TempDir;

    fn row(update_time: i64, records: &[&str]) -> Written {
        Written {
            update_time,
            records: records.iter().map(|r| r.to_string()).collect(),
        }
    }

    fn counts(store: &Store) -> Vec<(String, i64)> {
        store.counts().unwrap().into_iter().collect()
    }

    #[test]
    fn opens_the_file_of_the_kotlin_app_as_it_is() {
        let dir = TempDir::new();
        let path = dir.join(Store::FILE);
        // The statements of HealthStore.kt, and the table Android adds to each database.
        Connection::open(&path)
            .unwrap()
            .execute_batch(
                "CREATE TABLE android_metadata (locale TEXT);
                 CREATE TABLE IF NOT EXISTS written (datauuid TEXT PRIMARY KEY, update_time INTEGER NOT NULL, records TEXT NOT NULL);
                 CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
                 INSERT INTO written VALUES ('a', 5, 'StepsRecord:x' || char(10) || 'DistanceRecord:y'), ('b', 6, '');
                 INSERT INTO meta VALUES ('last_sync_time', '1800000000000'), ('counter:StepsRecord', '1'), ('counter:DistanceRecord', '1');",
            )
            .unwrap();
        let store = Store::open(&path).unwrap();
        assert_eq!(store.written("a").unwrap(), Some(row(5, &["StepsRecord:x", "DistanceRecord:y"])));
        assert_eq!(store.written("b").unwrap(), Some(row(6, &[])));
        assert_eq!(store.written("c").unwrap(), None);
        assert_eq!(store.last_sync_time().unwrap(), 1_800_000_000_000);
        assert_eq!(store.rows().unwrap(), 1);
        assert_eq!(counts(&store), [("DistanceRecord".into(), 1), ("StepsRecord".into(), 1)]);
    }

    #[test]
    fn the_counters_follow_the_rows() {
        let dir = TempDir::new();
        let store = Store::open(&dir.join(Store::FILE)).unwrap();
        store
            .put(&[("a", row(1, &["S:1", "S:2", "D:3"])), ("b", row(1, &["S:4"]))])
            .unwrap();
        assert_eq!(counts(&store), [("D".into(), 1), ("S".into(), 3)]);
        store.put(&[("a", row(2, &["S:5"]))]).unwrap();
        assert_eq!(counts(&store), [("D".into(), 0), ("S".into(), 2)]);
        // The records of a partial row are kept and not counted.
        store.put(&[("a", row(Store::PARTIAL, &["S:5"]))]).unwrap();
        assert_eq!(counts(&store), [("D".into(), 0), ("S".into(), 1)]);
        store.remove("a").unwrap();
        store.remove("b").unwrap();
        store.remove("unknown").unwrap();
        assert_eq!(counts(&store), [("D".into(), 0), ("S".into(), 0)]);
        assert_eq!(store.rows().unwrap(), 0);
    }

    #[test]
    fn the_last_sync_time_only_moves_forward_and_survives_a_clear() {
        let dir = TempDir::new();
        let store = Store::open(&dir.join(Store::FILE)).unwrap();
        assert_eq!(store.last_sync_time().unwrap(), 0);
        store.advance_last_sync(50).unwrap();
        store.advance_last_sync(40).unwrap();
        store.put(&[("a", row(1, &["S:1"]))]).unwrap();
        store.clear().unwrap();
        assert_eq!(store.last_sync_time().unwrap(), 50);
        assert_eq!(store.written("a").unwrap(), None);
        assert!(counts(&store).is_empty());
    }
}
