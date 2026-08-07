package com.yourvpndead.updater

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest

/**
 * Автообновление через собственный Forgejo Releases.
 *
 * 1. Проверяет /releases/latest через Forgejo API
 * 2. Сравнивает tag (vN) с текущим versionCode
 * 3. Берёт контрольную сумму APK из SHA256SUMS
 * 4. Скачивает и проверяет APK в cache/updates/
 * 5. Устанавливает через FileProvider + ACTION_VIEW
 */
class AppUpdater {

    companion object {
        private const val FORGEJO_API_URL =
            "https://git.zapret.moe/api/v1/repos/zapretdiscordyoutube/yourvpndead/releases/latest"
        private const val TRUSTED_RELEASE_HOST = "git.zapret.moe"
        private const val TRUSTED_RELEASE_PATH =
            "/zapretdiscordyoutube/yourvpndead/releases/download/"
        private const val CHECKSUM_FILE = "SHA256SUMS"
        private const val MAX_CHECKSUM_BYTES = 64 * 1024
        private const val CONNECT_TIMEOUT = 10_000
        private const val READ_TIMEOUT = 15_000
        private const val DOWNLOAD_TIMEOUT = 120_000
    }

    /**
     * Проверить наличие обновления.
     * @param currentVersionCode текущий BuildConfig.VERSION_CODE
     * @return UpdateInfo если доступно обновление, null если нет или ошибка
     */
    suspend fun checkForUpdate(currentVersionCode: Int): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val conn = URL(FORGEJO_API_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT
            conn.readTimeout = READ_TIMEOUT
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "YourVPNDead-Android")

            if (conn.responseCode != 200) return@withContext null

            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            val tagName = json.optString("tag_name", "") // e.g., "v12"
            val remoteVersion = tagName.removePrefix("v").toIntOrNull()
                ?: return@withContext null

            // Если удалённая версия не новее — нет обновления
            if (remoteVersion <= currentVersionCode) return@withContext null

            // Найти APK в assets
            val assets = json.optJSONArray("assets") ?: return@withContext null
            val apkAsset = (0 until assets.length())
                .map { assets.getJSONObject(it) }
                .firstOrNull { it.optString("name", "").endsWith(".apk") }
                ?: return@withContext null
            val checksumAsset = (0 until assets.length())
                .map { assets.getJSONObject(it) }
                .firstOrNull { it.optString("name", "") == CHECKSUM_FILE }
                ?: return@withContext null
            val apkUrl = apkAsset.getString("browser_download_url")
            val checksumUrl = checksumAsset.getString("browser_download_url")
            if (!isTrustedReleaseUrl(apkUrl) || !isTrustedReleaseUrl(checksumUrl)) {
                return@withContext null
            }
            val fileName = apkAsset.getString("name")
            val expectedSha256 = fetchExpectedSha256(checksumUrl, fileName)
                ?: return@withContext null

            UpdateInfo(
                versionTag = tagName,
                versionCode = remoteVersion,
                downloadUrl = apkUrl,
                fileName = fileName,
                sha256 = expectedSha256,
                fileSize = apkAsset.optLong("size", 0),
                releaseNotes = json.optString("body", "").take(500),
                publishedAt = json.optString("published_at", "")
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Скачать APK в cache/updates/.
     * @param onProgress колбэк прогресса (0.0 - 1.0)
     * @return File скачанного APK или null при ошибке
     */
    suspend fun downloadApk(
        context: Context,
        url: String,
        fileName: String,
        sha256: String,
        onProgress: (Float) -> Unit = {}
    ): File? = withContext(Dispatchers.IO) {
        try {
            if (!isTrustedReleaseUrl(url) || !sha256.matches(Regex("[0-9a-fA-F]{64}"))) {
                return@withContext null
            }
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT
            conn.readTimeout = DOWNLOAD_TIMEOUT
            conn.instanceFollowRedirects = true

            if (conn.responseCode != 200) return@withContext null

            val totalSize = conn.contentLengthLong
            val updateDir = File(context.cacheDir, "updates").apply { mkdirs() }

            // Удалить старые APK
            updateDir.listFiles()?.forEach { it.delete() }

            val apkFile = File(updateDir, fileName)

            val digest = MessageDigest.getInstance("SHA-256")
            conn.inputStream.use { input ->
                apkFile.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    var downloaded = 0L
                    var bytesRead: Int

                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        digest.update(buffer, 0, bytesRead)
                        downloaded += bytesRead
                        if (totalSize > 0) {
                            onProgress((downloaded.toFloat() / totalSize).coerceIn(0f, 1f))
                        }
                    }
                }
            }

            val actualSha256 = digest.digest().joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
            if (!actualSha256.equals(sha256, ignoreCase = true)) {
                apkFile.delete()
                return@withContext null
            }

            onProgress(1f)
            apkFile
        } catch (_: Exception) {
            null
        }
    }

    private fun isTrustedReleaseUrl(value: String): Boolean = try {
        val uri = URI(value)
        uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals(TRUSTED_RELEASE_HOST, ignoreCase = true) &&
            uri.path.startsWith(TRUSTED_RELEASE_PATH)
    } catch (_: Exception) {
        false
    }

    private fun fetchExpectedSha256(url: String, fileName: String): String? {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = CONNECT_TIMEOUT
        conn.readTimeout = READ_TIMEOUT
        conn.instanceFollowRedirects = true
        if (conn.responseCode != 200) return null
        if (conn.contentLengthLong > MAX_CHECKSUM_BYTES) return null
        val content = conn.inputStream.bufferedReader().use { reader ->
            val text = reader.readText()
            if (text.toByteArray().size > MAX_CHECKSUM_BYTES) return null
            text
        }
        return content.lineSequence()
            .map { it.trim() }
            .mapNotNull { line ->
                val parts = line.split(Regex("\\s+"), limit = 2)
                if (parts.size != 2) null else parts[0] to parts[1].removePrefix("*")
            }
            .firstOrNull { (_, name) -> name == fileName }
            ?.first
            ?.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) }
    }

    /**
     * Запустить установку APK через системный установщик.
     * Требует: REQUEST_INSTALL_PACKAGES permission + FileProvider.
     */
    fun installApk(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        context.startActivity(intent)
    }
}

/** Информация о доступном обновлении */
data class UpdateInfo(
    val versionTag: String,
    val versionCode: Int,
    val downloadUrl: String,
    val fileName: String,
    val sha256: String,
    val fileSize: Long = 0,
    val releaseNotes: String = "",
    val publishedAt: String = ""
)
