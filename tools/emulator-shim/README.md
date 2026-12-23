# Emulator shim

The watch's end of the data layer, on an emulator. It belongs to the test of `docs/samsung/alarm-bridge.md`, section 10. OpenBridge runs on a phone emulator and pairs with a second emulator that runs this app. Every socket of the data layer goes to `crates/datalayer/examples/fakewatch.rs` on the host, which plays the Clock of the watch.

## What it needs

- Two AVDs of the image `system-images;android-36;google_apis;x86_64`, with 2 cores each. The test ran with a phone of 1080x2400 at 420 dpi and 2 GB of RAM (`ob_phone`) and a watch of 720x1280 at 320 dpi and 1536 MB (`ob_watch`).
- JDK 17 in `JAVA_HOME` and the SDK in `ANDROID_HOME` (`~/Android/Sdk` by default), with its build tools and the debug key `~/.android/debug.keystore`. Gradle makes that key at the first debug build.
- `nc`, for the commands of the fake watch.

## Build

From the root of the repository:

    tools/emulator-shim/build.sh

The result is `tools/emulator-shim/build/shim.apk`. The script runs `aapt2`, `javac`, `d8` and `apksigner`, without Gradle.

## Run

1. Start the fake watch on the host:

        cargo run -p openbridge-datalayer --example fakewatch -- --port 8701 --control 8702

2. Start both emulators. Install the shim on the one that plays the watch and forward its port to the host:

        adb -s emulator-5556 install -r tools/emulator-shim/build/shim.apk
        adb -s emulator-5556 reverse tcp:8701 tcp:8701

3. Open the shim with the Bluetooth address of the phone's emulator, and accept its four permissions:

        agent-device open org.openbridge.shim --relaunch "obshim://watch?address=02:00:00:bb:bb:bb&port=8701&name=Galaxy%20Watch6%20Classic"

   `adb -s emulator-5554 shell settings get secure bluetooth_address` gives the address. `name` is the Bluetooth name the watch emulator takes, and the name OpenBridge lists. The shim pairs with the phone: the watch emulator shows "Pair with sdk_gphone64_x86_64?" and the phone emulator a notification "Pairing request". Press Pair on the watch within 30 seconds, then "Pair & connect" and Pair on the phone. The pairing stays in the emulators.

4. In OpenBridge, turn the Internet switch off, allow the nearby devices, choose the watch and press Connect. The shim has no Flow service, so with Internet on OpenBridge says that the watch does not attach.

The log of the fake watch gets a line `the phone ... said hello`. Grant OpenBridge the notification access for the alarm test: its row "Alarms" says "Needs notification access" until then.

## Commands

One line on port 8702, one line as the answer:

    printf 'status\n' | nc -w 2 -N 127.0.0.1 8702

| Command | What the fake watch does |
| --- | --- |
| `status` | Says whether a link is open, how many `started` and `stopped` came, and the path of the last card |
| `dismiss` | Sends `/w_alarm/dismiss`, as the Clock of the watch does |
| `snooze` | Sends `/w_alarm/snooze` |
| `action N` | Runs the Nth action of the last card, from 0 |
| `swipe` | Deletes the last card, as a swipe on the watch does |
| `battery LEVEL STATUS MINUTES` | Writes its battery: status 1 charging, 2 discharging, 4 full |
| `found` | Ends the ring, as the user does on the watch |
| `close` | Ends the link, as a watch out of reach |
| `rpc PATH TEXT` | Sends any other message |
| `stop` | Ends the fake watch |

The log of the fake watch is its standard output. It has one line per message with the path, then the DataBundle or the JSON under it.

## The advert

The shim advertises over Bluetooth LE like a Galaxy Watch6 Classic while no phone is linked, and stops during a link. `adb -s emulator-5554 shell svc bluetooth disable` stands for a watch that is off or away. After `enable`, stop the shim and open its link again. A fake watch that is stopped, with the shim still open, stands for a watch that is there and refuses.

## What goes wrong

- `adb reverse` is dropped by some calls of the device tools on the watch emulator. `adb -s emulator-5556 reverse --list` shows it, and step 2 sets it again. Without it the shim writes `ECONNREFUSED` and OpenBridge retries the connection.
- A connection to port 8701 that sends nothing ends in the thread of that link. The log says `the link ended before its handshake`.
