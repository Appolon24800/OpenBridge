//! The developer's fields: read from the settings, shown as text, checked and stored. An empty field
//! means "not set". The keys and formats are those of the Kotlin app.

use openbridge_transport::{HandshakeConfig, NodeIdentity};

use crate::settings::{Settings, APP};

/// Every field of the handshake as text, in the order of the page.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct HandshakeText {
    pub sync_version: String,
    pub unknown4: String,
    pub peer_version: String,
    pub peer_min_version: String,
    pub cloud_seq_id: String,
    pub heartbeat_ms: String,
    pub peer_timeout_ms: String,
    pub handshake_timeout_ms: String,
    pub max_piece: String,
    pub connect_first: bool,
    pub migrating: bool,
    pub send_sync_start: bool,
    pub heartbeat_after_rpc: bool,
    pub single_attempt: bool,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct IdentityText {
    pub node_id: String,
    pub name: String,
    pub android_id: String,
    pub network_id: String,
    pub seq_start: String,
}

fn show<T: ToString>(value: Option<T>) -> String {
    value.map(|v| v.to_string()).unwrap_or_default()
}

fn parse<T: std::str::FromStr>(text: &str, what: &str) -> Result<Option<T>, String> {
    match text.trim() {
        "" => Ok(None),
        t => t.parse().map(Some).map_err(|_| format!("{what} is not a valid number")),
    }
}

impl HandshakeText {
    pub fn of(c: &HandshakeConfig, single_attempt: bool) -> Self {
        Self {
            sync_version: c.sync_start_version.to_string(),
            unknown4: show(c.unknown4),
            peer_version: show(c.peer_version),
            peer_min_version: show(c.peer_minimum_version),
            cloud_seq_id: show(c.cloud_seq_id),
            heartbeat_ms: show(c.heartbeat_interval_millis),
            peer_timeout_ms: show(c.peer_timeout_millis),
            handshake_timeout_ms: show(c.handshake_timeout_millis),
            max_piece: show(c.max_outbound_piece_size),
            connect_first: c.send_connect_first,
            migrating: c.is_migrating,
            send_sync_start: c.send_sync_start,
            heartbeat_after_rpc: c.heartbeat_after_rpc,
            single_attempt,
        }
    }

    pub fn config(&self) -> Result<HandshakeConfig, String> {
        Ok(HandshakeConfig {
            sync_start_version: parse(&self.sync_version, "The sync version")?.unwrap_or(2),
            unknown4: parse(&self.unknown4, "Field 4")?,
            peer_version: parse(&self.peer_version, "The peer version")?,
            peer_minimum_version: parse(&self.peer_min_version, "The lowest peer version")?,
            cloud_seq_id: parse(&self.cloud_seq_id, "The cloud sequence id")?,
            heartbeat_interval_millis: parse(&self.heartbeat_ms, "The heartbeat")?.filter(|v| *v > 0),
            peer_timeout_millis: parse(&self.peer_timeout_ms, "The peer timeout")?.filter(|v| *v > 0),
            handshake_timeout_millis: parse(&self.handshake_timeout_ms, "The handshake timeout")?.filter(|v| *v > 0),
            max_outbound_piece_size: parse(&self.max_piece, "The piece size")?.filter(|v| *v > 0),
            send_connect_first: self.connect_first,
            is_migrating: self.migrating,
            send_sync_start: self.send_sync_start,
            heartbeat_after_rpc: self.heartbeat_after_rpc,
            ..Default::default()
        })
    }
}

/// A key that is absent keeps the default, an empty one is "not set".
pub fn load_handshake(s: &Settings) -> HandshakeConfig {
    fn field<T: std::str::FromStr>(s: &Settings, key: &str, default: Option<T>) -> Option<T> {
        match s.get(APP, key).as_deref() {
            None => default,
            Some("") => None,
            Some(v) => v.parse().ok().or(default),
        }
    }
    let d = HandshakeConfig::default();
    HandshakeConfig {
        sync_start_version: field(s, "hs_sync_start_version", None).unwrap_or(d.sync_start_version),
        unknown4: field(s, "hs_unknown4", d.unknown4),
        peer_version: field(s, "hs_peer_version", d.peer_version),
        peer_minimum_version: field(s, "hs_peer_min_version", d.peer_minimum_version),
        send_connect_first: s.flag("hs_send_connect_first", d.send_connect_first),
        is_migrating: s.flag("hs_is_migrating", d.is_migrating),
        send_sync_start: s.flag("hs_send_sync_start", d.send_sync_start),
        heartbeat_after_handshake: s.flag("hs_heartbeat_after_handshake", d.heartbeat_after_handshake),
        cloud_seq_id: field(s, "hs_cloud_seq_id", d.cloud_seq_id),
        heartbeat_after_rpc: s.flag("hs_heartbeat_after_rpc", d.heartbeat_after_rpc),
        heartbeat_interval_millis: field(s, "hs_heartbeat_interval_ms", d.heartbeat_interval_millis),
        peer_timeout_millis: field(s, "hs_peer_timeout_ms", d.peer_timeout_millis),
        rpc_generation: d.rpc_generation,
        max_outbound_piece_size: field(s, "hs_max_outbound_piece", d.max_outbound_piece_size),
        handshake_timeout_millis: field(s, "hs_handshake_timeout_ms", d.handshake_timeout_millis),
    }
}

pub fn save_handshake(s: &Settings, c: &HandshakeConfig) {
    let texts = [
        ("hs_sync_start_version", c.sync_start_version.to_string()),
        ("hs_unknown4", show(c.unknown4)),
        ("hs_peer_version", show(c.peer_version)),
        ("hs_peer_min_version", show(c.peer_minimum_version)),
        ("hs_cloud_seq_id", show(c.cloud_seq_id)),
        ("hs_heartbeat_interval_ms", show(c.heartbeat_interval_millis)),
        ("hs_peer_timeout_ms", show(c.peer_timeout_millis)),
        ("hs_max_outbound_piece", show(c.max_outbound_piece_size)),
        ("hs_handshake_timeout_ms", show(c.handshake_timeout_millis)),
    ];
    for (key, value) in texts {
        s.put(APP, key, Some(&value));
    }
    for (key, value) in [
        ("hs_send_connect_first", c.send_connect_first),
        ("hs_is_migrating", c.is_migrating),
        ("hs_send_sync_start", c.send_sync_start),
        ("hs_heartbeat_after_handshake", c.heartbeat_after_handshake),
        ("hs_heartbeat_after_rpc", c.heartbeat_after_rpc),
    ] {
        s.set_flag(key, value);
    }
}

impl IdentityText {
    pub fn of(i: &NodeIdentity, seq_start: i64) -> Self {
        Self {
            node_id: i.node_id.clone(),
            name: i.name.clone(),
            android_id: i.peer_android_id.to_string(),
            network_id: i.network_id.clone().unwrap_or_default(),
            seq_start: seq_start.to_string(),
        }
    }

    pub fn identity(&self) -> Result<(NodeIdentity, i64), String> {
        let node_id =
            openbridge_transport::session::normalize_node_id(&self.node_id).ok_or("The node id must be hexadecimal, 1 to 64 characters")?;
        let name = self.name.trim();
        if name.is_empty() {
            return Err("The node needs a name".into());
        }
        let network = self.network_id.trim();
        let identity = NodeIdentity {
            node_id,
            name: name.into(),
            peer_android_id: parse(&self.android_id, "The Android id")?.unwrap_or(0),
            network_id: (!network.is_empty()).then(|| network.into()),
        };
        Ok((
            identity,
            parse(&self.seq_start, "The first sequence id")?.filter(|v| *v >= 0).unwrap_or(0),
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_handshake_survives_a_restart() {
        let s = Settings::in_memory();
        assert_eq!(load_handshake(&s), HandshakeConfig::default());
        let changed = HandshakeConfig {
            unknown4: None,
            peer_version: Some(21),
            send_sync_start: false,
            handshake_timeout_millis: None,
            ..Default::default()
        };
        save_handshake(&s, &changed);
        assert_eq!(load_handshake(&s), changed);
        s.put(APP, "hs_peer_version", Some("nonsense"));
        assert_eq!(load_handshake(&s).peer_version, Some(1));
    }

    #[test]
    fn text_and_back() {
        let d = HandshakeConfig::default();
        assert_eq!(HandshakeText::of(&d, false).config().unwrap(), d);
        let bad = HandshakeText {
            heartbeat_ms: "soon".into(),
            ..HandshakeText::of(&d, false)
        };
        assert_eq!(bad.config().unwrap_err(), "The heartbeat is not a valid number");
    }

    #[test]
    fn an_identity_is_checked() {
        let mut t = IdentityText {
            node_id: " 0B1D9E00 ".into(),
            name: "OpenBridge".into(),
            seq_start: "40".into(),
            ..Default::default()
        };
        let (identity, start) = t.identity().unwrap();
        assert_eq!((identity.node_id.as_str(), identity.network_id, start), ("0b1d9e00", None, 40));
        t.node_id = "xyz".into();
        assert!(t.identity().is_err());
    }
}
