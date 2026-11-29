-- flow15-dissector.lua — Wireshark dissector for the Wear OS companion internet proxy
-- ("Flow15" / legacy "Flow") that runs over a secure RFCOMM socket, phone = server.
--
-- Spec: docs/tethering/dossier.md §2.3 (step S0.6, from the decompiled Samsung plugin).
-- Twin of tools/flow15_decode.py: the opcode table, field names (flow15.<python field>)
-- and "(unverified)" markings match. See tools/flow15-decode.md for install and usage.
--
-- Wire facts (dossier §2.3, VERIFIED): big-endian; 1-byte opcode; NO outer length
-- prefix (the length follows from the opcode plus an inner u16 length field); IPv4 only.
-- An unknown opcode makes the stock phone drop the link, so the byte stream cannot be
-- resynchronised after one. This dissector stops decoding that stream at that point.
--
-- How it attaches (any of these):
--   1. SDP: when the capture contains the SDP exchange, Wireshark's RFCOMM dissector looks
--      up the service UUID in the "bluetooth.uuid" table. The Flow15 UUIDs are registered there.
--   2. Heuristic on "btrfcomm": claims a frame whose payload parses as an exact sequence
--      of complete, plausible Flow15 messages, then follows that DLCI/direction.
--   3. Decode As: "RFCOMM Channel" table (btrfcomm.dlci) -> FLOW15, or
--      tshark -d btrfcomm.dlci==<N>,flow15, or the "DLCIs" preference.
--
-- Reassembly: messages can be split across RFCOMM frames (TCP_WRITE ≤ 65 535 bytes).
-- The dissector keeps a per-(ACL handle, DLCI, direction) carry buffer on the first,
-- sequential pass and caches the result per frame number. A completed message appears
-- in a "Reassembled Flow15" data source on the frame that completes it. Intermediate
-- frames are shown as continuations. Turn this off with the "Reassemble" preference.
--
-- Lua 5.1–5.4 compatible (no integer division, bit ops or goto).

local flow15 = Proto("flow15", "Wear Flow15 Proxy")

----------------------------------------------------------------------------------------
-- Constants
----------------------------------------------------------------------------------------

local W2P, P2W = "W->P", "P->W"

local UUIDS = {
  -- Samsung Watch6 plugin, ProxyConfiguration (dossier 2.2.2, VERIFIED)
  { "e9dc66d5-e94f-4ba5-809d-cc5595eefa71", "Flow15 (Samsung plugin)" },
  -- legacy "Flow" listener (dossier 2.2.4, VERIFIED)
  { "fafbdd20-83f0-4389-addf-917ac9dae5b2", "Flow (legacy)" },
  -- seen on a Pixel; per-companion UUID is INFERRED (dossier §0)
  { "6a1eafb1-61c0-42a0-8bb0-a336fb1c3f00", "Flow15 (Pixel Watch app, unverified)" },
}

local NETWORK_TYPES = {
  [-1] = "DISCONNECTED", [0] = "CELLULAR", [1] = "WIFI", [2] = "BLUETOOTH",
  [3] = "ETHERNET", [4] = "VPN", [5] = "WIFI_AWARE", [6] = "LOWPAN",
}

local SIZE = { u8 = 1, u16 = 2, u32 = 4, i32 = 4, ip4 = 4 }

-- Opcode table. Mirrors _OPS in flow15_decode.py. layout = { {field, kind}, ... };
-- kind "var" = payload whose length is the u16 field immediately before it.
local UDP = { {"ip","ip4"}, {"port","u16"}, {"len","u16"}, {"payload","var"} }
local BOTH = { [W2P] = true, [P2W] = true }
local ONLY_W2P = { [W2P] = true }
local ONLY_P2W = { [P2W] = true }

local OPS = {
  [0x01] = { name = "TCP_OPEN", dirs = ONLY_W2P,
             layout = { {"stream_id","u32"}, {"dst_ip","ip4"}, {"dst_port","u16"}, {"x","u16"} },
             unverified = { x = "meaning UNKNOWN (dossier U4; app/uid tag?)" } },
  [0x02] = { name = "TCP_CLOSE", dirs = BOTH, layout = { {"stream_id","u32"} } },
  [0x03] = { name = "TCP_WRITE", dirs = BOTH,
             layout = { {"stream_id","u32"}, {"len","u16"}, {"payload","var"} } },
  [0x04] = { name = "UDP_DATAGRAM", dirs = BOTH, layout = UDP,
             unverified = { ip = "whether ip/port is the destination (W->P) or the source (P->W) is not stated in dossier" } },
  [0x05] = { name = "PING", dirs = BOTH, layout = { {"nonce","u32"} } },
  [0x06] = { name = "ACK", dirs = BOTH, layout = { {"stream_id","u32"} },
             unverified = { direction = "watch-sent ACK is INFERRED; phone ACK after each TCP_WRITE is VERIFIED" } },
  [0x07] = { name = "UDP_DATAGRAM_FAILURE", dirs = ONLY_P2W, layout = UDP,
             unverified = { ip = "address role (src/dst) not stated in dossier" } },
  [0x08] = { name = "PULL_REQUEST", dirs = ONLY_W2P, layout = { {"id","u32"}, {"nbytes","u32"} } },
  [0x09] = { name = "PULL_DATA", dirs = ONLY_P2W,
             layout = { {"id","u32"}, {"len","u16"}, {"data","var"} } },
  [0x0A] = { name = "PACKAGE_NAME", dirs = ONLY_W2P,
             layout = { {"prefix","u16"}, {"len","u16"}, {"package","var"} },
             unverified = { prefix = "first 2 bytes: meaning UNKNOWN (dossier U4)",
                            package = "semantics INFERRED (traffic attribution); length rule VERIFIED" } },
  [0x0B] = { name = "ACTIVE_NETWORK_STATE", dirs = ONLY_P2W,
             layout = { {"network_type","i32"}, {"is_metered","u8"} } },
  [0x0C] = { name = "PUSH_REQUEST", dirs = ONLY_W2P, layout = { {"id","u32"}, {"n","u32"} },
             unverified = { n = "semantics INFERRED (uplink bandwidth probe); parse VERIFIED" } },
  [0x0D] = { name = "PUSH_DATA", dirs = ONLY_W2P,
             layout = { {"id","u32"}, {"len","u16"}, {"data","var"} },
             unverified = { data = "semantics INFERRED (uplink probe filler); parse VERIFIED" } },
  [0x0E] = { name = "UDP_V2_DATAGRAM", dirs = BOTH,
             layout = { {"src_ip","ip4"}, {"src_port","u16"}, {"dst_ip","ip4"}, {"dst_port","u16"},
                        {"x","u16"}, {"len","u16"}, {"payload","var"} },
             unverified = { x = "meaning UNKNOWN (dossier U4)",
                            layout = "dossier gives 17+len for the phone-outbound form; W->P assumed identical" } },
  [0x0F] = { name = "UDP_V2_FAILURE", dirs = ONLY_P2W,
             layout = { {"src_ip","ip4"}, {"src_port","u16"}, {"dst_ip","ip4"}, {"dst_port","u16"},
                        {"len","u16"}, {"payload","var"} } },
  [0x10] = { name = "HANDSHAKE_START", dirs = ONLY_W2P,
             layout = { {"a","u32"}, {"len","u16"}, {"body","var"} },
             unverified = { a = "meaning UNKNOWN (dossier U3)", body = "content UNKNOWN (dossier U3)" } },
  [0x11] = { name = "HANDSHAKE_ACK", dirs = ONLY_P2W,
             layout = { {"version","u32"}, {"len","u16"}, {"body","var"} },
             unverified = { version = "'5 = protocol version' is INFERRED; bytes 00000005 0000 VERIFIED",
                            len = "dossier gives fixed 7 bytes (u16 0); treated as a body length (unverified)" } },
  [0x12] = { name = "HANDSHAKE_DONE", dirs = ONLY_W2P,
             layout = { {"a","u32"}, {"len","u16"}, {"body","var"} },
             unverified = { a = "meaning UNKNOWN (dossier U3)", body = "content UNKNOWN (dossier U3)" } },
}

local OPCODE_NAMES = {}
for code, op in pairs(OPS) do
  OPCODE_NAMES[code] = op.name
  local hdr, var = 1, false
  for _, fl in ipairs(op.layout) do
    if fl[2] == "var" then var = true else hdr = hdr + SIZE[fl[2]] end
  end
  op.code, op.header, op.var = code, hdr, var
end

----------------------------------------------------------------------------------------
-- Fields (abbrev = flow15.<field name used by flow15_decode.py>)
----------------------------------------------------------------------------------------

local F = {
  message      = ProtoField.none("flow15.message", "Message"),
  opcode       = ProtoField.uint8("flow15.opcode", "Opcode", base.HEX, OPCODE_NAMES),
  length       = ProtoField.uint32("flow15.length", "Message length", base.DEC),
  direction    = ProtoField.string("flow15.direction", "Direction"),
  stream_id    = ProtoField.uint32("flow15.stream_id", "Stream ID", base.DEC_HEX),
  dst_ip       = ProtoField.ipv4("flow15.dst_ip", "Destination IPv4"),
  dst_port     = ProtoField.uint16("flow15.dst_port", "Destination port", base.DEC),
  src_ip       = ProtoField.ipv4("flow15.src_ip", "Source IPv4"),
  src_port     = ProtoField.uint16("flow15.src_port", "Source port", base.DEC),
  ip           = ProtoField.ipv4("flow15.ip", "IPv4 (role unverified)"),
  port         = ProtoField.uint16("flow15.port", "Port", base.DEC),
  x            = ProtoField.uint16("flow15.x", "x (unknown u16)", base.DEC_HEX),
  len          = ProtoField.uint16("flow15.len", "Payload length", base.DEC),
  payload      = ProtoField.bytes("flow15.payload", "Payload"),
  nonce        = ProtoField.uint32("flow15.nonce", "Nonce", base.DEC_HEX),
  id           = ProtoField.uint32("flow15.id", "Probe ID", base.DEC_HEX),
  nbytes       = ProtoField.uint32("flow15.nbytes", "Requested bytes", base.DEC),
  n            = ProtoField.uint32("flow15.n", "Push size n", base.DEC),
  data         = ProtoField.bytes("flow15.data", "Probe data"),
  prefix       = ProtoField.uint16("flow15.prefix", "Prefix (unknown u16)", base.HEX),
  package      = ProtoField.string("flow15.package", "Package name"),
  network_type = ProtoField.int32("flow15.network_type", "Network type", base.DEC, NETWORK_TYPES),
  is_metered   = ProtoField.uint8("flow15.is_metered", "Is metered", base.DEC, { [0] = "No", [1] = "Yes" }),
  a            = ProtoField.uint32("flow15.a", "a (unknown u32)", base.DEC_HEX),
  version      = ProtoField.uint32("flow15.version", "Version", base.DEC),
  body         = ProtoField.bytes("flow15.body", "Body"),
  partial      = ProtoField.bytes("flow15.partial", "Partial message (continues in a later frame)"),
  continuation = ProtoField.bytes("flow15.continuation", "Continuation of a split message"),
  undecodable  = ProtoField.bytes("flow15.undecodable", "Undecodable bytes"),
  reassembled_from = ProtoField.uint32("flow15.reassembled_from", "Bytes carried from earlier frames", base.DEC),
}
local field_list = {}
for _, v in pairs(F) do field_list[#field_list + 1] = v end
flow15.fields = field_list

local E = {
  unknown_op  = ProtoExpert.new("flow15.unknown_opcode", "Unknown opcode: the stock phone drops the link; stream undecodable from here",
                                expert.group.MALFORMED, expert.severity.ERROR),
  truncated   = ProtoExpert.new("flow15.truncated", "Message truncated (reassembly off or capture ended)",
                                expert.group.MALFORMED, expert.severity.ERROR),
  partial     = ProtoExpert.new("flow15.partial.expert", "Message continues in a later RFCOMM frame",
                                expert.group.REASSEMBLE, expert.severity.NOTE),
  continuation = ProtoExpert.new("flow15.continuation.expert", "Continuation frame of a split message",
                                expert.group.REASSEMBLE, expert.severity.CHAT),
  dead        = ProtoExpert.new("flow15.dead", "Stream abandoned after an earlier unknown opcode",
                                expert.group.MALFORMED, expert.severity.WARN),
  bad_value   = ProtoExpert.new("flow15.bad_value", "Value outside what the stock phone sends",
                                expert.group.PROTOCOL, expert.severity.WARN),
  direction   = ProtoExpert.new("flow15.wrong_direction", "Opcode not documented for this direction",
                                expert.group.PROTOCOL, expert.severity.WARN),
  unverified  = ProtoExpert.new("flow15.unverified", "Field semantics unverified (dossier §2.3)",
                                expert.group.COMMENTS_GROUP, expert.severity.CHAT),
}
flow15.experts = { E.unknown_op, E.truncated, E.partial, E.continuation, E.dead,
                   E.bad_value, E.direction, E.unverified }

----------------------------------------------------------------------------------------
-- Preferences
----------------------------------------------------------------------------------------

flow15.prefs.capture_side = Pref.enum("capture_side", 1, "HCI log captured on",
  "Which device produced the HCI snoop log. Phone: Sent = phone->watch. Watch: Sent = watch->phone.",
  { { 1, "Phone", 1 }, { 2, "Watch", 2 } }, true)
flow15.prefs.reassemble = Pref.bool("reassemble", true,
  "Reassemble Flow15 messages split across RFCOMM frames")
flow15.prefs.dlcis = Pref.string("dlcis", "",
  "Comma-separated RFCOMM DLCIs (decimal or 0x hex) to always decode as Flow15")

----------------------------------------------------------------------------------------
-- State (reset on every (re)dissection)
----------------------------------------------------------------------------------------

local streams, frames, claimed

function flow15.init()
  streams = {}   -- key -> { pending = ByteArray|nil, dead = bool }
  frames = {}    -- pinfo.number .. key -> per-frame decision cached on the first pass
  claimed = {}   -- key -> true once the heuristic has accepted it
end
flow15.init()

local f_dlci = Field.new("btrfcomm.dlci")
local ok_h, f_handle = pcall(Field.new, "bthci_acl.chandle")
if not ok_h then f_handle = nil end

local function last_value(extractor)
  if extractor == nil then return nil end
  local all = { extractor() }
  local fi = all[#all]
  return fi and fi.value or nil
end

local function direction_of(pinfo)
  local d = pinfo.p2p_dir   -- 0 = sent, 1 = received, -1 = unknown
  if d ~= 0 and d ~= 1 then return nil end
  local sent_is_p2w = (flow15.prefs.capture_side == 1)
  if (d == 0) == sent_is_p2w then return P2W else return W2P end
end

local function stream_key(pinfo, dir)
  return tostring(last_value(f_handle) or "?") .. "/" .. tostring(last_value(f_dlci) or "?")
         .. "/" .. (dir or "?")
end

----------------------------------------------------------------------------------------
-- Parsing helpers on ByteArray (pure)
----------------------------------------------------------------------------------------

-- total length of the message at ba[off], nil if more bytes are needed, false if unknown op
local function message_length(ba, off, n)
  local op = OPS[ba:get_index(off)]
  if op == nil then return false end
  if not op.var then return op.header end
  local lo = off + op.header - 2
  if lo + 2 > n then return nil end
  return op.header + ba:get_index(lo) * 256 + ba:get_index(lo + 1)
end

-- heuristic: the whole frame is an exact sequence of complete, plausible messages
local function plausible(ba)
  local n = ba:len()
  if n < 5 then return false end
  local off = 0
  while off < n do
    local code = ba:get_index(off)
    local total = message_length(ba, off, n)
    if not total or off + total > n then return false end
    if code == 0x0B then
      local nt = ba:get_index(off + 1) * 16777216 + ba:get_index(off + 2) * 65536
                 + ba:get_index(off + 3) * 256 + ba:get_index(off + 4)
      if nt >= 2147483648 then nt = nt - 4294967296 end
      if NETWORK_TYPES[nt] == nil or ba:get_index(off + 5) > 1 then return false end
    elseif code == 0x11 then
      if total ~= 7 or ba:get_index(off + 4) ~= 5 then return false end
    end
    off = off + total
  end
  return true
end

----------------------------------------------------------------------------------------
-- Tree building
----------------------------------------------------------------------------------------

local function unverified_for(op, dir)
  local u = {}
  if op.unverified then for k, v in pairs(op.unverified) do u[k] = v end end
  if dir == P2W then
    if op.code == 0x06 then u.direction = nil end
    if op.code == 0x0E then u.layout = nil end
  end
  return u
end

local function summary(op, v)
  local s = op.name
  local c = op.code
  if c == 0x01 then
    s = s .. string.format(" sid=%d %s:%d", v.stream_id, v.dst_ip, v.dst_port)
  elseif c == 0x02 or c == 0x06 then
    s = s .. string.format(" sid=%d", v.stream_id)
  elseif c == 0x03 then
    s = s .. string.format(" sid=%d len=%d", v.stream_id, v.len)
  elseif c == 0x04 or c == 0x07 then
    s = s .. string.format(" %s:%d len=%d", v.ip, v.port, v.len)
  elseif c == 0x0E or c == 0x0F then
    s = s .. string.format(" %s:%d->%s:%d len=%d", v.src_ip, v.src_port, v.dst_ip, v.dst_port, v.len)
  elseif c == 0x05 then
    s = s .. string.format(" nonce=0x%08x", v.nonce)
  elseif c == 0x08 then
    s = s .. string.format(" id=%d nbytes=%d", v.id, v.nbytes)
  elseif c == 0x0C then
    s = s .. string.format(" id=%d n=%d", v.id, v.n)
  elseif c == 0x09 or c == 0x0D then
    s = s .. string.format(" id=%d len=%d", v.id, v.len)
  elseif c == 0x0A then
    s = s .. " " .. tostring(v.package)
  elseif c == 0x0B then
    s = s .. string.format(" %s metered=%d", NETWORK_TYPES[v.network_type] or tostring(v.network_type), v.is_metered)
  elseif c == 0x10 or c == 0x12 then
    s = s .. string.format(" a=%d len=%d", v.a, v.len)
  elseif c == 0x11 then
    s = s .. string.format(" version=%d", v.version)
  end
  return s
end

local function add_message(tvb, off, total, op, root, dir, sums)
  local r = tvb(off, total)
  local mt = root:add(F.message, r)
  mt:set_text(string.format("%s (0x%02x), %d bytes", op.name, op.code, total))
  mt:add(F.opcode, tvb(off, 1))
  mt:add(F.length, r, total):set_generated()

  local unv = unverified_for(op, dir)
  local v = {}
  local o = off + 1
  for _, fl in ipairs(op.layout) do
    local name, kind = fl[1], fl[2]
    local size = (kind == "var") and v.len or SIZE[kind]
    local it
    if size == 0 then
      it = mt:add(tvb(o - 2, 2), name .. ": <empty>")
      v[name] = ""
    else
      local rr = tvb(o, size)
      it = mt:add(F[name], rr)
      if kind == "u8" or kind == "u16" or kind == "u32" then v[name] = rr:uint()
      elseif kind == "i32" then v[name] = rr:int()
      elseif kind == "ip4" then v[name] = tostring(rr:ipv4())
      elseif name == "package" then v[name] = rr:string()
      else v[name] = rr:bytes() end
    end
    if unv[name] then
      it:append_text(" (unverified)")
      it:add_proto_expert_info(E.unverified, name .. ": " .. unv[name])
    end
    o = o + size
  end
  for _, k in ipairs({ "direction", "layout" }) do
    if unv[k] then
      mt:append_text(" [" .. k .. " unverified]")
      mt:add_proto_expert_info(E.unverified, k .. ": " .. unv[k])
    end
  end

  -- value checks (same as flow15_decode.py)
  if dir and not op.dirs[dir] then
    mt:add_proto_expert_info(E.direction, op.name .. " not documented for direction " .. dir)
  end
  if op.code == 0x0B then
    if NETWORK_TYPES[v.network_type] == nil then
      mt:add_proto_expert_info(E.bad_value, "network_type " .. v.network_type .. " not in documented set")
    end
    if v.is_metered > 1 then
      mt:add_proto_expert_info(E.bad_value, "is_metered=" .. v.is_metered .. " is not a boolean")
    end
  elseif op.code == 0x09 and v.len > 0 then
    local d = v.data
    for i = 0, d:len() - 1 do
      if d:get_index(i) ~= 0 then
        mt:add_proto_expert_info(E.bad_value, "PULL_DATA payload is not all zeros (stock phone sends zeros)")
        break
      end
    end
  elseif op.code == 0x0A and utf8 and utf8.len and v.len > 0 then
    if not utf8.len(tvb(off + 5, v.len):raw()) then
      mt:add_proto_expert_info(E.bad_value, "package name is not valid UTF-8")
    end
  elseif op.code == 0x11 then
    if v.version ~= 5 then
      mt:add_proto_expert_info(E.bad_value, "version " .. v.version .. " != 5 (stock phone sends 5)")
    end
    if v.len ~= 0 then
      mt:add_proto_expert_info(E.bad_value, "HANDSHAKE_ACK with body length " .. v.len .. " (stock phone sends 0)")
    end
  elseif op.code == 0x03 and v.len == 0 then
    mt:add_proto_expert_info(E.bad_value, "zero-length TCP_WRITE")
  end

  local s = summary(op, v)
  mt:append_text(": " .. s)
  sums[#sums + 1] = s
end

-- Parse tvb as a sequence of messages. Returns status ("ok"|"partial"|"unknown"), the
-- offset where parsing stopped, and the Info-column summaries.
local function render(tvb, root, dir, allow_partial)
  local n = tvb:len()
  local ba = tvb:bytes()
  local off = 0
  local sums = {}
  while off < n do
    local code = ba:get_index(off)
    local op = OPS[code]
    if op == nil then
      local it = root:add(F.undecodable, tvb(off))
      it:add_proto_expert_info(E.unknown_op, string.format("unknown opcode 0x%02x at offset %d", code, off))
      sums[#sums + 1] = string.format("UNKNOWN 0x%02x", code)
      return "unknown", off, sums
    end
    local total = message_length(ba, off, n)
    if total == nil or off + total > n then
      local it = root:add(F.partial, tvb(off))
      local need = total and tostring(total) or "?"
      it:append_text(string.format(" [%s: %d of %s bytes]", op.name, n - off, need))
      if allow_partial then
        it:add_proto_expert_info(E.partial)
      else
        it:add_proto_expert_info(E.truncated, string.format("%s truncated: have %d of %s bytes", op.name, n - off, need))
      end
      sums[#sums + 1] = op.name .. " (partial)"
      return "partial", off, sums
    end
    add_message(tvb, off, total, op, root, dir, sums)
    off = off + total
  end
  return "ok", off, sums
end

----------------------------------------------------------------------------------------
-- Main dissector
----------------------------------------------------------------------------------------

function flow15.dissector(tvb, pinfo, tree)
  local n = tvb:len()
  if n == 0 then return 0 end
  local dir = direction_of(pinfo)
  local key = stream_key(pinfo, dir)
  local fkey = tostring(pinfo.number) .. "|" .. key
  local reasm = flow15.prefs.reassemble
  local st = streams[key]
  if st == nil then st = {}; streams[key] = st end

  -- Decide on the first sight of this frame; later passes reuse the decision.
  local info = frames[fkey]
  local first = (info == nil)
  if first then
    info = {}
    if st.dead then
      info.dead = true
    elseif reasm and st.pending then
      local combined = st.pending .. tvb:bytes()
      local total = message_length(combined, 0, combined:len())
      if total == nil or combined:len() < total then
        st.pending = combined
        info.cont, info.have, info.need = true, combined:len(), total
      else
        info.carry = st.pending
        st.pending = nil
      end
    end
    frames[fkey] = info
  end

  pinfo.cols.protocol = "Flow15"
  local root = tree:add(flow15, tvb())
  if dir then root:add(F.direction, tvb(), dir):set_generated() end
  local prefix = dir and ("[" .. dir .. "] ") or ""

  if info.dead then
    local it = root:add(F.undecodable, tvb())
    it:add_proto_expert_info(E.dead)
    pinfo.cols.info = prefix .. "Flow15 (stream abandoned)"
    return n
  end
  if info.cont then
    local it = root:add(F.continuation, tvb())
    it:add_proto_expert_info(E.continuation, string.format("continuation: %d of %s bytes so far",
                             info.have, info.need and tostring(info.need) or "?"))
    pinfo.cols.info = prefix .. "Flow15 continuation"
    return n
  end

  local ptvb = tvb
  if info.carry then
    ptvb = (info.carry .. tvb:bytes()):tvb("Reassembled Flow15")
    root:add(F.reassembled_from, tvb(), info.carry:len()):set_generated()
  end
  local status, stop, sums = render(ptvb, root, dir, reasm)

  if first then
    if status == "unknown" then
      st.dead = true
    elseif status == "partial" and reasm then
      local ba = ptvb:bytes()
      st.pending = ba:subset(stop, ba:len() - stop)
    end
  end

  pinfo.cols.info = prefix .. table.concat(sums, ", ")
  return n
end

----------------------------------------------------------------------------------------
-- Heuristic
----------------------------------------------------------------------------------------

local function heuristic(tvb, pinfo, tree)
  if tvb:len() == 0 then return false end
  local dir = direction_of(pinfo)
  local key = stream_key(pinfo, dir)
  if frames[tostring(pinfo.number) .. "|" .. key] == nil and not claimed[key] then
    if not plausible(tvb:bytes()) then return false end
    -- claim both directions of this DLCI
    local base_key = key:gsub("/[^/]*$", "")
    claimed[base_key .. "/" .. W2P] = true
    claimed[base_key .. "/" .. P2W] = true
    claimed[base_key .. "/?"] = true
  end
  flow15.dissector(tvb, pinfo, tree)
  return true
end

----------------------------------------------------------------------------------------
-- Registration
----------------------------------------------------------------------------------------

local dlci_table = DissectorTable.get("btrfcomm.dlci")
local registered_dlcis = {}

local function register_dlcis()
  if dlci_table == nil then return end
  for _, d in ipairs(registered_dlcis) do dlci_table:remove(d, flow15) end
  registered_dlcis = {}
  for tok in string.gmatch(flow15.prefs.dlcis or "", "[^,%s]+") do
    local d = tonumber(tok)
    if d then
      dlci_table:add(d, flow15)
      registered_dlcis[#registered_dlcis + 1] = d
    end
  end
end

function flow15.prefs_changed()
  register_dlcis()
end

if dlci_table ~= nil then
  dlci_table:add_for_decode_as(flow15)
end

-- Service UUIDs learned from SDP. The exact string form Wireshark uses for 128-bit UUIDs
-- differs between versions, so register the common spellings. Each is guarded.
local ok_u, uuid_table = pcall(DissectorTable.get, "bluetooth.uuid")
if ok_u and uuid_table ~= nil then
  for _, u in ipairs(UUIDS) do
    local dashed = u[1]
    local plain = dashed:gsub("-", "")
    for _, s in ipairs({ dashed, dashed:upper(), plain, plain:upper() }) do
      pcall(function() uuid_table:add(s, flow15) end)
    end
  end
end

pcall(function() flow15:register_heuristic("btrfcomm", heuristic) end)
