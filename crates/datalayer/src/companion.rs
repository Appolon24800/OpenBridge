//! The records a stock companion phone publishes about itself after `SyncStart`: which app advertises
//! which capability, and which app on the phone trusts which app on the watch.
//! Evidence and wire format: docs/samsung/companion-identity.md.

use std::sync::{Arc, Mutex};

use openbridge_transport::apps;
use openbridge_transport::proto::{AppKey, SetDataItem, SyncStart};
use openbridge_transport::{Conn, Listener, LogFn, LogLevel};
use prost::Message;

use crate::{lock, Clock, SeqIds};

/// The capability by which the watch's extension finds its phone.
pub const WCS_EXTENSION_FOR_WEARABLE: &str = "wcs_extension/wcs_extension_for_wearable";
/// The capability by which the watch's media controller finds the node for its volume commands and
/// "resume playback" (`/w_apps_media_controller/<msgId>`). Without it the watch keeps the last node it had.
pub const LEGACY_MEDIA_CONTROL: &str = "w_apps_media_controller";
/// The capability by which the watch's media app finds the phone it controls.
pub const MEDIA_BRIDGING: &str = "adaptive_media_bridging";
/// The capability by which the watch's Samsung Health finds its phone.
pub const SAMSUNG_HEALTH_SYNC: &str = "samsung_health_wearable_interaction_protocol";

/// A capability `app` advertises.
#[derive(Clone, Debug, PartialEq)]
pub struct Capability {
    pub app: AppKey,
    pub name: String,
}

/// `app` on this phone exchanges data with `peers` on the watch.
#[derive(Clone, Debug, PartialEq)]
pub struct TrustRule {
    pub app: AppKey,
    pub peers: Vec<AppKey>,
}

/// What this phone says it is.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Profile {
    /// In wire order.
    pub capabilities: Vec<Capability>,
    pub trust: Vec<TrustRule>,
}

impl Profile {
    /// The capability the watch needs to pick its phone, those of the two media bridges in the order of
    /// the S21, and the plugin's trust in the watch's extension. The stock plugin advertises 50
    /// capabilities. The others promise features OpenBridge does not have.
    pub fn plugin() -> Self {
        let capability = |name: &str| Capability {
            app: apps::plugin(),
            name: name.into(),
        };
        Self {
            capabilities: [WCS_EXTENSION_FOR_WEARABLE, LEGACY_MEDIA_CONTROL, MEDIA_BRIDGING]
                .map(capability)
                .into(),
            trust: vec![TrustRule {
                app: apps::plugin(),
                peers: vec![apps::watch_extension()],
            }],
        }
    }

    /// What makes this phone the one whose alarms alert on the watch. It goes with the code that tells
    /// the watch. Record: docs/samsung/alarm-bridge.md.
    pub fn alarm() -> Self {
        Self {
            capabilities: vec![Capability {
                app: apps::plugin(),
                name: crate::alarm::CAPABILITY.into(),
            }],
            trust: Vec::new(),
        }
    }

    /// What makes this phone the phone of the watch's Samsung Health. It goes with the code that answers
    /// what the watch then sends. Record: docs/health/samsung-health-sync.md.
    pub fn health() -> Self {
        Self {
            capabilities: vec![Capability {
                app: apps::health_phone(),
                name: SAMSUNG_HEALTH_SYNC.into(),
            }],
            trust: vec![TrustRule {
                app: apps::health_phone(),
                peers: vec![apps::health_watch()],
            }],
        }
    }
}

/// The certificate digest as 20 bytes, or `None` when it is not 40 lowercase hex characters.
pub(crate) fn digest_bytes(app: &AppKey) -> Option<Vec<u8>> {
    let hex = app.signature_digest.as_deref()?;
    if hex.len() != 40 || !hex.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')) {
        return None;
    }
    (0..40).step_by(2).map(|i| u8::from_str_radix(&hex[i..i + 2], 16).ok()).collect()
}

/// `wear://<node>/capabilities/<package>/<digest>/<name>`. The name is percent-encoded twice, so a `/` in
/// it becomes `%252F` and never splits the path.
pub fn capability_uri(node: &str, app: &AppKey, name: &str) -> String {
    let (package, digest) = (app.package_name(), app.signature_digest());
    format!(
        "wear://{node}/capabilities/{package}/{digest}/{}",
        percent_encode(&percent_encode(name))
    )
}

/// Encodes everything but `A-Z a-z 0-9 - _ . ~`.
fn percent_encode(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for b in text.bytes() {
        if b.is_ascii_alphanumeric() || b"-_.~".contains(&b) {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

/// A record about this node. Its owner is Google Play services, which publishes for the app in the path.
fn record(node: &str, uri: String, data: Vec<u8>, seq_id: i64, last_modified: i64) -> SetDataItem {
    let owner = apps::gms();
    SetDataItem {
        package_name: owner.package_name,
        uri: Some(uri),
        data: Some(data),
        seq_id: Some(seq_id),
        deleted: Some(false),
        source: Some(node.into()),
        signature_digest: owner.signature_digest,
        last_modified: Some(last_modified),
        ..Default::default()
    }
}

/// The record of a capability that is present. The S21 writes `s` or `d` for one: both mean present, and a
/// capability is removed by deleting its record.
pub fn capability_record(node: &str, capability: &Capability, seq_id: i64, last_modified: i64) -> SetDataItem {
    record(
        node,
        capability_uri(node, &capability.app, &capability.name),
        b"s".into(),
        seq_id,
        last_modified,
    )
}

/// The one record with every trust rule of the node.
pub fn trust_record(node: &str, rules: &[TrustRule], seq_id: i64, last_modified: i64) -> SetDataItem {
    record(
        node,
        format!("wear://{node}/trusted_packages"),
        trusted_packages(rules),
        seq_id,
        last_modified,
    )
}

#[derive(Clone, PartialEq, Message)]
struct TrustedPackages {
    #[prost(message, repeated, tag = "1")]
    entries: Vec<TrustEntry>,
}

#[derive(Clone, PartialEq, Message)]
struct TrustEntry {
    #[prost(message, optional, tag = "1")]
    app: Option<TrustedApp>,
    #[prost(message, repeated, tag = "2")]
    peers: Vec<TrustedApp>,
}

/// An app key with its digest as raw bytes.
#[derive(Clone, PartialEq, Message)]
struct TrustedApp {
    #[prost(string, optional, tag = "1")]
    package: Option<String>,
    #[prost(bytes = "vec", optional, tag = "2")]
    digest: Option<Vec<u8>>,
}

fn trusted_packages(rules: &[TrustRule]) -> Vec<u8> {
    let app = |key: &AppKey| TrustedApp {
        package: key.package_name.clone(),
        digest: digest_bytes(key),
    };
    let entry = |r: &TrustRule| TrustEntry {
        app: Some(app(&r.app)),
        peers: r.peers.iter().map(app).collect(),
    };
    TrustedPackages {
        entries: rules.iter().map(entry).collect(),
    }
    .encode_to_vec()
}

/// Publishes the [`Profile`] once per connection, when the watch's `SyncStart` arrives. That is when a
/// stock phone sends these records (S21 capture of 2026-11-27, packets 1800 to 1838).
pub struct CompanionAdvertiser {
    profile: Profile,
    seq_ids: SeqIds,
    enabled: Box<dyn Fn() -> bool + Send + Sync>,
    /// What a feature with a switch adds, read when the records are published. Its capabilities follow
    /// the profile's own, and its trust rules join the one `trusted_packages` record.
    extras: Box<dyn Fn() -> Profile + Send + Sync>,
    clock: Clock,
    log: LogFn,
    /// The last connection the records went out on: the watch may repeat its `SyncStart`.
    published: Mutex<Option<u64>>,
}

impl CompanionAdvertiser {
    pub fn new(
        profile: Profile,
        seq_ids: SeqIds,
        enabled: impl Fn() -> bool + Send + Sync + 'static,
        extras: impl Fn() -> Profile + Send + Sync + 'static,
        clock: Clock,
        log: LogFn,
    ) -> Arc<Self> {
        let (enabled, extras) = (Box::new(enabled), Box::new(extras));
        Arc::new(Self {
            profile,
            seq_ids,
            enabled,
            extras,
            clock,
            log,
            published: Mutex::default(),
        })
    }

    /// The first id is above the value this connection advertised for the node, so the watch never takes
    /// a new record for an old one, also after a restart.
    fn publish(&self, conn: &Conn) {
        if !(self.enabled)() || !conn.is_open() || lock(&self.published).replace(conn.id()) == Some(conn.id()) {
            return;
        }
        let node = conn.local_node_id();
        let extra = (self.extras)();
        let mut floor = conn.advertised_seq_id(&node);
        let mut next = || {
            floor = (self.seq_ids)(&node, floor);
            floor
        };
        for capability in self.profile.capabilities.iter().chain(&extra.capabilities) {
            let seq = next();
            if conn
                .send_data_item(capability_record(&node, capability, seq, (self.clock)()))
                .is_err()
            {
                return;
            }
            self.info(&format!(
                "capability {} as {} (seq {seq})",
                capability.name,
                capability.app.package_name()
            ));
        }
        let trust: Vec<_> = self.profile.trust.iter().chain(&extra.trust).cloned().collect();
        if trust.is_empty() {
            return;
        }
        let seq = next();
        if conn.send_data_item(trust_record(&node, &trust, seq, (self.clock)())).is_ok() {
            let rules: Vec<_> = trust.iter().map(describe).collect();
            self.info(&format!("trusted_packages: {} (seq {seq})", rules.join(", ")));
        }
    }

    /// Publishes one capability now, on `conn`: for a feature that was switched on while the watch is
    /// connected. Nothing goes out on a closed link.
    pub fn advertise(&self, conn: &Conn, capability: &Capability) {
        if !conn.is_open() {
            return;
        }
        let node = conn.local_node_id();
        let seq = (self.seq_ids)(&node, conn.advertised_seq_id(&node));
        if conn
            .send_data_item(capability_record(&node, capability, seq, (self.clock)()))
            .is_ok()
        {
            self.info(&format!(
                "capability {} as {} (seq {seq})",
                capability.name,
                capability.app.package_name()
            ));
        }
    }

    fn info(&self, record: &str) {
        (self.log)(LogLevel::Info, &format!("Companion record published: {record}"));
    }
}

fn describe(rule: &TrustRule) -> String {
    let peers: Vec<_> = rule.peers.iter().map(|p| p.package_name()).collect();
    format!("{} trusts {}", rule.app.package_name(), peers.join(", "))
}

impl Listener for CompanionAdvertiser {
    fn on_sync_start(&self, conn: &Conn, _sync: &SyncStart) {
        self.publish(conn);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::{hex, log, seq_ids};
    use openbridge_transport::testkit::FakeConnection;
    use openbridge_transport::MemoryStore;

    const S21: &str = "b289a3f5";

    /// Packets 1803 and 1809 of captures/2026-11-27_stock-transfer. They hold package names and public
    /// certificate digests only.
    const S21_TRUSTED_PACKAGES: &str = "0a16636f6d2e676f6f676c652e616e64726f69642e676d731220776561723a2f2f62323839613366352f747275737465645f7061636b6167657322780a760a390a21636f6d2e73616d73756e672e7765617261626c652e776174636836706c7567696e12149ca5170f381919dfe0446fcdab18b19a143b316312390a21636f6d2e73616d73756e672e616e64726f69642e7763732e657874656e73696f6e12149ca5170f381919dfe0446fcdab18b19a143b3163286430003a0862323839613366354a283338393138613435336430373139393335346638623139616630356563363536326365643537383850f2a2cdf0a134";
    const S21_CAPABILITY: &str = "0a16636f6d2e676f6f676c652e616e64726f69642e676d73129401776561723a2f2f62323839613366352f6361706162696c69746965732f636f6d2e73616d73756e672e7765617261626c652e776174636836706c7567696e2f396361353137306633383139313964666530343436666364616231386231396131343362333136332f7763735f657874656e73696f6e25323532467763735f657874656e73696f6e5f666f725f7765617261626c65220173287630003a0862323839613366354a283338393138613435336430373139393335346638623139616630356563363536326365643537383850dfa3cdf0a134";

    fn plain(seq: SeqIds, profile: fn() -> Profile, log: LogFn) -> Arc<CompanionAdvertiser> {
        CompanionAdvertiser::new(Profile::plugin(), seq, || true, profile, Arc::new(|| 1_800_000_000_000), log)
    }

    fn publish(advertiser: &CompanionAdvertiser, conn: &Arc<FakeConnection>) -> Vec<SetDataItem> {
        advertiser.on_sync_start(&conn.conn(), &SyncStart::default());
        conn.items()
    }

    fn trust_lines(item: &SetDataItem) -> Vec<String> {
        let packages = TrustedPackages::decode(item.data()).unwrap();
        let name = |a: &TrustedApp| {
            assert_eq!(a.digest().len(), 20);
            a.package().to_string()
        };
        packages
            .entries
            .iter()
            .map(|e| {
                let peers: Vec<_> = e.peers.iter().map(name).collect();
                format!("{} trusts {}", name(e.app.as_ref().unwrap()), peers.join(", "))
            })
            .collect()
    }

    #[test]
    fn the_records_are_byte_identical_to_the_stock_phone() {
        let capability = Capability {
            app: apps::plugin(),
            name: WCS_EXTENSION_FOR_WEARABLE.into(),
        };
        let item = capability_record(S21, &capability, 118, 1_795_800_912_351);
        assert_eq!(hex(&item.encode_to_vec()), S21_CAPABILITY);
        let item = trust_record(S21, &Profile::plugin().trust, 100, 1_795_800_912_242);
        assert_eq!(hex(&item.encode_to_vec()), S21_TRUSTED_PACKAGES);
    }

    #[test]
    fn a_capability_name_never_splits_the_path() {
        let uri = |name| capability_uri("73be8fe4", &apps::watch_extension(), name);
        let base = "wear://73be8fe4/capabilities/com.samsung.android.wcs.extension/9ca5170f381919dfe0446fcdab18b19a143b3163/";
        assert_eq!(
            uri("/account/capability/watch/account_apis"),
            format!("{base}%252Faccount%252Fcapability%252Fwatch%252Faccount_apis")
        );
        assert_eq!(uri("wcs_extension"), format!("{base}wcs_extension"));
    }

    #[test]
    fn the_trust_record_holds_every_rule_and_peer() {
        let other = apps::app("com.example.other", &format!("{}01", "00".repeat(19)));
        let rules = [
            TrustRule {
                app: apps::plugin(),
                peers: vec![apps::watch_extension(), other.clone()],
            },
            TrustRule {
                app: other,
                peers: vec![apps::plugin()],
            },
        ];
        assert_eq!(
            trust_lines(&trust_record(S21, &rules, 1, 1)),
            [
                "com.samsung.wearable.watch6plugin trusts com.samsung.android.wcs.extension, com.example.other",
                "com.example.other trusts com.samsung.wearable.watch6plugin"
            ]
        );
    }

    #[test]
    fn a_digest_is_40_lowercase_hex_characters() {
        assert_eq!(digest_bytes(&apps::gms()).unwrap().len(), 20);
        for bad in ["9CA5170F381919DFE0446FCDAB18B19A143B3163", "9ca5", "", &"é".repeat(20)] {
            assert_eq!(digest_bytes(&apps::app("com.example", bad)), None, "{bad}");
        }
    }

    #[test]
    fn the_records_go_out_once_the_watch_starts_its_sync_in_the_stock_order() {
        let (log, lines) = log();
        let advertiser = plain(seq_ids(Arc::new(MemoryStore::default())), Profile::default, log);
        let conn = FakeConnection::new();
        let items = publish(&advertiser, &conn);

        let plugin = "wear://a1b2c3d4/capabilities/com.samsung.wearable.watch6plugin/9ca5170f381919dfe0446fcdab18b19a143b3163/";
        assert_eq!(
            items.iter().map(|i| i.uri().to_string()).collect::<Vec<_>>(),
            [
                format!("{plugin}wcs_extension%252Fwcs_extension_for_wearable"),
                format!("{plugin}w_apps_media_controller"),
                format!("{plugin}adaptive_media_bridging"),
                "wear://a1b2c3d4/trusted_packages".into()
            ]
        );
        assert_eq!(items.iter().map(|i| i.seq_id()).collect::<Vec<_>>(), [1, 2, 3, 4]);
        for item in &items {
            assert_eq!(item.package_name(), "com.google.android.gms");
            assert_eq!(item.signature_digest, apps::gms().signature_digest);
            assert_eq!(item.source(), "a1b2c3d4");
            assert_eq!(item.deleted, Some(false));
            assert_eq!(item.last_modified(), 1_800_000_000_000);
        }
        assert!(items[..3].iter().all(|i| i.data() == b"s"));
        assert_eq!(
            lines.lock().unwrap()[..],
            [
                "Companion record published: capability wcs_extension/wcs_extension_for_wearable as com.samsung.wearable.watch6plugin (seq 1)",
                "Companion record published: capability w_apps_media_controller as com.samsung.wearable.watch6plugin (seq 2)",
                "Companion record published: capability adaptive_media_bridging as com.samsung.wearable.watch6plugin (seq 3)",
                "Companion record published: trusted_packages: com.samsung.wearable.watch6plugin trusts com.samsung.android.wcs.extension (seq 4)",
            ]
        );

        assert_eq!(publish(&advertiser, &conn).len(), 4, "a repeated SyncStart publishes nothing");
    }

    #[test]
    fn a_disabled_advertiser_or_a_closed_connection_publishes_nothing() {
        let store = Arc::new(MemoryStore::default());
        let off = CompanionAdvertiser::new(
            Profile::plugin(),
            seq_ids(store.clone()),
            || false,
            Profile::default,
            Arc::new(|| 1),
            log().0,
        );
        assert!(publish(&off, &FakeConnection::new()).is_empty());
        let closed = FakeConnection::new();
        closed.close();
        assert!(publish(&plain(seq_ids(store), Profile::default, log().0), &closed).is_empty());
    }

    #[test]
    fn sequence_ids_stay_above_the_advertised_value_and_grow_across_connections() {
        let advertiser = plain(seq_ids(Arc::new(MemoryStore::default())), Profile::default, log().0);
        let ids = |items: Vec<SetDataItem>| items.iter().map(|i| i.seq_id()).collect::<Vec<_>>();
        let first = FakeConnection::new();
        *first.advertised.lock().unwrap() = 40;
        assert_eq!(ids(publish(&advertiser, &first)), [41, 42, 43, 44]);
        let second = FakeConnection::new();
        *second.advertised.lock().unwrap() = 44;
        assert_eq!(ids(publish(&advertiser, &second)), [45, 46, 47, 48]);
    }

    #[test]
    fn the_alarms_add_their_capability_to_the_companion_records() {
        let advertiser = plain(seq_ids(Arc::new(MemoryStore::default())), Profile::alarm, log().0);
        let items = publish(&advertiser, &FakeConnection::new());
        assert_eq!(items.iter().map(|i| i.seq_id()).collect::<Vec<_>>(), [1, 2, 3, 4, 5]);
        assert_eq!(
            items[3].uri(),
            "wear://a1b2c3d4/capabilities/com.samsung.wearable.watch6plugin/9ca5170f381919dfe0446fcdab18b19a143b3163/%252Fc_alarm%252Fcapability"
        );
        assert_eq!(items[3].data(), b"s");
        // Without the alarm feature: the trust record is that of the plugin alone.
        assert_eq!(
            trust_lines(&items[4]),
            ["com.samsung.wearable.watch6plugin trusts com.samsung.android.wcs.extension"]
        );
    }

    #[test]
    fn one_capability_goes_out_on_the_current_connection() {
        let (log, lines) = log();
        let advertiser = plain(seq_ids(Arc::new(MemoryStore::default())), Profile::default, log);
        let conn = FakeConnection::new();
        *conn.advertised.lock().unwrap() = 40;
        let capability = Capability {
            app: apps::plugin(),
            name: crate::alarm::CAPABILITY.into(),
        };
        advertiser.advertise(&conn.conn(), &capability);
        advertiser.advertise(&conn.conn(), &capability);
        let items = conn.items();
        assert_eq!(
            items.iter().map(|i| i.seq_id()).collect::<Vec<_>>(),
            [41, 42],
            "above what the watch holds, once a call"
        );
        assert!(items[1].uri().ends_with("%252Fc_alarm%252Fcapability"));
        assert_eq!(
            lines.lock().unwrap()[..],
            [
                "Companion record published: capability /c_alarm/capability as com.samsung.wearable.watch6plugin (seq 41)",
                "Companion record published: capability /c_alarm/capability as com.samsung.wearable.watch6plugin (seq 42)",
            ]
        );
        let closed = FakeConnection::new();
        closed.close();
        advertiser.advertise(&closed.conn(), &capability);
        assert!(closed.items().is_empty());
    }

    #[test]
    fn the_extras_add_their_capability_and_join_the_one_trust_record() {
        let advertiser = plain(seq_ids(Arc::new(MemoryStore::default())), Profile::health, log().0);
        let items = publish(&advertiser, &FakeConnection::new());
        assert_eq!(items.iter().map(|i| i.seq_id()).collect::<Vec<_>>(), [1, 2, 3, 4, 5]);
        assert_eq!(
            items[3].uri(),
            "wear://a1b2c3d4/capabilities/com.sec.android.app.shealth/9741a0f330dc2e8619b76a2597f308c37dbe30a2/samsung_health_wearable_interaction_protocol"
        );
        assert_eq!(
            items[3].package_name(),
            "com.google.android.gms",
            "Play services publishes for the app"
        );
        assert_eq!(
            trust_lines(&items[4]),
            [
                "com.samsung.wearable.watch6plugin trusts com.samsung.android.wcs.extension",
                "com.sec.android.app.shealth trusts com.samsung.android.wear.shealth"
            ]
        );
    }
}
