//! From the watch's chunks to Health Connect.
//!
//! A chunk is saved in the inbox before the watch gets its answer. One worker thread writes the inbox into
//! Health Connect as soon as it may: with the switches on, Health Connect present and its permissions
//! granted. A chunk whose write fails stays for the next attempt.
//!
//! The time of the last chunk of a run is kept once that chunk is written. It is what the next run asks
//! from, so the watch sends only what changed. Rows that come again are recognised by their id and
//! `update_time`.

use std::collections::{BTreeMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{Arc, Mutex, MutexGuard};
use std::{fs, io, mem};

use openbridge_transport::{LogFn, LogLevel};
use serde::Deserialize;

use crate::inbox::{self, Inbox};
use crate::messages::{Body, Envelope};
use crate::records::{self, Context, Record};
use crate::rows::{self, Entry};
use crate::store::{Store, Written};
use crate::{Host, Switch};

/// The records of one call. Health Connect takes a call whole or not at all.
const BATCH: usize = 100;
/// The device of the records until the watch named its model.
const DEFAULT_MODEL: &str = "Galaxy Watch";

/// Health Connect, through the Android shell. Every call is made on the worker thread.
pub trait Provider: Send + Sync {
    fn status(&self) -> ProviderStatus;
    /// The ids of the records, in their order. `None` is a record Health Connect refused. An error means that
    /// none was written.
    fn insert(&self, records: &[Record]) -> Result<Vec<Option<String>>, String>;
    /// Deletes records of one type. An id that is already gone is no error.
    fn delete(&self, kind: &str, ids: &[String]) -> Result<(), String>;
    /// Deletes every record of OpenBridge.
    fn delete_all(&self) -> Result<(), String>;
}

/// The answer of `Platform.healthStatus` (docs/rust/contracts.md).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct ProviderStatus {
    pub provider: Availability,
    /// The permissions granted, and those needed to write.
    pub granted: usize,
    pub needed: usize,
    /// This phone's Health Connect takes skin temperature.
    pub skin_temperature: bool,
}

impl ProviderStatus {
    fn all_granted(&self) -> bool {
        self.needed > 0 && self.granted >= self.needed
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Availability {
    Available,
    /// Health Connect must be updated first.
    Update,
    #[default]
    Missing,
}

/// The state for the Health screen. The counts without `stored` are since the process started.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Status {
    pub provider: ProviderStatus,
    pub write_enabled: bool,
    /// A write is running.
    pub busy: bool,
    /// Chunks received and not written yet.
    pub pending: usize,
    /// Rows received, of the types OpenBridge writes.
    pub received_rows: usize,
    pub written_rows: usize,
    pub records: usize,
    /// Rows that came again unchanged.
    pub duplicates: usize,
    /// Rows that came again changed.
    pub replaced: usize,
    /// Rows the user deleted on the watch.
    pub removed: usize,
    /// Records Health Connect refused.
    pub refused: usize,
    /// Samples of a type this phone's Health Connect does not have.
    pub unsupported: usize,
    /// The last error, as long as nothing was written since.
    pub last_error: Option<String>,
    /// The `last_sync_time` of the last chunk written, in ms. 0 when none was.
    pub last_sync_time: i64,
    /// When the last chunk arrived, in ms. 0 when none did.
    pub last_chunk_at: i64,
    /// The records OpenBridge has in Health Connect, by record type.
    pub counts: BTreeMap<String, i64>,
    pub stored_rows: usize,
    pub stored_records: i64,
}

impl Status {
    pub fn all_granted(&self) -> bool {
        self.provider.all_granted()
    }
}

pub struct ImporterConfig {
    /// `Context.filesDir`, which holds the inbox.
    pub files_dir: PathBuf,
    /// The folder of the app's databases.
    pub database_dir: PathBuf,
    pub provider: Box<dyn Provider>,
    pub sync_enabled: Switch,
    pub write_enabled: Switch,
    /// The zone offset of this phone now, in seconds.
    pub zone_offset: Arc<dyn Fn() -> i32 + Send + Sync>,
    /// [`Importer::status`] changed. Called from any thread.
    pub changed: Arc<dyn Fn() + Send + Sync>,
    pub log: LogFn,
}

/// Takes the chunks of [`crate::HealthSync`] and writes them into Health Connect.
pub struct Importer {
    inner: Arc<Inner>,
    /// Dropping it ends the worker.
    jobs: Sender<Job>,
}

struct Inner {
    config: ImporterConfig,
    inbox: Inbox,
    store: Store,
    status: Mutex<Status>,
    /// A drain waits in the queue of the worker.
    drain_waits: AtomicBool,
}

enum Job {
    Drain,
    RemoveAll,
}

impl Importer {
    /// Opens the store and starts to write what the inbox holds.
    pub fn open(config: ImporterConfig) -> Result<Self, Box<dyn std::error::Error + Send + Sync>> {
        Self::with_limit(config, Inbox::LIMIT)
    }

    fn with_limit(config: ImporterConfig, limit: u64) -> Result<Self, Box<dyn std::error::Error + Send + Sync>> {
        fs::create_dir_all(&config.database_dir)?;
        let inner = Arc::new(Inner {
            store: Store::open(&config.database_dir.join(Store::FILE))?,
            inbox: Inbox::new(config.files_dir.join(Inbox::DIR), limit),
            status: Mutex::default(),
            drain_waits: AtomicBool::new(false),
            config,
        });
        let (jobs, queue) = mpsc::channel();
        let worker = inner.clone();
        std::thread::Builder::new()
            .name("health-import".into())
            .spawn(move || worker.work(&queue))?;
        let importer = Self { inner, jobs };
        importer.refresh();
        Ok(importer)
    }

    pub fn status(&self) -> Status {
        self.inner.status().clone()
    }

    /// Reads the state of Health Connect again and writes the inbox. After a permission answer or a change of
    /// a switch.
    pub fn refresh(&self) {
        if !self.inner.drain_waits.swap(true, Ordering::SeqCst) {
            let _ = self.jobs.send(Job::Drain);
        }
    }

    /// Removes every record of OpenBridge from Health Connect and forgets the rows. The last sync time stays,
    /// so only a run from 0 brings the data back.
    pub fn remove_all(&self) {
        let _ = self.jobs.send(Job::RemoveAll);
    }
}

impl Host for Importer {
    fn save_chunk(&self, message: &Envelope, body: &Body) -> bool {
        let inner = &self.inner;
        let (now, last) = (crate::now(), body.is_last_chunk());
        let whole = self.last_sync_time() == 0;
        if let Err(e) = inner.inbox.save(&message.body, message.sequence, last, whole, now) {
            inner.fail(format!("The chunk {} of the watch could not be saved: {e}", message.sequence));
            return false;
        }
        inner.info(format!(
            "Health sync: chunk {} saved ({} bytes, last: {last})",
            message.sequence,
            message.body.len()
        ));
        inner.update(|status| {
            status.last_chunk_at = now;
            status.received_rows += rows::count(body);
            status.pending = inner.inbox.pending().len();
        });
        self.refresh();
        true
    }

    fn last_sync_time(&self) -> i64 {
        self.inner.store.last_sync_time().unwrap_or_else(|e| {
            self.inner.fail(format!("The health store cannot be read: {e}"));
            0
        })
    }

    fn watch_model(&self, model: &str) {
        if let Err(e) = self.inner.store.set_watch_model(model) {
            self.inner.fail(format!("The health store cannot be written: {e}"));
        }
    }
}

impl Inner {
    fn status(&self) -> MutexGuard<'_, Status> {
        self.status.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn update(&self, change: impl FnOnce(&mut Status)) {
        change(&mut self.status());
        (self.config.changed)();
    }

    fn info(&self, text: String) {
        (self.config.log)(LogLevel::Info, &text);
    }

    fn fail(&self, text: String) {
        (self.config.log)(LogLevel::Error, &text);
        self.update(|status| status.last_error = Some(text));
    }

    fn work(&self, jobs: &Receiver<Job>) {
        for job in jobs {
            match job {
                Job::Drain => {
                    self.drain_waits.store(false, Ordering::SeqCst);
                    if let Err(e) = self.drain() {
                        self.fail(format!("Health Connect: {e}"));
                    }
                }
                Job::RemoveAll => match self.config.provider.delete_all().and_then(|()| self.store.clear().map_err(text)) {
                    Ok(()) => self.info("Health Connect: every record of OpenBridge removed".into()),
                    Err(e) => self.fail(format!("Health Connect: the removal failed: {e}")),
                },
            }
            self.publish();
        }
    }

    /// Writes what the inbox holds, when it may.
    fn drain(&self) -> Result<(), String> {
        loop {
            let files = self.inbox.pending();
            if files.is_empty() {
                return Ok(());
            }
            for file in &files {
                let provider = self.config.provider.status();
                if let Some(reason) = self.waits_for(&provider) {
                    self.info(format!("Health Connect: {reason}, {} chunk(s) wait", self.inbox.pending().len()));
                    return Ok(());
                }
                self.update(|status| status.busy = true);
                self.write_chunk(file, &provider)?;
            }
        }
    }

    fn waits_for(&self, provider: &ProviderStatus) -> Option<&'static str> {
        if !(self.config.sync_enabled)() {
            Some("the sync is off")
        } else if !(self.config.write_enabled)() {
            Some("writing is off")
        } else if provider.provider != Availability::Available {
            Some("it is not available")
        } else if !provider.all_granted() {
            Some("permissions are missing")
        } else {
            None
        }
    }

    fn write_chunk(&self, file: &Path, provider: &ProviderStatus) -> Result<(), String> {
        let text = match fs::read_to_string(file) {
            Ok(text) => text,
            // The end of a later run made it obsolete.
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
            Err(e) if e.kind() == io::ErrorKind::InvalidData => String::new(),
            Err(e) => return Err(format!("{} cannot be read: {e}", inbox::name(file))),
        };
        if let Some(body) = Body::parse(&text) {
            drop(text);
            let model = self.store.watch_model().map_err(self::text)?;
            let mut writer = Writer {
                store: &self.store,
                provider: &*self.config.provider,
                context: Context {
                    now: crate::now(),
                    skin_temperature: provider.skin_temperature,
                    device: model.unwrap_or_else(|| DEFAULT_MODEL.into()),
                    offset: (self.config.zone_offset)(),
                },
                outcome: Outcome::default(),
                queue: Vec::new(),
            };
            let result = writer
                .write(rows::entries(&body))
                .and_then(|()| writer.delete(&rows::deletions(&body)));
            self.count(&writer.outcome);
            result?;
            if inbox::ends_run(file) {
                self.store
                    .advance_last_sync(body.last_sync_time().unwrap_or(0))
                    .map_err(self::text)?;
            }
        } else {
            self.info(format!("Health Connect: {} is not a chunk and is dropped", inbox::name(file)));
        }
        match fs::remove_file(file) {
            Err(e) if e.kind() != io::ErrorKind::NotFound => Err(format!("{} cannot be removed from the inbox: {e}", inbox::name(file))),
            _ => {
                self.update(|status| status.last_error = None);
                Ok(())
            }
        }
    }

    fn count(&self, done: &Outcome) {
        self.info(format!(
            "Health Connect: {} rows written as {} records, {} already there, {} replaced, {} removed, {} refused, {} not supported here",
            done.rows, done.records, done.duplicates, done.replaced, done.removed, done.refused, done.unsupported
        ));
        self.update(|status| {
            status.written_rows += done.rows;
            status.records += done.records;
            status.duplicates += done.duplicates;
            status.replaced += done.replaced;
            status.removed += done.removed;
            status.refused += done.refused;
            status.unsupported += done.unsupported;
        });
    }

    fn publish(&self) {
        let provider = self.config.provider.status();
        let counts = self.store.counts().unwrap_or_default();
        let stored_rows = self.store.rows().unwrap_or_default();
        let last_sync_time = self.store.last_sync_time().unwrap_or_default();
        let pending = self.inbox.pending().len();
        self.update(|status| {
            status.provider = provider;
            status.write_enabled = (self.config.write_enabled)();
            status.busy = false;
            status.pending = pending;
            status.last_sync_time = last_sync_time;
            status.stored_rows = stored_rows;
            status.stored_records = counts.values().sum();
            status.counts = counts;
        });
    }
}

fn text(e: impl std::fmt::Display) -> String {
    e.to_string()
}

/// What the write of a chunk did.
#[derive(Debug, Default, PartialEq, Eq)]
struct Outcome {
    rows: usize,
    records: usize,
    duplicates: usize,
    replaced: usize,
    removed: usize,
    refused: usize,
    unsupported: usize,
}

/// Writes rows into Health Connect, several in one call. The store follows each call, so that whatever ends
/// the write, a row with records in Health Connect is recorded there: whole, or as [`Store::PARTIAL`].
struct Writer<'a> {
    store: &'a Store,
    provider: &'a dyn Provider,
    context: Context,
    outcome: Outcome,
    /// The rows with records that wait for a call. Only the first can have been offered in part.
    queue: Vec<Row>,
}

struct Row {
    uuid: String,
    update_time: i64,
    waiting: VecDeque<Record>,
    /// `<record type>:<id>` of the records written.
    written: Vec<String>,
    /// A call ended without an answer for one of its records.
    unanswered: bool,
}

impl Writer<'_> {
    fn write(&mut self, entries: Vec<Entry>) -> Result<(), String> {
        for entry in entries {
            // A chunk may hold a row twice. The second one must see the first in the store.
            if self.queue.iter().any(|row| row.uuid == entry.uuid) {
                self.flush(0)?;
            }
            if let Some(known) = self.store.written(&entry.uuid).map_err(text)? {
                if known.update_time == entry.update_time {
                    self.outcome.duplicates += 1;
                    continue;
                }
                self.remove(&entry.uuid, &known)?;
                self.outcome.replaced += usize::from(known.update_time != Store::PARTIAL);
            }
            let built = records::build(&entry, &self.context);
            self.outcome.unsupported += built.unsupported;
            self.outcome.refused += built.refused;
            if built.records.is_empty() {
                // It is remembered too, so it is not built again at every sync.
                let row = Written {
                    update_time: entry.update_time,
                    records: Vec::new(),
                };
                self.store.put(&[(&entry.uuid, row)]).map_err(text)?;
                continue;
            }
            self.queue.push(Row {
                uuid: entry.uuid,
                update_time: entry.update_time,
                waiting: built.records.into(),
                written: Vec::new(),
                unanswered: false,
            });
            self.flush(BATCH)?;
        }
        self.flush(0)
    }

    /// Removes what the user deleted on the watch.
    fn delete(&mut self, uuids: &[String]) -> Result<(), String> {
        for uuid in uuids {
            if let Some(known) = self.store.written(uuid).map_err(text)? {
                self.remove(uuid, &known)?;
                self.outcome.removed += 1;
            }
        }
        Ok(())
    }

    /// Removes the records of a row from Health Connect, then the row from the store. After an error the
    /// store is as it was, and the next attempt deletes the same ids again.
    fn remove(&self, uuid: &str, known: &Written) -> Result<(), String> {
        self.delete_records(&known.records)?;
        self.store.remove(uuid).map_err(text)
    }

    fn delete_records(&self, records: &[String]) -> Result<(), String> {
        let mut by_type: BTreeMap<&str, Vec<String>> = BTreeMap::new();
        for (kind, id) in records.iter().filter_map(|record| record.split_once(':')) {
            by_type.entry(kind).or_default().push(id.to_owned());
        }
        by_type.iter().try_for_each(|(kind, ids)| self.provider.delete(kind, ids))
    }

    /// Calls Health Connect until fewer than `limit` records wait, or none with 0.
    fn flush(&mut self, limit: usize) -> Result<(), String> {
        while self.queue.iter().map(|row| row.waiting.len()).sum::<usize>() >= limit.max(1) {
            self.call()?;
        }
        Ok(())
    }

    /// One call with the records that wait first.
    fn call(&mut self) -> Result<(), String> {
        let mut owners = Vec::with_capacity(BATCH);
        let mut batch = Vec::with_capacity(BATCH);
        for (index, row) in self.queue.iter_mut().enumerate() {
            let count = row.waiting.len().min(BATCH - batch.len());
            batch.extend(row.waiting.drain(..count));
            owners.resize(batch.len(), index);
        }

        let (ids, failure) = self.insert(&batch);
        let mut fresh = Vec::new();
        let mut refused = 0;
        for (n, (record, owner)) in batch.iter().zip(owners).enumerate() {
            let row = &mut self.queue[owner];
            match ids.get(n) {
                Some(Some(id)) => {
                    let written = format!("{}:{id}", record.kind);
                    fresh.push(written.clone());
                    row.written.push(written);
                }
                Some(None) => refused += 1,
                None => row.unanswered = true,
            }
        }

        let (whole, partial): (Vec<Row>, Vec<Row>) = mem::take(&mut self.queue)
            .into_iter()
            .partition(|row| row.waiting.is_empty() && !row.unanswered);
        let mut rows = Vec::new();
        rows.extend(whole.iter().map(|r| {
            (
                r.uuid.as_str(),
                Written {
                    update_time: r.update_time,
                    records: r.written.clone(),
                },
            )
        }));
        let begun = partial.iter().filter(|row| !row.written.is_empty());
        rows.extend(begun.map(|r| {
            (
                r.uuid.as_str(),
                Written {
                    update_time: Store::PARTIAL,
                    records: r.written.clone(),
                },
            )
        }));
        if let Err(e) = self.store.put(&rows) {
            // Nothing would know these records again: take them back.
            let _ = self.delete_records(&fresh);
            return Err(text(e));
        }
        self.outcome.refused += refused;
        self.outcome.rows += whole.len();
        self.outcome.records += whole.iter().map(|row| row.written.len()).sum::<usize>();
        self.queue = partial;
        failure.map_or(Ok(()), Err)
    }

    /// The answers for the records, in their order, and the error that ended the call. There are fewer answers
    /// than records only with an error. When Health Connect refuses a whole batch, its records go one by one.
    fn insert(&self, batch: &[Record]) -> (Vec<Option<String>>, Option<String>) {
        let ids = match self.provider.insert(batch) {
            Ok(ids) if ids.len() < batch.len() => {
                let error = format!("{} answers for {} records", ids.len(), batch.len());
                return (ids, Some(error));
            }
            Ok(ids) => ids,
            Err(e) => return (Vec::new(), Some(e)),
        };
        if batch.len() == 1 || ids.iter().any(Option::is_some) {
            return (ids, None);
        }
        let mut ids = Vec::with_capacity(batch.len());
        for record in batch.chunks(1) {
            match self.provider.insert(record) {
                Ok(one) => ids.push(one.into_iter().next().flatten()),
                Err(e) => return (ids, Some(e)),
            }
        }
        (ids, None)
    }
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use super::*;
    use crate::testing::{chunk_text, files, wait_for, TempDir};

    /// Health Connect in memory.
    #[derive(Default)]
    struct Fake {
        status: ProviderStatus,
        /// The records by id.
        records: HashMap<String, Record>,
        next_id: usize,
        /// The size of each insert call.
        calls: Vec<usize>,
        /// The calls from this one on fail.
        fails_from: Option<usize>,
        delete_fails: bool,
        /// Refuses a whole call that holds a record that starts here, as the platform does.
        refused_start: Option<i64>,
    }

    #[derive(Clone, Default)]
    struct FakeProvider(Arc<Mutex<Fake>>);

    impl FakeProvider {
        fn ready() -> Self {
            let fake = Self::default();
            fake.get().status = ProviderStatus {
                provider: Availability::Available,
                granted: 15,
                needed: 15,
                skin_temperature: true,
            };
            fake
        }
        fn get(&self) -> MutexGuard<'_, Fake> {
            self.0.lock().unwrap_or_else(|e| e.into_inner())
        }
        fn counts(&self) -> Vec<i64> {
            let mut counts: Vec<i64> = self
                .get()
                .records
                .values()
                .map(|r| match r.value {
                    records::Value::Count { count } => count,
                    _ => panic!("steps only"),
                })
                .collect();
            counts.sort();
            counts
        }
    }

    impl Provider for FakeProvider {
        fn status(&self) -> ProviderStatus {
            self.get().status
        }
        fn insert(&self, batch: &[Record]) -> Result<Vec<Option<String>>, String> {
            assert!(batch.len() <= BATCH);
            let mut fake = self.get();
            let call = fake.calls.len();
            fake.calls.push(batch.len());
            if fake.fails_from.is_some_and(|from| call >= from) {
                return Err("the service died".into());
            }
            if batch.iter().any(|r| Some(r.start) == fake.refused_start) {
                return Ok(vec![None; batch.len()]);
            }
            Ok(batch
                .iter()
                .map(|record| {
                    fake.next_id += 1;
                    let id = format!("id-{}", fake.next_id);
                    fake.records.insert(id.clone(), record.clone());
                    Some(id)
                })
                .collect())
        }
        fn delete(&self, kind: &str, ids: &[String]) -> Result<(), String> {
            let mut fake = self.get();
            if fake.delete_fails {
                return Err("no delete".into());
            }
            for id in ids {
                if let Some(record) = fake.records.remove(id) {
                    assert_eq!(record.kind, kind);
                }
            }
            Ok(())
        }
        fn delete_all(&self) -> Result<(), String> {
            self.get().records.clear();
            Ok(())
        }
    }

    const STEPS: &str = rows::STEPS;

    /// A row with one record. Its start is `count` minutes.
    fn steps(uuid: &str, update_time: i64, count: i64) -> String {
        let start = count * 60_000;
        format!(
            r#"{{"datauuid":"{uuid}","update_time":{update_time},"start_time":{start},"end_time":{},"count":{count}}}"#,
            start + 60_000
        )
    }

    /// A row with `n` records.
    fn breaths(uuid: &str, n: i64) -> String {
        let samples: Vec<String> = (1..=n)
            .map(|i| format!(r#"{{\"start_time\":{i},\"respiratory_rate\":14}}"#))
            .collect();
        format!(
            r#"{{"datauuid":"{uuid}","update_time":1,"binning_data":"[{}]"}}"#,
            samples.join(",")
        )
    }

    fn entries(table: &str, rows: &[String]) -> Vec<Entry> {
        rows::entries(&Body::parse(&chunk_text(1, true, &[(table, &format!("[{}]", rows.join(",")))])).unwrap())
    }

    /// The writer alone, without the thread and the inbox.
    struct Rig {
        dir: TempDir,
        store: Store,
        provider: FakeProvider,
    }

    impl Rig {
        fn new() -> Self {
            let dir = TempDir::new();
            Self {
                store: Store::open(&dir.join(Store::FILE)).unwrap(),
                dir,
                provider: FakeProvider::ready(),
            }
        }
        fn writer(&self) -> Writer<'_> {
            Writer {
                store: &self.store,
                provider: &self.provider,
                context: Context {
                    now: crate::now(),
                    skin_temperature: true,
                    device: "SM-R960".into(),
                    offset: 0,
                },
                outcome: Outcome::default(),
                queue: Vec::new(),
            }
        }
        fn write(&self, table: &str, rows: &[String]) -> (Outcome, Result<(), String>) {
            let mut writer = self.writer();
            let result = writer.write(entries(table, rows));
            (writer.outcome, result)
        }
        /// The store and Health Connect hold the same records.
        fn assert_consistent(&self) {
            let db = rusqlite::Connection::open(self.dir.join(Store::FILE)).unwrap();
            let mut query = db.prepare("SELECT records FROM written").unwrap();
            let lines = query.query_map([], |row| row.get::<_, String>(0)).unwrap();
            let mut known: Vec<String> = lines
                .flat_map(|l| l.unwrap().lines().map(str::to_owned).collect::<Vec<_>>())
                .collect();
            let mut there: Vec<String> = self
                .provider
                .get()
                .records
                .iter()
                .map(|(id, r)| format!("{}:{id}", r.kind))
                .collect();
            known.sort();
            there.sort();
            assert_eq!(known, there);
        }
    }

    #[test]
    fn several_rows_share_a_call_and_a_row_may_span_calls() {
        let rig = Rig::new();
        let (outcome, result) = rig.write(rows::RESPIRATORY_RATE, &[breaths("a", 30), breaths("b", 150), breaths("c", 40)]);
        assert_eq!(result, Ok(()));
        assert_eq!((outcome.rows, outcome.records), (3, 220));
        assert_eq!(rig.provider.get().calls, [100, 100, 20]);
        assert_eq!(rig.store.written("b").unwrap().unwrap().records.len(), 150);
        assert_eq!(rig.store.counts().unwrap()["RespiratoryRateRecord"], 220);
        rig.assert_consistent();
    }

    #[test]
    fn a_row_that_comes_again_is_a_duplicate_or_a_replacement() {
        let rig = Rig::new();
        rig.write(STEPS, &[steps("a", 1, 10), steps("b", 1, 20)]).1.unwrap();
        let (outcome, _) = rig.write(STEPS, &[steps("a", 1, 10), steps("b", 2, 25)]);
        assert_eq!(
            outcome,
            Outcome {
                rows: 1,
                records: 1,
                duplicates: 1,
                replaced: 1,
                ..Default::default()
            }
        );
        assert_eq!(rig.provider.counts(), [10, 25]);
        assert_eq!(rig.store.counts().unwrap()["StepsRecord"], 2);

        // Twice in one chunk.
        let (outcome, _) = rig.write(STEPS, &[steps("c", 1, 30), steps("c", 1, 30), steps("c", 2, 31)]);
        assert_eq!(
            outcome,
            Outcome {
                rows: 2,
                records: 2,
                duplicates: 1,
                replaced: 1,
                ..Default::default()
            }
        );
        assert_eq!(rig.provider.counts(), [10, 25, 31]);
        rig.assert_consistent();
    }

    #[test]
    fn a_row_without_records_is_remembered() {
        let rig = Rig::new();
        assert_eq!(rig.write(STEPS, &[steps("idle", 1, 0)]).0, Outcome::default());
        assert_eq!(rig.write(STEPS, &[steps("idle", 1, 0)]).0.duplicates, 1);
        assert!(rig.provider.get().calls.is_empty());
        assert_eq!(rig.store.rows().unwrap(), 0);
    }

    #[test]
    fn deletions_remove_the_records_of_the_row() {
        let rig = Rig::new();
        rig.write(STEPS, &[steps("a", 1, 10), steps("b", 1, 20)]).1.unwrap();
        let mut writer = rig.writer();
        writer.delete(&["a".into(), "unknown".into()]).unwrap();
        assert_eq!(writer.outcome.removed, 1);
        assert_eq!(rig.provider.counts(), [20]);
        assert_eq!(rig.store.written("a").unwrap(), None);

        // An error leaves the row for the next attempt.
        rig.provider.get().delete_fails = true;
        assert!(rig.writer().delete(&["b".into()]).is_err());
        assert!(rig.store.written("b").unwrap().is_some());
        rig.assert_consistent();
    }

    #[test]
    fn a_failure_half_way_leaves_each_row_whole_partial_or_unknown() {
        let rig = Rig::new();
        rig.provider.get().fails_from = Some(1);
        let rows = [breaths("a", 60), breaths("b", 80), breaths("c", 10)];
        let (outcome, result) = rig.write(rows::RESPIRATORY_RATE, &rows);
        assert_eq!(result, Err("the service died".into()));
        assert_eq!((outcome.rows, outcome.records), (1, 60));
        assert_eq!(rig.store.written("a").unwrap().unwrap().update_time, 1);
        let partial = rig.store.written("b").unwrap().unwrap();
        assert_eq!((partial.update_time, partial.records.len()), (Store::PARTIAL, 40));
        assert_eq!(rig.store.written("c").unwrap(), None);
        // The counters leave the partial row out.
        assert_eq!(rig.store.counts().unwrap()["RespiratoryRateRecord"], 60);
        rig.assert_consistent();

        // The next attempt writes the rest, without a record twice.
        rig.provider.get().fails_from = None;
        let (outcome, result) = rig.write(rows::RESPIRATORY_RATE, &rows);
        assert_eq!(result, Ok(()));
        assert_eq!(
            outcome,
            Outcome {
                rows: 2,
                records: 90,
                duplicates: 1,
                ..Default::default()
            }
        );
        assert_eq!(rig.provider.get().records.len(), 150);
        assert_eq!(rig.store.counts().unwrap()["RespiratoryRateRecord"], 150);
        rig.assert_consistent();
    }

    #[test]
    fn a_refused_batch_goes_one_record_at_a_time() {
        let rig = Rig::new();
        rig.provider.get().refused_start = Some(20 * 60_000);
        let rows = [steps("a", 1, 10), steps("b", 1, 20), steps("c", 1, 30)];
        let (outcome, result) = rig.write(STEPS, &rows);
        assert_eq!(result, Ok(()));
        assert_eq!((outcome.rows, outcome.records, outcome.refused), (3, 2, 1));
        assert_eq!(rig.provider.get().calls, [3, 1, 1, 1]);
        // The refused row is not offered again.
        assert_eq!(rig.write(STEPS, &rows).0.duplicates, 3);
        rig.assert_consistent();

        // A failure between two single records.
        let rig = Rig::new();
        *rig.provider.get() = Fake {
            refused_start: Some(20 * 60_000),
            fails_from: Some(3),
            ..Default::default()
        };
        assert!(rig.write(STEPS, &rows).1.is_err());
        assert!(rig.store.written("a").unwrap().is_some());
        assert!(rig.store.written("b").unwrap().is_some());
        assert_eq!(rig.store.written("c").unwrap(), None);
        rig.assert_consistent();
    }

    #[test]
    fn records_the_store_cannot_keep_are_taken_back() {
        let rig = Rig::new();
        let db = rusqlite::Connection::open(rig.dir.join(Store::FILE)).unwrap();
        db.execute_batch("CREATE TRIGGER full BEFORE INSERT ON written BEGIN SELECT RAISE(ABORT, 'disk full'); END;")
            .unwrap();
        let (outcome, result) = rig.write(STEPS, &[steps("a", 1, 10)]);
        assert!(result.unwrap_err().contains("disk full"));
        assert_eq!(outcome, Outcome::default());
        assert!(rig.provider.get().records.is_empty());
    }

    /// The whole importer.
    struct App {
        importer: Importer,
        dir: TempDir,
        provider: FakeProvider,
        write: Arc<AtomicBool>,
        changes: Arc<AtomicBool>,
    }

    fn app(dir: TempDir, provider: FakeProvider, write: bool, limit: u64) -> App {
        let write = Arc::new(AtomicBool::new(write));
        let changes = Arc::new(AtomicBool::new(false));
        let (switch, changed) = (write.clone(), changes.clone());
        let config = ImporterConfig {
            files_dir: dir.join("files"),
            database_dir: dir.join("databases"),
            provider: Box::new(provider.clone()),
            sync_enabled: Arc::new(|| true),
            write_enabled: Arc::new(move || switch.load(Ordering::SeqCst)),
            zone_offset: Arc::new(|| 3600),
            changed: Arc::new(move || changed.store(true, Ordering::SeqCst)),
            log: Arc::new(|_, _| {}),
        };
        App {
            importer: Importer::with_limit(config, limit).unwrap(),
            dir,
            provider,
            write,
            changes,
        }
    }

    impl App {
        fn receive(&self, last_sync_time: i64, last: bool, rows: &[String]) -> bool {
            let body = chunk_text(last_sync_time, last, &[(STEPS, &format!("[{}]", rows.join(",")))]);
            let parsed = Body::parse(&body).unwrap();
            self.importer.save_chunk(
                &Envelope {
                    sequence: 10001,
                    body,
                    ..Default::default()
                },
                &parsed,
            )
        }
        fn inbox(&self) -> Vec<String> {
            files(&self.dir.join("files").join(Inbox::DIR))
        }
        /// Waits until the worker is done and its state is published.
        fn wait(&self, what: &str, done: impl Fn(&Status) -> bool) -> Status {
            let mut status = Status::default();
            wait_for(what, || {
                status = self.importer.status();
                !status.busy && done(&status)
            });
            status
        }
    }

    #[test]
    fn a_chunk_is_written_and_moves_the_last_sync_time() {
        let app = app(TempDir::new(), FakeProvider::ready(), true, Inbox::LIMIT);
        app.importer.watch_model("SM-R960");
        assert!(app.receive(500, false, &[steps("a", 1, 10)]));
        let status = app.wait("the first chunk", |s| s.stored_rows == 1);
        assert_eq!(status.last_sync_time, 0, "the run is not over");
        assert!(app.receive(600, true, &[steps("a", 1, 10), steps("b", 1, 20)]));
        let status = app.wait("the last chunk", |s| s.last_sync_time == 600);
        assert_eq!((status.received_rows, status.written_rows, status.duplicates), (3, 2, 1));
        assert_eq!((status.stored_rows, status.stored_records, status.pending), (2, 2, 0));
        assert_eq!(status.counts, BTreeMap::from([("StepsRecord".to_owned(), 2)]));
        assert!(status.all_granted() && status.last_chunk_at > 0 && status.last_error.is_none());
        assert_eq!(app.importer.last_sync_time(), 600);
        assert!(app.inbox().is_empty());
        assert!(app.changes.load(Ordering::SeqCst));
        assert!(app
            .provider
            .get()
            .records
            .values()
            .all(|r| r.device == "SM-R960" && r.offset == 3600));
    }

    #[test]
    fn chunks_wait_while_writing_is_off() {
        let app = app(TempDir::new(), FakeProvider::ready(), false, Inbox::LIMIT);
        assert!(app.receive(500, true, &[steps("a", 1, 10)]));
        app.wait("the state", |s| s.pending == 1 && s.provider.needed == 15);
        assert!(app.provider.get().calls.is_empty());
        app.write.store(true, Ordering::SeqCst);
        app.importer.refresh();
        app.wait("the write", |s| s.last_sync_time == 500 && s.pending == 0);
    }

    #[test]
    fn chunks_wait_for_health_connect_and_its_permissions() {
        for status in [
            ProviderStatus::default(),
            ProviderStatus {
                provider: Availability::Available,
                granted: 14,
                needed: 15,
                skin_temperature: false,
            },
        ] {
            let provider = FakeProvider::default();
            provider.get().status = status;
            let app = app(TempDir::new(), provider, true, Inbox::LIMIT);
            assert!(app.receive(500, true, &[steps("a", 1, 10)]));
            app.wait("the state", |s| s.pending == 1 && s.provider == status);
            assert!(!app.importer.status().all_granted());
            app.provider.get().status = FakeProvider::ready().get().status;
            app.importer.refresh();
            app.wait("the write", |s| s.stored_rows == 1);
        }
    }

    #[test]
    fn a_failed_write_keeps_the_chunk_and_the_last_sync_time() {
        let provider = FakeProvider::ready();
        provider.get().fails_from = Some(0);
        let first = app(TempDir::new(), provider.clone(), true, Inbox::LIMIT);
        assert!(first.receive(500, true, &[steps("a", 1, 10)]), "it is saved");
        let status = first.wait("the error", |s| s.last_error.is_some() && s.pending == 1);
        assert_eq!(status.last_error.as_deref(), Some("Health Connect: the service died"));
        assert_eq!(status.last_sync_time, 0);

        // The next start of the process writes it.
        let App { importer, dir, .. } = first;
        drop(importer);
        provider.get().fails_from = None;
        let second = app(dir, provider, true, Inbox::LIMIT);
        let status = second.wait("the write", |s| s.last_sync_time == 500);
        assert_eq!((status.stored_records, status.last_error), (1, None));
    }

    #[test]
    fn a_chunk_that_cannot_be_saved_is_refused() {
        let app = app(TempDir::new(), FakeProvider::ready(), false, 10);
        assert!(!app.receive(500, true, &[steps("a", 1, 10)]));
        assert!(app.importer.status().last_error.unwrap().contains("could not be saved"));
        assert!(app.inbox().is_empty());
    }

    #[test]
    fn a_file_that_is_no_chunk_is_dropped() {
        let dir = TempDir::new();
        let inbox = dir.join("files").join(Inbox::DIR);
        fs::create_dir_all(&inbox).unwrap();
        fs::write(inbox.join("0000000000001-1-last.json"), "cut sho").unwrap();
        fs::write(
            inbox.join("0000000000002-2-last.json"),
            chunk_text(500, true, &[(STEPS, &format!("[{}]", steps("a", 1, 10)))]),
        )
        .unwrap();
        let app = app(dir, FakeProvider::ready(), true, Inbox::LIMIT);
        app.wait("the write", |s| s.last_sync_time == 500 && s.pending == 0);
        assert!(app.inbox().is_empty());
    }

    #[test]
    fn remove_all_forgets_the_rows_and_keeps_the_last_sync_time() {
        let app = app(TempDir::new(), FakeProvider::ready(), true, Inbox::LIMIT);
        app.receive(500, true, &[steps("a", 1, 10)]);
        app.wait("the write", |s| s.stored_rows == 1);
        app.importer.remove_all();
        let status = app.wait("the removal", |s| s.stored_rows == 0);
        assert!(app.provider.get().records.is_empty());
        assert_eq!((status.last_sync_time, status.stored_records), (500, 0));
        // The same rows are written again when they come again.
        app.receive(600, true, &[steps("a", 1, 10)]);
        app.wait("the second write", |s| s.stored_rows == 1);
    }

    #[test]
    fn reads_the_answer_of_the_shell() {
        let status: ProviderStatus =
            serde_json::from_str(r#"{"provider":"update","granted":1,"needed":15,"skinTemperature":true}"#).unwrap();
        assert_eq!(
            status,
            ProviderStatus {
                provider: Availability::Update,
                granted: 1,
                needed: 15,
                skin_temperature: true
            }
        );
        assert_eq!(serde_json::from_str::<ProviderStatus>("{}").unwrap(), ProviderStatus::default());
    }

    /// The real first chunk of the watch. Its rows are private and stay out of the repository, so this runs only
    /// on a machine that has the capture. The counts are those of status/2026-11-29-health-connect-write.md,
    /// for the chunk of 50 minutes later: they may differ by a few rows.
    #[test]
    fn the_real_chunk_of_the_watch() {
        let Some(home) = std::env::var_os("HOME") else { return };
        let capture = Path::new(&home).join("Projects/OpenBridge/captures/2026-11-29_health-sync/health-20261129-175634.jsonl");
        let Ok(lines) = fs::read_to_string(capture) else { return };
        let chunk = lines
            .lines()
            .map(|line| serde_json::from_str::<serde_json::Value>(line).unwrap())
            .filter(|exchange| exchange["direction"] == "in")
            .filter_map(|exchange| {
                use base64::Engine;
                let bytes = base64::engine::general_purpose::STANDARD.decode(exchange["bytes"].as_str()?).ok()?;
                Envelope::decode(&bytes)
            })
            .find(|message| Body::parse(&message.body).is_some_and(|body| body.action() == Some(crate::messages::SYNC_DATA)))
            .expect("the capture holds a chunk");
        let body = Body::parse(&chunk.body).unwrap();
        assert!(body.is_last_chunk());
        assert_eq!(body.tables().map(|(_, rows)| rows.count()).sum::<usize>(), 859);

        let rig = Rig::new();
        let mut writer = rig.writer();
        writer.write(rows::entries(&body)).unwrap();
        let first = mem::take(&mut writer.outcome);
        assert_eq!((first.refused, first.duplicates, first.unsupported), (0, 0, 0));
        assert!((500..=530).contains(&first.rows), "{first:?}");
        assert!((2_600..=2_800).contains(&first.records), "{first:?}");
        assert_eq!(rig.store.counts().unwrap().len(), 15);
        writer.write(rows::entries(&body)).unwrap();
        assert_eq!(writer.outcome.records, 0);
        assert!(writer.outcome.duplicates >= first.rows);
        rig.assert_consistent();
    }
}
