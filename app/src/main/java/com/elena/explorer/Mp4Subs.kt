package com.elena.explorer

import java.io.File
import java.io.RandomAccessFile

/**
 * Reads the text subtitle tracks (mov_text / tx3g) of an .mp4, .m4v or .mov file.
 * Picture subtitles and other kinds are skipped. Only the small index and the subtitle samples are read.
 */
object Mp4Subs {
    class Track(val lang: String, val name: String) {
        val cues = ArrayList<Triple<Long, Long, String>>()
    }

    private class Box(val type: String, val end: Long, val dataStart: Long)

    private fun u32(r: RandomAccessFile): Long = r.readInt().toLong() and 0xFFFFFFFFL

    private fun boxes(r: RandomAccessFile, from: Long, to: Long): List<Box> {
        val out = ArrayList<Box>()
        var p = from
        val h = ByteArray(8)
        while (p + 8 <= to) {
            r.seek(p)
            r.readFully(h)
            var size = ((h[0].toLong() and 0xFF) shl 24) or ((h[1].toLong() and 0xFF) shl 16) or ((h[2].toLong() and 0xFF) shl 8) or (h[3].toLong() and 0xFF)
            val type = String(h, 4, 4, Charsets.ISO_8859_1)
            var hdr = 8L
            if (size == 1L) {
                size = r.readLong()
                hdr = 16L
            } else if (size == 0L) {
                size = to - p
            }
            if (size < hdr) break
            if (p + size > to) size = to - p
            out.add(Box(type, p + size, p + hdr))
            p += size
        }
        return out
    }

    private fun child(r: RandomAccessFile, b: Box, type: String): Box? = boxes(r, b.dataStart, b.end).firstOrNull { it.type == type }

    fun extract(f: File, cancelled: () -> Boolean = { false }): List<Track> {
        val res = ArrayList<Track>()
        RandomAccessFile(f, "r").use { r ->
            val moov = boxes(r, 0, r.length()).firstOrNull { it.type == "moov" } ?: return res
            for (trak in boxes(r, moov.dataStart, moov.end)) {
                if (trak.type != "trak") continue
                if (cancelled()) return res
                try {
                    readTrack(r, trak)?.let { res.add(it) }
                } catch (e: Exception) {
                }
            }
        }
        return res
    }

    private fun readTrack(r: RandomAccessFile, trak: Box): Track? {
        val mdia = child(r, trak, "mdia") ?: return null
        val mdhd = child(r, mdia, "mdhd") ?: return null
        r.seek(mdhd.dataStart)
        val ver = r.readUnsignedByte()
        r.skipBytes(3)
        val timescale: Long
        if (ver == 1) {
            r.skipBytes(16)
            timescale = u32(r)
            r.skipBytes(8)
        } else {
            r.skipBytes(8)
            timescale = u32(r)
            r.skipBytes(4)
        }
        val lb = r.readUnsignedShort()
        val lang = String(charArrayOf(((lb shr 10 and 31) + 0x60).toChar(), ((lb shr 5 and 31) + 0x60).toChar(), ((lb and 31) + 0x60).toChar()))
        if (timescale <= 0) return null
        val minf = child(r, mdia, "minf") ?: return null
        val stbl = child(r, minf, "stbl") ?: return null
        val sb = boxes(r, stbl.dataStart, stbl.end)
        val stsd = sb.firstOrNull { it.type == "stsd" } ?: return null
        r.seek(stsd.dataStart + 12)
        val fmt = ByteArray(4)
        r.readFully(fmt)
        if (String(fmt, Charsets.ISO_8859_1) != "tx3g") return null

        val stts = sb.firstOrNull { it.type == "stts" } ?: return null
        r.seek(stts.dataStart + 4)
        val nStts = u32(r).toInt()
        if (nStts < 0 || nStts > 2_000_000) return null
        val sCount = LongArray(nStts)
        val sDelta = LongArray(nStts)
        for (i in 0 until nStts) {
            sCount[i] = u32(r)
            sDelta[i] = u32(r)
        }

        val stszB = sb.firstOrNull { it.type == "stsz" } ?: return null
        r.seek(stszB.dataStart + 4)
        val fixed = u32(r)
        val n = u32(r).toInt()
        if (n <= 0 || n > 2_000_000) return null
        val sizes = LongArray(n)
        for (i in 0 until n) sizes[i] = if (fixed != 0L) fixed else u32(r)

        val stscB = sb.firstOrNull { it.type == "stsc" } ?: return null
        r.seek(stscB.dataStart + 4)
        val nStsc = u32(r).toInt()
        if (nStsc < 0 || nStsc > 2_000_000) return null
        val first = LongArray(nStsc)
        val perChunk = LongArray(nStsc)
        for (i in 0 until nStsc) {
            first[i] = u32(r)
            perChunk[i] = u32(r)
            u32(r)
        }

        val co = sb.firstOrNull { it.type == "stco" } ?: sb.firstOrNull { it.type == "co64" } ?: return null
        r.seek(co.dataStart + 4)
        val nCo = u32(r).toInt()
        if (nCo < 0 || nCo > 2_000_000) return null
        val offs = LongArray(nCo)
        for (i in 0 until nCo) offs[i] = if (co.type == "co64") r.readLong() else u32(r)

        val sampleOff = LongArray(n)
        var s = 0
        for (ci in 0 until nCo) {
            var spc = 0L
            for (k in 0 until nStsc) {
                if (first[k] <= ci + 1) spc = perChunk[k] else break
            }
            var off = offs[ci]
            var j = 0L
            while (j < spc && s < n) {
                sampleOff[s] = off
                off += sizes[s]
                s++
                j++
            }
        }

        val times = LongArray(n)
        val durs = LongArray(n)
        var t = 0L
        var idx = 0
        for (e in 0 until nStts) {
            var c = 0L
            while (c < sCount[e] && idx < n) {
                times[idx] = t
                durs[idx] = sDelta[e]
                t += sDelta[e]
                idx++
                c++
            }
        }

        val tr = Track(lang, "")
        for (i in 0 until n) {
            val sz = sizes[i]
            if (sz < 3 || sz > 65536 || sampleOff[i] <= 0) continue
            r.seek(sampleOff[i])
            val buf = ByteArray(sz.toInt())
            r.readFully(buf)
            val len = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
            if (len == 0 || len + 2 > buf.size) continue
            val text = when {
                len >= 2 && buf[2] == 0xFE.toByte() && buf[3] == 0xFF.toByte() -> String(buf, 4, len - 2, Charsets.UTF_16BE)
                len >= 2 && buf[2] == 0xFF.toByte() && buf[3] == 0xFE.toByte() -> String(buf, 4, len - 2, Charsets.UTF_16LE)
                else -> String(buf, 2, len, Charsets.UTF_8)
            }.replace("\r\n", "\n").trim()
            if (text.isEmpty()) continue
            val st = times[i] * 1000 / timescale
            val en = (times[i] + durs[i]) * 1000 / timescale
            tr.cues.add(Triple(st, if (en > st) en else st + 2000, text))
        }
        return if (tr.cues.isEmpty()) null else tr
    }

    fun toSrt(cues: List<Triple<Long, Long, String>>): String {
        fun ts(ms: Long) = String.format("%02d:%02d:%02d,%03d", ms / 3600000, (ms / 60000) % 60, (ms / 1000) % 60, ms % 1000)
        val sb = StringBuilder()
        cues.sortedBy { it.first }.forEachIndexed { i, c ->
            sb.append(i + 1).append('\n').append(ts(c.first)).append(" --> ").append(ts(c.second)).append('\n').append(c.third).append("\n\n")
        }
        return sb.toString()
    }
}
