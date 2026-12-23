#!/usr/bin/env python3
"""Writes and builds the watch faces: faces/make.py OUT_DIR

Each face is Watch Face Format XML in an APK without code. The design is 480x480, the screen of a
Galaxy Watch6 Classic 47 mm, and the watch scales it to others. aapt2 and apksigner come from ANDROID_HOME.
The preview shown in the picker is faces/previews/<name>.png, a screenshot of the face at 10:09.
"""
import math, os, shutil, subprocess, sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
SDK = Path(os.environ.get("ANDROID_HOME", Path.home() / "Android/Sdk"))
RED, WHITE, GREY, DIM = "#FFFF2D3A", "#FFF4F4F4", "#FF8A8A8E", "#FF2A2A2D"
C = 240


def ambient(value, attribute="alpha"):
    return f'<Variant mode="AMBIENT" target="{attribute}" value="{value}"/>'


def text(x, y, w, h, body, size, color=WHITE, weight="NORMAL", align="CENTER", variant=""):
    return (f'<PartText x="{x}" y="{y}" width="{w}" height="{h}">{variant}<Text align="{align}">'
            f'<Font family="SYNC_TO_DEVICE" size="{size}" weight="{weight}" color="{color}">{body}</Font></Text></PartText>')


def template(pattern, *sources):
    return f'<Template>{pattern}' + "".join(f'<Parameter expression="{s}"/>' for s in sources) + "</Template>"


def clock(x, y, w, h, fmt, size, color=WHITE, weight="NORMAL", variant="", align="CENTER"):
    return (f'<DigitalClock x="{x}" y="{y}" width="{w}" height="{h}">{variant}'
            f'<TimeText x="0" y="0" width="{w}" height="{h}" format="{fmt}" align="{align}" hourFormat="SYNC_TO_DEVICE">'
            f'<Font family="SYNC_TO_DEVICE" size="{size}" weight="{weight}" color="{color}"/></TimeText></DigitalClock>')


def draw(body, variant=""):
    return f'<PartDraw x="0" y="0" width="480" height="480">{variant}{body}</PartDraw>'


def arc(radius, width, color, start=0, end=360, transform="", cap="ROUND"):
    d = radius * 2
    return (f'<Arc centerX="{C}" centerY="{C}" width="{d}" height="{d}" startAngle="{start}" endAngle="{end}">{transform}'
            f'<Stroke color="{color}" thickness="{width}" cap="{cap}"/></Arc>')


def tick(angle, outer, inner, width, color):
    s, c = math.sin(math.radians(angle)), math.cos(math.radians(angle))
    return (f'<Line startX="{C + outer * s:.1f}" startY="{C - outer * c:.1f}" endX="{C + inner * s:.1f}" endY="{C - inner * c:.1f}">'
            f'<Stroke color="{color}" thickness="{width}" cap="ROUND"/></Line>')


def hand(angle, length, tail, width, color, variant=""):
    """A baton that turns around the middle of the screen."""
    h = length + tail
    return (f'<Group name="hand" x="0" y="0" width="480" height="480" pivotX="0.5" pivotY="0.5">'
            f'<Transform target="angle" value="{angle}"/>{variant}'
            f'<PartDraw x="0" y="0" width="480" height="480"><RoundRectangle x="{C - width / 2}" y="{C - length}" width="{width}" '
            f'height="{h}" cornerRadiusX="{width / 2}" cornerRadiusY="{width / 2}"><Fill color="{color}"/></RoundRectangle></PartDraw></Group>')


DATE = template("%s %s", "[DAY_OF_WEEK_S]", "[DAY]")
MINUTES = "[MINUTE] + [SECOND] / 60"


def ring():
    """The hour in the middle, the minutes as a ring that closes over the hour."""
    turn = f'<Transform target="endAngle" value="([MINUTE] + [SECOND] / 60) * 6"/>'
    quiet = f'<Transform target="endAngle" value="[MINUTE] * 6"/>'
    return "".join([
        draw(arc(214, 14, DIM), ambient(0)),
        draw(arc(214, 14, RED, 0, 1, turn), ambient(0)),
        draw(arc(214, 3, GREY, 0, 1, quiet), ambient(255)).replace('height="480">', 'height="480" alpha="0">', 1),
        clock(60, 118, 360, 200, "hh", 196, weight="LIGHT"),
        clock(140, 312, 200, 50, "mm", 40, RED, "MEDIUM", ambient(0)),
        clock(140, 312, 200, 50, "mm", 40, GREY, "MEDIUM", ambient(255)).replace('height="50">', 'height="50" alpha="0">', 1),
        text(140, 86, 200, 34, DATE, 26, GREY, variant=ambient(0)),
    ])


def stack():
    """Hours over minutes, as large as the screen allows. A short red line keeps the seconds."""
    line = (f'<Group name="seconds" x="0" y="0" width="480" height="480">{ambient(0)}'
            f'<PartDraw x="90" y="238" width="300" height="4"><Rectangle x="0" y="0" width="300" height="4"><Fill color="{DIM}"/></Rectangle>'
            f'<Rectangle x="0" y="0" width="1" height="4"><Transform target="width" value="[SECOND] * 5 + 1"/><Fill color="{RED}"/></Rectangle>'
            f'</PartDraw></Group>')
    return "".join([
        clock(60, 38, 360, 196, "hh", 206, weight="BOLD"),
        clock(60, 246, 360, 196, "mm", 206, weight="THIN"),
        line,
    ])


def line():
    """Two batons, a red second hand, twelve marks. The date sits where the three rarely are."""
    marks = "".join(tick(a, 226, 196 if a % 90 == 0 else 210, 6 if a % 90 == 0 else 4, WHITE if a % 90 == 0 else GREY) for a in range(0, 360, 30))
    quiet = "".join(tick(a, 226, 212, 3, GREY) for a in range(0, 360, 90))
    return "".join([
        draw(marks, ambient(0)),
        draw(quiet, ambient(255)).replace('height="480">', 'height="480" alpha="0">', 1),
        text(190, 330, 100, 34, DATE, 24, GREY, variant=ambient(0)),
        hand("([HOUR_0_11] + [MINUTE] / 60) * 30", 122, 0, 14, WHITE),
        hand("([MINUTE] + [SECOND] / 60) * 6", 188, 0, 10, WHITE),
        hand("[SECOND_MILLISECOND] * 6", 204, 44, 4, RED, ambient(0)),
        draw(f'<Ellipse x="230" y="230" width="20" height="20"><Fill color="{RED}"/></Ellipse>', ambient(0)),
        draw('<Ellipse x="236" y="236" width="8" height="8"><Fill color="#FF000000"/></Ellipse>'),
    ])


FACES = {"ring": ("Ring", ring), "stack": ("Stack", stack), "line": ("Line", line)}


def build(name, label, scene, out):
    tools = max((SDK / "build-tools").iterdir(), key=lambda p: [int(n) for n in p.name.split("-")[0].split(".")])
    platform = max((SDK / "platforms").glob("android-*/android.jar"), key=lambda p: float(p.parent.name.split("-")[1]))
    work = out / name
    shutil.rmtree(work, ignore_errors=True)
    for folder in ("raw", "xml", "values", "drawable-nodpi"):
        (work / "res" / folder).mkdir(parents=True)
    (work / "res/raw/watchface.xml").write_text(
        '<WatchFace width="480" height="480" clipShape="CIRCLE"><Metadata key="CLOCK_TYPE" value="%s"/>'
        '<Metadata key="PREVIEW_TIME" value="10:09:36"/><Scene backgroundColor="#FF000000">%s</Scene></WatchFace>'
        % ("ANALOG" if name == "line" else "DIGITAL", scene()))
    (work / "res/xml/watch_face_info.xml").write_text(
        '<WatchFaceInfo><Preview value="@drawable/preview"/><Category value="CATEGORY_EMPTY"/>'
        '<AvailableInRetail value="false"/><MultipleInstancesAllowed value="false"/><Editable value="false"/></WatchFaceInfo>')
    (work / "res/values/strings.xml").write_text(f'<resources><string name="name">{label}</string></resources>')
    preview = HERE / "previews" / f"{name}.png"
    if not preview.is_file():
        sys.exit(f"{preview} is missing")
    shutil.copy(preview, work / "res/drawable-nodpi/preview.png")
    (work / "AndroidManifest.xml").write_text(f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="dev.appolon.face.{name}" android:versionCode="1" android:versionName="1.0">
    <uses-sdk android:minSdkVersion="34" android:targetSdkVersion="36"/>
    <uses-feature android:name="android.hardware.type.watch"/>
    <application android:label="@string/name" android:icon="@drawable/preview" android:hasCode="false">
        <meta-data android:name="com.google.android.wearable.standalone" android:value="true"/>
        <property android:name="com.google.wear.watchface.format.version" android:value="2"/>
        <property android:name="com.google.wear.watchface.format.publisher" android:value="OpenBridge"/>
    </application>
</manifest>''')
    run = lambda *a: subprocess.run([str(x) for x in a], check=True)
    run(tools / "aapt2", "compile", "--dir", work / "res", "-o", work / "res.zip")
    run(tools / "aapt2", "link", "-I", platform, "--manifest", work / "AndroidManifest.xml", "-o", work / "raw.apk", work / "res.zip")
    run(tools / "zipalign", "-f", "4", work / "raw.apk", work / "aligned.apk")
    apk = out / f"face-{name}.apk"
    run(tools / "apksigner", "sign", "--ks", Path.home() / ".android/debug.keystore", "--ks-pass", "pass:android", "--out", apk, work / "aligned.apk")
    print(apk)


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    target = Path(sys.argv[1]).resolve()
    for key, (title, scene) in FACES.items():
        build(key, title, scene, target)
