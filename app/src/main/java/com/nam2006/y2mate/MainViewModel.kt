package com.nam2006.y2mate

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class UiState(
    val hasCookies: Boolean = false,
    val history: List<HistoryItem> = emptyList(),
    val historyLoaded: Boolean = false,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val ctx: Context = application
    private val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var url by mutableStateOf("")
    var opts by mutableStateOf(loadOpts())
    var preview by mutableStateOf<PreviewInfo?>(null)
    var previewLoading by mutableStateOf(false)

    // UiState dùng StateFlow để tránh recompose không cần thiết
    private val _ui = MutableStateFlow(UiState(hasCookies = CookieStore.has(application)))
    val ui = _ui.asStateFlow()

    private var previewJob: Job? = null

    init {
        // Load history 1 lần khi khởi tạo, không load lại mỗi lần mở dialog
        refreshHistory()
    }

    private fun loadOpts(): Options {
        val p = try {
            Platform.valueOf(prefs.getString("platform", "YOUTUBE") ?: "YOUTUBE")
        } catch (e: Exception) {
            Platform.YOUTUBE
        }
        return Options(
            platform = p,
            audioOnly = prefs.getBoolean("audioOnly", false),
            quality = prefs.getString("quality", "1080p") ?: "1080p",
            videoFormat = prefs.getString("videoFormat", "mp4") ?: "mp4",
            audioFormat = prefs.getString("audioFormat", "mp3") ?: "mp3",
            audioBitrate = prefs.getInt("bitrate", 128),
            iphone = prefs.getBoolean("iphone", false),
            playlist = false,
        )
    }

    fun updateOpts(o: Options) {
        opts = o
        prefs.edit()
            .putString("platform", o.platform.name)
            .putBoolean("audioOnly", o.audioOnly)
            .putString("quality", o.quality)
            .putString("videoFormat", o.videoFormat)
            .putString("audioFormat", o.audioFormat)
            .putInt("bitrate", o.audioBitrate)
            .putBoolean("iphone", o.iphone)
            .apply()
    }

    fun setPlatform(p: Platform) {
        var o = opts.copy(platform = p)
        if (o.quality !in p.qualities) o = o.copy(quality = "1080p")
        if (o.audioFormat !in p.audioFormats) o = o.copy(audioFormat = "mp3")
        if (p != Platform.YOUTUBE) o = o.copy(playlist = false)
        updateOpts(o)
    }

    fun onUrlChange(v: String) {
        url = v
        Downloader.reset()
        val detected = Platform.detect(v)
        if (detected != null && detected != opts.platform) setPlatform(detected)

        previewJob?.cancel()
        val u = v.trim()
        if (!u.startsWith("http")) {
            preview = null
            previewLoading = false
            return
        }
        preview = null
        previewLoading = true
        previewJob = viewModelScope.launch {
            delay(300)
            try {
                // Giai đoạn 1: oEmbed (rất nhanh) → hiện title + thumbnail ngay
                val quick = withContext(Dispatchers.IO) { Downloader.fetchQuick(u) }
                if (quick != null && url.trim() == u) preview = quick

                // Giai đoạn 2: yt-dlp (chậm hơn) → bổ sung duration / dữ liệu đầy đủ
                val info = withContext(Dispatchers.IO) { Downloader.fetchInfo(u) }
                if (url.trim() == u) {
                    preview = if (info.title.isBlank() || info.title == "(không có tiêu đề)") {
                        quick ?: info
                    } else {
                        info.copy(
                            uploader = info.uploader.ifBlank { quick?.uploader.orEmpty() },
                            thumbnail = info.thumbnail ?: quick?.thumbnail,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // yt-dlp lỗi: nếu đã có preview từ oEmbed thì giữ nguyên, không xoá
            } finally {
                if (url.trim() == u) previewLoading = false
            }
        }
    }

    fun handleShared(text: String?) {
        if (text == null) return
        val m = Regex("https?://\\S+").find(text) ?: return
        onUrlChange(m.value)
    }

    fun download() {
        val u = url.trim()
        if (u.isNotEmpty()) Downloader.start(u, opts)
    }

    fun cancel() = Downloader.cancel()

    fun importCookies(uri: Uri): Boolean {
        val ok = CookieStore.import(ctx, uri)
        _ui.value = _ui.value.copy(hasCookies = CookieStore.has(ctx))
        return ok
    }

    fun clearCookies() {
        CookieStore.clear(ctx)
        _ui.value = _ui.value.copy(hasCookies = false)
    }

    fun refreshHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            val list = HistoryStore.load(ctx)
            _ui.value = _ui.value.copy(history = list, historyLoaded = true)
        }
    }

    fun clearHistory() {
        HistoryStore.clear(ctx)
        _ui.value = _ui.value.copy(history = emptyList())
    }
}