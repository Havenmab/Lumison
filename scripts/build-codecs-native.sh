#!/usr/bin/env bash
# Builds libcadence-codecs.so (the pure-Rust ALAC/E-AC-3 JNI library) for arm64-v8a and stages it
# into the git-ignored app/src/main/jniLibs/arm64-v8a directory. The library only links Android's
# system libraries; no Apple FairPlay/StoreServices binaries are involved.
#
# Needs cargo with the `aarch64-linux-android` target and the Android NDK:
#   ANDROID_NDK_HOME=/path/to/ndk scripts/build-codecs-native.sh
#   scripts/build-codecs-native.sh    # defaults to $ANDROID_HOME/ndk/27.1.12297006
set -euo pipefail

cd "$(dirname "$0")/.."

API=31 # minSdk in app/build.gradle.kts
CRATE="native/cadence-codecs-rs"
DEST="app/src/main/jniLibs/arm64-v8a"
OUT="$DEST/libcadence-codecs.so"
BUILT="$CRATE/target/aarch64-linux-android/release/libcadence_codecs.so"

# Locate the NDK: explicit ANDROID_NDK_HOME, then the pinned version under ANDROID_HOME, then the
# newest installed NDK. Local properties / ~/Android/Sdk cover local builds.
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK_DIR" ]]; then
    SDK_DIR="$(sed -n 's/^sdk.dir=//p' local.properties 2>/dev/null | tr -d '\r' || true)"
fi
if [[ -z "$SDK_DIR" ]]; then
    SDK_DIR="$HOME/Android/Sdk"
fi

NDK="${ANDROID_NDK_HOME:-}"
if [[ -z "$NDK" ]]; then
    NDK="$SDK_DIR/ndk/27.1.12297006"
    if [[ ! -d "$NDK" ]]; then
        NDK="$(ls -d "$SDK_DIR"/ndk/* 2>/dev/null | sort -V | tail -1 || true)"
    fi
fi
[[ -n "${NDK:-}" && -d "$NDK" ]] || { echo "Android NDK not found (set ANDROID_NDK_HOME, or install ndk;27.1.12297006 under $SDK_DIR)" >&2; exit 1; }

case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) HOST_TAG=windows-x86_64; CLANG=clang.exe ;;
    Darwin) HOST_TAG=darwin-x86_64; CLANG=clang ;;
    *) HOST_TAG=linux-x86_64; CLANG=clang ;;
esac
BIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
SYSROOT="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/sysroot"
[[ -x "$BIN/$CLANG" ]] || { echo "no clang at $BIN/$CLANG" >&2; exit 1; }

command -v cargo >/dev/null 2>&1 || { echo "cargo not found; install Rust and run: rustup target add aarch64-linux-android" >&2; exit 1; }
if command -v rustup >/dev/null 2>&1 \
    && ! rustup target list --installed 2>/dev/null | grep -qx aarch64-linux-android; then
    echo "installing Rust target aarch64-linux-android"
    rustup target add aarch64-linux-android
fi

# Target-scoped flags: only the Android target link gets the target/sysroot and 16 KB page size,
# so host build scripts and proc-macros are unaffected.
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$BIN/$CLANG"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C target-cpu=generic -C link-arg=--target=aarch64-linux-android$API -C link-arg=--sysroot=$SYSROOT -C link-arg=-Wl,-z,max-page-size=16384"

echo "building libcadence-codecs.so with NDK at $NDK"
(cd "$CRATE" && cargo build --release --target aarch64-linux-android)
[[ -f "$BUILT" ]] || { echo "cargo did not produce $BUILT" >&2; exit 1; }

mkdir -p "$DEST"
"$BIN/llvm-strip" --strip-all "$BUILT"
cp -f "$BUILT" "$OUT"

# Verify what gets packaged: arm64 ELF, Android bionic dependencies only (no Apple/Cadence
# libraries), 16 KB-compatible LOAD alignment, and the exact JNI entry points Kotlin binds.
elf_header="$("$BIN/llvm-readelf" -h "$OUT")"
grep -q 'Machine:.*AArch64' <<<"$elf_header" \
    || { echo "not an AArch64 ELF: $OUT" >&2; exit 1; }

needed="$("$BIN/llvm-readelf" -d "$OUT" | grep 'NEEDED' | sed -n 's/.*Shared library: \[\(.*\)\].*/\1/p' || true)"
[[ -n "$needed" ]] || { echo "no NEEDED entries in $OUT (expected Android system libraries)" >&2; exit 1; }
echo "NEEDED: $(echo "$needed" | tr '\n' ' ')"
if grep -E 'cadence-native|StoreServices|FairPlay|MediaPlatform|libc\+\+|c\+\+' <<<"$needed" >/dev/null; then
    echo "$OUT depends on an Apple or Cadence native library" >&2
    exit 1
fi
grep -qx 'libc.so' <<<"$needed" || { echo "$OUT is not linked against Android libc.so" >&2; exit 1; }

alignments="$("$BIN/llvm-readelf" -lW "$OUT" | awk '$1 == "LOAD" { print $NF }')"
[[ -n "$alignments" ]] || { echo "no LOAD segments in $OUT" >&2; exit 1; }
echo "LOAD alignments: $(echo "$alignments" | tr '\n' ' ')"
for align in $alignments; do
    value=$((align))
    if (( value < 0x4000 )); then
        echo "LOAD segment alignment $align in $OUT is below 16 KiB" >&2
        exit 1
    fi
done

syms="$("$BIN/llvm-nm" -D --defined-only "$OUT" | awk '{print $NF}')"
for name in \
    Java_app_cadence_backend_engine_media_NativeAlac_create \
    Java_app_cadence_backend_engine_media_NativeAlac_maxOutputBytes \
    Java_app_cadence_backend_engine_media_NativeAlac_decode \
    Java_app_cadence_backend_engine_media_NativeAlac_destroy \
    Java_app_cadence_backend_engine_media_NativeAlac_analyzeFrames \
    Java_app_cadence_backend_engine_media_NativeEac3_create \
    Java_app_cadence_backend_engine_media_NativeEac3_maxOutputBytes \
    Java_app_cadence_backend_engine_media_NativeEac3_decode \
    Java_app_cadence_backend_engine_media_NativeEac3_reset \
    Java_app_cadence_backend_engine_media_NativeEac3_destroy; do
    grep -qx "$name" <<<"$syms" || { echo "missing JNI symbol $name in $OUT" >&2; exit 1; }
done

echo "staged $OUT ($(wc -c <"$OUT" | tr -d ' ') bytes, sha256 $(sha256sum "$OUT" | awk '{print $1}'))"
