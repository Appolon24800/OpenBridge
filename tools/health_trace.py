#!/usr/bin/env python3
"""Reader of an OpenBridge health capture (files/health/health-*.jsonl on the phone).

Samsung Health on the watch sends its health data to its phone as JSON messages
(docs/health/samsung-health-sync.md). While the phone app is OpenBridge, every exchange of that
sync is written to one JSON lines file per session: one object per line with ``time``,
``direction`` (``in`` from the watch, ``out`` from the phone), ``carrier`` (``message`` for a
MessageClient RPC, ``data_item`` for a DataClient item), ``node`` (the sender), ``path`` and
``bytes`` (Base64 of what went on the wire: the ``rawData`` of the RPC, or the item payload).

A data item payload is a DataBundle (Google's DataMap encoding, decoded here with
``datalayer_trace.decode_data_bundle``); its text is the field ``data_payload_key``. A channel exchange is
the whole content of a channel the watch opened on the message path and wrote to its end.

The message is a JSON object (``message``, ``sender``, ``receiver``, ``version``,
``sequence_num``, ``type``, ``source_node``, ``destination_node``, ``body``). A body that is
Base64 over gzip is inflated, as the watch's ``MessageUtil`` does. The blob columns of the rows travel
the same way when the phone's capability says ``blob_compression`` (OpenBridge's does): ``--blobs``
inflates them too.

Module API:
  read_capture(path) -> list[Exchange]
  payload(exchange) -> str | None                 the text carried
  envelope(exchange) -> dict | None               the message, body inflated
  describe(exchange) -> str                       one line
  summarize(exchanges) -> dict                    counts by kind, type and carrier

CLI: ``python3 health_trace.py <capture.jsonl> [--body] [--type TYPE] [--kind KIND]``.
Stdlib only, plus ``datalayer_trace`` next to it.
"""

from __future__ import annotations

import argparse
import base64
import gzip
import json
import sys
from collections import Counter
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from typing import Iterable

sys.path.insert(0, str(Path(__file__).resolve().parent))

import datalayer_trace  # noqa: E402

CAPABILITY_PATH = "/samsung_health/capability"
MESSAGE_PATH = "/samsung_health/wearable_message"
PAYLOAD_KEY = "data_payload_key"
ASSET_FLAG_KEY = "is_support_data_asset_key"


@dataclass
class Exchange:
    time_ms: int
    direction: str  # "in" or "out"
    carrier: str  # "message" or "data_item"
    node: str
    path: str
    data: bytes

    @property
    def when(self) -> str:
        return datetime.fromtimestamp(self.time_ms / 1000).strftime("%H:%M:%S.%f")[:-3]


def read_capture(path: str | Path) -> list[Exchange]:
    """Every line of a capture file, in order. A line that is not a complete object is skipped."""
    out: list[Exchange] = []
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            try:
                row = json.loads(line)
                out.append(
                    Exchange(
                        time_ms=int(row["time"]),
                        direction=row["direction"],
                        carrier=row["carrier"],
                        node=row.get("node") or "",
                        path=row.get("path") or "",
                        data=base64.b64decode(row["bytes"]),
                    )
                )
            except (ValueError, KeyError, TypeError):
                continue
    return out


def payload(exchange: Exchange) -> str | None:
    """The text an exchange carries, or None when it carries none that can be read here."""
    if exchange.carrier == "data_item":
        bundle = datalayer_trace.decode_data_bundle(exchange.data)
        if not isinstance(bundle, dict):
            return None
        if bundle.get(ASSET_FLAG_KEY):
            return None
        value = bundle.get(PAYLOAD_KEY)
        return value if isinstance(value, str) else None
    try:
        return exchange.data.decode("utf-8")
    except UnicodeDecodeError:
        return None


def inflate(body: str) -> str:
    """A body as the watch sends it: Base64 over gzip, or plain text. Unknown shapes come back as sent."""
    try:
        raw = base64.b64decode(body, validate=False)
    except (ValueError, TypeError):
        return body
    if len(raw) >= 2 and raw[0] == 0x1F and raw[1] == 0x8B:
        try:
            return gzip.decompress(raw).decode("utf-8")
        except (OSError, UnicodeDecodeError):
            return body
    return body


def envelope(exchange: Exchange) -> dict | None:
    """The JSON object of a message, with ``body`` replaced by its inflated text. None when it is not one."""
    text = payload(exchange)
    if text is None:
        return None
    try:
        value = json.loads(text)
    except ValueError:
        return None
    if not isinstance(value, dict):
        return None
    body = value.get("body")
    if isinstance(body, str):
        value["body"] = inflate(body)
    return value


def body_json(env: dict):
    """The body parsed as JSON when it is JSON, else the text."""
    body = env.get("body")
    if not isinstance(body, str):
        return body
    try:
        return json.loads(body)
    except ValueError:
        return body


def is_capability(exchange: Exchange) -> bool:
    """True for a capability JSON: a message on the capability path, or the phone's data item under it."""
    return exchange.path.startswith(CAPABILITY_PATH)


def capability(exchange: Exchange) -> dict | None:
    """The JSON of an exchange on the capability path, or None."""
    if not is_capability(exchange):
        return None
    try:
        value = json.loads(payload(exchange) or "")
    except ValueError:
        return None
    return value if isinstance(value, dict) else None


def describe(exchange: Exchange) -> str:
    """One line per exchange: time, direction, what carried it, sender, and what it is about."""
    arrow = "W->P" if exchange.direction == "in" else "P->W"
    head = f"{exchange.when} {arrow} {exchange.carrier} {exchange.node or '?'} {exchange.path} {len(exchange.data)} B"
    if is_capability(exchange):
        cap = capability(exchange)
        if cap is None:
            return f"{head} (not a capability JSON)"
        kind = (cap.get("capability_type") or "").rsplit(".", 1)[-1]
        return f"{head} capability {kind} {cap.get('model_number', '')} protocol {cap.get('protocol_version', '')}"
    env = envelope(exchange)
    if env is None:
        text = payload(exchange)
        if text is None:
            return f"{head} (no text payload)"
        return f"{head} (not a JSON message: {text[:60]!r})"
    body = body_json(env)
    size = f"body {len(body)} rows" if isinstance(body, list) else f"body {type(body).__name__}"
    return (
        f"{head} {env.get('message', '?')} type {env.get('type', '?')} seq {env.get('sequence_num', '?')} "
        f"from {env.get('sender', '?')} via {env.get('source_node', '?')}, {size}"
    )


def _types_of(body) -> Iterable[str]:
    """The data types a body is about: its ``type`` entries, or the health data type of each row."""
    if isinstance(body, dict):
        for key in ("data_type", "health_data_type", "dataType"):
            value = body.get(key)
            if isinstance(value, str):
                yield value
        for key in ("data", "list", "rows"):
            if isinstance(body.get(key), list):
                yield from _types_of(body[key])
    elif isinstance(body, list):
        for item in body:
            if isinstance(item, dict):
                for key in ("data_type", "health_data_type", "dataType"):
                    value = item.get(key)
                    if isinstance(value, str):
                        yield value
                        break


def summarize(exchanges: list[Exchange]) -> dict:
    """Counts for a first look: exchanges per direction and carrier, messages per kind and type, rows per data type."""
    per_direction: Counter = Counter()
    per_carrier: Counter = Counter()
    kinds: Counter = Counter()
    types: Counter = Counter()
    rows: Counter = Counter()
    unreadable = 0
    for exchange in exchanges:
        per_direction[exchange.direction] += 1
        per_carrier[exchange.carrier] += 1
        if is_capability(exchange):
            kinds["capability"] += 1
            continue
        env = envelope(exchange)
        if env is None:
            unreadable += 1
            continue
        kinds[f"{env.get('message', '?')}"] += 1
        type_ = env.get("type")
        if isinstance(type_, str):
            types[type_] += 1
        body = body_json(env)
        if isinstance(body, list):
            found = list(_types_of(body))
            for name in found or [str(type_)]:
                rows[name] += 1
            if not found:
                rows[f"{type_} (rows without a type)"] += len(body)
    return {
        "direction": dict(per_direction),
        "carrier": dict(per_carrier),
        "kinds": dict(kinds),
        "types": dict(types),
        "rows": dict(rows),
        "unreadable": unreadable,
    }


def print_summary(exchanges: list[Exchange]) -> None:
    summary = summarize(exchanges)
    print(f"{len(exchanges)} exchanges: {summary['direction']} on {summary['carrier']}")
    for name in ("kinds", "types", "rows"):
        for key, count in sorted(summary[name].items(), key=lambda kv: (-kv[1], kv[0])):
            print(f"  {name:6} {count:6}  {key}")
    if summary["unreadable"]:
        print(f"  {summary['unreadable']} exchange(s) carry no readable message (an asset, or not JSON)")


def inflate_blobs(value):
    """Every string of a decoded body that is Base64 over gzip, inflated: the blob columns of the rows."""
    if isinstance(value, dict):
        return {key: inflate_blobs(item) for key, item in value.items()}
    if isinstance(value, list):
        return [inflate_blobs(item) for item in value]
    if isinstance(value, str) and len(value) >= 24 and value.startswith("H4sI"):
        inflated = inflate(value)
        if inflated != value:
            try:
                return json.loads(inflated)
            except ValueError:
                return inflated
    return value


def print_body(env: dict, limit: int, blobs: bool = False) -> None:
    body = body_json(env)
    if blobs:
        body = inflate_blobs(body)
    text = body if isinstance(body, str) else json.dumps(body, ensure_ascii=False, indent=1, sort_keys=True)
    if len(text) > limit:
        text = text[:limit] + f"\n... ({len(text)} characters in all)"
    print(text)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Read an OpenBridge health capture (files/health/health-*.jsonl).")
    parser.add_argument("capture", help="the .jsonl file")
    parser.add_argument("--body", action="store_true", help="print the body of every message")
    parser.add_argument("--blobs", action="store_true", help="with --body: inflate the blob columns of the rows")
    parser.add_argument("--type", help="only messages whose type or rows name this data type")
    parser.add_argument("--kind", help="only messages of this kind (message field), for example REQUEST")
    parser.add_argument("--limit", type=int, default=4000, help="characters of each body to print with --body")
    args = parser.parse_args(argv)

    exchanges = read_capture(args.capture)
    if not exchanges:
        print("No exchange in the capture.", file=sys.stderr)
        return 1
    print_summary(exchanges)
    print()
    selected = 0
    for exchange in exchanges:
        env = envelope(exchange)
        body = body_json(env) if env is not None else None
        if args.kind and (env is None or env.get("message") != args.kind):
            continue
        if args.type and (env is None or args.type not in [str(env.get("type"))] + list(_types_of(body))):
            continue
        selected += 1
        print(describe(exchange))
        if args.body and env is not None:
            print_body(env, args.limit, args.blobs)
            print()
    if selected != len(exchanges):
        print(f"{selected} of {len(exchanges)} exchanges selected.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
