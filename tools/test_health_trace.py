"""Self-tests for health_trace.py. Run: python3 -m unittest tools/test_health_trace.py

A capture is written the way OpenBridge's HealthCaptureLog writes it, from messages built the way
the watch's Samsung Health builds them (gmf for the envelope, nwf.k for the body).
"""

import base64
import gzip
import io
import json
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import health_trace as h  # noqa: E402

WATCH = "73be8fe4"
PHONE = "23e5c93d"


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


def data_bundle_string(key: str, value: str) -> bytes:
    """A DataBundle with one string field: Field{name, TypedValue{STRING, Value{valueString}}}."""
    value_message = blob(2, value.encode())
    typed = varint(1 << 3 | 0) + varint(2) + blob(2, value_message)
    field = blob(1, key.encode()) + blob(2, typed)
    return blob(1, field)


def data_bundle_asset_flag() -> bytes:
    """A DataBundle with one true boolean field `is_support_data_asset_key` (Type BOOLEAN is 8)."""
    value_message = varint(8 << 3 | 0) + varint(1)
    typed = varint(1 << 3 | 0) + varint(8) + blob(2, value_message)
    return blob(1, blob(1, h.ASSET_FLAG_KEY.encode()) + blob(2, typed))


def compressed(text: str) -> str:
    return base64.b64encode(gzip.compress(text.encode())).decode()


def envelope(message, type_, seq, body, sender="wearable", source=WATCH):
    return json.dumps(
        {
            "message": message,
            "sender": sender,
            "receiver": "shealth",
            "version": 5.03,
            "sequence_num": seq,
            "type": type_,
            "source_node": source,
            "destination_node": "com.sec.android.app.shealth",
            "body": body,
        }
    )


class FakeClock:
    def __init__(self):
        self.now = 1_795_000_000_000

    def __call__(self):
        self.now += 1000
        return self.now


def write_capture(path: Path) -> None:
    """Four lines: a capability request, the phone's answer, a message with a compressed body, a data item."""
    rows = [
        ("in", "message", WATCH, h.CAPABILITY_PATH, json.dumps({"capability_type": "com.samsung.shealth.REQUEST_CAPABILITY", "model_number": "SM-R960", "protocol_version": 4.51}).encode()),
        ("out", "message", PHONE, h.CAPABILITY_PATH, json.dumps({"capability_type": "com.samsung.shealth.RESPONSE_CAPABILITY", "protocol_version": 4.51}).encode()),
        ("in", "message", WATCH, h.MESSAGE_PATH, envelope("REQUEST", "com.samsung.shealth.tracker.heart_rate", 7, compressed('[{"data_type": "com.samsung.shealth.tracker.heart_rate", "heart_rate": {"min": 60, "max": 100}}, {"data_type": "com.samsung.shealth.tracker.heart_rate", "heart_rate": {"min": 62, "max": 95}}]')).encode()),
        ("in", "data_item", WATCH, h.MESSAGE_PATH, data_bundle_string(h.PAYLOAD_KEY, envelope("NOTIFY", "com.samsung.shealth.sleep", 8, '{"data_type": "com.samsung.shealth.sleep", "score": 80}'))),
    ]
    with open(path, "w", encoding="utf-8") as handle:
        for direction, carrier, node, path_, data in rows:
            handle.write(json.dumps({"time": 1, "direction": direction, "carrier": carrier, "node": node, "path": path_, "bytes": base64.b64encode(data).decode()}) + "\n")


class HealthTraceTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.path = Path(self.tmp.name) / "health-20261129-170000.jsonl"
        write_capture(self.path)
        self.exchanges = h.read_capture(self.path)

    def tearDown(self):
        self.tmp.cleanup()

    def test_reads_every_line_in_order(self):
        self.assertEqual(["in", "out", "in", "in"], [e.direction for e in self.exchanges])
        self.assertEqual(["message", "message", "message", "data_item"], [e.carrier for e in self.exchanges])
        self.assertEqual(WATCH, self.exchanges[0].node)
        self.assertEqual(PHONE, self.exchanges[1].node)
        self.assertEqual(h.CAPABILITY_PATH, self.exchanges[0].path)

    def test_a_line_that_is_not_complete_is_skipped(self):
        with open(self.path, "a", encoding="utf-8") as handle:
            handle.write("{broken\n")
            handle.write(json.dumps({"time": 1, "direction": "in"}) + "\n")
            handle.write("\n")
        self.assertEqual(4, len(h.read_capture(self.path)))
        with self.assertRaises(FileNotFoundError):
            h.read_capture(Path(self.tmp.name) / "missing.jsonl")

    def test_the_capability_of_each_side(self):
        self.assertIn("capability REQUEST_CAPABILITY SM-R960 protocol 4.51", h.describe(self.exchanges[0]))
        self.assertIn("P->W message 23e5c93d /samsung_health/capability", h.describe(self.exchanges[1]))
        self.assertIn("capability RESPONSE", h.describe(self.exchanges[1]))
        self.assertIn("W->P", h.describe(self.exchanges[0]))

    def test_a_compressed_body_is_inflated_and_counted(self):
        env = h.envelope(self.exchanges[2])
        self.assertEqual("REQUEST", env["message"])
        self.assertEqual(7, env["sequence_num"])
        body = h.body_json(env)
        self.assertEqual(2, len(body))
        self.assertEqual(60, body[0]["heart_rate"]["min"])
        line = h.describe(self.exchanges[2])
        self.assertIn("REQUEST type com.samsung.shealth.tracker.heart_rate seq 7 from wearable via 73be8fe4, body 2 rows", line)

    def test_the_payload_of_a_data_item(self):
        env = h.envelope(self.exchanges[3])
        self.assertEqual("NOTIFY", env["message"])
        self.assertEqual("com.samsung.shealth.sleep", env["type"])
        self.assertEqual({"data_type": "com.samsung.shealth.sleep", "score": 80}, h.body_json(env))
        self.assertIn("NOTIFY type com.samsung.shealth.sleep seq 8", h.describe(self.exchanges[3]))

    def test_an_item_with_an_asset_carries_no_text(self):
        exchange = h.Exchange(1, "in", "data_item", WATCH, h.MESSAGE_PATH, data_bundle_asset_flag())
        self.assertIsNone(h.payload(exchange))
        self.assertIsNone(h.envelope(exchange))
        self.assertIn("(no text payload)", h.describe(exchange))

    def test_something_that_is_not_a_message(self):
        plain = h.Exchange(1, "in", "message", WATCH, h.MESSAGE_PATH, b"hello")
        self.assertEqual("hello", h.payload(plain))
        self.assertIsNone(h.envelope(plain))
        self.assertIn("(not a JSON message: 'hello')", h.describe(plain))
        array = h.Exchange(1, "in", "message", WATCH, h.MESSAGE_PATH, b"[1, 2]")
        self.assertIsNone(h.envelope(array))
        not_capability = h.Exchange(1, "in", "message", WATCH, h.CAPABILITY_PATH, b"[]")
        self.assertIn("(not a capability JSON)", h.describe(not_capability))
        plain_body = h.Exchange(1, "in", "message", WATCH, h.MESSAGE_PATH, envelope("ERROR", "x", 1, "not json").encode())
        self.assertEqual("not json", h.body_json(h.envelope(plain_body)))
        self.assertIn("body str", h.describe(plain_body))

    def test_base64_that_is_not_gzip_stays(self):
        text = base64.b64encode(b"hello").decode()
        self.assertEqual(text, h.inflate(text))
        self.assertEqual("%%%", h.inflate("%%%"))
        self.assertEqual("", h.inflate(""))

    def test_the_summary_counts_kinds_types_and_rows(self):
        summary = h.summarize(self.exchanges)
        self.assertEqual({"in": 3, "out": 1}, summary["direction"])
        self.assertEqual({"message": 3, "data_item": 1}, summary["carrier"])
        self.assertEqual({"capability": 2, "REQUEST": 1, "NOTIFY": 1}, summary["kinds"])
        self.assertEqual({"com.samsung.shealth.tracker.heart_rate": 1, "com.samsung.shealth.sleep": 1}, summary["types"])
        self.assertEqual({"com.samsung.shealth.tracker.heart_rate": 2}, summary["rows"])
        self.assertEqual(0, summary["unreadable"])

    def test_the_cli_prints_a_summary_then_the_lines(self):
        out = io.StringIO()
        with redirect_stdout(out):
            code = h.main([str(self.path)])
        text = out.getvalue()
        self.assertEqual(0, code)
        self.assertTrue(text.startswith("4 exchanges: {'in': 3, 'out': 1} on {'message': 3, 'data_item': 1}"), text)
        self.assertEqual(1, text.count(" capability REQUEST_CAPABILITY "))
        self.assertIn("P->W message 23e5c93d /samsung_health/capability", text)
        self.assertNotIn('"min"', text)

    def test_a_channel_a_capability_item_and_the_blobs(self):
        blob = base64.b64encode(gzip.compress(b'[{"start_time": 1, "heart_rate": 70}]')).decode()
        channel = h.Exchange(1, "in", "channel", WATCH, "/samsung_health/wearable_message/10001", envelope("REQUEST", "com.samsung.shealth.tracker.heart_rate", 10001, '[{"message_info":[{"action":"SYNC_DATA"}]},{"com.samsung.shealth.tracker.heart_rate":[{"datauuid":"a","binning_data":"%s"}]}]' % blob).encode())
        self.assertIn("via 73be8fe4, body 2 rows", h.describe(channel))
        self.assertIn("W->P channel 73be8fe4 /samsung_health/wearable_message/10001", h.describe(channel))
        self.assertEqual({"capability": 2, "REQUEST": 2, "NOTIFY": 1}, h.summarize(self.exchanges + [channel])["kinds"])

        self.assertEqual({"message": 3, "data_item": 1, "channel": 1}, h.summarize(self.exchanges + [channel])["carrier"])

        body = h.body_json(h.envelope(channel))
        rows = h.inflate_blobs(body)
        self.assertEqual([{"start_time": 1, "heart_rate": 70}], rows[1]["com.samsung.shealth.tracker.heart_rate"][0]["binning_data"])
        self.assertEqual("plain text", h.inflate_blobs("plain text"))
        self.assertEqual("H4sI", h.inflate_blobs("H4sI"))
        self.assertEqual([1, "x"], h.inflate_blobs([1, "x"]))

        item = h.Exchange(1, "out", "data_item", PHONE, "/samsung_health/capability/mobile_to_wearable", data_bundle_string(h.PAYLOAD_KEY, json.dumps({"capability_type": "com.samsung.shealth.RESPONSE_CAPABILITY"})))
        self.assertIn("capability RESPONSE", h.describe(item))
        self.assertEqual(1, h.summarize([item])["kinds"]["capability"])

    def test_the_summary_names_what_it_could_not_read(self):
        asset = h.Exchange(1, "in", "data_item", WATCH, h.MESSAGE_PATH, data_bundle_asset_flag())
        summary = h.summarize([asset])
        self.assertEqual(1, summary["unreadable"])
        out = io.StringIO()
        with redirect_stdout(out):
            h.print_summary([asset])
        self.assertIn("1 exchange(s) carry no readable message", out.getvalue())

    def test_the_cli_selects_and_prints_bodies(self):
        out = io.StringIO()
        with redirect_stdout(out):
            code = h.main([str(self.path), "--type", "com.samsung.shealth.tracker.heart_rate", "--body", "--limit", "60"])
        text = out.getvalue()
        self.assertEqual(0, code)
        self.assertIn('"data_type": "com.samsung.shealth.tracker.heart_rate"', text)
        self.assertIn("... (", text)
        self.assertIn("1 of 4 exchanges selected.", text)
        self.assertNotIn("NOTIFY type", text.split("\n\n", 1)[1])

        out = io.StringIO()
        with redirect_stdout(out):
            h.main([str(self.path), "--kind", "NOTIFY"])
        self.assertEqual(1, out.getvalue().count("NOTIFY type"))
        self.assertIn("1 of 4 exchanges selected.", out.getvalue())

        missing = Path(self.tmp.name) / "empty.jsonl"
        missing.write_text("", encoding="utf-8")
        out = io.StringIO()
        with redirect_stdout(out):
            code = h.main([str(missing)])
        self.assertEqual(1, code)


if __name__ == "__main__":
    unittest.main()
