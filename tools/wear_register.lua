-- OpenBridge add-on for repos/wearos-research/tools/wear_dissector.lua
--
-- Not a standalone plugin. It is APPENDED to wear_dissector.lua when installing
-- (see tools/runbook.md, section E), because it needs the global `wear_protocol`
-- that file defines. Upstream file stays untouched.
--
-- What it adds:
--   1. Registers the "Wear" protocol for Decode As on the RFCOMM DLCI table, so it
--      shows up in Analyze > Decode As (field "RFCOMM Channel") and works with
--      tshark -d btrfcomm.dlci==<DLCI>,wear
--   2. Silences the upstream dissector's per-packet print() calls (they corrupt
--      tshark -T json/-T fields output on stdout). Set OB_WEAR_DEBUG=1 to keep them.

if wear_protocol == nil then
  error("wear_register.lua: wear_protocol not defined; append this file to wear_dissector.lua")
end

local rfcomm_dlci = DissectorTable.get("btrfcomm.dlci")
if rfcomm_dlci ~= nil then
  rfcomm_dlci:add_for_decode_as(wear_protocol)
end

if os.getenv("OB_WEAR_DEBUG") == nil then
  local upstream = wear_protocol.dissector
  wear_protocol.dissector = function(buffer, pinfo, tree)
    local saved_print = print
    print = function() end
    local ok, err = pcall(upstream, buffer, pinfo, tree)
    print = saved_print
    if not ok then error(err) end
  end
end
