#!/usr/bin/env python3
"""List what the stock phone and the watch exchanged over the data layer, from an HCI snoop log.

Prints the RPC paths with their JSON msgIds and the families of data-item paths, per direction, with
their counts. The basis of docs/redesign/stock-features.md.

    python3 tools/stock_inventory.py captures/2026-11-27_stock-transfer/hci.log --time-offset -1
"""

import argparse
import collections
import json
import re
import subprocess
import sys
from pathlib import Path

TOOLS = Path(__file__).resolve().parent


def trace(capture, time_offset, kinds):
    command = [sys.executable, str(TOOLS / "datalayer_trace.py"), "--snoop", capture, "--kinds", kinds, "--json"]
    if time_offset is not None:
        command += ["--time-offset", str(time_offset)]
    result = subprocess.run(command, capture_output=True, text=True, check=True)
    return json.loads(result.stdout)


def field(message, name):
    value = message["fields"].get(name) or {}
    hex_text = value.get("hex")
    return bytes.fromhex(hex_text) if hex_text else b""


def direction(message):
    return "P->W" if message["dir"] == "TX" else "W->P"


def family(uri):
    path = re.sub(r"^wear://[0-9a-f]+/", "/", uri)
    path = re.sub(r"(/capabilities/[^/]+/)[0-9a-f]{40}/", r"\1", path)
    path = re.sub(r"(/installed_apps/data/installed_apps/|/friendlyappnames/).*", r"\1<package>", path)
    path = re.sub(r"(/w_module_sec_watch_setting(?:_accessibility)?/).*", r"\1...", path)
    path = re.sub(r"stream_item:[^:]+:", "stream_item:<node>:", path)
    path = re.sub(r"(/[0-9a-f]{8})(/|$)", r"/<node>\2", path)
    return path


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("capture")
    parser.add_argument("--time-offset", type=float, default=None, help="hours to shift the shown times (the S21 capture needs -1)")
    args = parser.parse_args()

    rpc = trace(args.capture, args.time_offset, "rpc")
    items = trace(args.capture, args.time_offset, "set_data_item")

    print(f"RPC messages: {len(rpc)}, data items: {len(items)}\n")
    print("RPC paths, by direction, with the JSON msgId of the payload")
    counts = collections.Counter()
    for message in rpc:
        data = field(message, "data")
        label = f"(protobuf, {len(data)} B)"
        if data[:1] in (b"{", b"["):
            try:
                document = json.loads(data.decode("utf-8"))
                label = "msgId " + str(document.get("msgId") or document.get("msg_id") or document.get("msgID"))
            except ValueError:
                label = "(json)"
        counts[(field(message, "path").decode(errors="replace"), direction(message), label)] += 1
    for (path, arrow, label), number in sorted(counts.items()):
        print(f"{number:4d}  {arrow}  {path}  [{label}]")

    print("\nData-item path families, by direction")
    families = collections.Counter()
    for message in items:
        families[(family(field(message, "uri").decode(errors="replace")), direction(message))] += 1
    for (path, arrow), number in sorted(families.items()):
        print(f"{number:4d}  {arrow}  {path}")


if __name__ == "__main__":
    main()
