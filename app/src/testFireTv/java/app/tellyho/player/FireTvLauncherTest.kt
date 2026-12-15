package app.tellyho.player

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25, 28], qualifiers = "xhdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FireTvLauncherTest {
    @Test fun tvLauncherCanFindTellyHoAndLoadItsWidescreenBanner() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val manager = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER).setPackage(context.packageName)

        val activity = manager.queryIntentActivities(launcher, 0).single().activityInfo
        val banner = requireNotNull(context.getDrawable(activity.applicationInfo.banner))
        val icon = requireNotNull(context.getDrawable(activity.applicationInfo.icon))

        assertEquals(MainActivity::class.java.name, activity.name)
        assertTrue("Fire OS 6 requires a minimum SDK of 25 or below", activity.applicationInfo.minSdkVersion <= 25)
        assertEquals("Telly Ho!", activity.loadLabel(manager).toString())
        assertEquals(320, banner.intrinsicWidth)
        assertEquals(180, banner.intrinsicHeight)
        assertTrue(icon.intrinsicWidth > 0 && icon.intrinsicHeight > 0)
    }
}
