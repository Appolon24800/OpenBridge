//! A view of every frame, for the log and for the CSV dumps that `tools/datalayer_trace.py` reads.

use std::fmt::Write as _;
use std::fs::File;
use std::io::{self, Write as _};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

use prost::Message;

use crate::lock;
use crate::proto::{MessagePiece, RootMessage};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Direction {
    /// This phone sent it.
    Tx,
    Rx,
}

impl std::fmt::Display for Direction {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(if *self == Direction::Tx { "TX" } else { "RX" })
    }
}

/// One frame. `payload` is the body after the length prefix, one encoded `MessagePiece`. It is empty for a
/// frame that was too large and was skipped.
#[derive(Clone, Copy, Debug)]
pub struct FrameEvent<'a> {
    pub session: u32,
    /// Counts the frames of a session in both directions, from 1.
    pub seq: u64,
    pub direction: Direction,
    pub time_millis: u64,
    pub length: u32,
    pub payload: &'a [u8],
    pub skipped: bool,
}

impl FrameEvent<'_> {
    /// `seq,dir,len,hex`
    pub fn csv_line(&self) -> String {
        format!("{},{},{},{}", self.seq, self.direction, self.length, hex(self.payload))
    }

    /// The first line of the log: `<iso time> [s1 #0004] RX len=118 hex=0a53...`.
    pub fn header_line(&self, max_hex_bytes: usize) -> String {
        let shown = &self.payload[..self.payload.len().min(max_hex_bytes)];
        let more = if shown.len() < self.payload.len() { "..." } else { "" };
        let [year, month, day, hour, minute, second] = utc(self.time_millis);
        format!(
            "{year:04}-{month:02}-{day:02}T{hour:02}:{minute:02}:{second:02}.{:03}Z [s{} #{:04}] {} len={} hex={}{more}",
            self.time_millis % 1000,
            self.session,
            self.seq,
            self.direction,
            self.length,
            hex(shown),
        )
    }

    /// A part of a larger message.
    pub fn is_bulk(&self) -> bool {
        self.length > 2_000
    }

    /// What the frame is, without what it says: no text of a notification, no health record, no account.
    pub fn summary(&self) -> String {
        if self.skipped {
            return format!("skipped a frame of {} bytes", self.length);
        }
        let piece = match MessagePiece::decode(self.payload) {
            Ok(piece) => piece,
            Err(e) => return format!("not a piece ({e}), {} bytes", self.length),
        };
        let data = piece.data.unwrap_or_default();
        match (piece.this_piece.unwrap_or(1), piece.total_pieces.unwrap_or(1)) {
            (_, ..=1) => match RootMessage::decode(&data[..]) {
                Ok(root) => summarize(&root),
                Err(e) => format!("not a message ({e}), {} bytes", data.len()),
            },
            (this, total) => format!("piece {this}/{total}, {} bytes", data.len()),
        }
    }

    /// The decoded frame, cut at about `max` bytes.
    pub fn describe(&self, max: usize) -> String {
        if self.skipped {
            return "(a frame that was too large and was skipped)".into();
        }
        let piece = match MessagePiece::decode(self.payload) {
            Ok(piece) => piece,
            Err(e) => return format!("not a piece ({e})"),
        };
        let (this, total) = (piece.this_piece.unwrap_or(1), piece.total_pieces.unwrap_or(1));
        let data = piece.data.unwrap_or_default();
        let mut out = Capped {
            text: format!("piece {this}/{total}, {} bytes", data.len()),
            max,
        };
        if total <= 1 {
            // An error here only means that the text reached its limit.
            let _ = match RootMessage::decode(&data[..]) {
                Ok(root) => describe_root(&mut out, &root),
                Err(e) => write!(out, " > not a message ({e})"),
            };
        }
        out.text
    }
}

fn summarize(root: &RootMessage) -> String {
    let size = |data: &Option<Vec<u8>>| data.as_ref().map_or(0, Vec::len);
    if let Some(connect) = &root.connect {
        format!("connect {connect:?}")
    } else if let Some(sync) = &root.sync_start {
        let table: Vec<_> = sync.sync_table.iter().map(|e| format!("{}={}", e.key(), e.value())).collect();
        format!("sync_start v{} [{}]", sync.version(), table.join(" "))
    } else if let Some(item) = &root.set_data_item {
        let deleted = if item.deleted() { ", deleted" } else { "" };
        let (uri, app, seq) = (item.uri(), item.package_name(), item.seq_id());
        format!(
            "item {uri} of {app}, seq {seq}, {} B, {} asset(s){deleted}",
            size(&item.data),
            item.assets.len()
        )
    } else if let Some(rpc) = &root.rpc_request {
        let (id, generation, app, path) = (rpc.request_id(), rpc.generation(), rpc.package_name(), rpc.path());
        let target = rpc.target_node_id();
        format!("rpc #{id} gen {generation} {path} of {app} to {target}, {} B", size(&rpc.raw_data))
    } else if let Some(request) = &root.channel_request {
        let id = request.request_id();
        match &request.request {
            Some(channel) => match (&channel.channel_control_request, &channel.channel_data_request) {
                (Some(control), _) => format!("channel #{id} {control:?}"),
                (_, Some(data)) => format!("channel #{id} data {:?}, {} B", data.header, size(&data.payload)),
                _ => format!("channel #{id} ack"),
            },
            None => format!("channel #{id} empty"),
        }
    } else if let Some(control) = &root.control_message {
        let accounts = control.account_match.as_ref();
        let operation = accounts.and_then(|a| a.operation);
        format!("control type {:?}, operation {operation:?}", control.r#type)
    } else if let Some(piece) = &root.file_piece {
        let last = if piece.final_piece() { ", last" } else { "" };
        format!("file {} {} B{last}", piece.file_name(), size(&piece.piece))
    } else if let Some(asset) = &root.set_asset {
        format!("asset {}", asset.digest())
    } else if let Some(asset) = &root.ack_asset {
        format!("asset ack {}", asset.digest())
    } else if let Some(fetch) = &root.fetch_asset {
        format!("asset wanted {}", fetch.asset_name())
    } else if root.heartbeat.is_some() {
        "heartbeat".into()
    } else {
        "a message without a known field".into()
    }
}

/// "2026-12-22T20:15:03.120Z".
pub fn timestamp(millis: u64) -> String {
    let [year, month, day, hour, minute, second] = utc(millis);
    format!(
        "{year:04}-{month:02}-{day:02}T{hour:02}:{minute:02}:{second:02}.{:03}Z",
        millis % 1000
    )
}

fn describe_root(out: &mut Capped, root: &RootMessage) -> std::fmt::Result {
    macro_rules! fields {
        ($($name:ident),*) => {
            $(if let Some(value) = &root.$name { write!(out, " > {}={value:?}", stringify!($name))?; })*
        };
    }
    fields!(
        set_asset,
        ack_asset,
        fetch_asset,
        connect,
        sync_start,
        set_data_item,
        rpc_request,
        heartbeat,
        file_piece,
        has_asset,
        channel_request,
        control_message
    );
    Ok(())
}

/// Text that stops the formatter at its limit, so a large payload is not printed only to be cut.
struct Capped {
    text: String,
    max: usize,
}

impl std::fmt::Write for Capped {
    fn write_str(&mut self, s: &str) -> std::fmt::Result {
        self.text.push_str(s);
        if self.text.len() < self.max {
            Ok(())
        } else {
            Err(std::fmt::Error)
        }
    }
}

fn hex(bytes: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        out.push(DIGITS[usize::from(b >> 4)].into());
        out.push(DIGITS[usize::from(b & 15)].into());
    }
    out
}

/// Year, month, day, hour, minute, second in UTC.
fn utc(millis: u64) -> [u64; 6] {
    let seconds = millis / 1000;
    // Howard Hinnant's civil_from_days, for days after 1970.
    let z = seconds / 86_400 + 719_468;
    let (era, doe) = (z / 146_097, z % 146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = yoe + era * 400 + u64::from(month <= 2);
    [
        year,
        month,
        doy - (153 * mp + 2) / 5 + 1,
        seconds / 3600 % 24,
        seconds / 60 % 60,
        seconds % 60,
    ]
}

/// Hears every frame, on the reader or the writer thread of the connection. It must be quick.
pub type FrameListener = Arc<dyn Fn(&FrameEvent) + Send + Sync>;

/// The frame listeners of a session. Without one, a frame costs one atomic load and a counter.
#[derive(Default)]
pub struct Taps {
    active: AtomicBool,
    listeners: Mutex<Vec<(u64, FrameListener)>>,
    next: AtomicU64,
}

impl Taps {
    /// Returns the number that [`Taps::remove`] takes.
    pub fn add(&self, listener: FrameListener) -> u64 {
        let id = self.next.fetch_add(1, Ordering::Relaxed);
        let mut listeners = lock(&self.listeners);
        listeners.push((id, listener));
        self.active.store(true, Ordering::Release);
        id
    }

    pub fn remove(&self, id: u64) {
        let mut listeners = lock(&self.listeners);
        listeners.retain(|(i, _)| *i != id);
        self.active.store(!listeners.is_empty(), Ordering::Release);
    }
}

/// The taps, as one connection reports to them.
pub struct LinkTap {
    taps: Arc<Taps>,
    session: u32,
    seq: AtomicU64,
}

impl LinkTap {
    pub fn new(taps: Arc<Taps>, session: u32) -> Self {
        Self {
            taps,
            session,
            seq: AtomicU64::new(0),
        }
    }

    pub(crate) fn frame(&self, direction: Direction, payload: &[u8]) {
        self.report(direction, payload.len() as u32, payload, false);
    }

    pub(crate) fn skipped(&self, length: u32) {
        self.report(Direction::Rx, length, &[], true);
    }

    fn report(&self, direction: Direction, length: u32, payload: &[u8], skipped: bool) {
        // Counted even when nobody listens: a dump that starts late shows how much it missed.
        let seq = self.seq.fetch_add(1, Ordering::Relaxed) + 1;
        if !self.taps.active.load(Ordering::Acquire) {
            return;
        }
        let time_millis = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as u64);
        let event = FrameEvent {
            session: self.session,
            seq,
            direction,
            time_millis,
            length,
            payload,
            skipped,
        };
        let listeners: Vec<_> = lock(&self.taps.listeners).iter().map(|(_, l)| l.clone()).collect();
        for listener in listeners {
            // A log must never break the link.
            let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| listener(&event)));
        }
    }
}

/// Writes one file per session: `<dir>/<yyyyMMdd-HHmmss>_<label>_s<NN>.frames.csv`, in UTC, with the
/// columns `seq,dir,len,hex`.
pub struct CsvDump {
    dir: PathBuf,
    label: String,
    current: Mutex<Option<(u32, PathBuf, File)>>,
}

impl CsvDump {
    pub fn new(dir: impl Into<PathBuf>, label: impl Into<String>) -> Self {
        Self {
            dir: dir.into(),
            label: label.into(),
            current: Mutex::new(None),
        }
    }

    /// The file being written.
    pub fn current_file(&self) -> Option<PathBuf> {
        lock(&self.current).as_ref().map(|(_, path, _)| path.clone())
    }

    /// Ends the current file. The next frame starts a new one.
    pub fn close(&self) {
        *lock(&self.current) = None;
    }

    pub fn write(&self, event: &FrameEvent) -> io::Result<()> {
        let mut current = lock(&self.current);
        if current.as_ref().is_none_or(|(session, ..)| *session != event.session) {
            *current = None;
            let (path, file) = self.create(event)?;
            *current = Some((event.session, path, file));
        }
        let Some((_, _, file)) = current.as_mut() else { return Ok(()) };
        let result = file.write_all((event.csv_line() + "\n").as_bytes());
        if result.is_err() {
            *current = None;
        }
        result
    }

    fn create(&self, event: &FrameEvent) -> io::Result<(PathBuf, File)> {
        std::fs::create_dir_all(&self.dir)?;
        let [year, month, day, hour, minute, second] = utc(event.time_millis);
        let name = format!(
            "{year:04}{month:02}{day:02}-{hour:02}{minute:02}{second:02}_{}_s{:02}.frames.csv",
            self.label, event.session
        );
        let path = Path::new(&self.dir).join(name);
        let mut file = File::create(&path)?;
        file.write_all(b"seq,dir,len,hex\n")?;
        Ok((path, file))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pieces::PieceEncoder;
    use crate::proto::Request;

    fn event(session: u32, seq: u64, direction: Direction, payload: &[u8]) -> FrameEvent<'_> {
        let length = payload.len() as u32;
        FrameEvent {
            session,
            seq,
            direction,
            time_millis: 1_764_369_377_042,
            length,
            payload,
            skipped: false,
        }
    }

    #[test]
    fn dates_are_utc() {
        assert_eq!(utc(0), [1970, 1, 1, 0, 0, 0]);
        assert_eq!(utc(951_782_399_000), [2000, 2, 28, 23, 59, 59]);
        assert_eq!(utc(951_782_400_000), [2000, 2, 29, 0, 0, 0]);
        assert_eq!(utc(1_798_675_200_000), [2026, 12, 31, 0, 0, 0]);
    }

    #[test]
    fn a_dump_has_one_file_per_session() {
        let dir = std::env::temp_dir().join(format!("openbridge-dump-{}", std::process::id()));
        let dump = CsvDump::new(&dir, "dev");
        dump.write(&event(1, 1, Direction::Tx, &[0x0a, 0x7f])).unwrap();
        dump.write(&event(1, 2, Direction::Rx, &[0xff])).unwrap();
        let first = dump.current_file().unwrap();
        dump.write(&event(2, 1, Direction::Tx, &[])).unwrap();
        let second = dump.current_file().unwrap();
        dump.close();
        let texts = [&first, &second].map(|p| std::fs::read_to_string(p).unwrap());
        std::fs::remove_dir_all(&dir).unwrap();
        assert_eq!(first.file_name().unwrap(), "20251128-223617_dev_s01.frames.csv");
        assert!(second.ends_with("20251128-223617_dev_s02.frames.csv"));
        assert_eq!(texts, ["seq,dir,len,hex\n1,TX,2,0a7f\n2,RX,1,ff\n", "seq,dir,len,hex\n1,TX,0,\n"]);
    }

    #[test]
    fn the_log_lines_name_the_frame() {
        let request = Request {
            path: Some("/ping".into()),
            raw_data: Some(vec![1; 100_000]),
            ..Default::default()
        };
        let bytes = PieceEncoder::new(None).encode(RootMessage {
            rpc_request: Some(request),
            ..Default::default()
        });
        let event = event(3, 4, Direction::Rx, &bytes[4..]);
        let header = event.header_line(2);
        assert!(header.starts_with("2025-11-28T22:36:17.042Z [s3 #0004] RX len="), "{header}");
        assert!(header.ends_with("..."), "{header}");
        let text = event.describe(300);
        assert!(text.contains("rpc_request=Request") && text.contains("/ping"), "{text}");
        assert!(text.len() < 400);
    }
}
