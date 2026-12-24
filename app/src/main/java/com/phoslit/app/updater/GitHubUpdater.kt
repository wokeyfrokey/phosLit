package com.phoslit.app.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.phoslit.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

data class UpdateInfo(
    val sha: String,
    val shortSha: String,
    val versionCode: Int,
    val commitMessage: String,
    val apkAssetApiUrl: String
)

class GitHubUpdater(
    private val context: Context,
    private val githubOwner: String,
    private val githubRepo: String,
    private val githubToken: String
) {

    suspend fun checkForUpdate(): UpdateInfo? = withContext(Dispatchers.IO) {
        if (githubOwner.isBlank() || githubRepo.isBlank()) {
            return@withContext null
        }

        val releaseUrl = "https://api.github.com/repos/$githubOwner/$githubRepo/releases/tags/latest"
        val releaseBody = fetchApiJson(releaseUrl) ?: return@withContext null
        val releaseJson = JSONObject(releaseBody)
        val assets = releaseJson.optJSONArray("assets") ?: return@withContext null

        var versionAssetUrl: String? = null
        var apkAssetUrl: String? = null

        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            when (asset.optString("name")) {
                VERSION_ASSET_NAME -> versionAssetUrl = asset.optString("url")
                APK_ASSET_NAME -> apkAssetUrl = asset.optString("url")
            }
        }

        if (versionAssetUrl.isNullOrBlank() || apkAssetUrl.isNullOrBlank()) {
            return@withContext null
        }

        val versionBytes = downloadAssetBytes(versionAssetUrl) ?: return@withContext null
        val versionJson = JSONObject(String(versionBytes, StandardCharsets.UTF_8))

        val remoteSha = versionJson.optString("sha").trim()
        val remoteShortSha = versionJson.optString("shortSha").trim()
            .ifBlank { remoteSha.take(7) }
        val remoteVersionCode = versionJson.optInt("versionCode", -1)
        val commitMessage = versionJson.optString("commitMessage").trim()

        if (remoteShortSha.isBlank() || remoteVersionCode < 0) {
            return@withContext null
        }

        val hasNewerCommit = remoteShortSha != BuildConfig.GIT_SHA &&
            remoteVersionCode >= BuildConfig.VERSION_CODE

        if (!hasNewerCommit) {
            return@withContext null
        }

        UpdateInfo(
            sha = remoteSha,
            shortSha = remoteShortSha,
            versionCode = remoteVersionCode,
            commitMessage = commitMessage,
            apkAssetApiUrl = apkAssetUrl
        )
    }

    suspend fun downloadApk(
        updateInfo: UpdateInfo,
        onProgress: (Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val tempFile = File(updatesDir, "$APK_ASSET_NAME.tmp")
        val targetFile = File(updatesDir, APK_ASSET_NAME)

        val connection = openRedirectSafeAssetConnection(updateInfo.apkAssetApiUrl)
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("Failed to download APK: HTTP $code")
            }

            val totalBytes = connection.contentLengthLong
            var downloadedBytes = 0L
            var lastReportedProgress = -1

            BufferedInputStream(connection.inputStream).use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read
                        if (totalBytes > 0L) {
                            val progress = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (progress != lastReportedProgress) {
                                lastReportedProgress = progress
                                onProgress(progress)
                            }
                        }
                    }
                    output.flush()
                }
            }

            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            onProgress(100)
            targetFile
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        } finally {
            connection.disconnect()
        }
    }

    fun triggerInstall(apkFile: File): Boolean {
        if (!context.packageManager.canRequestPackageInstalls()) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(settingsIntent)
            return false
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // Some hardened ROMs strip the package installer entirely; never crash
        // the app over it — report failure so the UI can explain instead.
        return try {
            context.startActivity(installIntent)
            true
        } catch (e: Exception) {
            android.util.Log.e("GitHubUpdater", "Install intent failed to launch", e)
            false
        }
    }

    private fun fetchApiJson(urlString: String): String? {
        val connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", GITHUB_API_VERSION)
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("User-Agent", USER_AGENT)
            if (githubToken.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $githubToken")
            }
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) return null
            connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadAssetBytes(assetApiUrl: String): ByteArray? {
        val connection = openRedirectSafeAssetConnection(assetApiUrl)
        return try {
            val code = connection.responseCode
            if (code !in 200..299) return null
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
            }
            out.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Resolves GitHub Release Asset API redirects without forwarding the Authorization header
     * to the pre-signed CDN redirect target (objects.githubusercontent.com).
     */
    private fun openRedirectSafeAssetConnection(assetApiUrl: String): HttpURLConnection {
        val authConnection = (URL(assetApiUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            setRequestProperty("Accept", "application/octet-stream")
            setRequestProperty("X-GitHub-Api-Version", GITHUB_API_VERSION)
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("User-Agent", USER_AGENT)
            if (githubToken.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $githubToken")
            }
        }

        val status = authConnection.responseCode
        if (status == HttpURLConnection.HTTP_MOVED_PERM ||
            status == HttpURLConnection.HTTP_MOVED_TEMP ||
            status == HttpURLConnection.HTTP_SEE_OTHER ||
            status == 307 ||
            status == 308
        ) {
            val redirectLocation = authConnection.getHeaderField("Location")
            authConnection.disconnect()
            if (redirectLocation.isNullOrBlank()) {
                throw IOException("GitHub asset redirect missing Location header (HTTP $status)")
            }
            // Fresh unauthenticated connection — zero Authorization header leaked to CDN
            return (URL(redirectLocation).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", USER_AGENT)
            }
        }

        return authConnection
    }

    companion object {
        private const val VERSION_ASSET_NAME = "version.json"
        private const val APK_ASSET_NAME = "phosLit-latest.apk"
        private const val GITHUB_API_VERSION = "2022-11-28"
        private const val USER_AGENT = "phosLit-Updater"
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val READ_TIMEOUT_MS = 30_000
    }
}
