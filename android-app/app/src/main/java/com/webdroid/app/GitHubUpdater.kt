package com.webdroid.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for newer automated APK builds and handles downloading
 * and launching the Android package installer. Supports both public repositories
 * and private repositories (via an optional GitHub Personal Access Token).
 */
object GitHubUpdater {

    private const val PREFS_NAME = "WebDroidPrefs"
    private const val KEY_GITHUB_TOKEN = "github_token"

    data class ReleaseInfo(
        val tagName: String,
        val buildNumber: Int,
        val releaseName: String,
        val releaseNotes: String,
        val apkDownloadUrl: String,
        val apkApiUrl: String,
        val apkSizeBytes: Long
    )

    sealed class CheckResult {
        data class UpdateAvailable(val release: ReleaseInfo) : CheckResult()
        data class UpToDate(val currentBuild: Int, val latestBuild: Int) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    fun getSavedToken(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_GITHUB_TOKEN, "")?.trim().orEmpty()
    }

    fun saveToken(context: Context, token: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GITHUB_TOKEN, token.trim())
            .apply()
    }

    private fun resolveToken(context: Context): String {
        val saved = getSavedToken(context)
        if (saved.isNotEmpty()) return saved
        return BuildConfig.GITHUB_TOKEN.trim()
    }

    /**
     * Queries the GitHub Releases API for the latest release and compares its build
     * number against [BuildConfig.VERSION_CODE]. Falls back to the GitHub web
     * redirect endpoint if the API is rate-limited (HTTP 403/429) on public repos.
     */
    suspend fun checkForUpdate(context: Context): CheckResult = withContext(Dispatchers.IO) {
        val token = resolveToken(context)
        val apiResult = checkViaApi(token)
        if (apiResult != null) return@withContext apiResult
        checkViaWebRedirect(hasToken = token.isNotEmpty())
    }

    private fun checkViaApi(token: String): CheckResult? {
        val apiUrl = "https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest"
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "WebDroid-Android/${BuildConfig.VERSION_NAME}")
                if (token.isNotEmpty()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }

            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED) {
                return CheckResult.Error("Token GitHub inválido ou expirado (HTTP 401).")
            }
            if (code == HttpURLConnection.HTTP_FORBIDDEN || code == 429) {
                // Unauthenticated API rate limit hit; fall back to web redirect.
                return null
            }
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                return CheckResult.Error(
                    if (token.isEmpty()) {
                        "Release não encontrada (se o repo for privado, informe um Token GitHub)."
                    } else {
                        "Nenhuma release encontrada no GitHub ainda."
                    }
                )
            }
            if (code !in 200..299) {
                return null
            }

            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)

            val tagName = json.optString("tag_name", "")
            val buildNumber = parseBuildNumber(tagName)
                ?: return CheckResult.Error("Tag de release inválida: $tagName")

            val assets = json.optJSONArray("assets")
            var apkBrowserUrl: String? = null
            var apkApiUrl: String? = null
            var apkSize = 0L
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkBrowserUrl = asset.optString("browser_download_url", "")
                        apkApiUrl = asset.optString("url", "")
                        apkSize = asset.optLong("size", 0L)
                        if (name.equals("app-release.apk", ignoreCase = true)) break
                    }
                }
            }

            if (apkBrowserUrl.isNullOrBlank() && apkApiUrl.isNullOrBlank()) {
                return CheckResult.Error("Nenhum arquivo APK encontrado na release $tagName.")
            }

            val currentBuild = BuildConfig.VERSION_CODE
            if (buildNumber > currentBuild) {
                val release = ReleaseInfo(
                    tagName = tagName,
                    buildNumber = buildNumber,
                    releaseName = json.optString("name", tagName).ifBlank { tagName },
                    releaseNotes = json.optString("body", "").trim(),
                    apkDownloadUrl = apkBrowserUrl.orEmpty(),
                    apkApiUrl = apkApiUrl.orEmpty(),
                    apkSizeBytes = apkSize
                )
                CheckResult.UpdateAvailable(release)
            } else {
                CheckResult.UpToDate(currentBuild = currentBuild, latestBuild = buildNumber)
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun checkViaWebRedirect(hasToken: Boolean): CheckResult {
        val latestUrl = "https://github.com/${BuildConfig.GITHUB_REPO}/releases/latest"
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(latestUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = false
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("User-Agent", "WebDroid-Android/${BuildConfig.VERSION_NAME}")
            }

            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                return CheckResult.Error(
                    if (!hasToken) {
                        "Release não encontrada (se o repo for privado, informe um Token GitHub)."
                    } else {
                        "Nenhuma release encontrada no GitHub ainda."
                    }
                )
            }

            val location = connection.getHeaderField("Location")
                ?: if (code in 200..299) connection.url.toString() else null

            if (location.isNullOrBlank() || !location.contains("/releases/tag/")) {
                return CheckResult.Error("Erro ao consultar GitHub (HTTP $code).")
            }

            val tagName = location.substringAfterLast("/releases/tag/").substringBefore("?").substringBefore("#")
            val buildNumber = parseBuildNumber(tagName)
                ?: return CheckResult.Error("Tag de release inválida: $tagName")

            val currentBuild = BuildConfig.VERSION_CODE
            if (buildNumber > currentBuild) {
                val apkUrl = "https://github.com/${BuildConfig.GITHUB_REPO}/releases/download/$tagName/app-release.apk"
                val release = ReleaseInfo(
                    tagName = tagName,
                    buildNumber = buildNumber,
                    releaseName = "WebDroid Build #$buildNumber",
                    releaseNotes = "",
                    apkDownloadUrl = apkUrl,
                    apkApiUrl = "",
                    apkSizeBytes = 0L
                )
                CheckResult.UpdateAvailable(release)
            } else {
                CheckResult.UpToDate(currentBuild = currentBuild, latestBuild = buildNumber)
            }
        } catch (e: Exception) {
            CheckResult.Error(e.localizedMessage ?: "Falha na conexão com o GitHub.")
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Returns true if the app is allowed to request package installations on this device.
     */
    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    /**
     * Returns an Intent to open the system settings page where the user can allow
     * installing unknown apps from WebDroid.
     */
    fun createInstallPermissionIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /**
     * Downloads the APK from [release] into the app's cache directory, reporting
     * progress (0..100, or -1 if total size is unknown). Handles authenticated
     * private-repo asset redirects cleanly.
     */
    suspend fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: suspend (percent: Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val targetFile = File(updatesDir, "webdroid-update.apk")
            val tempFile = File(updatesDir, "webdroid-update.apk.tmp")
            if (tempFile.exists()) tempFile.delete()
            if (targetFile.exists()) targetFile.delete()

            val token = resolveToken(context)
            var downloadUrl = if (token.isNotEmpty() && release.apkApiUrl.isNotEmpty()) {
                release.apkApiUrl
            } else {
                release.apkDownloadUrl
            }

            // If authenticated via API asset URL, resolve the 302 redirect first without
            // forwarding the Authorization header to GitHub's S3/objects host.
            if (token.isNotEmpty() && release.apkApiUrl.isNotEmpty()) {
                val apiConn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("Accept", "application/octet-stream")
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("User-Agent", "WebDroid-Android/${BuildConfig.VERSION_NAME}")
                }
                val redirectCode = apiConn.responseCode
                val location = apiConn.getHeaderField("Location")
                apiConn.disconnect()
                if (redirectCode in 300..399 && !location.isNullOrBlank()) {
                    downloadUrl = location
                } else if (redirectCode !in 200..299) {
                    return@withContext Result.failure(
                        IllegalStateException("Download falhou ao autenticar (HTTP $redirectCode)")
                    )
                }
            }

            connection = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "WebDroid-Android/${BuildConfig.VERSION_NAME}")
            }

            val code = connection.responseCode
            if (code !in 200..299) {
                return@withContext Result.failure(IllegalStateException("Download falhou (HTTP $code)"))
            }

            val totalBytes = connection.contentLengthLong.takeIf { it > 0 } ?: release.apkSizeBytes
            var downloaded = 0L
            var lastReported = -1

            connection.inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0) {
                            val percent = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                            if (percent != lastReported) {
                                lastReported = percent
                                withContext(Dispatchers.Main) { onProgress(percent) }
                            }
                        } else if (lastReported == -1) {
                            lastReported = 0
                            withContext(Dispatchers.Main) { onProgress(-1) }
                        }
                    }
                    output.flush()
                }
            }

            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }

            Result.success(targetFile)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Launches the Android system package installer for the downloaded [apkFile].
     */
    fun installApk(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun parseBuildNumber(tagName: String): Int? {
        val match = Regex("""(\d+)""").find(tagName) ?: return null
        return match.groupValues[1].toIntOrNull()
    }
}
