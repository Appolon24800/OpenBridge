# shellcheck shell=sh
# Shared helpers for the OpenBridge capture scripts. Sourced, never executed.
# Requires before sourcing: PROG (script name), TOOLS_DIR (absolute path of tools/).
# shellcheck disable=SC2034  # variables are used by the sourcing scripts

ROOT_DIR=$(cd "$TOOLS_DIR/.." && pwd)
CAPTURES_DIR=${OB_CAPTURES_DIR:-$ROOT_DIR/captures}
TAGS_FILE=$TOOLS_DIR/wear-tags.txt
NOTES_TEMPLATE=$TOOLS_DIR/notes-template.md
ADB_SERIAL=${ANDROID_SERIAL:-}

SCENARIOS='01-initial-setup-full
02-reconnect-after-reboot
03-notification-receive
04-notification-dismiss
05-notification-action
06-media-play-pause-next
07-volume-up-down
08-tethering-idle-then-active
09-watch-app-update-check
10-watch-firmware-update-check'

# Logcat buffers captured. Format: UTC, year, microseconds (same clock base as btsnoop).
LOGCAT_BUFFERS='-b main -b system -b crash -b events'
LOGCAT_FORMAT='-v threadtime -v year -v UTC -v usec'

die()  { printf '%s: error: %s\n' "$PROG" "$*" >&2; exit 1; }
warn() { printf '%s: WARNING: %s\n' "$PROG" "$*" >&2; }
info() { printf '%s: %s\n' "$PROG" "$*" >&2; }

utc_stamp() { date -u +%Y%m%dT%H%M%SZ; }
utc_iso()   { date -u +%Y-%m-%dT%H:%M:%SZ; }

adb_() {
    if [ -n "$ADB_SERIAL" ]; then adb -s "$ADB_SERIAL" "$@"; else adb "$@"; fi
}

# Verifies adb exists and exactly one usable device is selected; pins ADB_SERIAL.
require_device() {
    command -v adb >/dev/null 2>&1 \
        || die "adb not found in PATH (install Android SDK platform-tools)"
    _devs=$(adb devices 2>/dev/null | awk -F '\t' 'NF >= 2 { print $1 " " $2 }')
    if [ -n "$ADB_SERIAL" ]; then
        _state=$(printf '%s\n' "$_devs" | awk -v s="$ADB_SERIAL" '$1 == s { print $2 }')
        [ -n "$_state" ] || die "device '$ADB_SERIAL' not attached (adb devices)"
    else
        _n=$(printf '%s\n' "$_devs" | grep -c .) || _n=0
        [ "$_n" -gt 0 ] || die "no device attached (USB debugging on? cable? 'adb devices')"
        [ "$_n" -eq 1 ] || die "$_n devices attached; pass -s SERIAL or set ANDROID_SERIAL"
        ADB_SERIAL=$(printf '%s\n' "$_devs" | awk '{ print $1 }')
        _state=$(printf '%s\n' "$_devs" | awk '{ print $2 }')
    fi
    case $_state in
        device) ;;
        unauthorized) die "device '$ADB_SERIAL' unauthorized: accept the RSA prompt on the phone" ;;
        *) die "device '$ADB_SERIAL' is in state '$_state', expected 'device'" ;;
    esac
}

# Prints tag names from wear-tags.txt, one per line.
read_tags() {
    [ -r "$TAGS_FILE" ] || die "tag list not found: $TAGS_FILE"
    sed -e 's/#.*//' -e 's/[[:space:]]//g' -e '/^$/d' "$TAGS_FILE"
}

# Tag names must be plain identifiers (they are interpolated into adb shell commands).
validate_tags() {
    _bad=$(read_tags | grep -v '^[A-Za-z0-9_.]\{1,\}$' || true)
    [ -z "$_bad" ] || die "invalid tag name(s) in $TAGS_FILE: $_bad"
}

is_known_scenario() {
    printf '%s\n' "$SCENARIOS" | grep -qx -- "$1"
}

check_scenario_name() {
    printf '%s\n' "$1" | grep -q '^[A-Za-z0-9][A-Za-z0-9._-]*$' \
        || die "invalid scenario name '$1' (allowed: letters, digits, . _ -)"
    is_known_scenario "$1" \
        || warn "'$1' is not one of the runbook scenarios (run with -l to list); continuing"
}

# Newest session dir for a scenario: <date>_<scenario> or <date>_<scenario>_rNN.
latest_session_dir() {
    for _d in "$CAPTURES_DIR"/*_"$1" "$CAPTURES_DIR"/*_"$1"_r[0-9][0-9]; do
        [ -d "$_d" ] && printf '%s\n' "$_d"
    done | LC_ALL=C sort | tail -n 1
}

# Creates and prints a fresh session dir (adds _r02, _r03 ... if today's exists).
new_session_dir() {
    _base=$CAPTURES_DIR/$(date +%Y-%m-%d)_$1
    _dir=$_base
    _i=2
    while [ -e "$_dir" ]; do
        _dir=$(printf '%s_r%02d' "$_base" "$_i")
        _i=$((_i + 1))
        [ "$_i" -le 99 ] || die "too many runs of $1 today"
    done
    mkdir -p "$_dir" || die "cannot create $_dir"
    printf '%s\n' "$_dir"
}

# Writes notes.md from the template unless it already exists.
write_notes() {
    # $1 = session dir, $2 = scenario
    [ -e "$1/notes.md" ] && return 0
    [ -r "$NOTES_TEMPLATE" ] || { warn "notes template missing: $NOTES_TEMPLATE"; return 0; }
    sed -e "s|@SESSION@|$(basename "$1")|g" \
        -e "s|@SCENARIO@|$2|g" \
        -e "s|@CREATED@|$(utc_iso)|g" \
        "$NOTES_TEMPLATE" > "$1/notes.md"
}

# Warns unless the phone reports full (unfiltered) HCI snoop logging.
check_snoop_mode() {
    _mode=$(adb_ shell getprop persist.bluetooth.btsnooplogmode 2>/dev/null | tr -d '\r')
    _legacy=$(adb_ shell getprop persist.bluetooth.btsnoopenable 2>/dev/null | tr -d '\r')
    case $_mode in
        full) return 0 ;;
        filtered) warn "HCI snoop mode is 'filtered' (RFCOMM payloads truncated). Developer options > Enable Bluetooth HCI snoop log > Enabled, then toggle Bluetooth off/on." ;;
        disabled) warn "HCI snoop log is DISABLED. Developer options > Enable Bluetooth HCI snoop log > Enabled, then toggle Bluetooth off/on." ;;
        '')
            if [ "$_legacy" = true ]; then return 0; fi
            warn "cannot confirm HCI snoop mode (persist.bluetooth.btsnooplogmode unset; normal on some Samsung builds). Verify in Developer options."
            ;;
        *) warn "unexpected HCI snoop mode '$_mode'; expected 'full'" ;;
    esac
}
