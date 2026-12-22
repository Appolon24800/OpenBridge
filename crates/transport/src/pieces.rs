//! `RootMessage`s to frames and back.
//!
//! A frame body is a `MessagePiece`. OpenBridge sends every message as one piece unless told to split; the
//! watch may split its own.

use std::sync::atomic::{AtomicI32, Ordering};

use prost::encoding::{encode_key, encode_varint, WireType};
use prost::Message;

use crate::digest::digest;
use crate::frame::put_frame;
use crate::proto::{MessagePiece, Request, RootMessage};

/// The most bytes that incomplete messages and assets hold together.
pub const MAX_INCOMPLETE_BYTES: usize = 64 * 1024 * 1024;
/// The most incomplete messages and assets at a time.
pub const MAX_INCOMPLETE: usize = 64;

/// A recoverable problem with what the peer sent, or with a listener. The input is dropped and the link stays.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Problem {
    pub kind: ProblemKind,
    pub message: String,
}

impl Problem {
    pub(crate) fn new(kind: ProblemKind, message: impl Into<String>) -> Self {
        Self {
            kind,
            message: message.into(),
        }
    }
}

impl std::fmt::Display for Problem {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{:?}: {}", self.kind, self.message)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ProblemKind {
    OversizedFrame,
    MalformedPiece,
    /// A new first piece arrived before the message of the same queue was complete.
    IncompleteMessage,
    TooLarge,
    DigestMismatch,
    MalformedMessage,
    Channel,
    Asset,
    ListenerPanic,
}

/// Turns messages into the bytes of their frames, length prefixes included.
pub struct PieceEncoder {
    max_piece: Option<usize>,
    next_queue: AtomicI32,
}

impl PieceEncoder {
    /// `max_piece`: split messages into pieces of at most this many bytes.
    pub fn new(max_piece: Option<usize>) -> Self {
        Self {
            max_piece: max_piece.filter(|n| *n > 0),
            next_queue: AtomicI32::new(1),
        }
    }

    pub fn encode(&self, message: RootMessage) -> Vec<u8> {
        let bytes = encode_root(message);
        let digest = digest(&bytes);
        let mut out = Vec::with_capacity(bytes.len() + 64);
        let mut put = |data: Vec<u8>, this: usize, total: usize, queue_id| {
            let piece = MessagePiece {
                data: Some(data),
                digest: Some(digest.clone()),
                this_piece: Some(this as i32),
                total_pieces: Some(total as i32),
                queue_id,
            };
            put_frame(&mut out, &piece.encode_to_vec());
        };
        match self.max_piece {
            Some(max) if bytes.len() > max => {
                let queue = self.next_queue.fetch_add(1, Ordering::Relaxed);
                let total = bytes.len().div_ceil(max);
                for (i, part) in bytes.chunks(max).enumerate() {
                    put(part.to_vec(), i + 1, total, Some(queue));
                }
            }
            // One piece carries no queue id.
            _ => put(bytes, 1, 1, None),
        }
        out
    }
}

/// The bytes of a message as the Kotlin app sent them. It wrote the priority (13) of a request before the
/// generation (10), and prost sorts the fields by number. The two only occur together in a channel request.
pub(crate) fn encode_root(mut message: RootMessage) -> Vec<u8> {
    let both = |r: &Request| r.priority.is_some() && r.generation.is_some();
    let Some(mut request) = message.channel_request.take_if(|r| both(r)) else {
        return message.encode_to_vec();
    };
    let generation = request.generation.take().unwrap_or_default();
    let mut body = request.encode_to_vec();
    encode_key(10, WireType::Varint, &mut body);
    encode_varint(i64::from(generation) as u64, &mut body);

    let control = message.control_message.take();
    let mut out = message.encode_to_vec();
    encode_key(16, WireType::LengthDelimited, &mut out);
    encode_varint(body.len() as u64, &mut out);
    out.extend_from_slice(&body);
    out.extend(
        RootMessage {
            control_message: control,
            ..Default::default()
        }
        .encode_to_vec(),
    );
    out
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) enum PartKey {
    /// A message, by its queue id.
    Message(Option<i32>),
    /// An asset, by its file name.
    Asset(String),
}

pub(crate) struct Partial {
    key: PartKey,
    pub data: Vec<u8>,
    digest: Option<String>,
    total: i32,
    received: i32,
}

/// The incomplete messages and assets of one connection, oldest first, under one memory limit.
pub struct Assemblies {
    parts: Vec<Partial>,
    bytes: usize,
    max_bytes: usize,
    max_parts: usize,
}

impl Default for Assemblies {
    fn default() -> Self {
        Self::with_limits(MAX_INCOMPLETE_BYTES, MAX_INCOMPLETE)
    }
}

impl Assemblies {
    pub fn with_limits(max_bytes: usize, max_parts: usize) -> Self {
        Self {
            parts: Vec::new(),
            bytes: 0,
            max_bytes,
            max_parts,
        }
    }

    pub fn len(&self) -> usize {
        self.parts.len()
    }

    pub fn is_empty(&self) -> bool {
        self.parts.is_empty()
    }

    pub(crate) fn take(&mut self, key: &PartKey) -> Option<Partial> {
        let at = self.parts.iter().position(|p| p.key == *key)?;
        let part = self.parts.remove(at);
        self.bytes -= part.data.len();
        Some(part)
    }

    /// Adds `data` to the entry of `key`, which it creates if needed. The oldest entries make room. False when
    /// this entry had to go too.
    pub(crate) fn append(&mut self, key: &PartKey, data: &[u8], problems: &mut Vec<Problem>) -> bool {
        if !self.parts.iter().any(|p| p.key == *key) {
            self.parts.push(Partial {
                key: key.clone(),
                data: Vec::new(),
                digest: None,
                total: 0,
                received: 0,
            });
        }
        self.bytes += data.len();
        while self.bytes > self.max_bytes || self.parts.len() > self.max_parts {
            let oldest = self.parts.remove(0);
            self.bytes -= oldest.data.len();
            if oldest.key == *key {
                self.bytes -= data.len();
                return false;
            }
            problems.push(Problem::new(
                ProblemKind::TooLarge,
                format!("Dropped the oldest incomplete {:?}", oldest.key),
            ));
        }
        if let Some(part) = self.parts.iter_mut().find(|p| p.key == *key) {
            part.data.extend_from_slice(data);
        }
        true
    }

    /// Decodes a frame body. `None` when it is malformed or only a part of a message.
    pub fn message(&mut self, frame: &[u8], problems: &mut Vec<Problem>) -> Option<RootMessage> {
        match self.accept(frame, problems) {
            Ok(message) => message,
            Err(problem) => {
                problems.push(problem);
                None
            }
        }
    }

    fn accept(&mut self, frame: &[u8], problems: &mut Vec<Problem>) -> Result<Option<RootMessage>, Problem> {
        let malformed = |text: String| Problem::new(ProblemKind::MalformedPiece, text);
        let piece = MessagePiece::decode(frame).map_err(|e| malformed(format!("Undecodable piece of {} bytes: {e}", frame.len())))?;
        let data = piece.data.ok_or_else(|| malformed("A piece without data".into()))?;
        let total = piece.total_pieces.unwrap_or(1);
        if total <= 1 {
            return decode_root(&data).map(Some);
        }

        let queue = piece.queue_id;
        let key = PartKey::Message(queue);
        let index = piece.this_piece.unwrap_or(0);
        let started = self.parts.iter().find(|p| p.key == key);
        let received = started.map_or(0, |p| p.received);
        let follows = started.is_some_and(|p| p.digest == piece.digest && p.total == total && p.received + 1 == index);
        if index < 1 || index > total {
            self.take(&key);
            return Err(malformed(format!("Piece {index} outside 1 to {total} (queue {queue:?})")));
        }
        if index > 1 && !follows {
            self.take(&key);
            return Err(malformed(format!(
                "Piece {index} of {total} after {received} pieces (queue {queue:?})"
            )));
        }
        if index == 1 && self.take(&key).is_some() {
            problems.push(Problem::new(
                ProblemKind::IncompleteMessage,
                format!("Queue {queue:?} started again after {received} pieces of a message"),
            ));
        }
        if !self.append(&key, &data, problems) {
            return Err(Problem::new(
                ProblemKind::TooLarge,
                format!("The message of queue {queue:?} is too large"),
            ));
        }
        if index < total {
            if let Some(part) = self.parts.iter_mut().find(|p| p.key == key) {
                (part.digest, part.total, part.received) = (piece.digest, total, index);
            }
            return Ok(None);
        }
        let bytes = self.take(&key).map(|p| p.data).unwrap_or_default();
        let actual = digest(&bytes);
        match piece.digest {
            Some(expected) if expected != actual => Err(Problem::new(
                ProblemKind::DigestMismatch,
                format!("The merged pieces have the digest {actual}, not {expected}"),
            )),
            _ => decode_root(&bytes).map(Some),
        }
    }
}

fn decode_root(bytes: &[u8]) -> Result<RootMessage, Problem> {
    RootMessage::decode(bytes).map_err(|e| {
        Problem::new(
            ProblemKind::MalformedMessage,
            format!("Undecodable message of {} bytes: {e}", bytes.len()),
        )
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::frame::frames;
    use crate::proto::Connect;

    fn rpc(path: &str, size: usize, seed: u8) -> RootMessage {
        let data = (0..size).map(|i| (i as u8).wrapping_mul(31).wrapping_add(seed)).collect();
        let request = Request {
            path: Some(path.into()),
            raw_data: Some(data),
            request_id: Some(seed.into()),
            ..Default::default()
        };
        RootMessage {
            rpc_request: Some(request),
            ..Default::default()
        }
    }

    fn split(max: Option<usize>, message: &RootMessage) -> Vec<Vec<u8>> {
        frames(&PieceEncoder::new(max).encode(message.clone()))
            .map(<[u8]>::to_vec)
            .collect()
    }

    fn repiece(frame: &[u8], change: impl FnOnce(&mut MessagePiece)) -> Vec<u8> {
        let mut piece = MessagePiece::decode(frame).unwrap();
        change(&mut piece);
        piece.encode_to_vec()
    }

    #[test]
    fn a_message_is_one_piece_without_a_queue_id() {
        let message = RootMessage {
            connect: Some(Connect {
                id: Some("n".into()),
                ..Default::default()
            }),
            ..Default::default()
        };
        let frames = split(None, &message);
        assert_eq!(frames.len(), 1);
        let piece = MessagePiece::decode(&frames[0][..]).unwrap();
        assert_eq!((piece.this_piece, piece.total_pieces, piece.queue_id), (Some(1), Some(1), None));
        assert_eq!(piece.digest, Some(digest(&message.encode_to_vec())));
        assert_eq!(RootMessage::decode(&piece.data.unwrap()[..]).unwrap(), message);
    }

    #[test]
    fn the_digest_is_url_safe_base64_without_padding() {
        assert_eq!(digest(b"abc"), "qZk-NkcGgWq6PiVxeFDCbJzQ2J0");
    }

    #[test]
    fn interleaved_queues_come_back_whole() {
        let encoder = PieceEncoder::new(Some(40));
        let (a, b) = (rpc("/a", 300, 1), rpc("/b", 200, 2));
        let (fa, fb) = (encoder.encode(a.clone()), encoder.encode(b.clone()));
        let (fa, fb): (Vec<_>, Vec<_>) = (frames(&fa).collect(), frames(&fb).collect());
        assert!(fa.len() > 5);
        let (mut parts, mut problems, mut out) = (Assemblies::default(), vec![], vec![]);
        for i in 0..fa.len().max(fb.len()) {
            for frame in [fa.get(i), fb.get(i)].into_iter().flatten() {
                out.extend(parts.message(frame, &mut problems));
            }
        }
        assert_eq!(out, [b, a]);
        assert!(problems.is_empty() && parts.is_empty() && parts.bytes == 0);
    }

    #[test]
    fn broken_pieces_are_reported_and_do_not_harm_the_next_message() {
        let (mut parts, mut problems) = (Assemblies::default(), vec![]);
        let mut feed = |frames: &[Vec<u8>]| {
            problems.clear();
            let last = frames.iter().map(|f| parts.message(f, &mut problems)).last().flatten();
            (last, problems.iter().map(|p| p.kind).collect::<Vec<_>>())
        };
        use ProblemKind::*;
        assert_eq!(feed(&split(Some(40), &rpc("/x", 100, 3))[1..2]), (None, vec![MalformedPiece]));
        assert_eq!(feed(&[vec![]]), (None, vec![MalformedPiece]));
        assert_eq!(feed(&[vec![0x0a, 0x10, 1]]), (None, vec![MalformedPiece]));

        let mut tampered = split(Some(40), &rpc("/y", 200, 4));
        tampered[1] = repiece(&tampered[1], |p| p.data = p.data.as_ref().map(|d| vec![0x55; d.len()]));
        assert_eq!(feed(&tampered), (None, vec![DigestMismatch]));

        // A message that starts again on a queue replaces the incomplete one.
        let mut restarted = split(Some(40), &rpc("/old", 200, 5))[..1].to_vec();
        restarted.extend(split(Some(40), &rpc("/new", 100, 6)));
        assert_eq!(feed(&restarted), (Some(rpc("/new", 100, 6)), vec![IncompleteMessage]));

        // A piece number outside the message ends that message.
        let mut outside = split(Some(40), &rpc("/z", 200, 7));
        outside[1] = repiece(&outside[1], |p| p.this_piece = Some(99));
        assert_eq!(feed(&outside[..3]), (None, vec![MalformedPiece, MalformedPiece]));

        assert_eq!(feed(&split(Some(40), &rpc("/ok", 120, 8))), (Some(rpc("/ok", 120, 8)), vec![]));
        assert!(parts.is_empty());
    }

    #[test]
    fn a_piece_without_numbers_is_a_whole_message() {
        let message = rpc("/lenient", 3, 1);
        let piece = MessagePiece {
            data: Some(message.encode_to_vec()),
            ..Default::default()
        };
        assert_eq!(Assemblies::default().message(&piece.encode_to_vec(), &mut vec![]), Some(message));
    }

    #[test]
    fn incomplete_parts_share_one_budget_and_the_oldest_goes_first() {
        let first_piece = |queue, size: usize| {
            MessagePiece {
                data: Some(vec![0; size]),
                digest: Some("d".into()),
                this_piece: Some(1),
                total_pieces: Some(9),
                queue_id: Some(queue),
            }
            .encode_to_vec()
        };
        let (mut parts, mut problems) = (Assemblies::with_limits(100, 3), vec![]);
        parts.message(&first_piece(1, 60), &mut problems);
        assert!(parts.append(&PartKey::Asset("f".into()), &[0; 30], &mut problems));
        assert!(problems.is_empty());
        // Too many bytes: the message goes, the younger asset stays.
        parts.message(&first_piece(2, 20), &mut problems);
        assert_eq!(problems.iter().map(|p| p.kind).collect::<Vec<_>>(), [ProblemKind::TooLarge]);
        assert_eq!((parts.len(), parts.bytes), (2, 50));
        // Too many entries.
        parts.message(&first_piece(3, 1), &mut problems);
        parts.message(&first_piece(4, 1), &mut problems);
        assert_eq!((parts.len(), parts.bytes), (3, 22));
        // Larger than the whole budget: nothing is left of it.
        problems.clear();
        parts.message(&first_piece(5, 101), &mut problems);
        assert_eq!(problems.last().unwrap().kind, ProblemKind::TooLarge);
        assert_eq!((parts.len(), parts.bytes), (0, 0));
    }

    #[test]
    fn a_channel_request_has_the_priority_before_the_generation() {
        let request = Request {
            path: Some(String::new()),
            priority: Some(1),
            generation: Some(0),
            ..Default::default()
        };
        let message = RootMessage {
            channel_request: Some(request),
            ..Default::default()
        };
        let bytes = encode_root(message.clone());
        assert_eq!(bytes, [0x82, 1, 6, 0x32, 0, 0x68, 1, 0x50, 0]);
        assert_eq!(RootMessage::decode(&bytes[..]).unwrap(), message);
    }
}
