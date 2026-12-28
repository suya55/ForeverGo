package app.gamenative.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import app.gamenative.BuildConfig
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import timber.log.Timber

object AppUpdater {
    private const val REPO = BuildConfig.GITHUB_REPO
    private const val RELEASES_URL = "https://api.github.com/repos/$REPO/releases/latest"
    private const val DOWNLOAD_PREFIX = "https://github.com/$REPO/releases/download/"
    private const val USER_AGENT = "ForeverGo"
    private val SAFE_VERSION = Regex("""^[A-Za-z0-9._-]+$""")

    // github.com redirects this to the latest tag without counting against the API's 60 requests an hour per
    // address, which phones sharing one mobile data address can run out of.
    private const val LATEST_PAGE_URL = "https://github.com/$REPO/releases/latest"

    /** True when the last [check] couldn't reach GitHub, as opposed to finding no newer version. */
    @Volatile
    var lastCheckFailed = false
        private set

    data class Release(
        val version: String,
        val name: String,
        val notes: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val sha256: String? = null,
    )

    /** A dev build is a separate package, so a release APK can't update it. */
    fun isTestBuild(version: String = BuildConfig.VERSION_NAME) = version.endsWith("-dev")

    fun isNewer(latest: String, current: String = BuildConfig.VERSION_NAME): Boolean {
        if (isTestBuild(current)) return false

        // Core numbers, whether it is a final release, and the pre-release numbers. "+401" style metadata is dropped:
        // it only exists so beta 1-3, which read the digits at the end of a tag, see 4.1 and later as newer.
        fun parse(v: String): Triple<List<Int>, Boolean, List<Long>> {
            val body = v.trimStart('v', 'V').replace(Regex("""\+\d+"""), "")
            val cut = body.indexOfAny(charArrayOf('-', '_', '+'))
            val core = (if (cut < 0) body else body.take(cut)).split('.').mapNotNull { it.toIntOrNull() }
            if (cut < 0) return Triple(core, true, emptyList())
            return Triple(core, false, Regex("""\d+""").findAll(body.substring(cut + 1)).map { it.value.toLongOrNull() ?: 0L }.toList())
        }

        val (lCore, lRelease, lPre) = parse(latest)
        val (cCore, cRelease, cPre) = parse(current)
        for (i in 0 until maxOf(lCore.size, cCore.size)) {
            val lv = lCore.getOrElse(i) { 0 }
            val cv = cCore.getOrElse(i) { 0 }
            if (lv != cv) return lv > cv
        }
        if (lRelease != cRelease) return lRelease
        for (i in 0 until maxOf(lPre.size, cPre.size)) {
            val lv = lPre.getOrElse(i) { 0L }
            val cv = cPre.getOrElse(i) { 0L }
            if (lv != cv) return lv > cv
        }
        return false
    }

    internal fun isAllowedDownloadUrl(url: String): Boolean = url.startsWith(DOWNLOAD_PREFIX)

    private fun parseSha256Digest(digest: String): String? {
        val hex = digest.trim().removePrefix("sha256:").lowercase()
        return hex.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
    }

    private fun fileSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun parseRelease(jsonString: String, currentVersion: String = BuildConfig.VERSION_NAME): Release? = runCatching {
        val json = JSONObject(jsonString)
        val tag = json.optString("tag_name")
        if (!isNewer(tag, currentVersion)) return null
        val version = tag.trimStart('v', 'V').substringBefore('+')
        if (!SAFE_VERSION.matches(version)) return null

        val assets = json.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")
            if (name.endsWith(".apk", ignoreCase = true) && isAllowedDownloadUrl(url)) {
                return Release(
                    version = version,
                    name = json.optString("name", tag),
                    notes = json.optString("body"),
                    downloadUrl = url,
                    sizeBytes = asset.optLong("size", 0L),
                    sha256 = parseSha256Digest(asset.optString("digest")),
                )
            }
        }
        null
    }.getOrNull()

    suspend fun check(currentVersion: String = BuildConfig.VERSION_NAME): Release? = withContext(Dispatchers.IO) {
        val api = fetchFromApi(currentVersion)
        if (api.isSuccess) {
            lastCheckFailed = false
            return@withContext api.getOrNull()
        }
        Timber.w(api.exceptionOrNull(), "AppUpdater API check failed, trying the releases page")
        val page = fetchFromReleasesPage(currentVersion)
        lastCheckFailed = page.isFailure
        page.onFailure { Timber.w(it, "AppUpdater releases page check failed") }
        page.getOrNull()
    }

    private fun fetchFromApi(currentVersion: String): Result<Release?> = runCatching {
        val request = Request.Builder()
            .url(RELEASES_URL)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/vnd.github+json")
            .build()
        Net.http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}, rate limit left ${response.header("X-RateLimit-Remaining")}")
            parseRelease(response.body?.string() ?: error("Empty response"), currentVersion)
        }
    }

    private val noRedirectHttp by lazy { Net.http.newBuilder().followRedirects(false).followSslRedirects(false).build() }

    private fun fetchFromReleasesPage(currentVersion: String): Result<Release?> = runCatching {
        val request = Request.Builder().url(LATEST_PAGE_URL).header("User-Agent", USER_AGENT).build()
        val location = noRedirectHttp.newCall(request).execute().use { response ->
            if (!response.isRedirect) error("HTTP ${response.code}")
            response.header("Location")
        }
        val tag = tagFromLatestRedirect(location) ?: error("No tag in redirect: $location")
        if (!isNewer(tag, currentVersion)) return@runCatching null
        val version = tag.trimStart('v', 'V').substringBefore('+')
        if (!SAFE_VERSION.matches(version)) error("Unsafe tag version: $tag")
        Release(
            version = version,
            name = tag,
            notes = fetchReleaseNotes(tag),
            downloadUrl = "$DOWNLOAD_PREFIX$tag/${fallbackApkName(tag)}",
            sizeBytes = 0L,
        )
    }

    // release.yml publishes ForeverGo-<tag>.apk, so the releases-page fallback cannot use a fixed name.
    fun fallbackApkName(tag: String) = "ForeverGo-$tag.apk"

    fun tagFromLatestRedirect(location: String?): String? =
        location?.substringAfter("/releases/tag/", "")?.substringBefore('?')?.trimEnd('/')?.takeIf { it.isNotBlank() && '/' !in it }

    private fun fetchReleaseNotes(tag: String): String = runCatching {
        val request = Request.Builder()
            .url("https://raw.githubusercontent.com/$REPO/$tag/.github/release-notes.md")
            .header("User-Agent", USER_AGENT)
            .build()
        Net.http.newCall(request).execute().use { if (it.isSuccessful) it.body?.string().orEmpty() else "" }
    }.getOrDefault("")

    suspend fun download(
        context: Context,
        release: Release,
        onProgress: (Float) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        require(isAllowedDownloadUrl(release.downloadUrl)) { "Untrusted update URL: ${release.downloadUrl}" }
        require(SAFE_VERSION.matches(release.version)) { "Invalid update version: ${release.version}" }
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val dest = File(dir, "ForeverGo-${release.version}.apk")
        val expectedSha = release.sha256
        if (dest.exists() && dest.length() == release.sizeBytes && release.sizeBytes > 0) {
            if (expectedSha == null || fileSha256(dest) == expectedSha) {
                onProgress(1f)
                return@withContext dest
            }
            dest.delete()
        }
        Net.fetchFile(release.downloadUrl, dest, onProgress)
        if (expectedSha != null && fileSha256(dest) != expectedSha) {
            dest.delete()
            error("Update APK SHA-256 verification failed")
        }
        dest
    }

    fun canInstall(context: Context): Boolean = runCatching {
        context.packageManager.canRequestPackageInstalls()
    }.getOrElse {
        Timber.w(it, "canRequestPackageInstalls check failed")
        false
    }

    fun openInstallPermissionSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }.onFailure {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            }
        }
    }

    fun install(context: Context, apkFile: File) {
        if (!canInstall(context)) {
            openInstallPermissionSettings(context)
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
