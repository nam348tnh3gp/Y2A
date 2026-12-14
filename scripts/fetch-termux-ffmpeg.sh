#!/usr/bin/env bash
# Lấy FFmpeg (aarch64) từ Termux KÈM ĐẦY ĐỦ thư viện phụ thuộc.
# Bản Termux ffmpeg là binary động: cần libx264, libass, libmp3lame, libopus, libc++_shared...
# Chỉ copy libav*/libsw* là không đủ → binary không chạy được ("ffmpeg is not installed").
#
# Kết quả:
#   app/src/main/jniLibs/arm64-v8a/libffmpeg.so, libffprobe.so  (exec được từ nativeLibraryDir)
#   app/src/main/assets/ffmpeg/lib/*                            (toàn bộ .so phụ thuộc, theo đúng tên NEEDED)
# Build FAIL nếu còn thư viện NEEDED nào chưa có.
set -euo pipefail

BASES=(
  "https://packages.termux.dev/apt/termux-main"
  "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main"
)
OUT_BIN="${OUT_BIN:-app/src/main/jniLibs/arm64-v8a}"
OUT_LIB="${OUT_LIB:-app/src/main/assets/ffmpeg/lib}"
WORK="$(mktemp -d)"
mkdir -p "$OUT_BIN" "$OUT_LIB" "$WORK/debs" "$WORK/root"

BASE=""
for b in "${BASES[@]}"; do
  if curl -fsSL --retry 3 -o "$WORK/Packages" "$b/dists/stable/main/binary-aarch64/Packages"; then BASE="$b"; break; fi
done
[ -n "$BASE" ] || { echo "❌ Không tải được Packages index"; exit 1; }
echo "📥 Repo: $BASE"

# 1) Tính closure Depends của ffmpeg → danh sách file .deb
python3 - "$WORK/Packages" > "$WORK/deb-list.txt" <<'PY'
import sys
pk, cur = {}, {}
for line in open(sys.argv[1], encoding='utf-8', errors='ignore'):
    line = line.rstrip('\n')
    if not line:
        if 'Package' in cur:
            pk[cur['Package']] = cur
        cur = {}
        continue
    if not line.startswith(' ') and ': ' in line:
        k, _, v = line.partition(': ')
        cur[k] = v
seen, todo = {}, ['ffmpeg']
while todo:
    n = todo.pop()
    if n in seen or n not in pk:
        continue
    seen[n] = pk[n]
    for d in pk[n].get('Depends', '').split(','):
        d = d.strip().split('|')[0].strip().split(' ')[0].split('(')[0].strip()
        if d:
            todo.append(d)
for n, p in sorted(seen.items()):
    print(p['Filename'])
PY
echo "📦 $(wc -l < "$WORK/deb-list.txt") gói trong closure"

# 2) Tải song song + giải nén tất cả
export WORK; export BASES_STR="${BASES[*]}"   # mảng không export được → dùng chuỗi
fetch() {
  f="$1"; out="$WORK/debs/$(basename "$f")"
  for b in $BASES_STR; do
    curl -fsSL --retry 3 -o "$out" "$b/$f" && return 0
  done
  echo "❌ Không tải được $f" >&2; return 1
}
export -f fetch
xargs -P 8 -I{} bash -c 'fetch {}' < "$WORK/deb-list.txt"
for d in "$WORK"/debs/*.deb; do dpkg-deb -x "$d" "$WORK/root"; done

PFX="$WORK/root/data/data/com.termux/files/usr"
[ -f "$PFX/bin/ffmpeg" ] || { echo "❌ Không thấy ffmpeg binary"; exit 1; }

# 3) BFS theo NEEDED, chỉ copy thư viện thực sự cần
python3 - "$PFX" "$OUT_BIN" "$OUT_LIB" <<'PY'
import os, re, shutil, subprocess, sys

pfx, out_bin, out_lib = sys.argv[1:4]
libdir = os.path.join(pfx, 'lib')

# Thư viện có sẵn trong Android (NDK public libs) → không cần đóng gói
SYSTEM = {
    'libc.so', 'libm.so', 'libdl.so', 'liblog.so', 'libandroid.so', 'libz.so',
    'libEGL.so', 'libGLESv1_CM.so', 'libGLESv2.so', 'libGLESv3.so', 'libvulkan.so',
    'libOpenSLES.so', 'libOpenMAXAL.so', 'libmediandk.so', 'libnativewindow.so',
    'libjnigraphics.so', 'libaaudio.so', 'libamidi.so', 'libcamera2ndk.so',
    'libsync.so', 'libbinder_ndk.so', 'libstdc++.so',
}

def needed(path):
    out = subprocess.run(['readelf', '-d', path], capture_output=True, text=True, check=True).stdout
    return re.findall(r'\(NEEDED\)\s+Shared library: \[([^\]]+)\]', out)

# copy binary
shutil.copy(os.path.join(pfx, 'bin', 'ffmpeg'), os.path.join(out_bin, 'libffmpeg.so'))
roots = [os.path.join(pfx, 'bin', 'ffmpeg')]
probe = os.path.join(pfx, 'bin', 'ffprobe')
if os.path.exists(probe):
    shutil.copy(probe, os.path.join(out_bin, 'libffprobe.so'))
    roots.append(probe)

for f in os.listdir(out_lib):
    os.remove(os.path.join(out_lib, f))

queue, done, missing = [], set(), set()
for r in roots:
    queue += needed(r)
while queue:
    name = queue.pop()
    if name in done or name in SYSTEM:
        continue
    done.add(name)
    src = os.path.join(libdir, name)
    if not os.path.exists(src):
        missing.add(name)
        continue
    shutil.copy(os.path.realpath(src), os.path.join(out_lib, name))   # dereference symlink, giữ tên NEEDED
    queue += needed(src)

if missing:
    print('❌ Thiếu thư viện:', ', '.join(sorted(missing)))
    sys.exit(1)

total = sum(os.path.getsize(os.path.join(out_lib, f)) for f in os.listdir(out_lib))
print(f'✅ {len(done)} thư viện, {total/1e6:.1f} MB (chưa nén)')
PY

chmod 755 "$OUT_BIN/libffmpeg.so" "$OUT_BIN/libffprobe.so" 2>/dev/null || true
ls -la "$OUT_BIN" | head
du -sh "$OUT_LIB"
rm -rf "$WORK"
