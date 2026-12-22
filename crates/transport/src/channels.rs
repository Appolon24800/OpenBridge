//! The channels of one connection.
//!
//! The rules are those of the watch's Play services (docs/protocol/message-catalog.md, section 9.4): an open
//! is answered with type 2, and each data message is answered before the peer sends the next one.

use std::collections::{BTreeSet, HashMap};

use crate::proto::{AppKey, ChannelControlRequest, ChannelDataAckRequest, ChannelDataHeader, ChannelDataRequest, ChannelRequest, Request};
use crate::{ChannelInfo, ChannelKey};

/// 0 and 1 open a channel.
pub(crate) const OPEN: i32 = 1;
/// The answer to an open. Without it the peer's `openChannel` fails after 5 seconds (seen on 2026-11-29).
pub(crate) const OPEN_ACK: i32 = 2;
/// Every value from 3 closes.
pub(crate) const CLOSE: i32 = 3;

struct Channel {
    info: ChannelInfo,
    /// The peer sent its last data.
    input_done: bool,
    /// We sent our last data.
    output_done: bool,
    next_request: i64,
    unanswered: BTreeSet<i64>,
}

#[derive(Default)]
pub(crate) struct Channels {
    open: HashMap<ChannelKey, Channel>,
    last_id: u64,
}

/// What the connection does after an inbound channel message.
pub(crate) enum Action {
    /// Answer the open. Tell the listener when the channel is `new`.
    Opened {
        info: ChannelInfo,
        new: bool,
    },
    /// Tell the listener, then answer with `request_id`.
    Data {
        info: ChannelInfo,
        payload: Vec<u8>,
        last: bool,
        request_id: i64,
    },
    Closed(ChannelInfo),
    Nothing,
}

impl Channels {
    pub fn list(&self) -> Vec<ChannelInfo> {
        self.open.values().map(|c| c.info.clone()).collect()
    }

    pub fn clear(&mut self) -> Vec<ChannelInfo> {
        self.open.drain().map(|(_, c)| c.info).collect()
    }

    pub fn remove(&mut self, key: ChannelKey) -> Option<ChannelInfo> {
        self.open.remove(&key).map(|c| c.info)
    }

    /// Registers a channel that this side opens. It skips the numbers that the peer uses.
    pub fn open(&mut self, path: &str, app: &AppKey) -> ChannelInfo {
        loop {
            self.last_id += 1;
            if !self.open.contains_key(&ChannelKey {
                id: self.last_id,
                ours: false,
            }) {
                break;
            }
        }
        let info = ChannelInfo {
            key: ChannelKey {
                id: self.last_id,
                ours: true,
            },
            path: path.into(),
            package_name: app.package_name.clone(),
            signature_digest: app.signature_digest.clone(),
        };
        self.insert(info.clone());
        info
    }

    fn insert(&mut self, info: ChannelInfo) {
        let channel = Channel {
            info,
            input_done: false,
            output_done: false,
            next_request: 0,
            unanswered: BTreeSet::new(),
        };
        self.open.insert(channel.info.key, channel);
    }

    /// The number of the next data message. `None` when our side of the channel is closed.
    pub fn next_data(&mut self, key: ChannelKey, last: bool) -> Option<(ChannelInfo, i64)> {
        let channel = self.open.get_mut(&key).filter(|c| !c.output_done)?;
        channel.output_done = last;
        let id = channel.next_request;
        channel.next_request += 1;
        channel.unanswered.insert(id);
        Some((channel.info.clone(), id))
    }

    /// Handles a channel message of the peer. An error is a report; nothing else happens then.
    pub fn receive(&mut self, mut request: Request) -> Result<Vec<Action>, String> {
        let body = request.request.take().ok_or("A channel request without a body")?;
        let mut actions = Vec::new();
        if let Some(control) = body.channel_control_request {
            actions.push(self.control(control, &request)?);
        }
        if let Some(data) = body.channel_data_request {
            let header = data.header.unwrap_or_default();
            let channel = self.resolve(header.channel_id, header.from_channel_operator, "Data")?;
            if channel.input_done {
                return Err(format!("Data after the last message of {:?}", channel.info));
            }
            let last = data.final_message == Some(true);
            channel.input_done = last;
            actions.push(Action::Data {
                info: channel.info.clone(),
                payload: data.payload.unwrap_or_default(),
                last,
                request_id: header.request_id.unwrap_or(-1),
            });
        }
        if let Some(ack) = body.channel_data_ack_request {
            let header = ack.header.unwrap_or_default();
            let channel = self.resolve(header.channel_id, header.from_channel_operator, "An answer")?;
            if !header.request_id.is_some_and(|id| channel.unanswered.remove(&id)) {
                return Err(format!("An answer to unknown data {:?} of {:?}", header.request_id, channel.info));
            }
            actions.push(Action::Nothing);
        }
        if actions.is_empty() {
            Err("An empty channel request".into())
        } else {
            Ok(actions)
        }
    }

    fn control(&mut self, control: ChannelControlRequest, request: &Request) -> Result<Action, String> {
        match control.r#type {
            None | Some(0 | OPEN) => self.peer_opens(control, request),
            Some(OPEN_ACK) => {
                self.resolve(control.channel_id, control.from_channel_operator, "The answer to an open")?;
                Ok(Action::Nothing)
            }
            Some(_) => {
                let key = self.resolve(control.channel_id, control.from_channel_operator, "A close")?.info.key;
                Ok(self.remove(key).map_or(Action::Nothing, Action::Closed))
            }
        }
    }

    /// The peer waits 5 seconds for the answer and sends the open again when none comes, so a repeated open
    /// is answered again.
    fn peer_opens(&mut self, control: ChannelControlRequest, request: &Request) -> Result<Action, String> {
        let id = control.channel_id.filter(|id| *id != 0).ok_or("An open without a channel number")?;
        let key = ChannelKey { id, ours: false };
        let path = control.path.or_else(|| request.path.clone()).unwrap_or_default();
        if let Some(known) = self.open.get(&key) {
            if known.info.path != path {
                return Err(format!("Two opens of channel {id} with the paths {} and {path}", known.info.path));
            }
            return Ok(Action::Opened {
                info: known.info.clone(),
                new: false,
            });
        }
        let info = ChannelInfo {
            key,
            path,
            package_name: control.package_name.or_else(|| request.package_name.clone()),
            signature_digest: control.signature_digest.or_else(|| request.signature_digest.clone()),
        };
        self.insert(info.clone());
        Ok(Action::Opened { info, new: true })
    }

    /// The channel a message is about. `from_operator` true means that its sender opened the channel. Some
    /// peers always send true, so the channel of the other side with that number is the second choice.
    fn resolve(&mut self, id: Option<u64>, from_operator: Option<bool>, what: &str) -> Result<&mut Channel, String> {
        let id = id.ok_or_else(|| format!("{what} without a channel number"))?;
        let first = ChannelKey {
            id,
            ours: from_operator == Some(false),
        };
        let key = if self.open.contains_key(&first) {
            first
        } else {
            ChannelKey { id, ours: !first.ours }
        };
        self.open
            .get_mut(&key)
            .ok_or_else(|| format!("{what} for the unknown channel {id} (from operator: {from_operator:?})"))
    }
}

pub(crate) fn control(info: &ChannelInfo, r#type: i32) -> ChannelControlRequest {
    ChannelControlRequest {
        r#type: Some(r#type),
        channel_id: Some(info.key.id),
        from_channel_operator: Some(info.key.ours),
        ..Default::default()
    }
}

pub(crate) fn control_request(control: ChannelControlRequest) -> ChannelRequest {
    ChannelRequest {
        channel_control_request: Some(control),
        ..Default::default()
    }
}

pub(crate) fn data_request(info: &ChannelInfo, request_id: i64, payload: Vec<u8>, last: bool) -> ChannelRequest {
    let data = ChannelDataRequest {
        header: Some(header(info, request_id)),
        payload: Some(payload),
        final_message: Some(last),
    };
    ChannelRequest {
        channel_data_request: Some(data),
        ..Default::default()
    }
}

pub(crate) fn ack_request(info: &ChannelInfo, request_id: i64, last: bool) -> ChannelRequest {
    let ack = ChannelDataAckRequest {
        header: Some(header(info, request_id)),
        final_message: Some(last),
    };
    ChannelRequest {
        channel_data_ack_request: Some(ack),
        ..Default::default()
    }
}

fn header(info: &ChannelInfo, request_id: i64) -> ChannelDataHeader {
    ChannelDataHeader {
        channel_id: Some(info.key.id),
        from_channel_operator: Some(info.key.ours),
        request_id: Some(request_id),
    }
}
