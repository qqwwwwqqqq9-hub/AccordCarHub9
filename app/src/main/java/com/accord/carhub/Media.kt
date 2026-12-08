package com.accord.carhub

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Base64
import android.view.KeyEvent
import androidx.core.app.NotificationManagerCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/** خدمة فارغة، وجودها مع إذن «الوصول للإشعارات» يسمح بقراءة والتحكم بمشغل الموسيقى */
class MediaListener : NotificationListenerService()

object Media {
    fun access(ctx: Context): Boolean =
        try { NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName) } catch (e: Exception) { false }

    fun controller(ctx: Context): MediaController? {
        return try {
            val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val list = msm.getActiveSessions(ComponentName(ctx, MediaListener::class.java))
            list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
        } catch (e: Exception) { null }
    }

    fun info(ctx: Context): JSONObject {
        val o = JSONObject()
        val c = controller(ctx)
        if (c == null) return o.put("has", false)
        val md = c.metadata
        val ps = c.playbackState
        var pos = ps?.position ?: 0L
        if (ps != null && ps.state == PlaybackState.STATE_PLAYING) {
            pos += ((SystemClock.elapsedRealtime() - ps.lastPositionUpdateTime) * ps.playbackSpeed).toLong()
        }
        val app = try {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(c.packageName, 0)).toString()
        } catch (e: Exception) { "" }
        o.put("has", md != null)
        o.put("title", md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "")
        o.put("artist", md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "")
        o.put("app", app)
        o.put("playing", ps?.state == PlaybackState.STATE_PLAYING)
        o.put("pos", pos / 1000)
        o.put("dur", (md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L) / 1000)
        return o
    }

    fun art(ctx: Context): String {
        return try {
            val md = controller(ctx)?.metadata ?: return ""
            val bmp: Bitmap = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART) ?: return ""
            val small = Bitmap.createScaledBitmap(bmp, 240, 240, true)
            val bo = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 72, bo)
            Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) { "" }
    }

    fun cmd(ctx: Context, c: String) {
        val ctl = controller(ctx)
        if (ctl != null) {
            val t = ctl.transportControls
            when (c) {
                "toggle" -> if (ctl.playbackState?.state == PlaybackState.STATE_PLAYING) t.pause() else t.play()
                "next" -> t.skipToNext()
                "prev" -> t.skipToPrevious()
            }
            return
        }
        val code = when (c) {
            "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            else -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }
}
