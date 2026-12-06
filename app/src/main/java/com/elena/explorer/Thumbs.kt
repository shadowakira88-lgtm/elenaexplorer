package com.elena.explorer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayOutputStream
import java.io.File

/** Small preview pictures for images and videos (made on the phone that owns the file). */
object Thumbs {
    const val SIZE = 128
    private val IMG = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic")
    private val VID = setOf("mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v", "ts", "mts", "m2ts", "flv", "wmv", "mpg", "mpeg", "ogv", "3g2")
    private val cache = LruCache<String, ImageBitmap>(300)
    private val missing = HashSet<String>()
    private val gate = Semaphore(3)

    fun kindOf(name: String): Int {
        val x = name.substringAfterLast('.', "").lowercase()
        return if (x in IMG) 1 else if (x in VID) 2 else 0
    }

    /** JPEG bytes for the file, or null if no preview can be made. */
    fun make(f: File): ByteArray? {
        val k = kindOf(f.name)
        if (k == 0 || !f.isFile) return null
        var bmp: Bitmap? = null
        try {
            if (k == 1) {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.path, o)
                if (o.outWidth <= 0) return null
                var s = 1
                while (o.outWidth / (s * 2) >= SIZE && o.outHeight / (s * 2) >= SIZE) s *= 2
                val o2 = BitmapFactory.Options().apply { inSampleSize = s }
                var b = BitmapFactory.decodeFile(f.path, o2) ?: return null
                val rot = try {
                    when (ExifInterface(f.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                        6 -> 90f
                        3 -> 180f
                        8 -> 270f
                        else -> 0f
                    }
                } catch (e: Exception) {
                    0f
                }
                if (rot != 0f) b = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rot) }, true)
                bmp = b
            } else {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(f.path)
                    bmp = r.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: r.getFrameAtTime(0L)
                } finally {
                    try {
                        r.release()
                    } catch (e: Exception) {
                    }
                }
            }
            val b = bmp ?: return null
            val sc = SIZE.toFloat() / maxOf(b.width, b.height)
            val out = if (sc < 1f) Bitmap.createScaledBitmap(b, maxOf(1, (b.width * sc).toInt()), maxOf(1, (b.height * sc).toInt()), true) else b
            val bo = ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, 75, bo)
            return bo.toByteArray()
        } catch (e: Throwable) {
            return null
        }
    }

    /** Cached preview for an entry (loads on a background thread). */
    suspend fun load(src: FileSource, e: FEntry): ImageBitmap? {
        if (e.dir || kindOf(e.name) == 0) return null
        val key = src.id + "|" + e.path + "|" + e.mtime
        cache.get(key)?.let { return it }
        synchronized(missing) { if (key in missing) return null }
        return gate.withPermit {
            cache.get(key)?.let { return@withPermit it }
            val bytes = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { src.thumb(e.path) }
            } catch (ex: kotlinx.coroutines.CancellationException) {
                throw ex
            } catch (ex: Exception) {
                null
            }
            val bm = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
            if (bm != null) cache.put(key, bm) else synchronized(missing) { missing.add(key) }
            bm
        }
    }
}
