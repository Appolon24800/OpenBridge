# Changed copies of other projects

## i-slint-backend-android-activity 1.19.1

Slint's Android backend from crates.io, under the GPL-3.0 (its other licences are in `LICENSES`). `Cargo.toml` of the workspace puts it in place of the original.

One condition is added in `lib.rs`, marked "OpenBridge": the loop runs at the refresh rate of the display only while there is a window. Without it, an app that is left during an animation keeps waking the phone about 60 times a second, also with the display off (`status/2026-12-23-battery.md`).

`Cargo.lock`, `Cargo.toml.orig` and the files Cargo adds are left out. When the version of Slint changes, copy the new release, add the condition again, and remove the copy once Slint has it.
