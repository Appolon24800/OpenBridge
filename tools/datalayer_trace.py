#!/usr/bin/env python3
"""Wear OS data-layer trace decoder (RFCOMM record 5e8945b0-…).

Decodes the protobuf messages a phone and a watch exchange on the Wear OS data-layer
RFCOMM channel. Two input formats:

  * an Android HCI snoop log (btsnoop, H4 encoding), as written by Developer options
    "Bluetooth HCI snoop log" or ``adb shell btdump``;
  * a ``*.frames.csv`` dump written by OpenBridge or the testserver: one encoded
    ``MessagePiece`` per row, ``seq,dir,len,hex``.

Layers (docs/protocol/handshake-sequence.md, message-catalog.md):

  snoop -> L2CAP (fragment reassembly) -> RFCOMM (UIH frames, DLCI 1..30)
        -> u32 big-endian length prefix -> ``MessagePiece`` -> ``RootMessage``

Field numbers come from core/transport/src/main/proto/wearable.proto (microG's
wearable.proto plus OpenBridge's additions). Fields that proto does not name are printed
as ``fNN``. Stdlib only.

Directions: ``TX`` is phone -> watch and ``RX`` is watch -> phone. That matches the CSV
meaning and a snoop log recorded on the phone (0 = sent). For a snoop recorded on the
watch pass ``--side watch``.

Times come from the snoop timestamps, shown in this machine's local zone. Some phones write
local time into a snoop log as if it were UTC; the Galaxy S21 capture of 2026-11-27 is one
hour ahead of its own logcat for that reason. Compare a known event with the phone's log and
pass the difference as ``--time-offset`` hours (``-1`` for that capture). A CSV dump has no
times.

Module API:
  decode_protobuf(data) -> dict                 {field number: [values in wire order]}
  messages_from_csv(path) -> list[Message]
  messages_from_snoop(path, dlci=20, side="phone") -> list[Message]
  data_item(message) -> dict | None             decoded ``SetDataItem``
  rpc(message) -> dict | None                   decoded ``Request``
  connect_fields(message) -> dict               decoded ``Connect``
  describe(message) -> str                      one line
  protobuf_tree(data) -> str | None             indented dump, None if not a protobuf
  decode_data_bundle(data) -> dict | None       the DataMap of a data item (Google's DataBundle)
  bridger_item(message) -> dict | None          a bridged notification (path parts and its DataMap)
  bundle_tree(value) -> str                     indented dump of a decoded DataBundle

CLI: ``python3 datalayer_trace.py --help``.
"""

from __future__ import annotations

import argparse
import csv
import json
import re
import struct
import sys
from collections import defaultdict
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from typing import Iterable, Iterator

__all__ = [
    "TraceError", "KINDS", "Message", "decode_protobuf", "as_int64", "protobuf_tree",
    "messages_from_csv", "messages_from_snoop", "data_item", "rpc", "connect_fields",
    "split_uri", "describe", "main", "decode_data_bundle", "bridger_item", "bundle_tree",
    "bridger_ref", "BRIDGER_ITEM_PREFIX",
]

# RootMessage payloads by field number (wearable.proto). Field 13 (hasAsset) is a flag.
KINDS = {
    4: "set_asset", 5: "ack_asset", 6: "fetch_asset", 7: "connect", 8: "sync_start",
    9: "set_data_item", 10: "rpc", 11: "heartbeat", 12: "file_piece", 16: "channel",
    20: "control",
}

ITEM_FIELDS = {1: "package", 2: "uri", 3: "unknown3", 4: "data", 5: "seq", 6: "deleted",
               7: "source", 8: "assets", 9: "digest", 10: "last_modified"}
RPC_FIELDS = {1: "id", 2: "package", 3: "digest", 4: "target", 5: "unknown5", 6: "path",
              7: "data", 8: "source", 9: "request", 10: "generation", 13: "priority"}

# ChannelControlRequest.type on a stock node (the watch's Play services, `dgbj.a`): 0 and 1 open, 2 is the
# answer to an open, the rest closes. The channel id is a fixed64.
CHANNEL_CONTROL_TYPES = {0: "open", 1: "open", 2: "open_ack"}
CONNECT_FIELDS = {1: "id", 2: "name", 3: "android_id", 4: "unknown4", 5: "version",
                  6: "min_version", 7: "network_id", 9: "migrating", 10: "f10", 11: "f11",
                  12: "f12"}
SYNC_FIELDS = {1: "received_seq", 2: "table", 3: "version"}

# Google's DataBundle (com.google.android.gms.wearable.util.proto.DataBundle): what a DataMap looks
# like inside a data item. A DataBundle is repeated Field {1: name, 2: TypedValue {1: Type, 2: Value}},
# and the Value submessage has one field set, whose number is the type. Schema (read from the Galaxy
# Watch6 Classic's WearServices.apk): core/transport/src/main/proto/databundle.proto.
BRIDGER_ITEM_PREFIX = "bridger/stream_item"  # data_item()["path"] has no leading slash

SNOOP_MAGIC = b"btsnoop\0"
H4_DATALINK = 1002
H4_ACL = 0x02
# The snoop timestamp counts microseconds since 0000-01-01.
SNOOP_EPOCH = 0x00DCDDB30F2F8000
MAX_FRAME = 20 * 1024 * 1024

TX, RX = "TX", "RX"


class TraceError(ValueError):
    """The input is not what this decoder expects."""


# --------------------------------------------------------------------- protobuf

def decode_protobuf(data: bytes) -> dict[int, list[int | bytes]]:
    """Decode one protobuf message to ``{field number: [values in wire order]}``.

    Length-delimited values stay bytes, so a nested message and a string look the same.
    Raises [TraceError] on a truncated field, wire type 3 or 4, or field number 0.
    """
    out: dict[int, list[int | bytes]] = defaultdict(list)
    pos = 0
    end = len(data)

    def varint() -> int:
        nonlocal pos
        value = 0
        for shift in range(0, 70, 7):
            if pos >= end:
                raise TraceError(f"truncated varint at offset {pos}")
            byte = data[pos]
            pos += 1
            value |= (byte & 0x7F) << shift
            if byte < 0x80:
                return value
        raise TraceError(f"varint longer than 10 bytes at offset {pos}")

    while pos < end:
        tag = varint()
        number, wire = divmod(tag, 8)
        if number < 1:
            raise TraceError(f"field number {number} at offset {pos}")
        if wire == 0:
            value: int | bytes = varint()
        else:
            size = {1: 8, 5: 4}.get(wire)
            if wire == 2:
                size = varint()
            if size is None:
                raise TraceError(f"wire type {wire} for field {number} at offset {pos}")
            if size > end - pos:
                raise TraceError(f"field {number} needs {size} bytes, {end - pos} left")
            value = data[pos:pos + size]
            pos += size
        out[number].append(value)
    return dict(out)


def as_int64(value: int) -> int:
    """Interpret a protobuf varint as a signed 64-bit integer."""
    return value - (1 << 64) if value >= 1 << 63 else value


def _printable(data: bytes) -> bool:
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        return False
    return all(ch.isprintable() or ch in "\t\n\r" for ch in text)


def protobuf_tree(data: bytes, depth: int = 0, max_depth: int = 6) -> str | None:
    """Indented dump of [data] as a protobuf message, or None if it does not parse.

    A length-delimited value is shown as a nested message when it parses as one and the
    depth limit allows, otherwise as text or hex.
    """
    try:
        fields = decode_protobuf(data)
    except TraceError:
        return None
    if not fields:
        return None
    lines = []
    pad = "  " * depth
    for number, values in fields.items():
        for value in values:
            if isinstance(value, int):
                lines.append(f"{pad}{number}: {as_int64(value)}")
                continue
            nested = protobuf_tree(value, depth + 1, max_depth) if len(value) > 1 else None
            if nested is not None:
                lines.append(f"{pad}{number}: {{  # {len(value)} bytes")
                lines.append(nested)
                lines.append(f"{pad}}}")
            elif _printable(value):
                lines.append(f"{pad}{number}: {value.decode('utf-8')!r}")
            else:
                lines.append(f"{pad}{number}: {value.hex()}  # {len(value)} bytes")
    return "\n".join(lines)


# --------------------------------------------------------------------- messages

@dataclass
class Message:
    """One reassembled ``RootMessage``."""

    direction: str
    fields: dict[int, list[int | bytes]]
    seq: int = 0
    last: int = 0
    time_us: int | None = None
    channel: tuple[int, int] | None = None
    raw: bytes = b""

    @property
    def kind(self) -> str:
        """The first payload field present, by field number."""
        return next((KINDS[n] for n in sorted(self.fields) if n in KINDS), "unknown")

    def payload(self, number: int) -> dict | None:
        values = self.fields.get(number)
        if not values or not isinstance(values[-1], bytes):
            return None
        return decode_protobuf(values[-1])

    def one(self, fields: dict, number: int, default=None):
        values = fields.get(number)
        return values[-1] if values else default


def _stream(records: Iterable[tuple[int, int, int | None, bytes]]) -> tuple[list[tuple], int]:
    """Cut length-prefixed frames out of records (first, last, time, data) in arrival order.

    Returns ((first, last, time, body) per frame, number of bytes left after the last
    complete frame). A capture that stops mid-frame leaves such bytes.
    """
    frames = []
    buffer = bytearray()
    start = 0          # record where the frame being assembled began
    stamp = None
    for first, last, record_stamp, data in records:
        if not buffer:
            start, stamp = first, record_stamp
        buffer += data
        while len(buffer) >= 4:
            length = int.from_bytes(buffer[:4], "big")
            if not 0 < length <= MAX_FRAME:
                raise TraceError(f"frame length {length} at frame {start}")
            if len(buffer) < length + 4:
                break
            frames.append((start, last, stamp, bytes(buffer[4:4 + length])))
            del buffer[:4 + length]
            start, stamp = first, record_stamp
    return frames, len(buffer)


def _reassemble(pieces: Iterable[tuple[tuple, bytes]], direction: str,
                channel: tuple[int, int] | None = None) -> Iterator[Message]:
    """Join ``MessagePiece`` frames into root messages, in completion order."""
    pending: dict[int, list] = {}
    for location, body in pieces:
        piece = decode_protobuf(body)
        datas = piece.get(1)
        if not datas or not isinstance(datas[-1], bytes):
            raise TraceError(f"MessagePiece without data at frame {location[0]}")
        data = datas[-1]
        this = next(iter(piece.get(3, [1])), 1)
        total = next(iter(piece.get(4, [1])), 1)
        queue = next(iter(piece.get(5, [0])), 0)
        if total == 1:
            yield Message(direction, decode_protobuf(data), location[0], location[1], location[2],
                          channel, data)
            continue
        # queue -> [first piece location, parts by piece number]
        group = pending.setdefault(queue, [location, {}])
        group[1][this] = data
        if len(group[1]) == total:
            _, parts = pending.pop(queue)
            joined = b"".join(parts[i] for i in sorted(parts))
            first = group[0]
            yield Message(direction, decode_protobuf(joined), first[0], location[1], first[2],
                          channel, joined)
    if pending:
        raise TraceError(f"{sum(len(g[1]) for g in pending.values())} piece(s) of incomplete "
                         f"multi-piece message(s): "
                         f"{ {q: sorted(g[1]) for q, g in pending.items()} }")


def messages_from_csv(path: Path | str) -> list[Message]:
    """Every root message of a testserver/OpenBridge ``*.frames.csv`` dump, in row order."""
    groups: dict[str, list[tuple[tuple, bytes]]] = defaultdict(list)
    with open(path, newline="") as handle:
        for row in csv.DictReader(handle):
            try:
                seq = int(row["seq"])
            except (KeyError, TypeError, ValueError) as e:
                raise TraceError(f"bad CSV row {row}") from e
            direction = (row["dir"] or "").strip().upper()
            if direction not in (TX, RX):
                raise TraceError(f"bad direction {row['dir']!r} at seq {seq}")
            try:
                body = bytes.fromhex(row["hex"])
            except ValueError as e:
                raise TraceError(f"bad hex at seq {seq}") from e
            groups[direction].append(((seq, seq, None), body))
    out = []
    for direction, pieces in groups.items():
        out += list(_reassemble(pieces, direction))
    return sorted(out, key=lambda m: (m.seq, m.direction))


# ---- snoop

def _snoop(path: Path) -> Iterator[tuple[int, int, int, bytes]]:
    """(frame number, sent flag, timestamp_us, packet) for each record of an H4 snoop log."""
    blob = Path(path).read_bytes()
    if len(blob) < 16 or blob[:8] != SNOOP_MAGIC:
        raise TraceError(f"{path} is not a btsnoop file")
    _version, datalink = struct.unpack_from(">II", blob, 8)
    if datalink != H4_DATALINK:
        raise TraceError(f"{path}: datalink type {datalink}, this decoder reads H4 ({H4_DATALINK})")
    offset = 16
    number = 0
    while offset < len(blob):
        if len(blob) - offset < 24:
            raise TraceError(f"{path}: truncated record header at byte {offset}")
        _original, size, flags, _drops, stamp = struct.unpack_from(">IIIIQ", blob, offset)
        offset += 24
        packet = blob[offset:offset + size]
        if len(packet) != size:
            raise TraceError(f"{path}: truncated packet in record {number + 1}")
        offset += size
        number += 1
        yield number, flags & 1, stamp - SNOOP_EPOCH, packet


def _l2cap(records: Iterable[tuple[int, int, int, bytes]]) -> Iterator[tuple]:
    """Reassemble ACL fragments: (sent, handle, cid, first, last, time_us, payload)."""
    partial: dict[tuple[int, int], tuple[bytearray, int, int]] = {}
    for number, sent, stamp, packet in records:
        if len(packet) < 9 or packet[0] != H4_ACL:
            continue
        header, length = struct.unpack_from("<HH", packet, 1)
        payload = packet[5:]
        if len(payload) != length:  # truncated by the capture: the PDU cannot be rebuilt
            partial.pop((sent, header & 0x0FFF), None)
            continue
        handle = header & 0x0FFF
        key = (sent, handle)
        if (header >> 12) & 0x3 != 0x1:  # anything but a continuation fragment starts a PDU
            partial[key] = (bytearray(), number, stamp)
        state = partial.get(key)
        if state is None:
            continue
        buffer, first, first_stamp = state
        buffer += payload
        if len(buffer) < 4:
            continue
        pdu_length, cid = struct.unpack_from("<HH", buffer)
        if len(buffer) < pdu_length + 4:
            continue
        del partial[key]
        if len(buffer) > pdu_length + 4:
            raise TraceError(f"L2CAP PDU on handle {handle} is longer than its length field "
                             f"(frames {first}-{number})")
        yield sent, handle, cid, first, number, first_stamp, bytes(buffer[4:])


def _rfcomm(l2cap_pdus: Iterable[tuple]) -> Iterator[tuple[tuple, tuple]]:
    """UIH frames with information: ((sent, handle, cid, dlci), (first, last, time_us, info))."""
    for sent, handle, cid, first, last, stamp, pdu in l2cap_pdus:
        if cid < 0x40 or len(pdu) < 4:
            continue
        address, control = pdu[0], pdu[1]
        if not address & 0x1 or control & 0xEF != 0xEF:  # EA set, UIH
            continue
        dlci = address >> 2
        length = pdu[2] >> 1
        start = 3
        if not pdu[2] & 0x1:
            length |= pdu[3] << 7
            start = 4
        if control & 0x10 and len(pdu) == start + length + 2:  # P/F set: one credit byte first
            start += 1
        if len(pdu) != start + length + 1 or length == 0:
            continue
        yield (sent, handle, cid, dlci), (first, last, stamp, bytes(pdu[start:-1]))


def messages_from_snoop(path: Path | str, dlci: int = 20, side: str = "phone") -> list[Message]:
    """Every root message of the data-layer RFCOMM channel [dlci] in an HCI snoop log.

    Each ACL connection handle (each RFCOMM session) is decoded on its own stream. With
    [side] "watch" the directions are swapped.
    """
    if side not in ("phone", "watch"):
        raise ValueError("side must be 'phone' or 'watch'")
    groups: dict[tuple[int, int], list[tuple]] = defaultdict(list)
    for (sent, handle, _cid, channel_dlci), record in _rfcomm(_l2cap(_snoop(path))):
        if channel_dlci == dlci:
            direction = TX if (sent == 0) == (side == "phone") else RX
            groups[(handle, direction)].append(record)
    out: list[Message] = []
    for (handle, direction), records in groups.items():
        frames, leftover = _stream(records)
        if leftover:
            print(f"warning: {leftover} byte(s) after the last complete frame on handle "
                  f"{handle} {direction}", file=sys.stderr)
        pieces = (((f[0], f[1], f[2]), f[3]) for f in frames)
        out += _reassemble(pieces, direction, (handle, dlci))
    return sorted(out, key=lambda m: (m.seq, m.direction))


# --------------------------------------------------------------------- decoding

def _text(value: int | bytes | None) -> str | None:
    if not isinstance(value, bytes):
        return None
    return value.decode("utf-8", "replace")


def _named(fields: dict, names: dict[int, str]) -> dict:
    """Map a decoded message to {name: value}, keeping unknown fields as ``fNN`` lists."""
    out: dict = {}
    for number, values in fields.items():
        name = names.get(number, f"f{number}")
        if number in names and len(values) == 1:
            out[name] = values[0]
        else:
            out.setdefault(name, []).extend(values)
    if "deleted" in out:
        out["deleted"] = bool(out["deleted"])
    if "migrating" in out:
        out["migrating"] = bool(out["migrating"])
    for key in ("seq", "last_modified", "received_seq", "android_id"):
        if isinstance(out.get(key), int):
            out[key] = as_int64(out[key])
    return out


def split_uri(uri: str) -> tuple[str, str]:
    """``wear://<host>/<path>`` to (host, path). A URI without an authority gives ("", uri)."""
    if not uri.startswith("wear://"):
        return "", uri
    host, _slash, path = uri[len("wear://"):].partition("/")
    return host, path


def data_item(message: Message) -> dict | None:
    """Decoded ``SetDataItem``, or None if [message] is not one. Adds ``host`` and ``path``."""
    fields = message.payload(9)
    if fields is None:
        return None
    item = _named(fields, ITEM_FIELDS)
    item["host"], item["path"] = split_uri(_text(item.get("uri")) or "")
    item["deleted"] = item.get("deleted", False)
    item["size"] = len(item.get("data") or b"")
    return item


def rpc(message: Message) -> dict | None:
    """Decoded ``Request`` (field 10), or None."""
    fields = message.payload(10)
    return None if fields is None else _named(fields, RPC_FIELDS)


def _fixed64(value) -> str | None:
    """A fixed64 on the wire (eight raw bytes) as 16 hex digits, big-endian as written."""
    return None if not isinstance(value, bytes) or len(value) != 8 else value[::-1].hex()


def channel(message: Message) -> dict | None:
    """Decoded channel request (field 16): the envelope, and one of ``control``, ``data``, ``ack``.

    Layout of the stock watch (docs/protocol/message-catalog.md section 9.4): ``ChannelRequest`` holds
    ``channelControlRequest`` (2), ``channelDataRequest`` (3) or ``channelDataAckRequest`` (4); a data or
    ack message carries a header with the channel id (fixed64), ``fromChannelOperator`` and ``requestId``.
    """
    request = message.payload(16)
    if request is None:
        return None
    out = _named(request, RPC_FIELDS)
    inner = request.get(9)
    body = decode_protobuf(inner[-1]) if inner and isinstance(inner[-1], bytes) else {}
    out["version"], out["origin"] = next(iter(body.get(6, [None])), None), next(iter(body.get(7, [None])), None)
    control = body.get(2)
    data = body.get(3)
    ack = body.get(4)
    if control:
        c = decode_protobuf(control[-1])
        kind = next(iter(c.get(1, [0])), 0)
        out["control"] = {
            "type": CHANNEL_CONTROL_TYPES.get(kind, "close"), "type_number": kind,
            "channel": _fixed64(next(iter(c.get(2, [])), None)),
            "from_operator": bool(next(iter(c.get(3, [0])), 0)),
            "path": _text(next(iter(c.get(6, [])), None)),
            "error": next(iter(c.get(7, [None])), None),
        }
    elif data or ack:
        d = decode_protobuf((data or ack)[-1])
        raw_header = d.get(1)
        header = decode_protobuf(raw_header[-1]) if raw_header and isinstance(raw_header[-1], bytes) else {}
        item = {
            "channel": _fixed64(next(iter(header.get(1, [])), None)),
            "from_operator": bool(next(iter(header.get(2, [0])), 0)),
            "request": as_int64(next(iter(header.get(3, [0])), 0)),
        }
        if data:
            payload = next(iter(d.get(2, [b""])), b"")
            item["size"] = len(payload)
            item["final"] = bool(next(iter(d.get(3, [0])), 0))
            out["data"] = item
        else:
            item["final"] = bool(next(iter(d.get(2, [0])), 0))
            out["ack"] = item
    return out


def connect_fields(message: Message) -> dict | None:
    """Decoded ``Connect``, or None."""
    fields = message.payload(7)
    return None if fields is None else _named(fields, CONNECT_FIELDS)


def sync_start(message: Message) -> dict | None:
    """Decoded ``SyncStart``: received_seq, version and the sync table as [(key, value)]."""
    fields = message.payload(8)
    if fields is None:
        return None
    table = []
    for entry in fields.get(2, []):
        if isinstance(entry, bytes):
            decoded = decode_protobuf(entry)
            table.append((_text(next(iter(decoded.get(1, [])), None)),
                          as_int64(next(iter(decoded.get(2, [0])), 0))))
    return {"received_seq": as_int64(next(iter(fields.get(1, [-1])), -1)),
            "version": next(iter(fields.get(3, [])), None), "table": table}


def describe(message: Message, time_offset_hours: float = 0.0) -> str:
    """One line per message, without payloads. [time_offset_hours] shifts a snoop log's clock."""
    arrow = "P->W" if message.direction == TX else "W->P"
    kind = message.kind
    detail = ""
    if kind == "set_data_item":
        item = data_item(message)
        assert item is not None
        detail = (f"wear://{item['host']}/{item['path']} len={item['size']} "
                  f"del={int(item['deleted'])} seq={item.get('seq', 0)}")
        package = item.get("package")
        if package:
            detail += f" pkg={_text(package)}"
    elif kind == "rpc":
        request = rpc(message)
        assert request is not None
        target = _text(request.get("target")) or ""
        detail = (f"#{request.get('id', 0)} {_text(request.get('path'))} "
                  f"len={len(request.get('data') or b'')} to={target or 'self'} "
                  f"pkg={_text(request.get('package'))}")
    elif kind == "connect":
        peer = connect_fields(message)
        assert peer is not None
        detail = (f"id={_text(peer.get('id'))} name={_text(peer.get('name'))!r} "
                  f"version={peer.get('version')} f11={peer.get('f11')} "
                  f"migrating={peer.get('migrating', False)}")
    elif kind == "sync_start":
        start = sync_start(message)
        assert start is not None
        detail = f"version={start['version']} table={start['table']}"
    elif kind == "channel":
        request = channel(message)
        assert request is not None
        detail = f"#{request.get('id', 0)} gen={request.get('generation', 0)} to={_text(request.get('target')) or 'self'}"
        if "control" in request:
            control = request["control"]
            detail += (f" {control['type']} id={control['channel']} from={int(control['from_operator'])}"
                       + (f" path={control['path']}" if control.get("path") else "")
                       + (f" error={control['error']}" if control.get("error") is not None else ""))
        elif "data" in request:
            item = request["data"]
            detail += f" data id={item['channel']} req={item['request']} from={int(item['from_operator'])} size={item['size']} final={int(item['final'])}"
        elif "ack" in request:
            item = request["ack"]
            detail += f" ack id={item['channel']} req={item['request']} from={int(item['from_operator'])} final={int(item['final'])}"
        package = _text(request.get("package"))
        if package:
            detail += f" pkg={package}"
    return f"{message.seq:>6} {_clock(message.time_us, time_offset_hours)} {arrow} {kind:<13} {detail}".rstrip()


def _clock(time_us: int | None, offset_hours: float = 0.0) -> str:
    if time_us is None:
        return " " * 12
    seconds = time_us / 1_000_000 + offset_hours * 3600
    return datetime.fromtimestamp(seconds).strftime("%H:%M:%S.%f")[:-3]


def to_jsonable(message: Message, time_offset_hours: float = 0.0) -> dict:
    """Message as JSON-compatible dict: metadata plus the decoded payload of its kind."""
    out = {"seq": message.seq, "last": message.last, "dir": message.direction, "kind": message.kind}
    if message.time_us is not None:
        out["time"] = _clock(message.time_us, time_offset_hours)
    if message.channel:
        out["handle"], out["dlci"] = message.channel
    kind = message.kind
    decoded = None
    if kind == "set_data_item":
        decoded = data_item(message)
    elif kind == "rpc":
        decoded = rpc(message)
    elif kind == "channel":
        decoded = channel(message)
    elif kind == "connect":
        decoded = connect_fields(message)
    elif kind == "sync_start":
        decoded = to_jsonable_sync(message)
    if decoded is not None:
        out["fields"] = {k: _json_value(v) for k, v in decoded.items()}
    return out


def to_jsonable_sync(message: Message) -> dict | None:
    return sync_start(message)


def _json_value(value):
    if isinstance(value, bytes):
        return {"hex": value.hex(), "len": len(value)}
    if isinstance(value, list):
        return [_json_value(v) for v in value]
    if isinstance(value, dict):
        return {k: _json_value(v) for k, v in value.items()}
    return value


# --------------------------------------------------------------------- DataBundle

_BUNDLE_STRING = 2


def decode_data_bundle(data: bytes) -> dict | None:
    """``DataBundle`` bytes to ``{key: value}`` in wire order, or None if the bytes are not one."""
    try:
        return _bundle(decode_protobuf(data).get(1, []))
    except (TraceError, ValueError):
        return None


def bridger_ref(path: str) -> dict | None:
    """The parts of a bridged notification's item path, or None if [path] is not one.

    ``/bridger/stream_item:<creator node>:<package>:<id>:<tag>[:<key>]``; tag and key are decoded the
    way the watch does (`Uri.decode(s.replace('~', '%'))`), and ``null_tag`` means no tag.
    """
    parts = path.split(":", 5)
    if len(parts) < 5 or parts[0] != "/" + BRIDGER_ITEM_PREFIX:
        return None
    try:
        notification_id = int(parts[3])
    except ValueError:
        return None

    def decode(text: str) -> str:
        if "~" not in text:
            return text
        out, i = [], 0
        while i < len(text):
            if text[i] == "~" and i + 2 < len(text) and all(c in "0123456789abcdefABCDEF" for c in text[i + 1:i + 3]):
                start = i
                while i + 2 < len(text) and text[i] == "~" and all(
                        c in "0123456789abcdefABCDEF" for c in text[i + 1:i + 3]):
                    out.append(chr(int(text[i + 1:i + 3], 16)))
                    i += 3
            else:
                out.append(text[i])
                i += 1
        return "".join(out)

    return {
        "creator": parts[1], "package": parts[2], "id": notification_id,
        "tag": None if parts[4] == "null_tag" else decode(parts[4]),
        "key": decode(parts[5]) if len(parts) == 6 else None,
    }


def bridger_item(message: Message) -> dict | None:
    """A bridged notification: [bridger_ref] of its path plus ``deleted``, ``seq`` and its ``fields``."""
    if message.kind != "set_data_item":
        return None
    item = data_item(message)
    if item is None:
        return None
    # The watch spells the colons of a stored path as %3A; decode them as Uri.getPath() does.
    path = re.sub(r"%[0-9A-Fa-f]{2}", lambda m: chr(int(m.group(0)[1:], 16)), item["path"])
    path = bytes(ord(c) for c in path).decode("utf-8", "replace") if "%" in item["path"] else path
    if not path.startswith(BRIDGER_ITEM_PREFIX + ":"):
        return None
    ref = bridger_ref("/" + path)
    if ref is None:
        return None
    ref["deleted"] = item["deleted"]
    ref["seq"] = item.get("seq", 0)
    ref["fields"] = {} if item["deleted"] else decode_data_bundle(item.get("data") or b"")
    return ref


def bundle_tree(value, indent: int = 0) -> str:
    """Indented dump of a decoded DataBundle value."""
    pad = " " * indent
    lines: list[str] = []
    if isinstance(value, dict):
        for key, item in value.items():
            if isinstance(item, (dict, list)):
                lines.append(f"{pad}{key}:")
                lines.append(bundle_tree(item, indent + 2))
            else:
                lines.append(f"{pad}{key}: {item!r}")
    elif isinstance(value, list):
        for n, item in enumerate(value):
            if isinstance(item, (dict, list)):
                lines.append(f"{pad}[{n}]")
                lines.append(bundle_tree(item, indent + 2))
            else:
                lines.append(f"{pad}[{n}] {item!r}")
    else:
        lines.append(f"{pad}{value!r}")
    return "\n".join(lines)


def _bundle(fields: Iterable) -> dict:
    """``[Field bytes]`` to ``{name: value}``; raises TraceError or ValueError when it is not a DataBundle."""
    out: dict = {}
    for raw in fields:
        if not isinstance(raw, bytes):
            raise ValueError("field is not a message")
        field = decode_protobuf(raw)
        name = next(iter(field.get(1, [])), None)
        typed = next(iter(field.get(2, [])), None)
        if not isinstance(name, bytes) or not isinstance(typed, bytes):
            raise ValueError("field has no name or no typed value")
        out[_text(name)] = _typed_value(typed)
    return out


def _typed_value(raw: bytes):
    """One ``TypedValue``: the type number says which field of its Value submessage is set."""
    typed = decode_protobuf(raw)
    type_no = next(iter(typed.get(1, [])), 0)
    value = next(iter(typed.get(2, [])), b"")
    if not isinstance(value, bytes):
        raise ValueError("value is not a message")
    fields = decode_protobuf(value)

    def one(number: int):
        found = next(iter(fields.get(number, [])), None)
        return found if isinstance(found, int) else None

    if type_no == _BUNDLE_STRING:
        return _text(value_number(fields, 2))
    if type_no == 5:  # long
        return as_int64(one(5) or 0)
    if type_no == 6:  # int
        wide = as_int64(one(6) or 0)
        return (wide + (1 << 31)) % (1 << 32) - (1 << 31)
    if type_no == 7:  # byte
        return (one(7) or 0) & 0xFF
    if type_no == 8:  # boolean
        return bool(one(8))
    if type_no == 1:  # byte array
        return value_number(fields, 1) or b""
    if type_no == 3:  # double (decode_protobuf keeps fixed-width values as their 8 raw bytes)
        raw = next(iter(fields.get(3, [])), b"\x00" * 8)
        return struct.unpack("<d", raw)[0]
    if type_no == 4:  # float
        raw = next(iter(fields.get(4, [])), b"\x00" * 4)
        return struct.unpack("<f", raw)[0]
    if type_no == 9:  # DataMap
        return _bundle(fields.get(9, []))
    if type_no == 10:  # ArrayList
        return [_typed_value(element) for element in fields.get(10, [])]
    if type_no == 11:  # String[]
        return [_text(element) for element in fields.get(11, [])]
    if type_no == 12:  # long[]
        return [as_int64(element) for element in fields.get(12, [])]
    if type_no == 13:  # asset reference
        return {"asset": as_int64(one(13) or 0)}
    if type_no == 14:  # null
        return None
    if type_no == 15:  # float[]
        floats = []
        for element in fields.get(15, []):
            if isinstance(element, bytes):  # packed
                floats += [struct.unpack("<f", element[i:i + 4])[0] for i in range(0, len(element) - 3, 4)]
            else:
                floats.append(struct.unpack("<f", element)[0])
        return floats
    raise ValueError(f"unknown DataBundle type {type_no}")


def value_number(fields: dict, number: int) -> bytes | None:
    """The length-delimited value of field [number], or None."""
    found = next(iter(fields.get(number, [])), None)
    if found is not None and not isinstance(found, bytes):
        raise ValueError("value has the wrong wire type")
    return found


# --------------------------------------------------------------------- CLI

def _matches(message: Message, kinds: set[str], path: str | None) -> bool:
    if kinds and message.kind not in kinds:
        return False
    if path is None:
        return True
    if message.kind == "set_data_item":
        item = data_item(message)
        return item is not None and path in item["path"]
    if message.kind == "rpc":
        request = rpc(message)
        return request is not None and path in (_text(request.get("path")) or "")
    return False


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="datalayer_trace.py",
        description="Decode the Wear OS data-layer messages of an HCI snoop log or a frames CSV.",
    )
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--snoop", type=Path, help="btsnoop log (H4)")
    source.add_argument("--csv", type=Path, help="testserver/OpenBridge *.frames.csv")
    parser.add_argument("--dlci", type=int, default=20, help="RFCOMM DLCI to decode (default 20)")
    parser.add_argument("--side", choices=("phone", "watch"), default="phone",
                        help="which device recorded the snoop log (default phone)")
    parser.add_argument("--time-offset", type=float, default=0.0, metavar="HOURS",
                        help="shift shown snoop times (the 2026-11-27 S21 capture needs -1)")
    parser.add_argument("--kinds", default="", help="comma list of kinds to keep, e.g. set_data_item,rpc")
    parser.add_argument("--path", default=None, help="substring of the data-item path or RPC path")
    parser.add_argument("--payload", action="store_true",
                        help="print the payload of each kept message (hex, text, protobuf guess)")
    parser.add_argument("--json", action="store_true", help="print JSON instead of text")
    args = parser.parse_args(argv)

    kinds = {k.strip() for k in args.kinds.split(",") if k.strip()}
    try:
        if args.csv:
            messages = messages_from_csv(args.csv)
        else:
            messages = messages_from_snoop(args.snoop, args.dlci, args.side)
    except (TraceError, OSError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2

    kept = [m for m in messages if _matches(m, kinds, args.path)]
    if args.json:
        print(json.dumps([to_jsonable(m, args.time_offset) for m in kept], indent=1, ensure_ascii=False))
        return 0
    for message in kept:
        print(describe(message, args.time_offset))
        if args.payload:
            payload = None
            if message.kind == "set_data_item":
                payload = (data_item(message) or {}).get("data")
            elif message.kind == "rpc":
                payload = (rpc(message) or {}).get("data")
            if payload is None:
                continue
            decoded = None
            if message.kind == "set_data_item" and (bridger_item(message) or {}).get("fields"):
                decoded = bridger_item(message)["fields"]
            elif message.kind == "rpc" and _text(rpc(message).get("path")) in ("/bridger/rpc", "/bridger/result"):
                decoded = decode_data_bundle(payload)
            tree = bundle_tree(decoded, 8) if decoded is not None else protobuf_tree(payload)
            if decoded is not None:
                tree = "        DataMap:\n" + tree
            if tree is not None:
                for line in tree.splitlines():
                    print(f"        {line}")
            else:
                print(f"        hex {payload.hex()}")
                if _printable(payload):
                    print(f"        text {payload.decode('utf-8')}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
