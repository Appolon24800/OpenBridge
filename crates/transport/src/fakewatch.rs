//! A watch for tests: the far end of a [`Stream`], driven by hand.
//!
//! It panics when something does not happen in time, as a test wants.

use std::io::{self, Write};
use std::net::{Shutdown, TcpStream};
use std::os::unix::net::UnixStream;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::mpsc::{channel, Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use prost::Message;

use crate::assets::{file_pieces, Asset};
use crate::connection::microg_connect;
use crate::digest::digest;
use crate::frame::{put_frame, Frame, FrameReader};
use crate::lock;
use crate::pieces::{Assemblies, PieceEncoder};
use crate::proto::{
    AppKey, AppKeys, ChannelControlRequest, ChannelDataHeader, ChannelDataRequest, ChannelRequest, Connect, Request, RootMessage, SetAsset,
    SetDataItem, SyncStart, SyncTableEntry,
};
use crate::testkit::WATCH;
use crate::{LinkFactory, Stream};

const PATIENCE: Duration = Duration::from_secs(5);

/// The two ends of a link in memory: the phone's and the watch's. Closing one closes both, and what was
/// written before can still be read.
pub fn link() -> (Stream, Stream) {
    let (a, b) = UnixStream::pair().expect("a socket pair");
    (unix_stream(a), unix_stream(b))
}

fn unix_stream(socket: UnixStream) -> Stream {
    let clone = || socket.try_clone().expect("a socket handle");
    let (reader, writer) = (Box::new(clone()), Box::new(clone()));
    Stream {
        reader,
        writer,
        closer: Arc::new(move || drop(socket.shutdown(Shutdown::Both))),
    }
}

pub fn tcp_stream(socket: TcpStream) -> io::Result<Stream> {
    socket.set_nodelay(true)?;
    let (reader, writer) = (Box::new(socket.try_clone()?), Box::new(socket.try_clone()?));
    Ok(Stream {
        reader,
        writer,
        closer: Arc::new(move || drop(socket.shutdown(Shutdown::Both))),
    })
}

/// The far end of a link, as a watch.
pub struct FakeWatch {
    writer: Box<dyn Write + Send>,
    closer: Arc<dyn Fn() + Send + Sync>,
    inbox: Receiver<RootMessage>,
    encoder: PieceEncoder,
    parts: Assemblies,
}

impl Drop for FakeWatch {
    fn drop(&mut self) {
        self.close();
    }
}

impl FakeWatch {
    /// Reads the link on a thread of its own, so the phone's writes never block.
    pub fn new(stream: Stream) -> Self {
        let Stream { reader, writer, closer } = stream;
        let (out, inbox) = channel();
        thread::spawn(move || {
            let (mut frames, mut parts) = (FrameReader::new(reader), Assemblies::default());
            while let Ok(frame) = frames.read() {
                let Frame::Data(bytes) = frame else {
                    panic!("the phone sent a frame that is too large")
                };
                let mut problems = Vec::new();
                let message = parts.message(&bytes, &mut problems);
                assert!(problems.is_empty(), "the phone sent {problems:?}");
                if message.is_some_and(|m| out.send(m).is_err()) {
                    return;
                }
            }
        });
        Self {
            writer,
            closer,
            inbox,
            encoder: PieceEncoder::new(None),
            parts: Assemblies::default(),
        }
    }

    pub fn close(&self) {
        (self.closer)();
    }

    pub fn send(&mut self, message: RootMessage) {
        let bytes = self.encoder.encode(message);
        self.send_raw(&bytes);
    }

    /// Sends one frame with this body.
    pub fn send_frame(&mut self, body: &[u8]) {
        let mut bytes = Vec::new();
        put_frame(&mut bytes, body);
        self.send_raw(&bytes);
    }

    pub fn send_raw(&mut self, bytes: &[u8]) {
        self.writer.write_all(bytes).expect("the link is open");
    }

    /// The next message. `None` after `timeout`, or when the phone closed the link.
    pub fn try_read(&self, timeout: Duration) -> Option<RootMessage> {
        self.inbox.recv_timeout(timeout).ok()
    }

    pub fn read(&self) -> RootMessage {
        self.inbox.recv_timeout(PATIENCE).expect("a message of the phone")
    }

    /// The first message for which `pick` has an answer. The ones before it are dropped.
    pub fn read_until<T>(&self, pick: impl Fn(&RootMessage) -> Option<T>) -> T {
        loop {
            if let Some(found) = pick(&self.read()) {
                return found;
            }
        }
    }

    /// Reads what is left until the phone closes the link.
    pub fn read_to_end(&self) -> Vec<RootMessage> {
        let mut rest = Vec::new();
        loop {
            match self.inbox.recv_timeout(PATIENCE) {
                Ok(message) => rest.push(message),
                Err(RecvTimeoutError::Disconnected) => return rest,
                Err(RecvTimeoutError::Timeout) => panic!("the phone keeps the link open"),
            }
        }
    }

    // ---- the exchanges of a watch

    pub fn hello() -> Connect {
        microg_connect(WATCH, "Fake watch")
    }

    /// Says hello as a watch does, without waiting, and reads the phone's `Connect` and its `SyncStart`. The watch's own `SyncStart` follows.
    pub fn handshake(&mut self) -> (Connect, SyncStart) {
        self.send(RootMessage {
            connect: Some(Self::hello()),
            ..Default::default()
        });
        let connect = self.read().connect.expect("the phone's hello");
        let sync = self.read().sync_start.expect("a SyncStart after the hello");
        let entry = SyncTableEntry {
            key: Some(WATCH.into()),
            value: Some(1),
        };
        let own = SyncStart {
            received_seq_id: Some(-1),
            sync_table: vec![entry],
            version: Some(2),
        };
        self.send(RootMessage {
            sync_start: Some(own),
            ..Default::default()
        });
        (connect, sync)
    }

    pub fn rpc(&mut self, path: &str, data: &[u8], app: &AppKey) {
        let request = Request {
            request_id: Some(1),
            package_name: app.package_name.clone(),
            signature_digest: app.signature_digest.clone(),
            unknown5: Some(0),
            path: Some(path.into()),
            raw_data: Some(data.to_vec()),
            source_node_id: Some(WATCH.into()),
            generation: Some(1),
            ..Default::default()
        };
        self.send(RootMessage {
            rpc_request: Some(request),
            ..Default::default()
        });
    }

    /// The next RPC of the phone.
    pub fn read_rpc(&self) -> Request {
        self.read_until(|m| m.rpc_request.clone())
    }

    pub fn data_item(&mut self, item: SetDataItem) {
        self.send(RootMessage {
            set_data_item: Some(item),
            ..Default::default()
        });
    }

    /// Sends an asset as pieces, and returns its digest.
    pub fn asset(&mut self, data: &[u8], owners: &[AppKey]) -> String {
        let digest = digest(data);
        let set_asset = SetAsset {
            digest: Some(digest.clone()),
            data: None,
            appkeys: Some(AppKeys { app_keys: owners.to_vec() }),
        };
        self.send(RootMessage {
            set_asset: Some(set_asset),
            has_asset: Some(true),
            ..Default::default()
        });
        for piece in file_pieces("asset", &digest, data) {
            self.send(RootMessage {
                file_piece: Some(piece),
                ..Default::default()
            });
        }
        digest
    }

    /// Reads the next asset of the phone, with the apps it is for.
    pub fn read_asset(&mut self) -> (Asset, Vec<AppKey>) {
        let set_asset = self.read_until(|m| m.set_asset.clone());
        loop {
            let piece = self.read_until(|m| m.file_piece.clone());
            let mut problems = Vec::new();
            let asset = self.parts.file_piece(&piece, &mut problems);
            assert!(problems.is_empty(), "{problems:?}");
            if let Some(asset) = asset {
                assert_eq!(set_asset.digest.as_ref(), Some(&asset.digest));
                return (asset, set_asset.appkeys.unwrap_or_default().app_keys);
            }
        }
    }

    pub fn channel(&mut self, request: ChannelRequest) {
        let request = Request {
            source_node_id: Some(WATCH.into()),
            request: Some(request),
            ..Default::default()
        };
        self.send(RootMessage {
            channel_request: Some(request),
            ..Default::default()
        });
    }

    pub fn control(&mut self, control: ChannelControlRequest) {
        self.channel(ChannelRequest {
            channel_control_request: Some(control),
            ..Default::default()
        });
    }

    /// The next channel message of the phone.
    pub fn read_channel(&self) -> ChannelRequest {
        self.read_until(|m| m.channel_request.as_ref()?.request.clone())
    }

    /// Opens a channel and waits for the phone's answer.
    pub fn open_channel(&mut self, id: u64, path: &str, app: &AppKey) {
        self.control(ChannelControlRequest {
            r#type: Some(1),
            channel_id: Some(id),
            from_channel_operator: Some(true),
            package_name: app.package_name.clone(),
            signature_digest: app.signature_digest.clone(),
            path: Some(path.into()),
            ..Default::default()
        });
        let answer = self.read_channel().channel_control_request.expect("the answer to the open");
        assert_eq!((answer.r#type, answer.channel_id), (Some(2), Some(id)));
    }

    /// Sends data on a channel the watch opened, and waits for the phone's answer.
    pub fn channel_data(&mut self, id: u64, request_id: i64, payload: &[u8], last: bool) {
        let header = ChannelDataHeader {
            channel_id: Some(id),
            from_channel_operator: Some(true),
            request_id: Some(request_id),
        };
        let data = ChannelDataRequest {
            header: Some(header),
            payload: Some(payload.to_vec()),
            final_message: Some(last),
        };
        self.channel(ChannelRequest {
            channel_data_request: Some(data),
            ..Default::default()
        });
        let answer = self.read_until(|m| m.channel_request.as_ref()?.request.as_ref()?.channel_data_ack_request.clone());
        let header = answer.header.expect("a header in the answer");
        assert_eq!((header.channel_id, header.request_id), (Some(id), Some(request_id)));
    }

    pub fn close_channel(&mut self, id: u64) {
        self.control(ChannelControlRequest {
            r#type: Some(3),
            channel_id: Some(id),
            from_channel_operator: Some(true),
            close_error_code: Some(0),
            ..Default::default()
        });
    }
}

/// The `MessagePiece` of a whole message, for tests that change it.
pub fn whole_piece(message: &RootMessage) -> crate::proto::MessagePiece {
    let data = message.encode_to_vec();
    crate::proto::MessagePiece {
        digest: Some(digest(&data)),
        data: Some(data),
        this_piece: Some(1),
        total_pieces: Some(1),
        queue_id: None,
    }
}

/// Hands out links in memory. The watch's end of each waits in [`FakeLinks::next_watch`].
pub struct FakeLinks {
    pub opens: AtomicU32,
    /// So many of the next opens fail.
    pub fail: AtomicU32,
    pub cancelled: AtomicBool,
    out: Sender<Stream>,
    ends: Mutex<Receiver<Stream>>,
}

impl FakeLinks {
    pub fn new() -> Arc<Self> {
        let (out, ends) = channel();
        Arc::new(Self {
            opens: AtomicU32::new(0),
            fail: AtomicU32::new(0),
            cancelled: AtomicBool::new(false),
            out,
            ends: Mutex::new(ends),
        })
    }

    /// The watch's end of the next link that the session opened.
    pub fn next_watch(&self) -> FakeWatch {
        FakeWatch::new(lock(&self.ends).recv_timeout(PATIENCE).expect("a link of the session"))
    }
}

impl LinkFactory for FakeLinks {
    fn describe(&self) -> String {
        "a fake watch".into()
    }

    fn open(&self) -> io::Result<Stream> {
        self.opens.fetch_add(1, Ordering::SeqCst);
        if self.fail.load(Ordering::SeqCst) > 0 {
            self.fail.fetch_sub(1, Ordering::SeqCst);
            return Err(io::ErrorKind::ConnectionRefused.into());
        }
        let (phone, watch) = link();
        self.out.send(watch).map_err(|_| io::ErrorKind::NotConnected)?;
        Ok(phone)
    }

    fn cancel(&self) {
        self.cancelled.store(true, Ordering::SeqCst);
    }
}

/// Connects to a watch over TCP, such as the fake watch of `testserver`.
pub struct TcpLinks(pub String);

impl LinkFactory for TcpLinks {
    fn describe(&self) -> String {
        format!("TCP {}", self.0)
    }

    fn open(&self) -> io::Result<Stream> {
        tcp_stream(TcpStream::connect(&self.0)?)
    }

    /// A local connect does not block.
    fn cancel(&self) {}
}
