//! The Flow15 wire format: one opcode byte, then big-endian fields. There is no outer length and no
//! marker to resynchronise on. Layouts: docs/tethering/dossier.md, section 2.3.

use std::fmt;
use std::net::{Ipv4Addr, SocketAddrV4};

/// The stock phone's receive buffer.
pub const MAX_FRAME: usize = 65_567;

/// The version in the stock phone's HANDSHAKE_ACK.
const VERSION: u32 = 5;

/// The phone's default network, as the watch is told.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct NetworkState {
    /// -1 none, 0 cellular, 1 Wi-Fi, 2 Bluetooth, 3 Ethernet, 4 VPN, 5 Wi-Fi Aware, 6 LoWPAN.
    pub network_type: i32,
    pub metered: bool,
}

/// Every message of the protocol. W is the watch, P the phone.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Message {
    /// 0x01, W to P. The meaning of `x` is unknown.
    TcpOpen { stream: u32, dst: SocketAddrV4, x: u16 },
    /// 0x02, both ways.
    TcpClose { stream: u32 },
    /// 0x03, both ways.
    TcpWrite { stream: u32, payload: Vec<u8> },
    /// 0x04, both ways: the destination from the watch, the source from the phone.
    Udp { addr: SocketAddrV4, payload: Vec<u8> },
    /// 0x05, both ways. The phone echoes it.
    Ping { nonce: u32 },
    /// 0x06. The stock phone sends it after each TCP_WRITE it took.
    Ack { stream: u32 },
    /// 0x07, P to W.
    UdpFailure { addr: SocketAddrV4, payload: Vec<u8> },
    /// 0x08, W to P: a downlink speed probe.
    PullRequest { id: u32, bytes: u32 },
    /// 0x09, P to W: zeros.
    PullData { id: u32, data: Vec<u8> },
    /// 0x0A, W to P: the watch app some traffic belongs to. The meaning of `prefix` is unknown.
    PackageName { prefix: u16, package: Vec<u8> },
    /// 0x0B, P to W.
    ActiveNetwork(NetworkState),
    /// 0x0C, W to P: an uplink speed probe.
    PushRequest { id: u32, bytes: u32 },
    /// 0x0D, W to P.
    PushData { id: u32, data: Vec<u8> },
    /// 0x0E, both ways. `src` is the watch's side and `dst` the server in both directions.
    UdpV2 {
        src: SocketAddrV4,
        dst: SocketAddrV4,
        x: u16,
        payload: Vec<u8>,
    },
    /// 0x0F, P to W.
    UdpV2Failure {
        src: SocketAddrV4,
        dst: SocketAddrV4,
        payload: Vec<u8>,
    },
    /// 0x10, W to P. The meaning of its fields is unknown.
    HandshakeStart { a: u32, body: Vec<u8> },
    /// 0x11, P to W.
    HandshakeAck { version: u32, body: Vec<u8> },
    /// 0x12, W to P. The meaning of its fields is unknown.
    HandshakeDone { a: u32, body: Vec<u8> },
}

impl Message {
    /// The stock phone's answer to HANDSHAKE_START.
    pub fn handshake_ack() -> Self {
        Self::HandshakeAck {
            version: VERSION,
            body: Vec::new(),
        }
    }

    /// The bytes on the wire.
    ///
    /// # Panics
    /// When a payload does not fit its 16-bit length.
    pub fn encode(&self) -> Vec<u8> {
        match self {
            Self::TcpOpen { stream, dst, x } => Frame::new(0x01).u32(*stream).addr(dst).u16(*x),
            Self::TcpClose { stream } => Frame::new(0x02).u32(*stream),
            Self::TcpWrite { stream, payload } => Frame::new(0x03).u32(*stream).bytes(payload),
            Self::Udp { addr, payload } => Frame::new(0x04).addr(addr).bytes(payload),
            Self::Ping { nonce } => Frame::new(0x05).u32(*nonce),
            Self::Ack { stream } => Frame::new(0x06).u32(*stream),
            Self::UdpFailure { addr, payload } => Frame::new(0x07).addr(addr).bytes(payload),
            Self::PullRequest { id, bytes } => Frame::new(0x08).u32(*id).u32(*bytes),
            Self::PullData { id, data } => Frame::new(0x09).u32(*id).bytes(data),
            Self::PackageName { prefix, package } => Frame::new(0x0a).u16(*prefix).bytes(package),
            Self::ActiveNetwork(state) => Frame::new(0x0b).u32(state.network_type as u32).u8(state.metered.into()),
            Self::PushRequest { id, bytes } => Frame::new(0x0c).u32(*id).u32(*bytes),
            Self::PushData { id, data } => Frame::new(0x0d).u32(*id).bytes(data),
            Self::UdpV2 { src, dst, x, payload } => Frame::new(0x0e).addr(src).addr(dst).u16(*x).bytes(payload),
            Self::UdpV2Failure { src, dst, payload } => Frame::new(0x0f).addr(src).addr(dst).bytes(payload),
            Self::HandshakeStart { a, body } => Frame::new(0x10).u32(*a).bytes(body),
            Self::HandshakeAck { version, body } => Frame::new(0x11).u32(*version).bytes(body),
            Self::HandshakeDone { a, body } => Frame::new(0x12).u32(*a).bytes(body),
        }
        .0
    }

    /// Reads one frame whose length [`frame_length`] has checked.
    fn decode(frame: &[u8]) -> Self {
        let mut f = Fields(&frame[1..]);
        match frame[0] {
            0x01 => Self::TcpOpen {
                stream: f.u32(),
                dst: f.addr(),
                x: f.u16(),
            },
            0x02 => Self::TcpClose { stream: f.u32() },
            0x03 => Self::TcpWrite {
                stream: f.u32(),
                payload: f.bytes(),
            },
            0x04 => Self::Udp {
                addr: f.addr(),
                payload: f.bytes(),
            },
            0x05 => Self::Ping { nonce: f.u32() },
            0x06 => Self::Ack { stream: f.u32() },
            0x07 => Self::UdpFailure {
                addr: f.addr(),
                payload: f.bytes(),
            },
            0x08 => Self::PullRequest {
                id: f.u32(),
                bytes: f.u32(),
            },
            0x09 => Self::PullData {
                id: f.u32(),
                data: f.bytes(),
            },
            0x0a => Self::PackageName {
                prefix: f.u16(),
                package: f.bytes(),
            },
            0x0b => Self::ActiveNetwork(NetworkState {
                network_type: f.u32() as i32,
                metered: f.u8() != 0,
            }),
            0x0c => Self::PushRequest {
                id: f.u32(),
                bytes: f.u32(),
            },
            0x0d => Self::PushData {
                id: f.u32(),
                data: f.bytes(),
            },
            0x0e => Self::UdpV2 {
                src: f.addr(),
                dst: f.addr(),
                x: f.u16(),
                payload: f.bytes(),
            },
            0x0f => Self::UdpV2Failure {
                src: f.addr(),
                dst: f.addr(),
                payload: f.bytes(),
            },
            0x10 => Self::HandshakeStart {
                a: f.u32(),
                body: f.bytes(),
            },
            0x11 => Self::HandshakeAck {
                version: f.u32(),
                body: f.bytes(),
            },
            0x12 => Self::HandshakeDone {
                a: f.u32(),
                body: f.bytes(),
            },
            opcode => unreachable!("frame_length refuses opcode {opcode:#04x}"),
        }
    }
}

/// The length of the frame that starts `data`, or `None` when more bytes are needed to know it.
fn frame_length(data: &[u8]) -> Result<Option<usize>, ProtocolError> {
    let Some(&opcode) = data.first() else { return Ok(None) };
    // The fixed part, and whether it ends in the 16-bit length of a payload.
    let (header, has_payload) = match opcode {
        0x01 => (13, false),
        0x02 | 0x05 | 0x06 => (5, false),
        0x03 | 0x09 | 0x0d | 0x10..=0x12 => (7, true),
        0x04 | 0x07 => (9, true),
        0x08 | 0x0c => (9, false),
        0x0a => (5, true),
        0x0b => (6, false),
        0x0e => (17, true),
        0x0f => (15, true),
        _ => return Err(ProtocolError::UnknownOpcode(opcode)),
    };
    if !has_payload {
        return Ok(Some(header));
    }
    Ok(data
        .get(header - 2..header)
        .map(|len| header + usize::from(u16::from_be_bytes([len[0], len[1]]))))
}

/// Why a link must be closed. The stock phone drops it too.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ProtocolError {
    UnknownOpcode(u8),
    Oversized(usize),
}

impl fmt::Display for ProtocolError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::UnknownOpcode(opcode) => write!(f, "unknown opcode {opcode:#04x}"),
            Self::Oversized(length) => write!(f, "a frame of {length} bytes is over the limit"),
        }
    }
}

impl std::error::Error for ProtocolError {}

/// Incremental decoder for one direction of one link.
pub struct Decoder {
    buffer: Vec<u8>,
    max_frame: usize,
    failed: Option<ProtocolError>,
}

impl Default for Decoder {
    fn default() -> Self {
        Self::with_max_frame(MAX_FRAME)
    }
}

impl Decoder {
    pub fn new() -> Self {
        Self::default()
    }

    fn with_max_frame(max_frame: usize) -> Self {
        Self {
            buffer: Vec::new(),
            max_frame,
            failed: None,
        }
    }

    /// Takes the next bytes and appends the messages they complete to `out`. After an error every
    /// call returns it again, because nothing marks where the next frame starts.
    pub fn feed(&mut self, bytes: &[u8], out: &mut Vec<Message>) -> Result<(), ProtocolError> {
        if let Some(error) = &self.failed {
            return Err(error.clone());
        }
        self.buffer.extend_from_slice(bytes);
        let mut start = 0;
        let result = loop {
            let rest = &self.buffer[start..];
            match frame_length(rest) {
                Err(error) => break Err(error),
                Ok(Some(length)) if length > self.max_frame => break Err(ProtocolError::Oversized(length)),
                Ok(Some(length)) if length <= rest.len() => {
                    out.push(Message::decode(&rest[..length]));
                    start += length;
                }
                Ok(_) => break Ok(()),
            }
        };
        self.buffer.drain(..start);
        self.failed = result.clone().err();
        result
    }
}

/// A frame being written.
struct Frame(Vec<u8>);

impl Frame {
    fn new(opcode: u8) -> Self {
        Self(vec![opcode])
    }
    fn u8(mut self, value: u8) -> Self {
        self.0.push(value);
        self
    }
    fn u16(mut self, value: u16) -> Self {
        self.0.extend(value.to_be_bytes());
        self
    }
    fn u32(mut self, value: u32) -> Self {
        self.0.extend(value.to_be_bytes());
        self
    }
    fn addr(mut self, addr: &SocketAddrV4) -> Self {
        self.0.extend(addr.ip().octets());
        self.u16(addr.port())
    }
    /// A 16-bit length, then the bytes.
    fn bytes(self, bytes: &[u8]) -> Self {
        let length = u16::try_from(bytes.len()).expect("a Flow15 payload has at most 65535 bytes");
        let mut frame = self.u16(length);
        frame.0.extend_from_slice(bytes);
        frame
    }
}

/// The fields of a complete frame.
struct Fields<'a>(&'a [u8]);

impl Fields<'_> {
    fn take<const N: usize>(&mut self) -> [u8; N] {
        let (head, rest) = self.0.split_first_chunk().expect("frame_length checked the length");
        self.0 = rest;
        *head
    }
    fn u8(&mut self) -> u8 {
        self.take::<1>()[0]
    }
    fn u16(&mut self) -> u16 {
        u16::from_be_bytes(self.take())
    }
    fn u32(&mut self) -> u32 {
        u32::from_be_bytes(self.take())
    }
    fn addr(&mut self) -> SocketAddrV4 {
        SocketAddrV4::new(Ipv4Addr::from(self.take::<4>()), self.u16())
    }
    fn bytes(&mut self) -> Vec<u8> {
        let length = usize::from(self.u16());
        self.0[..length].to_vec()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    use std::process::{Command, Stdio};

    /// Each message with its bytes, built by hand from the dossier (as in tools/test_flow15_decode.py).
    fn vectors() -> Vec<(Message, &'static str)> {
        let addr = |text: &str| text.parse::<SocketAddrV4>().unwrap();
        let network = |network_type, metered| Message::ActiveNetwork(NetworkState { network_type, metered });
        let (dns, watch, one) = (addr("8.8.8.8:53"), addr("192.168.1.2:50001"), addr("1.1.1.1:53"));
        vec![
            (
                Message::TcpOpen {
                    stream: 7,
                    dst: addr("93.184.216.34:443"),
                    x: 0x42,
                },
                "01000000075db8d82201bb0042",
            ),
            (Message::TcpClose { stream: 7 }, "0200000007"),
            (
                Message::TcpWrite {
                    stream: 7,
                    payload: b"hello".into(),
                },
                "0300000007000568656c6c6f",
            ),
            (
                Message::Udp {
                    addr: dns,
                    payload: vec![0xab, 0xcd, 0xef],
                },
                "040808080800350003abcdef",
            ),
            (Message::Ping { nonce: 0xdead_beef }, "05deadbeef"),
            (Message::Ack { stream: 7 }, "0600000007"),
            (
                Message::UdpFailure {
                    addr: dns,
                    payload: vec![0],
                },
                "07080808080035000100",
            ),
            (Message::PullRequest { id: 1, bytes: 0x10_0000 }, "080000000100100000"),
            (Message::PullData { id: 1, data: vec![0; 4] }, "0900000001000400000000"),
            (
                Message::PackageName {
                    prefix: 0x1234,
                    package: b"com.example".into(),
                },
                "0a1234000b636f6d2e6578616d706c65",
            ),
            (network(1, false), "0b0000000100"),
            (network(-1, true), "0bffffffff01"),
            (Message::PushRequest { id: 2, bytes: 0x2000 }, "0c0000000200002000"),
            (
                Message::PushData {
                    id: 2,
                    data: vec![0xaa, 0xaa],
                },
                "0d000000020002aaaa",
            ),
            (
                Message::UdpV2 {
                    src: watch,
                    dst: one,
                    x: 9,
                    payload: vec![0xbe, 0xef],
                },
                "0ec0a80102c35101010101003500090002beef",
            ),
            (
                Message::UdpV2Failure {
                    src: watch,
                    dst: one,
                    payload: vec![0xbe, 0xef],
                },
                "0fc0a80102c3510101010100350002beef",
            ),
            (Message::HandshakeStart { a: 1, body: vec![1, 2, 3] }, "10000000010003010203"),
            (Message::handshake_ack(), "11000000050000"),
            (Message::HandshakeDone { a: 2, body: vec![0xff] }, "12000000020001ff"),
        ]
    }

    fn hex(bytes: &[u8]) -> String {
        bytes.iter().map(|b| format!("{b:02x}")).collect()
    }

    fn stream() -> Vec<u8> {
        vectors().iter().flat_map(|(message, _)| message.encode()).collect()
    }

    fn messages() -> Vec<Message> {
        vectors().into_iter().map(|(message, _)| message).collect()
    }

    #[test]
    fn every_message_has_the_documented_bytes() {
        for (message, bytes) in vectors() {
            assert_eq!(hex(&message.encode()), bytes, "{message:?}");
        }
        let mut opcodes: Vec<u8> = messages().iter().map(|message| message.encode()[0]).collect();
        opcodes.dedup();
        assert_eq!(opcodes, (0x01..=0x12).collect::<Vec<u8>>());
    }

    #[test]
    fn a_stream_decodes_whatever_its_pieces() {
        let bytes = stream();
        for size in [1, 2, 7, bytes.len()] {
            let mut decoder = Decoder::new();
            let mut decoded = Vec::new();
            for piece in bytes.chunks(size) {
                decoder.feed(piece, &mut decoded).unwrap();
            }
            assert_eq!(decoded, messages(), "pieces of {size}");
            assert!(decoder.buffer.is_empty());
        }
    }

    #[test]
    fn the_python_decoder_reads_the_same_frames() {
        let tool = concat!(env!("CARGO_MANIFEST_DIR"), "/../../tools/flow15_decode.py");
        let mut python = Command::new("python3")
            .args(["-B", tool, "--binary", "--json", "/dev/stdin"])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        python.stdin.take().unwrap().write_all(&stream()).unwrap();
        let output = python.wait_with_output().unwrap();
        assert!(output.status.success());
        let text = String::from_utf8(output.stdout).unwrap();
        assert_eq!(text.lines().count(), vectors().len(), "{text}");
        for (line, (_, bytes)) in text.lines().zip(vectors()) {
            assert!(line.contains(&format!("\"raw\": \"{bytes}\"")), "{line}");
        }
    }

    #[test]
    fn an_unknown_opcode_ends_the_link() {
        let mut decoder = Decoder::new();
        let mut out = Vec::new();
        let mut bytes = Message::Ping { nonce: 1 }.encode();
        bytes.extend([0x7f, 0, 0]);
        assert_eq!(decoder.feed(&bytes, &mut out), Err(ProtocolError::UnknownOpcode(0x7f)));
        assert_eq!(out, [Message::Ping { nonce: 1 }], "the message before it counts");
        assert!(decoder.feed(&Message::Ping { nonce: 2 }.encode(), &mut out).is_err());
        assert_eq!(out.len(), 1, "nothing is read after the error");
    }

    #[test]
    fn an_oversized_frame_ends_the_link_before_it_is_complete() {
        let frame = Message::TcpWrite {
            stream: 1,
            payload: vec![0; 94],
        }
        .encode();
        let mut out = Vec::new();
        assert_eq!(
            Decoder::with_max_frame(100).feed(&frame[..7], &mut out),
            Err(ProtocolError::Oversized(101))
        );
        Decoder::with_max_frame(101).feed(&frame, &mut out).unwrap();
        assert_eq!(out.len(), 1);
    }

    #[test]
    fn the_largest_payload_round_trips() {
        let addr = SocketAddrV4::new(Ipv4Addr::BROADCAST, u16::MAX);
        let message = Message::UdpV2 {
            src: addr,
            dst: addr,
            x: u16::MAX,
            payload: vec![7; 65_535],
        };
        let mut out = Vec::new();
        Decoder::new().feed(&message.encode(), &mut out).unwrap();
        assert_eq!(out, [message]);
    }
}
