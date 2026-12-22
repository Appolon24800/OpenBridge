//! One proxy session: the two Bluetooth threads, and the loop that owns every flow.

use std::collections::{HashMap, VecDeque};
use std::io::{self, ErrorKind, Read, Write};
use std::net::{Ipv4Addr, SocketAddrV4, TcpStream, UdpSocket};
use std::os::fd::OwnedFd;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{sync_channel, Receiver, SyncSender};
use std::sync::Arc;
use std::thread;
use std::time::Instant;

use rustix::event::{eventfd, poll, EventfdFlags, PollFd, PollFlags, Timespec};
use rustix::io::Errno;
use rustix::net::{connect, socket_with, AddressFamily, SocketFlags, SocketType};

use super::output::Output;
use super::Shared;
use crate::protocol::{Decoder, Message, NetworkState};

/// The payload of one TCP_WRITE to the watch, and the size of one Bluetooth read.
const CHUNK: usize = 16 * 1024;
/// The stock phone's largest PULL_DATA.
const PULL_CHUNK: u32 = 65_535;
/// More than this for one speed probe wastes the link.
const MAX_PULL: u32 = 4 * 1024 * 1024;
/// Probes that wait their turn. One past this is ignored.
const MAX_PULLS: usize = 16;
/// What the watch may send to one server that does not take it.
const MAX_PENDING: usize = 1024 * 1024;
/// Bluetooth reads that wait for the loop, and how many it takes before it looks at the servers.
const READS: usize = 16;
/// Datagrams taken from one flow before the others get their turn.
const DATAGRAMS: usize = 16;

/// What the three threads and the relay share.
pub struct Link {
    closed: AtomicBool,
    network_changed: AtomicBool,
    wake: OwnedFd,
    output: Output,
    closer: Arc<dyn Fn() + Send + Sync>,
    /// How often the loop ran, to prove that it sleeps.
    #[cfg(test)]
    pub passes: std::sync::atomic::AtomicU64,
}

impl Link {
    pub fn new(closer: Arc<dyn Fn() + Send + Sync>) -> io::Result<Self> {
        Ok(Self {
            closed: AtomicBool::new(false),
            network_changed: AtomicBool::new(false),
            wake: eventfd(0, EventfdFlags::NONBLOCK | EventfdFlags::CLOEXEC)?,
            output: Output::default(),
            closer,
            #[cfg(test)]
            passes: Default::default(),
        })
    }

    pub fn network_changed(&self) {
        self.network_changed.store(true, Ordering::Release);
        self.wake();
    }

    pub fn close(&self) {
        if !self.closed.swap(true, Ordering::AcqRel) {
            self.output.close();
            self.wake();
            (self.closer)();
        }
    }

    fn wake(&self) {
        // It fails only when the counter is full, and then the loop is awake anyway.
        let _ = rustix::io::write(&self.wake, &1u64.to_ne_bytes());
    }
}

/// Starts the threads. After an error the caller closes the link, which ends those that run.
pub fn start(
    shared: Arc<Shared>,
    id: u32,
    link: Arc<Link>,
    reader: Box<dyn Read + Send>,
    writer: Box<dyn Write + Send>,
    legacy_flow: bool,
) -> io::Result<()> {
    let (frames, from_watch) = sync_channel(READS);
    let spawn = |name: &str, run: Box<dyn FnOnce() + Send>| thread::Builder::new().name(name.into()).spawn(run);
    let to_watch = link.clone();
    spawn("proxy-write", Box::new(move || write_watch(writer, &to_watch)))?;
    let watch = link.clone();
    spawn("proxy-read", Box::new(move || read_watch(reader, &watch, &frames)))?;
    spawn(
        "proxy-loop",
        Box::new(move || {
            let end = End { shared, id, link };
            Session::new(&end.shared, &end.link, from_watch).run(legacy_flow);
        }),
    )?;
    Ok(())
}

/// Ends the session with the loop's thread, even when a callback of the app panics. An open stream
/// without a loop looks healthy to the watch and to the watchdog.
struct End {
    shared: Arc<Shared>,
    id: u32,
    link: Arc<Link>,
}

impl Drop for End {
    fn drop(&mut self) {
        self.link.close();
        self.shared.ended(self.id);
    }
}

fn read_watch(mut reader: Box<dyn Read + Send>, link: &Link, frames: &SyncSender<Vec<Message>>) {
    let mut decoder = Decoder::new();
    let mut buffer = vec![0; CHUNK];
    loop {
        let count = match reader.read(&mut buffer) {
            Ok(0) => break,
            Ok(count) => count,
            Err(error) if error.kind() == ErrorKind::Interrupted => continue,
            Err(_) => break,
        };
        let mut messages = Vec::new();
        let decoded = decoder.feed(&buffer[..count], &mut messages);
        if !messages.is_empty() {
            if frames.send(messages).is_err() {
                break;
            }
            link.wake();
        }
        if decoded.is_err() {
            break;
        }
    }
    link.close();
}

fn write_watch(mut writer: Box<dyn Write + Send>, link: &Link) {
    let mut batch = Vec::new();
    while let Some(wake) = link.output.next_batch(&mut batch) {
        if wake {
            link.wake();
        }
        if writer.write_all(&batch).and_then(|()| writer.flush()).is_err() {
            break;
        }
    }
    link.close();
}

struct Session<'a> {
    shared: &'a Shared,
    link: &'a Link,
    from_watch: Receiver<Vec<Message>>,
    tcp: HashMap<u32, TcpFlow>,
    udp: HashMap<UdpKey, UdpFlow>,
    /// Frames of the watch may wait in `from_watch`: the loop stopped before it had seen the end.
    frames_left: bool,
    /// Speed probes still to answer: the id and the bytes left.
    pulls: VecDeque<(u32, u32)>,
    /// The state the watch was last told.
    told_network: Option<NetworkState>,
    /// Payload bytes since the last report.
    relayed: usize,
    buffer: Vec<u8>,
}

struct TcpFlow {
    socket: TcpStream,
    connecting: bool,
    /// Writes of the watch the server has not taken. `written` counts the bytes of the first one it has.
    pending: VecDeque<Vec<u8>>,
    pending_bytes: usize,
    written: usize,
    /// The server takes nothing more, but what it sent before may still be unread.
    write_failed: bool,
    /// The watch closed the stream. What it wrote before still goes out first.
    closing: bool,
    /// When a connect, or the last writes of a closed stream, have taken too long.
    deadline: Option<Instant>,
    last_read: Instant,
}

/// One socket per destination, and with UDP_V2 per source on the watch too.
#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct UdpKey {
    server: SocketAddrV4,
    /// The source and `x` of a UDP_V2 datagram.
    watch: Option<(SocketAddrV4, u16)>,
}

struct UdpFlow {
    socket: UdpSocket,
    last_used: Instant,
}

#[derive(Clone, Copy)]
enum Flow {
    Tcp(u32),
    Udp(UdpKey),
}

impl<'a> Session<'a> {
    fn new(shared: &'a Shared, link: &'a Link, from_watch: Receiver<Vec<Message>>) -> Self {
        Self {
            shared,
            link,
            from_watch,
            frames_left: false,
            tcp: HashMap::new(),
            udp: HashMap::new(),
            pulls: VecDeque::new(),
            told_network: None,
            relayed: 0,
            // The largest datagram.
            buffer: vec![0; 65_535],
        }
    }

    fn run(&mut self, legacy_flow: bool) {
        if legacy_flow {
            self.tell_network((self.shared.network_state)());
        }
        while !self.link.closed.load(Ordering::Acquire) {
            #[cfg(test)]
            self.link.passes.fetch_add(1, Ordering::Relaxed);
            self.take_frames();
            self.answer_pull();
            if self.link.network_changed.swap(false, Ordering::AcqRel) && self.told_network.is_some() {
                let state = (self.shared.network_state)();
                if self.told_network != Some(state) {
                    self.tell_network(state);
                }
            }
            let next_deadline = self.expire(Instant::now());
            self.report();
            let Ok(ready) = self.wait(next_deadline) else { break };
            self.serve(ready);
        }
        self.report();
    }

    fn report(&mut self) {
        if self.relayed > 0 {
            self.shared.count(std::mem::take(&mut self.relayed) as u64);
        }
    }

    fn take_frames(&mut self) {
        self.frames_left = true;
        for _ in 0..READS {
            if !self.link.output.room().watch {
                return;
            }
            let Ok(messages) = self.from_watch.try_recv() else {
                self.frames_left = false;
                return;
            };
            messages.into_iter().for_each(|message| self.dispatch(message));
        }
    }

    fn dispatch(&mut self, message: Message) {
        match message {
            Message::HandshakeStart { .. } => self.send(Message::handshake_ack()),
            Message::HandshakeDone { .. } => self.tell_network((self.shared.network_state)()),
            Message::Ping { .. } => self.send(message),
            Message::TcpOpen { stream, dst, .. } => self.open_tcp(stream, dst),
            Message::TcpWrite { stream, payload } => self.write_tcp(stream, payload),
            Message::TcpClose { stream } => self.close_from_watch(stream),
            Message::Udp { addr, payload } => {
                if !self.send_udp(UdpKey { server: addr, watch: None }, &payload) {
                    self.send(Message::UdpFailure { addr, payload });
                }
            }
            Message::UdpV2 { src, dst, x, payload } => {
                if !self.send_udp(
                    UdpKey {
                        server: dst,
                        watch: Some((src, x)),
                    },
                    &payload,
                ) {
                    self.send(Message::UdpV2Failure { src, dst, payload });
                }
            }
            Message::PullRequest { id, bytes } => {
                if bytes > 0 && self.pulls.len() < MAX_PULLS {
                    self.pulls.push_back((id, bytes.min(MAX_PULL)));
                }
            }
            // Reports of the watch, its uplink probe, and messages only a phone sends.
            Message::Ack { .. }
            | Message::PackageName { .. }
            | Message::PushRequest { .. }
            | Message::PushData { .. }
            | Message::UdpFailure { .. }
            | Message::UdpV2Failure { .. }
            | Message::PullData { .. }
            | Message::ActiveNetwork(_)
            | Message::HandshakeAck { .. } => {}
        }
    }

    fn send(&self, message: Message) {
        self.link.output.push(&message);
    }

    fn tell_network(&mut self, state: NetworkState) {
        self.told_network = Some(state);
        self.send(Message::ActiveNetwork(state));
    }

    /// Queues one piece of a speed probe if there is room.
    fn answer_pull(&mut self) {
        let Some((id, left)) = self.pulls.front_mut() else { return };
        if !self.link.output.room().tcp {
            return;
        }
        let size = PULL_CHUNK.min(*left);
        *left -= size;
        let data = Message::PullData {
            id: *id,
            data: vec![0; size as usize],
        };
        if *left == 0 {
            self.pulls.pop_front();
        }
        self.send(data);
    }

    /// Ends the flows whose time is over. Returns when the next one is due.
    fn expire(&mut self, now: Instant) -> Option<Instant> {
        let idle = self.shared.limits.udp_idle;
        self.udp.retain(|_, flow| flow.last_used + idle > now);
        let late = self.tcp.iter().filter(|(_, flow)| flow.deadline.is_some_and(|at| at <= now));
        let late: Vec<u32> = late.map(|(stream, _)| *stream).collect();
        late.into_iter().for_each(|stream| self.finish(stream));
        let udp = self.udp.values().map(|flow| flow.last_used + idle);
        udp.chain(self.tcp.values().filter_map(|flow| flow.deadline)).min()
    }

    /// Sleeps until a socket is ready, the link wakes the loop, or `until`. Without flows that expire
    /// there is no timeout, so an idle session costs nothing.
    fn wait(&self, until: Option<Instant>) -> io::Result<Vec<(Flow, PollFlags)>> {
        let room = self.link.output.room();
        let mut fds = vec![PollFd::new(&self.link.wake, PollFlags::IN)];
        let mut flows = Vec::new();
        for (key, flow) in &self.udp {
            if room.udp {
                fds.push(PollFd::new(&flow.socket, PollFlags::IN));
                flows.push(Flow::Udp(*key));
            }
        }
        for (stream, flow) in &self.tcp {
            let mut interest = PollFlags::empty();
            interest.set(PollFlags::OUT, flow.connecting || !flow.pending.is_empty());
            interest.set(PollFlags::IN, !flow.connecting && room.tcp);
            // poll() reports a hang-up even when asked for nothing, and the loop would spin on it.
            if !interest.is_empty() {
                fds.push(PollFd::new(&flow.socket, interest));
                flows.push(Flow::Tcp(*stream));
            }
        }
        // Checked with the same `room` that decides whether the writer wakes the loop. An earlier check
        // could miss room made since.
        let more = (self.frames_left && room.watch) || (!self.pulls.is_empty() && room.tcp);
        let until = if more { Some(Instant::now()) } else { until };
        let timeout = until.map(|at| {
            let left = at.saturating_duration_since(Instant::now());
            Timespec::try_from(left).expect("a deadline is at most a minute away")
        });
        match poll(&mut fds, timeout.as_ref()) {
            Ok(_) | Err(Errno::INTR) => {}
            Err(error) => return Err(error.into()),
        }
        if !fds[0].revents().is_empty() {
            let _ = rustix::io::read(&self.link.wake, &mut [0; 8]);
        }
        let ready = fds[1..].iter().zip(flows).map(|(fd, flow)| (flow, fd.revents()));
        Ok(ready.filter(|(_, events)| !events.is_empty()).collect())
    }

    /// Serves UDP first: a DNS answer is small and an app waits for it. The TCP stream read longest ago
    /// comes next, so that a few fast downloads do not keep the others from the lane.
    fn serve(&mut self, ready: Vec<(Flow, PollFlags)>) {
        let mut streams = Vec::new();
        for (flow, events) in ready {
            match flow {
                Flow::Udp(key) => self.read_udp(key),
                Flow::Tcp(stream) => streams.push((stream, events)),
            }
        }
        streams.sort_by_key(|(stream, _)| self.tcp.get(stream).map(|flow| flow.last_read));
        for (stream, events) in streams {
            let Some(flow) = self.tcp.get_mut(&stream) else { continue };
            if flow.connecting {
                match flow.socket.take_error() {
                    Ok(None) => {
                        flow.connecting = false;
                        if !flow.closing {
                            flow.deadline = None;
                        }
                        self.flush_tcp(stream);
                    }
                    _ => self.finish(stream),
                }
                continue;
            }
            self.flush_tcp(stream);
            if events.intersects(PollFlags::IN | PollFlags::HUP | PollFlags::ERR) {
                self.read_tcp(stream);
            }
        }
    }

    /// Whether one more flow fits. When none does, the idlest UDP flow makes way: old DNS queries must
    /// not cost the watch a new connection for a minute. TCP streams are never ended for this.
    fn has_place(&mut self) -> bool {
        if self.tcp.len() + self.udp.len() < self.shared.limits.flows {
            return true;
        }
        let idlest = self.udp.iter().min_by_key(|(_, flow)| flow.last_used).map(|(key, _)| *key);
        idlest.is_some_and(|key| self.udp.remove(&key).is_some())
    }

    fn open_tcp(&mut self, stream: u32, dst: SocketAddrV4) {
        // The watch has let go of an old stream with this id, so that one ends without a TCP_CLOSE.
        self.tcp.remove(&stream);
        self.link.output.forget(stream);
        // A refused open is answered, or the watch would wait forever.
        let opened = if self.has_place() {
            connect_tcp(dst)
        } else {
            Err(ErrorKind::QuotaExceeded.into())
        };
        let Ok((socket, connecting)) = opened else {
            return self.send(Message::TcpClose { stream });
        };
        let now = Instant::now();
        let flow = TcpFlow {
            socket,
            connecting,
            pending: VecDeque::new(),
            pending_bytes: 0,
            written: 0,
            write_failed: false,
            closing: false,
            deadline: connecting.then(|| now + self.shared.limits.connect),
            last_read: now,
        };
        self.tcp.insert(stream, flow);
    }

    fn write_tcp(&mut self, stream: u32, payload: Vec<u8>) {
        let Some(flow) = self.tcp.get_mut(&stream) else { return };
        if flow.closing || flow.write_failed {
            return;
        }
        flow.pending_bytes += payload.len();
        flow.pending.push_back(payload);
        self.flush_tcp(stream);
        if self.tcp.get(&stream).is_some_and(|flow| flow.pending_bytes > MAX_PENDING) {
            self.finish(stream);
        }
    }

    fn close_from_watch(&mut self, stream: u32) {
        let Some(flow) = self.tcp.get_mut(&stream) else { return };
        if flow.pending.is_empty() {
            return self.finish(stream);
        }
        flow.closing = true;
        flow.deadline.get_or_insert(Instant::now() + self.shared.limits.connect);
    }

    /// Writes what the server takes, with one ACK per TCP_WRITE it took whole.
    fn flush_tcp(&mut self, stream: u32) {
        let Some(flow) = self.tcp.get_mut(&stream) else { return };
        if flow.connecting {
            return;
        }
        while let Some(payload) = flow.pending.front() {
            match flow.socket.write(&payload[flow.written..]) {
                Ok(count) => {
                    self.relayed += count;
                    flow.pending_bytes -= count;
                    flow.written += count;
                    if flow.written == payload.len() {
                        flow.pending.pop_front();
                        flow.written = 0;
                        self.link.output.push(&Message::Ack { stream });
                    }
                }
                Err(error) if error.kind() == ErrorKind::Interrupted => {}
                Err(error) if error.kind() == ErrorKind::WouldBlock => break,
                Err(error) if !matches!(error.kind(), ErrorKind::BrokenPipe | ErrorKind::ConnectionReset) => {
                    return self.finish(stream);
                }
                Err(_) => {
                    // The server closed. Its early answer may still be unread, and the end comes after it.
                    flow.write_failed = true;
                    flow.pending.clear();
                    flow.pending_bytes = 0;
                }
            }
        }
        if flow.closing && flow.pending.is_empty() {
            self.finish(stream);
        }
    }

    fn read_tcp(&mut self, stream: u32) {
        let Some(flow) = self.tcp.get_mut(&stream) else { return };
        if !self.link.output.room().tcp {
            return;
        }
        flow.last_read = Instant::now();
        match flow.socket.read(&mut self.buffer[..CHUNK]) {
            Ok(0) => self.finish(stream),
            Ok(count) => {
                self.relayed += count;
                self.send(Message::TcpWrite {
                    stream,
                    payload: self.buffer[..count].to_vec(),
                });
            }
            Err(error) if matches!(error.kind(), ErrorKind::WouldBlock | ErrorKind::Interrupted) => {}
            Err(_) => self.finish(stream),
        }
    }

    /// Ends a stream and tells the watch. The flow is gone afterwards, so the watch is told once.
    fn finish(&mut self, stream: u32) {
        if self.tcp.remove(&stream).is_some() {
            self.send(Message::TcpClose { stream });
        }
    }

    /// Sends a datagram, or returns false. A socket can hold an error from an earlier datagram, so one
    /// new socket is tried before giving up.
    fn send_udp(&mut self, key: UdpKey, payload: &[u8]) -> bool {
        for _ in 0..2 {
            if !self.udp.contains_key(&key) {
                if !self.has_place() {
                    return false;
                }
                let Ok(socket) = connect_udp(key.server) else { return false };
                self.udp.insert(
                    key,
                    UdpFlow {
                        socket,
                        last_used: Instant::now(),
                    },
                );
            }
            let Some(flow) = self.udp.get_mut(&key) else { return false };
            match flow.socket.send(payload) {
                Ok(count) => self.relayed += count,
                // The network is full. A lost datagram is normal for UDP.
                Err(error) if error.kind() == ErrorKind::WouldBlock => {}
                Err(_) => {
                    self.udp.remove(&key);
                    continue;
                }
            }
            flow.last_used = Instant::now();
            return true;
        }
        false
    }

    fn read_udp(&mut self, key: UdpKey) {
        for _ in 0..DATAGRAMS {
            if !self.link.output.room().udp {
                return;
            }
            let Some(flow) = self.udp.get_mut(&key) else { return };
            match flow.socket.recv(&mut self.buffer) {
                Ok(count) => {
                    flow.last_used = Instant::now();
                    self.relayed += count;
                    let payload = self.buffer[..count].to_vec();
                    self.send(match key.watch {
                        None => Message::Udp { addr: key.server, payload },
                        Some((src, x)) => Message::UdpV2 {
                            src,
                            dst: key.server,
                            x,
                            payload,
                        },
                    });
                }
                Err(error) if matches!(error.kind(), ErrorKind::WouldBlock | ErrorKind::Interrupted) => return,
                Err(_) => {
                    self.udp.remove(&key);
                    return;
                }
            }
        }
    }
}

/// Starts a connect. The flag is true while it is not finished.
fn connect_tcp(dst: SocketAddrV4) -> io::Result<(TcpStream, bool)> {
    let flags = SocketFlags::NONBLOCK | SocketFlags::CLOEXEC;
    let socket = socket_with(AddressFamily::INET, SocketType::STREAM, flags, None)?;
    let connecting = match connect(&socket, &dst) {
        Ok(()) => false,
        Err(Errno::INPROGRESS) => true,
        Err(error) => return Err(error.into()),
    };
    let socket = TcpStream::from(socket);
    let _ = socket.set_nodelay(true);
    Ok((socket, connecting))
}

fn connect_udp(server: SocketAddrV4) -> io::Result<UdpSocket> {
    let socket = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0))?;
    socket.set_nonblocking(true)?;
    socket.connect(server)?;
    Ok(socket)
}
