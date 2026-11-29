package com.example.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.example.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val releaseNotes: String,
    // Published size and checksum of the exact APK behind apkUrl. Both are
    // optional so an older version.json still works, but when they are present
    // the download is verified before the installer is ever launched.
    val apkBytes: Long = 0L,
    val apkSha256: String = ""
)

sealed class UpdateDownloadState {
    object Idle : UpdateDownloadState()
    object Checking : UpdateDownloadState()
    data class Available(val info: UpdateInfo) : UpdateDownloadState()
    data class Downloading(val progressPercent: Int) : UpdateDownloadState()
    data class ReadyToInstall(val apkFile: File) : UpdateDownloadState()
    data class PermissionRequired(val apkFile: File, val info: UpdateInfo? = null) : UpdateDownloadState()
    data class Error(val message: String) : UpdateDownloadState()
}

class AppUpdateHelper(private val context: Context) {

    private val tag = "AppUpdateHelper"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val versionUrl = "https://blindsightai.vercel.app/version.json"

    val currentVersionCode: Int = BuildConfig.VERSION_CODE
    val currentVersionName: String = BuildConfig.VERSION_NAME

    fun checkForUpdate(
        onResult: (UpdateInfo?) -> Unit,
        onError: ((String) -> Unit)? = null
    ) {
        thread(name = "BlindSightUpdateCheck") {
            try {
                // This one file decides whether an update is ever offered, so a
                // cached copy is the difference between "update found" and an app
                // that silently stays old forever. The cache-buster defeats any
                // proxy that ignores the no-store header the site sends.
                val url = URL("$versionUrl?cb=${System.currentTimeMillis()}")
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 4000
                conn.readTimeout = 4000
                conn.requestMethod = "GET"
                conn.useCaches = false
                conn.setRequestProperty("User-Agent", "BlindSight-Android/${currentVersionName}")
                conn.setRequestProperty("Cache-Control", "no-cache")
                conn.setRequestProperty("Pragma", "no-cache")

                if (conn.responseCode == 200) {
                    val rawJson = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(rawJson)
                    val remoteVersionCode = json.optInt("versionCode", currentVersionCode)
                    val remoteVersionName = json.optString("versionName", currentVersionName)
                    // Version-neutral URL: Vercel rewrites it to the newest CI
                    // build. The old default named a frozen v1.0.0 file, so a
                    // missing apkUrl field would have installed an OLDER build -
                    // and Android rejects that as a downgrade.
                    val apkUrl = json.optString("apkUrl", "https://blindsightai.vercel.app/BlindSight.apk")
                    val releaseNotes = json.optString("releaseNotes", "Bug fixes and performance improvements.")
                    val apkBytes = json.optLong("apkBytes", 0L)
                    val apkSha256 = json.optString("apkSha256", "").trim()

                    if (remoteVersionCode > currentVersionCode) {
                        val info = UpdateInfo(
                            versionCode = remoteVersionCode,
                            versionName = remoteVersionName,
                            apkUrl = apkUrl,
                            releaseNotes = releaseNotes,
                            apkBytes = apkBytes,
                            apkSha256 = apkSha256
                        )
                        mainHandler.post { onResult(info) }
                    } else {
                        mainHandler.post { onResult(null) }
                    }
                } else {
                    mainHandler.post { onError?.invoke("HTTP ${conn.responseCode}") ?: onResult(null) }
                }
            } catch (e: Exception) {
                Log.w(tag, "Update check failed: ${e.message}")
                mainHandler.post { onError?.invoke(e.message ?: "Network error") ?: onResult(null) }
            }
        }
    }

    fun canInstallPackages(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val settingsIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(settingsIntent)
            } else {
                val settingsIntent = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(settingsIntent)
            }
        } catch (e: Exception) {
            Log.w(tag, "Failed to open install settings: ${e.message}")
            try {
                val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(appDetailsIntent)
            } catch (_: Exception) {}
        }
    }

    fun downloadAndInstall(
        info: UpdateInfo,
        onProgress: (Int) -> Unit,
        onReady: (File) -> Unit,
        onError: (String) -> Unit
    ) {
        thread(name = "BlindSightApkDownload") {
            try {
                val url = URL(info.apkUrl)
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 30000
                conn.requestMethod = "GET"

                if (conn.responseCode != 200) {
                    mainHandler.post { onError("Download failed with server code ${conn.responseCode}") }
                    return@thread
                }

                val contentLength = conn.contentLength
                val cacheDir = context.externalCacheDir ?: context.cacheDir
                val apkFile = File(cacheDir, "BlindSight-update-${info.versionName}.apk")
                if (apkFile.exists()) {
                    apkFile.delete()
                }

                var downloadedBytes = 0
                val buffer = ByteArray(8192)

                conn.inputStream.use { input ->
                    FileOutputStream(apkFile).use { output ->
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            downloadedBytes += read
                            if (contentLength > 0) {
                                val percent = ((downloadedBytes * 100L) / contentLength).toInt()
                                mainHandler.post { onProgress(percent) }
                            }
                        }
                    }
                }

                // Verifying the download matters more than usual here: this file
                // is handed straight to the Android package installer, and the
                // user cannot inspect what they are about to run. Until now the
                // only check was "bigger than 500 KB", which a truncated
                // download or a cache serving an older build passes happily.
                val actualBytes = apkFile.length()
                val expectedBytes = info.apkBytes
                val expectedHash = info.apkSha256.lowercase()

                val sizeOk = actualBytes > 500_000L &&
                    (expectedBytes <= 0L || actualBytes == expectedBytes)
                val actualHash = if (sizeOk && expectedHash.isNotEmpty()) sha256Of(apkFile) else ""
                // An empty actualHash means the checksum could not be computed,
                // which must not be allowed to pass as a match.
                val hashOk = expectedHash.isEmpty() || actualHash == expectedHash

                if (sizeOk && hashOk) {
                    mainHandler.post {
                        onReady(apkFile)
                    }
                } else {
                    apkFile.delete()
                    val reason = when {
                        actualBytes <= 500_000L ->
                            "the download was only $actualBytes bytes"
                        expectedBytes > 0L && actualBytes != expectedBytes ->
                            "expected $expectedBytes bytes but received $actualBytes"
                        else ->
                            "the file checksum did not match the published build"
                    }
                    Log.e(tag, "Refusing to install update: $reason")
                    mainHandler.post {
                        onError("Update refused because $reason. Your installed version is unchanged.")
                    }
                }
            } catch (e: Exception) {
                Log.e(tag, "Failed downloading update: ${e.message}", e)
                mainHandler.post { onError(e.message ?: "Failed downloading update") }
            }
        }
    }

    /** SHA-256 of a file as lowercase hex, or "" if it could not be computed. */
    private fun sha256Of(file: File): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { byte -> "%02x".format(byte) }
        } catch (e: Exception) {
            Log.e(tag, "Could not checksum the downloaded APK: ${e.message}", e)
            ""
        }
    }

    fun triggerInstall(apkFile: File): Boolean {
        try {
            // Check unknown apps install permission on Android 8+ (Oreo+)
            if (!canInstallPackages()) {
                openInstallPermissionSettings()
                return false
            }

            val apkUri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.provider",
                apkFile
            )

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            return true
        } catch (e: Exception) {
            Log.e(tag, "Failed to launch package installer: ${e.message}", e)
            return false
        }
    }
}
