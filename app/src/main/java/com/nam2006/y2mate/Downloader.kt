package com.nam2006.y2mate

import android.app.Application
import android.content.ContentValues
import android.content.Intent
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import com.chaquo.python.Python
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

object Downloader {
    private const val PROCESS_ID = "y2m-current"
    private val SAFE = setOf("mp4", "mkv", "webm")
    private val LOSSLESS = setOf("flac", "wav", "alac")
    private const val POLL_INTERVAL_MS = 500L
    private const val PROGRESS_DELTA = 0.005f  // 0.5%

    private lateinit var app: Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var cancelled = false
    @Volatile private var pollActive = false

    // Log của yt-dlp, hiển thị ở ô Output
    val log = MutableStateFlow<List<String>>(emptyList())
    private var logCursor = 0L
    private const val LOG_UI_MAX = 600

    val state = MutableStateFlow<DlState>(DlState.Idle)
    val ready = MutableStateFlow(false)
    val initError = MutableStateFlow<String?>(null)

    private external fun nativeChmod(path: String): Boolean
    private external fun nativeExecFfmpeg(binaryPath: String, args: Array<String>): Int
    private external fun nativeCanExecute(path: String): Boolean

    init {
        System.loadLibrary("ffmpeg_jni")
    }

    fun init(application: Application) {
        app = application
        scope.launch {
            try {
                // Chạy song song: FFmpeg chuẩn bị và Python init cùng lúc
                coroutineScope {
                    val jobs = listOf(
                        async { prepareFfmpeg() },
                        async {
                            val py = Python.getInstance()
                            val module = py.getModule("yt_dlp_bridge")
                            // JS runtime (QuickJS) để yt-dlp giải challenge YouTube
                            val qjs = File(app.applicationInfo.nativeLibraryDir, "libqjs.so")
                            module.callAttr("set_js_runtime", if (qjs.exists()) qjs.absolutePath else "")
                        }
                    )
                    jobs.awaitAll()
                }
                ready.value = true
            } catch (t: Throwable) {
                val root = t.cause ?: t
                initError.value = root.message ?: root.toString()
            }
        }
    }

    // ------------------------------------------------------------
    // FFmpeg: binary nằm trong nativeLibraryDir (libffmpeg.so — được phép exec),
    // các thư viện phụ thuộc giải nén từ assets ra filesDir/ffmpeg/lib và nạp qua LD_LIBRARY_PATH.
    // ------------------------------------------------------------
    @Volatile private var ffmpegOk = false
    @Volatile private var ffmpegStatus = "chưa khởi tạo"

    private fun ffmpegBin() = File(app.applicationInfo.nativeLibraryDir, "libffmpeg.so")
    private fun ffmpegLibDir() = File(app.filesDir, "ffmpeg/lib")

    private fun prepareFfmpeg() {
        // Dọn bản copy kiểu cũ (filesDir/ffmpeg/ffmpeg) — không exec được trên Android 10+
        File(app.filesDir, "ffmpeg/ffmpeg").delete()

        val bin = ffmpegBin()
        if (!bin.exists()) {
            ffmpegStatus = "không tìm thấy libffmpeg.so trong APK"
            return
        }
        try {
            extractFfmpegLibs()
        } catch (e: Exception) {
            ffmpegStatus = "không giải nén được thư viện: ${e.message}"
            return
        }
        ffmpegStatus = selfTestFfmpeg(bin)
    }

    private fun extractFfmpegLibs() {
        val dest = ffmpegLibDir().apply { mkdirs() }
        val stamp = File(dest.parentFile, "libs.stamp")
        val version = try {
            app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode.toString()
        } catch (_: Exception) { "0" }
        if (stamp.exists() && stamp.readText() == version && !dest.list().isNullOrEmpty()) return

        dest.listFiles()?.forEach { it.delete() }
        for (name in app.assets.list("ffmpeg/lib") ?: emptyArray()) {
            app.assets.open("ffmpeg/lib/$name").use { input ->
                FileOutputStream(File(dest, name)).use { output -> input.copyTo(output) }
            }
        }
        stamp.writeText(version)
    }

    /** Chạy `ffmpeg -version` thật sự; nếu lỗi (thiếu thư viện, bị chặn exec…) trả về nguyên văn lỗi để hiện ở Output. */
    private fun selfTestFfmpeg(bin: File): String {
        return try {
            val pb = ProcessBuilder(bin.absolutePath, "-version").redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = ffmpegLibDir().absolutePath
            val p = pb.start()
            if (!p.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly()
                return "quá thời gian khi chạy thử"
            }
            val out = p.inputStream.bufferedReader().use { it.readText() }
            val first = out.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
            if (p.exitValue() == 0 && first.startsWith("ffmpeg")) {
                ffmpegOk = true
                first.take(70)
            } else {
                "chạy thử lỗi (code ${p.exitValue()}): ${out.trim().take(300)}"
            }
        } catch (e: Exception) {
            "không chạy được: ${e.message}"
        }
    }

    fun getFfmpegPath(): String? = if (ffmpegOk) ffmpegBin().absolutePath else null

    fun start(url: String, o: Options) {
        if (state.value is DlState.Running) return
        cancelled = false
        log.value = listOf("[ffmpeg] $ffmpegStatus")
        state.value = DlState.Running("⏳ Đang chuẩn bị…", 0f, "", -1L)
        ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
        scope.launch {
            try {
                waitReady()
                val saved = runDownload(url, o)
                val now = System.currentTimeMillis()
                HistoryStore.add(app, saved.map { HistoryItem(url, it.name, it.uri, now) })
                state.value = DlState.Done(saved)
            } catch (t: Throwable) {
                state.value = if (cancelled) DlState.Idle else DlState.Failed(cleanError(t))
            }
        }
    }

    fun cancel() {
        cancelled = true
        state.value = DlState.Idle
        // Báo cho yt-dlp dừng thật sự (progress_hook sẽ raise ở lần gọi kế tiếp)
        scope.launch {
            try {
                Python.getInstance().getModule("yt_dlp_bridge").callAttr("cancel_download", "{}")
            } catch (_: Throwable) { }
        }
    }

    fun reset() {
        if (state.value !is DlState.Running) state.value = DlState.Idle
    }

    private suspend fun waitReady() {
        while (!ready.value) {
            val err = initError.value
            if (err != null) throw IllegalStateException("Không khởi tạo được: $err")
            delay(200)
        }
    }

    /**
     * Preview nhanh qua oEmbed (YouTube / TikTok) — không cần đợi Python/yt-dlp khởi động.
     * Thường trả về trong ~0.2-0.5s. Không có duration (sẽ được bổ sung bởi fetchInfo).
     * Trả null nếu nền tảng không hỗ trợ hoặc lỗi.
     */
    fun fetchQuick(url: String): PreviewInfo? {
        val endpoint = when {
            "youtube.com" in url || "youtu.be" in url -> "https://www.youtube.com/oembed?format=json&url="
            "tiktok.com" in url -> "https://www.tiktok.com/oembed?url="
            else -> return null
        }
        return try {
            val conn = URL(endpoint + URLEncoder.encode(url, "UTF-8")).openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (conn.responseCode != 200) return null
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val title = json.optString("title", "")
            if (title.isBlank()) return null
            PreviewInfo(
                title = title,
                uploader = json.optString("author_name", ""),
                duration = 0,
                thumbnail = json.optString("thumbnail_url", "").ifEmpty { null },
            )
        } catch (_: Exception) {
            null
        }
    }

    fun fetchInfo(url: String): PreviewInfo {
        var waited = 0
        while (!ready.value) {
            if (initError.value != null || waited > 40_000) throw IllegalStateException("Chưa sẵn sàng")
            Thread.sleep(200)
            waited += 200
        }
        val py = Python.getInstance()
        val module = py.getModule("yt_dlp_bridge")
        val cookiesFile = if (CookieStore.has(app)) CookieStore.file(app).absolutePath else ""

        val jsonStr = try {
            module.callAttr("get_info", url, cookiesFile).toString()
        } finally {
            drainLog(module)
        }
        val json = JSONObject(jsonStr)
        return PreviewInfo(
            title = json.optString("title", "(không có tiêu đề)"),
            uploader = json.optString("uploader", ""),
            duration = json.optInt("duration", 0),
            thumbnail = json.optString("thumbnail", "").ifEmpty { null },
        )
    }

    /** Lấy dòng log mới từ Python và đẩy lên UI. */
    private fun drainLog(module: com.chaquo.python.PyObject) {
        try {
            val json = JSONObject(module.callAttr("get_log", logCursor.toString()).toString())
            logCursor = json.optLong("next", logCursor)
            val arr = json.optJSONArray("lines") ?: return
            if (arr.length() == 0) return
            val add = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) add.add(arr.getString(i))
            log.update { old ->
                val merged = old + add
                if (merged.size > LOG_UI_MAX) merged.subList(merged.size - LOG_UI_MAX, merged.size).toList() else merged
            }
        } catch (_: Throwable) { }
    }

    fun clearLog() {
        log.value = emptyList()
    }

    fun checkYtDlpUpdate(): String {
        return try {
            val py = Python.getInstance()
            val module = py.getModule("yt_dlp_bridge")
            val installed = module.callAttr("get_installed_version").toString()
            val latest = module.callAttr("get_latest_version").toString()
            if (latest.startsWith("Error")) {
                "Không thể kiểm tra: $latest"
            } else if (installed != latest) {
                "Có bản cập nhật: $installed → $latest"
            } else {
                "yt-dlp đã là bản mới nhất ($installed)"
            }
        } catch (e: Exception) {
            "Lỗi kiểm tra: ${e.message}"
        }
    }

    // ==========================================================
    // FORMAT SELECTOR
    // Ưu tiên H.264 (avc1) + AAC (mp4a) để tránh nhòe trên Android:
    // - H.264 bitrate cao hơn VP9/AV1 cùng resolution
    // - Hầu hết chip Android có hardware decode H.264 → mượt, nét
    // - VP9/AV1 thường phải decode CPU → nhòe, giật khi chuyển động
    // ==========================================================
    private fun formatSelector(o: Options): String {
        if (o.audioOnly) return "bestaudio/best"
        val h = o.quality.removeSuffix("p")
        return when (o.platform) {
            Platform.FACEBOOK -> "best[height<=$h]/best"

            Platform.TIKTOK ->
                "bestvideo[height<=$h][ext=mp4]+bestaudio[ext=m4a]/best[height<=$h][ext=mp4]/best[height<=$h]/best"

            Platform.YOUTUBE ->
                if (o.iphone) {
                    // iPhone mode: H.264 + AAC, container mp4
                    "bestvideo[height<=$h][vcodec^=avc1][ext=mp4]+bestaudio[ext=m4a]/" +
                    "best[height<=$h][ext=mp4]/best"
                } else {
                    // Ưu tiên VP9/AV1 (bitrate cao, nét hơn) rồi mới đến H.264
                    // format_sort trong bridge sẽ ưu tiên res + bitrate
                    "bestvideo[height<=$h][vcodec^=av01]+bestaudio/" +
                    "bestvideo[height<=$h][vcodec^=vp9]+bestaudio/" +
                    "bestvideo[height<=$h][vcodec^=avc1]+bestaudio[acodec^=mp4a]/" +
                    "bestvideo[height<=$h]+bestaudio/" +
                    "best[height<=$h]/best"
                }
        }
    }

    private suspend fun runDownload(url: String, o: Options): List<SavedFile> {
        val root = app.getExternalFilesDir("tmp") ?: File(app.filesDir, "tmp")
        val dir = File(root, Integer.toHexString((url + o.toString()).hashCode()))
        dir.mkdirs()
        try {
            if (cancelled) throw IllegalStateException("cancelled")

            val py = Python.getInstance()
            val module = py.getModule("yt_dlp_bridge")

            val optionsJson = JSONObject().apply {
                put("format", formatSelector(o))
                put("output_dir", dir.absolutePath)
                put("output_template", if (o.playlist) {
                    "%(playlist_title).80B/%(playlist_index)03d - %(title).100B.%(ext)s"
                } else {
                    "%(title).100B_%(id)s.%(ext)s"
                })
                put("playlist", o.playlist)
                put("audio_only", o.audioOnly)
                put("audio_format", o.audioFormat)
                put("audio_bitrate", o.audioBitrate.toString())
                put("video_format", o.videoFormat)
                put("iphone", o.iphone)
                getFfmpegPath()?.let {
                    put("ffmpeg_path", it)
                    put("ffmpeg_lib_dir", ffmpegLibDir().absolutePath)
                }
                if (CookieStore.has(app)) {
                    put("cookies_file", CookieStore.file(app).absolutePath)
                }
            }.toString()

            // Chạy download + poll progress song song
            pollActive = true
            val downloadDeferred = scope.async(Dispatchers.IO) {
                module.callAttr("download", url, optionsJson).toString()
            }
            val pollDeferred = scope.async(Dispatchers.IO) {
                pollProgress(module)
            }

            val resultJson = try {
                downloadDeferred.await()
            } finally {
                pollActive = false  // dừng poll (không đụng tới cờ `cancelled`)
            }
            pollDeferred.await()
            drainLog(module)  // lấy nốt những dòng log cuối

            val result = JSONObject(resultJson)
            val success = result.optBoolean("success", false)
            val error = result.optString("error", "")

            if (!success) throw IllegalStateException(error.ifEmpty { "Tải thất bại" })

            val files = dir.walkTopDown().filter { it.isFile && !isTemp(it.name) }.toList()
            if (files.isEmpty()) throw IllegalStateException("Không tìm thấy file đã tải")
            val saved = ArrayList<SavedFile>()
            for (f in files) {
                val rel = (f.parentFile ?: dir).relativeTo(dir).path
                val target = if (rel.isEmpty()) "Download/Mini-Y2mate" else "Download/Mini-Y2mate/$rel"
                saved.add(saveToDownloads(f, target))
            }
            dir.deleteRecursively()
            return saved

        } catch (t: Throwable) {
            if (cancelled) dir.deleteRecursively()
            throw t
        }
    }

    /**
     * Poll mỗi 500ms: kéo log yt-dlp lên UI, và cập nhật progress khi delta >= 0.5%.
     * Tránh recomposition không cần thiết do state thay đổi li ti.
     */
    private suspend fun pollProgress(module: com.chaquo.python.PyObject) {
        var lastPct = -1f
        var lastLabel = ""
        while (pollActive) {
            drainLog(module)
            try {
                val json = JSONObject(module.callAttr("get_progress", "{}").toString())
                val pct = json.optDouble("percent", 0.0).toFloat() / 100f
                val speed = json.optString("speed", "").trim()
                val eta = json.optLong("eta", -1L)
                val status = json.optString("status", "idle")

                // "idle" = yt-dlp đang extract thông tin, chưa tải → cứ tiếp tục poll
                if (status == "error") break
                if (status != "idle" &&
                    (lastPct < 0f || abs(pct - lastPct) >= PROGRESS_DELTA || status == "finished")
                ) {
                    val label = when {
                        pct >= 1f || status == "finished" -> "⚙️ Đang xử lý…"
                        else -> "⬇️ Đang tải…"
                    }
                    if (label != lastLabel || abs(pct - lastPct) >= PROGRESS_DELTA) {
                        state.update { s ->
                            if (s is DlState.Running) {
                                DlState.Running(label, pct.coerceIn(0f, 1f), speed, eta)
                            } else s
                        }
                        lastPct = pct
                        lastLabel = label
                    }
                }
            } catch (_: Throwable) {
                break
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    private fun isTemp(name: String): Boolean {
        return name.endsWith(".part") || name.endsWith(".ytdl") || name.endsWith(".temp") ||
            name.contains(".part-") || Regex("\\.f\\d+\\.\\w+$").containsMatchIn(name)
    }

    private fun saveToDownloads(file: File, relativePath: String): SavedFile {
        val resolver = app.contentResolver
        val ext = file.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val values = ContentValues()
        values.put(MediaStore.Downloads.DISPLAY_NAME, file.name)
        values.put(MediaStore.Downloads.MIME_TYPE, mime)
        values.put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
        values.put(MediaStore.Downloads.IS_PENDING, 1)
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Không tạo được file trong thư mục Download")
        val out = resolver.openOutputStream(uri)
            ?: throw IllegalStateException("Không ghi được file vào thư mục Download")
        out.use { o -> file.inputStream().use { it.copyTo(o) } }
        val done = ContentValues()
        done.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, done, null, null)
        return SavedFile(file.name, uri.toString())
    }

    private fun cleanError(t: Throwable): String {
        val msg = (t.message ?: t.toString()).trim()
        val lines = msg.lines()
        val line = lines.lastOrNull { it.contains("ERROR", ignoreCase = true) } ?: lines.lastOrNull().orEmpty()
        val hint = when {
            msg.contains("Sign in", ignoreCase = true) || msg.contains("not a bot", ignoreCase = true) ->
                " — hãy nhập cookies.txt (nút 🍪)"
            msg.contains("page needs to be reloaded", ignoreCase = true) ->
                " — YouTube đang giới hạn. Chờ vài phút hoặc đổi mạng."
            msg.contains("403", ignoreCase = true) ->
                " — bị chặn tạm thời. Thử lại sau vài phút."
            msg.contains("ffmpeg", ignoreCase = true) ->
                " — cần FFmpeg để ghép/chuyển đổi."
            else -> ""
        }
        return line.take(280) + hint
    }
}