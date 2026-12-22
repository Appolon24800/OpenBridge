//! The relay between a fake watch on a socket pair and real servers on localhost.

use super::*;
use crate::protocol::{Decoder, Message};
use rustix::net::{socket, AddressFamily, SocketType};
use std::collections::{BTreeMap, BTreeSet, VecDeque};
use std::net::{Shutdown, SocketAddr, SocketAddrV4, TcpListener, TcpStream, UdpSocket};
use std::os::unix::net::UnixStream;
use std::sync::mpsc::{channel, Receiver};
use std::thread;
use std::time::Instant;

const WIFI: NetworkState = NetworkState {
    network_type: 1,
    metered: false,
};
const PATIENCE: Duration = Duration::from_secs(5);

/// The watch's end of a session.
struct Watch {
    stream: UnixStream,
    decoder: Decoder,
    waiting: VecDeque<Message>,
}

impl Watch {
    fn send(&mut self, message: Message) {
        self.stream.write_all(&message.encode()).unwrap();
    }

    fn open(&mut self, stream: u32, dst: SocketAddrV4) {
        self.send(Message::TcpOpen { stream, dst, x: 0 });
    }

    fn write(&mut self, stream: u32, payload: &[u8]) {
        self.send(Message::TcpWrite {
            stream,
            payload: payload.into(),
        });
    }

    /// The next message, or `None` at the end of the stream.
    fn receive(&mut self) -> Option<Message> {
        let mut buffer = [0; 16 * 1024];
        while self.waiting.is_empty() {
            let count = self.stream.read(&mut buffer).expect("the relay answers in time");
            if count == 0 {
                return None;
            }
            let mut out = Vec::new();
            self.decoder.feed(&buffer[..count], &mut out).unwrap();
            self.waiting.extend(out);
        }
        self.waiting.pop_front()
    }

    fn next(&mut self) -> Message {
        self.receive().expect("the session is open")
    }

    fn next_n(&mut self, count: usize) -> Vec<Message> {
        (0..count).map(|_| self.next()).collect()
    }

    /// What arrives until the echo of a ping. The ping passes TCP data, so this is not all of it.
    fn until_ping(&mut self, nonce: u32) -> Vec<Message> {
        self.send(Message::Ping { nonce });
        let mut before = Vec::new();
        loop {
            match self.next() {
                Message::Ping { nonce: n } if n == nonce => return before,
                message => before.push(message),
            }
        }
    }

    /// Reads one stream to its TCP_CLOSE and returns its bytes.
    fn read_to_close(&mut self, stream: u32) -> Vec<u8> {
        let mut data = Vec::new();
        loop {
            match self.next() {
                Message::TcpWrite { stream: s, payload } if s == stream => data.extend(payload),
                Message::TcpClose { stream: s } if s == stream => return data,
                _ => {}
            }
        }
    }
}

/// A half of the Bluetooth stream. Its count falls when the thread that owns it ends.
struct Half {
    stream: UnixStream,
    _alive: Arc<()>,
}

impl Read for Half {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        self.stream.read(buffer)
    }
}

impl Write for Half {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.stream.write(bytes)
    }
    fn flush(&mut self) -> io::Result<()> {
        self.stream.flush()
    }
}

struct Setup {
    relay: Relay,
    events: Receiver<Event>,
    /// One count per live Bluetooth thread, and one for this field.
    threads: Arc<()>,
}

fn setup_with(limits: Limits, network: impl Fn() -> NetworkState + Send + Sync + 'static) -> Setup {
    let (sender, events) = channel();
    let sender = Mutex::new(sender);
    let relay = Relay::with_limits(limits, network, move |event| {
        let _ = sender.lock().unwrap().send(event);
    });
    Setup {
        relay,
        events,
        threads: Arc::new(()),
    }
}

fn setup() -> Setup {
    setup_with(Limits::default(), || WIFI)
}

impl Setup {
    fn peer(&self) -> (Watch, Peer) {
        let (watch, phone) = UnixStream::pair().unwrap();
        watch.set_read_timeout(Some(PATIENCE)).unwrap();
        watch.set_write_timeout(Some(PATIENCE)).unwrap();
        let half = || Half {
            stream: phone.try_clone().unwrap(),
            _alive: self.threads.clone(),
        };
        let (reader, writer) = (Box::new(half()), Box::new(half()));
        let peer = Peer {
            reader,
            writer,
            closer: Arc::new(move || {
                let _ = phone.shutdown(Shutdown::Both);
            }),
        };
        (
            Watch {
                stream: watch,
                decoder: Decoder::new(),
                waiting: VecDeque::new(),
            },
            peer,
        )
    }

    fn attach(&self, legacy_flow: bool) -> Watch {
        let (watch, peer) = self.peer();
        assert!(self.relay.accept(peer, legacy_flow));
        watch
    }

    fn watch(&self) -> Watch {
        self.attach(false)
    }

    /// Waits for the end of the only session and of its threads.
    fn assert_ends(&self) {
        let deadline = Instant::now() + PATIENCE;
        while self.events.recv_timeout(PATIENCE).unwrap() != (Event::SessionClosed { session: 1, active: 0 }) {}
        while Arc::strong_count(&self.threads) > 1 {
            assert!(Instant::now() < deadline, "a Bluetooth thread is still there");
            thread::sleep(Duration::from_millis(1));
        }
    }

    /// Waits until the loop of the only session sleeps for good.
    fn assert_sleeps(&self) {
        let link = self.relay.0.sessions().open.values().next().unwrap().clone();
        let deadline = Instant::now() + PATIENCE;
        loop {
            let before = link.passes.load(Ordering::Relaxed);
            thread::sleep(Duration::from_millis(250));
            if link.passes.load(Ordering::Relaxed) == before {
                return;
            }
            assert!(Instant::now() < deadline, "the loop keeps running");
        }
    }
}

fn v4(addr: SocketAddr) -> SocketAddrV4 {
    match addr {
        SocketAddr::V4(addr) => addr,
        SocketAddr::V6(_) => unreachable!("the tests bind IPv4"),
    }
}

/// Runs `serve` on its own thread for each connection.
fn tcp_server(serve: impl Fn(TcpStream) + Send + Sync + 'static) -> SocketAddrV4 {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = v4(listener.local_addr().unwrap());
    let serve = Arc::new(serve);
    thread::spawn(move || {
        for socket in listener.incoming().flatten() {
            let serve = serve.clone();
            thread::spawn(move || serve(socket));
        }
    });
    addr
}

fn echo_server() -> SocketAddrV4 {
    tcp_server(|socket| {
        let _ = io::copy(&mut &socket, &mut &socket);
    })
}

/// Sends `total` bytes to each connection, then closes it.
fn download_server(total: usize) -> SocketAddrV4 {
    tcp_server(move |mut socket| {
        let chunk = [1; 64 * 1024];
        let mut left = total;
        while left > 0 {
            let Ok(count) = socket.write(&chunk[..left.min(chunk.len())]) else {
                return;
            };
            left -= count;
        }
    })
}

/// Echoes each datagram.
fn dns_server() -> SocketAddrV4 {
    let socket = UdpSocket::bind("127.0.0.1:0").unwrap();
    let addr = v4(socket.local_addr().unwrap());
    thread::spawn(move || {
        let mut buffer = [0; 512];
        while let Ok((count, from)) = socket.recv_from(&mut buffer) {
            let _ = socket.send_to(&buffer[..count], from);
        }
    });
    addr
}

/// The watch's side of a UDP flow.
fn source(port: u16) -> SocketAddrV4 {
    SocketAddrV4::new([10, 0, 0, 2].into(), port)
}

/// An address whose connects neither succeed nor fail: its queue of one is full. The sockets keep it so.
fn silent_server() -> (SocketAddrV4, impl Sized) {
    let listener = socket(AddressFamily::INET, SocketType::STREAM, None).unwrap();
    rustix::net::bind(&listener, &SocketAddrV4::new([127, 0, 0, 1].into(), 0)).unwrap();
    rustix::net::listen(&listener, 0).unwrap();
    let listener = TcpListener::from(listener);
    let addr = v4(listener.local_addr().unwrap());
    let first = TcpStream::connect(addr).unwrap();
    (addr, (listener, first))
}

#[test]
fn tcp_echo_round_trip_and_close() {
    let setup = setup();
    let mut watch = setup.watch();
    watch.send(Message::HandshakeStart { a: 1, body: vec![] });
    assert_eq!(watch.next(), Message::handshake_ack());
    watch.send(Message::HandshakeDone { a: 0, body: vec![] });
    assert_eq!(watch.next(), Message::ActiveNetwork(WIFI));

    watch.open(7, echo_server());
    watch.write(7, b"hello");
    let two = watch.next_n(2);
    assert!(two.contains(&Message::Ack { stream: 7 }));
    assert!(two.contains(&Message::TcpWrite {
        stream: 7,
        payload: b"hello".into()
    }));
    watch.send(Message::TcpClose { stream: 7 });
    assert_eq!(watch.next(), Message::TcpClose { stream: 7 });
    watch.send(Message::TcpClose { stream: 7 });
    watch.write(7, b"late");
    assert_eq!(watch.until_ping(1), [], "one TCP_CLOSE per stream");

    drop(watch);
    setup.assert_ends();
    assert_eq!(setup.relay.relayed_bytes(), 10);
}

#[test]
fn a_legacy_session_starts_with_the_network_state_and_sleeps_while_idle() {
    let setup = setup_with(Limits::default(), || NetworkState {
        network_type: 0,
        metered: true,
    });
    let mut watch = setup.attach(true);
    let mut first = [0; 6];
    watch.stream.read_exact(&mut first).unwrap();
    assert_eq!(first, [0x0b, 0, 0, 0, 0, 1]);
    // An open connection and a finished DNS query cost nothing either.
    watch.open(1, echo_server());
    watch.send(Message::UdpV2 {
        src: source(1),
        dst: dns_server(),
        x: 0,
        payload: b"q".into(),
    });
    assert!(matches!(watch.next(), Message::UdpV2 { .. }));
    setup.assert_sleeps();
    assert_eq!(watch.until_ping(7), []);

    drop(watch);
    setup.assert_ends();
}

#[test]
fn udp_round_trip() {
    let setup = setup();
    let mut watch = setup.watch();
    let ping = Message::Udp {
        addr: dns_server(),
        payload: b"ping".into(),
    };
    watch.send(ping.clone());
    assert_eq!(watch.next(), ping);
}

#[test]
fn a_datagram_that_cannot_leave_is_answered_with_a_failure() {
    let setup = setup();
    let mut watch = setup.watch();
    // The system refuses a datagram of this size.
    let payload = vec![1; 65_520];
    let (addr, src) = (dns_server(), source(4));
    watch.send(Message::Udp {
        addr,
        payload: payload.clone(),
    });
    assert_eq!(
        watch.next(),
        Message::UdpFailure {
            addr,
            payload: payload.clone()
        }
    );
    watch.send(Message::UdpV2 {
        src,
        dst: addr,
        x: 3,
        payload: payload.clone(),
    });
    assert_eq!(watch.next(), Message::UdpV2Failure { src, dst: addr, payload });
}

#[test]
fn an_idle_udp_flow_expires() {
    let limits = Limits {
        udp_idle: Duration::from_millis(500),
        ..Limits::default()
    };
    let setup = setup_with(limits, || WIFI);
    let mut watch = setup.watch();
    let server = UdpSocket::bind("127.0.0.1:0").unwrap();
    server.set_read_timeout(Some(PATIENCE)).unwrap();
    let mut ask = || {
        watch.send(Message::Udp {
            addr: v4(server.local_addr().unwrap()),
            payload: vec![1],
        });
        server.recv_from(&mut [0; 8]).unwrap().1
    };
    let first = ask();
    for _ in 0..3 {
        thread::sleep(Duration::from_millis(200));
        assert_eq!(ask(), first, "a flow in use stays");
    }
    // Another socket holds the old port as soon as it is free, so the new flow cannot get it again.
    let deadline = Instant::now() + PATIENCE;
    let _taken = loop {
        match UdpSocket::bind(("0.0.0.0", first.port())) {
            Ok(socket) => break socket,
            Err(_) => assert!(Instant::now() < deadline, "the flow never closed"),
        }
        thread::sleep(Duration::from_millis(5));
    };
    assert_ne!(ask(), first);
}

#[test]
fn a_malformed_peer_does_not_stop_the_relay() {
    let setup = setup();
    let mut bad = setup.watch();
    bad.stream.write_all(&[0x7f]).unwrap();
    assert_eq!(bad.receive(), None, "the link is closed");
    assert_eq!(setup.watch().until_ping(99), []);
}

#[test]
fn concurrent_sessions_can_ping() {
    let setup = setup();
    thread::scope(|scope| {
        for nonce in 0..6 {
            let relay = &setup.relay;
            let (mut watch, peer) = setup.peer();
            scope.spawn(move || {
                assert!(relay.accept(peer, false));
                assert_eq!(watch.until_ping(nonce), []);
            });
        }
    });
}

#[test]
fn many_dns_queries_and_open_streams_do_not_stall_the_session() {
    // With a fixed pool of eight threads, the ninth flow stopped every reply until the link dropped.
    let setup = setup();
    let (dns, echo) = (dns_server(), echo_server());
    let mut watch = setup.watch();
    for stream in 1..=10 {
        watch.open(stream, echo);
        watch.write(stream, &[stream as u8]);
        let two = watch.next_n(2);
        assert!(two.contains(&Message::Ack { stream }));
        assert!(two.contains(&Message::TcpWrite {
            stream,
            payload: vec![stream as u8]
        }));
    }
    for port in 40_000..40_020 {
        let query = Message::UdpV2 {
            src: source(port),
            dst: dns,
            x: 5,
            payload: port.to_be_bytes().into(),
        };
        watch.send(query.clone());
        assert_eq!(watch.next(), query);
    }
}

#[test]
fn a_hundred_parallel_dns_queries_are_answered() {
    let setup = setup();
    let dns = dns_server();
    let mut watch = setup.watch();
    // Two rounds are more flows than a session may have: the answered ones make way.
    for round in 0..2u8 {
        let ports = || (0..100).map(|n| 40_000 + u16::from(round) * 100 + n);
        let start = Instant::now();
        for port in ports() {
            watch.send(Message::UdpV2 {
                src: source(port),
                dst: dns,
                x: 0,
                payload: port.to_be_bytes().into(),
            });
        }
        let mut answered = BTreeSet::new();
        for message in watch.next_n(100) {
            let Message::UdpV2 { src, payload, .. } = message else {
                panic!("{message:?}")
            };
            assert_eq!(payload, src.port().to_be_bytes());
            answered.insert(src.port());
        }
        assert_eq!(answered, ports().collect());
        println!("100 DNS queries answered in {:?}", start.elapsed());
    }
}

#[test]
fn a_server_that_never_accepts_does_not_hold_back_other_streams() {
    let limits = Limits {
        connect: Duration::from_millis(700),
        ..Limits::default()
    };
    let setup = setup_with(limits, || WIFI);
    let (silent, _keep) = silent_server();
    let mut watch = setup.watch();
    let start = Instant::now();
    watch.open(1, silent);
    watch.write(1, b"never");
    watch.open(2, echo_server());
    watch.write(2, b"hi");
    let two = watch.next_n(2);
    assert!(two.contains(&Message::Ack { stream: 2 }));
    assert!(two.contains(&Message::TcpWrite {
        stream: 2,
        payload: b"hi".into()
    }));
    assert!(start.elapsed() < limits.connect, "the other stream did not wait for the timeout");
    assert_eq!(watch.next(), Message::TcpClose { stream: 1 });
    assert!(start.elapsed() >= limits.connect);
}

#[test]
fn a_server_that_reads_nothing_costs_only_its_own_stream() {
    let setup = setup();
    // The connection is accepted by the system, and nobody reads it.
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let mut watch = setup.watch();
    watch.open(1, v4(listener.local_addr().unwrap()));
    watch.open(2, echo_server());
    // The system's buffers take a few MiB, then the relay 1 MiB. Past that the stream ends.
    let chunk = vec![0; 60_000];
    let mut acks = 0;
    let closed = (0..1_000).any(|n| {
        watch.write(1, &chunk);
        let before = watch.until_ping(n);
        acks += before.iter().filter(|message| **message == Message::Ack { stream: 1 }).count();
        before.contains(&Message::TcpClose { stream: 1 })
    });
    assert!(closed && acks > 0);
    watch.write(2, b"hi");
    let two = watch.next_n(2);
    assert!(
        two.contains(&Message::TcpWrite {
            stream: 2,
            payload: b"hi".into()
        }),
        "{two:?}"
    );
}

#[test]
fn a_refused_open_is_closed_on_the_watch() {
    let setup = setup_with(
        Limits {
            flows: 1,
            ..Limits::default()
        },
        || WIFI,
    );
    let echo = echo_server();
    let mut watch = setup.watch();
    watch.open(1, echo);
    watch.open(2, echo);
    assert_eq!(watch.next(), Message::TcpClose { stream: 2 });
    // Nothing listens on a port that was just given back.
    watch.send(Message::TcpClose { stream: 1 });
    assert_eq!(watch.next(), Message::TcpClose { stream: 1 });
    let unused = v4(TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap());
    watch.open(3, unused);
    assert_eq!(watch.next(), Message::TcpClose { stream: 3 });
}

#[test]
fn unanswered_dns_queries_make_way_for_a_new_connection() {
    let setup = setup();
    let deaf = UdpSocket::bind("127.0.0.1:0").unwrap();
    let mut watch = setup.watch();
    for port in 1..=200 {
        let dst = v4(deaf.local_addr().unwrap());
        watch.send(Message::UdpV2 {
            src: source(port),
            dst,
            x: 0,
            payload: vec![1],
        });
    }
    watch.open(1, echo_server());
    watch.write(1, b"hi");
    assert!(watch.next_n(2).contains(&Message::TcpWrite {
        stream: 1,
        payload: b"hi".into()
    }));
}

#[test]
fn an_answer_sent_before_a_refused_upload_still_arrives() {
    let setup = setup();
    let server = tcp_server(|mut socket| {
        // Closing with unread bytes resets the connection.
        let _ = socket.read(&mut [0; 1]);
        socket.write_all(b"413").unwrap();
    });
    let mut watch = setup.watch();
    watch.open(1, server);
    for _ in 0..20 {
        watch.write(1, &[1; 10_000]);
    }
    assert_eq!(watch.read_to_close(1), b"413");
    assert_eq!(watch.until_ping(1), []);
}

#[test]
fn a_callback_that_panics_ends_its_session() {
    let setup = setup_with(Limits::default(), || panic!("expected by the test"));
    let mut watch = setup.attach(true);
    assert_eq!(watch.receive(), None);
    setup.assert_ends();
}

#[test]
fn a_change_of_the_phone_network_reaches_the_watch() {
    let network = Arc::new(Mutex::new(NetworkState {
        network_type: -1,
        metered: false,
    }));
    let current = network.clone();
    let setup = setup_with(Limits::default(), move || *current.lock().unwrap());
    let mut watch = setup.watch();
    setup.relay.network_changed();
    assert_eq!(watch.until_ping(1), [], "nothing before the handshake");
    watch.send(Message::HandshakeStart { a: 1, body: vec![] });
    watch.send(Message::HandshakeDone { a: 0, body: vec![] });
    let offline = Message::ActiveNetwork(NetworkState {
        network_type: -1,
        metered: false,
    });
    assert_eq!(watch.next_n(2), [Message::handshake_ack(), offline]);

    setup.relay.network_changed();
    assert_eq!(watch.until_ping(2), [], "an unchanged state is not sent");
    *network.lock().unwrap() = WIFI;
    setup.relay.network_changed();
    setup.relay.network_changed();
    assert_eq!(watch.next(), Message::ActiveNetwork(WIFI));
    assert_eq!(watch.until_ping(3), [], "a new state is sent once");
}

#[test]
fn a_slow_watch_gets_a_large_download_whole_and_dns_passes_it() {
    const TOTAL: usize = 8 * 1024 * 1024;
    let setup = setup();
    let mut watch = setup.watch();
    watch.open(3, download_server(TOTAL));
    // Every buffer up to the server fills while the watch reads nothing, and then the loop sleeps.
    setup.assert_sleeps();
    let before = setup.relay.relayed_bytes();
    watch.send(Message::Udp {
        addr: dns_server(),
        payload: b"q".into(),
    });
    let deadline = Instant::now() + PATIENCE;
    while setup.relay.relayed_bytes() < before + 2 {
        assert!(Instant::now() < deadline, "the query was not relayed");
        thread::sleep(Duration::from_millis(1));
    }
    let (mut received, mut dns_after) = (0, None);
    while received < TOTAL {
        match watch.next() {
            Message::TcpWrite { stream: 3, payload } => {
                assert!(payload.iter().all(|byte| *byte == 1));
                received += payload.len();
                if received % (1024 * 1024) < payload.len() {
                    thread::sleep(Duration::from_millis(5));
                }
            }
            Message::Udp { .. } => dns_after = Some(received),
            message => panic!("{message:?}"),
        }
    }
    assert_eq!(received, TOTAL);
    // What the fake Bluetooth socket and the writer held already goes first, but not the lane.
    let dns_after = dns_after.expect("the DNS answer came during the download");
    println!("the DNS answer came after {} KiB of queued download", dns_after / 1024);
    assert!(dns_after < 1024 * 1024);
    assert_eq!(watch.next(), Message::TcpClose { stream: 3 });
    assert_eq!(watch.until_ping(11), []);
}

#[test]
fn a_pull_request_is_answered_up_to_the_limit_only() {
    let setup = setup();
    let mut watch = setup.watch();
    watch.send(Message::PullRequest {
        id: 4,
        bytes: 100 * 1024 * 1024,
    });
    // The probe does not hold back the session: the ping passes it.
    let mut pulled = 0;
    let mut add = |message| match message {
        Message::PullData { id: 4, data } if data.iter().all(|byte| *byte == 0) => pulled += data.len(),
        message => panic!("{message:?}"),
    };
    watch.until_ping(12).into_iter().for_each(&mut add);
    watch.send(Message::PullRequest { id: 5, bytes: 3 });
    loop {
        match watch.next() {
            Message::PullData { id: 5, data } => break assert_eq!(data, [0; 3]),
            message => add(message),
        }
    }
    assert_eq!(pulled, 4 * 1024 * 1024);
}

#[test]
fn a_server_that_ends_its_side_closes_the_stream_after_its_last_byte() {
    let setup = setup();
    let server = tcp_server(|mut socket| {
        socket.write_all(&[9; 100_000]).unwrap();
        socket.shutdown(Shutdown::Write).unwrap();
        // The socket stays half open until the phone closes it.
        let _ = socket.read(&mut [0; 1]);
    });
    let mut watch = setup.watch();
    watch.open(1, server);
    assert_eq!(watch.read_to_close(1), [9; 100_000]);
    watch.send(Message::TcpClose { stream: 1 });
    assert_eq!(watch.until_ping(1), [], "the watch is told once");
}

#[test]
fn writes_sent_before_a_close_reach_a_slow_server() {
    const TOTAL: usize = 6 * 1024 * 1024;
    let (sender, received) = channel();
    let server = tcp_server(move |mut socket| {
        let mut total = 0;
        let mut buffer = [0; 16 * 1024];
        loop {
            match socket.read(&mut buffer) {
                Ok(count) if count > 0 => total += count,
                _ => break,
            }
            if total < 1024 * 1024 {
                thread::sleep(Duration::from_millis(1));
            }
        }
        sender.send(total).unwrap();
    });
    let setup = setup();
    let mut watch = setup.watch();
    watch.open(1, server);
    let (mut sent, mut acks) = (0, 0);
    while sent < TOTAL {
        watch.write(1, &[1; 32 * 1024]);
        sent += 32 * 1024;
        // As the watch does: only some writes are without their ACK.
        while sent / (32 * 1024) - acks > 16 {
            assert_eq!(watch.next(), Message::Ack { stream: 1 });
            acks += 1;
        }
    }
    watch.send(Message::TcpClose { stream: 1 });
    assert_eq!(received.recv_timeout(PATIENCE).unwrap(), TOTAL);
    assert_eq!(watch.read_to_close(1), []);
}

#[test]
fn a_reused_stream_id_belongs_to_the_new_stream() {
    let setup = setup();
    let mut watch = setup.watch();
    watch.open(1, tcp_server(|mut socket| while socket.write_all(&[1; 1024]).is_ok() {}));
    thread::sleep(Duration::from_millis(100));
    watch.open(
        1,
        tcp_server(|mut socket| {
            let _ = socket.write_all(b"\x02new");
        }),
    );
    // Bluetooth already holds some of the old stream. After the new one starts, nothing of it follows.
    let data = watch.read_to_close(1);
    let new = data.iter().position(|byte| *byte == 2).expect("the new stream arrives");
    assert_eq!(&data[new..], b"\x02new");
    assert_eq!(watch.until_ping(1), [], "one TCP_CLOSE for the new stream, none for the old one");
}

#[test]
fn close_ends_a_busy_session_and_refuses_new_ones() {
    let setup = setup();
    let mut watch = setup.watch();
    let (download, echo, dns) = (download_server(usize::MAX), echo_server(), dns_server());
    let (silent, _keep) = silent_server();
    for stream in 0..20 {
        watch.open(stream, download);
        watch.open(100 + stream, echo);
        watch.write(100 + stream, &[1; 10_000]);
        watch.send(Message::UdpV2 {
            src: source(stream as u16 + 1),
            dst: dns,
            x: 0,
            payload: vec![1],
        });
    }
    watch.open(200, silent);
    watch.send(Message::PullRequest { id: 1, bytes: u32::MAX });
    // The watch reads nothing, so the writer is blocked in a write when the end comes.
    thread::sleep(Duration::from_millis(100));
    let start = Instant::now();
    setup.relay.close();
    setup.assert_ends();
    assert!(start.elapsed() < Duration::from_secs(2), "{:?}", start.elapsed());
    assert_eq!(setup.relay.active_sessions(), 0);

    let (mut late, peer) = setup.peer();
    assert!(!setup.relay.accept(peer, true));
    assert_eq!(late.receive(), None);
    assert!(matches!(setup.events.recv_timeout(PATIENCE), Ok(Event::SessionRejected { .. })));
}

#[test]
fn parallel_downloads_share_the_link() {
    let setup = setup();
    let mut watch = setup.watch();
    let server = download_server(usize::MAX);
    for stream in 0..30 {
        watch.open(stream, server);
    }
    // Every stream has data in the system's buffers now, so only the relay decides who is next.
    setup.assert_sleeps();
    let mut bytes = BTreeMap::new();
    let mut total = 0;
    while total < 30 * 160 * 1024 {
        if let Message::TcpWrite { stream, payload } = watch.next() {
            total += payload.len();
            *bytes.entry(stream).or_insert(0) += payload.len();
        }
    }
    let fair = total / 30;
    assert!(bytes.len() == 30 && bytes.values().all(|count| *count > fair / 2), "{bytes:?}");
}

#[test]
fn throughput() {
    const TOTAL: usize = 64 * 1024 * 1024;
    let rate = |start: Instant| TOTAL as f64 / 1e6 / start.elapsed().as_secs_f64();
    let setup = setup();
    let mut watch = setup.watch();
    let start = Instant::now();
    watch.open(1, download_server(TOTAL));
    assert_eq!(watch.read_to_close(1).len(), TOTAL);
    println!("download: {:.0} MB/s", rate(start));

    let sink = tcp_server(|mut socket| {
        let _ = io::copy(&mut socket, &mut io::sink());
    });
    let start = Instant::now();
    watch.open(2, sink);
    let writes = TOTAL / (32 * 1024);
    for sent in 0..writes {
        watch.write(2, &[1; 32 * 1024]);
        if sent >= 16 {
            assert_eq!(watch.next(), Message::Ack { stream: 2 });
        }
    }
    assert!(watch.next_n(16).iter().all(|message| *message == Message::Ack { stream: 2 }));
    println!("upload: {:.0} MB/s", rate(start));
}
