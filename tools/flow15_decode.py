#!/usr/bin/env python3
"""Flow15 / Flow (Wear OS companion internet proxy) reference decoder.

Spec: docs/tethering/dossier.md section 2.3 (S0.6). Stdlib only.

Wire facts (dossier 2.3, VERIFIED):
  * big-endian integers, 1-byte opcode, NO outer length prefix: the message length
    follows from the opcode plus any u16 length field inside it;
  * IPv4 only (fixed 4-byte address fields);
  * an unrecognised opcode makes the stock phone drop the link, so a decoder that hits
    one cannot resynchronise (there is no framing to skip to).

Anything the dossier marks INFERRED/UNKNOWN is reported in the decoded dict under
``unverified`` (field name -> reason) and printed with an "(unverified)" suffix.

Module API (for the proxy prototype):
  decode_frame(data, direction=None, strict=True) -> dict      exactly one message
  decode_stream(data, direction=None) -> (list[dict], bytes)   messages + leftover
  StreamDecoder(direction).feed(chunk) -> list[dict]           incremental, keeps leftover
  message_length(data, offset=0) -> int | None                 None = need more bytes
  encode(name_or_opcode, **fields) -> bytes                    build a message
  format_message(dict) -> str                                  one-line pretty print

CLI: ``python3 flow15_decode.py --help`` (see tools/flow15-decode.md).
"""

from __future__ import annotations

import argparse
import ipaddress
import json
import re
import struct
import sys
from typing import Callable, Iterable

__all__ = [
    "OPCODES", "NETWORK_TYPES", "W2P", "P2W", "Flow15Error", "Incomplete",
    "UnknownOpcode", "message_length", "decode_frame", "decode_stream",
    "StreamDecoder", "encode", "format_message",
]

W2P = "W->P"  # watch -> phone
P2W = "P->W"  # phone -> watch
BOTH = (W2P, P2W)

# Stock receive buffer per dossier 2.3; no single message may exceed it.
RECV_BUFFER = 65567

NETWORK_TYPES = {
    -1: "DISCONNECTED", 0: "CELLULAR", 1: "WIFI", 2: "BLUETOOTH",
    3: "ETHERNET", 4: "VPN", 5: "WIFI_AWARE", 6: "LOWPAN",
}

PROTOCOL_UUIDS = {
    "e9dc66d5-e94f-4ba5-809d-cc5595eefa71": "Flow15 (Samsung Watch6 plugin)",
    "fafbdd20-83f0-4389-addf-917ac9dae5b2": "Flow (legacy)",
    # dossier 0: seen on a Pixel (Pixel Watch app); per-companion UUID is INFERRED
    "6a1eafb1-61c0-42a0-8bb0-a336fb1c3f00": "Flow15 (Pixel Watch app, unverified)",
}


class Flow15Error(ValueError):
    """Malformed message."""


class Incomplete(Flow15Error):
    """Buffer ends before the message does."""

    def __init__(self, msg: str, needed: int | None = None):
        super().__init__(msg)
        self.needed = needed  # total message length if known


class UnknownOpcode(Flow15Error):
    """Opcode not in dossier 2.3; stream cannot be resynchronised."""


# --------------------------------------------------------------------------------------
# Opcode table. Each layout is a list of (field, kind) where kind is one of
#   u8 u16 u32 i32 ip4  or  "bytes:<lenfield>"  (variable payload, length from lenfield)
# "header" = fixed bytes after the opcode (before the variable payload).
# --------------------------------------------------------------------------------------

class Op:
    def __init__(self, code: int, name: str, dirs: tuple[str, ...], layout: list[tuple[str, str]],
                 unverified: dict[str, str] | None = None, note: str | None = None):
        self.code, self.name, self.dirs, self.layout = code, name, dirs, layout
        self.unverified = unverified or {}
        self.note = note
        self.header = 1 + sum(_FIXED[k] for _, k in layout if k in _FIXED)
        var = [(f, k) for f, k in layout if k.startswith("bytes:")]
        assert len(var) <= 1 and (not var or layout[-1] == var[0])
        self.var_field, self.len_field = (var[0][0], var[0][1].split(":", 1)[1]) if var else (None, None)


_FIXED = {"u8": 1, "u16": 2, "u32": 4, "i32": 4, "ip4": 4}
_STRUCT = {"u8": ">B", "u16": ">H", "u32": ">I", "i32": ">i"}

_UDP = [("ip", "ip4"), ("port", "u16"), ("len", "u16"), ("payload", "bytes:len")]

_OPS = [
    Op(0x01, "TCP_OPEN", (W2P,),
       [("stream_id", "u32"), ("dst_ip", "ip4"), ("dst_port", "u16"), ("x", "u16")],
       {"x": "meaning UNKNOWN (dossier U4; app/uid tag?)"}),
    Op(0x02, "TCP_CLOSE", BOTH, [("stream_id", "u32")]),
    Op(0x03, "TCP_WRITE", BOTH, [("stream_id", "u32"), ("len", "u16"), ("payload", "bytes:len")]),
    Op(0x04, "UDP_DATAGRAM", BOTH, list(_UDP),
       {"ip": "whether ip/port is the destination (W->P) or the source (P->W) is not stated in dossier"}),
    Op(0x05, "PING", BOTH, [("nonce", "u32")]),
    Op(0x06, "ACK", BOTH, [("stream_id", "u32")],
       {"direction": "watch-sent ACK is INFERRED; phone ACK after each TCP_WRITE is VERIFIED"}),
    Op(0x07, "UDP_DATAGRAM_FAILURE", (P2W,), list(_UDP),
       {"ip": "address role (src/dst) not stated in dossier"}),
    Op(0x08, "PULL_REQUEST", (W2P,), [("id", "u32"), ("nbytes", "u32")]),
    Op(0x09, "PULL_DATA", (P2W,), [("id", "u32"), ("len", "u16"), ("data", "bytes:len")]),
    Op(0x0A, "PACKAGE_NAME", (W2P,), [("prefix", "u16"), ("len", "u16"), ("package", "bytes:len")],
       {"prefix": "first 2 bytes: meaning UNKNOWN (dossier U4)",
        "package": "semantics INFERRED (traffic attribution); length rule VERIFIED"}),
    Op(0x0B, "ACTIVE_NETWORK_STATE", (P2W,), [("network_type", "i32"), ("is_metered", "u8")]),
    Op(0x0C, "PUSH_REQUEST", (W2P,), [("id", "u32"), ("n", "u32")],
       {"n": "semantics INFERRED (uplink bandwidth probe); parse VERIFIED"}),
    Op(0x0D, "PUSH_DATA", (W2P,), [("id", "u32"), ("len", "u16"), ("data", "bytes:len")],
       {"data": "semantics INFERRED (uplink probe filler); parse VERIFIED"}),
    Op(0x0E, "UDP_V2_DATAGRAM", BOTH,
       [("src_ip", "ip4"), ("src_port", "u16"), ("dst_ip", "ip4"), ("dst_port", "u16"),
        ("x", "u16"), ("len", "u16"), ("payload", "bytes:len")],
       {"x": "meaning UNKNOWN (dossier U4)",
        "layout": "dossier gives 17+len for the phone-outbound form; W->P assumed identical"}),
    Op(0x0F, "UDP_V2_FAILURE", (P2W,),
       [("src_ip", "ip4"), ("src_port", "u16"), ("dst_ip", "ip4"), ("dst_port", "u16"),
        ("len", "u16"), ("payload", "bytes:len")]),
    Op(0x10, "HANDSHAKE_START", (W2P,), [("a", "u32"), ("len", "u16"), ("body", "bytes:len")],
       {"a": "meaning UNKNOWN (dossier U3)", "body": "content UNKNOWN (dossier U3)"}),
    Op(0x11, "HANDSHAKE_ACK", (P2W,), [("version", "u32"), ("len", "u16"), ("body", "bytes:len")],
       {"version": "'5 = protocol version' is INFERRED; bytes 00000005 0000 VERIFIED",
        "len": "dossier gives fixed 7 bytes (u16 0); treated as a body length (unverified)"}),
    Op(0x12, "HANDSHAKE_DONE", (W2P,), [("a", "u32"), ("len", "u16"), ("body", "bytes:len")],
       {"a": "meaning UNKNOWN (dossier U3)", "body": "content UNKNOWN (dossier U3)"}),
]

OPCODES: dict[int, Op] = {op.code: op for op in _OPS}
_BY_NAME: dict[str, Op] = {op.name: op for op in _OPS}


def _norm_dir(direction: str | None) -> str | None:
    if direction is None:
        return None
    d = direction.strip().upper().replace(">", "").replace("-", "").replace("2", "")
    if d in ("WP",):
        return W2P
    if d in ("PW",):
        return P2W
    raise ValueError(f"bad direction {direction!r}; use 'W->P' or 'P->W'")


def message_length(data: bytes, offset: int = 0) -> int | None:
    """Total length of the message starting at data[offset], or None if more bytes are
    needed to know it. Raises UnknownOpcode."""
    if offset >= len(data):
        return None
    op = OPCODES.get(data[offset])
    if op is None:
        raise UnknownOpcode(f"unknown opcode 0x{data[offset]:02x} at offset {offset}")
    if op.var_field is None:
        return op.header
    # length field is always the u16 immediately before the variable payload
    lo = offset + op.header - 2
    if lo + 2 > len(data):
        return None
    return op.header + struct.unpack_from(">H", data, lo)[0]


def decode_frame(data: bytes, direction: str | None = None, strict: bool = True) -> dict:
    """Decode exactly one message from the start of ``data``.

    strict=True: trailing bytes after the message raise Flow15Error.
    strict=False: trailing bytes are ignored (``length`` says how many were used).
    ``direction`` ('W->P'/'P->W'), when given, adds a warning if the opcode is not
    documented for that direction.
    """
    data = bytes(data)
    direction = _norm_dir(direction)
    if not data:
        raise Incomplete("empty frame", needed=1)
    op = OPCODES.get(data[0])
    if op is None:
        raise UnknownOpcode(f"unknown opcode 0x{data[0]:02x} (stock phone drops the link)")
    total = message_length(data)
    if total is None or len(data) < total:
        need = total if total is not None else op.header
        raise Incomplete(f"{op.name}: truncated, have {len(data)} of {need} bytes", needed=need)
    if strict and len(data) != total:
        raise Flow15Error(f"{op.name}: {len(data) - total} trailing byte(s) after {total}-byte message")

    fields: dict[str, object] = {}
    off = 1
    for name, kind in op.layout:
        if kind == "ip4":
            fields[name] = str(ipaddress.IPv4Address(data[off:off + 4]))
            off += 4
        elif kind in _STRUCT:
            fields[name] = struct.unpack_from(_STRUCT[kind], data, off)[0]
            off += _FIXED[kind]
        else:  # bytes:<lenfield>
            n = fields[op.len_field]
            fields[name] = data[off:off + n]
            off += n
    assert off == total

    warnings: list[str] = []
    unverified = dict(op.unverified)
    if direction and direction not in op.dirs:
        warnings.append(f"{op.name} not documented for direction {direction} (expected {'/'.join(op.dirs)})")
    if op.name == "ACK" and direction == P2W:
        unverified.pop("direction", None)
    if op.name == "UDP_V2_DATAGRAM" and direction == P2W:
        unverified.pop("layout", None)

    # value checks
    if op.name == "ACTIVE_NETWORK_STATE":
        nt = fields["network_type"]
        fields["network_type_name"] = NETWORK_TYPES.get(nt, "UNKNOWN")
        if nt not in NETWORK_TYPES:
            warnings.append(f"network_type {nt} not in documented set")
        if fields["is_metered"] not in (0, 1):
            warnings.append(f"is_metered={fields['is_metered']} is not a boolean")
    elif op.name == "PULL_DATA":
        if any(fields["data"]):
            warnings.append("PULL_DATA payload is not all zeros (stock phone sends zeros)")
    elif op.name == "PACKAGE_NAME":
        try:
            fields["package"] = fields["package"].decode("utf-8")
        except UnicodeDecodeError:
            warnings.append("package name is not valid UTF-8")
    elif op.name == "HANDSHAKE_ACK":
        if fields["version"] != 5:
            warnings.append(f"version {fields['version']} != 5 (stock phone sends 5)")
        if fields["len"] != 0:
            warnings.append(f"HANDSHAKE_ACK with body length {fields['len']} (stock phone sends 0)")
    elif op.name == "TCP_WRITE" and fields["len"] == 0:
        warnings.append("zero-length TCP_WRITE")
    if total > RECV_BUFFER:  # cannot happen with u16 lengths, kept as a guard
        warnings.append(f"message length {total} exceeds stock receive buffer {RECV_BUFFER}")

    return {
        "opcode": op.code,
        "name": op.name,
        "length": total,
        "direction": direction,
        "fields": fields,
        "unverified": unverified,
        "warnings": warnings,
        "raw": data[:total],
    }


def decode_stream(data: bytes, direction: str | None = None) -> tuple[list[dict], bytes]:
    """Split a byte stream into messages. Returns (messages, leftover).
    leftover is a trailing partial message. Raises UnknownOpcode (with ``.decoded``
    holding the messages before it) because the stream cannot be resynchronised."""
    data = bytes(data)
    out: list[dict] = []
    off = 0
    while off < len(data):
        try:
            n = message_length(data, off)
        except UnknownOpcode as e:
            e.decoded, e.offset, e.rest = out, off, data[off:]  # type: ignore[attr-defined]
            raise
        if n is None or off + n > len(data):
            break
        out.append(decode_frame(data[off:off + n], direction))
        off += n
    return out, data[off:]


class StreamDecoder:
    """Incremental decoder for one direction of one RFCOMM link."""

    def __init__(self, direction: str | None = None):
        self.direction = _norm_dir(direction)
        self.buf = b""

    def feed(self, chunk: bytes) -> list[dict]:
        msgs, self.buf = decode_stream(self.buf + bytes(chunk), self.direction)
        return msgs

    @property
    def pending(self) -> int:
        return len(self.buf)


# --------------------------------------------------------------------------------------
# Encoder (used by the self-tests and by the proxy prototype)
# --------------------------------------------------------------------------------------

def encode(op: str | int, **fields) -> bytes:
    """Build a message. Length fields are filled in from the payload when omitted.
    IPv4 fields accept dotted strings or 4 bytes."""
    o = OPCODES[op] if isinstance(op, int) else _BY_NAME[op.upper()]
    if o.var_field is not None:
        payload = fields.get(o.var_field, b"")
        if isinstance(payload, str):
            payload = payload.encode("utf-8")
        fields[o.var_field] = payload
        fields.setdefault(o.len_field, len(payload))
        if fields[o.len_field] != len(payload):
            raise ValueError(f"{o.len_field}={fields[o.len_field]} but payload is {len(payload)} bytes")
    out = bytearray([o.code])
    for name, kind in o.layout:
        if name not in fields:
            raise TypeError(f"{o.name}: missing field {name!r}")
        v = fields[name]
        if kind == "ip4":
            out += v if isinstance(v, (bytes, bytearray)) and len(v) == 4 else ipaddress.IPv4Address(v).packed
        elif kind in _STRUCT:
            out += struct.pack(_STRUCT[kind], v)
        else:
            out += v
    extra = set(fields) - {n for n, _ in o.layout}
    if extra:
        raise TypeError(f"{o.name}: unknown field(s) {sorted(extra)}")
    return bytes(out)


# --------------------------------------------------------------------------------------
# Pretty printing
# --------------------------------------------------------------------------------------

def _fmt_val(name: str, v: object, max_bytes: int) -> str:
    if isinstance(v, (bytes, bytearray)):
        h = v[:max_bytes].hex()
        txt = "".join(chr(c) if 32 <= c < 127 else "." for c in v[:max_bytes])
        more = f"...(+{len(v) - max_bytes})" if len(v) > max_bytes else ""
        return f"{h}{more} |{txt}|" if v else "''"
    if isinstance(v, str) and name == "package":
        return repr(v)
    if isinstance(v, int) and name in ("stream_id", "nonce", "id", "a", "x", "prefix"):
        return f"{v} (0x{v:x})"
    return str(v)


def format_message(m: dict, max_bytes: int = 32) -> str:
    d = f"[{m['direction']}] " if m.get("direction") else ""
    parts = []
    for k, v in m["fields"].items():
        s = f"{k}={_fmt_val(k, v, max_bytes)}"
        if k in m["unverified"]:
            s += " (unverified)"
        parts.append(s)
    line = f"{d}0x{m['opcode']:02x} {m['name']} ({m['length']}B): " + ", ".join(parts)
    for k in ("direction", "layout"):
        if k in m["unverified"]:
            line += f"  <{k} (unverified): {m['unverified'][k]}>"
    for w in m["warnings"]:
        line += f"\n    ! {w}"
    return line


def to_json(m: dict) -> dict:
    j = {k: v for k, v in m.items() if k != "raw"}
    j["raw"] = m["raw"].hex()
    j["fields"] = {k: (v.hex() if isinstance(v, (bytes, bytearray)) else v) for k, v in m["fields"].items()}
    return j


# --------------------------------------------------------------------------------------
# CLI
# --------------------------------------------------------------------------------------

_DIR_TOKENS = {"W>P": W2P, "W->P": W2P, "W2P": W2P, "<": W2P, "RX": W2P,
               "P>W": P2W, "P->W": P2W, "P2W": P2W, ">": P2W, "TX": P2W}


def _parse_hex(s: str) -> bytes:
    s = re.sub(r"0x", "", s, flags=re.I)
    s = re.sub(r"[\s:.,_-]", "", s)
    if len(s) % 2:
        raise ValueError("odd number of hex digits")
    return bytes.fromhex(s)


# hci_h4.direction as printed by tshark -T fields (numeric or value-string form)
_H4_SENT = {"0x00", "0", "sent"}
_H4_RCVD = {"0x01", "1", "rcvd", "received"}


def _parse_int(s: str) -> int:
    return int(s, 0)


def _iter_records(lines: Iterable[str], mode: str, default_dir: str | None,
                  capture_side: str = "phone", dlcis: set[int] | None = None):
    """Yield (label, key, direction, bytes).

    capture_side: which device produced the HCI snoop log. On the phone, HCI "Sent"
    is phone->watch; on the watch it is watch->phone.
    dlcis: tshark mode only; keep only these RFCOMM DLCIs (None = all)."""
    sent, rcvd = (P2W, W2P) if capture_side == "phone" else (W2P, P2W)
    for lineno, raw in enumerate(lines, 1):
        line = raw.split("#", 1)[0].strip() if mode == "lines" else raw.rstrip("\n")
        if not line.strip():
            continue
        if mode == "tshark":
            # frame.number <TAB> hci_h4.direction <TAB> btrfcomm.dlci <TAB> data
            cols = line.split("\t")
            if len(cols) < 4 or not cols[3].strip():
                continue
            frame, hdir, dlci, hexdata = cols[0], cols[1].strip().lower(), cols[2].strip(), cols[3]
            if dlcis is not None:
                try:
                    if _parse_int(dlci) not in dlcis:
                        continue
                except ValueError:
                    continue
            d = sent if hdir in _H4_SENT else rcvd if hdir in _H4_RCVD else default_dir
            yield f"frame {frame}", (dlci, d), d, _parse_hex(hexdata.split(",")[0])
        else:
            d = default_dir
            tok = line.split(None, 1)
            if tok and tok[0].upper() in _DIR_TOKENS:
                d = _DIR_TOKENS[tok[0].upper()]
                line = tok[1] if len(tok) > 1 else ""
            yield f"line {lineno}", ("", d), d, _parse_hex(line)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(
        description="Decode Flow15/Flow (Wear OS companion proxy) messages per dossier 2.3. "
                    "No --len-prefixed mode: the protocol has no outer length prefix.")
    ap.add_argument("file", nargs="?", default="-", help="input file (default stdin)")
    g = ap.add_mutually_exclusive_group()
    g.add_argument("--stream", action="store_true",
                   help="treat the whole hex input as one continuous byte stream (one direction)")
    g.add_argument("--binary", action="store_true", help="input is a raw binary stream (one direction)")
    g.add_argument("--tshark", action="store_true",
                   help="input is tshark -T fields output: frame.number, hci_h4.direction, "
                        "btrfcomm.dlci, data.data (tab-separated); reassembles per DLCI+direction")
    ap.add_argument("--reassemble", action="store_true",
                    help="line mode: carry a partial message at end of line into the next line "
                         "of the same direction (RFCOMM frames may split messages)")
    ap.add_argument("--dlci", action="append", type=_parse_int, metavar="N",
                    help="tshark mode: only this RFCOMM DLCI (decimal or 0x hex); repeatable")
    ap.add_argument("--capture-side", choices=["phone", "watch"], default="phone",
                    help="tshark mode: device the HCI snoop log came from (default phone: "
                         "Sent = P->W, Rcvd = W->P)")
    ap.add_argument("--dir", choices=["W->P", "P->W", "w2p", "p2w"], help="default direction")
    ap.add_argument("--json", action="store_true", help="emit one JSON object per message")
    ap.add_argument("--max-bytes", type=int, default=32, help="payload bytes to show (default 32)")
    a = ap.parse_args(argv)
    default_dir = _norm_dir(a.dir) if a.dir else None

    src = sys.stdin.buffer if a.file == "-" else open(a.file, "rb")
    with src:
        blob = src.read()

    errors = 0

    def emit(label: str, m: dict) -> None:
        if a.json:
            j = to_json(m)
            j["source"] = label
            print(json.dumps(j))
        else:
            print(f"{label}: {format_message(m, a.max_bytes)}")

    def report(label: str, msg: str) -> None:
        nonlocal errors
        errors += 1
        if a.json:
            print(json.dumps({"source": label, "error": msg}))
        else:
            print(f"{label}: ERROR {msg}")

    if a.binary or a.stream:
        data = blob if a.binary else _parse_hex(re.sub(r"#[^\n]*", "", blob.decode()))
        dec = StreamDecoder(default_dir)
        try:
            for m in dec.feed(data):
                emit("stream", m)
        except UnknownOpcode as e:
            for m in e.decoded:  # type: ignore[attr-defined]
                emit("stream", m)
            report("stream", f"{e} -- remaining {len(e.rest)} bytes undecodable")  # type: ignore[attr-defined]
        if dec.pending:
            report("stream", f"{dec.pending} trailing byte(s): incomplete message {dec.buf[:16].hex()}")
        return 1 if errors else 0

    mode = "tshark" if a.tshark else "lines"
    reassemble = a.reassemble or a.tshark
    carry: dict[tuple, bytes] = {}
    dead: set[tuple] = set()
    dlcis = set(a.dlci) if a.dlci else None
    for label, key, d, data in _iter_records(blob.decode(errors="replace").splitlines(), mode, default_dir,
                                             a.capture_side, dlcis):
        if key in dead:
            continue
        buf = carry.pop(key, b"") + data if reassemble else data
        try:
            msgs, rest = decode_stream(buf, d)
        except UnknownOpcode as e:
            for m in e.decoded:  # type: ignore[attr-defined]
                emit(label, m)
            report(label, str(e) + (" -- stream for this DLCI/direction abandoned" if reassemble else ""))
            if reassemble:
                dead.add(key)
            continue
        for m in msgs:
            emit(label, m)
        if rest:
            if reassemble:
                carry[key] = rest
            else:
                need = None
                try:
                    need = message_length(rest)
                except UnknownOpcode:
                    pass
                report(label, f"incomplete message: have {len(rest)} byte(s)"
                       + (f" of {need}" if need else "") + f" ({rest[:16].hex()})")
    for key, rest in carry.items():
        report(f"end {key}", f"{len(rest)} trailing byte(s) never completed ({rest[:16].hex()})")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
