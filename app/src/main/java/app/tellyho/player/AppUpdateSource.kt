package app.tellyho.player

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile

internal data class AppUpdate(val versionCode: Long, val versionName: String, val apk: File)

private data class GitHubApk(val version: String, val id: Long, val size: Long, val digest: String)

@Suppress("DEPRECATION")
internal class AppUpdateSource(
    context: Context,
    private val repositoryId: String = BuildConfig.UPDATE_REPOSITORY_ID,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("github-release-$repositoryId", Context.MODE_PRIVATE)
    private val releases = File(app.cacheDir, "app-updates")
    private val releasesUrl = "https://api.github.com/repositories/$repositoryId/releases"
    private val apkName = if (BuildConfig.IS_FIRE_TV) "Telly-Ho-Fire-TV.apk" else "Telly-Ho.apk"
    private val signatureFlags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    fun cachedUpdate(): AppUpdate? = synchronized(fileLock) {
        val installed = installedPackage()
        val version = preferences.getLong("versionCode", 0)
        if (version > PackageInfoCompat.getLongVersionCode(installed)) readCached(version, installed)
        else {
            removeOldFiles(keep = null)
            null
        }
    }

    fun check(forceRefresh: Boolean = false): AppUpdate? = synchronized(fileLock) {
        if (repositoryId.toLongOrNull()?.let { it > 0 } != true) throw IOException("GitHub updates are unavailable for this build.")
        val installed = installedPackage()
        val installedVersion = PackageInfoCompat.getLongVersionCode(installed)
        val knownVersion = preferences.getLong("versionCode", 0)
        val cached = if (knownVersion > installedVersion) readCached(knownVersion, installed) else null
        // A validator for a newer release is usable only while we still have its verified file.
        val canRevalidate = !forceRefresh && (knownVersion == installedVersion || cached != null)
        val etag = if (canRevalidate) preferences.getString("etag", null) else null
        val modified = if (canRevalidate) preferences.getString("modified", null) else null
        val response = request(URL("$releasesUrl/latest"), etag = etag, modified = modified)
        try {
            when (val status = response.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    if (etag == null && modified == null) throw IOException("GitHub did not send release details.")
                    cached
                }
                HttpURLConnection.HTTP_OK -> {
                    val asset = latestApk(response, installed.versionName.orEmpty())
                    val available = when {
                        asset == null -> null
                        cached?.versionName == asset.version && preferences.getLong("assetId", 0) == asset.id -> cached
                        else -> download(asset, installed)
                    }
                    preferences.edit().putLong("versionCode", available?.versionCode ?: installedVersion)
                        .putLong("assetId", asset?.id ?: 0L)
                        .putString("etag", response.getHeaderField("ETag"))
                        .putString("modified", response.getHeaderField("Last-Modified")).apply()
                    removeOldFiles(available?.apk)
                    available
                }
                403, 429 -> throw IOException("GitHub is limiting update checks. Try again later.")
                else -> throw IOException("GitHub returned HTTP $status.")
            }
        } finally {
            response.disconnect()
        }
    }

    private fun latestApk(response: HttpURLConnection, installedVersion: String): GitHubApk? {
        if (response.contentLengthLong > maxMetadataBytes) throw IOException("The GitHub release details are too large.")
        val bytes = ByteArrayOutputStream()
        response.inputStream.use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (bytes.size() + count > maxMetadataBytes) throw IOException("The GitHub release details are too large.")
                bytes.write(buffer, 0, count)
            }
        }
        val release = try {
            JSONObject(bytes.toString("UTF-8"))
        } catch (_: JSONException) {
            throw IOException("GitHub did not send valid release details.")
        }
        if (release.optBoolean("draft", true) || release.optBoolean("prerelease", true)) {
            throw IOException("GitHub did not return a stable release.")
        }
        val version = release.optString("tag_name").removePrefix("v")
        val latest = versionParts(version)
        val current = versionParts(installedVersion)
        val difference = latest.indices.firstOrNull { latest[it] != current[it] } ?: return null
        if (latest[difference] < current[difference]) return null

        val assets = release.optJSONArray("assets") ?: throw IOException("GitHub did not list any downloads.")
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            if (asset.optString("name") != apkName || asset.optString("state") != "uploaded") continue
            val id = asset.optLong("id")
            val size = asset.optLong("size")
            val digest = asset.optString("digest")
            if (id <= 0 || size !in 1..maxApkBytes || !digest.matches(Regex("sha256:[a-f0-9]{64}"))) {
                throw IOException("GitHub returned invalid download details.")
            }
            return GitHubApk(version, id, size, digest)
        }
        throw IOException("The latest GitHub release has no download for this edition yet.")
    }

    private fun versionParts(version: String): List<Int> {
        if (!version.matches(Regex("[0-9]{1,9}([.][0-9]{1,9}){2}"))) throw IOException("Unexpected app version format.")
        return version.split('.').map { it.toInt() }
    }

    private fun download(asset: GitHubApk, installed: PackageInfo): AppUpdate {
        val response = request(URL("$releasesUrl/assets/${asset.id}"), binary = true)
        try {
            if (response.responseCode != HttpURLConnection.HTTP_OK) throw IOException("GitHub download returned HTTP ${response.responseCode}.")
            return stage(response, installed, asset)
        } finally {
            response.disconnect()
        }
    }

    private fun request(endpoint: URL, binary: Boolean = false, etag: String? = null, modified: String? = null): HttpURLConnection {
        var url = endpoint
        repeat(6) {
            if (url.protocol != "https" || url.userInfo != null || url.port !in setOf(-1, 443) ||
                !(url.host == "api.github.com" || binary && url.host in assetHosts)) {
                throw IOException("The update redirected outside GitHub.")
            }
            val connection = openConnection(url)
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 20_000
                connection.useCaches = false
                connection.setRequestProperty("User-Agent", "TellyHo/${BuildConfig.VERSION_NAME}")
                connection.setRequestProperty("Accept", if (binary) "application/octet-stream" else "application/vnd.github+json")
                connection.setRequestProperty("Cache-Control", "no-cache")
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (etag != null) connection.setRequestProperty("If-None-Match", etag)
                if (modified != null) connection.setRequestProperty("If-Modified-Since", modified)
                when (connection.responseCode) {
                    301, 302, 303, 307, 308 -> {
                        val location = connection.getHeaderField("Location") ?: throw IOException("The update site returned an incomplete redirect.")
                        url = URL(url, location)
                    }
                    else -> return connection
                }
            } catch (e: Exception) {
                connection.disconnect()
                throw e
            }
            connection.disconnect()
        }
        throw IOException("The update site redirected too many times.")
    }

    private fun stage(response: HttpURLConnection, installed: PackageInfo, asset: GitHubApk): AppUpdate {
        val temporary = File(app.cacheDir, "app-download.apk")
        try {
            val length = response.contentLengthLong
            if (length >= 0 && length != asset.size) throw IOException("The update size differs from the GitHub release.")
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            response.inputStream.use { input ->
                temporary.outputStream().buffered().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Update check cancelled.")
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > asset.size) throw IOException("The update download is too large.")
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
            if (total != asset.size) throw IOException("The update download was incomplete.")
            if ("sha256:" + digest.digest().joinToString("") { "%02x".format(it) } != asset.digest) {
                throw IOException("The download failed the GitHub checksum check.")
            }
            val release = inspect(temporary, installed)
            if (release.versionName != asset.version || release.versionCode <= PackageInfoCompat.getLongVersionCode(installed)) {
                throw IOException("The APK version does not match a newer GitHub release.")
            }
            val destination = fileFor(release.versionCode)
            if (!releases.isDirectory && !releases.mkdirs()) throw IOException("Could not create storage for the update.")
            if (!temporary.renameTo(destination)) throw IOException("Could not save the update.")
            return release.copy(apk = destination)
        } finally {
            temporary.delete()
        }
    }

    private fun installedPackage(): PackageInfo = app.packageManager.getPackageInfo(app.packageName, signatureFlags)

    private fun readCached(version: Long, installed: PackageInfo): AppUpdate? {
        val apk = fileFor(version)
        if (!apk.isFile) return null
        return try {
            inspect(apk, installed).takeIf { it.versionCode == version }
        } catch (_: IOException) {
            null
        }
    }

    private fun inspect(apk: File, installed: PackageInfo): AppUpdate {
        val candidate = app.packageManager.getPackageArchiveInfo(apk.absolutePath, signatureFlags or PackageManager.GET_CONFIGURATIONS)
            ?: throw IOException("The update site did not provide a valid signed APK for this device.")
        val isTv = candidate.reqFeatures.orEmpty().any { it.name == PackageManager.FEATURE_LEANBACK }
        if (candidate.packageName != installed.packageName || isTv != BuildConfig.IS_FIRE_TV) {
            throw IOException("The downloaded APK is for a different app or edition.")
        }
        val installedSigners = signers(installed)
        if (installedSigners.isEmpty() || signers(candidate) != installedSigners) {
            throw IOException("The APK was not signed by the publisher of this installation.")
        }
        val minimumSdk = candidate.applicationInfo?.minSdkVersion ?: throw IOException("The APK has no application details.")
        if (minimumSdk > Build.VERSION.SDK_INT) throw IOException("This release requires a newer system version.")
        ZipFile(apk).use { zip ->
            val nativeAbis = zip.entries().asSequence().map { it.name }
                .filter { it.startsWith("lib/") && it.endsWith(".so") }.map { it.substringAfter('/').substringBefore('/') }.toSet()
            if (nativeAbis.isNotEmpty() && Build.SUPPORTED_ABIS.none { it in nativeAbis }) {
                throw IOException("This release is for a different device architecture.")
            }
        }
        val code = PackageInfoCompat.getLongVersionCode(candidate)
        return AppUpdate(code, candidate.versionName?.takeIf { it.isNotBlank() } ?: code.toString(), apk)
    }

    private fun signers(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) {
        info.signingInfo?.apkContentsSigners.orEmpty().toSet()
    } else info.signatures.orEmpty().toSet()

    private fun fileFor(version: Long) = File(releases, "release-$version.apk")

    private fun removeOldFiles(keep: File?) {
        releases.listFiles()?.filter { it != keep && it.name.startsWith("release-") && it.extension == "apk" }?.forEach { it.delete() }
    }

    private companion object {
        val fileLock = Any()
        val assetHosts = setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")
        const val maxMetadataBytes = 512 * 1024
        const val maxApkBytes = 128L * 1024 * 1024
    }
}
