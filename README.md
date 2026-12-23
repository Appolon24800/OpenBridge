# OpenBridge

OpenBridge is a phone app for a Galaxy Watch on an Android phone without Google Play services. It takes the place of Galaxy Wearable and its plugin. Nothing is installed on the watch, which keeps its firmware and its own Google Play.

It gives the watch:

- internet over Bluetooth, with the watch's own Wi-Fi off;
- the phone's notifications, with a switch for each app, replies and actions;
- control of what the phone plays: the queue, several players, the volume.

On the phone you see the watch's battery, change its face and its settings, and make it ring when it is lost.

It puts the watch's health data into Health Connect, where other apps read it.

It was written for a Galaxy Watch6 Classic with Wear OS 6 and a phone with GrapheneOS. Other watches may work and were not tried. It needs Android 10 or later.

## Install

Get the APK from the [releases](https://github.com/Appolon24800/OpenBridge/releases), or add this repository to [Obtainium](https://github.com/ImranR98/Obtainium).

Pair the watch in Android's Bluetooth settings, open OpenBridge and follow the setup. A watch that still has another phone needs `Transfer watch` in its settings first.

## Build

The app is a Rust library with a [Slint](https://slint.dev) interface and a small Android shell in Kotlin. The build needs a stable Rust, `cargo-ndk`, JDK 17, and the Android SDK with platform 37, build tools 37.0.0 and NDK 30.0.16248370.

```sh
cargo test --workspace
scripts/build-android.sh          # dist/OpenBridge-<version>.apk
scripts/build-android.sh --debug
```

[docs/rust/contracts.md](docs/rust/contracts.md) says how the parts fit together. What is known about the protocols is in [docs/protocol](docs/protocol), [docs/samsung](docs/samsung), [docs/health](docs/health) and [docs/tethering](docs/tethering).

## Licence

GPL-3.0-or-later. The wire messages come from microG's Wearable library, Apache-2.0.

OpenBridge is not made or endorsed by Samsung or Google.
