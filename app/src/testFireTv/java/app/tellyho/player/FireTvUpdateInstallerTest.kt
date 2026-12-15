package app.tellyho.player

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)
class FireTvUpdateInstallerTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before fun attachProviderToThisAppInstance() {
        // Robolectric creates a new private cache directory for each test in the same process.
        requireNotNull(app.contentResolver.acquireContentProviderClient("${app.packageName}.updates")).close()
    }

    private fun stagedUpdate(): File {
        val folder = File(app.cacheDir, "app-updates").apply { mkdirs() }
        return File(folder, "release-22.apk").apply { writeText("verified fixture") }
    }

    private fun withoutSystemScreen() = object : ContextWrapper(app) {
        override fun startActivity(intent: Intent) { throw ActivityNotFoundException() }
    }

    @Test fun fireOs6HandsAReadOnlyContentUriToTheSystemInstaller() {
        val apk = stagedUpdate()

        assertEquals(InstallUpdateResult.InstallerOpened, launchAppUpdate(app, apk))

        val intent = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("application/vnd.android.package-archive", intent.type)
        val uri = requireNotNull(intent.data)
        assertEquals("content", uri.scheme)
        assertEquals("${app.packageName}.updates", uri.authority)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertArrayEquals(apk.readBytes(), app.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
    }

    @Test @Config(sdk = [28]) fun fireOs7OpensPermissionSettingsAndHandsOffAfterTheUserGrantsAccess() {
        val manager = shadowOf(app.packageManager)
        val apk = stagedUpdate()
        manager.setCanRequestPackageInstalls(false)

        assertEquals(InstallUpdateResult.PermissionSettingsOpened, launchAppUpdate(app, apk))
        val settings = shadowOf(app).nextStartedActivity
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, settings.action)
        assertEquals("package:${app.packageName}", settings.dataString)

        manager.setCanRequestPackageInstalls(true)
        assertEquals(InstallUpdateResult.InstallerOpened, launchAppUpdate(app, apk))
        assertEquals(Intent.ACTION_VIEW, shadowOf(app).nextStartedActivity.action)
    }

    @Test fun otherCachedFilesCannotBeSharedWithTheInstaller() {
        val otherFile = File(app.cacheDir, "other.apk").apply { writeText("private") }

        assertTrue(launchAppUpdate(app, otherFile) is InstallUpdateResult.Failed)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun aMissingSystemInstallerReturnsAnActionableFailure() {
        val result = launchAppUpdate(withoutSystemScreen(), stagedUpdate()) as InstallUpdateResult.Failed

        assertTrue(result.message.contains("package installer"))
    }

    @Test @Config(sdk = [28]) fun aStickWithoutThePermissionShortcutShowsTheManualSettingsPath() {
        shadowOf(app.packageManager).setCanRequestPackageInstalls(false)

        val result = launchAppUpdate(withoutSystemScreen(), stagedUpdate()) as InstallUpdateResult.Failed

        assertTrue(result.message.contains("Developer options → Install unknown apps"))
    }
}
