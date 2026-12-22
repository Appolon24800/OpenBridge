//! The chunks received and not written yet: files in the app's folder, so they survive the process.

use std::fs::{self, File};
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::Mutex;

const SUFFIX: &str = ".json";
const TEMPORARY: &str = ".json.tmp";
const LAST_MARK: &str = "-last";

/// A body of a chunk is saved as `<arrival, 13 digits>-<sequence>[-last].json`. The order of the names is the
/// order of arrival, and `-last` marks the chunk that ends its run.
pub struct Inbox {
    dir: PathBuf,
    /// The inbox stays under this size, for a phone that never writes.
    limit: u64,
    /// When the first chunk of the run being received arrived.
    run_start: Mutex<Option<i64>>,
}

impl Inbox {
    pub const DIR: &'static str = "health_inbox";
    pub const LIMIT: u64 = 64 * 1024 * 1024;

    pub fn new(dir: PathBuf, limit: u64) -> Self {
        // What a process that ended during a save left. The watch got no answer for it.
        for path in list(&dir, TEMPORARY) {
            let _ = fs::remove_file(path);
        }
        Self {
            dir,
            limit,
            run_start: Mutex::new(None),
        }
    }

    /// Saves a chunk. It is on the disk when this returns: the watch commits its rows on the answer, and
    /// this phone then holds the only copy. A full inbox refuses the chunk, and the watch keeps its rows.
    ///
    /// `whole` says that the run was asked from time 0. The chunk that ends such a run makes the runs before
    /// it obsolete, because the watch sent its whole window again. A run asked from a later time may hold only
    /// the rows the watch had not committed yet (docs/health/samsung-health-sync.md, section 4.4), so the
    /// chunks before it stay.
    pub fn save(&self, body: &str, sequence: i32, last: bool, whole: bool, now: i64) -> io::Result<()> {
        let mut run_start = self.run_start.lock().unwrap_or_else(|e| e.into_inner());
        let before = run_start.unwrap_or(now);
        let (obsolete, kept): (Vec<_>, Vec<_>) = self.pending().into_iter().partition(|file| last && whole && arrival(file) < before);
        let size: u64 = kept.iter().filter_map(|file| file.metadata().ok()).map(|m| m.len()).sum();
        if size + body.len() as u64 > self.limit {
            return Err(io::Error::other("the inbox is full"));
        }

        fs::create_dir_all(&self.dir)?;
        let mark = if last { LAST_MARK } else { "" };
        let file = self.dir.join(format!("{now:013}-{sequence}{mark}{SUFFIX}"));
        let temporary = file.with_extension("json.tmp");
        let written = write(&temporary, body).and_then(|()| fs::rename(&temporary, &file));
        if let Err(e) = written.and_then(|()| File::open(&self.dir)?.sync_all()) {
            let _ = fs::remove_file(&temporary);
            let _ = fs::remove_file(&file);
            return Err(e);
        }
        for file in obsolete {
            let _ = fs::remove_file(file);
        }
        *run_start = if last { None } else { Some(before) };
        Ok(())
    }

    /// The chunks in their order of arrival.
    pub fn pending(&self) -> Vec<PathBuf> {
        list(&self.dir, SUFFIX)
    }
}

pub fn ends_run(file: &Path) -> bool {
    name(file).contains(LAST_MARK)
}

pub fn name(file: &Path) -> &str {
    file.file_name().and_then(|n| n.to_str()).unwrap_or_default()
}

fn arrival(file: &Path) -> i64 {
    name(file).get(..13).and_then(|time| time.parse().ok()).unwrap_or(0)
}

fn write(path: &Path, body: &str) -> io::Result<()> {
    let mut file = File::create(path)?;
    file.write_all(body.as_bytes())?;
    file.sync_all()
}

fn list(dir: &Path, suffix: &str) -> Vec<PathBuf> {
    let entries = fs::read_dir(dir).into_iter().flatten().flatten();
    let mut files: Vec<PathBuf> = entries.map(|e| e.path()).filter(|p| name(p).ends_with(suffix)).collect();
    files.sort();
    files
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::{files, TempDir};

    #[test]
    fn a_chunk_has_the_file_name_of_the_kotlin_app() {
        let dir = TempDir::new();
        fs::write(dir.join("0000000000001-1.json.tmp"), "[").unwrap();
        let inbox = Inbox::new(dir.to_path_buf(), Inbox::LIMIT);
        inbox.save("[1]", 10001, false, true, 1_800_000_000_000).unwrap();
        inbox.save("[2]", 10002, true, true, 1_800_000_000_001).unwrap();
        assert_eq!(files(&dir), ["1800000000000-10001.json", "1800000000001-10002-last.json"]);
        let pending = inbox.pending();
        assert_eq!(fs::read_to_string(&pending[0]).unwrap(), "[1]");
        assert_eq!((ends_run(&pending[0]), ends_run(&pending[1])), (false, true));
    }

    #[test]
    fn the_end_of_a_whole_run_drops_the_runs_before_it() {
        let dir = TempDir::new();
        let inbox = Inbox::new(dir.to_path_buf(), Inbox::LIMIT);
        inbox.save("[]", 1, true, true, 100).unwrap();
        inbox.save("[]", 2, false, true, 200).unwrap();
        inbox.save("[]", 3, true, true, 300).unwrap();
        assert_eq!(files(&dir), ["0000000000200-2.json", "0000000000300-3-last.json"]);
        // After a restart of the process, everything before a last chunk is another run.
        Inbox::new(dir.to_path_buf(), Inbox::LIMIT).save("[]", 4, true, true, 400).unwrap();
        assert_eq!(files(&dir), ["0000000000400-4-last.json"]);
    }

    #[test]
    fn a_run_of_changes_keeps_the_chunks_before_it() {
        let dir = TempDir::new();
        let inbox = Inbox::new(dir.to_path_buf(), Inbox::LIMIT);
        inbox.save("[]", 1, true, false, 100).unwrap();
        inbox.save("[]", 2, true, false, 200).unwrap();
        assert_eq!(inbox.pending().len(), 2);
    }

    #[test]
    fn a_full_inbox_refuses_a_chunk_and_loses_none() {
        let dir = TempDir::new();
        let inbox = Inbox::new(dir.to_path_buf(), 10);
        inbox.save("[1,2]", 1, true, true, 100).unwrap();
        assert!(inbox.save("[1,2,3]", 2, false, true, 200).is_err());
        assert_eq!(files(&dir), ["0000000000100-1-last.json"]);
        // The end of a whole run takes the place of what it makes obsolete.
        inbox.save("[1,2,3]", 3, true, true, 300).unwrap();
        assert_eq!(files(&dir), ["0000000000300-3-last.json"]);
    }

    #[test]
    fn a_chunk_that_cannot_be_written_is_an_error() {
        let dir = TempDir::new();
        fs::write(dir.join("file"), "").unwrap();
        assert!(Inbox::new(dir.join("file"), Inbox::LIMIT).save("[]", 1, true, true, 1).is_err());
    }
}
