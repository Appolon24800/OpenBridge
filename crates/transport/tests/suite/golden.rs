//! The bytes on the wire are those of the Kotlin app, which the watch is known to accept.

use std::collections::{BTreeMap, BTreeSet};
use std::io::Write;

use openbridge_transport::fakewatch::whole_piece;
use openbridge_transport::frame::{put_frame, Frame, FrameReader};
use prost::Message;

use super::*;

fn kotlin_frames() -> BTreeMap<&'static str, &'static str> {
    let text = include_str!("kotlin-frames.txt");
    text.lines()
        .filter(|l| !l.starts_with('#'))
        .filter_map(|l| l.split_once(' '))
        .collect()
}

struct Wire {
    phone: Arc<WearConnection>,
    frames: FrameReader<Box<dyn std::io::Read + Send>>,
    writer: Box<dyn Write + Send>,
    expected: BTreeMap<&'static str, &'static str>,
}

impl Wire {
    fn start(change: impl FnOnce(&mut ConnectionConfig)) -> Self {
        let store = MemoryStore::default();
        store.put(RpcSequence::KEY, Some("6"));
        let mut config = ConnectionConfig {
            seq_ids: Arc::new(|node| if node == "0b1d9e00" { 7 } else { 3 }),
            rpc_sequence: Some(Arc::new(RpcSequence::new(&store))),
            ..ConnectionConfig::new(microg_connect("0b1d9e00", "OpenBridge"))
        };
        change(&mut config);
        let (phone, watch) = link();
        let phone = WearConnection::start(phone, config, Arc::new(Recorder::default())).unwrap();
        Self {
            phone,
            frames: FrameReader::new(watch.reader),
            writer: watch.writer,
            expected: kotlin_frames(),
        }
    }

    fn send(&mut self, message: RootMessage) {
        let mut bytes = Vec::new();
        put_frame(&mut bytes, &whole_piece(&message).encode_to_vec());
        self.writer.write_all(&bytes).unwrap();
    }

    fn expect(&mut self, name: &str) {
        let Ok(Frame::Data(bytes)) = self.frames.read() else {
            panic!("no frame for {name}")
        };
        let hex: String = bytes.iter().map(|b| format!("{b:02x}")).collect();
        let expected = self.expected[name];
        match expected.strip_prefix("digest:") {
            Some(digest) => assert_eq!(openbridge_transport::digest::digest(&bytes), digest, "{name}"),
            None => assert_eq!(hex, expected, "{name}"),
        }
    }
}

fn hello(is_migrating: Option<bool>) -> RootMessage {
    let connect = Connect {
        id: Some("73be8fe4".into()),
        is_migrating,
        ..Default::default()
    };
    RootMessage {
        connect: Some(connect),
        ..Default::default()
    }
}

fn channel(request: ChannelRequest) -> RootMessage {
    let request = Request {
        request: Some(request),
        ..Default::default()
    };
    RootMessage {
        channel_request: Some(request),
        ..Default::default()
    }
}

#[test]
fn a_session_sends_the_bytes_of_the_kotlin_app() {
    let mut wire = Wire::start(|_| {});
    let phone = wire.phone.clone();
    wire.expect("connect");
    wire.send(hello(None));
    wire.expect("sync_start");
    phone.send_rpc("/wearable/ping", &[1, 2, 3], &example(), None).unwrap();
    wire.expect("rpc");
    phone.send_rpc("/e", &[], &example(), Some("third")).unwrap();
    wire.expect("rpc_empty");
    let request = Request {
        path: Some("/a".into()),
        ..Default::default()
    };
    wire.send(RootMessage {
        rpc_request: Some(request),
        ..Default::default()
    });
    wire.expect("heartbeat");

    phone.send_asset(b"abc", &[example()]).unwrap();
    wire.expect("asset_announce");
    wire.expect("asset_piece");
    let big: Vec<u8> = (0..12216).map(|i| i as u8).collect();
    phone.send_asset(&big, &[]).unwrap();
    wire.expect("big_announce");
    wire.expect("big_first");
    wire.expect("big_last");

    let ours = phone.open_channel("/mine", &apps::app("pkg", "d")).unwrap();
    wire.expect("channel_open");
    phone.send_channel_data(ours.key, b"hi", true).unwrap();
    wire.expect("channel_data");
    wire.send(channel(ChannelRequest {
        channel_control_request: Some(ChannelControlRequest {
            r#type: Some(1),
            channel_id: Some(5),
            from_channel_operator: Some(true),
            package_name: Some("app".into()),
            signature_digest: Some("dg".into()),
            path: Some("/their".into()),
            ..Default::default()
        }),
        ..Default::default()
    }));
    wire.expect("open_ack");
    let header = ChannelDataHeader {
        channel_id: Some(5),
        from_channel_operator: Some(true),
        request_id: Some(0),
    };
    let data = ChannelDataRequest {
        header: Some(header),
        payload: Some(b"a".to_vec()),
        final_message: Some(true),
    };
    wire.send(channel(ChannelRequest {
        channel_data_request: Some(data),
        ..Default::default()
    }));
    wire.expect("data_ack");
    phone.close_channel(ours.key, 7).unwrap();
    wire.expect("channel_close");

    let piece = FilePiece {
        file_name: Some("f".into()),
        final_piece: Some(true),
        piece: Some(b"abc".to_vec()),
        digest: Some(openbridge_transport::digest::digest(b"abc")),
    };
    wire.send(RootMessage {
        file_piece: Some(piece),
        ..Default::default()
    });
    wire.expect("ack_asset");
    let asset = AssetEntry {
        key: Some("0".into()),
        value: Some(Asset { digest: Some("dg".into()) }),
        unknown3: Some(4),
    };
    let item = SetDataItem {
        package_name: Some("com.example".into()),
        uri: Some("wear://0b1d9e00/x".into()),
        data: Some(b"p".to_vec()),
        seq_id: Some(12),
        deleted: Some(false),
        source: Some("0b1d9e00".into()),
        assets: vec![asset],
        signature_digest: Some("sig".into()),
        last_modified: Some(1_764_369_377_042),
        ..Default::default()
    };
    phone.send_data_item(item).unwrap();
    wire.expect("data_item");
    phone.close();
}

#[test]
fn a_phone_transfer_sends_the_bytes_of_the_kotlin_app() {
    let mut wire = Wire::start(|c| {
        c.connect.is_migrating = Some(true);
        c.transfer_accounts = Some(BTreeSet::from(["a@b".into()]));
    });
    let account = |operation: Operation, names: &[&str]| {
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
    };
    wire.expect("transfer_connect");
    wire.send(hello(Some(true)));
    wire.expect("get_accounts");
    wire.send(account(Operation::AccountsResponse, &["a@b"]));
    wire.expect("remove_accounts");
    wire.send(account(Operation::RemoveAccountsConfirm, &[]));
    wire.send(RootMessage {
        sync_start: Some(SyncStart {
            version: Some(2),
            ..Default::default()
        }),
        ..Default::default()
    });
    wire.expect("transfer_sync_start");
    wire.phone.close();
}
