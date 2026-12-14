#!/usr/bin/env bash
# Lấy FFmpeg (aarch64) từ Termux KÈM ĐẦY ĐỦ thư viện phụ thuộc.
# Bản Termux ffmpeg là binary động: cần libx264, libass, libmp3lame, libopus, libc++_shared...
# Chỉ copy libav*/libsw* là không đủ → binary không chạy được ("ffmpeg is not installed").
#
# Kết quả:
#   app/src/main/jniLibs/arm64-v8a/libffmpeg.so, libffprobe.so  (exec được từ nativeLibraryDir)
#   app/src/main/assets/ffmpeg/lib/*                            (toàn bộ .so phụ thuộc, theo đúng tên NEEDED)
# Đệ quy: thiếu NEEDED nào → tự tìm gói Termux chứa nó, tải + giải nén + lặp lại tới khi đủ.
# Build FAIL nếu cuối cùng vẫn còn thư viện NEEDED không tìm được.
set -euo pipefail

BASES=(
  "https://packages.termux.dev/apt/termux-main"
  "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main"
)
OUT_BIN="${OUT_BIN:-app/src/main/jniLibs/arm64-v8a}"
OUT_LIB="${OUT_LIB:-app/src/main/assets/ffmpeg/lib}"
WORK="$(mktemp -d)"
mkdir -p "$OUT_BIN" "$OUT_LIB" "$WORK/debs" "$WORK/root"
export WORK OUT_BIN OUT_LIB

BASE=""
for b in "${BASES[@]}"; do
  if curl -fsSL --retry 3 -o "$WORK/Packages" "$b/dists/stable/main/binary-aarch64/Packages"; then BASE="$b"; break; fi
done
[ -n "$BASE" ] || { echo "❌ Không tải được Packages index"; exit 1; }
echo "📥 Repo: $BASE"
export BASE_URLS="${BASES[*]}" BASE_OK="$BASE"

python3 - "$WORK" "$OUT_BIN" "$OUT_LIB" <<'PY'
import os, re, shutil, subprocess, sys, concurrent.futures as cf

work, out_bin, out_lib = sys.argv[1:4]
bases = [os.environ['BASE_OK']] + [b for b in os.environ['BASE_URLS'].split() if b != os.environ['BASE_OK']]
root = os.path.join(work, 'root')
pfx = os.path.join(root, 'data/data/com.termux/files/usr')
libdir = os.path.join(pfx, 'lib')

# ---- Packages index ----
pk, cur = {}, {}
for line in open(os.path.join(work, 'Packages'), encoding='utf-8', errors='ignore'):
    line = line.rstrip('\n')
    if not line:
        if 'Package' in cur: pk[cur['Package']] = cur
        cur = {}; continue
    if not line.startswith(' ') and ': ' in line:
        k, _, v = line.partition(': '); cur[k] = v

def deps(n):
    out = []
    for field in ('Depends', 'Pre-Depends'):
        for d in pk[n].get(field, '').split(','):
            d = d.strip().split('|')[0].strip().split(' ')[0].split('(')[0].strip()
            if d: out.append(d)
    return out

installed = set()
def install_closure(seeds):
    """Tải + giải nén seeds và toàn bộ Depends (đệ quy)."""
    todo, new = list(seeds), {}
    while todo:
        n = todo.pop()
        if n in installed or n in new or n not in pk: continue
        new[n] = pk[n]
        todo += deps(n)
    def fetch(item):
        n, p = item
        f = p['Filename']; out = os.path.join(work, 'debs', os.path.basename(f))
        for b in bases:
            if subprocess.run(['curl', '-fsSL', '--retry', '3', '-o', out, f'{b}/{f}']).returncode == 0:
                return n, out
        raise SystemExit(f'❌ Không tải được {f}')
    with cf.ThreadPoolExecutor(8) as ex:
        for n, deb in ex.map(fetch, new.items()):
            subprocess.run(['dpkg-deb', '-x', deb, root], check=True)
            installed.add(n)
    return list(new)

# Gói "Essential" (libcurl...) thường không nằm trong Depends nhưng binary vẫn NEEDED
install_closure(['ffmpeg', 'libcurl', 'libc++', 'libandroid-support', 'libbz2', 'liblzma', 'libnghttp3'])
print(f'📦 {len(installed)} gói ban đầu')

if not os.path.isfile(os.path.join(pfx, 'bin/ffmpeg')):
    raise SystemExit('❌ Không thấy ffmpeg binary')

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

ALIAS = {'libcrypto': 'openssl', 'libssl': 'openssl', 'libc++_shared': 'libc++', 'libpng16': 'libpng',
         'libglib-2.0': 'glib', 'libgobject-2.0': 'glib', 'libgio-2.0': 'glib', 'libgmodule-2.0': 'glib',
         'libsqlite3': 'libsqlite', 'libxml2': 'libxml2', 'libvulkan': 'vulkan-loader-generic'}

def find_pkgs(soname):
    """libfoo.so / libfoo.so.1 / libfoo-1.2.so → gói Termux chứa nó (thử tên giữ nguyên số trước)."""
    raw = re.split(r'\.so', soname)[0]
    nodigit = re.sub(r'[-_.]?\d+(\.\d+)*$', '', raw) or raw
    cands = []
    for stem in (raw, nodigit):
        base = stem[3:] if stem.startswith('lib') else stem
        cands += [ALIAS.get(stem), stem, 'lib' + base, base,
                  stem.replace('_', '-'), ('lib' + base).replace('_', '-'), base.replace('_', '-')]
    for c in dict.fromkeys(c for c in cands if c):
        if c in pk:
            return [] if c in installed else [c]
    return []

roots = [os.path.join(pfx, 'bin', 'ffmpeg')]
probe = os.path.join(pfx, 'bin', 'ffprobe')
if os.path.exists(probe): roots.append(probe)

# Vòng lặp: BFS NEEDED → thiếu thì tìm gói → tải → BFS lại, tới khi không còn gì mới
for rnd in range(1, 11):
    done, missing, queue = set(), set(), []
    for r in roots: queue += needed(r)
    while queue:
        name = queue.pop()
        if name in done or name in SYSTEM: continue
        done.add(name)
        src = os.path.join(libdir, name)
        if not os.path.exists(src):
            missing.add(name); continue
        queue += needed(src)
    if not missing: break
    progressed = False
    for m in sorted(missing):
        pkgs = find_pkgs(m)
        if pkgs:
            print(f'🔎 vòng {rnd}: {m} → {", ".join(pkgs)}')
            install_closure(pkgs); progressed = True
        else:
            print(f'⚠️  không tìm thấy gói cho {m}')
    if not progressed: break

missing = {n for n in done if n not in SYSTEM and not os.path.exists(os.path.join(libdir, n))}
if missing:
    print('❌ Thiếu thư viện:', ', '.join(sorted(missing)))
    sys.exit(1)

# ---- Copy kết quả ----
shutil.copy(roots[0], os.path.join(out_bin, 'libffmpeg.so'))
if len(roots) > 1: shutil.copy(probe, os.path.join(out_bin, 'libffprobe.so'))
for f in os.listdir(out_lib): os.remove(os.path.join(out_lib, f))
for name in sorted(done - SYSTEM):
    shutil.copy(os.path.realpath(os.path.join(libdir, name)), os.path.join(out_lib, name))   # dereference symlink, giữ tên NEEDED
total = sum(os.path.getsize(os.path.join(out_lib, f)) for f in os.listdir(out_lib))
print(f'✅ {len(done - SYSTEM)} thư viện, {total/1e6:.1f} MB (chưa nén), {len(installed)} gói')
PY

# Strip symbol (llvm-strip của NDK) để giảm dung lượng ~20-40%. Không có NDK thì bỏ qua.
STRIP="$(ls -d "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/nonexistent}}"/ndk/*/toolchains/llvm/prebuilt/*/bin/llvm-strip 2>/dev/null | sort -V | tail -1 || true)"
if [ -n "$STRIP" ] && [ -x "$STRIP" ]; then
  echo "✂️  Strip bằng $STRIP"
  du -sk "$OUT_LIB" "$OUT_BIN" | awk '{s+=$1} END {print "   trước: " s/1024 " MB"}'
  for f in "$OUT_LIB"/* "$OUT_BIN"/libffmpeg.so "$OUT_BIN"/libffprobe.so; do
    [ -f "$f" ] && "$STRIP" --strip-unneeded "$f" 2>/dev/null || true
  done
  du -sk "$OUT_LIB" "$OUT_BIN" | awk '{s+=$1} END {print "   sau:   " s/1024 " MB"}'
else
  echo "⚠️ Không thấy llvm-strip trong NDK → bỏ qua bước strip"
fi

chmod 755 "$OUT_BIN/libffmpeg.so" "$OUT_BIN/libffprobe.so" 2>/dev/null || true
ls -la "$OUT_BIN" | head
du -sh "$OUT_LIB"
rm -rf "$WORK"
