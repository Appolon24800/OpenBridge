#!/bin/sh
# pull-capture.sh: pull the HCI snoop log (+ .last), logcat and device state from the
# phone into captures/<date>_<scenario>/ (see tools/runbook.md sections D and G).
set -eu

PROG=pull-capture.sh
TOOLS_DIR=$(cd "$(dirname "$0")" && pwd)
. "$TOOLS_DIR/_common.sh"

usage() {
    cat <<EOF
Usage: $PROG [options] <scenario | session-dir>

Pulls into the newest captures/*_<scenario>[_rNN]/ (created by setup-tags.sh;
created here if none exists) or into the given session directory:
  raw/<UTC>/            unmodified files from the phone (never overwritten)
  hci.log               btsnoop_hci.log at pull time (current file)
  hci.prev.log          btsnoop_hci.log.last (rotated file), if present
  hci.merged.pcapng     prev+current merged (only if mergecap is installed)
  logcat.log            live stream from setup-tags.sh (or the device dump)
  logcat.device-dump.log, logcat.wear.log, marks.log
  device-info.txt, dumpsys-bluetooth.txt, dumpsys-wearable.txt, notes.md, SHA256SUMS

Options:
  -s SERIAL         adb serial (default: \$ANDROID_SERIAL or the only device)
  --snapshot        only pull the snoop files into raw/<UTC>/ (mid-session
                    safety copy before the 65535-packet rotation); no finalize
  --direct-only     never fall back to 'adb bugreport' (needs root/userdebug)
  --keep-bugreport  keep raw/<UTC>/bugreport.zip (default: delete after
                    extraction; it is large and full of personal data)
  -h, --help        this help
EOF
}

SNAPSHOT=0
DIRECT_ONLY=0
KEEP_BR=0
TARGET=

while [ $# -gt 0 ]; do
    case $1 in
        -s) [ $# -ge 2 ] || die "-s needs a serial"; ADB_SERIAL=$2; shift ;;
        --snapshot) SNAPSHOT=1 ;;
        --direct-only) DIRECT_ONLY=1 ;;
        --keep-bugreport) KEEP_BR=1 ;;
        -h|--help) usage; exit 0 ;;
        -*) usage >&2; die "unknown option: $1" ;;
        *) [ -z "$TARGET" ] || die "only one target allowed"; TARGET=$1 ;;
    esac
    shift
done
[ -n "$TARGET" ] || { usage >&2; die "missing <scenario | session-dir>"; }

# --- resolve session dir -----------------------------------------------------
case $TARGET in
    */*) SESSION=$TARGET ;;
    *)
        if [ -d "$TARGET" ]; then
            SESSION=$TARGET
        else
            check_scenario_name "$TARGET"
            SESSION=$(latest_session_dir "$TARGET")
            if [ -z "$SESSION" ]; then
                SESSION=$(new_session_dir "$TARGET")
                warn "no session from setup-tags.sh found; created $SESSION (no live logcat stream)"
            fi
        fi
        ;;
esac
[ -d "$SESSION" ] || die "session dir not found: $SESSION"
SESSION=$(cd "$SESSION" && pwd)
SCENARIO=$(basename "$SESSION" | sed -e 's/^[0-9-]*_//' -e 's/_r[0-9][0-9]$//')

[ "$DIRECT_ONLY" -eq 1 ] || command -v unzip >/dev/null 2>&1 \
    || die "unzip not found (needed to extract the snoop log from the bugreport)"
require_device
info "device: $ADB_SERIAL"
info "session: $SESSION"
check_snoop_mode

TS=$(utc_stamp)
RAW=$SESSION/raw/$TS
mkdir -p "$RAW"
printf 'pull_utc=%s\nsnapshot=%s\n' "$(utc_iso)" "$SNAPSHOT" > "$RAW/pull.env"

# --- 1. snoop log: direct pull (rooted/userdebug/old builds) -----------------
GOT=0
for f in /data/misc/bluetooth/logs/btsnoop_hci.log /data/log/bt/btsnoop_hci.log; do
    for g in "$f" "$f.last"; do
        if adb_ shell "test -r '$g'" >/dev/null 2>&1; then
            _dst=$RAW/direct$(dirname "$g")
            mkdir -p "$_dst"
            if adb_ pull "$g" "$_dst/" >/dev/null 2>&1; then
                info "pulled $g"
                GOT=1
            fi
        fi
    done
done

# --- 2. snoop log via bugreport (stock user builds) ---------------------------
if [ "$GOT" -eq 0 ]; then
    [ "$DIRECT_ONLY" -eq 0 ] || die "snoop log not readable directly and --direct-only given"
    info "snoop log not directly readable; taking a bugreport (1-4 min, keep the phone unlocked)"
    BR=$RAW/bugreport.zip
    adb_ bugreport "$BR" >"$RAW/bugreport.stdout.log" 2>&1 \
        || die "adb bugreport failed; see $RAW/bugreport.stdout.log"
    [ -s "$BR" ] || die "bugreport.zip missing or empty; see $RAW/bugreport.stdout.log"
    ENTRIES=$(unzip -Z1 "$BR" | grep -E '(^|/)btsnoo[pz]_hci[^/]*$' || true)
    if [ -z "$ENTRIES" ]; then
        die "no btsnoop file inside $BR (kept). Snoop log disabled, or Samsung build that needs the *#9900# fallback (runbook D3)."
    fi
    printf '%s\n' "$ENTRIES" > "$RAW/bugreport-entries.txt"
    printf '%s\n' "$ENTRIES" | while IFS= read -r e; do
        unzip -o -q "$BR" "$e" -d "$RAW/bugreport" || warn "could not extract $e"
    done
    if [ "$KEEP_BR" -eq 0 ]; then rm -f "$BR"; fi
fi

# Pick the current file: prefer the AOSP path, then Samsung, then anything.
CUR=
for p in '*/data/misc/bluetooth/logs/btsnoop_hci.log' '*/data/log/bt/btsnoop_hci.log' '*'; do
    CUR=$(find "$RAW" -type f -name btsnoop_hci.log -path "$p" | LC_ALL=C sort | head -n 1)
    [ -z "$CUR" ] || break
done
[ -n "$CUR" ] || die "no btsnoop_hci.log among pulled files in $RAW"
PREV=
[ ! -f "$CUR.last" ] || PREV=$CUR.last
info "snoop current: ${CUR#"$SESSION"/}"
[ -z "$PREV" ] || info "snoop previous: ${PREV#"$SESSION"/}"

if [ "$SNAPSHOT" -eq 1 ]; then
    info "snapshot stored in ${RAW#"$SESSION"/}; run again without --snapshot at the end"
    exit 0
fi

# --- 3. finalize: top-level files --------------------------------------------
cp "$CUR" "$SESSION/hci.log"
if [ -n "$PREV" ]; then cp "$PREV" "$SESSION/hci.prev.log"; else rm -f "$SESSION/hci.prev.log"; fi

# First-record timestamp of a btsnoop file, in Unix seconds (header 16 B, ts at 32).
btsnoop_first_epoch() {
    _magic=$(dd if="$1" bs=1 count=7 2>/dev/null)
    [ "$_magic" = btsnoop ] || return 1
    _bytes=$(od -A n -t u1 -j 32 -N 8 "$1") || return 1
    # shellcheck disable=SC2086  # split the 8 byte values on purpose
    set -- $_bytes
    [ $# -eq 8 ] || return 1
    _v=0
    for _b in "$@"; do _v=$((_v * 256 + _b)); done
    echo $(((_v - 62168256000000000) / 1000000))
}

START_EPOCH=
[ ! -r "$SESSION/session.env" ] || START_EPOCH=$(sed -n 's/^start_epoch=//p' "$SESSION/session.env")
if FIRST=$(btsnoop_first_epoch "$SESSION/hci.log"); then
    if [ -n "$START_EPOCH" ] && [ "$FIRST" -gt $((START_EPOCH + 5)) ]; then
        warn "hci.log starts $((FIRST - START_EPOCH)) s AFTER the session start: the snoop log rotated (65535 packets or Bluetooth restart) during the session. The start is in hci.prev.log; anything older than that is lost."
    fi
else
    warn "hci.log is not a btsnoop file (or is empty)"
fi
if command -v capinfos >/dev/null 2>&1; then
    capinfos -c -a -e "$SESSION/hci.log" > "$SESSION/hci.capinfos.txt" 2>&1 || true
fi
rm -f "$SESSION/hci.merged.pcapng"
if [ -n "$PREV" ] && command -v mergecap >/dev/null 2>&1; then
    mergecap -w "$SESSION/hci.merged.pcapng" "$SESSION/hci.prev.log" "$SESSION/hci.log" \
        || warn "mergecap failed"
fi

# logcat: device dump always; it becomes logcat.log if no live stream exists.
FMT=$LOGCAT_FORMAT
[ ! -r "$SESSION/session.env" ] || FMT=$(sed -n 's/^logcat_format=//p' "$SESSION/session.env")
[ -n "$FMT" ] || FMT=$LOGCAT_FORMAT
# shellcheck disable=SC2086
adb_ logcat $LOGCAT_BUFFERS $FMT -d > "$SESSION/logcat.device-dump.log" 2>/dev/null \
    || warn "logcat dump failed"
if [ ! -s "$SESSION/logcat.log" ]; then
    warn "no live logcat.log (setup-tags.sh not used?); using the device dump"
    cp "$SESSION/logcat.device-dump.log" "$SESSION/logcat.log"
fi

TAGS_RE=$(read_tags | sed 's/[].[^$*\\]/\\&/g' | paste -s -d '|' -)
grep -E " [VDIWEFA] (OBMARK|$TAGS_RE) *: |^### OB " "$SESSION/logcat.log" \
    > "$SESSION/logcat.wear.log" || true
grep -E ' [VDIWEFA] OBMARK *: ' "$SESSION/logcat.log" > "$SESSION/marks.log" || true

# Device state (read-only queries).
{
    printf 'pull_utc_host=%s\n' "$(utc_iso)"
    printf 'pull_utc_phone=%s\n' "$(adb_ shell date -u +%Y-%m-%dT%H:%M:%SZ | tr -d '\r')"
    printf 'serial=%s\n' "$ADB_SERIAL"
    for p in ro.product.manufacturer ro.product.model ro.build.fingerprint \
             ro.build.version.release ro.build.version.sdk ro.build.version.security_patch \
             persist.bluetooth.btsnooplogmode persist.bluetooth.btsnoopenable; do
        printf '%s=%s\n' "$p" "$(adb_ shell getprop "$p" | tr -d '\r')"
    done
    printf '\n# packages\n'
    PKGS=$(adb_ shell pm list packages 2>/dev/null | tr -d '\r' | sed 's/^package://')
    for pkg in com.samsung.android.app.watchmanager com.samsung.wearable.watch6plugin \
               com.samsung.accessory com.google.android.gms com.android.vending \
               com.google.android.wearable.app; do
        if printf '%s\n' "$PKGS" | grep -qx "$pkg"; then
            printf '%s %s\n' "$pkg" "$(adb_ shell dumpsys package "$pkg" | tr -d '\r' \
                | grep -E '^ +(versionName|versionCode)=' | head -n 2 | tr -s ' \n' '  ')"
        else
            printf '%s not-installed\n' "$pkg"
        fi
    done
    printf '\n# log tag properties\n'
    adb_ shell getprop | tr -d '\r' | grep -E '^\[(persist\.)?log\.tag\.' || true
    printf '\n# bonded devices (from dumpsys bluetooth_manager)\n'
} > "$SESSION/device-info.txt"
adb_ shell dumpsys bluetooth_manager > "$SESSION/dumpsys-bluetooth.txt" 2>&1 || true
tr -d '\r' < "$SESSION/dumpsys-bluetooth.txt" | sed -n '/[Bb]onded devices/,/^$/p' \
    | head -n 20 >> "$SESSION/device-info.txt" || true
adb_ shell dumpsys activity service WearableService > "$SESSION/dumpsys-wearable.txt" 2>&1 || true

write_notes "$SESSION" "$SCENARIO"

# Checksums over everything in the session.
if command -v sha256sum >/dev/null 2>&1; then SHA='sha256sum'
elif command -v shasum >/dev/null 2>&1; then SHA='shasum -a 256'
else SHA=; fi
if [ -n "$SHA" ]; then
    # shellcheck disable=SC2094  # SHA256SUMS* are excluded from the list
    ( cd "$SESSION" && find . -type f ! -name SHA256SUMS ! -name SHA256SUMS.tmp \
        | LC_ALL=C sort | while IFS= read -r f; do $SHA "$f"; done > SHA256SUMS.tmp \
        && mv SHA256SUMS.tmp SHA256SUMS )
else
    warn "no sha256sum/shasum; SHA256SUMS not written"
fi

info "done: $SESSION"
( cd "$SESSION" && ls -l )
_m=$(wc -l < "$SESSION/marks.log" | tr -d ' ')
[ "$_m" -gt 0 ] || warn "no OBMARK markers found in logcat.log"
info "fill in $SESSION/notes.md now (timeline from marks.log: $_m markers)"
