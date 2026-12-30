package com.pagesnap.agent

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val tagName: String,
    val versionName: String,
    val apkDownloadUrl: String,
    val releaseNotes: String
)

object GitHubUpdater {

    /**
     * Checks GitHub Releases API for a newer APK than [BuildConfig.VERSION_NAME].
     * [repoSlug] format: "username/repo"
     */
    suspend fun checkForUpdate(repoSlug: String): UpdateInfo? = withContext(Dispatchers.IO) {
        val cleanRepo = repoSlug.trim().removePrefix("https://github.com/").trim('/')
        if (!cleanRepo.contains("/")) return@withContext null

        val apiUrl = URL("https://api.github.com/repos/$cleanRepo/releases/latest")
        val conn = (apiUrl.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "PageSnapAgent-Android")
            connectTimeout = 8000
            readTimeout = 8000
        }

        if (conn.responseCode != 200) return@withContext null
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        val json = JSONObject(body)

        val tagName = json.optString("tag_name", "").trim()
        val remoteVersion = tagName.removePrefix("v").removePrefix("V")
        if (!isNewerVersion(remoteVersion, BuildConfig.VERSION_NAME)) {
            return@withContext null
        }

        val assets = json.optJSONArray("assets") ?: return@withContext null
        var apkUrl: String? = null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val name = asset.optString("name", "")
            if (name.endsWith(".apk", ignoreCase = true)) {
                apkUrl = asset.optString("browser_download_url", "")
                break
            }
        }
        if (apkUrl.isNullOrBlank()) return@withContext null

        UpdateInfo(
            tagName = tagName,
            versionName = remoteVersion,
            apkDownloadUrl = apkUrl,
            releaseNotes = json.optString("body", "")
        )
    }

    /**
     * Downloads the release APK into cacheDir/updates/ and launches Android's one-tap installer.
     */
    suspend fun downloadAndPromptInstall(context: Context, info: UpdateInfo): File = withContext(Dispatchers.IO) {
        val updateDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(updateDir, "PageSnap-${info.versionName}.apk")

        val conn = (URL(info.apkDownloadUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "PageSnapAgent-Android")
            connectTimeout = 15000
            readTimeout = 30000
        }
        conn.inputStream.use { input ->
            FileOutputStream(apkFile).use { output ->
                input.copyTo(output)
            }
        }

        withContext(Dispatchers.Main) {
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
            context.startActivity(installIntent)
        }
        apkFile
    }

    internal fun isNewerVersion(remote: String, local: String): Boolean {
        val rParts = remote.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val lParts = local.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }
}
