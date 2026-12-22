//! A connection that records what is sent on it, for the tests of the features.

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use crate::digest::digest;
use crate::proto::{AppKey, Request, RootMessage};
use crate::{ChannelKey, Closed, Conn, Connection};

static IDS: AtomicU64 = AtomicU64::new(1_000_000);

pub struct FakeConnection {
    id: u64,
    open: AtomicBool,
    /// Every root message, in order. RPCs and data items included.
    pub sent: Mutex<Vec<RootMessage>>,
    /// The assets, with the apps they were announced for.
    pub assets: Mutex<Vec<(Vec<u8>, Vec<AppKey>)>>,
    pub closed_channels: Mutex<Vec<ChannelKey>>,
    pub advertised: Mutex<i64>,
}

/// The node ids of a [`FakeConnection`].
pub const PHONE: &str = "a1b2c3d4";
pub const WATCH: &str = "73be8fe4";

impl FakeConnection {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            id: IDS.fetch_add(1, Ordering::Relaxed),
            open: AtomicBool::new(true),
            sent: Mutex::default(),
            assets: Mutex::default(),
            closed_channels: Mutex::default(),
            advertised: Mutex::new(0),
        })
    }
    pub fn conn(self: &Arc<Self>) -> Conn {
        self.clone()
    }
    pub fn close(&self) {
        self.open.store(false, Ordering::SeqCst);
    }
    /// The RPCs sent, in order.
    pub fn rpcs(&self) -> Vec<Request> {
        self.sent.lock().unwrap().iter().filter_map(|m| m.rpc_request.clone()).collect()
    }
    /// The data items sent, in order.
    pub fn items(&self) -> Vec<crate::proto::SetDataItem> {
        self.sent.lock().unwrap().iter().filter_map(|m| m.set_data_item.clone()).collect()
    }
    pub fn clear(&self) {
        self.sent.lock().unwrap().clear();
        self.assets.lock().unwrap().clear();
    }
}

/// An RPC of the watch, as a listener gets it.
pub fn rpc(path: &str, data: &[u8]) -> Request {
    Request {
        request_id: Some(1),
        path: Some(path.into()),
        raw_data: Some(data.to_vec()),
        source_node_id: Some(WATCH.into()),
        target_node_id: Some(PHONE.into()),
        ..Default::default()
    }
}

impl Connection for FakeConnection {
    fn id(&self) -> u64 {
        self.id
    }
    fn is_open(&self) -> bool {
        self.open.load(Ordering::SeqCst)
    }
    fn local_node_id(&self) -> String {
        PHONE.into()
    }
    fn peer_node_id(&self) -> Option<String> {
        Some(WATCH.into())
    }
    fn advertised_seq_id(&self, _node: &str) -> i64 {
        *self.advertised.lock().unwrap()
    }
    fn send(&self, message: RootMessage) -> Result<(), Closed> {
        if !self.is_open() {
            return Err(Closed);
        }
        self.sent.lock().unwrap().push(message);
        Ok(())
    }
    fn send_rpc(&self, path: &str, data: &[u8], app: &AppKey, target: Option<&str>) -> Result<Request, Closed> {
        let request = Request {
            package_name: app.package_name.clone(),
            signature_digest: app.signature_digest.clone(),
            target_node_id: Some(target.unwrap_or(WATCH).into()),
            path: Some(path.into()),
            raw_data: Some(data.to_vec()),
            source_node_id: Some(PHONE.into()),
            ..Default::default()
        };
        self.send(RootMessage {
            rpc_request: Some(request.clone()),
            ..Default::default()
        })?;
        Ok(request)
    }
    fn send_asset(&self, data: &[u8], owners: &[AppKey]) -> Result<String, Closed> {
        if !self.is_open() {
            return Err(Closed);
        }
        self.assets.lock().unwrap().push((data.to_vec(), owners.to_vec()));
        Ok(digest(data))
    }
    fn close_channel(&self, channel: ChannelKey, _error_code: i32) -> Result<(), Closed> {
        self.closed_channels.lock().unwrap().push(channel);
        Ok(())
    }
}
