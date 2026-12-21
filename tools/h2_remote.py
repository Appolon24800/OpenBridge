#!/usr/bin/env python3
"""OpenBridge H2 remote control: tune handshake values, drive the app, pull and decode sessions.

Usage:
  h2_remote.py set <name> <value>        # friendly names below; restarts the app after
  h2_remote.py show                      # dump current prefs (openbridge + cw_node)
  h2_remote.py connect                   # relaunch app and tap Connect (watch must be in Transfer mode)
  h2_remote.py pull [--after HH:MM]      # pull new session CSVs from the phone and decode frames
  h2_remote.py attempt [k=v ...]         # set vars, connect, wait, pull, decode; prints per-attempt result
  h2_remote.py reset                     # clear all hs_* overrides back to defaults (remove keys)

Friendly names -> prefs:
  peer_version, peer_min_version, unknown4, sync_version, cloud_seq_id,
  heartbeat_ms, peer_timeout_ms, timeout_ms, seq_id_start,
   send_connect_first, send_sync_start            (true/false)
   heartbeat_after_handshake, single_attempt     (true/false)
  android_id, node_id, node_name                 (cw_node file)
Everything else applies on next connect; `set` force-stops and relaunches the app.
"""
import re
import subprocess
import sys
import time

PKG = "dev.appolon.openbridge"  # org.openbridge until 0.3.0
PREFS_MAIN = "shared_prefs/openbridge.xml"
PREFS_NODE = "shared_prefs/cw_node.xml"

# name -> (file, xml key, kind)  kind: str
KEYS = {
    "peer_version":      (PREFS_MAIN, "hs_peer_version", "str"),
    "peer_min_version":  (PREFS_MAIN, "hs_peer_min_version", "str"),
    "unknown4":          (PREFS_MAIN, "hs_unknown4", "str"),
    "sync_version":      (PREFS_MAIN, "hs_sync_start_version", "str"),
    "cloud_seq_id":      (PREFS_MAIN, "hs_cloud_seq_id", "str"),
    "heartbeat_ms":      (PREFS_MAIN, "hs_heartbeat_interval_ms", "str"),
    "peer_timeout_ms":   (PREFS_MAIN, "hs_peer_timeout_ms", "str"),
    "timeout_ms":        (PREFS_MAIN, "hs_handshake_timeout_ms", "str"),
    "seq_id_start":      (PREFS_MAIN, "sync_seq_id_start", "str"),
    "send_connect_first":(PREFS_MAIN, "hs_send_connect_first", "str"),
    "send_sync_start":   (PREFS_MAIN, "hs_send_sync_start", "str"),
    "heartbeat_after_handshake": (PREFS_MAIN, "hs_heartbeat_after_handshake", "str"),
    "single_attempt":   (PREFS_MAIN, "hs_single_attempt", "str"),
    "android_id":        (PREFS_NODE, "peer_android_id", "str"),
    "node_id":           (PREFS_NODE, "node_id", "str"),
    "node_name":         (PREFS_NODE, "node_name", "str"),
    "network_id":        (PREFS_NODE, "network_id", "str"),
}


def sh(*args, **kw):
    return subprocess.run(["adb", "shell", *args], capture_output=True, text=True, **kw)


def sh_in(data: str, *args):
    return subprocess.run(["adb", "shell", *args], input=data, capture_output=True, text=True)


def read_prefs(path: str) -> str:
    r = subprocess.run(["adb", "exec-out", "run-as", PKG, "cat", path],
                       capture_output=True, text=True)
    return r.stdout if r.returncode == 0 else ""


def write_prefs(path: str, content: str) -> bool:
    r = sh_in(content, f"run-as {PKG} sh -c 'cat > {path}'")
    return r.returncode == 0


def set_xml(xml: str, key: str, value: str):
    tag = f'<string name="{key}">{value}</string>'
    if f'name="{key}"' in xml:
        return re.sub(f'<string name="{key}">[^<]*</string>', tag, xml, count=1)
    if "</map>" in xml:
        return xml.replace("</map>", tag + "</map>", 1)
    return ('<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n<map>\n'
            + tag + "\n</map>\n")


def del_xml(xml: str, key: str):
    return re.sub(f'<string name="{key}">[^<]*</string>\n?', "", xml, count=1)


def restart_app():
    sh("am", "force-stop", PKG)
    time.sleep(1)
    sh("am", "start", "-n", f"{PKG}/org.openbridge.app.ui.MainActivity")
    time.sleep(3)


def tap_text(label: str, tries: int = 4) -> bool:
    for _ in range(tries):
        sh("uiautomator", "dump", "/sdcard/h2dump.xml")
        r = subprocess.run(["adb", "exec-out", "cat", "/sdcard/h2dump.xml"],
                           capture_output=True, text=True)
        xml = r.stdout
        m = None
        for m0 in re.finditer(r'<node[^>]*text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
            if m0.group(1) == label:
                m = m0
                break
        if not m:
            time.sleep(1.5)
            continue
        x = (int(m.group(2)) + int(m.group(4))) // 2
        y = (int(m.group(3)) + int(m.group(5))) // 2
        sh("input", "tap", str(x), str(y))
        return True
    return False


# ---------- frame decoding ----------

def varint(b, i):
    v = 0
    s = 0
    while True:
        x = b[i]
        i += 1
        v |= (x & 0x7F) << s
        if not x & 0x80:
            return v, i
        s += 7


CONNECT = {1: "id", 2: "name", 3: "peerAndroidId", 4: "unknown4", 5: "peerVersion",
           6: "peerMinimumVersion", 7: "networkId", 9: "f9", 10: "f10", 11: "f11", 12: "f12"}
NAMES = {
    "connect": CONNECT,
    "syncStart": {1: "receivedSeqId", 2: "syncTable", 6: "version"},
    "syncTableEntry": {1: "key", 2: "value"},
    "messagePiece": {1: "inner", 2: "digest", 3: "pieceIndex", 4: "pieceCount"},
    "rpcRequest": {1: "requestId", 2: "packageName", 3: "signatureDigest", 6: "targetNodeId",
                   7: "path", 8: "rawData", 9: "sourceNodeId", 10: "generation"},
    "heartbeat": {},
}


def parse_fields(b, depth=0, ctx=None):
    out = []
    i = 0
    while i < len(b):
        try:
            key, i = varint(b, i)
        except IndexError:
            break
        fn, wt = key >> 3, key & 7
        if wt == 2:
            try:
                ln, i = varint(b, i)
            except IndexError:
                break
            if i + ln > len(b):
                out.append("  " * depth + f"field {fn} TRUNCATED")
                break
            val = b[i:i + ln]
            i += ln
            printable = len(val) < 48 and all(32 <= c < 127 for c in val)
            if printable:
                nm = (ctx or {}).get(fn, f"f{fn}")
                out.append("  " * depth + f"{nm} = {val.decode()!r}")
            else:
                out.append("  " * depth + f"field {fn} len {ln}:")
                out += parse_fields(val, depth + 1, None if fn == 1 else None)
        elif wt == 0:
            try:
                v, i = varint(b, i)
            except IndexError:
                break
            nm = (ctx or {}).get(fn, f"f{fn}")
            out.append("  " * depth + f"{nm} = {v}")
        elif wt == 5:
            i += 4
        elif wt == 1:
            i += 8
        else:
            break
    return out


def decode_frame(hexstr: str) -> str:
    import binascii
    try:
        b = binascii.unhexlify(hexstr.strip())
        key, i = varint(b, 0)          # field 1: MessagePiece wrapper
        if key >> 3 == 1 and key & 7 == 2:
            ln, i = varint(b, i)
            piece = b[i:i + ln]
            # inside piece: field 1 = RootMessage content (connect/syncStart/...)
            k2, j = varint(piece, 0)
            lines = []
            if k2 >> 3 == 7:           # connect
                l2, j = varint(piece, j)
                lines.append("Connect:")
                lines += parse_fields(piece[j:j + l2], 1, CONNECT)
            elif k2 >> 3 == 8:         # syncStart
                l2, j = varint(piece, j)
                lines.append("SyncStart:")
                lines += parse_fields(piece[j:j + l2], 1, NAMES["syncStart"])
            elif k2 >> 3 == 10:        # rpcRequest
                l2, j = varint(piece, j)
                lines.append("RPC:")
                lines += parse_fields(piece[j:j + l2], 1, NAMES["rpcRequest"])
            elif k2 >> 3 == 11:        # heartbeat
                lines.append("Heartbeat")
            else:
                lines.append(f"RootMessage field {k2 >> 3}:")
                lines += parse_fields(piece[j:], 1)
            return "\n    ".join(lines)
        return "(not a MessagePiece frame)"
    except Exception as e:
        return f"(decode error: {e})"


def list_sessions():
    r = subprocess.run(["adb", "exec-out", "run-as", PKG, "ls", "files/sessions/"],
                       capture_output=True, text=True)
    return sorted(w for w in r.stdout.split() if w.endswith(".csv"))


def pull(after: str = None, exclude=None):
    prev = set()
    if after:
        prev = {s for s in list_sessions() if s < after}
    excluded = set(exclude or ())
    for s in list_sessions():
        if s in prev or s in excluded:
            continue
        r = subprocess.run(["adb", "exec-out", "run-as", PKG, "cat", f"files/sessions/{s}"],
                           capture_output=True, text=True)
        print(f"=== {s} ===")
        for line in r.stdout.strip().splitlines()[1:]:
            parts = line.split(",")
            if len(parts) >= 4:
                seq, d, ln = parts[0], parts[1], parts[2]
                hexs = ",".join(parts[3:])
                print(f"  #{seq} {d} {ln}B\n    {decode_frame(hexs)}")
        print()


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return
    cmd = sys.argv[1]
    if cmd == "show":
        for p in (PREFS_MAIN, PREFS_NODE):
            print(f"--- {p}:")
            print(read_prefs(p))
    elif cmd == "set":
        name, value = sys.argv[2], sys.argv[3]
        path, key, _ = KEYS[name]
        xml = read_prefs(path)
        if not set_xml(xml, key, value) and False:
            return print("read failed")
        if not write_prefs(path, set_xml(xml, key, value)):
            return print("write failed")
        restart_app()
        print(f"set {name}={value}, app restarted")
    elif cmd == "reset":
        xml = read_prefs(PREFS_MAIN)
        for _, key, _ in [v for v in KEYS.values() if v[0] == PREFS_MAIN and v[1].startswith("hs_")]:
            xml = del_xml(xml, key)
        write_prefs(PREFS_MAIN, xml)
        restart_app()
        print("hs_* overrides removed, app restarted")
    elif cmd == "connect":
        restart_app()
        ok = tap_text("Connect")
        print("Connect tapped" if ok else "Connect button not found")
    elif cmd == "pull":
        after = sys.argv[3] if len(sys.argv) > 3 and sys.argv[2] == "--after" else None
        pull(after)
    elif cmd == "attempt":
        kvs = [a.split("=", 1) for a in sys.argv[2:]]
        before = set(list_sessions())
        for k, v in kvs:
            path, key, _ = KEYS[k]
            write_prefs(path, set_xml(read_prefs(path), key, v))
            print(f"set {k}={v}")
        restart_app()
        if not tap_text("Connect"):
            print("Connect button not found")
            return
        print("connected attempt started, waiting 35s ...")
        time.sleep(35)
        pull(exclude=before)
    else:
        print(__doc__)


if __name__ == "__main__":
    main()
