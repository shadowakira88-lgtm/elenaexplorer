package com.elena.explorer

import java.io.File
import java.io.RandomAccessFile

/**
 * Reads the text subtitle tracks (SRT / ASS) embedded in an .mkv file and writes each one as an .srt,
 * so they can be shown by our own subtitle renderer: needed with the VLC engine (and in VR), where the
 * embedded subtitles are not drawn. Picture subtitles (PGS / VobSub) can't be converted to text.
 */
object MkvSubs {
    class Track(val num: Long, val codec: String, val lang: String, val name: String, val isDefault: Boolean = false) {
        val cues = ArrayList<Triple<Long, Long, String>>()
    }

    private class R(f: File) {
        val raf = RandomAccessFile(f, "r")
        val len = raf.length()
        private val buf = ByteArray(4096)
        private var bufStart = 0L
        private var bufLen = 0
        var pos = 0L

        fun byte(): Int {
            if (pos < bufStart || pos >= bufStart + bufLen) {
                raf.seek(pos)
                bufStart = pos
                bufLen = raf.read(buf).coerceAtLeast(0)
                if (bufLen == 0) throw java.io.EOFException()
            }
            val b = buf[(pos - bufStart).toInt()].toInt() and 0xff
            pos++
            return b
        }

        fun bytes(n: Int): ByteArray {
            val out = ByteArray(n)
            for (i in 0 until n) out[i] = byte().toByte()
            return out
        }

        fun close() = raf.close()
    }

    private fun vint(r: R, keepMarker: Boolean): Long {
        val first = r.byte()
        var mask = 0x80
        var len = 1
        while (len <= 8 && first and mask == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 8) return -1
        var v = (if (keepMarker) first else first and (mask - 1)).toLong()
        var allOnes = (first and (mask - 1)) == mask - 1
        for (i in 1 until len) {
            val b = r.byte()
            if (b != 0xff) allOnes = false
            v = (v shl 8) or b.toLong()
        }
        return if (!keepMarker && allOnes) Long.MAX_VALUE else v
    }

    private fun uint(r: R, size: Long): Long {
        var v = 0L
        for (i in 0 until size) v = (v shl 8) or r.byte().toLong()
        return v
    }

    private fun str(r: R, size: Long): String = String(r.bytes(size.toInt()), Charsets.UTF_8).trimEnd('\u0000')

    private const val SEGMENT = 0x18538067L
    private const val INFO = 0x1549A966L
    private const val SCALE = 0x2AD7B1L
    private const val TRACKS = 0x1654AE6BL
    private const val ENTRY = 0xAEL
    private const val CLUSTER = 0x1F43B675L
    private const val TIMECODE = 0xE7L
    private const val SIMPLE = 0xA3L
    private const val GROUP = 0xA0L
    private const val BLOCK = 0xA1L
    private const val DURATION = 0x9BL

    fun extract(f: File, cancelled: () -> Boolean = { false }): List<Track> {
        val r = R(f)
        val tracks = HashMap<Long, Track>()
        var scale = 1_000_000L
        try {
            fun walk(end: Long, clusterTime: LongArray) {
                while (r.pos < end && r.pos < r.len) {
                    if (cancelled()) return
                    val id = vint(r, true)
                    val size = vint(r, false)
                    if (id < 0 || size < 0) return
                    val start = r.pos
                    val stop = if (size == Long.MAX_VALUE) end else start + size
                    when (id) {
                        SEGMENT, INFO, TRACKS -> walk(stop, clusterTime)
                        CLUSTER -> {
                            // a cluster may start before the tracks are known only in broken files
                            if (tracks.isEmpty()) {
                                r.pos = stop
                                continue
                            }
                            val ct = longArrayOf(0)
                            walk(stop, ct)
                        }
                        SCALE -> scale = uint(r, size)
                        TIMECODE -> clusterTime[0] = uint(r, size)
                        ENTRY -> readEntry(r, stop)?.let { tracks[it.num] = it }
                        SIMPLE -> readBlock(r, stop, clusterTime[0], -1, tracks, scale)
                        GROUP -> {
                            var dur = -1L
                            var blockAt = -1L
                            var blockEnd = -1L
                            while (r.pos < stop) {
                                val cid = vint(r, true)
                                val cs = vint(r, false)
                                val cst = r.pos
                                if (cid == BLOCK) {
                                    blockAt = cst
                                    blockEnd = cst + cs
                                } else if (cid == DURATION) dur = uint(r, cs)
                                r.pos = cst + cs
                            }
                            if (blockAt >= 0) {
                                r.pos = blockAt
                                readBlock(r, blockEnd, clusterTime[0], dur, tracks, scale)
                            }
                        }
                        else -> {}
                    }
                    if (size == Long.MAX_VALUE && (id == SEGMENT || id == CLUSTER)) return
                    r.pos = stop
                }
            }
            walk(r.len, longArrayOf(0))
        } catch (e: Exception) {
        } finally {
            r.close()
        }
        return tracks.values.filter { it.cues.isNotEmpty() }.sortedBy { it.num }
    }

    private fun readEntry(r: R, end: Long): Track? {
        var num = 0L
        var type = 0L
        var codec = ""
        var lang = "und"
        var bcp = ""
        var name = ""
        var def = true
        while (r.pos < end) {
            val id = vint(r, true)
            val size = vint(r, false)
            val st = r.pos
            when (id) {
                0xD7L -> num = uint(r, size)
                0x83L -> type = uint(r, size)
                0x86L -> codec = str(r, size)
                0x22B59CL -> lang = str(r, size)
                0x22B59DL -> bcp = str(r, size)
                0x536EL -> name = str(r, size)
                0x88L -> def = uint(r, size) != 0L
            }
            r.pos = st + size
        }
        if (type != 17L) return null
        if (!(codec == "S_TEXT/UTF8" || codec == "S_TEXT/ASS" || codec == "S_TEXT/SSA" || codec == "S_ASS" || codec == "S_SSA")) return null
        return Track(num, codec, bcp.ifEmpty { lang }, name, def)
    }

    private fun readBlock(r: R, end: Long, clusterTime: Long, dur: Long, tracks: Map<Long, Track>, scale: Long) {
        val tn = vint(r, false)
        val t = tracks[tn] ?: return
        val rel = ((r.byte() shl 8) or r.byte()).toShort().toLong()
        r.byte() // flags
        val n = (end - r.pos).toInt()
        if (n <= 0 || n > 200_000) return
        var text = String(r.bytes(n), Charsets.UTF_8)
        if (t.codec.contains("ASS") || t.codec.contains("SSA")) {
            // ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
            var idx = 0
            var commas = 0
            while (idx < text.length && commas < 8) {
                if (text[idx] == ',') commas++
                idx++
            }
            text = text.substring(idx).replace(Regex("\\{[^}]*\\}"), "").replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
        }
        val startMs = (clusterTime + rel) * scale / 1_000_000L
        val endMs = if (dur > 0) startMs + dur * scale / 1_000_000L else startMs + 3000
        if (text.isNotBlank()) t.cues.add(Triple(startMs, endMs, text.trim()))
    }

    private fun ts(ms: Long): String =
        String.format("%02d:%02d:%02d,%03d", ms / 3600000, (ms / 60000) % 60, (ms / 1000) % 60, ms % 1000)

    fun toSrt(t: Track): String {
        val sb = StringBuilder()
        t.cues.sortedBy { it.first }.forEachIndexed { i, c ->
            sb.append(i + 1).append('\n').append(ts(c.first)).append(" --> ").append(ts(c.second)).append('\n').append(c.third).append("\n\n")
        }
        return sb.toString()
    }
}
