use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc;
use std::thread;
use std::time::Instant;

use openbridge_transport::connection::{MAX_QUEUED_BATCHES, MAX_QUEUED_BYTES};
use openbridge_transport::digest::digest;
use openbridge_transport::fakewatch::whole_piece;
use openbridge_transport::testkit::WATCH;
use prost::Message;

use super::*;

fn table(sync: &SyncStart) -> Vec<(&str, i64)> {
    sync.sync_table
        .iter()
        .map(|e| (e.key.as_deref().unwrap(), e.value.unwrap()))
        .collect()
}

#[test]
fn the_phone_speaks_first_and_answers_the_hello_with_its_sync_table() {
    let mut pair = Pair::start(|_| {}, None);
    let hello = pair.watch.read().connect.unwrap();
    assert_eq!(
        (hello.id.as_deref(), hello.unknown4, hello.peer_version),
        (Some(PHONE), Some(3), Some(1))
    );
    assert_eq!(pair.watch.try_read(QUIET), None);
    assert!(!pair.phone.is_established());
    // Without a target the watch would close the link.
    assert_eq!(pair.phone.send_rpc("/early", &[], &example(), None), Err(Closed));

    pair.watch.send(RootMessage {
        connect: Some(FakeWatch::hello()),
        ..Default::default()
    });
    let sync = pair.watch.read().sync_start.unwrap();
    assert_eq!((sync.version, sync.received_seq_id), (Some(2), Some(-1)));
    assert_eq!(table(&sync), [("cloud", 1), (PHONE, 7), (WATCH, 3)]);
    pair.heard.wait("established", 1);
    assert!(pair.phone.is_established());
    assert_eq!(pair.phone.peer_node_id().as_deref(), Some(WATCH));
    assert_eq!((pair.phone.advertised_seq_id(PHONE), pair.phone.advertised_seq_id(WATCH)), (7, 3));

    let sync = SyncStart {
        version: Some(9),
        ..Default::default()
    };
    pair.watch.send(RootMessage {
        sync_start: Some(sync),
        ..Default::default()
    });
    pair.heard.wait("sync 9", 1);
    let phone = pair.phone.clone();
    pair.end();
    assert!(!phone.is_open());
    assert_eq!(phone.send_rpc("/late", &[], &example(), None), Err(Closed));
}

#[test]
fn the_handshake_settings_change_the_exchange() {
    // The peer speaks first, and the table has no cloud entry.
    let mut pair = Pair::start(
        |c| {
            c.send_connect_first = false;
            c.cloud_seq_id = None;
            c.sync_start_version = 3;
            c.heartbeat_after_handshake = true;
        },
        None,
    );
    assert_eq!(pair.watch.try_read(QUIET), None);
    pair.watch.send(RootMessage {
        connect: Some(FakeWatch::hello()),
        ..Default::default()
    });
    assert_eq!(pair.watch.read().connect.unwrap().id.as_deref(), Some(PHONE));
    let sync = pair.watch.read().sync_start.unwrap();
    assert_eq!((sync.version, table(&sync)), (Some(3), vec![(PHONE, 7), (WATCH, 3)]));
    assert!(pair.watch.read().heartbeat.is_some());
    pair.end();

    let mut quiet = Pair::start(|c| c.send_sync_start = false, None);
    quiet.watch.read();
    quiet.watch.send(RootMessage {
        connect: Some(FakeWatch::hello()),
        ..Default::default()
    });
    quiet.heard.wait("established", 1);
    assert_eq!(quiet.watch.try_read(QUIET), None);
    quiet.end();
}

#[test]
fn a_peer_in_the_other_transfer_mode_ends_the_connection() {
    let mut pair = Pair::start(|_| {}, None);
    pair.watch.read();
    let connect = Connect {
        is_migrating: Some(true),
        ..FakeWatch::hello()
    };
    pair.watch.send(RootMessage {
        connect: Some(connect),
        ..Default::default()
    });
    assert_eq!(pair.heard.wait("end", 1), ["end TransferMode { peer: true }"]);
    assert_eq!(pair.watch.read_to_end(), []);
    pair.end();
}

#[test]
fn messages_reach_the_listener_in_order_and_an_rpc_is_answered_with_a_heartbeat() {
    let mut pair = Pair::connected();
    pair.watch.rpc("/one", &[1], &example());
    pair.watch.data_item(SetDataItem {
        uri: Some("wear://w/x".into()),
        ..Default::default()
    });
    let fetch = FetchAsset {
        asset_name: Some("d".into()),
        ..Default::default()
    };
    pair.watch.send(RootMessage {
        fetch_asset: Some(fetch),
        ..Default::default()
    });
    // For another node: not delivered, and still answered.
    let elsewhere = Request {
        path: Some("/other".into()),
        target_node_id: Some("third".into()),
        ..Default::default()
    };
    pair.watch.send(RootMessage {
        rpc_request: Some(elsewhere),
        ..Default::default()
    });
    let ours = Request {
        path: Some("/two".into()),
        target_node_id: Some(PHONE.into()),
        ..Default::default()
    };
    pair.watch.send(RootMessage {
        rpc_request: Some(ours),
        ..Default::default()
    });
    pair.heard.wait("rpc /two", 1);
    let heard = pair.heard.all();
    assert_eq!(
        heard,
        [
            "handshake 73be8fe4",
            "established",
            "sync 2",
            "rpc /one",
            "item wear://w/x",
            "fetch d",
            "rpc /two"
        ]
    );
    for _ in 0..3 {
        assert!(pair.watch.read().heartbeat.is_some());
    }
    pair.end();

    let mut silent = Pair::connected_with(|c| c.heartbeat_after_rpc = false, None);
    silent.watch.rpc("/one", &[], &example());
    silent.heard.wait("rpc", 1);
    assert_eq!(silent.watch.try_read(QUIET), None);
    silent.end();
}

#[test]
fn an_rpc_has_the_fields_the_watch_requires() {
    let pair = Pair::connected();
    let sent = pair.phone.send_rpc("/ping", &[1, 2], &AppKey::default(), None).unwrap();
    let expected = Request {
        request_id: Some(1),
        package_name: Some(String::new()),
        signature_digest: Some(String::new()),
        target_node_id: Some(WATCH.into()),
        unknown5: Some(0),
        path: Some("/ping".into()),
        raw_data: Some(vec![1, 2]),
        source_node_id: Some(PHONE.into()),
        generation: Some(1),
        ..Default::default()
    };
    assert_eq!(sent, expected);
    assert_eq!(pair.watch.read_rpc(), expected);
    pair.end();
}

#[test]
fn a_sequence_numbers_the_rpcs_of_every_connection() {
    let store = MemoryStore::default();
    let sequence = Arc::new(RpcSequence::new(&store));
    let mut seen = Vec::new();
    for _ in 0..2 {
        let pair = Pair::connected_with(|c| c.rpc_sequence = Some(sequence.clone()), None);
        for path in ["/a", "/b"] {
            pair.phone.send_rpc(path, &[], &example(), None).unwrap();
            let rpc = pair.watch.read_rpc();
            seen.push((rpc.generation.unwrap(), rpc.request_id.unwrap()));
        }
        // An RPC on a closed connection takes no number: a gap makes the watch wait for 20 seconds.
        let phone = pair.phone.clone();
        pair.end();
        assert_eq!(phone.send_rpc("/late", &[], &example(), None), Err(Closed));
    }
    assert_eq!(seen, [(2, 1), (2, 2), (2, 3), (2, 4)]);
}

#[test]
fn concurrent_senders_keep_the_stream_whole_and_the_ids_in_order() {
    const THREADS: usize = 8;
    const EACH: usize = 150;
    let sequence = Arc::new(RpcSequence::new(&MemoryStore::default()));
    let pair = Pair::connected_with(
        |c| {
            c.max_outbound_piece = Some(64);
            c.rpc_sequence = Some(sequence);
        },
        None,
    );
    thread::scope(|scope| {
        for t in 0..THREADS {
            let phone = &pair.phone;
            scope.spawn(move || {
                for i in 0..EACH {
                    phone.send_rpc(&format!("/{t}"), &vec![i as u8; i], &example(), None).unwrap();
                }
            });
        }
    });
    let mut next = [0; THREADS];
    for id in 1..=THREADS * EACH {
        let rpc = pair.watch.read_rpc();
        assert_eq!(rpc.request_id, Some(id as i32));
        let thread: usize = rpc.path.unwrap()[1..].parse().unwrap();
        assert_eq!(rpc.raw_data.unwrap(), vec![next[thread] as u8; next[thread]]);
        next[thread] += 1;
    }
    assert_eq!(next, [EACH; THREADS]);
    pair.end();
}

#[test]
fn assets_go_both_ways() {
    let mut pair = Pair::connected();
    let data: Vec<u8> = (0..30_000u32).map(|i| (i * 7) as u8).collect();
    assert_eq!(pair.phone.send_asset(&data, &[example()]).unwrap(), digest(&data));
    let (asset, owners) = pair.watch.read_asset();
    assert_eq!((asset.data, owners), (data.clone(), vec![example()]));
    pair.phone.send_asset(&[], &[]).unwrap();
    assert_eq!(pair.watch.read_asset().0.data, []);

    let name = pair.watch.asset(&data, &[example()]);
    assert_eq!(pair.heard.wait("asset", 1), [format!("asset {name} 30000")]);
    assert_eq!(pair.watch.read().ack_asset.unwrap().digest, Some(name));

    // A wrong digest is reported and not acknowledged.
    let piece = FilePiece {
        file_name: Some("f".into()),
        final_piece: Some(true),
        digest: Some("wrong".into()),
        piece: None,
    };
    pair.watch.send(RootMessage {
        file_piece: Some(piece),
        ..Default::default()
    });
    assert_eq!(pair.heard.wait("problem", 1), ["problem Asset"]);
    assert_eq!(pair.watch.try_read(QUIET), None);
    pair.end();
}

#[test]
fn malformed_input_is_reported_and_the_session_goes_on() {
    let mut pair = Pair::start(
        |c| {
            c.max_frame = 1024;
            c.max_skipped_frame = 1 << 20;
        },
        None,
    );
    pair.watch.read();
    let hello = RootMessage {
        connect: Some(FakeWatch::hello()),
        ..Default::default()
    };
    pair.watch.send_frame(&[0x7f; 5000]);
    pair.watch.send_frame(&[0x0a, 0x10, 1]);
    pair.watch.send_frame(&[]);
    let mut cut = whole_piece(&hello);
    cut.data.as_mut().unwrap().truncate(10);
    pair.watch.send_frame(&cut.encode_to_vec());
    let second = MessagePiece {
        this_piece: Some(2),
        total_pieces: Some(2),
        queue_id: Some(9),
        ..whole_piece(&hello)
    };
    pair.watch.send_frame(&second.encode_to_vec());
    pair.watch.send_frame(&[0xff, 0xff, 0xff]);
    pair.watch.send(hello);
    pair.heard.wait("established", 1);
    let kinds = [
        "OversizedFrame",
        "MalformedPiece",
        "MalformedPiece",
        "MalformedMessage",
        "MalformedPiece",
        "MalformedPiece",
    ];
    assert_eq!(pair.heard.wait("problem", 6), kinds.map(|k| format!("problem {k}")));

    // A message with only an unknown field is nothing to report.
    pair.watch.send_frame(
        &MessagePiece {
            data: Some(vec![0x78, 1]),
            ..Default::default()
        }
        .encode_to_vec(),
    );
    pair.watch.rpc("/after", &[], &example());
    pair.heard.wait("rpc /after", 1);
    assert_eq!(pair.heard.wait("problem", 6).len(), 6);

    pair.watch.send_raw(&[0x7f, 0xff, 0xff, 0xff]);
    assert_eq!(pair.heard.wait("end", 1), ["end OutOfStep(2147483647)"]);
    pair.end();
}

#[test]
fn a_link_that_ends_inside_a_frame_is_closed_by_the_peer() {
    let mut pair = Pair::connected();
    pair.watch.send_raw(&[0, 0, 0, 100, 1, 2, 3]);
    pair.watch.close();
    assert_eq!(pair.heard.wait("end", 1), ["end PeerClosed"]);
    assert_eq!(
        pair.heard.all().last().unwrap(),
        "end PeerClosed",
        "the owner hears it after the listener"
    );
    pair.end();
}

#[test]
fn a_panic_of_a_listener_does_not_end_the_reader() {
    let on_rpc: OnRpc = Box::new(|_, r| assert_ne!(r.path.as_deref(), Some("/boom"), "a bug"));
    let mut pair = Pair::connected_with(|_| {}, Some(on_rpc));
    pair.watch.rpc("/boom", &[], &example());
    pair.watch.rpc("/fine", &[], &example());
    pair.heard.wait("rpc /fine", 1);
    assert_eq!(pair.heard.wait("problem", 1), ["problem ListenerPanic"]);
    assert!(pair.phone.is_open());
    pair.end();
}

#[test]
fn a_local_close_ends_everything_once() {
    let pair = Pair::connected();
    pair.phone.close();
    pair.phone.close();
    assert_eq!(pair.heard.wait("end", 1), ["end Local"]);
    assert_eq!(pair.watch.read_to_end(), []);
    pair.end();

    // Before the peer said anything.
    Pair::start(|_| {}, None).end();
}

#[test]
fn an_idle_link_gets_heartbeats_and_a_silent_one_ends() {
    let pair = Pair::connected_with(|c| c.heartbeat_interval = Some(Duration::from_millis(20)), None);
    for _ in 0..3 {
        assert!(pair.watch.read().heartbeat.is_some());
    }
    pair.end();

    let pair = Pair::start(|c| c.peer_timeout = Some(Duration::from_millis(50)), None);
    assert_eq!(pair.heard.wait("end", 1), ["end PeerSilent(50ms)"]);
    pair.end();
}

/// A phone whose peer has said hello and then does not read. Returns the peer's end of the link.
fn unread(on_rpc: Option<OnRpc>) -> (Arc<WearConnection>, Stream, Arc<Heard>) {
    let heard = Arc::new(Heard::default());
    let (phone, mut watch) = link();
    let phone = WearConnection::start(
        phone,
        settings(&heard),
        Arc::new(Recorder {
            heard: heard.clone(),
            on_rpc,
        }),
    )
    .unwrap();
    write(
        &mut watch,
        RootMessage {
            connect: Some(FakeWatch::hello()),
            ..Default::default()
        },
    );
    heard.wait("established", 1);
    (phone, watch, heard)
}

fn write(watch: &mut Stream, message: RootMessage) {
    let mut bytes = Vec::new();
    openbridge_transport::frame::put_frame(&mut bytes, &whole_piece(&message).encode_to_vec());
    watch.writer.write_all(&bytes).unwrap();
}

#[test]
fn senders_wait_while_the_queue_is_full() {
    for size in [0, 200_000] {
        let (phone, watch, _heard) = unread(None);
        let sent = Arc::new(AtomicUsize::new(0));
        let (total, room) = if size == 0 {
            (20_000, MAX_QUEUED_BATCHES)
        } else {
            (60, MAX_QUEUED_BYTES / 200_000 - 1)
        };
        let (done, finished) = mpsc::channel();
        let sender = {
            let (phone, sent) = (phone.clone(), sent.clone());
            thread::spawn(move || {
                for _ in 0..total {
                    phone.send_rpc("/x", &vec![1; size], &example(), None).unwrap();
                    sent.fetch_add(1, Ordering::SeqCst);
                }
                done.send(()).unwrap();
            })
        };
        // The sender stops once the queue and the socket's buffers are full.
        let start = Instant::now();
        let mut before = 0;
        loop {
            thread::sleep(QUIET);
            let now = sent.load(Ordering::SeqCst);
            if now == before && now >= room {
                break;
            }
            assert!(start.elapsed() < PATIENCE, "the sender is at {now}");
            before = now;
        }
        assert!(before < total);
        assert!(finished.try_recv().is_err());
        // It goes on when the peer reads.
        let watch = FakeWatch::new(watch);
        for _ in 0..total {
            watch.read_rpc();
        }
        finished.recv_timeout(PATIENCE).unwrap();
        sender.join().unwrap();
        phone.close();
    }
}

#[test]
fn a_waiting_sender_fails_when_the_link_ends() {
    let (phone, _watch, heard) = unread(None);
    phone.open_channel("/open", &example()).unwrap();
    let sender = {
        let phone = phone.clone();
        thread::spawn(move || while phone.send_rpc("/x", &[1; 100_000], &example(), None).is_ok() {})
    };
    thread::sleep(QUIET);
    assert!(!sender.is_finished());
    // Also while the queue is full, a graceful end does not hang.
    let start = Instant::now();
    phone.close_gracefully(Duration::from_millis(50));
    assert!(start.elapsed() < Duration::from_secs(2));
    sender.join().unwrap();
    heard.wait("disconnected", 1);
}

#[test]
fn a_callback_never_waits_for_a_full_queue() {
    // Both sides write and neither reads. A callback that waited here would never let the reader go on.
    let on_rpc: OnRpc = Box::new(|conn, _| {
        for _ in 0..600 {
            conn.send_rpc("/answer", &[7; 20_000], &example(), None).unwrap();
        }
    });
    let (phone, mut watch, heard) = unread(Some(on_rpc));
    let rpc = |path: &str| {
        let request = Request {
            path: Some(path.into()),
            ..Default::default()
        };
        RootMessage {
            rpc_request: Some(request),
            ..Default::default()
        }
    };
    write(&mut watch, rpc("/one"));
    write(&mut watch, rpc("/two"));
    heard.wait("rpc /two", 1);
    let watch = FakeWatch::new(watch);
    for id in 1..=1200 {
        assert_eq!(watch.read_rpc().request_id, Some(id));
    }
    assert!(phone.is_open());
    phone.close();
}

#[test]
fn a_peer_that_never_reads_ends_the_connection() {
    // The callback holds a lock that `on_disconnected` could need, so the end comes after it returned.
    let failed = Arc::new(Heard::default());
    let on_rpc: OnRpc = {
        let failed = failed.clone();
        Box::new(move |conn, _| {
            let data = vec![0; 8 * 1024 * 1024];
            let sent = (0..20)
                .take_while(|_| conn.send_rpc("/big", &data, &example(), None).is_ok())
                .count();
            failed.add(format!("sent {sent} open {}", conn.is_open()));
        })
    };
    let (phone, mut watch, heard) = unread(Some(on_rpc));
    let request = Request {
        path: Some("/go".into()),
        ..Default::default()
    };
    write(
        &mut watch,
        RootMessage {
            rpc_request: Some(request),
            ..Default::default()
        },
    );
    let sent = failed.wait("sent", 1).remove(0);
    assert!(sent.ends_with("open true"), "{sent}");
    assert_eq!(heard.wait("end", 1), ["end PeerStuck"]);
    assert!(phone.wait_closed(PATIENCE));
}

#[test]
fn the_end_comes_after_a_callback_that_is_running() {
    let started = Arc::new(Heard::default());
    let on_rpc: OnRpc = {
        let started = started.clone();
        Box::new(move |conn, _| {
            started.add("started");
            while conn.is_open() {
                thread::yield_now();
            }
            thread::sleep(QUIET);
            started.add("done");
        })
    };
    let mut pair = Pair::connected_with(|_| {}, Some(on_rpc));
    pair.watch.rpc("/slow", &[], &example());
    started.wait("started", 1);
    pair.phone.close();
    assert!(!pair.heard.all().contains(&"disconnected".to_string()));
    pair.heard.wait("disconnected", 1);
    started.wait("done", 1);
    pair.end();
}
