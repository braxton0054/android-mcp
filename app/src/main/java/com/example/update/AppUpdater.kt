package com.example.update

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val commit: String,
    val builtAt: String,
)

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data object UpToDate : UpdateUiState
    data class Available(val info: UpdateInfo) : UpdateUiState
    data class Downloading(val info: UpdateInfo, val progress: Int?) : UpdateUiState
    data class ReadyToInstall(val info: UpdateInfo, val apkFile: File) : UpdateUiState
    data class Failed(val message: String) : UpdateUiState
}

object AppUpdater {
    private const val UPDATE_MANIFEST_URL =
        "https://braxton0054.github.io/android-mcp/update.json"
    private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.MINUTES)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun checkForUpdate(): Result<UpdateInfo?> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$UPDATE_MANIFEST_URL?ts=${System.currentTimeMillis()}")
                .header("Cache-Control", "no-cache")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Update check failed (HTTP ${response.code})")
                    )
                }
                val json = JSONObject(response.body?.string().orEmpty())
                val info = UpdateInfo(
                    versionCode = json.getInt("versionCode"),
                    versionName = json.optString("versionName", ""),
                    apkUrl = json.getString("apkUrl"),
                    sha256 = json.optString("sha256", ""),
                    sizeBytes = json.optLong("sizeBytes", 0L),
                    commit = json.optString("commit", ""),
                    builtAt = json.optString("builtAt", ""),
                )
                if (!info.apkUrl.startsWith("https://")) {
                    return@withContext Result.failure(
                        IllegalStateException("Update URL must use HTTPS")
                    )
                }
                val hasUpdate = info.versionCode > BuildConfig.VERSION_CODE
                Result.success(if (hasUpdate) info else null)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadApk(
        context: Context,
        info: UpdateInfo,
        onProgress: (Int?) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "phone-mcp-${info.versionCode}.apk")

        if (target.exists()) {
            val sizeOk = info.sizeBytes <= 0L || target.length() == info.sizeBytes
            val hashOk = info.sha256.isBlank() || sha256Of(target).equals(info.sha256, ignoreCase = true)
            if (sizeOk && hashOk) {
                return@withContext Result.success(target)
            }
            target.delete()
        }

        val temp = File(dir, "${target.name}.tmp")
        temp.delete()

        try {
            val request = Request.Builder()
                .url("${info.apkUrl}?ts=${System.currentTimeMillis()}")
                .header("Cache-Control", "no-cache")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Download failed (HTTP ${response.code})")
                    )
                }
                val body = response.body
                    ?: return@withContext Result.failure(
                        IllegalStateException("Download failed (empty response)")
                    )
                val contentLength = body.contentLength().takeIf { it > 0L } ?: info.sizeBytes
                var total = 0L
                var lastPercent = -1
                body.byteStream().use { input ->
                    temp.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            total += read
                            if (contentLength > 0L) {
                                val percent = ((total * 100) / contentLength).toInt().coerceIn(0, 100)
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    onProgress(percent)
                                }
                            }
                        }
                    }
                }
            }

            if (info.sizeBytes > 0L && temp.length() != info.sizeBytes) {
                temp.delete()
                return@withContext Result.failure(
                    IllegalStateException("Downloaded file size mismatch")
                )
            }
            if (info.sha256.isNotBlank() &&
                !sha256Of(temp).equals(info.sha256, ignoreCase = true)
            ) {
                temp.delete()
                return@withContext Result.failure(
                    IllegalStateException("Downloaded file failed integrity check")
                )
            }
            if (!temp.renameTo(target)) {
                temp.delete()
                return@withContext Result.failure(
                    IllegalStateException("Could not save update file")
                )
            }
            dir.listFiles()
                ?.filter { it != target && it.name.endsWith(".apk") }
                ?.forEach { it.delete() }
            Result.success(target)
        } catch (e: Exception) {
            temp.delete()
            Result.failure(e)
        }
    }

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun installApk(context: Context, apkFile: File): Boolean {
        if (!apkFile.exists()) return false
        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
