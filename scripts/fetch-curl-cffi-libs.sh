#!/usr/bin/env bash
# Lấy các thư viện .so đi kèm wheel Android của curl_cffi (curl_cffi.libs/*.so, vd libc++_shared-<hash>.so)
# và đặt vào jniLibs để Android linker tìm thấy theo SONAME.
# Lý do: _wrapper.abi3.so khai báo NEEDED libc++_shared-<hash>.so + RUNPATH $ORIGIN/../curl_cffi.libs,
# nhưng Chaquopy chỉ giải nén riêng file .so được import, không giải nén thư mục curl_cffi.libs/
# → import curl_cffi lỗi → yt-dlp báo "curl_cffi is not installed".
# Phiên bản phải khớp app/build.gradle.kts.
set -euo pipefail

VER="${CURL_CFFI_VERSION:-0.17.1}"
PYV="${CURL_CFFI_PYVER:-3.13}"
API="${CURL_CFFI_ANDROID_API:-24}"
OUT_DIR="${OUT_DIR:-app/src/main/jniLibs/arm64-v8a}"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$OUT_DIR"

echo "📥 curl_cffi==$VER (cp${PYV/./}, android_${API}_arm64_v8a)"
python3 -m pip download "curl_cffi==$VER" --no-deps --only-binary=:all: \
  --platform "android_${API}_arm64_v8a" --python-version "$PYV" --implementation cp \
  -d "$WORK" -q
WHL="$(ls "$WORK"/curl_cffi-*.whl | head -1)"
unzip -q -o "$WHL" -d "$WORK/x"

shopt -s nullglob
LIBS=("$WORK"/x/curl_cffi.libs/*.so*)
if [ ${#LIBS[@]} -eq 0 ]; then
  echo "❌ Wheel không có curl_cffi.libs/*.so — kiểm tra lại phiên bản / tag Android"
  exit 1
fi
for f in "${LIBS[@]}"; do
  cp -v "$f" "$OUT_DIR/$(basename "$f")"
done

# Kiểm tra: mọi NEEDED của _wrapper (trừ lib hệ thống / libpython) phải có trong jniLibs
WRAP="$(ls "$WORK"/x/curl_cffi/_wrapper*.so | head -1)"
SYSTEM_RE='^(libc|libm|libdl|liblog|libz|libandroid|libpython[0-9.]*)\.so$'
missing=0
for n in $(readelf -d "$WRAP" | sed -n 's/.*NEEDED.*\[\(.*\)\]/\1/p'); do
  if [[ "$n" =~ $SYSTEM_RE ]]; then continue; fi
  if [ ! -f "$OUT_DIR/$n" ]; then echo "❌ Thiếu $n trong $OUT_DIR"; missing=1; fi
done
[ "$missing" -eq 0 ] || exit 1
echo "✅ curl_cffi: đã đặt $(( ${#LIBS[@]} )) thư viện phụ thuộc vào $OUT_DIR"
