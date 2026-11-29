-- Functional test of flow15-dissector.lua against a stub Wireshark Lua API
-- (flow15_wsmock.lua), so it runs without Wireshark. Run via test_flow15_decode.py
-- (LuaDissector test), which generates the parity vectors from flow15_decode.py, or:
--   lua tools/test_flow15_dissector.lua <vectors.tsv> tools/flow15-dissector.lua
-- vectors.tsv lines: direction TAB hex TAB NAME TAB k=v;k=v TAB unverified,fields
local vectors, dissector_path = arg[1], arg[2]
local here = (arg[0]:match("^(.*)[/\\]") or ".")
package.path = here .. "/?.lua;" .. package.path
local M = require("flow15_wsmock")
dofile(dissector_path)
local P = M.proto
local fails, checks = 0, 0
local function check(cond, msg) checks = checks + 1; if not cond then fails = fails + 1; print("FAIL: " .. msg) end end
local function unhex(h) h = h:gsub("%s", ""); return (h:gsub("..", function(x) return string.char(tonumber(x, 16)) end)) end
local function tohex(s) return (s:gsub(".", function(c) return string.format("%02x", c:byte()) end)) end

-- phone-side capture: p2p_dir 0 (sent) = P->W, 1 = W->P
local P2P = { ["P->W"] = 0, ["W->P"] = 1 }
local frameno = 0
local function run(hex, d, dlci, handle, fn)
  frameno = frameno + 1
  M.fieldvals["btrfcomm.dlci"] = dlci or 12
  M.fieldvals["bthci_acl.chandle"] = handle or 1
  local pinfo = M.pinfo(frameno, d and P2P[d] or -1)
  local tree = M.item("root")
  local ret = (fn or P.dissector)(M.Tvb(unhex(hex)), pinfo, tree)
  return tree.kids[1], pinfo, ret, tree
end
local function messages(root)
  local out = {}
  for _, k in ipairs(root.kids) do if k.field == "flow15.message" then out[#out + 1] = k end end
  return out
end
local function fieldmap(msg)
  local m, unv = {}, {}
  for _, k in ipairs(msg.kids) do
    if k.field and k.field ~= "flow15.opcode" and k.field ~= "flow15.length" then
      local name = k.field:sub(8)
      local v = k.value
      if k.kind == nil and type(v) == "string" and (name == "payload" or name == "data" or name == "body") then v = "hex:" .. tohex(v) end
      m[name] = tostring(v)
      if k.text and k.text:find("%(unverified%)") then unv[#unv + 1] = name end
    elseif k.label and k.label:find("<empty>") then
      m[k.label:match("^(%w+)")] = "hex:"
    end
  end
  for _, e in ipairs({ "direction", "layout" }) do
    if msg.text:find("%[" .. e .. " unverified%]") then unv[#unv + 1] = e end
  end
  table.sort(unv)
  return m, table.concat(unv, ",")
end

-- 1. parity with flow15_decode.py on every hand vector, one frame each (fresh streams)
P.init()
local n = 0
for line in io.lines(vectors) do
  n = n + 1
  local d, hex, name, kv, unv = line:match("^([^\t]*)\t([^\t]*)\t([^\t]*)\t([^\t]*)\t?(.*)$")
  local root, pinfo, ret = run(hex, d, 100 + n)
  check(ret == #hex / 2, name .. " consumed")
  local ms = messages(root)
  check(#ms == 1, name .. " one message")
  check(ms[1].text:find("^" .. name), name .. " name: " .. tostring(ms[1].text))
  local got, gunv = fieldmap(ms[1])
  for k, v in kv:gmatch("([%w_]+)=([^;]*)") do
    check(got[k] == v, string.format("%s.%s want %s got %s", name, k, v, tostring(got[k])))
  end
  check(gunv == unv, string.format("%s unverified want {%s} got {%s}", name, unv, gunv))
  check(#ms[1].experts == 0 or unv ~= "", name .. " unexpected expert: " .. (ms[1].experts[1] or {"",""})[2] or "")
  for _, e in ipairs(ms[1].experts) do
    check(e[1] == "flow15.unverified", name .. " unexpected expert " .. e[1] .. " " .. tostring(e[2]))
  end
  check(pinfo.cols.protocol == "Flow15" and pinfo.cols.info:find(name), name .. " info col: " .. pinfo.cols.info)
end
check(n == 18, "18 vectors")

-- 2. several messages in one frame
P.init()
local root, pinfo = run("1100000005" .. "0000" .. "0b0000000100", "P->W", 20)
check(#messages(root) == 2, "two messages in one frame")
check(pinfo.cols.info == "[P->W] HANDSHAKE_ACK version=5, ACTIVE_NETWORK_STATE WIFI metered=0", "info: " .. pinfo.cols.info)

-- 3. reassembly: TCP_WRITE of 10 bytes split over 3 frames, followed by a PING in the last
P.init()
M.reset()
local r1 = run("0300000007000a" .. "6162", "W->P", 30)
check(r1.kids[2] and r1.kids[2].field == "flow15.partial", "frame1 partial")
check(r1.kids[2].experts[1][1] == "flow15.partial.expert", "frame1 partial expert")
local r2, p2 = run("636465", "W->P", 30)
check(r2.kids[2].field == "flow15.continuation", "frame2 continuation")
-- other direction interleaved must not disturb
local rx = run("0600000007", "P->W", 30)
check(#messages(rx) == 1, "interleaved ACK")
local r3, p3 = run("6667686970" .. "0500000009", "W->P", 30)
local ms = messages(r3)
check(#ms == 2, "frame3 two messages, got " .. #ms)
check(fieldmap(ms[1]).payload == "hex:" .. tohex("abcdefghip"), "reassembled payload " .. tostring(fieldmap(ms[1]).payload))
check(M.sources[1] == "Reassembled Flow15", "reassembled data source")
check(p3.cols.info == "[W->P] TCP_WRITE sid=7 len=10, PING nonce=0x00000009", "info3 " .. p3.cols.info)

-- 3b. second pass (same frame numbers) reuses cached decisions
frameno = frameno - 4
local q1 = run("0300000007000a6162", "W->P", 30)
local q2 = run("636465", "W->P", 30)
local qx = run("0600000007", "P->W", 30)
local q3 = run("66676869700500000009", "W->P", 30)
check(q2.kids[2].field == "flow15.continuation", "pass2 continuation")
check(#messages(q3) == 2, "pass2 reassembled")

-- 4. split inside the length field
P.init()
local s1 = run("03000000", "W->P", 31)
local s2 = run("01000141", "W->P", 31)
check(#messages(s2) == 1 and fieldmap(messages(s2)[1]).payload == "hex:41", "split in header")

-- 5. unknown opcode -> error, then stream dead
P.init(); M.reset()
local u1 = run("0500000001" .. "7f00", "W->P", 32)
check(#messages(u1) == 1, "message before unknown")
check(M.experts[#M.experts] == "flow15.unknown_opcode", "unknown opcode expert")
M.reset()
local u2 = run("0500000002", "W->P", 32)
check(#messages(u2) == 0 and M.experts[1] == "flow15.dead", "stream dead after unknown")
local u3 = run("0500000002", "P->W", 32)
check(#messages(u3) == 1, "other direction still alive")

-- 6. reassembly disabled -> truncated expert
P.prefs.reassemble = false
P.init(); M.reset()
run("0300000007000a6162", "W->P", 33)
check(M.experts[1] == "flow15.truncated", "truncated expert when reassembly off")
P.prefs.reassemble = true

-- 7. value warnings / direction
P.init(); M.reset()
run("0b0000006302", "P->W", 34)
local c = 0; for _, e in ipairs(M.experts) do if e == "flow15.bad_value" then c = c + 1 end end
check(c == 2, "two bad_value for 0b 99 02")
M.reset(); run("0900000001000101", "P->W", 34)
check(M.experts[1] == "flow15.bad_value", "PULL_DATA nonzero")
M.reset(); run("0100000001010203040050 0000", "P->W", 35)
check(M.experts[#M.experts] == "flow15.wrong_direction", "TCP_OPEN from phone flagged")
M.reset(); run("110000000600 00", "P->W", 36)
local has = false; for _, e in ipairs(M.experts) do if e == "flow15.bad_value" then has = true end end
check(has, "HANDSHAKE_ACK version 6")
M.reset(); run("0a00000002fffe", "W->P", 37)
check(M.experts[#M.experts] == "flow15.bad_value", "invalid UTF-8 package (needs utf8 lib)")

-- 8. heuristic
P.init()
local H = M.heur["btrfcomm"]
check(H ~= nil, "heuristic registered")
local function heur(hex, d, dlci) local _, _, _, tree = run(hex, d, dlci, 9, function(t, p, tr) local ok = H(t, p, tr); return ok end); return tree end
local okc = 0
local function H2(hex, d, dlci)
  frameno = frameno + 1
  M.fieldvals["btrfcomm.dlci"] = dlci; M.fieldvals["bthci_acl.chandle"] = 9
  return H(M.Tvb(unhex(hex:gsub(" ", ""))), M.pinfo(frameno, P2P[d]), M.item("root"))
end
check(H2("00000010 0a0b0c0d", "W->P", 8) == false, "heur rejects data-layer u32 length prefix")
check(H2("41542b434d45523d", "W->P", 8) == false, "heur rejects AT command")
check(H2("0300000001000a 6162", "W->P", 40) == false, "heur rejects partial first frame")
check(H2("0b0000006300", "P->W", 40) == false, "heur rejects bad network type")
check(H2("1000000001000141", "W->P", 40) == true, "heur accepts HANDSHAKE_START")
check(H2("0300000001000a6162", "W->P", 40) == true, "heur follows claimed DLCI (partial)")
check(H2("6364656667686970", "W->P", 40) == true, "heur follows claimed DLCI (continuation)")
check(H2("1100000005 0000", "P->W", 40) == true, "heur claims reverse direction too")

-- 9. registration
local uu = M.tables["bluetooth.uuid"].entries
check(uu["e9dc66d5-e94f-4ba5-809d-cc5595eefa71"] == P and uu["E9DC66D5E94F4BA5809DCC5595EEFA71"] == P, "uuid registered")
check(M.tables["btrfcomm.dlci"].decode_as, "decode-as")
P.prefs.dlcis = "12, 0x0d"
P.prefs_changed()
check(M.tables["btrfcomm.dlci"].entries[12] == P and M.tables["btrfcomm.dlci"].entries[13] == P, "dlci pref")
P.prefs.dlcis = ""
P.prefs_changed()
check(M.tables["btrfcomm.dlci"].entries[12] == nil, "dlci pref removal")

-- 10. watch-side capture flips direction
P.prefs.capture_side = 2
P.init()
local _, pw = run("0500000001", "W->P", 50) -- p2p 1 = received on the watch = P->W
check(pw.cols.info:find("^%[P%->W%]"), "watch side flips direction: " .. pw.cols.info)
P.prefs.capture_side = 1

print(string.format("%d checks, %d failures", checks, fails))
os.exit(fails == 0 and 0 or 1)
