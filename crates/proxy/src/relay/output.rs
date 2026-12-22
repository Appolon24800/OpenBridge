//! The frames that wait for the Bluetooth writer, in two lanes.
//!
//! Bluetooth is slower than the servers, so a download keeps its lane full. DNS answers, acks and
//! pings go in the other lane and do not wait behind it. The limits are small for the same reason:
//! what is queued here is delay on the watch.

use std::collections::VecDeque;
use std::sync::{Condvar, Mutex, MutexGuard, PoisonError};

use crate::protocol::Message;

/// A lane above this takes nothing more from the servers. It is about half a second of Bluetooth.
pub const LANE_LIMIT: usize = 128 * 1024;

/// Above this in both lanes, the watch's own frames wait too. Only a watch that sends a lot and reads
/// nothing gets here, because answers to its frames are queued whatever [`LANE_LIMIT`] says.
const TOTAL_LIMIT: usize = 1024 * 1024;

/// What one Bluetooth write takes from each lane, plus at most the rest of one frame.
const BATCH: usize = 16 * 1024;

#[derive(Default)]
pub struct Output {
    lanes: Mutex<Lanes>,
    changed: Condvar,
}

#[derive(Default)]
struct Lanes {
    /// Everything except the content of TCP streams and probes.
    urgent: Lane,
    /// TCP_WRITE and PULL_DATA. TCP_CLOSE is here too, because it must follow the last write.
    bulk: Lane,
    /// The session's loop stopped reading something for want of room.
    waiting: bool,
    closed: bool,
}

#[derive(Default)]
struct Lane {
    frames: VecDeque<Vec<u8>>,
    bytes: usize,
}

/// Which sources may add frames.
pub struct Room {
    pub tcp: bool,
    pub udp: bool,
    pub watch: bool,
}

impl Output {
    fn lanes(&self) -> MutexGuard<'_, Lanes> {
        self.lanes.lock().unwrap_or_else(PoisonError::into_inner)
    }

    pub fn push(&self, message: &Message) {
        let frame = message.encode();
        let mut lanes = self.lanes();
        if lanes.closed {
            return;
        }
        let lane = match message {
            Message::TcpWrite { .. } | Message::TcpClose { .. } | Message::PullData { .. } => &mut lanes.bulk,
            _ => &mut lanes.urgent,
        };
        lane.bytes += frame.len();
        lane.frames.push_back(frame);
        self.changed.notify_one();
    }

    /// Asks for room. After a `false`, [`next_batch`](Self::next_batch) says when to ask again.
    pub fn room(&self) -> Room {
        let mut lanes = self.lanes();
        let (tcp, udp) = (lanes.bulk.bytes < LANE_LIMIT, lanes.urgent.bytes < LANE_LIMIT);
        lanes.waiting = !(tcp && udp);
        Room {
            tcp,
            udp,
            watch: lanes.bulk.bytes + lanes.urgent.bytes < TOTAL_LIMIT,
        }
    }

    /// Drops what waits for a stream. The watch reused its id, and would take it for the new stream's.
    pub fn forget(&self, stream: u32) {
        let id = stream.to_be_bytes();
        let bulk = &mut self.lanes().bulk;
        bulk.frames.retain(|frame| !(matches!(frame[0], 0x02 | 0x03) && frame[1..5] == id));
        bulk.bytes = bulk.frames.iter().map(Vec::len).sum();
    }

    /// Waits for frames and moves some into `batch`. Returns whether the loop waits for the room this
    /// made, or `None` once closed.
    pub fn next_batch(&self, batch: &mut Vec<u8>) -> Option<bool> {
        batch.clear();
        let mut lanes = self
            .changed
            .wait_while(self.lanes(), |l| {
                !l.closed && l.urgent.frames.is_empty() && l.bulk.frames.is_empty()
            })
            .unwrap_or_else(PoisonError::into_inner);
        if lanes.closed {
            return None;
        }
        lanes.urgent.take(batch);
        lanes.bulk.take(batch);
        // Half empty, so that the loop wakes for several reads at a time.
        let wake = lanes.waiting && lanes.urgent.bytes.max(lanes.bulk.bytes) <= LANE_LIMIT / 2;
        lanes.waiting &= !wake;
        Some(wake)
    }

    pub fn close(&self) {
        let mut lanes = self.lanes();
        *lanes = Lanes {
            closed: true,
            ..Lanes::default()
        };
        self.changed.notify_all();
    }
}

impl Lane {
    fn take(&mut self, batch: &mut Vec<u8>) {
        let start = batch.len();
        while batch.len() - start < BATCH {
            let Some(frame) = self.frames.pop_front() else { break };
            self.bytes -= frame.len();
            batch.extend_from_slice(&frame);
        }
    }
}
