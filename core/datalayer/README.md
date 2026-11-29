# core/datalayer: session layer and companion records

Android library, `org.openbridge.datalayer`, on `:core:transport`. Its sources import no `android.*`
class, so the unit tests run on the plain JVM. The full microG engine port from
docs/porting/port-inventory.md §2.2 (engine class, SQLite node database, assets) is not done. The module
holds what the real watch has needed so far.

## Package `session`

| Class | Role |
|---|---|
| `SessionManager` | Owns the phone-role session with one watch: opens a link through a `StreamPairFactory`, runs a `WearableConnection` in PHONE role, reconnects with backoff, publishes `StateFlow<SessionState>`, and runs the account check of a phone transfer. |
| `HandshakeConfig` | The values we put on the wire. Defaults come from core/transport and every field can be overridden (the app's debug settings). |
| `NodeIdentity`, `NodeIdentityStore`, `NodeIds` | Who we are: node id (lowercase hex, generated once and kept in prefs `cw_node` / `node_id`), name, Android id, network id. |
| `SeqIdStore` | Persistent per-node sequence ids for the records we publish. `current` goes in our `SyncStart` and `next` is always above it. |
| `StreamPair`, `StreamPairFactory`, `TcpStreamPairFactory` | One byte link and how to open it. The app adds the RFCOMM one. |
| `FrameTap` | `TappedFrameLink` reports every frame, `CsvFrameDump` writes the testserver `*.frames.csv` format (read it with `tools/datalayer_trace.py --csv`), `FrameDescriber` prints one frame. |

## Package `companion`

The records a stock companion phone publishes about itself after `SyncStart`. Evidence and wire format
are in docs/samsung/companion-identity.md.

| Class | Role |
|---|---|
| `CompanionProfile` | Which app advertises which capabilities, and which apps trust each other. `SAMSUNG_WATCH6_PLUGIN` is what OpenBridge advertises. The nested `CompanionRecords` builds the data items. |
| `AppIdentity` | Package name plus certificate SHA-1, the pair the data layer uses to identify an app. |
| `CompanionAdvertiser` | A `TransportListener` that publishes the profile once per connection when the peer's `SyncStart` arrives, with ids from a `SeqIdStore`. |

The upsteam `CapabilityManager` served the client API inside GMS. OpenBridge has no client API to serve,
so the `companion` package publishes the records directly.

## Tests

From the root: `./gradlew --offline :core:datalayer:testDebugUnitTest`. 41 tests cover the handshake and
reconnect lifecycle, a phone transfer, identity and config, the frame tap, `SeqIdStore`, the companion
records (two tests compare the bytes with the stock S21 capture of 2026-11-27), the advertiser, and a TCP
run against the S1.3 fake watch when it is installed.
