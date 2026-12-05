package com.elena.explorer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/** Short messages are drawn inside the app (so they also show inside the VR view). */
object Toasts {
    val msg = MutableStateFlow<String?>(null)
    private var job: Job? = null

    fun show(m: String) {
        msg.value = m
        job?.cancel()
        job = appScope.launch {
            delay(2500)
            msg.value = null
        }
    }
}

fun toast(msg: String) {
    appScope.launch { Toasts.show(msg) }
}

fun fmtSize(b: Long): String {
    if (b < 1024) return "$b B"
    val u = arrayOf("KB", "MB", "GB", "TB")
    var v = b.toDouble()
    var i = -1
    while (v >= 1024 && i < u.lastIndex) {
        v /= 1024
        i++
    }
    return String.format(Locale.US, if (v >= 100) "%.0f %s" else "%.1f %s", v, u[i])
}

fun fmtDate(ms: Long): String =
    if (ms <= 0) "" else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

fun joinPath(dir: String, name: String): String =
    if (dir.endsWith("/")) dir + name else "$dir/$name"

fun parentOf(p: String): String? {
    val t = p.trimEnd('/')
    val i = t.lastIndexOf('/')
    return if (i <= 0) null else t.substring(0, i)
}

fun nameOf(p: String): String = p.trimEnd('/').substringAfterLast('/')

fun hex(b: ByteArray): String {
    val sb = StringBuilder(b.size * 2)
    for (x in b) sb.append(String.format("%02x", x.toInt() and 0xff))
    return sb.toString()
}

fun sha256Hex(b: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(b))

fun uniqueName(dst: FileSource, dir: String, name: String): String {
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var i = 1
    while (true) {
        val cand = joinPath(dir, "$base ($i)$ext")
        if (dst.stat(cand) == null) return cand
        i++
    }
}
