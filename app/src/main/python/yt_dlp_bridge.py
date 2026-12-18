import os
import sys
import traceback

# ============================================================
# curl_cffi (impersonation cho TikTok…) — PHẢI import TRƯỚC `import yt_dlp`:
# yt_dlp.dependencies chỉ thử import 1 lần lúc nạp; lỗi thì coi như "curl_cffi is not installed".
# curl_cffi/__version__.py gọi importlib.metadata.metadata("curl_cffi") lúc import; nếu dist-info không
# đọc được trên Chaquopy → PackageNotFoundError (là ImportError) → cả gói bị coi là chưa cài.
# ============================================================
_CURL_CFFI_FALLBACK_VERSION = '0.17.1'   # giữ khớp với app/build.gradle.kts
_CURL_CFFI_ERR = None


def _prepare_curl_cffi():
    global _CURL_CFFI_ERR
    try:
        import importlib.metadata as md
        _orig_version, _orig_metadata = md.version, md.metadata

        def _is_cc(name):
            return str(name).lower().replace('-', '_') == 'curl_cffi'

        def version(name):
            try:
                return _orig_version(name)
            except md.PackageNotFoundError:
                if _is_cc(name):
                    return _CURL_CFFI_FALLBACK_VERSION
                raise

        def metadata(name):
            try:
                return _orig_metadata(name)
            except md.PackageNotFoundError:
                if _is_cc(name):
                    return {'Summary': 'libcurl ffi bindings for Python, with impersonation support',
                            'Name': 'curl_cffi', 'Version': _CURL_CFFI_FALLBACK_VERSION}
                raise

        md.version, md.metadata = version, metadata
    except Exception:
        pass
    try:
        import curl_cffi  # noqa: F401
    except BaseException:
        tb = traceback.format_exc().strip().splitlines()
        _CURL_CFFI_ERR = ' | '.join(l.strip() for l in tb[-4:])
        for m in [m for m in sys.modules if m == 'curl_cffi' or m.startswith('curl_cffi.')]:
            del sys.modules[m]


_prepare_curl_cffi()

import yt_dlp
import os
import json
import threading
import urllib.request
import re
import time
import tempfile
import urllib.parse


def _ensure_tmpdir():
    """Chaquopy đặt TMPDIR=<cache>/chaquopy/tmp nhưng thư mục này có thể chưa tồn tại
    → tempfile báo 'No usable temporary directory' và yt-dlp-ejs (QuickJS) không giải được challenge."""
    for k in ('TMPDIR', 'TEMP', 'TMP'):
        d = os.environ.get(k)
        if d:
            try:
                os.makedirs(d, exist_ok=True)
            except Exception:
                pass
    tempfile.tempdir = None   # buộc tempfile dò lại


_ensure_tmpdir()

# ============================================================
# Cancel flag — chia sẻ giữa các lần gọi từ Kotlin
# ============================================================
_cancel_event = threading.Event()
_downloading = threading.Event()   # chỉ đặt trong download(); cờ hủy cũ không được làm hỏng preview

# Lấy exception class để raise khi user hủy.
# yt-dlp hiện đại có DownloadCancelled, fallback nếu không có.
try:
    from yt_dlp.utils import DownloadCancelled as _CancelExc
except ImportError:
    class _CancelExc(Exception):
        pass


class DownloadProgress:
    def __init__(self):
        self.status = "idle"
        self.percent = 0.0
        self.speed = ""
        self.eta = -1
        self.filename = ""
        self.error = None


current_progress = DownloadProgress()


# ============================================================
# Log buffer — gom toàn bộ output của yt-dlp để Kotlin hiển thị
# ============================================================
_ANSI = re.compile(r'\x1b\[[0-9;]*[A-Za-z]')
_LOG_MAX = 1500
_log_lock = threading.Lock()
_log_lines = []     # list[str]
_log_base = 0       # chỉ số tuyệt đối của phần tử đầu tiên trong _log_lines
_log_t0 = time.time()
_TS_KEYS = ('Extracting URL', 'Solving JS', 'Downloading item', 'Download completed', 'Merging formats', 'Finished downloading')


def _log_add(level, msg):
    global _log_base
    msg = _ANSI.sub('', str(msg)).rstrip()
    if not msg:
        return
    prefix = {'warning': 'WARNING: ', 'error': 'ERROR: '}.get(level, '')
    with _log_lock:
        for line in msg.splitlines():
            # yt-dlp đã tự thêm "ERROR: "/"WARNING: " vào message → không thêm lần nữa
            if prefix and line.startswith(prefix):
                full = line
            else:
                full = prefix + line
            # bỏ dòng trùng liên tiếp (vd lỗi vừa vào logger vừa bị bắt ở except)
            if _log_lines and _log_lines[-1].endswith(full):
                continue
            if any(k in full for k in _TS_KEYS):   # gắn mốc thời gian để biết bước nào chậm
                t = int(time.time() - _log_t0)
                full = f'[{t // 60}:{t % 60:02d}] {full}'
            _log_lines.append(full)
        extra = len(_log_lines) - _LOG_MAX
        if extra > 0:
            del _log_lines[:extra]
            _log_base += extra


def _log_clear():
    global _log_base, _log_t0
    _log_t0 = time.time()
    with _log_lock:
        _log_base += len(_log_lines)
        _log_lines.clear()


class _YdlLogger:
    def debug(self, msg):
        # yt-dlp gửi cả thông báo thường (info) vào debug()
        _log_add('debug', msg)

    def info(self, msg):
        _log_add('info', msg)

    def warning(self, msg):
        _log_add('warning', msg)

    def error(self, msg):
        _log_add('error', msg)


def get_log(since="0"):
    """
    Kotlin gọi định kỳ. since = chỉ số tuyệt đối dòng đã nhận.
    Trả JSON: {'next': int, 'lines': [str]}
    """
    try:
        since = int(since)
    except Exception:
        since = 0
    with _log_lock:
        start = max(since, _log_base)
        offset = start - _log_base
        lines = _log_lines[offset:]
        nxt = _log_base + len(_log_lines)
    return json.dumps({'next': nxt, 'lines': lines})


# ============================================================
# Progress hook — kiểm tra cancel mỗi lần gọi
# ============================================================
def progress_hook(d):
    global current_progress

    # User bấm hủy → raise để yt-dlp dừng ngay
    if _cancel_event.is_set():
        raise _CancelExc("cancelled by user")

    status = d.get('status')
    if status == 'downloading':
        current_progress.status = "downloading"
        total = d.get('total_bytes') or d.get('total_bytes_estimate') or 0
        downloaded = d.get('downloaded_bytes', 0)
        current_progress.percent = (downloaded / total * 100) if total > 0 else 0.0
        current_progress.speed = d.get('_speed_str', '').strip()
        eta = d.get('eta')
        current_progress.eta = int(eta) if eta is not None else -1
        current_progress.filename = d.get('filename', '')
    elif status == 'finished':
        current_progress.status = "finished"
        current_progress.percent = 100.0
        current_progress.filename = d.get('filename', '')


# ============================================================
# API cho Kotlin — progress & cancel
# ============================================================

def get_progress(_args_json="{}"):
    """
    Kotlin gọi định kỳ (mỗi 1s) để lấy tiến độ.
    Trả JSON: status, percent, speed, eta, filename
    """
    p = current_progress
    return json.dumps({
        'status': p.status,
        'percent': p.percent,
        'speed': p.speed,
        'eta': p.eta,
        'filename': p.filename,
    })


def cancel_download(_args_json="{}"):
    """
    Đặt cờ hủy. progress_hook sẽ raise ở lần gọi kế tiếp,
    khiến yt-dlp dừng tải ngay lập tức.
    """
    _cancel_event.set()
    return json.dumps({'success': True})


# ============================================================
# API cho Kotlin — kiểm tra phiên bản yt-dlp
# ============================================================

def get_installed_version():
    return yt_dlp.version.__version__


def get_latest_version():
    try:
        url = "https://pypi.org/pypi/yt-dlp/json"
        with urllib.request.urlopen(url, timeout=10) as response:
            data = json.loads(response.read().decode())
            return data["info"]["version"]
    except Exception as e:
        return f"Error: {e}"


# ============================================================
# API cho Kotlin — lấy thông tin preview
# ============================================================

# ============================================================
# JS runtime (QuickJS) — để yt-dlp + yt-dlp-ejs giải chữ ký / n-challenge YouTube
# Kotlin gọi set_js_runtime() 1 lần lúc khởi động với đường dẫn libqjs.so
# ============================================================
_JS_RUNTIME_PATH = ""
_JS_INFO = ""


def set_js_runtime(path="", _unused="{}"):
    global _JS_RUNTIME_PATH, _JS_INFO
    _JS_RUNTIME_PATH = ""
    _JS_INFO = ""
    if not path or not os.path.exists(path):
        _JS_INFO = "không có (YouTube có thể thiếu format)"
        return json.dumps({'ok': False, 'info': _JS_INFO})
    try:
        probe = yt_dlp.YoutubeDL({
            'js_runtimes': {'quickjs': {'path': path}},
            'quiet': True,
            'no_warnings': True,
        })
        rt = probe._js_runtimes.get('quickjs')
        info = rt.info if rt else None
        if info and info.supported:
            _JS_RUNTIME_PATH = path
            _JS_INFO = f'{info.name} {info.version}'
            return json.dumps({'ok': True, 'info': _JS_INFO})
        _JS_INFO = f'chạy được nhưng không được hỗ trợ ({info})' if info else 'không chạy được'
    except Exception as e:
        _JS_INFO = f'lỗi: {e}'
    return json.dumps({'ok': False, 'info': _JS_INFO})


_ejs_patched = False
_QJS_TIMEOUT = 180   # giây; yt-dlp gốc KHÔNG đặt timeout cho QuickJS (có thể treo vô hạn)


def _patch_ejs():
    """1) QuickJS có timeout. 2) Giải challenge lỗi/timeout hoặc cho kết quả lỗi khi dùng player
    đã cache → xoá cache player đó rồi tính lại từ đầu (1 lần)."""
    global _ejs_patched
    if _ejs_patched:
        return
    try:
        import subprocess
        import pathlib
        from yt_dlp.extractor.youtube.jsc._builtin.ejs import EJSBaseJCP
        from yt_dlp.extractor.youtube.jsc._builtin.quickjs import QuickJSJCP
        from yt_dlp.extractor.youtube.jsc.provider import JsChallengeProviderError

        def run_with_timeout(self, stdin, /):
            tf = tempfile.NamedTemporaryFile(mode='w', suffix='.js', delete=False, encoding='utf-8')
            try:
                tf.write(stdin)
                tf.close()
                if _downloading.is_set() and _cancel_event.is_set():
                    raise JsChallengeProviderError('cancelled by user')
                proc = subprocess.Popen([self.runtime_info.path, '--script', tf.name],
                                        stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                        text=True, stdin=subprocess.DEVNULL)
                deadline = time.monotonic() + _QJS_TIMEOUT
                while True:
                    try:
                        out, err = proc.communicate(timeout=0.2)
                        break
                    except subprocess.TimeoutExpired:
                        if _downloading.is_set() and _cancel_event.is_set():
                            proc.kill()
                            proc.communicate()
                            _log_add('info', '[jsc] đã dừng QuickJS (người dùng hủy)')
                            raise JsChallengeProviderError('cancelled by user')
                        if time.monotonic() > deadline:
                            proc.kill()
                            proc.communicate()
                            raise JsChallengeProviderError(f'QuickJS chạy quá {_QJS_TIMEOUT}s (timeout)')
                if proc.returncode or err:
                    msg = f'Error running QuickJS process (returncode: {proc.returncode})'
                    if err:
                        msg = f'{msg}: {err.strip()}'
                    raise JsChallengeProviderError(msg)
                return out
            finally:
                pathlib.Path(tf.name).unlink(missing_ok=True)

        QuickJSJCP._run_js_runtime = run_with_timeout

        orig = EJSBaseJCP._real_bulk_solve

        def _clear(self, requests):
            n = 0
            for url in {r.input.player_url for r in requests}:
                try:
                    os.remove(self.ie.cache._get_cache_fn(self._CACHE_SECTION, f'player:{url}', 'json'))
                    n += 1
                except OSError:
                    pass
            return n

        def solve(self, requests):
            had_cache = False
            try:
                had_cache = any(os.path.exists(self.ie.cache._get_cache_fn(
                    self._CACHE_SECTION, f'player:{r.input.player_url}', 'json')) for r in requests)
                results = list(orig(self, requests))
                bad = had_cache and any(getattr(r, 'error', None) for r in results)
                err = None
            except Exception as e:
                if _cancel_event.is_set():
                    raise   # hủy: không xoá cache, không tính lại
                results, bad, err = [], True, e
            if bad and not _cancel_event.is_set():
                _log_add('warning', f'[jsc] giải challenge lỗi ({err or "kết quả lỗi"}) → xoá cache player, tính lại')
                _clear(self, requests)
                results = list(orig(self, requests))
            yield from results

        EJSBaseJCP._real_bulk_solve = solve
        _ejs_patched = True
    except Exception as e:
        _log_add('warning', f'[jsc] không patch được timeout/retry: {e}')


def _enable_player_cache():
    """yt-dlp mặc định TẮT cache player đã tiền xử lý của EJS (_ENABLE_PREPROCESSED_PLAYER_CACHE=False)
    nên mỗi lần giải challenge QuickJS phải parse lại cả base.js (~1 phút). Bật lên; vì yt-dlp
    không tự xoay vòng cache nên ta tự giữ lại tối đa 2 player mới nhất."""
    try:
        from yt_dlp.extractor.youtube.jsc._builtin.ejs import EJSBaseJCP
        EJSBaseJCP._ENABLE_PREPROCESSED_PLAYER_CACHE = True
        _patch_ejs()
    except Exception:
        pass


def _prune_player_cache(cache_dir, keep=2):
    try:
        d = os.path.join(cache_dir, 'challenge-solver')
        files = [os.path.join(d, f) for f in os.listdir(d) if f.lower().startswith('player')]
        files.sort(key=os.path.getmtime, reverse=True)
        for f in files[keep:]:
            os.remove(f)
    except Exception:
        pass


def _apply_cache_dir(opts, cookies_file=""):
    """Ghim cache yt-dlp vào bộ nhớ app (cạnh cookies.txt) và bật cache player đã tiền xử lý.
    Không phụ thuộc việc có cookies hay không."""
    try:
        base = os.path.dirname(cookies_file) if cookies_file else (os.environ.get('HOME') or tempfile.gettempdir())
        d = os.path.join(base, 'yt-dlp-cache')
        os.makedirs(d, exist_ok=True)
        opts['cachedir'] = d          # đúng tên tham số của yt-dlp (Cache._get_root_dir đọc params['cachedir'])
        _enable_player_cache()
        _prune_player_cache(d)
        sec = os.path.join(d, 'challenge-solver')
        n = [f for f in os.listdir(sec) if f.lower().startswith('player')] if os.path.isdir(sec) else []
        _log_add('info', f'[cache] {d} | player đã tiền xử lý: {len(n)} file')
    except Exception as e:
        _log_add('warning', f'[cache] không bật được cache: {e}')


def _apply_js_runtime(opts):
    _ensure_tmpdir()
    if _JS_RUNTIME_PATH:
        opts['js_runtimes'] = {'quickjs': {'path': _JS_RUNTIME_PATH}}


# ============================================================
# YouTube: chọn player client
# yt-dlp mới cần JS runtime + EJS để giải chữ ký/n-challenge cho client web.
# Đã bỏ client android_vr (cần PO token, hay lỗi cả video/audio và nặng nhất là playlist).
# Thử client mặc định của yt-dlp trước, lỗi thì lần lượt thử các client khác không cần PO token
# (theo PO Token Guide của yt-dlp): tv, web_safari (HLS), web_embedded (chỉ video cho phép nhúng).
# ============================================================
def _is_youtube(url):
    return 'youtube.com' in url or 'youtu.be' in url


def _is_playlist_only_url(url):
    """Link playlist thuần (youtube.com/playlist?list=… hoặc watch không có v=): không có video cụ thể,
    nên `noplaylist` của yt-dlp không có tác dụng và nó sẽ tải TOÀN BỘ playlist."""
    try:
        u = urllib.parse.urlparse(url)
        q = urllib.parse.parse_qs(u.query)
        host = u.netloc.lower()
        if 'list' not in q or 'youtu.be' in host:
            return False
        if u.path.startswith('/watch') and q.get('v'):
            return False
        if u.path.startswith(('/shorts/', '/live/', '/embed/')):
            return False
        return True
    except Exception:
        return False


_YT_FALLBACK_CLIENTS = ['tv', 'web_safari', 'web_embedded']


class _AudioToWebmPP(yt_dlp.postprocessor.FFmpegPostProcessor):
    """Đưa âm thanh về .webm (Opus). Đã là webm → giữ nguyên; client không trả stream webm
    (vd chỉ có m4a) → FFmpeg chuyển sang webm theo bitrate đã chọn."""

    def __init__(self, downloader=None, bitrate='128'):
        super().__init__(downloader)
        self._bitrate = str(bitrate)

    def run(self, info):
        path = info['filepath']
        if info.get('ext') == 'webm':
            self.to_screen(f'Not converting audio {path}; file is already webm')
            return [], info
        self.check_version()
        out = os.path.splitext(path)[0] + '.webm'
        self.to_screen(f'Converting audio to webm; Destination: {out}')
        self.run_ffmpeg(path, out, ['-vn', '-b:a', f'{self._bitrate}k'])
        info['filepath'] = out
        info['ext'] = 'webm'
        return [path], info


def _impersonation_status():
    """curl_cffi có dùng được với yt-dlp không. Khi tắt, in lỗi import THẬT (không chỉ 'not installed')."""
    try:
        import yt_dlp.networking._curlcffi  # noqa: F401  (ImportError nếu thiếu / bản không được hỗ trợ)
        from yt_dlp.dependencies import curl_cffi
        return f'curl_cffi {curl_cffi.__version__} (bật)'
    except Exception as e:
        real = f' | lỗi import: {_CURL_CFFI_ERR}' if _CURL_CFFI_ERR else ''
        return f'tắt ({e}){real}'


def _audio_plan(fmt):
    """(format selector, codec cho FFmpegExtractAudio hoặc None) cho định dạng âm thanh người dùng chọn.
    Định dạng YouTube có sẵn (m4a = AAC, webm/opus = Opus) → lấy đúng stream đó, không encode lại.
    Định dạng không có sẵn (ogg, mp3, flac, wav…) → tải stream tốt nhất rồi FFmpeg chuyển đổi.
    Lưu ý: yt-dlp không có codec 'ogg' (KeyError) mà gọi là 'vorbis'; 'webm' cũng không phải codec."""
    fmt = (fmt or 'mp3').lower()
    if fmt == 'm4a':
        return 'bestaudio[ext=m4a]/bestaudio/best', 'm4a'
    if fmt == 'aac':
        return 'bestaudio[ext=m4a]/bestaudio/best', 'aac'
    if fmt == 'opus':
        return 'bestaudio[acodec=opus]/bestaudio/best', 'opus'
    if fmt == 'webm':
        return 'bestaudio[ext=webm]/bestaudio/best', None   # webm có sẵn thì giữ; không có → _AudioToWebmPP
    if fmt in ('ogg', 'vorbis'):
        return 'bestaudio/best', 'vorbis'
    return 'bestaudio/best', fmt


def _youtube_args(mode):
    if mode == 'default':
        return None   # mặc định của bản yt-dlp đang cài
    return {'youtube': {'player_client': [mode]}}


def _client_modes(url):
    return ['default'] + _YT_FALLBACK_CLIENTS if _is_youtube(url) else ['default']


_info_cache = {}          # url -> (timestamp, json_str)
_INFO_TTL = 600


def _empty_info():
    return json.dumps({'title': '', 'uploader': '', 'duration': 0, 'thumbnail': ''})


def _extract_info_once(url, cookies_file, mode='default'):
    ydl_opts = {
        'logger': _YdlLogger(),
        'quiet': False,
        'no_warnings': False,
        'noplaylist': True,
        'skip_download': True,
        'socket_timeout': 10,
        'retries': 0,
        'extractor_retries': 0,
    }
    if cookies_file and os.path.exists(cookies_file):
        ydl_opts['cookiefile'] = cookies_file
    _apply_js_runtime(ydl_opts)
    _apply_cache_dir(ydl_opts, cookies_file)
    if _is_youtube(url):
        args = _youtube_args(mode)
        if args:
            ydl_opts['extractor_args'] = args
    with yt_dlp.YoutubeDL(ydl_opts) as ydl:
        info = ydl.extract_info(url, download=False, process=False)
        if info and info.get('_type') == 'url' and info.get('url'):
            info = ydl.extract_info(info['url'], download=False, process=False)
    thumb = info.get('thumbnail') or ''
    if not thumb and info.get('thumbnails'):
        thumb = info['thumbnails'][-1].get('url', '')
    return json.dumps({
        'title': info.get('title', '') or '',
        'uploader': info.get('uploader') or info.get('channel') or '',
        'duration': info.get('duration', 0) or 0,
        'thumbnail': thumb,
    })


def get_info(url, cookies_file=""):
    """
    Preview: client mặc định trước, lỗi thì thử các client dự phòng. Cache theo URL.
    """
    now = time.time()
    hit = _info_cache.get(url)
    if hit and now - hit[0] < _INFO_TTL:
        return hit[1]

    _log_add('info', f'[fetch] {url}')
    for mode in _client_modes(url):
        try:
            result = _extract_info_once(url, cookies_file, mode)
            _info_cache[url] = (time.time(), result)
            return result
        except Exception as e:
            _log_add('error', f'[fetch] ({mode}) {e}')
    return _empty_info()


# ============================================================
# API cho Kotlin — tải chính
# ============================================================

def download(url, options_json):
    """
    Nhận options dưới dạng JSON string từ Kotlin.
    Trả JSON: {'success': bool, 'error': str | null, 'cancelled': bool (optional)}
    """
    try:
        options = json.loads(options_json)
    except Exception as e:
        return json.dumps({'success': False, 'error': f'Invalid options JSON: {e}'})

    global current_progress
    current_progress = DownloadProgress()
    _cancel_event.clear()
    _downloading.set()
    _log_clear()
    _log_add('info', f'$ yt-dlp {url}')
    _log_add('info', f'[js] runtime: {_JS_INFO or "chưa khởi tạo"}')
    _log_add('info', f'[net] impersonation: {_impersonation_status()}')

    try:
        ydl_opts = {
            'progress_hooks': [progress_hook],
            'logger': _YdlLogger(),
            'quiet': False,        # cần False để yt-dlp đẩy message vào logger
            'no_warnings': False,
            'noprogress': True,
            'format': options.get('format', 'best'),
            'outtmpl': os.path.join(
                options.get('output_dir', '.'),
                options.get('output_template', '%(title)s.%(ext)s')
            ),
        }

        ffmpeg_path = options.get('ffmpeg_path')
        if ffmpeg_path:
            ydl_opts['ffmpeg_location'] = ffmpeg_path
            # Binary ffmpeg (Termux) cần tìm thư viện phụ thuộc → child process kế thừa LD_LIBRARY_PATH
            lib_dir = options.get('ffmpeg_lib_dir')
            if lib_dir:
                cur = os.environ.get('LD_LIBRARY_PATH', '')
                if lib_dir not in cur.split(':'):
                    os.environ['LD_LIBRARY_PATH'] = lib_dir + (':' + cur if cur else '')

        cookies_file = options.get('cookies_file')
        if cookies_file and os.path.exists(cookies_file):
            ydl_opts['cookiefile'] = cookies_file

        if options.get('playlist', False):
            ydl_opts['noplaylist'] = False   # (yt-dlp không có tham số 'yes_playlist')
            ydl_opts['ignoreerrors'] = True
        else:
            ydl_opts['noplaylist'] = True
            # Không tích "playlist" mà dán link playlist thuần → chỉ tải video đầu tiên, không phải cả playlist
            if _is_playlist_only_url(url):
                ydl_opts['playlist_items'] = '1'

        audio_to_webm = False
        if options.get('audio_only', False):
            # ================= AUDIO MODE =================
            a_fmt = options.get('audio_format', 'mp3')
            a_sel, a_codec = _audio_plan(a_fmt)
            ydl_opts['format'] = a_sel
            if a_codec:
                ydl_opts['postprocessors'] = [{
                    'key': 'FFmpegExtractAudio',
                    'preferredcodec': a_codec,
                    'preferredquality': options.get('audio_bitrate', '128'),
                }]
            audio_to_webm = str(a_fmt).lower() == 'webm'
            _log_add('info', f'[audio] {a_fmt}: ưu tiên stream có sẵn, khác định dạng thì FFmpeg chuyển đổi')
        else:
            # ================= VIDEO MODE =================
            vf = options.get('video_format', 'mp4').lower()
            iphone = options.get('iphone', False)

            if iphone:
                # iPhone compatible: luôn mp4 (H.264 + AAC)
                ydl_opts['merge_output_format'] = 'mp4'
            elif vf == 'webm':
                # Chọn webm: ưu tiên VP9/AV1 + Opus (remux thẳng, không re-encode). Nếu stream không
                # tương thích webm (vd H.264 + AAC) thì yt-dlp tự merge ra mkv → bước convert dưới đây
                # đổi hẳn sang webm. FFmpegVideoConvertor tự bỏ qua nếu file đã là webm.
                ydl_opts['merge_output_format'] = 'webm'
                ydl_opts['postprocessors'] = [{
                    'key': 'FFmpegVideoConvertor',
                    'preferedformat': 'webm',   # Lưu ý: API viết thiếu 'r', giữ nguyên
                }]
            elif vf in ('mp4', 'mkv'):
                # Định dạng yt-dlp merge trực tiếp được
                ydl_opts['merge_output_format'] = vf
            else:
                # avi, mov, flv → merge mp4 trước rồi recode bằng FFmpeg
                ydl_opts['merge_output_format'] = 'mp4'
                ydl_opts['postprocessors'] = [{
                    'key': 'FFmpegVideoConvertor',
                    'preferedformat': vf,   # Lưu ý: API viết thiếu 'r', giữ nguyên
                }]

        ydl_opts['retries'] = 10
        ydl_opts['fragment_retries'] = 20
        ydl_opts['socket_timeout'] = 30

        if _is_youtube(url):
            # Ưu tiên độ phân giải rồi bitrate rồi codec hiện đại
            ydl_opts['format_sort'] = ['res', 'br', 'vcodec']

        first_err = None
        last_err = None
        for i, mode in enumerate(_client_modes(url)):
            if _cancel_event.is_set():
                raise _CancelExc('cancelled by user')
            opts = dict(ydl_opts)
            _apply_js_runtime(opts)
            _apply_cache_dir(opts, cookies_file)
            if _is_youtube(url):
                args = _youtube_args(mode)
                if args:
                    opts['extractor_args'] = args
            try:
                if i > 0:
                    _log_add('info', f'[retry] thử lại với client {mode}…')
                    current_progress.status = "idle"
                with yt_dlp.YoutubeDL(opts) as ydl:
                    if audio_to_webm:
                        ydl.add_post_processor(
                            _AudioToWebmPP(ydl, options.get('audio_bitrate', '128')), when='post_process')
                    ydl.download([url])
                last_err = None
                break
            except Exception as e:
                if _cancel_event.is_set():
                    raise
                last_err = e
                if first_err is None:
                    first_err = e
                # Chỉ đổi client khi lỗi do lấy/tải format (DownloadError). Lỗi hậu xử lý (convert,
                # ffmpeg…) xảy ra SAU khi đã tải xong → đổi client chỉ tải lại vô ích.
                if not isinstance(e, yt_dlp.utils.DownloadError):
                    break
        if last_err is not None:
            # Báo lỗi của lần thử đầu (client mặc định) — thường rõ nguyên nhân hơn các lần dự phòng
            raise first_err or last_err

        # Trường hợp yt-dlp nuốt exception và không raise khi bị hủy
        if _cancel_event.is_set():
            current_progress.status = "cancelled"
            return json.dumps({
                'success': False,
                'error': 'cancelled',
                'cancelled': True,
            })

        return json.dumps({'success': True, 'error': None})
    except Exception as e:
        # Phân biệt hủy với lỗi thật
        if _cancel_event.is_set():
            current_progress.status = "cancelled"
            return json.dumps({
                'success': False,
                'error': 'cancelled',
                'cancelled': True,
            })
        _log_add('error', str(e))
        current_progress.error = str(e)
        current_progress.status = "error"
        return json.dumps({'success': False, 'error': str(e)})
    finally:
        _downloading.clear()