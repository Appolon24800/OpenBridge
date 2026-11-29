# Flow15 phone proxy

`:core:proxy` implements the phone side of the Samsung Flow15 RFCOMM internet proxy.
The JVM-pure protocol and relay live in `Flow15Protocol.kt` and `Flow15Relay.kt`.
`Flow15AndroidServer.kt` contains only the Android RFCOMM listener.

## Protocol API

`Flow15Codec.encode(Flow15Message)` writes one message using the big-endian, opcode-driven
format from dossier §2.3. `Flow15Codec.decodeFrame` parses one complete frame and returns
`Flow15Frame`, including `unverified` caveats and value warnings. `Flow15StreamDecoder`
accepts arbitrary stream chunks and returns message or terminal error events. Flow15 has no
resynchronisation marker, so callers should close a link after an error.

There is one data class for every documented message: TCP open/write/close, UDP datagrams
and failures, ping, acknowledgement, probes, package name, network state, and handshake
messages. IPv4 fields use dotted decimal strings. Payloads use `ByteArray` and u16 length
fields are checked before encoding.

## Relay API

Construct `Flow15Relay` with a `Flow15ServerSocketFactory` and a `Flow15SocketFactory`.
`start()` opens the injected `ServerSocket` and accepts peers. `accept(Socket)` admits an
already-connected stream, which is the entry point used by Android. The default socket
factory opens ordinary TCP and UDP sockets on the phone's default network. Tests can inject
fakes. `close()` closes the listener, peer links, and real TCP/UDP sessions.

The relay sends the fixed handshake acknowledgement, the configured active network state,
TCP acknowledgements, ping echoes, and zero-filled pull probe chunks. It limits sessions,
frame size, and idle time through `Flow15RelayConfig` and `Flow15Limits`.

## Android wiring

`Flow15AndroidServer` listens with
`BluetoothAdapter.listenUsingRfcommWithServiceRecord("Flow15", FLOW15_UUID)`, wraps each
accepted `BluetoothSocket` in `BluetoothSocketStreams` and `RfcommSocketAdapter`, and passes
it to `Flow15Relay.accept`. The Samsung UUID is
`e9dc66d5-e94f-4ba5-809d-cc5595eefa71`. The caller must hold `BLUETOOTH_CONNECT`.

No app or UI code is included. A later `ConnectionService` should create the relay, start this
listener while the companion association is active, and stop both when it is lost.

## Verification and open questions

The unit tests cover all 18 documented opcodes, incremental parsing, malformed frames,
Python decoder agreement, TCP and UDP loopback, concurrent sessions, and peer isolation.
The protocol caveats exposed by `Flow15Frame.unverified` mirror S4.0. They include the
TCP_OPEN/UDP_V2 `x` fields, handshake fields and bodies, PACKAGE_NAME prefix and meaning,
UDP address roles, probe semantics, and the watch-sent ACK direction.

Only an H4 stock-watch capture can settle which UUID the watch dials, whether dialing is
gated on the data-layer session, handshake body semantics, the UDP/DNS resolver behavior,
the exact meaning of the unverified fields, and production throughput.
