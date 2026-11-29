#!/bin/sh
# setup-tags.sh: enable the Wear verbose log tags on the phone and stream logcat
# into captures/<date>_<scenario>/logcat.log until Ctrl-C.
# See tools/runbook.md sections B and C.
set -eu

PROG=setup-tags.sh
TOOLS_DIR=$(cd "$(dirname "$0")" && pwd)
. "$TOOLS_DIR/_common.sh"
set -f   # no globbing: logcat filterspecs contain '*'

usage() {
    cat <<EOF
Usage: $PROG [options] <scenario>
       $PROG [options] --tags-only
       $PROG [options] --reset
       $PROG -l

Sets log.tag.<TAG>=V for every tag in tools/wear-tags.txt, sets the logcat ring
buffer size, clears the buffers, creates captures/<date>_<scenario>/ (with
notes.md), and streams logcat (all tags, UTC timestamps) to logcat.log there.
Stop with Ctrl-C, then run pull-capture.sh <scenario>.

Options:
  -s SERIAL     adb serial (default: \$ANDROID_SERIAL or the only attached device)
  -p, --persist also set persist.log.tag.<TAG>=V (survives reboot; reboot the
                phone once afterwards so already-running apps pick it up)
  -t, --tags-only  set the properties and exit (no session, no logcat)
      --reset   clear log.tag.<TAG> and persist.log.tag.<TAG> for all tags, exit
  -n, --no-clear   do not clear the device log buffers before streaming
  -f, --filtered   stream only the Wear tags + OBMARK (default: everything;
                pull-capture.sh derives the filtered view anyway)
  -G SIZE       logcat ring buffer size per buffer (default 16M; 'keep' = leave)
  -l, --list    list runbook scenario names
  -h, --help    this help
EOF
}

PERSIST=0
MODE=capture
CLEAR=1
FILTERED=0
BUFSIZE=16M
SCENARIO=

while [ $# -gt 0 ]; do
    case $1 in
        -s) [ $# -ge 2 ] || die "-s needs a serial"; ADB_SERIAL=$2; shift ;;
        -p|--persist) PERSIST=1 ;;
        -t|--tags-only) MODE=tags ;;
        --reset) MODE=reset ;;
        -n|--no-clear) CLEAR=0 ;;
        -f|--filtered) FILTERED=1 ;;
        -G) [ $# -ge 2 ] || die "-G needs a size"; BUFSIZE=$2; shift ;;
        -l|--list) printf '%s\n' "$SCENARIOS"; exit 0 ;;
        -h|--help) usage; exit 0 ;;
        -*) usage >&2; die "unknown option: $1" ;;
        *) [ -z "$SCENARIO" ] || die "only one scenario allowed"; SCENARIO=$1 ;;
    esac
    shift
done

case $BUFSIZE in
    keep|[0-9]*[KkMm]|[0-9]*) ;;
    *) die "bad -G size '$BUFSIZE' (examples: 16M, 4096K, keep)" ;;
esac
if [ "$MODE" = capture ]; then
    [ -n "$SCENARIO" ] || { usage >&2; die "missing <scenario>"; }
    check_scenario_name "$SCENARIO"
fi

validate_tags
require_device
info "device: $ADB_SERIAL"

# --- properties --------------------------------------------------------------
# One adb round trip: build "setprop a V; setprop b V; ..." (tags are validated).
build_setprops() {
    # $1 = prefix ("log.tag." / "persist.log.tag."), $2 = value ('' = clear)
    read_tags | while IFS= read -r _t; do
        printf "setprop %s%s '%s'; " "$1" "$_t" "$2"
    done
}

if [ "$MODE" = reset ]; then
    adb_ shell "$(build_setprops log.tag. '')" \
        || die "clearing log.tag.* failed"
    adb_ shell "$(build_setprops persist.log.tag. '')" \
        || warn "clearing persist.log.tag.* failed (were they ever set?)"
    info "cleared log.tag.* and persist.log.tag.* for $(read_tags | wc -l | tr -d ' ') tags"
    info "reboot the phone to make sure no app keeps a cached level"
    exit 0
fi

adb_ shell "$(build_setprops log.tag. V)" || die "setprop log.tag.* failed"
if [ "$PERSIST" -eq 1 ]; then
    adb_ shell "$(build_setprops persist.log.tag. V)" \
        || die "setprop persist.log.tag.* failed (not allowed on this build?)"
fi

# Verify: count tags whose effective value is V. persist.* wins in liblog.
_props=$(adb_ shell getprop | tr -d '\r')
_total=0
_ok=0
for _t in $(read_tags); do
    _total=$((_total + 1))
    if printf '%s\n' "$_props" | grep -qxF "[log.tag.$_t]: [V]" \
        || printf '%s\n' "$_props" | grep -qxF "[persist.log.tag.$_t]: [V]"; then
        _ok=$((_ok + 1))
    else
        warn "tag $_t is not set to V"
    fi
done
info "verbose tags active: $_ok/$_total$( [ "$PERSIST" -eq 1 ] && printf ' (persistent)')"
_stale=$(printf '%s\n' "$_props" | grep '^\[persist\.log\.tag\.' | grep -v ': \[V\]$' || true)
[ -z "$_stale" ] || warn "other persist.log.tag.* values exist and override log.tag.*: $_stale"

[ "$MODE" = tags ] && exit 0

# --- session -----------------------------------------------------------------
check_snoop_mode

if [ "$BUFSIZE" != keep ]; then
    # shellcheck disable=SC2086
    adb_ logcat $LOGCAT_BUFFERS -G "$BUFSIZE" >/dev/null 2>&1 \
        || warn "could not set logcat buffer size to $BUFSIZE (set Developer options > Logger buffer sizes manually)"
fi
if [ "$CLEAR" -eq 1 ]; then
    # shellcheck disable=SC2086
    adb_ logcat $LOGCAT_BUFFERS -c || warn "could not clear log buffers"
fi

# Older logcat lacks some -v modifiers: fall back to plain threadtime.
# shellcheck disable=SC2086
if ! adb_ logcat $LOGCAT_BUFFERS $LOGCAT_FORMAT -d -t 1 >/dev/null 2>&1; then
    warn "logcat does not support '$LOGCAT_FORMAT'; using '-v threadtime' (phone local time)"
    LOGCAT_FORMAT='-v threadtime'
fi

FILTERSPEC=
if [ "$FILTERED" -eq 1 ]; then
    FILTERSPEC="OBMARK:V $(read_tags | sed 's/$/:V/' | tr '\n' ' ')*:S"
fi

SESSION=$(new_session_dir "$SCENARIO")
OUT=$SESSION/logcat.log
ERR=$SESSION/logcat.stderr.log
write_notes "$SESSION" "$SCENARIO"
{
    printf 'scenario=%s\n' "$SCENARIO"
    printf 'serial=%s\n' "$ADB_SERIAL"
    printf 'start_utc=%s\n' "$(utc_iso)"
    printf 'start_epoch=%s\n' "$(date -u +%s)"
    printf 'logcat_format=%s\n' "$LOGCAT_FORMAT"
    printf 'filtered=%s\n' "$FILTERED"
} > "$SESSION/session.env"

boot_id() { adb_ shell cat /proc/sys/kernel/random/boot_id 2>/dev/null | tr -d '\r'; }

adb_ shell log -t OBMARK "session-start $SCENARIO" || true
info "session dir: $SESSION"
info "streaming logcat -> $OUT"
info "do the scenario now; mark steps with: tools/mark.sh \"$SCENARIO T+<s> <what>\""
info "press Ctrl-C when done, then: tools/pull-capture.sh $SCENARIO"

STOP=0
trap 'STOP=1' INT TERM HUP
BOOT=$(boot_id)
TAIL_OPT=
FAST=0
while [ "$STOP" -eq 0 ]; do
    _t0=$(date -u +%s)
    # shellcheck disable=SC2086
    adb_ logcat $LOGCAT_BUFFERS $LOGCAT_FORMAT $TAIL_OPT $FILTERSPEC >> "$OUT" 2>> "$ERR" || true
    [ "$STOP" -eq 0 ] || break
    printf '### OB %s logcat stream ended (USB/adb/reboot); waiting for device\n' "$(utc_iso)" >> "$OUT"
    warn "logcat stream ended; waiting for device (Ctrl-C to stop)"
    # Guard against a tight loop when logcat fails immediately (see logcat.stderr.log).
    if [ $(($(date -u +%s) - _t0)) -lt 5 ]; then
        FAST=$((FAST + 1))
        [ "$FAST" -lt 5 ] || { warn "logcat failed 5 times in a row; giving up (see $ERR)"; break; }
        sleep 2
    else
        FAST=0
    fi
    adb_ wait-for-device || break
    [ "$STOP" -eq 0 ] || break
    NEWBOOT=$(boot_id)
    if [ -n "$BOOT" ] && [ "$NEWBOOT" = "$BOOT" ]; then
        TAIL_OPT='-T 1'   # same boot: continue from now (gap is in logcat.device-dump.log)
    else
        TAIL_OPT=         # phone rebooted: take everything since boot
        BOOT=$NEWBOOT
    fi
    printf '### OB %s logcat stream resumed (%s)\n' "$(utc_iso)" \
        "$( [ -n "$TAIL_OPT" ] && echo same-boot || echo new-boot)" >> "$OUT"
done
trap - INT TERM HUP

printf 'stop_utc=%s\n' "$(utc_iso)" >> "$SESSION/session.env"
[ -s "$ERR" ] || rm -f "$ERR"
info "stopped. $(wc -l < "$OUT" | tr -d ' ') lines in $OUT"
info "next: $TOOLS_DIR/pull-capture.sh $SCENARIO"
