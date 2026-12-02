package com.skianime.app.data

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.skianime.app.BuildConfig
import com.skianime.app.InstallReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

data class UpdateInfo(
    val version: String,
    val apkUrl: String,
    val notes: String,
    val size: Long
)

enum class InstallResult {
    STARTED,
    NEEDS_PERMISSION,
    SIGNATURE_MISMATCH,
    FAILED
}

class UpdateChecker(
    private val context: Context,
    private val client: OkHttpClient
) {
    suspend fun check(): UpdateInfo? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(LATEST_RELEASE)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "skianime/${BuildConfig.VERSION_NAME}")
            .build()

        val body = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Update check HTTP ${response.code}")
            response.body?.string().orEmpty()
        }

        val json = runCatching { JSONObject(body) }.getOrNull() ?: return@withContext null
        val tag = json.optString("tag_name").trim().removePrefix("v").removePrefix("V")
        if (tag.isEmpty() || !isNewer(tag, BuildConfig.VERSION_NAME)) return@withContext null

        val assets = json.optJSONArray("assets") ?: return@withContext null
        val asset = (0 until assets.length())
            .mapNotNull { assets.optJSONObject(it) }
            .firstOrNull { it.optString("name").endsWith(".apk", ignoreCase = true) }
            ?: return@withContext null
        val url = asset.optString("browser_download_url").trim()
        if (url.isEmpty()) return@withContext null

        UpdateInfo(
            version = tag,
            apkUrl = url,
            notes = json.optString("body").trim(),
            size = asset.optLong("size", 0L)
        )
    }

    suspend fun download(
        info: UpdateInfo,
        onProgress: (Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val dir = updatesDirectory().apply { mkdirs() }
        val cached = cachedFile(info)
        if (cached != null) {
            onProgress(100)
            return@withContext cached
        }
        val output = File(dir, "skianime-${info.version}.apk.part")
        output.delete()

        val request = Request.Builder()
            .url(info.apkUrl)
            .header("User-Agent", "skianime/${BuildConfig.VERSION_NAME}")
            .header("Accept", "application/octet-stream")
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Download HTTP ${response.code}")
            val total = response.body?.contentLength()?.takeIf { it > 0 } ?: info.size
            val input = response.body?.byteStream() ?: throw IOException("Empty download")
            input.use { source ->
                output.outputStream().use { sink ->
                    val buffer = ByteArray(64 * 1024)
                    var written = 0L
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        sink.write(buffer, 0, read)
                        written += read
                        if (total > 0) {
                            onProgress(((written * 100) / total).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
        }

        if (output.length() <= 0L) throw IOException("Downloaded update is empty")
        if (info.size > 0L && output.length() != info.size) {
            output.delete()
            throw IOException("Downloaded update is incomplete")
        }
        val target = File(dir, "skianime-${info.version}.apk")
        if (!output.renameTo(target)) {
            output.delete()
            throw IOException("Could not save downloaded update")
        }
        onProgress(100)
        target
    }

    fun cachedFile(info: UpdateInfo): File? {
        val file = File(updatesDirectory(), "skianime-${info.version}.apk")
        if (!file.isFile || file.length() <= 0L) return null
        if (info.size > 0L && file.length() != info.size) {
            file.delete()
            return null
        }
        return file
    }

    private fun updatesDirectory(): File = File(context.filesDir, "updates")

    fun install(file: File): InstallResult {
        if (!file.exists()) return InstallResult.FAILED

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val settings = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(settings)
            return InstallResult.NEEDS_PERMISSION
        }

        // Android refuses to replace an app with one signed by a different key,
        // and the failure dialog is not clear about why. Say so up front.
        if (isSignedDifferently(file)) return InstallResult.SIGNATURE_MISMATCH

        val sessionStarted = runCatching { installSession(file) }.getOrDefault(false)
        if (sessionStarted) return InstallResult.STARTED

        return runCatching { installViaIntent(file) }
            .getOrDefault(false)
            .let { if (it) InstallResult.STARTED else InstallResult.FAILED }
    }

    private fun installSession(file: File): Boolean {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        ).apply { setAppPackageName(context.packageName) }

        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            file.inputStream().use { input ->
                session.openWrite("base.apk", 0L, file.length()).use { output ->
                    input.copyTo(output, DEFAULT_BUFFER_SIZE)
                    session.fsync(output)
                }
            }
            val callback = Intent(context, InstallReceiver::class.java)
                .setAction(InstallReceiver.ACTION_INSTALL_STATUS)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags = flags or PendingIntent.FLAG_MUTABLE
            }
            val pending = PendingIntent.getBroadcast(context, sessionId, callback, flags)
            session.commit(pending.intentSender)
        }
        return true
    }

    private fun installViaIntent(file: File): Boolean {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }

    private fun isSignedDifferently(file: File): Boolean {
        val installed = installedSignature() ?: return false
        val candidate = archiveSignature(file) ?: return false
        return installed != candidate
    }

    private fun installedSignature(): String? = runCatching {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNATURES
            )
        }
        digest(info)
    }.getOrNull()

    private fun archiveSignature(file: File): String? = runCatching {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            context.packageManager.getPackageArchiveInfo(
                file.absolutePath,
                PackageManager.GET_SIGNING_CERTIFICATES
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(
                file.absolutePath,
                PackageManager.GET_SIGNATURES
            )
        }
        info?.let { digest(it) }
    }.getOrNull()

    private fun digest(info: android.content.pm.PackageInfo): String? {
        val signatures: Array<Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        val first = signatures?.firstOrNull() ?: return null
        return MessageDigest.getInstance("SHA-256")
            .digest(first.toByteArray())
            .joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun isNewer(candidate: String, current: String): Boolean {
        val left = versionParts(candidate)
        val right = versionParts(current)
        for (index in 0 until maxOf(left.size, right.size)) {
            val a = left.getOrElse(index) { 0 }
            val b = right.getOrElse(index) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun versionParts(value: String): List<Int> =
        value.split('.', '-', '+', '_').mapNotNull { it.toIntOrNull() }

    private companion object {
        const val LATEST_RELEASE =
            "https://api.github.com/repos/iamsigmabooiiii67/skianime/releases/latest"
    }
}
