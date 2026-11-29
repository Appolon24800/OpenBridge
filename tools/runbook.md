# OpenBridge capture runbook (S0.5)

Goal: record Bluetooth HCI traffic + logcat on a **stock phone** (Google Play Services, Galaxy
Wearable, Watch6 plugin installed) while exercising the **stock Galaxy Watch 6 Classic**, one scenario
per session, into `captures/<date>_<scenario>/`.

All commands run on the Linux/macOS host from the workspace root. Set it once per terminal:

```sh
export OB=/home/appolon/.t3/scratch/2026-11-19-hello-do-you-think-with-7282a2b1
cd "$OB"
```

Host requirements: `adb` (Android platform-tools), `unzip`, Wireshark ≥ 3.6 with `tshark`
(`mergecap`/`capinfos` come with it and are used automatically when present).

Files in `tools/`:

| File | Purpose |
|---|---|
| `setup-tags.sh` | enable Wear log tags, size/clear log buffers, create session dir, stream logcat until Ctrl-C |
| `pull-capture.sh` | pull snoop log (direct or via bugreport), logcat, device state into the session dir |
| `mark.sh` | write a timeline marker (`OBMARK`) into the phone's logcat |
| `wear-tags.txt` | tag list (from `repos/wearos-research/docs/logging.md`) |
| `wear_register.lua` | Decode As registration + print silencer, appended to the upstream dissector |
| `notes-template.md` | per-session notes template (copied automatically) |
| `_common.sh` | shared shell helpers (sourced) |

Every script prints `-h` help. If several devices are attached, pass `-s SERIAL` or `export ANDROID_SERIAL=...`.

> **Privacy.** Captures contain notification text, contact names, account names, Bluetooth
> addresses and possibly tokens. A bugreport contains far more (the script deletes it after
> extraction unless `--keep-bugreport`). Keep `captures/` local; do not upload it anywhere.

---

## A. Phone preparation (once)

### A1. Developer options + USB debugging

Pixel / AOSP-like:
1. Settings → About phone → tap **Build number** 7×, enter PIN.
2. Settings → System → Developer options → **USB debugging** ON.

Samsung One UI:
1. Settings → About phone → Software information → tap **Build number** 7×, enter PIN.
2. Settings → Developer options → **USB debugging** ON.

Connect USB, accept the RSA prompt ("Always allow from this computer"), then:

```sh
adb devices
```

Expected: one line `<serial>	device`.

### A2. Bluetooth HCI snoop log (full, not filtered)

1. Developer options → **Enable Bluetooth HCI snoop log** → select **Enabled** (NOT "Enabled
   Filtered": filtered mode truncates RFCOMM payloads to headers). On Samsung it is an on/off switch: ON.
2. Toggle Bluetooth **off**, wait 5 s, **on** (the logger only starts on a Bluetooth stack start).
3. Verify:

```sh
adb shell getprop persist.bluetooth.btsnooplogmode
```

Expected `full`. Empty output is normal on some Samsung builds; then rely on the switch in the
UI. `filtered` or `disabled` means go back to step 1.

Facts that shape the procedure (AOSP `snoop_logger.cc`):
- Only **two files** exist: `btsnoop_hci.log` (current) and `btsnoop_hci.log.last`.
- The current file is rotated to `.last` after **65 535 packets** (`kDefaultBtSnoopMaxPacketsPerFile = 0xffff`)
  and on every Bluetooth stack start (BT toggle, reboot). A second rotation destroys the oldest data.
  → keep sessions short; pull after **every** session; use `pull-capture.sh --snapshot` inside long
  sessions (01, 08).
- The setting persists across reboots. Turn it off at the end of the campaign (section H).

### A3. Logger buffer size (persistent fallback)

Developer options → **Logger buffer sizes** → **16M**. (`setup-tags.sh` also runs `logcat -G 16M`;
this UI setting survives reboot.)

### A4. Clocks

Phone: Settings → date & time → automatic ON. Logcat (UTC, µs) and btsnoop (UTC, µs) both use the
phone clock, so they line up directly. `device-info.txt` records host vs phone time at each pull.

### A5. Baseline state "B0" (precondition for scenarios 02–10)

- Watch set up with this phone, connected, Galaxy Wearable shows **Connected**.
- Watch **Wi-Fi OFF** (watch: Settings → Connections → Wi-Fi → off). LTE model: mobile networks off.
  Otherwise the watch may use Wi-Fi/cloud instead of Bluetooth and the traffic is missing from HCI.
- Phone has internet (Wi-Fi or mobile data). Phone and watch within 1 m. No other BT devices connected
  to the phone (headphones, car): they flood the snoop log and use up the 65 535-packet budget.
- Galaxy Wearable → Watch settings → Notifications: phone notifications ON for all apps (enable
  **Shell** if listed, used by scenarios 03/04).
- Verbose tags persistent (B2) and phone rebooted once since.

---

## B. Verbose Wear log tags

Tags come from `tools/wear-tags.txt` (29 tags, copied from `repos/wearos-research/docs/logging.md`).
Mechanism: `Log.isLoggable(tag, level)` reads `persist.log.tag.<TAG>` then `log.tag.<TAG>`
(persist wins).

Recommended (once per campaign):

```sh
tools/setup-tags.sh --persist --tags-only
adb reboot
```

Why: `log.tag.*` is **cleared on every reboot**, and many apps (including GMS) read
`Log.isLoggable` once when a class loads and cache it, so tags set while the app runs often have no
effect until the process restarts. `persist.log.tag.*` survives reboot, and a reboot restarts every process.

Without persistence (current boot only; for apps that re-check):

```sh
tools/setup-tags.sh --tags-only
```

Manual equivalent (copy-paste):

```sh
for t in $(sed -e 's/#.*//' -e '/^ *$/d' tools/wear-tags.txt); do adb shell setprop "log.tag.$t" V; done
adb shell getprop | grep -E '^\[(persist\.)?log\.tag\.'
```

Caveats:
- A leftover `persist.log.tag.<TAG>` with a lower level overrides `log.tag.<TAG>`. The script warns about it.
- Samsung apps (Galaxy Wearable, Watch6 plugin) use their own tags that are not in this list. That is why
  logcat is captured **unfiltered**, and the Wear-only view is derived afterwards (`logcat.wear.log`).
- Undo: section H.

---

## C. Logcat capture

`setup-tags.sh <scenario>` does all of this in one step:
1. re-applies the tags (non-persistent; add `-p` for persistent) and checks the snoop mode;
2. `logcat -b main -b system -b crash -b events -G 16M` (ring buffer size per buffer);
3. `logcat -c` (clear; skip with `-n`);
4. creates `captures/<YYYY-MM-DD>_<scenario>/` (or `_r02`, `_r03` … if it exists) with `notes.md`
   and `session.env` (start time);
5. writes marker `OBMARK session-start <scenario>`;
6. streams `logcat -v threadtime -v year -v UTC -v usec` (all tags) to `logcat.log` until **Ctrl-C**.
   If USB drops or the phone reboots it waits and resumes (gap marked with `### OB` lines).

Terminal A:

```sh
tools/setup-tags.sh 03-notification-receive
```

Terminal B (markers during the scenario):

```sh
tools/mark.sh "03 T+5 posting notification"
```

Manual equivalent (no script):

```sh
adb logcat -b main -b system -b crash -b events -G 16M
adb logcat -b main -b system -b crash -b events -c
adb logcat -b main -b system -b crash -b events -v threadtime -v year -v UTC -v usec > logcat.log
```

Tag-filtered stream only (loses Samsung tags; not recommended): `tools/setup-tags.sh -f <scenario>`.
Equivalent filterspec: `adb logcat ... OBMARK:V Wear_Transport:V WearableService:V ... '*:S'`.

---

## D. Pulling the HCI snoop log

```sh
tools/pull-capture.sh 03-notification-receive
```

What it does (into the newest `captures/*_03-notification-receive[_rNN]/`):

1. Direct pull of `/data/misc/bluetooth/logs/btsnoop_hci.log{,.last}` (AOSP) or
   `/data/log/bt/btsnoop_hci.log{,.last}` (Samsung). This only works on rooted/userdebug builds.
2. Otherwise `adb bugreport` (1–4 min; keep the phone unlocked and connected). The snoop files are inside
   the zip at `FS/data/misc/bluetooth/logs/` (Samsung: `FS/data/log/bt/`), extracted to
   `raw/<UTC>/bugreport/…`, zip deleted.
3. `hci.log` ← current file, `hci.prev.log` ← `.last`, `hci.merged.pcapng` (if `mergecap`).
   It **warns** if `hci.log` starts after the session start (rotation happened → the earlier part is in
   `hci.prev.log`; anything before that is lost → repeat the session shorter or use `--snapshot`).
4. `logcat.device-dump.log` (on-device buffers), `logcat.wear.log` (Wear tags + `OBMARK` + gap lines),
   `marks.log`, `device-info.txt` (build, snoop mode, package versions of Galaxy Wearable / Watch6 plugin /
   GMS / Play Store, tag props, bonded devices), `dumpsys-bluetooth.txt`, `dumpsys-wearable.txt`,
   `SHA256SUMS`.

Mid-session safety copy (no finalize; repeat as often as needed):

```sh
tools/pull-capture.sh --snapshot 01-initial-setup-full
```

### D1. Manual equivalents

```sh
adb bugreport bugreport.zip
unzip -Z1 bugreport.zip | grep btsnoop
unzip -o bugreport.zip 'FS/data/misc/bluetooth/logs/*' -d br
```

Rooted/userdebug only:

```sh
adb pull /data/misc/bluetooth/logs/btsnoop_hci.log
```

### D2. Checks

```sh
capinfos -c -a -e captures/<session>/hci.log
```

Packet count near 65 535 → a rotation is imminent or has happened. Look at `hci.prev.log` too.

### D3. Samsung fallback (bugreport has no btsnoop entry)

Phone dialer: `*#9900#` → **Copy to sdcard (include CP Ramdump)**. Then:

```sh
adb pull /sdcard/log/ captures/<session>/raw/sysdump/
find captures/<session>/raw/sysdump -name 'btsnoop_hci*'
cp captures/<session>/raw/sysdump/<path>/btsnoop_hci.log captures/<session>/hci.log
```

---

## E. Wireshark: Wear dissector, RFCOMM decode, export

### E1. Install the dissector (once; re-run after upstream changes)

`wear_dissector.lua` registers no port/UUID, so `tools/wear_register.lua` is appended to it. The add-on
makes "Wear" selectable in Decode As for RFCOMM and silences the upstream per-packet `print()`
(which would corrupt `tshark` stdout; set `OB_WEAR_DEBUG=1` to keep it).

Linux / macOS:

```sh
mkdir -p ~/.local/lib/wireshark/plugins
cat repos/wearos-research/tools/wear_dissector.lua tools/wear_register.lua > ~/.local/lib/wireshark/plugins/wear_dissector.lua
```

Windows (PowerShell, from the workspace root):

```powershell
New-Item -ItemType Directory -Force "$env:APPDATA\Wireshark\plugins" | Out-Null
Get-Content repos\wearos-research\tools\wear_dissector.lua, tools\wear_register.lua | Set-Content "$env:APPDATA\Wireshark\plugins\wear_dissector.lua"
```

Verify: Help → About Wireshark → Folders shows "Personal Lua Plugins". The Plugins tab lists
`wear_dissector.lua`. Or:

```sh
tshark -G plugins | grep -i wear
tshark -G protocols | grep -i '^Wear'
```

After editing: Analyze → Reload Lua Plugins (Ctrl+Shift+L). The display filter name is `wear`.

### E2. Find the data-layer RFCOMM channel

The Wear data layer uses RFCOMM service UUID `5e8945b0-9525-11e3-a5e2-0800200c9a66` (watch is server).
Other known UUIDs to note if seen: Flow `fafbdd20-83f0-4389-addf-917ac9dae5b2`, Flow15
`6a1eafb1-61c0-42a0-8bb0-a336fb1c3f00` (phone is server; Pixel-watch form, per field captures)
and `e9dc66d5-e94f-4ba5-809d-cc5595eefa71` (phone is server; Samsung form, recovered from the
Watch6 plugin — expect THIS one on a Galaxy Watch 6; see docs/tethering/dossier.md §2.3 and
tools/flow15-decode.md).

1. From SDP (present when the connection is set up inside the capture: 01, 02):

```sh
tshark -r captures/<session>/hci.log -Y btsdp -V | grep -i -n -A40 '5e8945b0'
```

Read the "RFCOMM … Channel" value in the Protocol Descriptor List of that record.

2. By volume (always works): list RFCOMM DLCIs/channels with payload, busiest first:

```sh
tshark -r captures/<session>/hci.log -Y 'btrfcomm.len > 0' -T fields -e btrfcomm.channel -e btrfcomm.dlci | sort | uniq -c | sort -rn
```

DLCI = channel × 2 + direction bit. `btrfcomm.dlci` may print in hex; convert with `printf '%d\n' 0x12`.
Confirm in the GUI: payloads on the right DLCI start with a 4-byte big-endian length followed by protobuf.

### E3. Decode as Wear

GUI: open `hci.log` → filter `btrfcomm.channel == <N>` → right-click a packet → **Decode As…** → the row
shows "RFCOMM Channel N (direction: d)" → set **Current** to **WEAR** → OK (Save to keep it). If both
directions use different DLCIs, add one row per DLCI. Filter `wear` to show decoded frames.

Protobuf readability: Edit → Preferences → Protocols → ProtoBuf → enable "Try to dissect all undefined
length-delimited fields as string" and "Try to show all possible field types for each undefined field".

Known limitation of the upstream dissector: no reassembly. A message split across several RFCOMM frames
decodes correctly only in its first frame; continuation frames show garbage lengths. Use the raw export
(E4) for exact bytes.

### E4. Export

Into `captures/<session>/export/` (create it with `mkdir -p captures/<session>/export`).

Decoded protobuf (GUI): filter `wear` → File → Export Packet Dissections → As JSON… → Displayed → save
as `export/wear.json`.

Decoded protobuf (CLI). Replace `<DLCI>` with a decimal value; repeat `-d` once per DLCI:

```sh
tshark -r captures/<session>/hci.log -d 'btrfcomm.dlci==<DLCI>,wear' -o protobuf.try_dissect_as_string:TRUE -o protobuf.show_all_types:TRUE -Y wear -T json > captures/<session>/export/wear.json
```

Same as text tree:

```sh
tshark -r captures/<session>/hci.log -d 'btrfcomm.dlci==<DLCI>,wear' -Y wear -V > captures/<session>/export/wear.txt
```

If tshark rejects an `-o protobuf.*` option on your version, drop that option.

Raw RFCOMM byte stream for S1.2 unit tests. Run this WITHOUT `-d`, so the payload stays in `data.data`;
`hci_h4.direction` 0 = phone→controller (sent), 1 = received:

```sh
tshark -r captures/<session>/hci.log -Y 'btrfcomm.dlci == <DLCI> && btrfcomm.len > 0' -T fields -E header=y -e frame.number -e frame.time_epoch -e hci_h4.direction -e data.data > captures/<session>/export/rfcomm-dlci<DLCI>.tsv
```

Correlate with logcat: `frame.time_epoch` is UTC. Lines in `logcat.log` / `marks.log` carry UTC with µs.

### E5. Decode without Wireshark: `tools/datalayer_trace.py`

`tools/datalayer_trace.py` reads the data-layer RFCOMM channel (DLCI 20) of an HCI snoop log, or a
`*.frames.csv` written by OpenBridge and the testserver, and prints one line per message. Python 3 only.

```sh
# Stock phone capture. The S21 wrote local time into its snoop log, hence the offset.
python3 tools/datalayer_trace.py --snoop captures/2026-11-27_stock-transfer/hci.log --time-offset -1 \
    --kinds connect,sync_start,set_data_item,rpc
# OpenBridge session dump pulled from the phone (files/sessions/).
python3 tools/datalayer_trace.py --csv 20261128-181345_rfcomm_s01.frames.csv --path capabilities
# Payload of the kept messages: hex and text, or a protobuf tree when it parses as one.
python3 tools/datalayer_trace.py --snoop hci.log --path '/wcs_extension/internal/connection' --payload
```

`--side watch` is for a snoop log recorded on the watch. `--json` prints the decoded fields. Compare one
known event with the phone's logcat once per phone and keep the resulting `--time-offset` in the session's
`notes.md`. Self-tests: `python3 -m unittest tools/test_datalayer_trace.py`.

A WearableService dump lists a node's capabilities and trusted peers
(`97-CapabilityService`, `10-TrustedPeersService`). The saved dumps from the watch and from a stock phone
start with `SERVICE com.google.android.gms/.wearable.service.WearableService`. The command that produced
them was not recorded. `adb shell dumpsys activity service com.google.android.gms/.wearable.service.WearableService > dumpsys-wearable.txt`
matches that header and has not been confirmed. Confirm it at the next session and drop this sentence.

---

## F. Capture checklist

Rules for every session:
- One scenario per session. Terminal A runs `setup-tags.sh <scenario>` for the whole session; terminal B
  runs `mark.sh` and the scenario's `adb` commands.
- **T+0** = the first `mark.sh` of the scenario. Do each step at its T+ (±2 s). If a screen is not ready,
  wait for it, then mark when you act. Every step below that has a marker text: run
  `tools/mark.sh "<text>"` **at the moment you act**.
- End: Ctrl-C in terminal A → `tools/pull-capture.sh <scenario>` → fill in `notes.md` (watch firmware,
  deviations).
- Unique strings (`OB03-…`) are plaintext in HCI (BT link encryption is below HCI). Search for them with
  Wireshark filter `frame contains "OB03"` to find the message carrying them.

### 01-initial-setup-full

- **Documents:** complete first pairing: BR/EDR + BLE discovery, SSP pairing, SDP, all RFCOMM services,
  data-layer handshake, Samsung setup channels, Google account transfer (`Wear_AccountMatching`,
  `Wear_PlaySetup`), consent/TOS sync (`wearable.TOS`, `wearable.Consents`).
- **Precondition:**
  - The watch is **factory reset** (watch: Settings → General → Reset → Reset; takes ~3 min). It shows
    the language screen.
  - Phone: the old pairing is removed. Galaxy Wearable → ⋮ → Disconnect/remove the watch, and phone
    Settings → Bluetooth → watch → Unpair/Forget. Galaxy Wearable and the Watch6 plugin are updated
    beforehand (record in notes whether the plugin was pre-installed).
  - Snoop full, tags persistent, phone rebooted (A2/B). No other BT device connected.
  - Watch Wi-Fi cannot be configured before setup. Decline Wi-Fi transfer if asked, note it.
- **Actions:**

| T+ | Action | Marker text |
|---|---|---|
| — | Terminal A: `tools/setup-tags.sh 01-initial-setup-full` | — |
| 0 | start | `01 T+0 start` |
| 10 | Watch: select language, tap through to "Install Galaxy Wearable on phone" screen | `01 T+10 watch language` |
| 30 | Phone: open Galaxy Wearable → Start → pick "Galaxy Watch6 Classic (XXXX)" | `01 T+30 phone start pairing` |
| ~45 | Pairing code shown: check it matches, tap Pair/Confirm on phone, ✓ on watch | `01 pairing confirmed` |
| — | Plugin install / permissions on phone: accept each | `01 plugin permissions done` |
| — | Terms/consents: accept the required ones only, note optional ones in notes | `01 terms accepted` |
| — | Terminal B: `tools/pull-capture.sh --snapshot 01-initial-setup-full` (takes ~2 min; keep going) | `01 snapshot 1` |
| — | Google account: "Copy account" to watch, confirm screen lock on phone | `01 google account copied` |
| — | Samsung account: sign in if forced, else Skip (note which) | `01 samsung account step` |
| — | Restore/backup: "Don't restore"/"Set up as new". App updates on watch: "Later"/skip | `01 restore skipped` |
| — | Watch shows watch face; Galaxy Wearable home shows Connected | `01 setup complete` |
| +120 | Leave both idle for 120 s after "setup complete" | `01 idle end` |

- Then Ctrl-C, `tools/pull-capture.sh 01-initial-setup-full`. A rotation warning is likely here: both files
  plus the `raw/` snapshot cover it. Note any gap in `notes.md`.

### 02-reconnect-after-reboot

- **Documents:** reconnection of an already-bonded watch: paging, link-key auth/encryption, SDP, RFCOMM
  open, data-layer re-handshake and resync. Part B: the phone-side Bluetooth restart.
- **Precondition:** B0, connected ≥ 5 min, both idle.
- **Actions:**

| T+ | Action | Marker text |
|---|---|---|
| 0 | start | `02 T+0 start` |
| 10 | Watch: press and hold Home key → Power menu → Restart → confirm | `02 T+10 watch restart tapped` |
| ~70 | Watch face visible again | `02 watch face back` |
| — | Galaxy Wearable shows Connected (refresh by opening the app) | `02 connected` |
| +120 | Idle 120 s after "connected" | `02 part A end` |
| +130 | Part B. Phone: Bluetooth OFF (quick settings) | `02 phone bt off` |
| +140 | Phone: Bluetooth ON | `02 phone bt on` |
| — | Galaxy Wearable shows Connected | `02 reconnected B` |
| +60 | Idle 60 s | `02 end` |

- The phone BT toggle rotates the snoop log: part A ends up in `hci.prev.log`. The rotation warning is
  **expected** here. Use `hci.merged.pcapng` or open both files.

### 03-notification-receive

- **Documents:** phone → watch notification push (`/wearable/notification`-type data item or message,
  `WearNotification` logs), watch acknowledgement.
- **Precondition:** B0. Phone screen **off** (press power). Watch screen off, not touched. Galaxy Wearable
  forwards Shell notifications. If Shell is not listable, use the fallback.
- **Actions:**

| T+ | Action | Marker text |
|---|---|---|
| 0 | start | `03 T+0 start` |
| 5 | Terminal B: `adb shell "cmd notification post -t 'OpenBridge 03' ob03 'OB03-RECV-1'"` | `03 T+5 posted OB03-RECV-1` |
| 5–30 | Watch vibrates/shows it: do not touch | `03 watch shows notification` (when seen) |
| 30 | Second one: `adb shell "cmd notification post -t 'OpenBridge 03' ob03b 'OB03-RECV-2'"` | `03 T+30 posted OB03-RECV-2` |
| 60 | end (leave both notifications in place; they are cleared in 04's precondition) | `03 T+60 end` |

- Fallback if Shell notifications are not forwarded: at T+5 / T+30 send an SMS with text `OB03-RECV-1`
  / `OB03-RECV-2` from a second phone. Note this in notes.md.

### 04-notification-dismiss

- **Documents:** dismissal sync in both directions (watch → phone and phone → watch).
- **Precondition:** B0. All phone notifications cleared before the session. Phone screen off.
- **Actions:**

| T+ | Action | Marker text |
|---|---|---|
| 0 | start | `04 T+0 start` |
| 5 | `adb shell "cmd notification post -t 'OpenBridge 04' ob04a 'OB04-DISMISS-WATCH'"` | `04 T+5 posted A` |
| 20 | Watch: wake, open notifications, swipe OB04-DISMISS-WATCH away | `04 T+20 dismissed A on watch` |
| 40 | Phone: wake, check whether A is gone from the shade (note result), screen off | `04 T+40 phone checked A` |
| 60 | `adb shell "cmd notification post -t 'OpenBridge 04' ob04b 'OB04-DISMISS-PHONE'"` | `04 T+60 posted B` |
| 75 | Phone: unlock, swipe OB04-DISMISS-PHONE away in the shade | `04 T+75 dismissed B on phone` |
| 90 | Watch: open notifications, check whether B is gone (note result) | `04 T+90 watch checked B` |
| 120 | end | `04 T+120 end` |

### 05-notification-action

- **Documents:** notification actions and RemoteInput (reply) from watch → phone, action result/update
  phone → watch.
- **Precondition:** B0. A second phone that can send SMS to the stock phone. Default SMS app on the stock
  phone is Google Messages or Samsung Messages (note which). Its conversation with the second phone was
  read before the session. Phone screen off.
- **Actions:**

| T+ | Action | Marker text |
|---|---|---|
| 0 | start | `05 T+0 start` |
| 5 | Second phone: send SMS `OB05-ACTION-READ` | `05 T+5 sms A sent` |
| 20 | Watch: open the notification → tap **Mark as read** | `05 T+20 mark as read tapped` |
| 40 | Phone: wake, check A is gone/marked read (note), screen off | `05 T+40 phone checked A` |
| 60 | Second phone: send SMS `OB05-ACTION-REPLY` | `05 T+60 sms B sent` |
| 75 | Watch: open notification → **Reply** → pick a quick response (e.g. "OK") → send | `05 T+75 reply sent` |
| 100 | Second phone: confirm the reply arrived (note exact text) | `05 T+100 reply received` |
| 130 | end | `05 T+130 end` |

### 06-media-play-pause-next

- **Documents:** media session state phone → watch (`/wearable/media`-type), transport commands
  watch → phone (`/wearable/media/command`-type), metadata/artwork transfer on track change.
- **Precondition:** B0. A local music player on the phone with ≥ 3 local tracks (no streaming, to keep
  noise low), playback **paused** on track 1. Galaxy Wearable → Watch settings → Advanced features →
  Media controller → auto-launch ON (note setting).
- **Actions:**

| T+ | Action | Marker text |
|---|---|---|
| 0 | start | `06 T+0 start` |
| 5 | `adb shell cmd media_session dispatch play` | `06 T+5 phone play` |
| 15 | Watch: wake; open Media controller if it did not auto-open | `06 T+15 watch controller open` |
| 20 | Watch: tap **Pause** | `06 T+20 watch pause` |
| 30 | Watch: tap **Play** | `06 T+30 watch play` |
| 40 | Watch: tap **Next** | `06 T+40 watch next` |
| 55 | `adb shell cmd media_session dispatch pause` | `06 T+55 phone pause` |
| 65 | `adb shell cmd media_session dispatch play` | `06 T+65 phone play` |
| 75 | `adb shell cmd media_session dispatch next` | `06 T+75 phone next` |
| 90 | Watch: tap **Pause** | `06 T+90 watch pause` |
| 100 | end | `06 T+100 end` |

### 07-volume-up-down

- **Documents:** remote volume commands watch → phone, volume state phone → watch.
- **Precondition:** as 06. Music volume at a mid level. Read it:

```sh
adb shell cmd media_session volume --stream 3 --get
```

- **Actions:**

| T+ | Action | Marker text |
|---|---|---|
| 0 | start | `07 T+0 start` |
| 5 | `adb shell cmd media_session dispatch play` | `07 T+5 play` |
| 15 | Watch: Media controller open, tap volume icon | `07 T+15 volume ui` |
| 20, 22, 24 | Watch: tap **+** once each (3 steps) | `07 T+20 vol up x3` |
| 30, 32, 34 | Watch: tap **−** once each (3 steps) | `07 T+30 vol down x3` |
| 40 | Watch: rotate bezel 3 clicks clockwise | `07 T+40 bezel up 3` |
| 50 | Phone: `adb shell input keyevent KEYCODE_VOLUME_UP` twice | `07 T+50 phone vol up x2` |
| 60 | Phone: `adb shell input keyevent KEYCODE_VOLUME_DOWN` twice | `07 T+60 phone vol down x2` |
| 70 | Read volume again (command above), write both values in notes.md | `07 T+70 volume read` |
| 75 | `adb shell cmd media_session dispatch pause` | `07 T+75 pause` |
| 85 | end | `07 T+85 end` |

### 08-tethering-idle-then-active

- **Documents:** how the watch gets internet through the phone over Bluetooth: idle keep-alives, then
  connection setup and data transfer when the watch browses (input for S0.6/S4.1).
- **Precondition:** B0 (watch Wi-Fi OFF, LTE off). A browser installed on the watch **before** the
  session (e.g. Samsung Internet from the watch Play Store). Note the app and version. Close all watch apps.
  Phone screen off.
- **Actions:**

| T+ | Action | Marker text |
|---|---|---|
| 0 | start; do not touch anything | `08 T+0 idle start` |
| 120 | Watch: wake, open the browser | `08 T+120 browser open` |
| 130 | Open `http://example.com` (plain HTTP: if the proxy path is unencrypted, "Example Domain" is searchable in HCI) | `08 T+130 example.com` |
| 160 | Open `http://neverssl.com` | `08 T+160 neverssl` |
| 190 | Open `https://www.wikipedia.org` | `08 T+190 wikipedia https` |
| 220 | Terminal B: `tools/pull-capture.sh --snapshot 08-tethering-idle-then-active` | `08 T+220 snapshot` |
| 230 | Watch: close browser, screen off | `08 T+230 browser closed` |
| 290 | end (60 s idle after activity) | `08 T+290 end` |

- In Wireshark: `frame contains "Example Domain"` and `frame contains "example.com"`.

### 09-watch-app-update-check

- **Documents:** watch Play Store traffic proxied through the phone (watch → internet path) and any
  phone-side companion involvement.
- **Precondition:** B0. Watch Play Store signed in. No downloads pending.
- **Actions:**

| T+ | Action | Marker text |
|---|---|---|
| 0 | start | `09 T+0 start` |
| 10 | Watch: open **Play Store** | `09 T+10 play store open` |
| 20 | Scroll to **Manage apps** (or **Apps on your watch**) → **Updates** / **Check for updates** | `09 T+20 check updates` |
| 60 | Note the result (number of updates offered). Do **not** install. | `09 T+60 result seen` |
| 70 | Watch: back out, screen off | `09 T+70 closed` |
| 100 | end | `09 T+100 end` |

### 10-watch-firmware-update-check

- **Documents:** firmware update check initiated from the phone (Galaxy Wearable ↔ watch ↔ Samsung servers)
  and from the watch. Important for firmware-churn tracking (H5).
- **Precondition:** B0. Record the current watch firmware (watch: Settings → About watch → Software
  information) in notes.md **before** starting.
- **Actions:**

| T+ | Action | Marker text |
|---|---|---|
| 0 | start | `10 T+0 start` |
| 10 | Phone: Galaxy Wearable → Watch settings → **Watch software update** | `10 T+10 phone update screen` |
| 20 | Tap **Download and install** (it checks first) | `10 T+20 phone check` |
| 50 | Note the result. If an update is offered, do **not** download: press Back. | `10 T+50 phone result` |
| 90 | Watch: Settings → **Software update** → **Download and install** | `10 T+90 watch check` |
| 120 | Note the result. Do **not** install: press Back. | `10 T+120 watch result` |
| 150 | end | `10 T+150 end` |

---

## G. File naming and layout

```
captures/
  <YYYY-MM-DD>_<scenario>[_rNN]/   e.g. 2026-11-20_03-notification-receive, ..._r02 for a repeat
    hci.log                 btsnoop (current file at final pull)
    hci.prev.log            btsnoop .last (rotated); may hold the session start
    hci.merged.pcapng       prev+current, if mergecap present
    hci.capinfos.txt        if capinfos present
    logcat.log              full live stream (UTC, µs), "### OB" lines mark stream gaps
    logcat.wear.log         Wear tags + OBMARK only
    logcat.device-dump.log  on-device buffers at pull time (covers gaps)
    marks.log               OBMARK lines = timeline
    notes.md                filled in by you (template: tools/notes-template.md)
    session.env             scenario, start/stop UTC, logcat format
    device-info.txt         build, snoop mode, app versions, tag props, bonded devices
    dumpsys-bluetooth.txt, dumpsys-wearable.txt
    raw/<YYYYMMDDTHHMMSSZ>/ unmodified pulls (one dir per pull/snapshot, never overwritten)
    export/                 your Wireshark exports (section E4)
    SHA256SUMS
```

`<date>` is the host local date when `setup-tags.sh` created the session. Every other timestamp is UTC.
`pull-capture.sh <scenario>` always targets the newest session of that scenario. To target an older
session, pass its directory instead.

---

## H. End of campaign (undo)

```sh
tools/setup-tags.sh --reset
adb reboot
```

Then turn the snoop log off: Developer options → Enable Bluetooth HCI snoop log → Disabled, and
Logger buffer sizes back to default.
