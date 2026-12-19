#!/usr/bin/env bash
# Build QuickJS (qjs) cho Android arm64 và đặt vào jniLibs dưới tên libqjs.so.
# QJS_FLAVOR=bellard (mặc định): QuickJS gốc của Fabrice Bellard — nhanh hơn quickjs-ng trên bundle giải challenge
#   của yt-dlp-ejs (quickjs-ng có hồi quy hiệu năng so với bản gốc). Build lỗi thì tự quay về quickjs-ng.
# QJS_FLAVOR=ng: quickjs-ng (QJS_TAG).
# yt-dlp cần JS runtime để giải chữ ký / n-challenge của YouTube (qua yt-dlp-ejs).
# Đặt tên lib*.so để Android tự giải nén vào nativeLibraryDir (thư mục được phép exec,
# cùng cách app đang dùng cho libffmpeg.so).
set -euo pipefail

QJS_FLAVOR="${QJS_FLAVOR:-bellard}"
BELLARD_REF="${BELLARD_REF:-6daaa0f12ac4614ffe81376f6f86cc962d4693e7}"   # commit master của bellard/quickjs (VERSION 2026-06-04)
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
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"

build_bellard() {
  local src="$WORK/bellard"
  git init -q "$src" || return 1
  git -C "$src" remote add origin https://github.com/bellard/quickjs || return 1
  git -C "$src" fetch -q --depth 1 origin "$BELLARD_REF" || return 1
  git -C "$src" checkout -q FETCH_HEAD || return 1
  ( cd "$src" || exit 1
    local ver; ver="$(cat VERSION)"
    local defs=(-D_GNU_SOURCE "-DCONFIG_VERSION=\"$ver\"")
    local srcs=(quickjs.c dtoa.c libregexp.c libunicode.c cutils.c quickjs-libc.c)
    # repl.c cần qjsc chạy trên máy build (host) → build host-qjsc bằng gcc
    gcc -O1 "${defs[@]}" '-DCONFIG_CC="gcc"' '-DCONFIG_PREFIX="/usr/local"' qjsc.c "${srcs[@]}" -lm -ldl -lpthread -o host-qjsc || exit 1
    ./host-qjsc -s -c -o repl.c -m repl.js || exit 1
    # Không bật CONFIG_TEMPORAL_INTL: yt-dlp-ejs không cần Intl/Temporal → nhỏ và khởi động nhanh hơn
    "$TC/aarch64-linux-android${API}-clang" -O2 -fwrapv -funsigned-char "${defs[@]}" -I. \
      qjs.c repl.c "${srcs[@]}" -lm -o "$WORK/qjs-bellard" || exit 1
  ) || return 1
  cp "$WORK/qjs-bellard" "$WORK/qjs-out"
}

build_ng() {
  git clone -q --depth 1 --branch "$QJS_TAG" https://github.com/quickjs-ng/quickjs "$WORK/quickjs"
  cmake -S "$WORK/quickjs" -B "$WORK/build" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM="android-$API" \
    -DCMAKE_BUILD_TYPE=Release \
    -DQJS_ENABLE_INSTALL=OFF
  cmake --build "$WORK/build" --target qjs_exe -j"$(nproc)"
  cp "$WORK/build/qjs" "$WORK/qjs-out"
}

if [ "$QJS_FLAVOR" = "bellard" ]; then
  if build_bellard; then
    echo "✅ Đã build QuickJS gốc (Bellard) @ $BELLARD_REF"
  else
    echo "⚠️ Build QuickJS gốc lỗi → quay về quickjs-ng $QJS_TAG"
    build_ng
  fi
else
  build_ng
fi

mkdir -p "$OUT_DIR"
cp "$WORK/qjs-out" "$OUT_DIR/libqjs.so"
"$TC"/llvm-strip --strip-unneeded "$OUT_DIR/libqjs.so" || true
chmod 755 "$OUT_DIR/libqjs.so"

echo "== libqjs.so =="
ls -la "$OUT_DIR/libqjs.so"
file "$OUT_DIR/libqjs.so" || true
"$TC"/llvm-readelf -d "$OUT_DIR/libqjs.so" | grep NEEDED || true
rm -rf "$WORK"
