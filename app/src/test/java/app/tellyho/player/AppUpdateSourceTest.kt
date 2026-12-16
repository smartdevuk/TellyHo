package app.tellyho.player

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.FeatureInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@Suppress("DEPRECATION")
class AppUpdateSourceTest {
    private companion object {
        const val feed = "https://api.github.com/repositories/1234/releases"
        val endpoint = if (BuildConfig.IS_FIRE_TV) "$feed?per_page=10&page=1" else "$feed/latest"
        const val download = "$feed/assets/42"
    }

    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val manager = shadowOf(app.packageManager)
    private val publisher = Signature(byteArrayOf(1, 2, 3))

    private fun tv(version: Int) = PackageInfo().apply {
        packageName = app.packageName
        versionCode = version
        versionName = "0.$version.0"
        signatures = arrayOf(publisher)
        reqFeatures = if (BuildConfig.IS_FIRE_TV) arrayOf(FeatureInfo().apply { name = PackageManager.FEATURE_LEANBACK }) else emptyArray()
        if (Build.VERSION.SDK_INT >= 28) {
            signingInfo = Shadow.newInstanceOf(SigningInfo::class.java).also { shadowOf(it).setSignatures(arrayOf(publisher)) }
        }
        applicationInfo = ApplicationInfo().apply { packageName = app.packageName; minSdkVersion = 25 }
    }

    private fun apk(abi: String = Build.SUPPORTED_ABIS.first()): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("lib/$abi/libplayer.so"))
            zip.write(1)
        }
        return output.toByteArray()
    }

    private class Reply(
        val status: Int,
        val body: ByteArray = byteArrayOf(),
        val headers: Map<String, String> = emptyMap(),
        val endpoint: String = AppUpdateSourceTest.endpoint,
    ) : HttpURLConnection(URL(endpoint)) {
        var closed = false
        override fun connect() {}
        override fun usingProxy() = false
        override fun disconnect() { closed = true }
        override fun getResponseCode() = status
        override fun getInputStream() = body.inputStream()
        override fun getHeaderField(name: String) = headers[name]
        override fun getContentLengthLong() = headers["Content-Length"]?.toLong() ?: body.size.toLong()
    }

    private fun source(vararg replies: Reply): AppUpdateSource {
        val queued = replies.iterator()
        return AppUpdateSource(app, "1234") { url ->
            queued.next().also { assertEquals(it.endpoint, url.toString()) }
        }
    }

    private fun metadata(
        version: Int,
        bytes: ByteArray = apk(),
        headers: Map<String, String> = emptyMap(),
        tag: String = "v0.$version.0",
        name: String = if (BuildConfig.IS_FIRE_TV) "Telly-Ho-Fire-TV.apk" else "Telly-Ho.apk",
        state: String = "uploaded",
        size: Long = bytes.size.toLong(),
        draft: Boolean = false,
        prerelease: Boolean = false,
    ): Reply {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val body = """
            {"tag_name":"$tag","draft":$draft,"prerelease":$prerelease,"assets":[
                {"id":41,"name":"${if (BuildConfig.IS_FIRE_TV) "Telly-Ho.apk" else "Telly-Ho-Fire-TV.apk"}","state":"uploaded"},
                {"id":42,"name":"$name","state":"$state","size":$size,"digest":"sha256:$hash"}
            ]}
        """.trimIndent()
        return Reply(200, (if (BuildConfig.IS_FIRE_TV) "[$body]" else body).toByteArray(), headers)
    }

    private fun releases(vararg entries: Reply, page: Int = 1, headers: Map<String, String> = emptyMap()): Reply {
        val body = entries.joinToString(",", "[", "]") { it.body.decodeToString().removeSurrounding("[", "]") }
        return Reply(200, body.toByteArray(), headers, "$feed?per_page=10&page=$page")
    }

    private fun withApk(version: Int, bytes: ByteArray = apk()) =
        source(metadata(version, bytes), Reply(200, bytes, endpoint = download))

    private fun archive(info: PackageInfo) {
        manager.setPackageArchiveInfo(File(app.cacheDir, "app-download.apk").absolutePath, info)
        manager.setPackageArchiveInfo(File(app.cacheDir, "app-updates/release-${info.versionCode}.apk").absolutePath, info)
    }

    @Test fun unchangedReleaseUsesValidatorsAndAnEvictedUpdateDownloadsAgain() {
        manager.installPackage(tv(3))
        archive(tv(4))
        val modified = "Sat, 07 Nov 2026 08:30:00 GMT"
        val body = apk()
        val first = metadata(4, body, mapOf("ETag" to "\"v4\"", "Last-Modified" to modified))
        val unchanged = Reply(304)
        val restored = metadata(4, body)

        val release = requireNotNull(source(first, Reply(200, body, endpoint = download)).check())
        assertEquals("0.4.0", release.versionName)
        assertArrayEquals(body, release.apk.readBytes())
        assertEquals(release, source(unchanged).check())
        assertEquals("\"v4\"", unchanged.getRequestProperty("If-None-Match"))
        assertEquals(modified, unchanged.getRequestProperty("If-Modified-Since"))
        assertEquals("no-cache", unchanged.getRequestProperty("Cache-Control"))
        assertTrue(release.apk.delete())
        assertEquals(release, source(restored, Reply(200, body, endpoint = download)).check())
        assertNull(restored.getRequestProperty("If-None-Match"))
        assertNull(restored.getRequestProperty("If-Modified-Since"))
    }

    @Test fun expiredOrMatchingVersionsRevalidateWithoutDownloadingAnApk() {
        manager.installPackage(tv(10))
        for (version in listOf(9, 10)) {
            val unchanged = Reply(304)
            val updates = source(metadata(version, headers = mapOf("ETag" to "version-$version")), unchanged)

            assertNull(updates.check())
            assertNull(updates.check())
            assertEquals("version-$version", unchanged.getRequestProperty("If-None-Match"))
            assertNull(updates.cachedUpdate())
            assertTrue(File(app.cacheDir, "app-updates").listFiles().isNullOrEmpty())
        }
    }

    @Test fun checksTheLatestStableReleaseAndFollowsTheMatchingAssetRedirect() {
        manager.installPackage(tv(9))
        archive(tv(10))
        val body = apk()
        val release = metadata(10, body)
        val cdn = "https://release-assets.githubusercontent.com/asset/file?example=1"
        val redirect = Reply(302, headers = mapOf("Location" to cdn), endpoint = download)
        val binary = Reply(200, body, endpoint = cdn)

        val update = requireNotNull(source(release, redirect, binary).check())

        assertEquals(10L, update.versionCode)
        assertEquals("application/vnd.github+json", release.getRequestProperty("Accept"))
        assertEquals("application/octet-stream", redirect.getRequestProperty("Accept"))
        assertArrayEquals(body, update.apk.readBytes())
        assertTrue(release.closed && redirect.closed && binary.closed)
    }

    @Test fun invalidOrUnpublishedMetadataCannotTriggerAnApkDownload() {
        manager.installPackage(tv(3))
        val unrelated = listOf(
            metadata(4, draft = true), metadata(4, prerelease = true), metadata(4, tag = "nightly"),
            metadata(4, name = "Telly-Ho-Fire-TV.apk.sha256"), metadata(4, state = "open")
        )
        for (response in unrelated) {
            if (BuildConfig.IS_FIRE_TV) assertNull(source(response).check())
            else assertThrows(IOException::class.java) { source(response).check() }
            assertTrue(response.closed)
        }
        for (response in listOf(
            metadata(4, size = 150_000_000), Reply(200, "{}".toByteArray()),
            Reply(200, "bad".toByteArray()), Reply(304), Reply(429),
            Reply(200, ByteArray(524289), mapOf("Content-Length" to "-1")),
            Reply(200, headers = mapOf("Content-Length" to "524289")),
        )) {
            assertThrows(IOException::class.java) { source(response).check() }
            assertTrue(response.closed)
        }
        assertNull(source().cachedUpdate())
    }

    @Test @Config(sdk = [Config.OLDEST_SDK]) fun interruptedOrUntrustedDownloadsPreserveThePreviousVerifiedUpdate() {
        manager.installPackage(tv(3))
        archive(tv(4))
        val previous = requireNotNull(withApk(4).check())
        val partial = Reply(200, byteArrayOf(1), mapOf("Content-Length" to "-1"), download)
        assertThrows(IOException::class.java) { source(metadata(5), partial).check() }

        val untrusted = listOf(
            tv(5).apply { packageName = "other.app" }, tv(5).apply { signatures = emptyArray() },
            tv(5).apply { signatures = arrayOf(Signature(byteArrayOf(7))) },
            tv(5).apply {
                reqFeatures = if (BuildConfig.IS_FIRE_TV) emptyArray() else arrayOf(FeatureInfo().apply { name = PackageManager.FEATURE_LEANBACK })
            },
            tv(5).apply { applicationInfo!!.minSdkVersion = 30 },
            tv(5).apply { versionName = "0.6.0" },
            tv(5).apply { versionCode = 3 },
        )
        for (candidate in untrusted) {
            archive(candidate)
            assertThrows(IOException::class.java) { withApk(5).check() }
        }
        archive(tv(5))
        assertThrows(IOException::class.java) { withApk(5, apk("unsupported-abi")).check() }
        assertThrows(IOException::class.java) { withApk(5, "<html>".toByteArray()).check() }
        val large = Reply(200, headers = mapOf("Content-Length" to "2147483648"), endpoint = download)
        assertThrows(IOException::class.java) { source(metadata(5), large).check() }
        val actual = apk()
        val wrongHash = metadata(5, ByteArray(actual.size))
        val mismatch = assertThrows(IOException::class.java) { source(wrongHash, Reply(200, actual, endpoint = download)).check() }
        assertTrue(mismatch.message.orEmpty().contains("checksum"))
        assertEquals(previous, source().cachedUpdate())
        assertFalse(File(app.cacheDir, "app-download.apk").exists())
        assertTrue(partial.closed)
    }

    @Test fun insecureOrExternalRedirectsAreRejectedBeforeTheNextRequest() {
        manager.installPackage(tv(3))
        for (location in listOf("http://api.github.com/file", "https://example.invalid/other.apk",
                "https://api.github.com:8443/file", "https://user@api.github.com/file")) {
            val redirect = Reply(302, headers = mapOf("Location" to location), endpoint = download)
            assertThrows(IOException::class.java) { source(metadata(4), redirect).check() }
            assertTrue(redirect.closed)
        }
    }

    @Test fun manualChecksForceFreshMetadataAndReuseTheVerifiedAsset() {
        manager.installPackage(tv(3))
        archive(tv(4))
        val body = apk()
        val first = metadata(4, body, mapOf("ETag" to "four"))
        val staged = requireNotNull(source(first, Reply(200, body, endpoint = download)).check())
        val response = metadata(4, body)

        assertEquals(staged, source(response).check(forceRefresh = true))
        assertNull(response.getRequestProperty("If-None-Match"))
        assertEquals("no-cache", response.getRequestProperty("Cache-Control"))
    }

    @Test fun automaticAndManualChecksFindStableFireTvReleasesWhileMobileStaysOnLatest() {
        val body = apk()
        if (!BuildConfig.IS_FIRE_TV) {
            manager.installPackage(tv(26).apply { versionName = "0.11.0" })
            for (manual in listOf(false, true)) {
                assertNull(source(metadata(26, tag = "v0.11.0")).check(forceRefresh = manual))
            }
            archive(tv(31).apply { versionName = "7.8.0" })
            fun combinedRelease() = metadata(31, body, tag = "v7.8.0")
            val update = requireNotNull(source(combinedRelease(), Reply(200, body, endpoint = download)).check())
            assertEquals("7.8.0", update.versionName)
            assertEquals(31L, update.versionCode)
            assertFalse(update.preview)
            assertEquals(update, source(combinedRelease()).check(forceRefresh = true))
            manager.installPackage(tv(31).apply { versionName = "7.8.0" })
            assertNull(source(combinedRelease()).check())
            return
        }
        manager.installPackage(tv(30).apply { versionName = "0.11.4" })
        archive(tv(31).apply { versionName = "7.8.0" })
        app.getSharedPreferences("github-release-1234", Context.MODE_PRIVATE).edit()
            .putLong("versionCode", 30).putString("etag", "old-latest").commit()
        fun published() = releases(
            metadata(35, tag = "v8.0.0", name = "Telly-Ho.apk"),
            metadata(34, tag = "v7.9.0", draft = true),
            metadata(33, tag = "v7.8.2-firetv", prerelease = true),
            metadata(31, body, tag = "v7.8.0"),
            metadata(30, tag = "v0.11.4-firetv", prerelease = true),
            headers = mapOf("ETag" to "tv-list")
        )
        val first = published()
        val chosen = requireNotNull(source(first, Reply(200, body, endpoint = download)).check())
        assertEquals("7.8.0", chosen.versionName)
        assertEquals(31L, chosen.versionCode)
        assertFalse(chosen.preview)
        assertNull(first.getRequestProperty("If-None-Match"))
        assertEquals(chosen, source().cachedUpdate())
        val manual = published()
        if (!fireTvPreview) {
            assertEquals(chosen, source(manual).check(forceRefresh = true))
            assertNull(manual.getRequestProperty("If-None-Match"))
        }
    }

    @Test fun versionOrderBeatsUploadTimeAndStableWinsATieEvenOnTheNextPage() {
        manager.installPackage(tv(3))
        archive(tv(10))
        val body = apk()
        val stable = metadata(10, body)
        val binary = Reply(200, body, endpoint = download)
        val checks = if (BuildConfig.IS_FIRE_TV) {
            val first = releases(
                metadata(8), metadata(10, tag = "v0.10.0-firetv", prerelease = true),
                headers = mapOf("Link" to "<https://example.invalid/ignore>; rel=\"next\"", "ETag" to "first-page")
            )
            source(first, releases(stable, metadata(9), page = 2), binary)
        } else source(stable, binary)
        val chosen = requireNotNull(checks.check(forceRefresh = true))
        assertEquals(10L, chosen.versionCode)
        assertFalse(chosen.preview)
        if (BuildConfig.IS_FIRE_TV) {
            val refresh = metadata(10, body)
            assertEquals(chosen, source(refresh).check())
            assertNull(refresh.getRequestProperty("If-None-Match"))
        }
    }

    @Test fun aManuallyInstalledPreviewSkipsOlderOrUnrelatedReleasesWithoutDownloading() {
        manager.installPackage(tv(28).apply { versionName = "0.11.2" })
        val older = metadata(26, tag = "v0.11.0")
        val response = if (BuildConfig.IS_FIRE_TV) releases(
            metadata(27, tag = "v0.11.1-firetv", prerelease = true), older,
            metadata(28, tag = "v0.11.2-firetv", prerelease = true),
            metadata(29, tag = "v0.11.3-mobile", prerelease = true),
            metadata(29, tag = "0.11.3-firetv", prerelease = true),
            metadata(29, tag = "v0.11.3-firetv", prerelease = false),
            metadata(29, tag = "v0.11.3-firetv", prerelease = true, draft = true)
        ) else older
        assertNull(source(response).check(forceRefresh = true))
        assertTrue(response.closed)
    }

    @Test @Config(sdk = [Config.OLDEST_SDK]) fun manualChecksRequireMatchingReleaseVersionDigestAndPublisherAtInstall() {
        manager.installPackage(tv(3))
        val body = apk()
        fun manual(bytes: ByteArray = body): AppUpdateSource {
            val response = if (fireTvPreview) metadata(4, bytes, tag = "v0.4.0-firetv", prerelease = true)
                else metadata(4, bytes)
            return source(response, Reply(200, body, endpoint = download))
        }
        archive(tv(5))
        assertThrows(IOException::class.java) { manual().check(forceRefresh = true) }
        archive(tv(4).apply { signatures = emptyArray() })
        assertThrows(IOException::class.java) { manual().check(forceRefresh = true) }
        archive(tv(4))
        assertThrows(IOException::class.java) { manual(ByteArray(body.size)).check(forceRefresh = true) }
        val staged = requireNotNull(manual().check(forceRefresh = true))
        assertEquals(staged, source().cachedUpdate())
        staged.apk.appendBytes(byteArrayOf(1))
        assertNull(source().cachedUpdate())
    }

    @Test fun modernDevicesCheckAllCurrentSigningCertificates() {
        fun signed(version: Int, vararg certificates: Signature) = tv(version).apply {
            signingInfo = Shadow.newInstanceOf(SigningInfo::class.java).also {
                shadowOf(it).setSignatures(certificates.toList().toTypedArray())
            }
        }
        val second = Signature(byteArrayOf(4, 5))
        manager.installPackage(signed(3, publisher, second))
        archive(signed(4, publisher))
        assertThrows(IOException::class.java) { withApk(4).check() }

        archive(signed(4, second, publisher))
        assertEquals(4L, withApk(4).check()?.versionCode)
    }
}
