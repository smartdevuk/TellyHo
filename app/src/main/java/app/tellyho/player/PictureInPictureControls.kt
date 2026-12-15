package app.tellyho.player

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Rational
import androidx.annotation.RequiresApi
import androidx.compose.ui.unit.IntRect

internal object PictureInPictureControls {
    const val Action = "app.tellyho.player.PIP_PLAYBACK"
    const val Playing = "playing"
}

@RequiresApi(Build.VERSION_CODES.O)
internal fun Activity.configurePlayerPictureInPicture(state: PlaybackState, bounds: IntRect, enter: Boolean = false) {
    val params = buildPictureInPictureParams(state, bounds, pictureInPictureActions(this, state))
    if (enter) enterPictureInPictureMode(params) else setPictureInPictureParams(params)
}

@RequiresApi(Build.VERSION_CODES.O)
internal fun buildPictureInPictureParams(playback: PlaybackState, bounds: IntRect, actions: List<RemoteAction> = emptyList()): PictureInPictureParams {
    val builder = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).setActions(actions)
    if (bounds.width > 0 && bounds.height > 0) builder.setSourceRectHint(Rect(bounds.left, bounds.top, bounds.right, bounds.bottom))
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setAutoEnterEnabled(playback.canEnterPictureInPicture).setSeamlessResizeEnabled(true)
    return builder.build()
}

@RequiresApi(Build.VERSION_CODES.O)
internal fun pictureInPictureActions(context: Context, state: PlaybackState): List<RemoteAction> {
    if (state.playing == null || state.error.isNotBlank()) return emptyList()
    val shouldPlay = !state.playWhenReady
    val label = if (shouldPlay) "Play" else "Pause"
    val icon = if (shouldPlay) R.drawable.ic_pip_play else R.drawable.ic_pip_pause
    val intent = Intent(PictureInPictureControls.Action).setPackage(context.packageName).putExtra(PictureInPictureControls.Playing, shouldPlay)
    val operation = PendingIntent.getBroadcast(context, if (shouldPlay) 1 else 2, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    return listOf(RemoteAction(Icon.createWithResource(context, icon), label, label, operation))
}
