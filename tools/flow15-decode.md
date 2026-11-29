# Flow15 decode tools (S4.0)

Two decoders for the Wear OS companion **internet proxy** protocol ("Flow15"/legacy "Flow"),
both built from `docs/tethering/dossier.md` §2.3:

| Tool | Use it for |
|---|---|
| `tools/flow15_decode.py` | Exact byte-level checks: unit tests for our proxy (A′), decoding exported RFCOMM payloads, scripted diffs between captures (H4a vs H4b). It is also an **encoder** (`encode()`). Python 3 stdlib only. |
| `tools/flow15-dissector.lua` | Browsing HCI snoop captures in Wireshark/tshark: per-frame tree, filters (`flow15.dst_port == 53`), expert info, Info column. |

Supporting files: `tools/test_flow15_decode.py` (tests for both),
`tools/test_flow15_dissector.lua` + `tools/flow15_wsmock.lua` (Lua test harness on a stub
Wireshark API; **not** plugins, don't install them).

Protocol in one paragraph: secure RFCOMM socket, phone = server, service UUID
`e9dc66d5-e94f-4ba5-809d-cc5595eefa71` (Samsung plugin; Pixel app reportedly `6a1eafb1-…`;
legacy "Flow" `fafbdd20-…`). Each message is `opcode(1)` + fixed fields, plus for some opcodes a
`u16 len` and `len` payload bytes. All big-endian, **no outer length prefix**, IPv4 only, and no DNS
opcode (DNS goes as UDP to port 53). An unknown opcode makes the stock phone drop the link, so neither
tool tries to resynchronise after one.

## Opcodes and field names (identical in both tools)

Wireshark field = `flow15.<python field name>`. "(unverified)" = the dossier marks it
INFERRED/UNKNOWN. Python lists it in `m["unverified"]` and adds the suffix when printing. Wireshark appends
" (unverified)" to the item and adds a Chat-level expert note `flow15.unverified`.

| Op | Name | Fields | Unverified |
|---|---|---|---|
| 0x01 | TCP_OPEN | stream_id, dst_ip, dst_port, x | x |
| 0x02 | TCP_CLOSE | stream_id | |
| 0x03 | TCP_WRITE | stream_id, len, payload | |
| 0x04 | UDP_DATAGRAM | ip, port, len, payload | ip (src vs dst role) |
| 0x05 | PING | nonce | |
| 0x06 | ACK | stream_id | direction, when sent by the watch |
| 0x07 | UDP_DATAGRAM_FAILURE | ip, port, len, payload | ip (role) |
| 0x08 | PULL_REQUEST | id, nbytes | |
| 0x09 | PULL_DATA | id, len, data | |
| 0x0A | PACKAGE_NAME | prefix, len, package | prefix, package |
| 0x0B | ACTIVE_NETWORK_STATE | network_type, is_metered (+ `network_type_name` in Python) | |
| 0x0C | PUSH_REQUEST | id, n | n |
| 0x0D | PUSH_DATA | id, len, data | data |
| 0x0E | UDP_V2_DATAGRAM | src_ip, src_port, dst_ip, dst_port, x, len, payload | x; layout, when sent by the watch |
| 0x0F | UDP_V2_FAILURE | src_ip, src_port, dst_ip, dst_port, len, payload | |
| 0x10 | HANDSHAKE_START | a, len, body | a, body |
| 0x11 | HANDSHAKE_ACK | version, len, body | version, len |
| 0x12 | HANDSHAKE_DONE | a, len, body | a, body |

Warnings (Python `m["warnings"]`, Wireshark expert `flow15.bad_value` / `flow15.wrong_direction`):
the opcode is not documented for the observed direction; network_type is outside −1…6; is_metered > 1; PULL_DATA
is not all zeros; PACKAGE_NAME is not UTF-8; HANDSHAKE_ACK version ≠ 5 or body ≠ 0; zero-length TCP_WRITE.

## Python: `flow15_decode.py`

```sh
python3 tools/flow15_decode.py --help
```

Input modes:

- **Hex lines** (default). One message per line, `#` comments, optional direction token first
  (`W>P`, `W->P`, `<`, `RX` = watch→phone; `P>W`, `P->W`, `>`, `TX` = phone→watch).
  `--reassemble` carries a partial message on to the next line of the same direction.
  ```sh
  printf 'P>W 11 00000005 0000\nP>W 0b 00000001 00\n' | python3 tools/flow15_decode.py
  ```
- `--stream`: all the hex is one byte stream (one direction). `--binary`: a raw binary file.
- `--tshark`: tab-separated `frame.number, hci_h4.direction, btrfcomm.dlci, data.data`. Reassembles
  per (DLCI, direction). Filter with `--dlci N` (repeatable, decimal or `0x..`). `--capture-side
  watch` if the snoop log came from the watch (default `phone`: HCI Sent = P→W).
  ```sh
  tshark -r captures/<s>/hci.log --disable-protocol flow15 \
    -Y 'btrfcomm.len > 0' -T fields -e frame.number -e hci_h4.direction \
    -e btrfcomm.dlci -e data.data > /tmp/rfcomm.tsv
  python3 tools/flow15_decode.py --tshark --dlci <DLCI> /tmp/rfcomm.tsv
  ```
  `--disable-protocol flow15` (and no `-d …,wear` for that DLCI) keeps the payload in
  `data.data`. If the Lua dissector claims it, `data.data` is empty and the line is skipped.
- `--json`: one JSON object per message (bytes as hex), for diffing H4a vs H4b.

Exit code 0 = everything decoded. 1 = an error (unknown opcode, incomplete trailing message).

Library use (our proxy's tests): `decode_frame(bytes, direction)`, `decode_stream(...)`,
`StreamDecoder(dir).feed(chunk)`, `message_length(buf)` (returns None = need more bytes),
`encode("TCP_WRITE", stream_id=1, payload=b"...")` (length fields filled in).

## Wireshark: `flow15-dissector.lua`

Install (stand-alone, unlike `wear_dissector.lua` it needs nothing appended):

```sh
mkdir -p ~/.local/lib/wireshark/plugins
cp tools/flow15-dissector.lua ~/.local/lib/wireshark/plugins/
```

Windows: `%APPDATA%\Wireshark\plugins\`. macOS: `~/.local/lib/wireshark/plugins/` (Wireshark ≥ 3.x).
Check: Help → About → Plugins lists it, or `tshark -G protocols | grep flow15`. After editing it,
use Analyze → Reload Lua Plugins. The display filter is `flow15`.

How frames reach it, in the order the RFCOMM dissector tries:

1. **Decode As / DLCI preference.** Analyze → Decode As… → field "RFCOMM Channel"/DLCI → FLOW15.
   CLI: `tshark -d btrfcomm.dlci==<DLCI>,flow15`. Or set Preferences → Protocols → FLOW15 →
   "DLCIs" (comma list) to make it permanent. Use this when the capture started after the link
   came up.
2. **SDP UUID.** If the capture includes the SDP exchange (the watch looking up the Flow15
   UUID), Wireshark associates the DLCI with that service UUID, and the dissector is registered in the
   `bluetooth.uuid` table for all three UUIDs above. The UUID string spelling differs between
   Wireshark versions, so several spellings are registered. If this does not trigger on your
   version, use 1 or 3.
3. **Heuristic** (on by default; toggle in Analyze → Enabled Protocols, search "flow15"; the heuristic entry name is assigned by Wireshark).
   It claims a DLCI when one frame parses as an exact run of complete messages with plausible
   values (network type in range, HANDSHAKE_ACK = `00000005 0000`). After that it follows the DLCI in both
   directions, including continuation frames. The data layer's u32 length prefix starts with 0x00,
   which is not an opcode, so it is rejected. A short binary frame on some other service could
   still be misclaimed. If that happens, disable the heuristic and use Decode As.

Preferences: **HCI log captured on** (Phone/Watch, which sets the direction mapping; on the phone, Sent = P→W),
**Reassemble** (default on), **DLCIs**.

Reassembly: on the first (sequential) pass it keeps a carry buffer per (ACL handle, DLCI,
direction). Frames in the middle of a message show `flow15.continuation`. The frame that completes it
shows the full message on a "Reassembled Flow15" data tab (`flow15.reassembled_from` = bytes
carried over). A trailing incomplete message shows `flow15.partial` (Note). With reassembly
off it is shown as Error `flow15.truncated` instead.

Expert infos: `flow15.unknown_opcode` (Error, stream abandoned), `flow15.dead` (Warn, later
frames of an abandoned stream), `flow15.truncated`, `flow15.partial.expert`,
`flow15.continuation.expert`, `flow15.bad_value`, `flow15.wrong_direction`, `flow15.unverified`.

Useful filters for the dossier §5 checks: `flow15.opcode == 0x10 || flow15.opcode == 0x11 ||
flow15.opcode == 0x12` (handshake), `flow15.opcode == 0x0b` (network state),
`flow15.port == 53 || flow15.dst_port == 53` (DNS), `flow15.opcode == 0x01` (TCP opens),
`flow15.opcode == 0x0a` (package names), `flow15.opcode in {8 9 12 13}` (probes).
Field statistics: Statistics → Conversations does not apply. Use `tshark -T fields -e flow15.len`.

## How the two correspond

- The same opcode table: Python `_OPS` = Lua `OPS`, with the same field names, the same unverified notes
  and the same direction rules (ACK and UDP_V2 lose their "unverified" note when sent by the phone).
- The same value checks. Python warnings = Lua `flow15.bad_value` / `flow15.wrong_direction`.
- The same direction mapping: HCI Sent on the phone = P→W (`--capture-side` / preference).
- The same stream handling: reassembly per DLCI and direction; stop at an unknown opcode.
- Parity is enforced: `test_flow15_decode.py::LuaDissector` decodes every hand vector with
  Python, then runs the Lua dissector on the same bytes (stub Wireshark API) and compares every
  field and unverified flag. Run everything with:
  ```sh
  python3 -m pytest tools/test_flow15_decode.py     # or: python3 -m unittest tools/test_flow15_decode.py
  ```
  The Lua part is skipped if no `lua` interpreter is on PATH.

Limitations: the stub does not prove the plugin loads in a real Wireshark (not installed on the
build machine). Expect small API differences on old versions (< 3.6). Two RFCOMM frames for
the same DLCI in one HCI packet share a cache slot. The `bluetooth.uuid` spelling is unconfirmed.
