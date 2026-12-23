# Watch faces

Three faces for the Galaxy Watch6 Classic, in Watch Face Format 2 (Wear OS 5 and later): Ring, Stack and Line. They use no code, no network and no sensor. All follow the 12 or 24 hour setting of the watch.

    python3 faces/make.py dist/faces

It needs `ANDROID_HOME` with the build tools and a platform, and signs with the debug key of the machine. `faces/previews/` has the picture each face shows in the picker, a screenshot at 10:09.

Install with the wireless debugging of the watch: `adb -s <watch> install face-ring.apk`. The face then appears in the watch's picker and in OpenBridge under "Add a face". OpenBridge cannot install one, because nothing on the watch takes an APK from the phone.

Checked on 2026-12-23 on the Wear OS 6 emulator at 480x480, awake and always-on, and with Google's `wff-validator` and `memory-footprint`. Not yet on the real watch.
