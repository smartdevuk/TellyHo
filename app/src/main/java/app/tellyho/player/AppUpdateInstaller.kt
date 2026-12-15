package app.tellyho.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

class AppUpdateProvider : FileProvider()

internal sealed interface InstallUpdateResult {
    data object InstallerOpened : InstallUpdateResult
    data object PermissionSettingsOpened : InstallUpdateResult
    data class Failed(val message: String) : InstallUpdateResult
}

internal fun launchAppUpdate(context: Context, apk: File): InstallUpdateResult {
    if (!apk.isFile) {
        return InstallUpdateResult.Failed("The downloaded update is unavailable. Check for updates again.")
    }
    val uri = try {
        FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
    } catch (_: IllegalArgumentException) {
        return InstallUpdateResult.Failed("The downloaded update cannot be opened. Check for updates again.")
    }
    fun open(intent: Intent): Boolean = launchSystemScreen {
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
        val permission = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", context.packageName, null))
        if (open(permission)) return InstallUpdateResult.PermissionSettingsOpened
        if (!BuildConfig.IS_FIRE_TV) return InstallUpdateResult.Failed("Allow Telly Ho! under Settings → Apps → Install unknown apps, then choose Install update again.")
        return InstallUpdateResult.Failed("On Fire TV, open My Fire TV → Developer options → Install unknown apps. Allow Telly Ho!, then return and select Install update.")
    }
    val install = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return if (open(install)) InstallUpdateResult.InstallerOpened
    else InstallUpdateResult.Failed("Could not open the package installer. Check installation permissions and try again.")
}
