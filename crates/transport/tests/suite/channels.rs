use openbridge_transport::testkit::WATCH;

use super::*;

const OPEN: i32 = 1;
const CLOSE: i32 = 3;

fn control(r#type: i32, id: u64, path: &str) -> ChannelControlRequest {
    ChannelControlRequest {
        r#type: Some(r#type),
        channel_id: Some(id),
        from_channel_operator: Some(true),
        path: Some(path.into()),
        ..Default::default()
    }
}

fn header(id: u64, from_operator: Option<bool>, request_id: i64) -> Option<ChannelDataHeader> {
    Some(ChannelDataHeader {
        channel_id: Some(id),
        from_channel_operator: from_operator,
        request_id: Some(request_id),
    })
}

fn data(id: u64, from_operator: Option<bool>, request_id: i64, payload: &[u8], last: bool) -> ChannelRequest {
    let data = ChannelDataRequest {
        header: header(id, from_operator, request_id),
        payload: Some(payload.to_vec()),
        final_message: Some(last),
    };
    ChannelRequest {
        channel_data_request: Some(data),
        ..Default::default()
    }
}

fn ack(id: u64, from_operator: Option<bool>, request_id: i64) -> ChannelRequest {
    let ack = ChannelDataAckRequest {
        header: header(id, from_operator, request_id),
        final_message: None,
    };
    ChannelRequest {
        channel_data_ack_request: Some(ack),
        ..Default::default()
    }
}

/// Frame 626 of the phone's session of 2026-11-29 17:52: Samsung Health on the watch opens a channel for its
/// first data chunk. The transport of that time answered nothing, and the watch's `openChannel` timed out.
/// The vector is the one of the Kotlin `WatchOpenReplayTest`.
const WATCH_OPEN: &str = "0afb018201f70108091220636f6d2e73616d73756e672e616e64726f69642e776561722e736865616c74681a28396361\
353137306633383139313964666530343436666364616231386231396131343362333136332208323365356339336428\
003200420837336265386665344a8a0112830108011112f0301773bbe82318012220636f6d2e73616d73756e672e616e\
64726f69642e776561722e736865616c74682a2839636135313730663338313931396466653034343666636461623138\
62313961313433623331363332262f73616d73756e675f6865616c74682f7765617261626c655f6d6573736167652f31\
3030313540013000380050006801121b62596257444f73304f32534a32314d3146394d75716b77663574411801200128\
09";

#[test]
fn the_open_of_the_real_watch_is_answered() {
    let frame: Vec<u8> = (0..WATCH_OPEN.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&WATCH_OPEN[i..i + 2], 16).unwrap())
        .collect();
    let mut pair = Pair::connected_with(|c| c.connect.id = Some("23e5c93d".into()), None);
    pair.watch.send_frame(&frame);

    // The number is a fixed64: eight bytes, little-endian.
    let id = 0x23E8_BB73_1730_F012;
    let answer = pair.watch.read().channel_request.unwrap();
    let expected = Request {
        request_id: Some(1),
        package_name: Some("com.samsung.android.wear.shealth".into()),
        signature_digest: Some("9ca5170f381919dfe0446fcdab18b19a143b3163".into()),
        target_node_id: Some(WATCH.into()),
        unknown5: Some(0),
        path: Some(String::new()),
        source_node_id: Some("23e5c93d".into()),
        priority: Some(1),
        generation: Some(0),
        request: Some(ChannelRequest {
            channel_control_request: Some(ChannelControlRequest {
                r#type: Some(2),
                channel_id: Some(id),
                from_channel_operator: Some(false),
                ..Default::default()
            }),
            ..Default::default()
        }),
        ..Default::default()
    };
    assert_eq!(answer, expected);
    let path = "/samsung_health/wearable_message/10015";
    assert_eq!(pair.heard.wait("opened", 1), [format!("opened {id} {path}")]);
    let expected = ChannelInfo {
        key: ChannelKey { id, ours: false },
        path: path.into(),
        package_name: Some("com.samsung.android.wear.shealth".into()),
        signature_digest: Some("9ca5170f381919dfe0446fcdab18b19a143b3163".into()),
    };
    assert_eq!(pair.phone.channels(), [expected]);
    assert!(!pair.heard.all().iter().any(|e| e.starts_with("problem")));
    pair.end();
}

#[test]
fn a_channel_of_the_watch_from_open_to_close() {
    let mut pair = Pair::connected();
    pair.watch.open_channel(5, "/health", &example());
    // A repeated open is answered again and opens nothing.
    pair.watch.open_channel(5, "/health", &example());
    pair.watch.channel_data(5, 0, b"one", false);
    pair.watch.channel_data(5, 1, b"two", true);
    // The peer said that was its last data.
    pair.watch.channel(data(5, Some(true), 2, b"three", false));
    pair.heard.wait("problem Channel", 1);
    pair.watch.close_channel(5);
    pair.heard.wait("closed", 1);
    let events: Vec<_> = pair.heard.all().split_off(3);
    assert_eq!(
        events,
        [
            "opened 5 /health",
            "data /health one false",
            "data /health two true",
            "problem Channel",
            "closed /health"
        ]
    );
    assert_eq!(pair.phone.channels(), []);
    // Closing it once more on our side is no error.
    assert_eq!(pair.phone.close_channel(ChannelKey { id: 5, ours: false }, 0), Ok(()));
    assert_eq!(pair.watch.try_read(QUIET), None);
    pair.end();
}

#[test]
fn both_sides_may_use_the_same_number() {
    let mut pair = Pair::connected();
    let ours = pair.phone.open_channel("/ours", &example()).unwrap();
    assert_eq!(ours.key, ChannelKey { id: 1, ours: true });
    let open = pair.watch.read_channel().channel_control_request.unwrap();
    assert_eq!(
        (open.r#type, open.from_channel_operator, open.path.as_deref()),
        (Some(1), Some(true), Some("/ours"))
    );
    pair.watch.open_channel(1, "/theirs", &example());
    assert_eq!(pair.phone.channels().len(), 2);

    // The flag tells whose channel the data is for, and our answer has our side's flag.
    pair.watch.channel(data(1, Some(true), 10, b"a", false));
    let answer = pair.watch.read_channel().channel_data_ack_request.unwrap();
    assert_eq!(answer.header, header(1, Some(false), 10));
    pair.watch.channel(data(1, Some(false), 0, b"b", false));
    let answer = pair.watch.read_channel().channel_data_ack_request.unwrap();
    assert_eq!(answer.header, header(1, Some(true), 0));
    assert_eq!(pair.heard.wait("data", 2), ["data /theirs a false", "data /ours b false"]);

    for (id, last) in [(0, false), (1, true)] {
        pair.phone.send_channel_data(ours.key, b"x", last).unwrap();
        let sent = pair.watch.read_channel().channel_data_request.unwrap();
        assert_eq!((sent.header, sent.final_message), (header(1, Some(true), id), Some(last)));
    }
    assert_eq!(pair.phone.send_channel_data(ours.key, b"after the last", false), Err(Closed));
    pair.watch.channel(ack(1, Some(false), 0));
    pair.watch.channel(ack(1, Some(false), 1));

    // Closing theirs leaves ours open.
    pair.watch.close_channel(1);
    pair.heard.wait("closed /theirs", 1);
    assert_eq!(pair.phone.channels(), [ours]);
    // A number that the watch uses is skipped.
    pair.watch.open_channel(2, "/theirs2", &example());
    assert_eq!(pair.phone.open_channel("/next", &example()).unwrap().key.id, 3);
    assert!(!pair.heard.all().iter().any(|e| e.starts_with("problem")), "{:?}", pair.heard.all());
    pair.end();
}

#[test]
fn a_peer_that_gets_the_flag_wrong_is_understood() {
    let mut pair = Pair::connected();
    pair.watch.open_channel(7, "/theirs", &example());
    for flag in [None, Some(false)] {
        pair.watch.channel(data(7, flag, 0, b"x", false));
        assert!(pair.watch.read_channel().channel_data_ack_request.is_some());
    }
    pair.end();
}

#[test]
fn a_close_by_a_feature_sends_a_close_and_does_not_call_back() {
    let mut pair = Pair::connected();
    pair.watch.open_channel(5, "/x", &example());
    let key = ChannelKey { id: 5, ours: false };
    pair.phone.close_channel(key, 7).unwrap();
    let close = pair.watch.read_channel().channel_control_request.unwrap();
    let expected = ChannelControlRequest {
        r#type: Some(CLOSE),
        channel_id: Some(5),
        from_channel_operator: Some(false),
        close_error_code: Some(7),
        ..Default::default()
    };
    assert_eq!(close, expected);
    let phone = pair.phone.clone();
    pair.end();
    assert_eq!(phone.close_channel(key, 0), Err(Closed));
}

#[test]
fn the_end_of_the_link_closes_the_channels_first() {
    let mut pair = Pair::connected();
    pair.watch.open_channel(5, "/x", &example());
    pair.heard.wait("opened", 1);
    pair.watch.close();
    pair.heard.wait("end", 1);
    assert_eq!(pair.heard.all().split_off(4), ["closed /x", "disconnected", "end PeerClosed"]);
    assert_eq!(pair.phone.channels(), []);
    assert_eq!(pair.phone.open_channel("/y", &example()), Err(Closed));
    pair.end();
}

#[test]
fn a_graceful_end_tells_the_watch_first() {
    let mut pair = Pair::connected();
    pair.watch.open_channel(5, "/x", &example());
    pair.phone.close_gracefully(PATIENCE);
    let rest = pair.watch.read_to_end();
    assert_eq!(rest.len(), 1);
    let control = rest[0]
        .channel_request
        .clone()
        .unwrap()
        .request
        .unwrap()
        .channel_control_request
        .unwrap();
    assert_eq!((control.r#type, control.close_error_code), (Some(CLOSE), Some(0)));
    assert_eq!(pair.heard.wait("closed", 1).len(), 1);
    pair.end();
}

#[test]
fn channel_mistakes_are_reported_and_harm_nothing() {
    let mut pair = Pair::connected();
    pair.watch.open_channel(3, "/three", &example());
    let mistakes = [
        data(99, Some(true), 0, b"", false),
        ack(3, Some(true), 0),
        ChannelRequest::default(),
        ChannelRequest {
            channel_control_request: Some(control(42, 1, "")),
            ..Default::default()
        },
        ChannelRequest {
            channel_control_request: Some(control(2, 1, "")),
            ..Default::default()
        },
        ChannelRequest {
            channel_control_request: Some(control(OPEN, 0, "/zero")),
            ..Default::default()
        },
        ChannelRequest {
            channel_control_request: Some(control(OPEN, 3, "/other")),
            ..Default::default()
        },
    ];
    let count = mistakes.len();
    mistakes.into_iter().for_each(|m| pair.watch.channel(m));
    pair.watch.send(RootMessage {
        channel_request: Some(Request::default()),
        ..Default::default()
    });
    let problems = pair.heard.wait("problem", count + 1);
    assert!(problems.iter().all(|p| p == "problem Channel") && problems.len() == count + 1);
    assert_eq!(pair.phone.channels().len(), 1);

    // An open without a type, as the stock router allows.
    let open = ChannelControlRequest {
        r#type: None,
        ..control(OPEN, 8, "/eight")
    };
    pair.watch.control(open);
    pair.heard.wait("opened 8 /eight", 1);
    pair.end();
}
