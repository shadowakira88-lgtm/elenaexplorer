package com.elena.explorer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

/**
 * Another paired device (Shadow Kodi) sends a video here to play at the same time ("Cast").
 * The video is either a web address, a file on this phone, or a file on a paired device (streamed from there).
 */
object Cast {
    class Req(val from: String, val path: String, val name: String, var startMs: Long)

    var req by mutableStateOf<Req?>(null)

    /** Where to start the video the first time its player opens (the sender's position when it pressed Cast). */
    fun takeStart(path: String): Long {
        val r = req ?: return 0L
        if (r.path != path) return 0L
        val s = r.startMs
        r.startMs = 0L
        return s
    }

    fun play(ctx: Context, r: Req) {
        req = r
        val i = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        try {
            ctx.startActivity(i)
        } catch (e: Exception) {
        }
        // Android may refuse to open the app from the background: leave a notification to tap as well
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel("cast", "Cast", NotificationManager.IMPORTANCE_HIGH))
            val pi = PendingIntent.getActivity(ctx, 77, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = android.app.Notification.Builder(ctx, "cast")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Cast: ${r.name}")
                .setContentText("Tap to play on this device")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(77, n)
        } catch (e: Exception) {
        }
        AppLog.add("cast", "Cast received: ${r.name}")
    }
}

@Composable
fun CastViewer(r: Cast.Req) {
    val isUrl = r.path.startsWith("http://") || r.path.startsWith("https://")
    val src: FileSource = if (r.from.isEmpty() || isUrl) LocalSource else RemoteSource(r.from)
    val name = r.name.ifBlank { "video" }.let { if (Thumbs.kindOf(it) == 2) it else "$it.mp4" }
    val entries = remember(r.path) { listOf(FEntry(name, r.path, false, 0L, 0L)) }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            MediaViewer(src, entries, 0, true) { Cast.req = null }
        }
    }
}
