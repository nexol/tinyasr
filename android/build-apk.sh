#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
ANDROID_DIR="$ROOT_DIR/android"
NDK_DIR="${ANDROID_NDK_HOME:-$(ls -d /opt/android-sdk/ndk/* 2>/dev/null | sort -V | tail -n1)}"
NDK_BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"

echo "[1/4] Building libtinyasr.a for aarch64-linux-android..."
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_BIN/aarch64-linux-android26-clang" \
CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="$NDK_BIN/llvm-ar" \
cargo build --manifest-path "$ROOT_DIR/Cargo.toml" --release --target aarch64-linux-android --features c-api

echo "[2/4] Linking libtinyasr_jni.so (arm64-v8a, 16KB aligned)..."
mkdir -p "$ANDROID_DIR/app/src/main/jniLibs/arm64-v8a"
"$NDK_BIN/aarch64-linux-android26-clang" -shared -fPIC -O2 \
  -Wl,-z,max-page-size=16384 \
  -I"$ROOT_DIR/include" \
  "$ANDROID_DIR/app/src/main/cpp/tinyasr_jni.c" \
  "$ROOT_DIR/target/aarch64-linux-android/release/libtinyasr.a" \
  -llog -lm \
  -o "$ANDROID_DIR/app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so"
"$NDK_BIN/llvm-strip" --strip-unneeded "$ANDROID_DIR/app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so"

echo "[3/4] Staging bundled Korean + English + VAD + LID + TinyPar models..."
mkdir -p "$ANDROID_DIR/app/src/main/assets/models"
for f in ko.tzf en-ru-uk.tzf silero_vad.onnx tinypar.tpar tinylid.bin; do
  cp "$ROOT_DIR/models/${f}.gz" "$ANDROID_DIR/app/src/main/assets/models/${f}.gz.bin"
done

echo "[4/4] Building Release APK..."
gradle -p "$ANDROID_DIR" --no-daemon assembleRelease
echo "Done: $ANDROID_DIR/app/build/outputs/apk/release/app-release.apk"
