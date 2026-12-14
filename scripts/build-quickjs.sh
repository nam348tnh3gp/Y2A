#!/usr/bin/env bash
# Build QuickJS-ng (qjs) cho Android arm64 và đặt vào jniLibs dưới tên libqjs.so.
# yt-dlp cần JS runtime để giải chữ ký / n-challenge của YouTube (qua yt-dlp-ejs).
# Đặt tên lib*.so để Android tự giải nén vào nativeLibraryDir (thư mục được phép exec,
# cùng cách app đang dùng cho libffmpeg.so).
set -euo pipefail

QJS_TAG="${QJS_TAG:-v0.18.0}"          # yt-dlp yêu cầu quickjs-ng >= 0.12.0
API="${ANDROID_API:-29}"
OUT_DIR="${OUT_DIR:-app/src/main/jniLibs/arm64-v8a}"

# ---- tìm NDK ----
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}"
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
  NDK="$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1 || true)"
fi
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "NDK chưa có, cài bằng sdkmanager..."
  yes | sdkmanager --install "ndk;27.2.12479018" >/dev/null
  NDK="${ANDROID_SDK_ROOT:-$ANDROID_HOME}/ndk/27.2.12479018"
fi
echo "NDK: $NDK"

WORK="$(mktemp -d)"
git clone -q --depth 1 --branch "$QJS_TAG" https://github.com/quickjs-ng/quickjs "$WORK/quickjs"

cmake -S "$WORK/quickjs" -B "$WORK/build" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM="android-$API" \
  -DCMAKE_BUILD_TYPE=Release \
  -DQJS_ENABLE_INSTALL=OFF
cmake --build "$WORK/build" --target qjs_exe -j"$(nproc)"

mkdir -p "$OUT_DIR"
cp "$WORK/build/qjs" "$OUT_DIR/libqjs.so"
"$NDK"/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip --strip-unneeded "$OUT_DIR/libqjs.so" || true
chmod 755 "$OUT_DIR/libqjs.so"

echo "== libqjs.so =="
ls -la "$OUT_DIR/libqjs.so"
file "$OUT_DIR/libqjs.so" || true
"$NDK"/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf -d "$OUT_DIR/libqjs.so" | grep NEEDED || true
rm -rf "$WORK"
