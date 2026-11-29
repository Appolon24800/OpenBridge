#!/usr/bin/env python3
"""Recover .proto schemas from jadx output of protobuf-nano classes that carry an encoded schema.

Google builds ship a nano runtime whose generated messages register a compact schema string plus an
Object[] of names (``new UL(cls, "\\u0001\\u0002...", new Object[]{...})``). The runtime decodes the string as
a sequence of variable-length ints (13 bits per char, chars >= 55296 continue). After the header, each
field is ``number, type[, classIndex]``; the class index is present when the type is >= 51.

This module reads the jadx .java of one message class and returns its fields with the Java field the
runtime maps them to (names resolved through the Object[] and the class's private field declarations).
The type codes are mapped empirically (see TYPE_NAMES); unknown codes keep their number.

Stdlib only.  CLI:  python3 nano_schema.py <jadx sources dir> <Class> [<Class> ...]
                 python3 nano_schema.py <jadx sources dir> --reach <RootClass>   (transitive closure)
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

# Type codes seen in the Watch6 plugin SDK (com.google.android.gms.internal.wear_companion), mapped from
# the Java field types of the classes that use them. Unlisted codes are printed as their number.
TYPE_NAMES = {
    48: "string", 50: "string?", 33: "message", 6: "scalar6", 27: "repeated_message",
}


def read_ints(text: str):
    """Decode the escaped Java string literal body into the runtime's int sequence."""
    out, i, n = [], 0, len(text)
    while i < n:
        ch = text[i]
        if ch == "\\":
            m = re.match(r"\\u([0-9a-fA-F]{4})", text[i:])
            if not m:
                raise ValueError(f"unsupported escape at {i}: {text[i:i+8]!r}")
            val = int(m.group(1), 16)
            i += 6
        elif ch == "\\" and text[i + 1] in "nt":
            val = {"n": 10, "t": 9}[text[i + 1]]
            i += 2
        else:
            val = ord(ch)
            i += 1
        if val < 55296:
            out.append(val)
        else:
            acc, shift = val & 8191, 13
            while True:
                m = re.match(r"\\u([0-9a-fA-F]{4})", text[i:]) if text[i] == "\\" else None
                v = int(m.group(1), 16) if m else ord(text[i])
                i += 6 if m else 1
                acc |= (v & 8191) << shift if v >= 55296 else 0
                if v < 55296:
                    out.append(acc | (v << shift))
                    break
                shift += 13
    return out


def parse_schema(ints):
    """ints -> list of (number, type, class_index or None)."""
    pos = 0
    version = ints[pos]; pos += 1
    count = ints[pos]; pos += 1
    if count == 0:
        return []
    header = ints[pos:pos + 8]
    pos += 8
    fields = []
    for _ in range(count):
        number = ints[pos]; type_ = ints[pos + 1]; pos += 2
        index = None
        if type_ >= 51:
            index = ints[pos]; pos += 1
        fields.append((number, type_, index))
    return fields


def java_fields(src: str):
    """name -> java type of the private instance fields (excluding the static/schema machinery)."""
    out = {}
    for m in re.finditer(r"^\s+private (?:final )?([A-Za-z0-9_<>\.\[\], ]+?) (zz[a-z0-9]+)(?: = [^;]+)?;", src, re.M):
        out[m.group(2)] = m.group(1).strip()
    return out


def message_info(src: str):
    m = re.search(r'new UL\(\s*\w+,\s*("(?:[^"\\]|\\.)*")\s*,\s*new Object\[\]\{([^}]*)\}\s*\)', src, re.S)
    if not m:
        return None
    names = [x.strip() for x in m.group(2).split(",") if x.strip()]
    return m.group(1)[1:-1], names


def schema_of(src: str):
    info = message_info(src)
    if not info:
        return None
    text, names = info
    fields = parse_schema(read_ints(text))
    jfields = java_fields(src)
    result = []
    for number, type_, index in fields:
        name = names[index + 1] if index is not None and index + 1 < len(names) else None
        jtype = jfields.get(name) if name else None
        result.append({"number": number, "type": type_, "kind": TYPE_NAMES.get(type_, f"type{type_}"),
                       "index": index, "name": name, "java": jtype})
    return result


def main(argv):
    if len(argv) < 3:
        print(__doc__)
        return 2
    root = Path(argv[1])
    todo = argv[2:]
    if todo[0] == "--reach":
        seen, order = set(), []
        queue = [todo[1]]
        while queue:
            cls = queue.pop(0)
            if cls in seen:
                continue
            seen.add(cls)
            path = next(root.rglob(f"{cls}.java"), None)
            if not path:
                continue
            src = path.read_text()
            fields = schema_of(src)
            if fields is None:
                continue
            order.append((cls, fields))
            for f in fields:
                if f["java"] and f["java"] not in ("int", "long", "boolean", "String", "float", "double"):
                    for ref in re.findall(r"[A-Z][A-Za-z0-9]+", f["java"]):
                        if ref not in ("List", "Map"):
                            queue.append(ref)
        for cls, fields in order:
            print(f"message {cls} {{")
            for f in fields:
                print(f"  {f['number']}: {f['kind']:<17} {f['java'] or '?':<22} {f['name']}")
            print("}")
        return 0
    for cls in todo:
        path = next(root.rglob(f"{cls}.java"), None)
        if not path:
            print(f"{cls}: not found"); continue
        fields = schema_of(path.read_text())
        print(f"message {cls} {{")
        for f in fields or []:
            print(f"  {f['number']}: {f['kind']:<17} {f['java'] or '?':<22} {f['name']}")
        print("}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
