package page.sharath.aato.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import page.sharath.aato.BuildConfig
import page.sharath.aato.core.UpdateChecker
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/**
 * In-app self-updater backed by GitHub Releases (`tnfssc/aato`), with Stable/Nightly channels,
 * streaming SHA-256 verification against `SHA256SUMS.txt`, and native Android PackageInstaller.
 */
object AatoUpdater {
    sealed class UiState {
        data object Idle : UiState()
        data object Checking : UiState()
        data class UpToDate(val latestTag: String) : UiState()
        data class Available(val release: UpdateChecker.ReleaseInfo) : UiState()
        data class Downloading(
            val release: UpdateChecker.ReleaseInfo,
            val downloadedBytes: Long,
            val totalBytes: Long,
        ) : UiState()
        data class Verifying(val release: UpdateChecker.ReleaseInfo) : UiState()
        data class PermissionNeeded(
            val release: UpdateChecker.ReleaseInfo,
            val apkFile: File,
        ) : UiState()
        data class ReadyToInstall(
            val release: UpdateChecker.ReleaseInfo,
            val apkFile: File,
        ) : UiState()
        data class Error(val message: String) : UiState()
    }

    suspend fun check(channel: String): UpdateChecker.CheckResult = withContext(Dispatchers.IO) {
        val currentCodeOverride = BuildConfig.VERSION_CODE.toLong().takeIf {
            !BuildConfig.DEBUG && it >= 1_000_000_000L
        }
        UpdateChecker.checkForUpdate(
            channel = channel,
            currentVersionName = BuildConfig.VERSION_NAME,
            currentVersionCodeOverride = currentCodeOverride,
        )
    }

    suspend fun downloadAndVerify(
        ctx: Context,
        release: UpdateChecker.ReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        onVerifying: () -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val updatesDir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        // Clean up any stale cached APKs before downloading
        updatesDir.listFiles()?.forEach { old ->
            if (old.isFile) old.delete()
        }

        val safeName = release.apkName
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "aato-${release.tagName}.apk" }
        val tmpFile = File(updatesDir, "$safeName.part")
        val finalFile = File(updatesDir, safeName)

        val digest = MessageDigest.getInstance("SHA-256")
        val conn = (URI.create(release.apkUrl).toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/octet-stream")
            setRequestProperty("User-Agent", "aato-updater/${BuildConfig.VERSION_NAME}")
        }

        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Download failed (HTTP $code)")
            }
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: release.apkSizeBytes
            var downloaded = 0L
            var lastReportMs = 0L

            conn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 80L || (total > 0L && downloaded >= total)) {
                            lastReportMs = now
                            onProgress(downloaded, total)
                        }
                    }
                    output.fd.sync()
                }
            }
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        } finally {
            conn.disconnect()
        }

        onVerifying()
        val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
        val checksumsUrl = release.checksumsUrl
        if (!checksumsUrl.isNullOrBlank()) {
            val expectedSha = UpdateChecker.fetchExpectedSha256(checksumsUrl, release.apkName)
            if (expectedSha != null && !expectedSha.equals(actualSha, ignoreCase = true)) {
                tmpFile.delete()
                throw IllegalStateException("SHA-256 checksum mismatch — aborted install")
            }
        }

        if (finalFile.exists()) finalFile.delete()
        if (!tmpFile.renameTo(finalFile)) {
            tmpFile.copyTo(finalFile, overwrite = true)
            tmpFile.delete()
        }
        finalFile
    }

    fun canInstallPackages(ctx: Context): Boolean = ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(ctx: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${ctx.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
    }

    /**
     * Triggers Android's native PackageInstaller for [apkFile].
     * Returns `true` if the installer was launched, or `false` if unknown-sources permission
     * was missing (in which case Settings is opened for the user to grant it).
     */
    fun installApk(ctx: Context, apkFile: File): Boolean {
        if (!canInstallPackages(ctx)) {
            openInstallPermissionSettings(ctx)
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
        return true
    }

    fun formatSizeMb(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(java.util.Locale.US, "%.1f MB", mb)
    }
}
