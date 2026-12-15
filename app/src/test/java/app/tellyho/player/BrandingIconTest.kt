package app.tellyho.player

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BrandingIconTest {
    @Test fun mobileCanHandOnlyACachedUpdateToTheSystemInstaller() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        requireNotNull(app.contentResolver.acquireContentProviderClient("${app.packageName}.updates")).close()
        val file = File(app.cacheDir, "app-updates/release-30.apk")
        file.parentFile!!.mkdirs()
        file.writeText("APK fixture")
        assertEquals(InstallUpdateResult.InstallerOpened, launchAppUpdate(app, file))
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertEquals("${app.packageName}.updates", intent.data!!.authority)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        val other = File(app.cacheDir, "private.apk").apply { writeText("other") }
        assertTrue(launchAppUpdate(app, other) is InstallUpdateResult.Failed)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun theInstalledAppUsesTheTellyHoNameAndAdaptiveLauncherIcon() {
        val context = ApplicationProvider.getApplicationContext<Application>()

        val info = context.packageManager.getApplicationInfo(context.packageName, 0)
        val icon = context.getDrawable(R.mipmap.ic_launcher)

        assertEquals("Telly Ho!", info.loadLabel(context.packageManager).toString())
        assertEquals("app.tellyho.player", info.packageName)
        assertTrue(icon is AdaptiveIconDrawable)
        assertNotNull((icon as AdaptiveIconDrawable).foreground)
        assertNotNull(icon.background)
        if (Build.VERSION.SDK_INT >= 33) assertNotNull(icon.monochrome)
        val file = File("build/previews/telly-ho-launcher.png"); file.parentFile?.mkdirs()
        val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, 256, 256); icon.draw(Canvas(bitmap))
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
    }
}
