#!/usr/bin/env bash
# Builds the shim APK with the tools of the SDK, without Gradle: build/shim.apk.
#
# Environment: JAVA_HOME (JDK 17) and ANDROID_HOME (default ~/Android/Sdk). The APK is signed with the
# debug key of this machine. See README.md for the test it belongs to.

set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

if [[ -n "${JAVA_HOME:-}" ]]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi
sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
build_tools=$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)
android_jar=$(ls -d "$sdk"/platforms/android-* | sort -V | tail -1)/android.jar
keystore=$HOME/.android/debug.keystore
if [[ ! -f "$keystore" ]]; then
    echo "error: no $keystore. Gradle makes it at the first debug build." >&2
    exit 1
fi

out=build
rm -rf "$out"
mkdir -p "$out/classes" "$out/dex"

aapt2_path="$build_tools/aapt2"
"$aapt2_path" link -o "$out/base.apk" --manifest AndroidManifest.xml -I "$android_jar"
javac --release 17 -encoding UTF-8 -classpath "$android_jar" -d "$out/classes" $(find src -name '*.java')
"$build_tools/d8" --min-api 29 --lib "$android_jar" --output "$out/dex" $(find "$out/classes" -name '*.class')
(cd "$out/dex" && zip -q -X "../base.apk" classes.dex)
"$build_tools/zipalign" -f -p 4 "$out/base.apk" "$out/shim.apk"
"$build_tools/apksigner" sign --ks "$keystore" --ks-pass pass:android --ks-key-alias androiddebugkey \
    --key-pass pass:android "$out/shim.apk"
"$build_tools/apksigner" verify "$out/shim.apk"
echo "APK: $PWD/$out/shim.apk"
