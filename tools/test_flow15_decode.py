"""Self-tests for flow15_decode.py (dossier 2.3). Run: python3 -m pytest tools/ or
python3 -m unittest tools/test_flow15_decode.py

Two kinds of vectors:
  * HAND: byte strings written out by hand from the dossier layout table, so an
    encoder/decoder pair sharing the same mistake cannot pass;
  * ROUND-TRIP: encode() -> decode_frame() for every documented opcode.
"""

import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import flow15_decode as f  # noqa: E402

H = bytes.fromhex

# opcode -> (direction, hand-built bytes, expected fields) ; one per dossier row
HAND = {
    0x01: (f.W2P, H("01 00000007 5db8d822 01bb 0042"),
           dict(stream_id=7, dst_ip="93.184.216.34", dst_port=443, x=0x42)),
    0x02: (f.P2W, H("02 00000007"), dict(stream_id=7)),
    0x03: (f.W2P, H("03 00000007 0005") + b"hello",
           dict(stream_id=7, len=5, payload=b"hello")),
    0x04: (f.W2P, H("04 08080808 0035 0003 abcdef"),
           dict(ip="8.8.8.8", port=53, len=3, payload=H("abcdef"))),
    0x05: (f.W2P, H("05 deadbeef"), dict(nonce=0xDEADBEEF)),
    0x06: (f.P2W, H("06 00000007"), dict(stream_id=7)),
    0x07: (f.P2W, H("07 08080808 0035 0001 00"), dict(ip="8.8.8.8", port=53, len=1, payload=b"\0")),
    0x08: (f.W2P, H("08 00000001 00100000"), dict(id=1, nbytes=0x100000)),
    0x09: (f.P2W, H("09 00000001 0004 00000000"), dict(id=1, len=4, data=b"\0" * 4)),
    0x0A: (f.W2P, H("0a 1234 000b") + b"com.example",
           dict(prefix=0x1234, len=11, package="com.example")),
    0x0B: (f.P2W, H("0b 00000001 00"),
           dict(network_type=1, is_metered=0, network_type_name="WIFI")),
    0x0C: (f.W2P, H("0c 00000002 00002000"), dict(id=2, n=0x2000)),
    0x0D: (f.W2P, H("0d 00000002 0002 aaaa"), dict(id=2, len=2, data=H("aaaa"))),
    0x0E: (f.W2P, H("0e c0a80102 c351 01010101 0035 0009 0002 beef"),
           dict(src_ip="192.168.1.2", src_port=50001, dst_ip="1.1.1.1", dst_port=53, x=9,
                len=2, payload=H("beef"))),
    0x0F: (f.P2W, H("0f c0a80102 c351 01010101 0035 0002 beef"),
           dict(src_ip="192.168.1.2", src_port=50001, dst_ip="1.1.1.1", dst_port=53,
                len=2, payload=H("beef"))),
    0x10: (f.W2P, H("10 00000001 0003 010203"), dict(a=1, len=3, body=H("010203"))),
    0x11: (f.P2W, H("11 00000005 0000"), dict(version=5, len=0, body=b"")),
    0x12: (f.W2P, H("12 00000002 0001 ff"), dict(a=2, len=1, body=H("ff"))),
}

# exact sizes stated in the dossier
DOSSIER_SIZES = {0x01: 13, 0x02: 5, 0x0B: 6, 0x11: 7}
DOSSIER_HEADER = {0x03: 7, 0x04: 9, 0x0E: 17, 0x0F: 15}  # "N + len"

ROUNDTRIP = {
    "TCP_OPEN": dict(stream_id=0xFFFFFFFF, dst_ip="10.0.0.1", dst_port=80, x=0),
    "TCP_CLOSE": dict(stream_id=1),
    "TCP_WRITE": dict(stream_id=2, payload=bytes(range(256)) * 256),  # 65536 -> too big, trimmed below
    "UDP_DATAGRAM": dict(ip="9.9.9.9", port=53, payload=b"q"),
    "PING": dict(nonce=0),
    "ACK": dict(stream_id=3),
    "UDP_DATAGRAM_FAILURE": dict(ip="9.9.9.9", port=53, payload=b""),
    "PULL_REQUEST": dict(id=5, nbytes=1_000_000),
    "PULL_DATA": dict(id=5, data=bytes(65535)),
    "PACKAGE_NAME": dict(prefix=0, package="com.google.android.gms ünï"),
    "ACTIVE_NETWORK_STATE": dict(network_type=-1, is_metered=1),
    "PUSH_REQUEST": dict(id=6, n=4096),
    "PUSH_DATA": dict(id=6, data=b"\x01" * 100),
    "UDP_V2_DATAGRAM": dict(src_ip="10.1.2.3", src_port=1, dst_ip="255.255.255.255", dst_port=65535,
                            x=0xFFFF, payload=b"x" * 1000),
    "UDP_V2_FAILURE": dict(src_ip="10.1.2.3", src_port=1, dst_ip="1.2.3.4", dst_port=2, payload=b"y"),
    "HANDSHAKE_START": dict(a=0x01020304, body=b"\x00\x01"),
    "HANDSHAKE_ACK": dict(version=5, body=b""),
    "HANDSHAKE_DONE": dict(a=0, body=b""),
}
ROUNDTRIP["TCP_WRITE"]["payload"] = ROUNDTRIP["TCP_WRITE"]["payload"][:65535]


class HandVectors(unittest.TestCase):
    def test_every_opcode_has_a_vector(self):
        self.assertEqual(set(HAND), set(f.OPCODES))
        self.assertEqual(set(ROUNDTRIP), {op.name for op in f.OPCODES.values()})

    def test_hand_vectors_decode(self):
        for code, (d, raw, want) in HAND.items():
            with self.subTest(op=hex(code)):
                m = f.decode_frame(raw, d)
                self.assertEqual(m["opcode"], code)
                self.assertEqual(m["length"], len(raw))
                self.assertEqual(m["fields"], want)
                self.assertEqual(m["warnings"], [])
                self.assertEqual(m["raw"], raw)

    def test_hand_vectors_match_encoder(self):
        for code, (_, raw, want) in HAND.items():
            fields = {k: v for k, v in want.items() if k != "network_type_name"}
            with self.subTest(op=hex(code)):
                self.assertEqual(f.encode(code, **fields), raw)

    def test_dossier_sizes(self):
        for code, size in DOSSIER_SIZES.items():
            self.assertEqual(len(HAND[code][1]), size, hex(code))
        for code, hdr in DOSSIER_HEADER.items():
            self.assertEqual(f.OPCODES[code].header, hdr, hex(code))
        self.assertEqual(f.OPCODES[0x09].header, 7)
        self.assertEqual(f.OPCODES[0x08].header, 9)

    def test_dossier_capture_examples(self):
        # dossier 5 check 3 / check 4 literal bytes
        m = f.decode_frame(H("11 00000005 0000"))
        self.assertEqual((m["name"], m["fields"]["version"]), ("HANDSHAKE_ACK", 5))
        m = f.decode_frame(H("0B 00000000 01"))
        self.assertEqual(m["fields"]["network_type_name"], "CELLULAR")
        self.assertEqual(m["fields"]["is_metered"], 1)


class RoundTrip(unittest.TestCase):
    def test_roundtrip_all(self):
        for name, fields in ROUNDTRIP.items():
            with self.subTest(op=name):
                raw = f.encode(name, **dict(fields))
                m = f.decode_frame(raw)
                self.assertEqual(m["name"], name)
                got = dict(m["fields"])
                got.pop("network_type_name", None)
                exp = dict(fields)
                op = f.OPCODES[m["opcode"]]
                if op.var_field:
                    v = got[op.var_field]
                    # length field counts encoded bytes, not characters (PACKAGE_NAME is UTF-8)
                    exp.setdefault(op.len_field, len(v.encode("utf-8") if isinstance(v, str) else v))
                self.assertEqual(got, exp)
                self.assertEqual(f.encode(name, **{k: v for k, v in got.items()}), raw)

    def test_max_lengths(self):
        raw = f.encode("TCP_WRITE", stream_id=1, payload=b"\xaa" * 65535)
        self.assertEqual(len(raw), 7 + 65535)
        self.assertLessEqual(len(f.encode("UDP_V2_DATAGRAM", src_ip="1.1.1.1", src_port=1,
                                          dst_ip="2.2.2.2", dst_port=2, x=0, payload=b"z" * 65535)),
                             f.RECV_BUFFER)


class Unverified(unittest.TestCase):
    def test_unverified_flags(self):
        expect = {
            0x01: {"x"}, 0x0A: {"prefix", "package"}, 0x0E: {"x", "layout"},
            0x10: {"a", "body"}, 0x11: {"version", "len"}, 0x12: {"a", "body"},
            0x0C: {"n"}, 0x0D: {"data"}, 0x04: {"ip"}, 0x07: {"ip"}, 0x06: {"direction"},
        }
        for code, (_, raw, _) in HAND.items():
            with self.subTest(op=hex(code)):
                m = f.decode_frame(raw)  # no direction given
                self.assertEqual(set(m["unverified"]), expect.get(code, set()))

    def test_printer_marks_unverified(self):
        s = f.format_message(f.decode_frame(HAND[0x01][1]))
        self.assertIn("x=66 (0x42) (unverified)", s)
        self.assertNotIn("dst_port=443 (unverified)", s)
        s = f.format_message(f.decode_frame(HAND[0x11][1]))
        self.assertIn("version=5 (unverified)", s)

    def test_direction_specific(self):
        # phone-sent ACK and phone-sent UDP_V2 are the VERIFIED forms
        self.assertNotIn("direction", f.decode_frame(H("06 00000001"), f.P2W)["unverified"])
        self.assertIn("direction", f.decode_frame(H("06 00000001"), f.W2P)["unverified"])
        self.assertNotIn("layout", f.decode_frame(HAND[0x0E][1], f.P2W)["unverified"])


class Malformed(unittest.TestCase):
    def test_truncated_every_opcode(self):
        for code, (_, raw, _) in HAND.items():
            for cut in range(0, len(raw)):
                with self.subTest(op=hex(code), cut=cut):
                    with self.assertRaises(f.Incomplete):
                        f.decode_frame(raw[:cut])

    def test_trailing(self):
        with self.assertRaises(f.Flow15Error):
            f.decode_frame(H("02 00000001 00"))
        m = f.decode_frame(H("02 00000001 00"), strict=False)
        self.assertEqual(m["length"], 5)

    def test_unknown_opcodes(self):
        for b in (0x00, 0x13, 0x7F, 0xFF):
            with self.assertRaises(f.UnknownOpcode):
                f.decode_frame(bytes([b, 0, 0, 0, 0]))

    def test_warnings(self):
        w = f.decode_frame(H("0b 00000063 02"))["warnings"]
        self.assertEqual(len(w), 2)
        self.assertTrue(f.decode_frame(H("09 00000001 0001 01"))["warnings"])
        self.assertTrue(f.decode_frame(H("11 00000006 0000"))["warnings"])
        self.assertTrue(f.decode_frame(H("0a 0000 0002 ff fe"))["warnings"])
        self.assertTrue(f.decode_frame(H("01 00000001 01020304 0050 0000"), f.P2W)["warnings"])
        self.assertFalse(f.decode_frame(H("01 00000001 01020304 0050 0000"), f.W2P)["warnings"])

    def test_encoder_rejects_bad_input(self):
        with self.assertRaises(TypeError):
            f.encode("PING")
        with self.assertRaises(TypeError):
            f.encode("PING", nonce=1, bogus=2)
        with self.assertRaises(ValueError):
            f.encode("TCP_WRITE", stream_id=1, len=3, payload=b"ab")


class Streaming(unittest.TestCase):
    def setUp(self):
        self.msgs = [raw for _, raw, _ in HAND.values()]
        self.blob = b"".join(self.msgs)

    def test_stream_split(self):
        out, rest = f.decode_stream(self.blob)
        self.assertEqual(rest, b"")
        self.assertEqual([m["raw"] for m in out], self.msgs)

    def test_incremental_byte_by_byte(self):
        dec = f.StreamDecoder()
        got = []
        for i in range(len(self.blob)):
            got += dec.feed(self.blob[i:i + 1])
        self.assertEqual([m["raw"] for m in got], self.msgs)
        self.assertEqual(dec.pending, 0)

    def test_message_length_partial(self):
        self.assertIsNone(f.message_length(H("03 00000001 00")))  # len field cut
        self.assertEqual(f.message_length(H("03 00000001 0010")), 23)
        self.assertEqual(f.message_length(H("05")), 5)

    def test_unknown_opcode_mid_stream(self):
        with self.assertRaises(f.UnknownOpcode) as cm:
            f.decode_stream(H("05 00000001 7f 00"))
        self.assertEqual(len(cm.exception.decoded), 1)
        self.assertEqual(cm.exception.offset, 5)


class Cli(unittest.TestCase):
    def run_cli(self, text, *args):
        p = os.path.join(os.environ.get("TMPDIR", "/tmp"), f"flow15_cli_{os.getpid()}.txt")
        with open(p, "wb") as fh:
            fh.write(text if isinstance(text, bytes) else text.encode())
        buf = io.StringIO()
        try:
            with redirect_stdout(buf):
                rc = f.main([p, *args])
        finally:
            os.unlink(p)
        return rc, buf.getvalue()

    def test_lines(self):
        rc, out = self.run_cli("# handshake\nP>W 11 00000005 0000\n<  0b00000001 00\n")
        self.assertEqual(rc, 0, out)
        self.assertIn("HANDSHAKE_ACK", out)
        self.assertIn("[W->P]", out)
        self.assertIn("not documented for direction W->P", out)  # 0x0B is P->W

    def test_lines_incomplete_and_reassemble(self):
        txt = "W>P 03 00000001 0004 6162\nW>P 6364 05 00000009\n"
        rc, out = self.run_cli(txt)
        self.assertEqual(rc, 1)
        self.assertIn("ERROR", out)
        rc, out = self.run_cli(txt, "--reassemble")
        self.assertEqual(rc, 0, out)
        self.assertIn("|abcd|", out)
        self.assertIn("PING", out)

    def test_stream_and_json(self):
        rc, out = self.run_cli(" ".join(raw.hex() for _, raw, _ in HAND.values()), "--stream", "--json")
        self.assertEqual(rc, 0, out)
        objs = [json.loads(l) for l in out.splitlines()]
        self.assertEqual([o["opcode"] for o in objs], list(HAND))

    def test_binary(self):
        rc, out = self.run_cli(b"".join(raw for _, raw, _ in HAND.values()) + b"\x03\x00", "--binary")
        self.assertEqual(rc, 1)
        self.assertEqual(out.count("\n"), len(HAND) + 1)

    def test_tshark(self):
        txt = ("10\t0x01\t12\t1000000001000141\n"   # W->P HANDSHAKE_START, 1 body byte
               "11\t0x00\t12\t11:00:00:00:05:00:00\n"  # P->W colon form
               "12\t0x01\t12\t03000000010003\n"     # split TCP_WRITE ...
               "13\t0x00\t12\t0b0000000100\n"       # interleaved other direction
               "14\t0x01\t12\t414243\n"             # ... completes
               "15\t0x01\t4\t\n")                   # no data -> skipped
        rc, out = self.run_cli(txt, "--tshark")
        self.assertEqual(rc, 0, out)
        self.assertIn("frame 14: [W->P] 0x03 TCP_WRITE", out)
        self.assertIn("frame 13: [P->W] 0x0b ACTIVE_NETWORK_STATE", out)

    def test_tshark_dlci_filter_and_side(self):
        txt = ("1\t0x01\t12\t0500000001\n"     # proxy DLCI
               "2\t0x01\t8\t00000010abcd\n"     # data-layer DLCI (u32 length prefix)
               "3\tRcvd\t12\t0500000002\n")     # textual direction
        rc, out = self.run_cli(txt, "--tshark")
        self.assertEqual(rc, 1, out)  # DLCI 8 hits unknown opcode 0x00
        rc, out = self.run_cli(txt, "--tshark", "--dlci", "12")
        self.assertEqual(rc, 0, out)
        self.assertEqual(out.count("[W->P] 0x05 PING"), 2)
        rc, out = self.run_cli(txt, "--tshark", "--dlci", "0x0c", "--capture-side", "watch")
        self.assertEqual(rc, 0, out)
        self.assertEqual(out.count("[P->W] 0x05 PING"), 2)


class LuaDissector(unittest.TestCase):
    """Runs test_flow15_dissector.lua (Wireshark API stub) with parity vectors produced by
    this decoder, so the Lua dissector and the Python decoder cannot drift apart."""

    def test_lua_dissector(self):
        lua = shutil.which("lua") or shutil.which("lua5.4") or shutil.which("lua5.3")
        if not lua:
            self.skipTest("no lua interpreter")
        here = os.path.dirname(os.path.abspath(__file__))
        with tempfile.TemporaryDirectory() as td:
            vec = os.path.join(td, "vectors.tsv")
            with open(vec, "w") as fh:
                for code, (d, raw, _) in HAND.items():
                    m = f.decode_frame(raw, d)
                    kv = [f"{k}={'hex:' + v.hex() if isinstance(v, bytes) else v}"
                          for k, v in m["fields"].items() if k != "network_type_name"]
                    fh.write("\t".join([d, raw.hex(), m["name"], ";".join(kv),
                                        ",".join(sorted(m["unverified"]))]) + "\n")
            r = subprocess.run([lua, os.path.join(here, "test_flow15_dissector.lua"), vec,
                                os.path.join(here, "flow15-dissector.lua")],
                               capture_output=True, text=True, timeout=60)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn(" 0 failures", r.stdout)


if __name__ == "__main__":
    unittest.main()
