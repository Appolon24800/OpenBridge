#!/usr/bin/env bash
# Builds the Rust library for Android and packages it into an APK in dist/.
#
# Environment: JAVA_HOME (JDK 17), ANDROID_HOME (or ANDROID_SDK_ROOT, default ~/Android/Sdk) and, to
# choose the NDK, ANDROID_NDK_HOME. Without it the newest NDK of the SDK is taken.
# Signing: OPENBRIDGE_KEYSTORE_FILE, OPENBRIDGE_KEYSTORE_PASSWORD, OPENBRIDGE_KEYSTORE_ALIAS and
# OPENBRIDGE_KEY_PASSWORD. Without them the release is signed with the debug key of this machine.

set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."

usage() {
    cat <<'USAGE'
usage: scripts/build-android.sh [--debug] [--abi <arm64-v8a|x86_64>]... [--apk-only]

Builds the Rust library into android/app/src/main/jniLibs, packages it with Gradle and copies the APK
and its SHA-256 to dist/. Release is the default; --debug builds the debug variant. --abi selects the
ABIs (default: arm64-v8a and x86_64). --apk-only packages the libraries that are already in jniLibs.
USAGE
}

sdk_platform=android-37.0
build_tools=37.0.0
# Slint's prebuilt Skia needs the C++ library of this NDK, or newer.
ndk_major=30
min_sdk=29

profile=release
skip_rust=false
abis=()

while [[ $# -gt 0 ]]; do
    case "$1" in
        --debug) profile=debug ;;
        --apk-only) skip_rust=true ;;
        --abi)
            if [[ $# -lt 2 || ! "$2" =~ ^(arm64-v8a|x86_64)$ ]]; then
                echo "error: --abi takes arm64-v8a or x86_64" >&2
                exit 2
            fi
            abis+=("$2")
            shift
            ;;
        -h | --help)
            usage
            exit 0
            ;;
        *)
            echo "error: unknown option: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
    shift
done
if [[ ${#abis[@]} -eq 0 ]]; then
    abis=(arm64-v8a x86_64)
fi

if [[ -n "${JAVA_HOME:-}" ]]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
export ANDROID_HOME="$sdk"

# cargo-ndk exports ANDROID_PLATFORM with the minimum API level, and Slint's build script then looks for
# a platform of that level. Name the one the app compiles against.
android_jar="$sdk/platforms/$sdk_platform/android.jar"
if [[ ! -f "$android_jar" || ! -d "$sdk/build-tools/$build_tools" ]]; then
    echo "error: the SDK in $sdk needs platforms;$sdk_platform and build-tools;$build_tools" >&2
    echo "       sdkmanager \"platforms;$sdk_platform\" \"build-tools;$build_tools\"" >&2
    exit 1
fi
export ANDROID_JAR="$android_jar"
export ANDROID_BUILD_TOOLS_VERSION="$build_tools"

# Prints the major version of an NDK directory, or nothing.
ndk_major_of() {
    sed -n 's/^Pkg.Revision = \([0-9]*\)\..*/\1/p' "$1/source.properties" 2>/dev/null || true
}

find_ndk() {
    local ndk_dir="" newest=0 major candidate
    if [[ -n "${ANDROID_NDK_HOME:-}" ]]; then
        ndk_dir="$ANDROID_NDK_HOME"
    else
        for candidate in "$sdk"/ndk/*/; do
            major=$(ndk_major_of "$candidate")
            if [[ "$major" =~ ^[0-9]+$ && "$major" -gt "$newest" ]]; then
                newest="$major"
                ndk_dir="${candidate%/}"
            fi
        done
    fi
    major=$(ndk_major_of "$ndk_dir")
    if [[ ! "$major" =~ ^[0-9]+$ || "$major" -lt "$ndk_major" ]]; then
        echo "error: no NDK r$ndk_major or newer (found: ${ndk_dir:-none}). Slint's prebuilt Skia needs its C++ library." >&2
        echo "       sdkmanager \"ndk;30.0.16248370\", or point ANDROID_NDK_HOME at r$ndk_major or newer" >&2
        exit 1
    fi
    export ANDROID_NDK_HOME="$ndk_dir"
    # skia-bindings reads this one.
    export ANDROID_NDK="$ndk_dir"
}

if [[ "$skip_rust" == false ]]; then
    find_ndk
    cargo_args=(build -p openbridge --lib)
    if [[ "$profile" == release ]]; then
        cargo_args+=(--release)
    fi
    targets=()
    for abi in "${abis[@]}"; do
        targets+=(-t "$abi")
    done
    cargo ndk "${targets[@]}" -P "$min_sdk" -o android/app/src/main/jniLibs "${cargo_args[@]}"
fi

# An APK without the library installs and then stops at its start.
for abi in "${abis[@]}"; do
    if [[ ! -f "android/app/src/main/jniLibs/$abi/libopenbridge.so" ]]; then
        echo "error: android/app/src/main/jniLibs/$abi/libopenbridge.so is missing" >&2
        exit 1
    fi
done

(cd android && ./gradlew "assemble${profile^}" --no-daemon --console=plain --max-workers=4 \
    -Dorg.gradle.jvmargs="-Xmx3g -XX:MaxMetaspaceSize=1g -Dfile.encoding=UTF-8" \
    "-Popenbridge.abis=$(IFS=,; echo "${abis[*]}")")

version=$(sed -n 's/^version = "\([^"]*\)"/\1/p' Cargo.toml | head -n 1)
name="OpenBridge-$version"
if [[ "$profile" == debug ]]; then
    name+="-debug"
fi
mkdir -p dist
cp "android/app/build/outputs/apk/$profile/app-$profile.apk" "dist/$name.apk"
(cd dist && sha256sum "$name.apk" >"$name.apk.sha256")
echo "APK: dist/$name.apk"
