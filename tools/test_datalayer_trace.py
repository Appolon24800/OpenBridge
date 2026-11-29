"""Self-tests for datalayer_trace.py. Run: python3 -m unittest tools/test_datalayer_trace.py

The snoop vectors are built by hand-encoding H4 ACL frames, so a mistake shared by the
decoder's two halves cannot pass: L2CAP headers and RFCOMM frames come from the spec
(RFCOMM 1.1 section 4.3, L2CAP B-frame), the protobuf from wearable.proto.
"""

import os
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import datalayer_trace as d  # noqa: E402


def varint(value: int) -> bytes:
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def blob(number: int, data: bytes) -> bytes:
    return varint(number << 3 | 2) + varint(len(data)) + data


def number(number_: int, value: int) -> bytes:
    return varint(number_ << 3) + varint(value)


def piece(data: bytes, this: int | None = None, total: int | None = None, queue: int = 0) -> bytes:
    body = blob(1, data)
    if this is not None:
        body += number(3, this)
    if total is not None:
        body += number(4, total)
    if total is not None and queue:
        body += number(5, queue)
    return body


def root_message(**fields: bytes) -> bytes:
    return b"".join(blob(int(k[1:]), v) for k, v in fields.items())


def l2cap(pdu: bytes, handle: int = 0x000B, first: bool = True) -> bytes:
    flags = 0x2 if first else 0x1  # start (auto-flushable) / continuation
    return bytes([0x02]) + (handle | flags << 12).to_bytes(2, "little") + \
        len(pdu).to_bytes(2, "little") + pdu


def l2cap_pdu(cid: int, info: bytes) -> bytes:
    return len(info).to_bytes(2, "little") + cid.to_bytes(2, "little") + info


def uih(dlci: int, info: bytes, credit: bool = False) -> bytes:
    address = (dlci << 2) | 0x1  # EA set; CR (bit 1) varies by sender and is ignored here
    control = 0xEF | (0x10 if credit else 0)
    header = bytes([address, control]) + bytes([len(info) << 1 | 1])
    tail = b"\x00" if credit else b""
    return header + tail + info + b"\xA5"  # FCS placeholder


def frame(body: bytes) -> bytes:
    return len(body).to_bytes(4, "big") + body


def snoop(records: list[tuple[int, bytes]]) -> bytes:
    """records: (sent flag 0/1, H4 packet)."""
    out = b"btsnoop\0" + (1).to_bytes(4, "big") + (1002).to_bytes(4, "big")
    stamp = d.SNOOP_EPOCH + 1_700_000_000_000_000
    for flags, packet in records:
        out += len(packet).to_bytes(4, "big") + len(packet).to_bytes(4, "big") + \
            flags.to_bytes(4, "big") + (0).to_bytes(4, "big") + stamp.to_bytes(8, "big") + packet
    return out


class ProtobufTest(unittest.TestCase):
    def test_fields_in_wire_order(self):
        data = number(4, 3) + blob(2, b"ab") + number(4, 5) + number(3, (1 << 64) - 1)
        fields = d.decode_protobuf(data)
        self.assertEqual(fields, {4: [3, 5], 2: [b"ab"], 3: [(1 << 64) - 1]})
        self.assertEqual(d.as_int64((1 << 64) - 1), -1)

    def test_fixed_width(self):
        fields = d.decode_protobuf(number(1, 7) + b"\x19" + b"\x01" * 8 + b"\x2d" + b"\x02" * 4)
        self.assertEqual(fields, {1: [7], 3: [b"\x01" * 8], 5: [b"\x02" * 4]})

    def test_rejects(self):
        for bad in (b"\x00", b"\x0f", b"\x08", b"\x0a\x05ab", b"\x04"):
            with self.assertRaises(d.TraceError, msg=repr(bad)):
                d.decode_protobuf(bad)

    def test_tree(self):
        tree = d.protobuf_tree(blob(1, b"hello") + blob(2, number(1, 3) + blob(2, b"x")))
        self.assertIn("1: 'hello'", tree)
        self.assertIn("2: {  # 5 bytes", tree)
        self.assertIsNone(d.protobuf_tree(b"\x01"))
        self.assertIsNone(d.protobuf_tree(b""))


class ReassemblyTest(unittest.TestCase):
    def test_multipiece_message(self):
        data_item = blob(1, b"com.example") + blob(2, b"wear://abc/path") + blob(4, b"zz")
        root = root_message(f9=data_item)
        halves = (root[:10], root[10:])
        messages = list(d._reassemble([
            ((1, 1, None), piece(halves[0], 1, 2, 7)),
            ((2, 2, None), piece(halves[1], 2, 2, 7)),
        ], d.TX))
        self.assertEqual(len(messages), 1)
        self.assertEqual(messages[0].kind, "set_data_item")
        self.assertEqual(messages[0].seq, 1)
        self.assertEqual(messages[0].last, 2)
        item = d.data_item(messages[0])
        self.assertEqual((item["host"], item["path"], item["data"], item["deleted"]),
                         ("abc", "path", b"zz", False))

    def test_interleaved_queues_complete_out_of_order(self):
        roots = [root_message(f11=b""), root_message(f11=b""), root_message(f11=b"")]
        pieces = [((1, 1, None), piece(roots[0], 1, 2, 1)),
                  ((2, 2, None), piece(roots[1], 1, 2, 2)),
                  ((3, 3, None), piece(roots[2], 2, 2, 2)),
                  ((4, 4, None), piece(roots[2], 1, 2, 2))]
        # queue 2 completes at frame 3; queue 1 never does
        with self.assertRaises(d.TraceError):
            list(d._reassemble(pieces, d.RX))

    def test_stream_cut_and_leftover(self):
        frames, leftover = d._stream([
            (1, 1, 10, frame(b"\x08\x01") + frame(b"\x08\x02")[:3]),
            (2, 2, 20, frame(b"\x08\x02")[3:]),
        ])
        self.assertEqual([f[3] for f in frames], [b"\x08\x01", b"\x08\x02"])
        self.assertEqual([(f[0], f[1], f[2]) for f in frames], [(1, 1, 10), (1, 2, 10)])
        self.assertEqual(leftover, 0)
        _, leftover = d._stream([(1, 1, None, frame(b"\x08\x01") + b"\x00\x00\x00")])
        self.assertEqual(leftover, 3)
        with self.assertRaises(d.TraceError):
            d._stream([(1, 1, None, (0).to_bytes(4, "big"))])


class SnoopTest(unittest.TestCase):
    def setUp(self):
        item = blob(1, b"com.example.app") + blob(2, b"wear://deadbeef/capabilities/x/y/z") + \
            blob(4, b"\x01") + number(5, 44) + number(6, 0)
        self.outgoing = root_message(f9=item)
        self.incoming = root_message(f7=blob(1, b"73be8fe4") + blob(2, b"Watch"))
        body = frame(piece(self.outgoing))
        info = l2cap_pdu(0x0041, uih(20, body, credit=True))
        cut = len(info) // 2
        self.records = [
            (0, l2cap(info[:cut], first=True)),
            (0, l2cap(info[cut:], first=False)),
            (1, bytes([0x04]) + b"\x01"),  # an HCI event: ignored
            (1, l2cap(l2cap_pdu(0x0041, uih(20, frame(piece(self.incoming)))))),
            (1, l2cap(l2cap_pdu(0x0041, uih(0, b"\x01\x0a"))), ),  # DLCI 0: not a data frame
        ]

    def decode(self, records, **kwargs):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "hci.log"
            path.write_bytes(snoop(records))
            return d.messages_from_snoop(path, **kwargs)

    def test_both_directions_reassembled(self):
        # Output is in wire order: the phone's item starts at frame 1, the watch's Connect is frame 3.
        messages = self.decode(self.records)
        self.assertEqual([(m.kind, m.direction) for m in messages],
                         [("set_data_item", d.TX), ("connect", d.RX)])
        item_message, connect_message = messages
        self.assertEqual((item_message.seq, item_message.last, item_message.channel),
                         (1, 2, (0x000B, 20)))
        item = d.data_item(item_message)
        self.assertEqual(item["host"], "deadbeef")
        self.assertEqual(item["path"], "capabilities/x/y/z")
        self.assertEqual((item["package"], item["data"], item["seq"]),
                         (b"com.example.app", b"\x01", 44))
        self.assertEqual(d.connect_fields(connect_message)["name"], b"Watch")
        self.assertIsNotNone(connect_message.time_us)

    def test_side_and_dlci_filters(self):
        self.assertEqual([m.direction for m in self.decode(self.records, side="watch")],
                         [d.RX, d.TX])
        self.assertEqual(self.decode(self.records, dlci=21), [])
        with self.assertRaises(ValueError):
            self.decode(self.records, side="tablet")
        with self.assertRaises(d.TraceError):
            self.decode(self.records[:-1] + [
                (0, l2cap(l2cap_pdu(0x41, uih(20, b"\x00\x00\x00\x00")), first=True))])

    def test_rejects_non_snoop(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "x.log"
            path.write_bytes(b"not a snoop file")
            self.assertRaises(d.TraceError, d.messages_from_snoop, path)

    def test_describe(self):
        messages = self.decode(self.records)
        self.assertEqual(d.describe(messages[0]).split()[2:4], ["P->W", "set_data_item"])
        self.assertIn("wear://deadbeef/capabilities/x/y/z len=1 del=0 seq=44 pkg=com.example.app",
                      d.describe(messages[0]))
        self.assertIn("W->P connect", d.describe(messages[1]))
        # The time offset shifts the shown clock whatever the machine's zone; compare seconds of day.
        def seconds(line):
            h, m, rest = line.split()[1].split(":")
            return int(h) * 3600 + int(m) * 60 + float(rest)
        base = seconds(d.describe(messages[0]))
        self.assertEqual((seconds(d.describe(messages[0], -1.5)) - base) % 86400, 86400 - 5400)
        self.assertEqual((seconds(d.describe(messages[0], 2.25)) - base) % 86400, 8100)
        self.assertEqual(d.describe(messages[0], 0.0), d.describe(messages[0]))


class CsvTest(unittest.TestCase):
    def test_csv(self):
        item = blob(2, b"wear://deadbeef/peers") + blob(4, b"{}")
        request = number(1, 3) + blob(2, b"pkg") + blob(6, b"/path") + blob(7, b'{"a":1}')
        rows = [("1", "TX", piece(root_message(f9=item))),
                ("2", "RX", piece(root_message(f10=request), 1, 2, 1)),
                ("3", "RX", piece(root_message(f10=request), 2, 2, 1)),
                ("4", "TX", piece(root_message(f11=b"")))]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "s01.frames.csv"
            path.write_text("seq,dir,len,hex\n" + "".join(
                f"{seq},{direction},{len(body)},{body.hex()}\n" for seq, direction, body in rows))
            messages = d.messages_from_csv(path)
            bad = Path(tmp) / "bad.csv"
            bad.write_text("seq,dir,len,hex\n1,SIDEWAYS,1,00\n")
            self.assertRaises(d.TraceError, d.messages_from_csv, bad)
        self.assertEqual([(m.seq, m.direction, m.kind) for m in messages],
                         [(1, "TX", "set_data_item"), (2, "RX", "rpc"), (4, "TX", "heartbeat")])
        self.assertEqual(d.rpc(messages[1])["path"], b"/path")
        self.assertEqual(d.data_item(messages[0])["path"], "peers")

    def test_split_uri(self):
        self.assertEqual(d.split_uri("wear://abc/a/b"), ("abc", "a/b"))
        self.assertEqual(d.split_uri("wear://abc"), ("abc", ""))
        self.assertEqual(d.split_uri("/a/b"), ("", "/a/b"))


class CliTest(unittest.TestCase):
    def test_json_and_text(self):
        item = blob(2, b"wear://deadbeef/peers") + blob(4, b"{}")
        body = piece(root_message(f9=item))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "s01.frames.csv"
            path.write_text(f"seq,dir,len,hex\n1,TX,{len(body)},{body.hex()}\n")
            self.assertEqual(d.main(["--csv", str(path)]), 0)
            self.assertEqual(d.main(["--csv", str(path), "--payload"]), 0)
            self.assertEqual(d.main(["--csv", str(path), "--path", "nope"]), 0)
            self.assertEqual(d.main(["--csv", str(path), "--json"]), 0)
        self.assertEqual(d.main(["--csv", "/nonexistent/x.csv"]), 2)


class DataBundleTest(unittest.TestCase):
    """Google's DataBundle: the DataMap of a data item, and the notification items built on it."""

    # SetDataItem.data bodies from the stock capture of 2026-11-27 (the S21's dynamic_ringer/enabled, the
    # watch's bridge_mode, NotificationTimeTracker and c_alarm/noti_map items).
    GOLD = {
        "0a110a07656e61626c65641206080812024000": {"enabled": False},
        "0a150a0b6272696467655f6d6f64651206080612023001": {"bridge_mode": 1},
        "0a200a166e6f74696669636174696f6e5f6672657175656e63791206080612023001"
        "0a100a0174120b0805120728ab88d9e9a134": {"notification_frequency": 1, "t": 1795786425387},
        "0a310a096e6f74695f64617461122408021220121e7b226e6f74695f6d6170223a7b223733626538666534223a747275657d7d":
            {"noti_data": '{"noti_map":{"73be8fe4":true}}'},
    }

    def test_golden_bodies(self):
        for body, want in self.GOLD.items():
            self.assertEqual(d.decode_data_bundle(bytes.fromhex(body)), want)

    def test_every_type(self):
        def typed(type_, value):
            return number(1, type_) + blob(2, value)  # TypedValue {1: type, 2: value}

        def entry(name, value):
            # The body of one Field {1: name, 2: TypedValue}; inside a Value it is wrapped again.
            return blob(1, name) + blob(2, value)

        def field(name, value):
            return blob(1, entry(name, typed(value[0], value[1])))

        def map_(pairs):
            return b"".join(blob(9, entry(name, typed(type_, raw))) for name, (type_, raw) in pairs)

        f64 = lambda bits: blob(3, bits.to_bytes(8, "little"))
        f32 = lambda value: blob(4, value.to_bytes(4, "little"))
        raw32 = lambda value: value.to_bytes(4, "little")
        body = (
            field(b"title", (2, blob(2, "Hi ü".encode())))
            + field(b"when", (5, number(5, (1 << 64) - 5)))
            + field(b"color", (6, number(6, (1 << 64) - 256)))
            + field(b"byte", (7, number(7, 200)))
            + field(b"on", (8, number(8, 1)))
            + field(b"blob", (1, blob(1, b"\x01\x02")))
            + field(b"ratio", (3, f64(0x3FF0000000000000)))
            + field(b"part", (4, f32(0x3F000000)))
            + field(b"inner", (9, map_([(b"k", (2, blob(2, b"v")))])))
            + field(b"actions", (10, blob(10, typed(9, map_([(b"title", (2, blob(2, b"Reply")))])))
                                 + blob(10, typed(14, b""))))
            + field(b"empty", (10, b""))
            + field(b"lines", (11, blob(11, b"a") + blob(11, b"b")))
            + field(b"vibrate", (12, number(12, 0) + number(12, 250)))
            + field(b"icon", (13, number(13, 2)))
            + field(b"nothing", (14, b""))
            + field(b"floats", (15, blob(15, raw32(0x3F000000) + raw32(0x40000000))))
        )
        self.assertEqual(d.decode_data_bundle(body), {
            "title": "Hi ü", "when": -5, "color": -256, "byte": 200, "on": True, "blob": b"\x01\x02",
            "ratio": 1.0, "part": 0.5, "inner": {"k": "v"}, "actions": [{"title": "Reply"}, None],
            "empty": [], "lines": ["a", "b"], "vibrate": [0, 250], "icon": {"asset": 2}, "nothing": None,
            "floats": [0.5, 2.0],
        })
        tree = d.bundle_tree({"actions": [{"title": "Reply"}]})
        self.assertEqual(tree.splitlines(), ["actions:", "  [0]", "    title: 'Reply'"])
        self.assertIsNone(d.decode_data_bundle(b"not a bundle"))
        self.assertIsNone(d.decode_data_bundle(b"\n\x02\x10\x00"))  # a protogen setting, not a DataMap

    def test_bridger_ref(self):
        ref = d.bridger_ref("/bridger/stream_item:23e5c93d:org.example:7:null_tag:0~7Corg.example~7C7~7Cnull~7C10123")
        self.assertEqual(ref, {"creator": "23e5c93d", "package": "org.example", "id": 7, "tag": None,
                               "key": "0|org.example|7|null|10123"})
        self.assertEqual(d.bridger_ref("/bridger/stream_item:n:p:3:a~20b~2Fc~7Ed~25e~3Af")["tag"], "a b/c~d%e:f")
        self.assertEqual(d.bridger_ref("/bridger/stream_item:n:p:3:t")["key"], None)
        self.assertIsNone(d.bridger_ref("/bridge_mode/bridge_mode/p"))
        self.assertIsNone(d.bridger_ref("/bridger/stream_item:n:p:x:null_tag"))

    def test_bridger_item_and_cli(self):
        payload = b"\n\x11\n\x07enabled\x12\x06\x08\x08\x12\x02@\x00"
        path = b"/bridger/stream_item:23e5c93d:org.example:7:null_tag:k"
        item = blob(2, b"wear://23e5c93d" + path) + blob(4, payload) + number(5, 3) + number(6, 0) + blob(7, b"23e5c93d")
        deleted = blob(2, b"wear://23e5c93d" + path.replace(b":", b"%3A")) + number(5, 4) + number(6, 1)
        other = blob(2, b"wear://23e5c93d/bridge_mode/bridge_mode/p") + blob(4, payload)
        rows = [("1", "TX", piece(root_message(f9=item))), ("2", "RX", piece(root_message(f9=deleted))),
                ("3", "TX", piece(root_message(f9=other)))]
        with tempfile.TemporaryDirectory() as tmp:
            csv = Path(tmp) / "s.frames.csv"
            csv.write_text("seq,dir,len,hex\n" + "".join(f"{a},{b},{len(c)},{c.hex()}\n" for a, b, c in rows))
            messages = d.messages_from_csv(csv)
        first = d.bridger_item(messages[0])
        self.assertEqual(first["package"], "org.example")
        self.assertEqual(first["key"], "k")
        self.assertEqual(first["seq"], 3)
        self.assertFalse(first["deleted"])
        self.assertEqual(first["fields"], {"enabled": False})
        self.assertEqual(d.bridger_item(messages[1])["fields"], {})
        self.assertIsNone(d.bridger_item(messages[2]))
        with tempfile.TemporaryDirectory() as tmp:
            csv = Path(tmp) / "s.frames.csv"
            csv.write_text(f"seq,dir,len,hex\n1,TX,{len(rows[0][2])},{rows[0][2].hex()}\n")
            out = sys.stdout
            sys.stdout = open(os.devnull, "w")
            try:
                self.assertEqual(d.main(["--csv", str(csv), "--payload", "--path", "bridger/"]), 0)
            finally:
                sys.stdout.close()
                sys.stdout = out


class ChannelTraceTest(unittest.TestCase):
    """The channel frames of the watch, from the session of 2026-11-29 17:56 (a private capture, not in Git)."""

    WATCH_OPEN = (
        "0afb018201f701080b1220636f6d2e73616d73756e672e616e64726f69642e776561722e736865616c74681a28396361"
        "353137306633383139313964666530343436666364616231386231396131343362333136332208323365356339336428"
        "003200420837336265386665344a8a011283010801113f281834a68e150c18012220636f6d2e73616d73756e672e616e"
        "64726f69642e776561722e736865616c74682a2839636135313730663338313931396466653034343666636461623138"
        "62313961313433623331363332262f73616d73756e675f6865616c74682f7765617261626c655f6d6573736167652f31"
        "3030313840013000380050006801121b6e464367626331676b6e715a67776b666f6b5f62686c39324368411801200128"
        "09"
    )
    PHONE_OPEN_ACK = (
        "0a7e82017b08111220636f6d2e73616d73756e672e616e64726f69642e776561722e736865616c74681a283963613531"
        "373066333831393139646665303434366663646162313862313961313433623331363322083733626538666534280032"
        "00420832336535633933644a0f120d0802113f281834a68e150c180068015000121b456146756c6d4e38314c6c636549"
        "533235457179306c376a61306718012001"
    )
    PHONE_DATA_ACK = (
        "0a820182017f08121220636f6d2e73616d73756e672e616e64726f69642e776561722e736865616c74681a2839636135"
        "313730663338313931396466653034343666636461623138623139613134336233313633220837336265386665342800"
        "3200420832336535633933644a1322110a0d093f281834a68e150c10001800100068015000121b47395f5249306c7143"
        "5963585752356c4666626b6e74436c52764918012001"
    )

    def messages(self):
        rows = [
            ("626", "RX", self.WATCH_OPEN), ("627", "TX", self.PHONE_OPEN_ACK),
            ("634", "TX", self.PHONE_DATA_ACK),
        ]
        with tempfile.NamedTemporaryFile("w", suffix=".csv", delete=False) as handle:
            handle.write("seq,dir,len,hex\n")
            for seq, direction, hexa in rows:
                handle.write(f"{seq},{direction},{len(hexa) // 2},{hexa}\n")
            name = handle.name
        return d.messages_from_csv(name)

    def test_open_and_its_answer(self):
        messages = self.messages()
        self.assertEqual(["channel", "channel", "channel"], [m.kind for m in messages])
        opened = d.channel(messages[0])
        self.assertEqual(11, opened["id"])
        self.assertEqual(0, opened["unknown5"])
        self.assertEqual("", d._text(opened["path"]))
        self.assertEqual(1, opened["priority"])
        self.assertEqual(0, opened["generation"])
        self.assertEqual("com.samsung.android.wear.shealth", d._text(opened["package"]))
        self.assertEqual("open", opened["control"]["type"])
        self.assertEqual("0c158ea63418283f", opened["control"]["channel"])
        self.assertTrue(opened["control"]["from_operator"])
        self.assertEqual("/samsung_health/wearable_message/10018", opened["control"]["path"])

        answer = d.channel(messages[1])
        self.assertEqual("open_ack", answer["control"]["type"])
        self.assertEqual("0c158ea63418283f", answer["control"]["channel"])
        self.assertFalse(answer["control"]["from_operator"])
        self.assertEqual(17, answer["id"])
        self.assertEqual(0, answer["generation"])
        self.assertEqual("", d._text(answer["path"]))
        line = d.describe(messages[1])
        self.assertIn("P->W channel       #17 gen=0 to=73be8fe4 open_ack id=0c158ea63418283f from=0 pkg=com.samsung.android.wear.shealth", line)
        self.assertIn("W->P channel       #11 gen=0 to=23e5c93d open id=0c158ea63418283f from=1 path=/samsung_health/wearable_message/10018 pkg=com.samsung.android.wear.shealth", d.describe(messages[0]))

        # A data packet of 64000 bytes travels as six pieces, so it is not among the single frames here.
        ack = d.channel(messages[2])
        self.assertEqual({"channel": "0c158ea63418283f", "from_operator": False, "request": 0, "final": False}, ack["ack"])
        self.assertIn("ack id=0c158ea63418283f req=0 from=0 final=0", d.describe(messages[2]))
        self.assertIn("'control'", str(d.to_jsonable(messages[0])))

    def test_fixed64_and_types(self):
        self.assertEqual("0102030405060708", d._fixed64(bytes.fromhex("0807060504030201")))
        self.assertIsNone(d._fixed64(b"short"))
        self.assertIsNone(d._fixed64(5))
        self.assertEqual("close", d.CHANNEL_CONTROL_TYPES.get(3, "close"))
        self.assertEqual("open_ack", d.CHANNEL_CONTROL_TYPES[2])


if __name__ == "__main__":

    unittest.main()
