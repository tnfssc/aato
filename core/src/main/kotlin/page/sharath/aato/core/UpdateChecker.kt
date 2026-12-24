package page.sharath.aato.core

import org.json.JSONArray
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets

/**
 * Pure-JVM GitHub Releases update checker supporting `stable` and `nightly` release channels.
 *
 * Uses the exact same monotonic SemVer + nightly ordering as `scripts/version.py`:
 *   base(X.Y.Z) = 1_000_000_000 + X * 10_000_000 + Y * 100_000 + Z * 1_000
 *   - Stable (`vX.Y.Z`):           base + 999
 *   - Nightly (`vX.Y.Z-nightlyN`): base + N (1..998)
 *   - Dev (`X.Y.Z-dev`):           base + 1
 */
object UpdateChecker {
    const val CHANNEL_STABLE = "stable"
    const val CHANNEL_NIGHTLY = "nightly"
    const val DEFAULT_RELEASES_API = "https://api.github.com/repos/tnfssc/aato/releases?per_page=25"

    private val VERSION_RE = Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)(?:-(nightly\\.?(\\d+)|dev))?$", RegexOption.IGNORE_CASE)

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val versionCode: Long,
        val prerelease: Boolean,
        val publishedAt: String,
        val htmlUrl: String,
        val releaseNotes: String,
        val apkName: String,
        val apkUrl: String,
        val apkSizeBytes: Long,
        val checksumsUrl: String?,
    )

    data class CheckResult(
        val channel: String,
        val currentVersionName: String,
        val currentVersionCode: Long,
        val latest: ReleaseInfo?,
        val updateAvailable: Boolean,
    )

    fun normalizeChannel(raw: String?): String =
        if (raw.equals(CHANNEL_NIGHTLY, ignoreCase = true)) CHANNEL_NIGHTLY else CHANNEL_STABLE

    /**
     * Converts any Aato version (`1.1.0`, `v1.1.1-nightly3`, `1.1.0-dev`) into a monotonic
     * numeric rank matching `scripts/version.py` so Android `versionCode` upgrades always agree.
     */
    fun parseVersionCode(version: String): Long? {
        val m = VERSION_RE.matchEntire(version.trim()) ?: return null
        val major = m.groupValues[1].toLongOrNull() ?: return null
        val minor = m.groupValues[2].toLongOrNull() ?: return null
        val patch = m.groupValues[3].toLongOrNull() ?: return null
        val suffix = m.groupValues[4]
        val nightlyNum = m.groupValues[5].toLongOrNull()
        val base = 1_000_000_000L + major * 10_000_000L + minor * 100_000L + patch * 1_000L
        return when {
            suffix.isEmpty() -> base + 999L
            nightlyNum != null -> base + nightlyNum.coerceIn(1L, 998L)
            suffix.equals("dev", ignoreCase = true) -> base + 1L
            else -> base + 1L
        }
    }

    fun isNewer(remoteVersion: String, currentVersion: String): Boolean {
        val remoteCode = parseVersionCode(remoteVersion) ?: return false
        val currentCode = parseVersionCode(currentVersion) ?: return true
        return remoteCode > currentCode
    }

    fun parseSha256ForAsset(checksumsText: String, assetName: String): String? {
        for (rawLine in checksumsText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size == 2) {
                val hash = parts[0].trim().lowercase()
                val file = parts[1].trim().removePrefix("*").substringAfterLast('/')
                if (hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) {
                    if (file.equals(assetName, ignoreCase = true) || checksumsText.lines().count { it.isNotBlank() } == 1) {
                        return hash
                    }
                }
            }
        }
        return null
    }

    fun selectLatestFromJson(
        releasesJson: String,
        channel: String,
        currentVersionName: String,
        currentVersionCodeOverride: Long? = null,
    ): CheckResult {
        val normChannel = normalizeChannel(channel)
        val arr = JSONArray(releasesJson)
        val candidates = mutableListOf<ReleaseInfo>()

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optBoolean("draft", false)) continue
            val prerelease = obj.optBoolean("prerelease", false)
            if (normChannel == CHANNEL_STABLE && prerelease) continue

            val tag = obj.optString("tag_name", "").trim()
            if (tag.isEmpty()) continue
            val vCode = parseVersionCode(tag) ?: continue
            val assets = obj.optJSONArray("assets") ?: continue

            var apkName = ""
            var apkUrl = ""
            var apkSize = 0L
            var checksumsUrl: String? = null
            for (j in 0 until assets.length()) {
                val a = assets.optJSONObject(j) ?: continue
                val name = a.optString("name", "")
                val dl = a.optString("browser_download_url", "")
                if (name.endsWith(".apk", ignoreCase = true) && dl.isNotBlank() && apkUrl.isEmpty()) {
                    apkName = name
                    apkUrl = dl
                    apkSize = a.optLong("size", 0L)
                } else if (name.equals("SHA256SUMS.txt", ignoreCase = true) && dl.isNotBlank()) {
                    checksumsUrl = dl
                }
            }
            if (apkUrl.isEmpty()) continue

            candidates.add(
                ReleaseInfo(
                    tagName = tag,
                    versionName = tag.removePrefix("v"),
                    versionCode = vCode,
                    prerelease = prerelease,
                    publishedAt = obj.optString("published_at", ""),
                    htmlUrl = obj.optString("html_url", ""),
                    releaseNotes = obj.optString("body", "").trim(),
                    apkName = apkName,
                    apkUrl = apkUrl,
                    apkSizeBytes = apkSize,
                    checksumsUrl = checksumsUrl,
                ),
            )
        }

        val latest = candidates.maxByOrNull { it.versionCode }
        val currentCode = currentVersionCodeOverride
            ?: parseVersionCode(currentVersionName)
            ?: 0L
        val available = latest != null && latest.versionCode > currentCode

        return CheckResult(
            channel = normChannel,
            currentVersionName = currentVersionName,
            currentVersionCode = currentCode,
            latest = latest,
            updateAvailable = available,
        )
    }

    fun checkForUpdate(
        channel: String,
        currentVersionName: String,
        currentVersionCodeOverride: Long? = null,
        apiUrl: String = DEFAULT_RELEASES_API,
    ): CheckResult {
        val body = httpGetText(apiUrl)
        return selectLatestFromJson(
            releasesJson = body,
            channel = channel,
            currentVersionName = currentVersionName,
            currentVersionCodeOverride = currentVersionCodeOverride,
        )
    }

    fun fetchExpectedSha256(checksumsUrl: String, assetName: String): String? {
        return runCatching {
            val txt = httpGetText(checksumsUrl)
            parseSha256ForAsset(txt, assetName)
        }.getOrNull()
    }

    private fun httpGetText(urlStr: String): String {
        val conn = (URI.create(urlStr).toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 12_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "aato-updater/1.1")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { input ->
                BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).readText()
            }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("GitHub API HTTP $code: ${text.take(140)}")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }
}
