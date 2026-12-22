use std::collections::BTreeSet;
use std::io;
use std::net::TcpListener;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::time::Instant;

use openbridge_transport::fakewatch::{tcp_stream, FakeLinks, TcpLinks};
use openbridge_transport::testkit::WATCH;

use super::*;

const MS: Duration = Duration::from_millis(1);

struct Fixture {
    session: Session,
    links: Arc<FakeLinks>,
    heard: Arc<Heard>,
}

fn describe(state: &SessionState) -> String {
    match state {
        SessionState::Idle => "idle".into(),
        SessionState::Connecting { attempt, handshake } => format!("connecting {attempt} {handshake}"),
        SessionState::Connected { peer_node, .. } => format!("connected {}", peer_node.as_deref().unwrap_or("-")),
        SessionState::Reconnecting { attempt, delay, reason } => {
            format!("reconnecting {attempt} {} {reason}", delay.as_millis())
        }
        SessionState::Failed { reason, .. } => format!("failed {reason}"),
    }
}

fn session(heard: &Arc<Heard>) -> Session {
    let states = heard.clone();
    Session::new(SessionConfig {
        identity: Arc::new(|| NodeIdentity::new("0b1d9e00")),
        seq_ids: Arc::new(|_| 0),
        rpc_sequence: None,
        listener: Arc::new(Recorder {
            heard: heard.clone(),
            on_rpc: None,
        }),
        on_state: Arc::new(move |state| states.add(describe(state))),
        log: Arc::new(|_, _| {}),
    })
}

fn fixture() -> Fixture {
    let heard = Arc::new(Heard::default());
    Fixture {
        session: session(&heard),
        links: FakeLinks::new(),
        heard,
    }
}

fn quick() -> ConnectOptions {
    let reconnect = ReconnectPolicy {
        initial_delay: 5 * MS,
        max_delay: 20 * MS,
        ..Default::default()
    };
    ConnectOptions {
        reconnect,
        ..Default::default()
    }
}

impl Fixture {
    fn connect(&self, options: ConnectOptions) {
        assert!(self.session.connect(self.links.clone(), options));
    }
    fn opens(&self) -> u32 {
        self.links.opens.load(Ordering::SeqCst)
    }
    fn wait_idle(&self) {
        assert!(
            self.session.wait_for(PATIENCE, |s| *s == SessionState::Idle).is_some(),
            "{:?}",
            self.session.state()
        );
    }
    fn wait_failed(&self) -> String {
        match self.session.wait_for(PATIENCE, |s| matches!(s, SessionState::Failed { .. })) {
            Some(SessionState::Failed { reason, .. }) => reason,
            _ => panic!("the session did not fail: {:?}", self.session.state()),
        }
    }
    fn states(&self) -> Vec<String> {
        let states = ["idle", "connecting", "connected", "reconnecting", "failed"];
        self.heard
            .all()
            .into_iter()
            .filter(|e| states.contains(&e.split(' ').next().unwrap()))
            .collect()
    }
}

#[test]
fn a_session_connects_and_ends() {
    let f = fixture();
    assert_eq!(f.session.state(), SessionState::Idle);
    f.connect(ConnectOptions {
        handshake: HandshakeConfig {
            peer_version: Some(7),
            sync_start_version: 3,
            ..Default::default()
        },
        ..quick()
    });
    assert!(!f.session.connect(f.links.clone(), quick()), "one run at a time");
    let mut watch = f.links.next_watch();
    f.heard.wait("connecting 1 true", 1);
    assert!(f.session.connection().is_none(), "not before the handshake");
    let (connect, sync) = watch.handshake();
    assert_eq!(
        (connect.id.as_deref(), connect.peer_version, connect.is_migrating),
        (Some("0b1d9e00"), Some(7), None)
    );
    assert_eq!(sync.version, Some(3));
    f.heard.wait("connected", 1);
    let conn = f.session.connection().unwrap();
    assert_eq!(conn.peer_node_id().as_deref(), Some(WATCH));
    assert!(f.session.state().is_active());

    f.session.disconnect();
    f.wait_idle();
    f.heard.wait("idle", 1);
    assert!(f.session.connection().is_none() && !conn.is_open());
    assert_eq!(watch.read_to_end(), []);
    assert_eq!(
        f.states(),
        ["connecting 1 false", "connecting 1 true", "connected 73be8fe4", "idle"]
    );
    assert_eq!(f.opens(), 1);
    // And again.
    f.connect(quick());
    f.links.next_watch().handshake();
    f.heard.wait("connected", 2);
}

#[test]
fn a_dropped_link_is_opened_again() {
    let f = fixture();
    f.connect(ConnectOptions {
        retry_first: false,
        ..quick()
    });
    let mut watch = f.links.next_watch();
    watch.handshake();
    f.heard.wait("connected", 1);
    watch.close();
    assert_eq!(
        f.heard.wait("reconnecting", 1),
        ["reconnecting 2 5 The watch closed the connection."]
    );
    f.links.next_watch().handshake();
    f.heard.wait("connected", 2);
    assert_eq!(f.opens(), 2);
}

#[test]
fn a_listener_hears_the_end_before_the_next_connection() {
    let f = fixture();
    f.connect(quick());
    for _ in 0..3 {
        let mut watch = f.links.next_watch();
        watch.handshake();
        f.heard.wait("connected", 1);
    }
    f.heard.wait("handshake", 3);
    let order: Vec<_> = f
        .heard
        .all()
        .into_iter()
        .filter(|e| e.starts_with("handshake") || e == "disconnected")
        .take(5)
        .collect();
    let (up, down) = ("handshake 73be8fe4", "disconnected");
    assert_eq!(order, [up, down, up, down, up]);
}

#[test]
fn failures_back_off_and_end_at_the_limit() {
    let f = fixture();
    f.links.fail.store(100, Ordering::SeqCst);
    let mut options = quick();
    options.reconnect.max_attempts = Some(4);
    f.connect(options);
    let no_answer = "The watch did not answer. It may be off or out of range.";
    assert_eq!(f.wait_failed(), format!("{no_answer} OpenBridge gave up after 4 attempts."));
    let waits: Vec<_> = f.states().into_iter().filter(|s| s.starts_with("reconnecting")).collect();
    assert_eq!(
        waits,
        [(2, 5), (3, 10), (4, 20)].map(|(n, ms)| format!("reconnecting {n} {ms} {no_answer}"))
    );
    assert_eq!(f.opens(), 4);
    // Disconnect clears the failure.
    f.session.disconnect();
    assert_eq!(f.session.state(), SessionState::Idle);
}

#[test]
fn only_a_connection_that_lasts_ends_the_row_of_failures() {
    for (stable_after, delays) in [(Duration::from_secs(10), ["5", "10", "20"]), (Duration::ZERO, ["5", "5", "5"])] {
        let f = fixture();
        let mut options = quick();
        options.reconnect.stable_after = stable_after;
        f.connect(options);
        for n in 1..=3 {
            f.links.next_watch().handshake();
            f.heard.wait("reconnecting", n);
        }
        let heard = f.heard.wait("reconnecting", 3);
        let seen: Vec<_> = heard.iter().take(3).map(|s| s.split(' ').nth(2).unwrap()).collect();
        assert_eq!(seen, delays);
    }
}

#[test]
fn a_silent_watch_fails_the_attempt() {
    let f = fixture();
    let handshake = HandshakeConfig {
        handshake_timeout_millis: Some(50),
        ..Default::default()
    };
    f.connect(ConnectOptions {
        handshake,
        retry_first: false,
        ..quick()
    });
    let _watch = f.links.next_watch();
    assert_eq!(f.wait_failed(), "The watch did not answer the greeting within 0.05 seconds.");
    assert_eq!(f.opens(), 1);
}

#[test]
fn a_disabled_policy_does_not_reconnect() {
    let f = fixture();
    let mut options = quick();
    options.reconnect.enabled = false;
    f.connect(options);
    f.links.next_watch().handshake();
    assert_eq!(f.wait_failed(), "The watch closed the connection.");
}

/// Its `open` blocks until it is cancelled or released.
#[derive(Default)]
struct Blocking {
    opening: AtomicBool,
    done: Mutex<bool>,
    changed: Condvar,
    ignores_cancel: bool,
}

impl Blocking {
    fn release(&self) {
        *self.done.lock().unwrap() = true;
        self.changed.notify_all();
    }
}

impl LinkFactory for Blocking {
    fn describe(&self) -> String {
        "blocking".into()
    }
    fn open(&self) -> io::Result<Stream> {
        self.opening.store(true, Ordering::SeqCst);
        let done = self.done.lock().unwrap();
        drop(self.changed.wait_timeout_while(done, PATIENCE, |d| !*d).unwrap());
        Err(io::Error::other("cancelled"))
    }
    fn cancel(&self) {
        if !self.ignores_cancel {
            self.release();
        }
    }
}

#[test]
fn a_disconnect_cancels_an_open_that_blocks() {
    let f = fixture();
    let links = Arc::new(Blocking::default());
    let start = Instant::now();
    f.session.connect(links.clone(), quick());
    while !links.opening.load(Ordering::SeqCst) {
        std::thread::yield_now();
    }
    f.session.disconnect();
    f.wait_idle();
    assert!(start.elapsed() < Duration::from_secs(2));
}

#[test]
fn a_run_keeps_its_place_until_its_thread_ends() {
    let f = fixture();
    let links = Arc::new(Blocking {
        ignores_cancel: true,
        ..Default::default()
    });
    f.session.connect(links.clone(), quick());
    while !links.opening.load(Ordering::SeqCst) {
        std::thread::yield_now();
    }
    f.session.disconnect();
    assert!(!f.session.connect(f.links.clone(), quick()));
    links.release();
    f.wait_idle();
    f.connect(quick());
}

#[test]
fn a_wait_can_be_ended_or_skipped() {
    let f = fixture();
    f.links.fail.store(1, Ordering::SeqCst);
    let mut options = quick();
    (options.reconnect.initial_delay, options.reconnect.max_delay) = (PATIENCE * 10, PATIENCE * 10);
    f.connect(options.clone());
    f.heard.wait("reconnecting", 1);
    // A bounce is for an open link.
    f.session.bounce(Duration::ZERO);
    std::thread::sleep(QUIET);
    assert_eq!(f.opens(), 1);
    f.session.retry_now();
    f.links.next_watch().handshake();
    f.heard.wait("reconnecting", 2);

    f.session.disconnect();
    f.wait_idle();
    assert_eq!(f.opens(), 2);
}

#[test]
fn a_bounce_opens_a_new_link_in_the_same_run() {
    let f = fixture();
    f.connect(quick());
    let mut first = f.links.next_watch();
    first.handshake();
    f.heard.wait("connected", 1);
    first.open_channel(5, "/x", &example());
    let start = Instant::now();
    f.session.bounce(60 * MS);
    // The watch hears of it first.
    assert_eq!(first.read_channel().channel_control_request.unwrap().r#type, Some(3));
    assert_eq!(first.read_to_end(), []);
    let mut second = f.links.next_watch();
    assert!(start.elapsed() >= 60 * MS);
    second.handshake();
    f.heard.wait("connected", 2);
    let expected = [
        "connecting 1 false",
        "connecting 1 true",
        "connected 73be8fe4",
        "reconnecting 2 60 The connection is starting again.",
        "connecting 2 false",
        "connecting 2 true",
        "connected 73be8fe4",
    ];
    assert_eq!(f.states(), expected);
}

#[test]
fn a_disconnect_ends_the_pause_of_a_bounce() {
    let f = fixture();
    f.connect(quick());
    f.links.next_watch().handshake();
    // The dropped watch end counts as a lost link, so wait for the next one and keep it.
    let mut watch = f.links.next_watch();
    watch.handshake();
    f.heard.wait("connected", 2);
    f.session.bounce(PATIENCE * 10);
    f.heard.wait("reconnecting 3 50000", 1);
    f.session.retry_now();
    std::thread::sleep(QUIET);
    assert_eq!(f.opens(), 2, "the pause is what the caller asked for");
    f.session.disconnect();
    f.wait_idle();
}

#[test]
fn a_retry_asked_during_a_failing_attempt_skips_the_wait() {
    /// The first open blocks and fails. The second one is what the test waits for.
    struct Links(Blocking, Arc<FakeLinks>);
    impl LinkFactory for Links {
        fn describe(&self) -> String {
            "slow".into()
        }
        fn open(&self) -> io::Result<Stream> {
            if self.0.opening.load(Ordering::SeqCst) {
                self.1.open()
            } else {
                self.0.open()
            }
        }
        fn cancel(&self) {
            self.0.cancel();
        }
    }
    let f = fixture();
    let links = Arc::new(Links(Blocking::default(), f.links.clone()));
    let mut options = quick();
    (options.reconnect.initial_delay, options.reconnect.max_delay) = (PATIENCE * 10, PATIENCE * 10);
    f.session.connect(links.clone(), options);
    while !links.0.opening.load(Ordering::SeqCst) {
        std::thread::yield_now();
    }
    f.session.retry_now();
    f.session.retry_now();
    links.0.release();
    // Only one wait is skipped, however often it was asked.
    f.links.next_watch().handshake();
    f.heard.wait("reconnecting 3 ", 1);
    std::thread::sleep(QUIET);
    assert_eq!(f.opens(), 1);
}

struct Refused(io::ErrorKind, AtomicU32);

impl LinkFactory for Refused {
    fn describe(&self) -> String {
        "refused".into()
    }
    fn open(&self) -> io::Result<Stream> {
        self.1.fetch_add(1, Ordering::SeqCst);
        Err(io::Error::new(self.0, "BLUETOOTH_CONNECT"))
    }
    fn cancel(&self) {}
}

#[test]
fn a_missing_permission_ends_the_run() {
    let f = fixture();
    let links = Arc::new(Refused(io::ErrorKind::PermissionDenied, AtomicU32::new(0)));
    f.session.connect(links.clone(), quick());
    assert_eq!(
        f.wait_failed(),
        "OpenBridge does not have the permission to connect (BLUETOOTH_CONNECT)."
    );
    assert_eq!(links.1.load(Ordering::SeqCst), 1);
}

#[test]
fn a_panic_of_the_factory_fails_the_run() {
    struct Broken;
    impl LinkFactory for Broken {
        fn describe(&self) -> String {
            "broken".into()
        }
        fn open(&self) -> io::Result<Stream> {
            panic!("a bug")
        }
        fn cancel(&self) {}
    }
    let f = fixture();
    f.session.connect(Arc::new(Broken), quick());
    assert_eq!(f.wait_failed(), "OpenBridge had an internal error (a bug).");
}

#[test]
fn a_state_listener_may_call_the_session() {
    let slot: Arc<Mutex<Option<Arc<Session>>>> = Arc::default();
    let heard = Arc::new(Heard::default());
    let links = FakeLinks::new();
    links.fail.store(1, Ordering::SeqCst);
    let on_state = {
        let (slot, heard, links) = (slot.clone(), heard.clone(), links.clone());
        Arc::new(move |state: &SessionState| {
            heard.add(describe(state));
            let session = slot.lock().unwrap().clone();
            if let (SessionState::Failed { .. }, Some(session)) = (state, session) {
                assert!(session.connect(links.clone(), quick()));
            }
        })
    };
    let session = Arc::new(Session::new(SessionConfig {
        identity: Arc::new(|| NodeIdentity::new("0b1d9e00")),
        seq_ids: Arc::new(|_| 0),
        rpc_sequence: None,
        listener: Arc::new(Recorder::default()),
        on_state,
        log: Arc::new(|_, _| {}),
    }));
    *slot.lock().unwrap() = Some(session.clone());
    session.connect(
        links.clone(),
        ConnectOptions {
            retry_first: false,
            ..quick()
        },
    );
    links.next_watch().handshake();
    heard.wait("connected", 1);
    assert_eq!(heard.wait("failed", 1).len(), 1);
    slot.lock().unwrap().take();
}

#[test]
fn frames_are_tapped_in_the_format_of_the_dumps() {
    let f = fixture();
    let lines = Arc::new(Heard::default());
    let id = {
        let lines = lines.clone();
        f.session.add_frame_listener(Arc::new(move |event| {
            let kind = event
                .describe(2000)
                .split(" > ")
                .nth(1)
                .unwrap_or_default()
                .split('=')
                .next()
                .unwrap()
                .to_string();
            assert_eq!(event.csv_line().split(',').nth(3).unwrap().len(), event.payload.len() * 2);
            lines.add(format!("{} {} {} {kind}", event.session, event.seq, event.direction));
        }))
    };
    f.connect(quick());
    let mut watch = f.links.next_watch();
    watch.handshake();
    lines.wait("1 4", 1);
    assert_eq!(
        lines.all(),
        ["1 1 TX connect", "1 2 RX connect", "1 3 TX sync_start", "1 4 RX sync_start"]
    );
    f.session.remove_frame_listener(id);
    watch.rpc("/quiet", &[], &example());
    watch.read();
    assert_eq!(lines.all().len(), 4);
}

// ---- phone transfers

fn transfer_options() -> ConnectOptions {
    ConnectOptions {
        transfer_accounts: Some(BTreeSet::from(["watch@example.test".into()])),
        ..quick()
    }
}

fn account(operation: Operation, names: &[&str]) -> RootMessage {
    let accounts = names.iter().map(|n| WatchAccount { name: Some(n.to_string()) }).collect();
    let account_match = Some(AccountMatch {
        operation: Some(operation as i32),
        accounts,
    });
    RootMessage {
        control_message: Some(ControlMessage {
            r#type: Some(5),
            account_match,
        }),
        ..Default::default()
    }
}

/// The watch's side up to the phone's question for the accounts.
fn migrating_hello(watch: &mut FakeWatch) {
    assert_eq!(watch.read().connect.unwrap().is_migrating, Some(true));
    let connect = Connect {
        is_migrating: Some(true),
        ..FakeWatch::hello()
    };
    watch.send(RootMessage {
        connect: Some(connect),
        ..Default::default()
    });
    assert_eq!(watch.read(), account(Operation::GetAccounts, &[]));
}

fn accept_transfer(watch: &mut FakeWatch) {
    watch.send(account(Operation::AccountsResponse, &["watch@example.test"]));
    // An empty list keeps every account of the watch.
    assert_eq!(watch.read(), account(Operation::RemoveAccounts, &[]));
    watch.send(account(Operation::RemoveAccountsConfirm, &[]));
    // Nothing reaches the listener before the sync.
    watch.rpc("/early", &[], &example());
    assert_eq!(watch.try_read(QUIET), None);
    watch.send(RootMessage {
        sync_start: Some(SyncStart {
            version: Some(2),
            ..Default::default()
        }),
        ..Default::default()
    });
    assert_eq!(watch.read().sync_start.unwrap().version, Some(2));
}

#[test]
fn a_transfer_checks_the_accounts_and_then_reconnects_as_usual() {
    let f = fixture();
    let frames = Arc::new(Heard::default());
    let tapped = frames.clone();
    f.session.add_frame_listener(Arc::new(move |e| tapped.add(e.csv_line())));
    f.connect(transfer_options());
    let mut watch = f.links.next_watch();
    migrating_hello(&mut watch);
    // A bounce would make the watch start the transfer again.
    f.session.bounce(Duration::ZERO);
    assert!(f.session.connection().is_none());
    accept_transfer(&mut watch);
    f.heard.wait("connected", 1);
    f.heard.wait("sync 2", 1);
    assert!(!f.heard.all().iter().any(|e| e.starts_with("rpc")));
    assert!(frames.all().is_empty(), "the account check stays out of the logs");
    watch.close();

    let mut watch = f.links.next_watch();
    let (connect, _) = watch.handshake();
    assert_eq!(connect.is_migrating, None);
    f.heard.wait("connected", 2);
    assert!(!frames.all().is_empty());
}

#[test]
fn a_watch_that_still_clears_its_transfer_gets_a_moment() {
    let f = fixture();
    f.connect(transfer_options());
    let mut watch = f.links.next_watch();
    migrating_hello(&mut watch);
    accept_transfer(&mut watch);
    f.heard.wait("connected", 1);
    watch.close();
    let mut late = f.links.next_watch();
    let connect = Connect {
        is_migrating: Some(true),
        ..FakeWatch::hello()
    };
    late.send(RootMessage {
        connect: Some(connect),
        ..Default::default()
    });
    f.links.next_watch().handshake();
    f.heard.wait("connected", 2);
}

#[test]
fn a_transfer_that_the_watch_drops_is_tried_once_more() {
    let f = fixture();
    f.connect(transfer_options());
    migrating_hello(&mut f.links.next_watch());
    let mut second = f.links.next_watch();
    migrating_hello(&mut second);
    accept_transfer(&mut second);
    f.heard.wait("connected", 1);
    assert_eq!(f.opens(), 2);

    let f = fixture();
    f.connect(transfer_options());
    migrating_hello(&mut f.links.next_watch());
    migrating_hello(&mut f.links.next_watch());
    assert_eq!(
        f.wait_failed(),
        "The watch closed the connection before the handshake was complete."
    );
    assert_eq!(f.opens(), 2);
}

#[test]
fn a_refused_transfer_is_not_tried_again() {
    let other_type = ControlMessage {
        r#type: Some(1),
        account_match: None,
    };
    let no_match = ControlMessage {
        r#type: Some(5),
        account_match: None,
    };
    let mismatch = "The accounts you entered do not match all the accounts on the watch.";
    let cancelled = "The watch refused or cancelled the phone transfer.";
    let control = |c| RootMessage {
        control_message: Some(c),
        ..Default::default()
    };
    for (answer, reason) in [
        (
            account(Operation::AccountsResponse, &["watch@example.test", "other@example.test"]),
            mismatch,
        ),
        (account(Operation::AccountsResponse, &[]), mismatch),
        (account(Operation::Cancel, &[]), cancelled),
        (account(Operation::RemoveAccountsConfirm, &[]), cancelled),
        (control(other_type), "The watch ended the phone transfer."),
        (control(no_match), "The watch sent an incomplete account check."),
    ] {
        let f = fixture();
        f.connect(transfer_options());
        let mut watch = f.links.next_watch();
        migrating_hello(&mut watch);
        watch.send(answer);
        assert_eq!(f.wait_failed(), reason);
        assert_eq!(watch.read_to_end(), [], "nothing more is sent to the watch");
        assert_eq!(f.opens(), 1);
    }
}

#[test]
fn the_wrong_mode_ends_the_run() {
    let f = fixture();
    f.connect(quick());
    let mut watch = f.links.next_watch();
    let connect = Connect {
        is_migrating: Some(true),
        ..FakeWatch::hello()
    };
    watch.send(RootMessage {
        connect: Some(connect),
        ..Default::default()
    });
    assert_eq!(f.wait_failed(), "The watch is waiting for a phone transfer.");

    let f = fixture();
    f.connect(transfer_options());
    let mut watch = f.links.next_watch();
    watch.send(RootMessage {
        connect: Some(FakeWatch::hello()),
        ..Default::default()
    });
    assert_eq!(f.wait_failed(), "The watch is not in phone transfer mode.");
    assert_eq!(f.opens(), 1);
}

#[test]
fn a_session_runs_over_tcp() {
    let server = TcpListener::bind("127.0.0.1:0").unwrap();
    let address = server.local_addr().unwrap().to_string();
    let heard = Arc::new(Heard::default());
    let session = session(&heard);
    session.connect(Arc::new(TcpLinks(address)), quick());
    for n in 1..=2 {
        let mut watch = FakeWatch::new(tcp_stream(server.accept().unwrap().0).unwrap());
        watch.handshake();
        heard.wait("connected", n);
        session.connection().unwrap().send_rpc("/echo", b"ping", &example(), None).unwrap();
        assert_eq!(watch.read_rpc().raw_data.unwrap(), b"ping");
        watch.rpc("/echo", b"pong", &example());
        heard.wait("rpc /echo", n);
    }
}
