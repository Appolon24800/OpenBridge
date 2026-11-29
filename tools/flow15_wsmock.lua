-- Minimal Wireshark Lua API stub used by test_flow15_dissector.lua (not a plugin; do not install).
local M = {}
base = { DEC = 1, HEX = 2, DEC_HEX = 3 }
expert = { group = { MALFORMED = 1, PROTOCOL = 2, REASSEMBLE = 3, COMMENTS_GROUP = 4 },
           severity = { CHAT = 1, NOTE = 2, WARN = 3, ERROR = 4 } }

-- ByteArray
local BA = {}; BA.__index = BA
local function ba(s) return setmetatable({ s = s }, BA) end
function BA:len() return #self.s end
function BA:get_index(i) assert(i >= 0 and i < #self.s, "get_index oob " .. i); return self.s:byte(i + 1) end
function BA:subset(o, n) assert(o >= 0 and o + n <= #self.s, "subset oob"); return ba(self.s:sub(o + 1, o + n)) end
function BA:tvb(name) M.sources[#M.sources + 1] = name; return M.Tvb(self.s) end
BA.__concat = function(a, b) return ba(a.s .. b.s) end
ByteArray = { new = function(h) return ba((h or ""):gsub("%s", ""):gsub("..", function(x) return string.char(tonumber(x, 16)) end)) end }
M.ba = ba

-- Tvb / TvbRange
local R = {}; R.__index = R
local T = {}; T.__index = T
function M.Tvb(s) return setmetatable({ s = s }, T) end
function T:len() return #self.s end
function T:bytes() return ba(self.s) end
T.__call = function(self, o, n)
  o = o or 0; n = n or (#self.s - o)
  assert(o >= 0 and n >= 0 and o + n <= #self.s and (n > 0 or o < #self.s), "tvb range oob " .. o .. "," .. n)
  return setmetatable({ s = self.s:sub(o + 1, o + n), off = o, len = n }, R)
end
function R:uint() local v = 0; for i = 1, #self.s do v = v * 256 + self.s:byte(i) end; return v end
function R:int() local v = self:uint(); if v >= 2 ^ (8 * #self.s - 1) then v = v - 2 ^ (8 * #self.s) end; return math.tointeger(v) or v end
function R:ipv4() local b = { self.s:byte(1, 4) }; return table.concat(b, ".") end
function R:string() return self.s end
function R:raw() return self.s end
function R:bytes() return ba(self.s) end

-- Tree
local I = {}; I.__index = I
local function item(label) return setmetatable({ label = label, kids = {}, experts = {}, gen = false }, I) end
function I:add(a, b, c)
  local it
  if getmetatable(a) == R then it = item(b)  -- text item
  else
    local fld = a
    local val = c
    if val == nil and getmetatable(b) == R then
      local k = fld.kind
      if k == "uint" then val = b:uint() elseif k == "int" then val = b:int()
      elseif k == "ipv4" then val = b:ipv4() elseif k == "string" then val = b:string()
      elseif k == "bytes" then val = b.s end
    end
    it = item(fld.abbr); it.value = val; it.field = fld.abbr
  end
  self.kids[#self.kids + 1] = it
  return it
end
function I:set_text(t) self.text = t end
function I:append_text(t) self.text = (self.text or "") .. t end
function I:set_generated() self.gen = true; return self end
function I:add_proto_expert_info(e, msg) self.experts[#self.experts + 1] = { e.abbr, msg }; M.experts[#M.experts + 1] = e.abbr end
M.item = item

-- Proto / fields / prefs
ProtoField = {}
local kinds = { uint8 = "uint", uint16 = "uint", uint32 = "uint", int32 = "int", ipv4 = "ipv4",
                string = "string", bytes = "bytes", none = "none" }
for k, kind in pairs(kinds) do ProtoField[k] = function(abbr) return { abbr = abbr, kind = kind } end end
ProtoExpert = { new = function(abbr) return { abbr = abbr } end }
Pref = { enum = function(_, d) return { default = d } end, bool = function(_, d) return { default = d } end,
         string = function(_, d) return { default = d } end }
function Proto(name, desc)
  local p = { name = name, desc = desc, prefs_store = {} }
  p.prefs = setmetatable({}, { __newindex = function(t, k, v) rawset(t, k, v.default) end })
  function p:register_heuristic(list, fn) M.heur[list] = fn end
  M.proto = p
  return p
end

-- Field extractors: values set per call via M.fieldvals
Field = { new = function(name) return function() local v = M.fieldvals[name]; if v == nil then return end; return { value = v } end end }
local tables = {}
DissectorTable = { get = function(name)
  if not tables[name] then tables[name] = { entries = {}, decode_as = false,
    add = function(self, k, p) self.entries[k] = p end,
    remove = function(self, k) self.entries[k] = nil end,
    add_for_decode_as = function(self) self.decode_as = true end } end
  return tables[name]
end }
M.tables = tables
M.heur = {}
M.fieldvals = {}
M.sources = {}
M.experts = {}

function M.reset() M.sources = {}; M.experts = {} end
function M.pinfo(num, p2p) return { number = num, p2p_dir = p2p, visited = false,
  cols = { protocol = "", info = "" } } end
return M
