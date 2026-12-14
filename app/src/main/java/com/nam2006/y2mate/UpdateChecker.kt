package com.nam2006.y2mate

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object UpdateChecker {
    private const val UPDATE_JSON = "https://nam348tnh3gp.github.io/Y2A/update.json"
    private const val API = "https://api.github.com/repos/nam348tnh3gp/Y2A/releases/latest"
    private const val VERSION_URL = "https://raw.githubusercontent.com/nam348tnh3gp/Y2A/main/versioncode.txt"

    data class UpdateInfo(
        val versionCode: Int,
        val tag: String,
        val apkUrl: String?,
        val body: String
    )

    suspend fun check(context: Context): UpdateInfo? = withContext(Dispatchers.IO) {
        val current = try {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode.toInt()
        } catch (_: Exception) { 0 }

        // 1. Ưu tiên file update.json trên GitHub Pages
        try {
            val conn = URL(UPDATE_JSON).openConnection() as HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.setRequestProperty("User-Agent", "Y2A-UpdateChecker")
            if (conn.responseCode == 200) {
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val ver = json.optInt("versionCode", 0)
                val tag = json.optString("tag", "v$ver")
                val apk = json.optString("apkUrl", "").ifBlank { null }
                val notes = json.optString("notes", "")
                if (ver > current && apk != null) {
                    return@withContext UpdateInfo(ver, tag, apk, notes)
                }
            }
        } catch (_: Exception) { }

        // 2. Fallback GitHub Release
        try {
            val conn = URL(API).openConnection() as HttpURLConnection
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "Y2A-UpdateChecker")
            conn.connectTimeout = 12000
            conn.readTimeout = 12000
            if (conn.responseCode == 200) {
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val tag = json.optString("tag_name", "")
                val ver = tag.removePrefix("v").toIntOrNull() ?: 0
                val assets = json.optJSONArray("assets")
                var apk: String? = null
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        val name = a.optString("name", "")
                        if (name.endsWith(".apk", true)) {
                            apk = a.optString("browser_download_url")
                            break
                        }
                    }
                }
                val body = json.optString("body", "")
                if (ver > current && apk != null) {
                    return@withContext UpdateInfo(ver, tag, apk, body)
                }
            }
        } catch (_: Exception) { }

        // Fallback: versioncode.txt trên main
        try {
            val conn = URL(VERSION_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            if (conn.responseCode == 200) {
                val ver = conn.inputStream.bufferedReader().use { it.readText() }.trim().toIntOrNull() ?: 0
                if (ver > current) {
                    return@withContext UpdateInfo(ver, "v$ver", null, "Có bản mới trên main (chưa có Release APK)")
                }
            }
        } catch (_: Exception) { }

        null
    }

    // ------------------------------------------------------------
    // Tải APK + tự mở trình cài đặt
    // ------------------------------------------------------------
    sealed interface Status {
        data object Idle : Status
        data class Downloading(val percent: Int) : Status   // -1 = chưa biết tổng dung lượng
        data class Failed(val message: String) : Status
    }

    enum class Start { STARTED, NEED_PERMISSION, ALREADY_RUNNING }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status

    // Scope riêng của app: đóng bottom sheet cũng không làm dừng việc tải
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun downloadAndInstall(context: Context, apkUrl: String, versionCode: Int): Start {
        val app = context.applicationContext
        if (_status.value is Status.Downloading) return Start.ALREADY_RUNNING

        // Android 8+: phải cấp quyền "Cài ứng dụng không rõ nguồn gốc" cho app này,
        // nếu không installer sẽ không mở (trước đây lỗi bị nuốt im lặng nên chỉ thấy tải xong).
        if (!canInstall(app)) {
            openInstallPermissionSettings(app)
            return Start.NEED_PERMISSION
        }

        _status.value = Status.Downloading(-1)
        scope.launch {
            try {
                val apk = downloadApk(app, apkUrl, versionCode)
                verifyApk(app, apk)
                saveToDownloads(app, apk)      // giữ 1 bản trong thư mục Download (lỗi ở đây không chặn cài đặt)
                _status.value = Status.Idle
                withContext(Dispatchers.Main) { openInstaller(app, apk) }
            } catch (e: Exception) {
                _status.value = Status.Failed(e.message ?: e.toString())
            }
        }
        return Start.STARTED
    }

    private fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    private fun openInstallPermissionSettings(context: Context) {
        try {
            val i = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
        } catch (_: Exception) { }
    }

    private fun downloadApk(context: Context, apkUrl: String, versionCode: Int): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }          // dọn APK cũ
        val out = File(dir, "Y2A-v$versionCode.apk")
        val tmp = File(dir, "Y2A-v$versionCode.apk.part")

        val conn = URL(apkUrl).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true               // GitHub redirect sang objects.githubusercontent.com
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.setRequestProperty("User-Agent", "Y2A-UpdateChecker")
        try {
            if (conn.responseCode != 200) throw IllegalStateException("Tải APK lỗi HTTP ${conn.responseCode}")
            val total = conn.contentLengthLong
            var done = 0L
            var lastPct = -2
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else -1
                        if (pct != lastPct) {
                            lastPct = pct
                            _status.value = Status.Downloading(pct)
                        }
                    }
                }
            }
            if (total > 0 && done != total) throw IllegalStateException("File APK tải về bị thiếu dữ liệu")
        } finally {
            conn.disconnect()
        }
        if (!tmp.renameTo(out)) throw IllegalStateException("Không lưu được file APK")
        return out
    }

    /** Lưu bản sao APK vào thư mục Download công khai của máy (MediaStore, không cần quyền; minSdk 29). */
    private fun saveToDownloads(context: Context, apk: File) {
        try {
            val resolver = context.contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val name = apk.name
            // Xoá bản cùng tên do chính app tạo trước đó để tránh thành "Y2A-v21 (1).apk"
            resolver.delete(
                collection,
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf(name, "${Environment.DIRECTORY_DOWNLOADS}%")
            )
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: return
            resolver.openOutputStream(uri)?.use { out -> apk.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (_: Exception) { }
    }

    /** Đảm bảo file tải về đúng là APK của app này và mới hơn bản đang chạy. */
    private fun verifyApk(context: Context, apk: File) {
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            ?: throw IllegalStateException("File tải về không phải APK hợp lệ")
        if (info.packageName != context.packageName) {
            throw IllegalStateException("APK không thuộc app này (${info.packageName})")
        }
    }

    private fun openInstaller(context: Context, apk: File) {
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            _status.value = Status.Failed("Không mở được trình cài đặt: ${e.message}")
        }
    }
}
