#!/usr/bin/env python3
"""Recover .proto schemas from jadx output of protobuf-nano classes that carry an encoded schema string.

Google builds ship a nano runtime whose generated messages register a compact schema string plus an
Object[] of names (``new UL(cls, "\\u0001\\u0002...", new Object[]{...})``). The runtime of the Watch6
plugin (``com.google.android.gms.internal.wear_companion.NL``) decodes the string as a sequence of
variable-length ints, 13 bits per char, a char >= 0xD800 continues (``NL.y()``, NL.java:139-657).

Layout of the int sequence:

  [0]    syntax flags. Bit 0 set: every singular field has a has-bit and every enum a validator object
         (proto2). Bit 2 set: a third mode with closed enums and has-bits. Neither: proto3.
  [1]    field count. 0 means the sequence ends here.
  [2..9] header: oneof count, has-bit int count, min field number, max field number, field count,
         map field count, repeated field count, count of fields with type-word bit 10.
  then per field: number, type word, then the has-bit index when the type is <= 17 and bit 12 is set,
         then the oneof index when the type is >= 51.

  type word: type = word & 255. Bit 8 (256) required, bit 9 (512) UTF-8 check, bit 10 (1024) presence
         check, bit 11 (2048) closed enum (a validator object follows in Object[]), bit 12 (4096) a
         has-bit index follows.

  type codes (the parser switch ``NL.d()``, NL.java:7190-7867):
         0..17 singular: double, float, int64, uint64, int32, fixed64, fixed32, bool, string, message,
             bytes, uint32, enum, sfixed32, sfixed64, sint32, sint64, group
         18..34 repeated of 0..16 (unpacked), 35..48 packed of double, float, int64, uint64, int32,
             fixed64, fixed32, bool, uint32, enum, sfixed32, sfixed64, sint32, sint64
         49 repeated group, 50 map, 51..68 the same as 0..17 inside a oneof

  Object[] layout: one pair per oneof (value field name, case field name), one name per has-bit int,
         then per field in order: the field name, plus the element class for a repeated message or
         group, the entry class for a map (and one more object when bit 11 is set), the validator for a
         closed enum, the message class for a oneof message or group, the validator for a closed oneof
         enum.

A map field names an entry holder, an abstract class with
``public static final HL a = new HL(zzjng.<key type>, "", zzjng.<value type>, <Class>.<default>())``.

This module reads the jadx .java of the message classes and returns their fields with the Java field
the runtime maps them to. ``decode`` reads a payload with the recovered schemas, so a capture can be
printed with field numbers, wire types and Java names. ``--cross`` takes a second jadx tree that holds
the same protos (the watch's media app keeps the original field names), matches messages by structure
and prints those names as comments (``<dir>:<package>`` also loads the tree's ``com.google.protobuf``).

Stdlib only.

CLI:
  python3 nano_schema.py <jadx sources dir> <Class> [<Class> ...]          print .proto for these classes
  python3 nano_schema.py <dir> --reach <RootClass> [--json] [--cross <other dir>[:<package>]]
  python3 nano_schema.py <dir> --decode <RootClass> (--hex <hex> | --stdin) [--json]
  python3 nano_schema.py --selftest [<dir>]                                 self-test, deeper with a jadx tree

Module API:
  read_ints(text) -> list[int]                the runtime's int sequence of a schema literal body
  parse_schema(ints, names) -> (fields, header)
  Schemas(root).schema(name) -> (fields, header)
  Schemas(root).closure([names]) -> [class names]
  decode(schemas, root_class, data) -> [{number, wire, type, name, kind, value}]
  format_decode(items) / format_proto(schemas, names, cross) -> str
"""

from __future__ import annotations

import json
import re
import struct
import sys
from pathlib import Path

__all__ = [
    "SchemaError", "TYPES", "WIRE_TYPES", "ZZJNG", "TYPE_BITS", "Field", "Schemas", "read_ints",
    "java_unescape", "parse_schema", "message_info", "decode", "format_decode", "format_proto",
    "signature", "selftest", "main",
]

# Schema type code -> protobuf type name for the singular codes 0..17 (NL.java:7191-7389).
TYPES = {
    0: "double", 1: "float", 2: "int64", 3: "uint64", 4: "int32", 5: "fixed64", 6: "fixed32", 7: "bool",
    8: "string", 9: "message", 10: "bytes", 11: "uint32", 12: "enum", 13: "sfixed32", 14: "sfixed64",
    15: "sint32", 16: "sint64", 17: "group",
}
# Packed codes 35..48 (NL.java:7524-7647).
PACKED_BASE = [0, 1, 2, 3, 4, 5, 6, 7, 11, 12, 13, 14, 15, 16]
WIRE_TYPES = {
    "double": 1, "float": 5, "int64": 0, "uint64": 0, "int32": 0, "fixed64": 1, "fixed32": 5, "bool": 0,
    "string": 2, "message": 2, "bytes": 2, "uint32": 0, "enum": 0, "sfixed32": 5, "sfixed64": 1,
    "sint32": 0, "sint64": 0, "group": 3,
}
# zzjng constants -> FieldType (zzjng.java:38-75).
ZZJNG = dict(zip(
    ["zza", "zzb", "zzc", "zzd", "zze", "zzf", "zzg", "zzh", "zzi", "zzj", "zzk", "zzl", "zzm", "zzn",
     "zzo", "zzp", "zzq", "zzr"],
    ["double", "float", "int64", "uint64", "int32", "fixed64", "fixed32", "bool", "string", "group",
     "message", "bytes", "uint32", "enum", "sfixed32", "sfixed64", "sint32", "sint64"],
))
TYPE_BITS = {256: "required", 512: "utf8-check", 1024: "presence-check", 2048: "closed-enum"}

# ``new UL(cls, "<schema>", new Object[]{...})``; other builds name the holder class differently (the
# watch's media app uses ``new C0883l0(DEFAULT_INSTANCE, ...)``), so the class name is not matched.
INFO_RE = re.compile(r'new \w+\(\s*[\w.]+,\s*("(?:[^"\\]|\\.)*")\s*,\s*new Object\[\]\{(.*?)\}\s*\)', re.S)
# A map entry holder: ``public static final HL a = new HL(zzjng.zzi, "", zzjng.zzl, zzjhy.zzb)``. The
# first arguments after the optional empty label name the FieldType constants of the tree's runtime
# (the watch's runtime passes three arguments).
ENTRY_RE = re.compile(
    r'public static final [\w.]+ \w+ = new [\w.]+\(\s*[\w.]+\.(\w+)\s*,\s*(?:"[^"]*"\s*,)?\s*[\w.]+\.(\w+)\s*,\s*([\w.]+?)(?:\(\))?\s*\);')
# The FieldType enum of a runtime: ``zzjng zzjngVar = new zzjng("DOUBLE", 0, ...)`` then ``zza = zzjngVar``.
FIELDTYPE_NEW_RE = re.compile(r'(\w+) (\w+) = new \w+\("([A-Z_0-9]+)", (\d+),')
FIELDTYPE_ASSIGN_RE = re.compile(r"^\s+(?:public static final )?(?:[\w.<>\[\]]+ )?(\w+) = (\w+);", re.M)
FIELD_RE = re.compile(r"^\s+private (?:final )?([\w.<>\[\], ]+?) (\w+)(?: = [^;]+)?;", re.M)
CLASS_RE = re.compile(r"^public (?:final |abstract )?class (\w+)", re.M)
ESCAPE_RE = re.compile(r"\\(u[0-9a-fA-F]{4}|[0-7]{1,3}|.)")
SIMPLE_ESCAPES = {"n": "\n", "t": "\t", "r": "\r", "b": "\b", "f": "\f", '"': '"', "'": "'", "\\": "\\"}


class SchemaError(ValueError):
    """The schema string, the Object[] or the Java fields do not fit together."""


def java_unescape(body: str) -> str:
    """Decode the body of a Java string literal as jadx prints it."""
    def repl(m):
        e = m.group(1)
        if e[0] == "u":
            return chr(int(e[1:], 16))
        if e[0] in "01234567":
            return chr(int(e, 8))
        return SIMPLE_ESCAPES.get(e, e)
    return ESCAPE_RE.sub(repl, body)


def read_ints(text: str) -> list[int]:
    """Decode a Java string literal body (escaped) into the runtime's int sequence."""
    s = java_unescape(text)
    out, i, n = [], 0, len(s)
    while i < n:
        c = ord(s[i])
        i += 1
        if c < 0xD800:
            out.append(c)
            continue
        acc, shift = c & 0x1FFF, 13
        while True:
            if i >= n:
                raise SchemaError("truncated varint in schema string")
            c = ord(s[i])
            i += 1
            if c < 0xD800:
                out.append(acc | (c << shift))
                break
            acc |= (c & 0x1FFF) << shift
            shift += 13
    return out


def split_objects(body: str) -> list[str]:
    """Split the elements of ``new Object[]{...}`` at top-level commas."""
    items, cur, depth = [], "", 0
    for ch in body:
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth -= 1
        if ch == "," and depth == 0:
            items.append(cur.strip())
            cur = ""
        else:
            cur += ch
    if cur.strip():
        items.append(cur.strip())
    return [x for x in items if x]


def message_info(src: str):
    """(unescaped schema text, Object[] elements) of one jadx .java, or None."""
    m = INFO_RE.search(src)
    if not m:
        return None
    return java_unescape(m.group(1)[1:-1]), split_objects(m.group(2))


def _str(v):
    return v[1:-1] if len(v) >= 2 and v[0] == v[-1] == '"' else v


def _cls(v):
    return v[:-6] if v.endswith(".class") else v


class Field:
    __slots__ = ("number", "code", "flags", "java_type", "name", "hasbit", "oneof", "oneof_case",
                 "element", "entry", "validator")

    def __init__(self, number, code, flags=0):
        self.number, self.code, self.flags = number, code, flags
        self.java_type = self.name = self.element = self.entry = self.validator = None
        self.hasbit = self.oneof = self.oneof_case = None

    @property
    def base(self):
        """Type code without the repeated, packed or oneof offset; None for a map."""
        if self.code <= 17:
            return self.code
        if self.code <= 34:
            return self.code - 18
        if self.code <= 48:
            return PACKED_BASE[self.code - 35]
        if self.code == 50:
            return None
        return self.code - 51

    @property
    def kind(self):
        if self.code <= 17:
            return "singular"
        if self.code == 49 or 18 <= self.code <= 34:
            return "repeated"
        if 35 <= self.code <= 48:
            return "packed"
        if self.code == 50:
            return "map"
        return "oneof"

    @property
    def proto_type(self):
        if self.code == 50:
            return "map"
        return TYPES.get(self.base, f"type{self.base}")

    @property
    def message_class(self):
        """The nested message class of a message, group or repeated-message field, if known."""
        if self.kind == "map" or self.base not in (9, 17):
            return None
        name = self.element or (self.java_type if self.kind == "singular" else None)
        return name.rsplit(".", 1)[-1] if name else None

    def to_dict(self):
        d = {"number": self.number, "code": self.code, "kind": self.kind, "type": self.proto_type,
             "name": self.name}
        for k in ("java_type", "element", "entry", "validator", "oneof", "oneof_case"):
            v = getattr(self, k)
            if v is not None:
                d[k] = v
        if self.hasbit is not None:
            d["hasbit"] = self.hasbit
        fl = [n for b, n in TYPE_BITS.items() if self.flags & b]
        if fl:
            d["flags"] = fl
        return d


def parse_schema(ints, names) -> tuple[list[Field], dict]:
    """Int sequence and Object[] elements -> (fields, header). Raises SchemaError when they do not fit."""
    if not ints:
        raise SchemaError("empty schema string")
    syntax = ints[0]
    if len(ints) < 2:
        raise SchemaError("schema without a field count")
    count = ints[1]
    header = {"syntax": syntax, "count": count}
    pos = 2
    if count == 0:
        if pos != len(ints):
            raise SchemaError(f"{len(ints) - pos} ints after a zero field count")
        return [], header
    if len(ints) < pos + 8:
        raise SchemaError("schema shorter than its header")
    h = ints[pos:pos + 8]
    pos += 8
    header.update(zip(["oneofs", "hasbit_ints", "min_number", "max_number", "fields", "maps", "repeated",
                       "checked"], h))
    if h[4] != count:
        raise SchemaError(f"field count {count} but header says {h[4]}")
    obj = 2 * h[0] + h[1]
    if obj > len(names):
        raise SchemaError("Object[] shorter than its oneofs and has-bit ints")
    proto2 = bool(syntax & 1)
    fields = []
    for _ in range(count):
        if pos + 2 > len(ints):
            raise SchemaError("schema ends inside a field")
        number, word = ints[pos], ints[pos + 1]
        pos += 2
        code = word & 255
        f = Field(number, code, word & ~255)
        if code <= 17 and word & 4096:
            if pos >= len(ints):
                raise SchemaError("schema ends at a has-bit index")
            f.hasbit = ints[pos]
            pos += 1
        if code >= 51:
            if pos >= len(ints):
                raise SchemaError("schema ends at a oneof index")
            f.oneof = ints[pos]
            pos += 1
        base = f.base
        if code >= 51:
            if obj + (1 if base in (9, 17) else 0) + (1 if base == 12 and (proto2 or word & 2048) else 0) > len(names):
                raise SchemaError("oneof class objects overflow the Object[]")
            if base in (9, 17):
                f.element = _cls(names[obj]); obj += 1
            if base == 12 and (proto2 or word & 2048):
                f.validator = names[obj]; obj += 1
            if 2 * f.oneof + 1 >= len(names):
                raise SchemaError("oneof index outside the Object[]")
            f.name = _str(names[2 * f.oneof])
            f.oneof_case = _str(names[2 * f.oneof + 1])
        else:
            extra = (1 if code in (27, 49) else 0) + (1 if code == 50 else 0) + (1 if code == 50 and word & 2048 else 0) \
                + (1 if code in (12, 30, 44) and (proto2 or word & 2048) else 0)
            if obj + 1 + extra > len(names):
                raise SchemaError("field names overflow the Object[]")
            f.name = _str(names[obj]); obj += 1
            if code in (27, 49):
                f.element = _cls(names[obj]); obj += 1
            elif code == 50:
                f.entry = names[obj]; obj += 1
                if word & 2048:
                    obj += 1
            if code in (12, 30, 44) and (proto2 or word & 2048):
                f.validator = names[obj]; obj += 1
        fields.append(f)
    if pos != len(ints):
        raise SchemaError(f"{len(ints) - pos} ints left after the last field")
    if obj != len(names):
        raise SchemaError(f"{len(names) - obj} Object[] elements unused")
    return fields, header


class Schemas:
    """Message schemas and map entry holders of one jadx sources tree, keyed by class name."""

    def __init__(self, root, literal=None, package=None):
        """``root`` is a jadx sources directory. ``package`` keeps only the classes of that Java package,
        which is needed for trees that reuse short class names across packages."""
        self.root = Path(root) if root is not None else None
        self.by_name = {}       # class -> (ints or None, names or entry spec, source text)
        self.by_ints = {}
        self.sources = {}
        self._cache = {}
        self.field_types = {}  # FieldType constant (static field) -> protobuf type name
        if literal:
            for name, (text, names) in literal.items():
                self._add(name, read_ints(text), names, "")
        elif self.root is not None:
            if not self.root.is_dir():
                raise SchemaError(f"{self.root} is not a directory")
            pkg_re = re.compile(r"^package " + re.escape(package) + r";", re.M) if package else None
            for p in sorted(self.root.rglob("*.java")):
                try:
                    src = p.read_text(errors="replace")
                except OSError:
                    continue
                if pkg_re is not None and not pkg_re.search(src):
                    continue
                if '("MESSAGE", 10,' in src and '("BYTES", 11,' in src:
                    locals_ = {v: t for _t, v, t, _n in FIELDTYPE_NEW_RE.findall(src)}
                    self.field_types.update({f: ("bool" if locals_[v] == "BOOL" else locals_[v].lower())
                                             for f, v in FIELDTYPE_ASSIGN_RE.findall(src) if v in locals_})
                m = CLASS_RE.search(src)
                if not m:
                    continue
                info = message_info(src)
                if info:
                    self._add(m.group(1), read_ints(info[0]), info[1], src, p)
                    continue
                e = ENTRY_RE.search(src)
                if e:
                    self.by_name[m.group(1)] = (None, e.groups(), src)
                    self.sources[m.group(1)] = p

    def _add(self, name, ints, names, src, p=None):
        self.by_name[name] = (ints, names, src)
        self.by_ints.setdefault(tuple(ints), []).append(name)
        if p is not None:
            self.sources[name] = p

    def schema(self, name) -> tuple[list[Field], dict]:
        if name in self._cache:
            return self._cache[name]
        entry = self.by_name.get(name)
        if entry is None:
            raise SchemaError(f"{name}: no schema in {self.root or 'the literals'}")
        ints, names, src = entry
        if ints is None:
            raise SchemaError(f"{name} is a map entry holder, not a message")
        fields, header = parse_schema(ints, names)
        java = {f: t for t, f in FIELD_RE.findall(src)} if src else {}
        for f in fields:
            f.java_type = java.get(f.name)
            if f.kind == "map" and f.java_type is None:
                f.java_type = "map"
        self._cache[name] = (fields, header)
        return fields, header

    def is_message(self, name):
        return name in self.by_name and self.by_name[name][0] is not None

    def entry(self, holder: str):
        """(key type, value type, value class or None) of a map entry holder."""
        e = self.by_name.get(holder)
        if e is None or e[0] is not None:
            raise SchemaError(f"{holder}: not a map entry holder")
        key, value, default = e[1]
        key_type, value_type = self._field_type(key), self._field_type(value)
        vclass = default.split(".")[0] if value_type == "message" else None
        return key_type, value_type, vclass

    def _field_type(self, member):
        """Protobuf type of a FieldType constant: the tree's own table, else the Watch6 plugin's names."""
        return self.field_types.get(member) or ZZJNG.get(member, member)

    def entry_holder(self, f: Field):
        return f.entry.split(".")[0] if f.entry else None

    def closure(self, roots) -> list[str]:
        seen, order = set(), []
        todo = list(roots)
        while todo:
            name = todo.pop(0)
            if name in seen or not self.is_message(name):
                continue
            seen.add(name)
            fields, _ = self.schema(name)
            order.append(name)
            for f in fields:
                m = f.message_class
                if m and self.is_message(m):
                    todo.append(m)
                if f.kind == "map" and f.entry:
                    _, _, vcls = self.entry(self.entry_holder(f))
                    if vcls and self.is_message(vcls):
                        todo.append(vcls)
        return order


def signature(schemas: Schemas, name: str, _stack=()) -> list:
    """Structural signature of a message: field numbers, type codes, has-bits and nested signatures."""
    if name in _stack:
        return ["self"]
    fields, _ = schemas.schema(name)
    out = []
    for f in fields:
        item = [f.number, f.code, f.hasbit is not None]
        if f.kind == "map" and f.entry:
            kt, vt, vcls = schemas.entry(schemas.entry_holder(f))
            item += ["map", kt, vt, signature(schemas, vcls, _stack + (name,)) if vcls and schemas.is_message(vcls) else None]
        elif f.message_class and schemas.is_message(f.message_class):
            item.append(signature(schemas, f.message_class, _stack + (name,)))
        out.append(item)
    return out


def match_classes(a: Schemas, b: Schemas):
    """class name in ``a`` -> list of structurally identical class names in ``b``."""
    sig_b = {}
    for name in b.by_name:
        if b.is_message(name):
            try:
                sig_b.setdefault(json.dumps(signature(b, name)), []).append(name)
            except SchemaError:
                pass
    out = {}
    for name in a.by_name:
        if not a.is_message(name):
            continue
        try:
            out[name] = sig_b.get(json.dumps(signature(a, name)), [])
        except SchemaError:
            out[name] = []
    return out


# ---------------------------------------------------------------- decoder

def _read_varint(data, pos):
    result = shift = 0
    while True:
        if pos >= len(data):
            raise SchemaError("truncated varint in payload")
        b = data[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if not b & 0x80:
            return result, pos
        shift += 7
        if shift > 63:
            raise SchemaError("varint longer than 64 bits in payload")


def _int_value(v, ptype):
    if ptype in ("int32", "int64"):
        v &= (1 << 64) - 1
        return v - (1 << 64) if v >> 63 else v
    return v


def decode(schemas: Schemas, root: str, data: bytes) -> list[dict]:
    """Decode a payload of message ``root`` into [{number, wire, type, name, kind, value}] in wire order."""
    out = []
    by_num = {f.number: f for f in schemas.schema(root)[0]}
    pos = 0
    while pos < len(data):
        tag, pos = _read_varint(data, pos)
        num, wt = tag >> 3, tag & 7
        f = by_num.get(num)
        if f is None:
            f = Field(num, 10)
            f.name = "?"
        item = {"number": num, "wire": wt, "type": f.proto_type, "name": f.name, "kind": f.kind}
        ptype = f.proto_type
        if wt == 0:
            v, pos = _read_varint(data, pos)
            item["value"] = (v >> 1) ^ -(v & 1) if ptype in ("sint32", "sint64") else _int_value(v, ptype)
        elif wt == 1:
            raw = data[pos:pos + 8]; pos += 8
            if len(raw) != 8:
                raise SchemaError("truncated 64-bit field")
            item["value"] = {"double": struct.unpack("<d", raw)[0], "fixed64": int.from_bytes(raw, "little"),
                             "sfixed64": int.from_bytes(raw, "little", signed=True)}.get(ptype, raw.hex())
        elif wt == 5:
            raw = data[pos:pos + 4]; pos += 4
            if len(raw) != 4:
                raise SchemaError("truncated 32-bit field")
            item["value"] = {"float": struct.unpack("<f", raw)[0], "fixed32": int.from_bytes(raw, "little"),
                             "sfixed32": int.from_bytes(raw, "little", signed=True)}.get(ptype, raw.hex())
        elif wt == 2:
            n, pos = _read_varint(data, pos)
            raw = data[pos:pos + n]; pos += n
            if len(raw) != n:
                raise SchemaError("truncated length-delimited field")
            if f.kind == "map" and f.entry:
                kt, vt, vcls = schemas.entry(schemas.entry_holder(f))
                item["type"] = f"map<{kt}, {vt}>"
                item["value"] = _decode_entry(schemas, kt, vt, vcls, raw)
            elif ptype in ("message", "group") and f.message_class:
                item["value"] = decode(schemas, f.message_class, raw)
            elif ptype == "string":
                item["value"] = raw.decode("utf-8", "replace")
            elif ptype == "bytes":
                item["value"] = raw.hex()
            else:
                item["value"] = _decode_packed(ptype, raw)
        elif wt == 3:
            item["value"] = "<group>"
        elif wt == 4:
            item["value"] = "<end group>"
        else:
            raise SchemaError(f"wire type {wt} at offset {pos}")
        out.append(item)
    return out


def _decode_packed(ptype, raw):
    if ptype in ("string", "message", "bytes"):
        return raw.hex()
    out, pos = [], 0
    size = {"double": 8, "fixed64": 8, "sfixed64": 8, "float": 4, "fixed32": 4, "sfixed32": 4}.get(ptype)
    while pos < len(raw):
        if size:
            out.append(int.from_bytes(raw[pos:pos + size], "little")); pos += size
        else:
            v, pos = _read_varint(raw, pos)
            out.append((v >> 1) ^ -(v & 1) if ptype in ("sint32", "sint64") else _int_value(v, ptype))
    return out


def _decode_entry(schemas, kt, vt, vcls, raw):
    key = value = None
    pos = 0
    while pos < len(raw):
        tag, pos = _read_varint(raw, pos)
        num, wt = tag >> 3, tag & 7
        if wt == 0:
            v, pos = _read_varint(raw, pos)
        elif wt == 2:
            n, pos = _read_varint(raw, pos)
            v = raw[pos:pos + n]; pos += n
        elif wt == 1:
            v = raw[pos:pos + 8]; pos += 8
        elif wt == 5:
            v = raw[pos:pos + 4]; pos += 4
        else:
            break
        if num == 1:
            key = v.decode("utf-8", "replace") if kt == "string" else v
        elif num == 2:
            if vt == "message" and vcls and schemas.is_message(vcls):
                value = decode(schemas, vcls, v)
            else:
                value = v.decode("utf-8", "replace") if vt == "string" else v
    return {"key": key, "value": value}


def _short(v):
    s = repr(v)
    return s if len(s) <= 96 else s[:93] + "..."


def format_decode(items, indent=0, out=None) -> list[str]:
    out = [] if out is None else out
    pad = "  " * indent
    for it in items:
        v = it["value"]
        if isinstance(v, list) and (not v or isinstance(v[0], dict)):
            out.append(f"{pad}{it['number']}: {{  # {it['name']}")
            format_decode(v, indent + 1, out)
            out.append(f"{pad}}}")
        elif isinstance(v, dict) and "key" in v:
            inner = v["value"]
            if isinstance(inner, list) and (not inner or isinstance(inner[0], dict)):
                out.append(f"{pad}{it['number']}: {{  # {it['name']} key={v['key']!r}")
                format_decode(inner, indent + 1, out)
                out.append(f"{pad}}}")
            else:
                out.append(f"{pad}{it['number']}: {it['name']}[{v['key']!r}] = {_short(inner)}")
        else:
            out.append(f"{pad}{it['number']}: {_short(v)}  # {it['name']}")
    return out


# ---------------------------------------------------------------- .proto output

def _proto_line(schemas: Schemas, f: Field, syntax: int, depth: int, other: str | None, oneof=False):
    pad = "  " * depth
    if f.kind == "map" and f.entry:
        kt, vt, vcls = schemas.entry(schemas.entry_holder(f))
        typ = f"map<{kt}, {vcls or vt}>"
        label = ""
    elif f.kind in ("repeated", "packed"):
        typ = f.message_class or f.proto_type
        label = "repeated " + ("[packed = true] " if f.kind == "packed" else "")
    else:
        typ = f.message_class or f.proto_type
        if oneof:
            label = ""
        elif syntax & 1:
            label = "required " if f.flags & 256 else "optional "
        else:
            label = "optional " if (f.hasbit is not None or typ == "message") else ""
    notes = []
    if f.hasbit is not None:
        notes.append(f"has-bit {f.hasbit}")
    notes += [n for b, n in TYPE_BITS.items() if f.flags & b]
    if f.validator:
        notes.append(f"validator {f.validator}")
    if f.entry:
        notes.append(f"entry {f.entry}")
    if other:
        notes.append(other)
    line = f"{pad}{label}{typ} {f.name} = {f.number};"
    return line + ("  // " + ", ".join(notes) if notes else "")


def format_proto(schemas: Schemas, names, cross: Schemas | None = None) -> str:
    lines = []
    matches = match_classes(schemas, cross) if cross is not None else {}
    for name in names:
        fields, header = schemas.schema(name)
        syntax = header["syntax"]
        where = f"  // {schemas.sources[name].name}" if name in schemas.sources else ""
        kind = "proto2" if syntax & 1 else ("proto3" if syntax == 0 else f"syntax flags {syntax}")
        twin = ""
        if cross is not None:
            m = matches.get(name, [])
            twin = "  // same shape in the other tree: " + (m[0] if len(m) == 1 else f"ambiguous {m}" if m else "none")
        lines.append(f"message {name} {{{where}  [{kind}]{twin}")
        oneofs = {}
        for f in fields:
            if f.kind == "oneof":
                oneofs.setdefault(f.oneof_case, []).append(f)
        if cross is not None and len(matches.get(name, [])) == 1:
            ofields = {x.number: x.name for x in cross.schema(matches[name][0])[0]}
        else:
            ofields = {}
        for f in fields:
            if f.kind == "oneof":
                continue
            lines.append(_proto_line(schemas, f, syntax, 1, ofields.get(f.number)))
        for case, members in oneofs.items():
            lines.append(f"  oneof {case} {{")
            for f in members:
                lines.append(_proto_line(schemas, f, syntax, 2, ofields.get(f.number), oneof=True))
            lines.append("  }")
        lines.append("}")
    return "\n".join(lines)


# ---------------------------------------------------------------- self-test

# VT, the media_update message of the Watch6 plugin (VT.java:49). Its ints are the reference the
# handoff quoted.
_VT = ('\\u0001\\u0005\\u0000\\u0001\\u0001\\u0005\\u0005\\u0001\\u0000\\u0000\\u0001ဈ\\u0000\\u0002ဉ\\u0001\\u00032\\u0004ဉ\\u0002\\u0005ဈ\\u0003',
       ['"zzb"', '"zze"', '"zzf"', '"zzg"', 'UT.a', '"zzh"', '"zzi"'])
_VT_INTS = [1, 5, 0, 1, 1, 5, 5, 1, 0, 0, 1, 4104, 0, 2, 4105, 1, 3, 50, 4, 4105, 2, 5, 4104, 3]
# The command oneof (GT.java:61), verbatim: one oneof, 12 message members, one class object per member.
_GT = ('\\u0001\\f\\u0001\\u0000\\u0001\\f\\f\\u0000\\u0000\\u0000\\u0001<\\u0000\\u0002<\\u0000\\u0003<\\u0000\\u0004<\\u0000\\u0005<\\u0000'
       '\\u0006<\\u0000\\u0007<\\u0000\\b<\\u0000\\t<\\u0000\\n<\\u0000\\u000b<\\u0000\\f<\\u0000',
       ['"zze"', '"zzb"', 'C0578aU.class', 'OU.class', 'QU.class', 'C1448pU.class', 'C1563rU.class',
        'C1332nU.class', 'MU.class', 'C1215lT.class', 'C0577aT.class', 'JU.class', 'VS.class', 'C1679tU.class'])
_GT_MEMBERS = ['C0578aU', 'OU', 'QU', 'C1448pU', 'C1563rU', 'C1332nU', 'MU', 'C1215lT', 'C0577aT', 'JU', 'VS', 'C1679tU']
# proto3 {int64 seconds = 1; int32 nanos = 2} (XK.java:39): syntax 0, no has-bits.
_XK = ('\\u0000\\u0002\\u0000\\u0000\\u0001\\u0002\\u0002\\u0000\\u0000\\u0000\\u0001\\u0002\\u0002\\u0004', ['"zzb"', '"zze"'])
# C0723d (C0723d.java:34): two messages with has-bits.
_C0723D = ('\\u0001\\u0002\\u0000\\u0001\\u0001\\u0002\\u0002\\u0000\\u0000\\u0000\\u0001ဉ\\u0000\\u0002ဉ\\u0001',
           ['"zzb"', '"zze"', '"zzf"'])
# ZU (ZU.java:36): string, repeated message with its class, message.
_ZU = ('\\u0001\\u0003\\u0000\\u0001\\u0001\\u0003\\u0003\\u0000\\u0001\\u0000\\u0001ဈ\\u0000\\u0002\\u001b\\u0003ဉ\\u0001',
       ['"zzb"', '"zze"', '"zzf"', 'VU.class', '"zzg"'])
# A proto3 repeated string with the UTF-8 check bit (538 = 512 + 26), from C0553a5.java.
_UTF8 = ('\\u0001\\u0001\\u0000\\u0000\\u0001\\u0001\\u0001\\u0001\\u0000\\u0000\\u0001' + chr(538), ['"floatValues_"'])


def selftest(root=None) -> int:
    """Self-test. Without a jadx tree the embedded literals are checked; with one, every class is."""
    failures = []

    def check(cond, msg):
        if not cond:
            failures.append(msg)
            print("FAIL", msg)

    check(read_ints(_VT[0]) == _VT_INTS, "VT int sequence")
    f, h = parse_schema(_VT_INTS, _VT[1])
    check([(x.number, x.proto_type, x.name, x.hasbit, x.kind) for x in f] ==
          [(1, "string", "zze", 0, "singular"), (2, "message", "zzf", 1, "singular"),
           (3, "map", "zzg", None, "map"), (4, "message", "zzh", 2, "singular"),
           (5, "string", "zzi", 3, "singular")], "VT fields")
    check(f[2].entry == "UT.a" and h["syntax"] == 1 and h["maps"] == 1 and h["fields"] == 5, "VT header")
    g, gh = parse_schema(read_ints(_GT[0]), _GT[1])
    check(gh["oneofs"] == 1 and len(g) == 12 and [x.number for x in g] == list(range(1, 13)), "GT header")
    check(all(x.kind == "oneof" and x.oneof_case == "zzb" and x.element == m for m, x in zip(_GT_MEMBERS, g)),
          "GT oneof members")
    check([x.proto_type for x in g] == ["message"] * 12, "GT member types")
    try:
        parse_schema(read_ints(_GT[0]), _GT[1][:-1])
        check(False, "GT must reject a short Object[]")
    except SchemaError:
        pass
    try:
        parse_schema(_VT_INTS[:-1], _VT[1])
        check(False, "VT must reject a truncated sequence")
    except SchemaError:
        pass
    x, xh = parse_schema(read_ints(_XK[0]), _XK[1])
    check(xh["syntax"] == 0 and [(a.number, a.proto_type, a.hasbit) for a in x] ==
          [(1, "int64", None), (2, "int32", None)], "XK proto3 fields")
    d, _ = parse_schema(read_ints(_C0723D[0]), _C0723D[1])
    check([(a.number, a.proto_type, a.hasbit) for a in d] == [(1, "message", 0), (2, "message", 1)], "C0723d fields")
    z, _ = parse_schema(read_ints(_ZU[0]), _ZU[1])
    check([(a.number, a.proto_type, a.kind, a.element, a.hasbit) for a in z] ==
          [(1, "string", "singular", None, 0), (2, "message", "repeated", "VU", None),
           (3, "message", "singular", None, 1)], "ZU fields")
    u, _ = parse_schema(read_ints(_UTF8[0]), _UTF8[1])
    check(u[0].proto_type == "string" and u[0].kind == "repeated" and "utf8-check" in u[0].to_dict()["flags"],
          "repeated string with the UTF-8 check bit")
    check(TYPES[10] == "bytes" and TYPES[12] == "enum" and TYPES[17] == "group", "type table")

    # Decoder on a tree built from literals: Outer {1: string, 2: Inner, 3: map<string, Inner>,
    # 4: repeated int32 packed, 5: sint64, 6: fixed32, 7: bool}, Inner {1: int64}.
    s = Schemas(None, literal={"Inner": _XK})
    inner = bytes.fromhex("08 96 01".replace(" ", ""))              # Inner{zze: 150}
    entry = bytes([0x0A, 1, ord("k"), 0x12, len(inner)]) + inner  # key "k", value Inner
    payload = (bytes([0x0A, 2]) + b"hi" + bytes([0x12, len(inner)]) + inner
               + bytes([0x1A, len(entry)]) + entry
               + bytes([0x22, 3, 0x01, 0x02, 0x03])                 # 4: packed [1, 2, 3]
               + bytes([0x28, 0x02])                                # 5: sint64 1
               + bytes([0x35]) + (7).to_bytes(4, "little")          # 6: fixed32 7
               + bytes([0x38, 0x01]))                               # 7: bool true
    outer_src = 'private String a_; private Inner b_; private zzjlb c_; private AL d_; private long e_; private int f_; private boolean g_;'
    # Outer {1: string, 2: Inner, 3: map<string, Inner>, 4: packed int32, 5: sint64, 6: fixed32, 7: bool},
    # proto2 with has-bits. Built as [syntax, count, header x8, fields...].
    outer_ints = [1, 7, 0, 1, 1, 7, 7, 1, 1, 0,
                  1, 8 | 4096, 0, 2, 9 | 4096, 1, 3, 50, 4, 39, 5, 16 | 4096, 2, 6, 6 | 4096, 3, 7, 7 | 4096, 4]
    outer_src = "\n  ".join(["private String a_;", "private Inner b_;", "private zzjlb c_;", "private AL d_;",
                              "private long e_;", "private int f_;", "private boolean g_;"])
    s.by_name["Outer"] = (outer_ints, ['"zzb"', 'a_', 'b_', 'c_', 'Entry.a', 'd_', 'e_', 'f_', 'g_'], outer_src)
    s.by_name["Entry"] = (None, ("zzi", "zzk", "Inner"), "")
    items = decode(s, "Outer", payload)
    text = "\n".join(format_decode(items))
    check("'hi'  # a_" in text, "decode string")
    check("150  # zzb" in text, "decode nested message varint")
    check("c_['k']" in text or "key='k'" in text, "decode map entry")
    check("[1, 2, 3]  # d_" in text, "decode packed int32")
    check("1  # e_" in text, "decode sint64")
    check("7  # f_" in text and "1  # g_" in text, "decode fixed32 and bool")
    proto = format_proto(s, ["Outer"])
    check("map<string, Inner> c_ = 3;" in proto and "repeated [packed = true] int32 d_ = 4;" in proto, f"proto text {proto}")

    if root is not None:
        tree = Schemas(root)
        n_msg = sum(1 for v in tree.by_name.values() if v[0] is not None)
        check(n_msg >= 300, f"{n_msg} messages in {root}")
        bad = []
        for name, (ints, names, _) in sorted(tree.by_name.items()):
            if ints is None:
                continue
            try:
                fields, header = parse_schema(ints, names)
                check(header["repeated"] == sum(1 for x in fields if x.kind in ("repeated", "packed")),
                      f"{name}: repeated count") if header["count"] else None
                check(header["maps"] == sum(1 for x in fields if x.kind == "map"), f"{name}: map count")
            except SchemaError as e:
                bad.append(f"{name}: {e}")
        check(not bad, f"{len(bad)} classes do not parse: {bad[:3]}")
        cl = tree.closure(["VT", "C0723d"])
        check(len(cl) >= 25, f"closure of VT and C0723d has {len(cl)} messages")
        check({"VT", "HU", "DS", "C0723d", "ZU", "VU", "BU", "EU", "IT", "GT", "QS", "ET"} <= set(cl),
              "closure members")
        ptext = format_proto(tree, cl)
        check("map<string, bytes> zzg = 3;" in ptext, "media_assets map type")
        # Packet 4642 of captures/2026-11-27_stock-transfer/hci.log: the watch's subscription request.
        req = bytes.fromhex(
            "12a2020a2436306231666464662d346339372d343933332d383938642d383365"
            "396664343132323439124a0a024f411225080128013a1b3a0660036002600442"
            "0230014202280142097a070a051a0308ac02600360021a170801100118012001"
            "28014001480182010608012001300122041a02080112a9010a0b6175746f2d6c"
            "61756e6368123508013a1b3a06600360026004420230014202280142097a070a"
            "051a0308ac0242087a060a041a02080542087a061a041a02080570011a5d0801"
            "100118012001280130013801400148015001580160016a0e0801100118012001"
            "280130013801720c10011a0808011001180120017a0808011001180120018201"
            "14080110011801200128013001380140014801500188010190010122041a0208"
            "011a020801")
        rtext = "\n".join(format_decode(decode(tree, "C0723d", req)))
        check("'60b1fddf-4c97-4933-898d-83e9fd412249'" in rtext, "capture request token")
        check(rtext.count("'OA'") == 1 and rtext.count("'auto-launch'") == 1, "capture subscription names")
        utext = "\n".join(format_decode(decode(tree, "VT", bytes.fromhex("120022020801"))))
        # Packet 2657: session_state_list empty (field 2, zzf) and options.state_lost true (field 4, YT.zze).
        check("2: {  # zzf" in utext and "1: 1  # zze" in utext, "capture state-lost update")
        # Packet 4646: the same request token as field 1 and an empty session list.
        atext = "\n".join(format_decode(decode(tree, "VT", bytes.fromhex(
            "0a2436306231666464662d346339372d343933332d383938642d3833653966643431323234391200"))))
        check("'60b1fddf-4c97-4933-898d-83e9fd412249'  # zze" in atext, "capture acknowledged update")
    print(f"nano_schema self-test: {'FAILED' if failures else 'OK'} ({len(failures)} failures)")
    return 1 if failures else 0


def main(argv=None) -> int:
    argv = sys.argv if argv is None else argv
    if len(argv) >= 2 and argv[1] == "--selftest":
        return selftest(argv[2] if len(argv) > 2 else None)
    if len(argv) < 3:
        print(__doc__)
        return 2
    root, args = argv[1], argv[2:]
    as_json = "--json" in args
    args = [a for a in args if a != "--json"]
    cross = None
    if "--cross" in args:
        i = args.index("--cross")
        spec = args[i + 1]
        cdir, _, cpkg = spec.partition(":")
        cross = Schemas(cdir, package=cpkg or None)
        if cpkg:
            # google.protobuf.Duration and Timestamp live outside a feature package; add them when the
            # sources root (the directory that holds ``com``) can be found above the cross directory.
            for anc in Path(cdir).resolve().parents:
                if (anc / "com" / "google" / "protobuf").is_dir():
                    extra = Schemas(anc / "com" / "google" / "protobuf", package="com.google.protobuf")
                    cross.by_name.update(extra.by_name)
                    cross.by_ints.update(extra.by_ints)
                    cross.sources.update(extra.sources)
                    cross.field_types.update(extra.field_types)
                    break
        del args[i:i + 2]
    s = Schemas(root)
    try:
        if args[0] == "--reach":
            names = s.closure([args[1]])
            if as_json:
                print(json.dumps({n: [f.to_dict() for f in s.schema(n)[0]] for n in names}, indent=1))
            else:
                print(format_proto(s, names, cross))
            return 0
        if args[0] == "--decode":
            if len(args) < 2:
                print(__doc__)
                return 2
            if "--hex" in args:
                data = bytes.fromhex(args[args.index("--hex") + 1])
            elif "--stdin" in args:
                data = sys.stdin.buffer.read()
            else:
                print(__doc__)
                return 2
            items = decode(s, args[1], data)
            print(json.dumps(items, indent=1) if as_json else "\n".join(format_decode(items)))
            return 0
        if as_json:
            print(json.dumps({n: [f.to_dict() for f in s.schema(n)[0]] for n in args}, indent=1))
        else:
            print(format_proto(s, args, cross))
        return 0
    except SchemaError as e:
        print(f"error: {e}")
        return 1


if __name__ == "__main__":
    sys.exit(main())
