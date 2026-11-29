#!/bin/sh
# mark.sh: write a timeline marker into the phone's logcat (tag OBMARK) and echo it
# with host UTC time. pull-capture.sh collects all markers into marks.log.
# Usage: mark.sh [-s SERIAL] <text...>     e.g. mark.sh "03 T+10 notification posted"
set -eu

PROG=mark.sh
TOOLS_DIR=$(cd "$(dirname "$0")" && pwd)
. "$TOOLS_DIR/_common.sh"

if [ "${1:-}" = -s ]; then
    [ $# -ge 2 ] || die "-s needs a serial"
    ADB_SERIAL=$2
    shift 2
fi
[ $# -gt 0 ] || die "usage: $PROG [-s SERIAL] <text...>"

# Keep only characters that are safe inside the remote shell command line.
TEXT=$(printf '%s' "$*" | tr -cd 'A-Za-z0-9 _.:,+=/@-')
[ -n "$TEXT" ] || die "marker text is empty after sanitizing"

require_device
adb_ shell log -t OBMARK "'$TEXT'" || die "adb shell log failed"
printf '%s OBMARK %s\n' "$(date -u +%Y-%m-%dT%H:%M:%S)Z" "$TEXT"
