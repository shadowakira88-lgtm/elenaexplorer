package com.elena.explorer

import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A small text log of transfers and connection problems, so a failure can be shared and looked at. */
object AppLog {
    private const val MAX = 256 * 1024
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private fun file(): File = File(App.instance.filesDir, "shadow-explorer-log.txt")

    @Synchronized
    fun add(tag: String, msg: String, ex: Throwable? = null) {
        try {
            val f = file()
            if (f.length() > MAX) {
                val keep = f.readText().takeLast(MAX / 2)
                f.writeText(keep.substringAfter('\n', keep))
            }
            val sb = StringBuilder()
            sb.append(fmt.format(Date())).append(" [").append(tag).append("] ").append(msg).append('\n')
            var t = ex
            var depth = 0
            while (t != null && depth < 3) {
                sb.append("    ").append(if (depth == 0) "" else "caused by ").append(t.javaClass.name).append(": ").append(t.message).append('\n')
                t.stackTrace.take(if (depth == 0) 8 else 3).forEach { sb.append("      at ").append(it).append('\n') }
                t = t.cause
                depth++
            }
            f.appendText(sb.toString())
        } catch (_: Exception) {
        }
    }

    private fun header(): String {
        val peers = try {
            Prefs.peers.value.joinToString { it.name }
        } catch (e: Exception) {
            "?"
        }
        return "Shadow Explorer log\n" +
            "App: " + (try {
                App.instance.packageManager.getPackageInfo(App.instance.packageName, 0).versionName
            } catch (e: Exception) {
                "?"
            }) + "\n" +
            "This phone: " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")\n" +
            "Device name: " + Prefs.deviceName + "\n" +
            "Paired devices: " + peers + "\n" +
            "Server running: " + ServerState.running.value + ", addresses: " + ServerState.addresses().joinToString() + "\n" +
            "Time now: " + fmt.format(Date()) + "\n\n"
    }

    /** Opens the share sheet with the log (newest 120 KB) as a text file. */
    fun share(ctx: Context) {
        try {
            val f = file()
            val body = if (f.exists()) f.readText().takeLast(120 * 1024) else "(the log is empty)\n"
            val out = File(ctx.cacheDir, "share")
            out.mkdirs()
            val t = File(out, "shadow-explorer-log.txt")
            t.writeText(header() + body)
            shareLocalFile(ctx, t, "text/plain")
        } catch (e: Exception) {
            toast("Cannot share the log: " + (e.message ?: e.toString()))
        }
    }
}
