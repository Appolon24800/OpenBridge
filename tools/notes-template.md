# @SESSION@

| Field | Value |
|---|---|
| Scenario | @SCENARIO@ |
| Session dir | captures/@SESSION@/ |
| Created (UTC) | @CREATED@ |
| Operator | |
| Phone model / build | see `device-info.txt` |
| Galaxy Wearable / Watch6 plugin / GMS versions | see `device-info.txt` |
| Watch model | Galaxy Watch 6 Classic (SM-R9__) |
| Watch One UI Watch / firmware build | (watch: Settings > About watch > Software information) |
| Watch Wi-Fi / LTE state | |
| Precondition met exactly as in runbook? | yes / no (explain) |

## Timeline

T+0 = moment you ran `tools/mark.sh "<scenario> T+0 ..."`. UTC comes from `marks.log` (filled by pull-capture.sh).

| T+ (s) | UTC | Action (who/where) | Marker text |
|---|---|---|---|
| 0 | | | |
| | | | |

## Observations

- What the watch showed:
- What the phone showed:

## Anomalies / deviations

- (missed step, wrong timing, disconnection, popup, rotation warning from pull-capture.sh ...)

## Files

- `hci.log` (btsnoop, current file at pull time); `hci.prev.log` (rotated `.last`, may hold the session start)
- `logcat.log` (full stream), `logcat.wear.log` (Wear tags + OBMARK only), `logcat.device-dump.log` (on-device buffer at pull time)
- `marks.log`, `device-info.txt`, `dumpsys-*.txt`, `raw/<UTC>/` (unmodified pulls), `SHA256SUMS`
