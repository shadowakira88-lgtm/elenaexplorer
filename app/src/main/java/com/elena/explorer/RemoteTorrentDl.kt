package com.elena.explorer

import android.media.MediaScannerConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Downloads a magnet link for a paired phone (Shadow Kodi "download at paired device"), the same libtorrent
 * engine Shadow Kodi itself uses, but a plain background download here (no streaming/piece-deadline juggling).
 */
object RemoteTorrentDl {
    private var sm: SessionManager? = null
    private val handles = ConcurrentHashMap<String, TorrentHandle>()

    private val videoExt = listOf(".mkv", ".mp4", ".avi", ".mov", ".m4v", ".webm", ".ts", ".wmv", ".flv", ".mpg", ".mpeg")

    @Synchronized
    private fun session(): SessionManager {
        sm?.let { return it }
        val s = SessionManager()
        s.start()
        sm = s
        return s
    }

    private fun bestFile(fs: org.libtorrent4j.FileStorage): Int {
        var best = -1
        var bestSize = -1L
        for (i in 0 until fs.numFiles()) {
            val p = fs.filePath(i).lowercase()
            val vid = videoExt.any { p.endsWith(it) }
            val sz = fs.fileSize(i) + if (vid) (1L shl 50) else 0L
            if (sz > bestSize) {
                bestSize = sz
                best = i
            }
        }
        return best
    }

    /**
     * Several jobs can use the same torrent (episodes of one season pack are separate jobs with the same magnet link).
     * They share one libtorrent torrent: each job only claims its own files, and the torrent is only stopped or removed
     * when no other job needs it any more.
     */
    private class Claim(val hash: String, val idx: Set<Int>, val files: List<File>)

    private val claims = ConcurrentHashMap<String, Claim>()
    private val live = ConcurrentHashMap.newKeySet<String>()

    private fun othersOn(hash: String, id: String) = claims.any { it.key != id && it.value.hash == hash }

    /** Downloads the files of every running job on this torrent, nothing else; pauses the torrent when none is running. */
    private fun refresh(h: TorrentHandle, hash: String) {
        try {
            if (!h.isValid) return
            val n = h.torrentFile()?.numFiles() ?: return
            val want = HashSet<Int>()
            claims.forEach { (k, c) -> if (c.hash == hash && k in live) want += c.idx }
            for (i in 0 until n) h.filePriority(i, if (i in want) Priority.DEFAULT else Priority.IGNORE)
            if (want.isEmpty()) h.pause() else h.resume()
        } catch (e: Exception) {
        }
    }

    /** Stops the torrent (and, if asked, its saved pieces) once a job is cancelled or finished. */
    fun forget(id: String, deleteFiles: Boolean) {
        live -= id
        val c = claims.remove(id)
        val h = handles.remove(id)
        if (c != null && othersOn(c.hash, id)) {
            // another episode of the same torrent still needs it: leave the torrent running, drop only this job's files
            if (h != null) refresh(h, c.hash)
            if (deleteFiles) c.files.forEach { f -> try { f.delete() } catch (e: Exception) { } }
            return
        }
        if (h == null) return
        try {
            if (deleteFiles) sm?.remove(h, SessionHandle.DELETE_FILES) else sm?.remove(h)
        } catch (e: Exception) {
        }
    }


    /** Takes a finished torrent out of the session some time after its job is done (nothing may still need it by then). */
    private fun scheduleRemove(hash: String, sha: Sha1Hash) {
        appScope.launch {
            delay(45_000)
            if (claims.any { it.value.hash == hash }) return@launch
            try {
                val s = sm ?: return@launch
                val hh = s.find(sha) ?: return@launch
                AppLog.add("torrent", "step: removing finished torrent from the engine")
                s.remove(hh)
                AppLog.add("torrent", "step: removed")
            } catch (e: Exception) {
                AppLog.add("torrent", "remove failed", e)
            }
        }
    }

    /** Deletes [d] and the folders in it when no file is inside; true when [d] is gone. */
    private fun pruneEmpty(d: File): Boolean {
        val kids = d.listFiles() ?: return false
        var empty = true
        for (k in kids) {
            if (k.isDirectory) {
                if (!pruneEmpty(k)) empty = false
            } else empty = false
        }
        return empty && d.delete()
    }

    suspend fun run(id: String) {
        val j = RemoteDl.get(id) ?: return
        if (Prefs.readOnly) throw DlPermanent("This phone is in read-only mode")
        if (!Perm.hasAllFiles()) throw DlPermanent("All files access is OFF on this phone. Open Shadow Explorer on it and tap Allow file access.")
        val dir = try {
            LocalSource.jail(j.dir)
        } catch (e: SourceException) {
            throw DlPermanent(e.message ?: "This folder is not allowed")
        }
        dir.mkdirs()
        if (!dir.isDirectory || !dir.canWrite()) throw DlPermanent("Cannot write to ${dir.path}")

        val s = session()
        try {
            s.download(j.url, dir, TorrentFlags.DEFAULT_DONT_DOWNLOAD)
            val hashHex = Regex("btih:([0-9a-fA-F]{40})").find(j.url)?.groupValues?.get(1)
                ?: throw DlPermanent("That is not a valid magnet link.")
            val sha = Sha1Hash.parseHex(hashHex.lowercase())
            var h: TorrentHandle? = null
            var ti: org.libtorrent4j.TorrentInfo? = null
            var movedRel: String? = null
            val t0 = System.currentTimeMillis()
            while (ti == null) {
                currentCoroutineContext().ensureActive()
                h = s.find(sha)
                if (h != null && h.isValid) {
                    ti = h.torrentFile()
                    if (ti == null) RemoteDl.upd(id) { copy(note = "Finding peers… peers ${h.status().numPeers()}") }
                } else RemoteDl.upd(id) { copy(note = "Starting…") }
                if (ti == null) {
                    if (System.currentTimeMillis() - t0 > 120_000) throw java.io.IOException("No peers found (dead torrent).")
                    delay(500)
                }
            }
            val handle = h!!
            handles[id] = handle
            val fs = ti.files()
            var idx = j.fileIdx
            if (idx !in 0 until fs.numFiles()) idx = bestFile(fs)
            val subIdx = j.subFiles.split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in 0 until fs.numFiles() && it != idx }.distinct()
            val hashLc = hashHex.lowercase()
            val mine = listOf(idx) + subIdx
            claims[id] = Claim(hashLc, mine.toSet(), mine.map { File(dir, fs.filePath(it)) })
            val size = fs.fileSize(idx)
            // the torrent's own file name (with its real extension), never the client-supplied title
            val name = File(fs.filePath(idx)).name
            // the app was closed right after the download finished but before the job was marked done:
            // the finished video is already in the folder, so do not download it all over again
            val already = File(dir, name).let { it.isFile && it.length() == size } &&
                !File(dir, fs.filePath(idx)).let { it.isFile && it.length() == size && it.path != File(dir, name).path }
            if (!already) {
                live += id
                refresh(handle, hashLc)
            }
            RemoteDl.upd(id) { copy(total = size, name = name, note = null) }

            var lastT = System.currentTimeMillis()
            var lastDone = 0L
            var videoDoneAt = 0L
            while (!already) {
                currentCoroutineContext().ensureActive()
                val prog = handle.fileProgress()
                val done = prog.getOrElse(idx) { 0L }
                val st = handle.status()
                val now = System.currentTimeMillis()
                val sp = if (now > lastT) (done - lastDone) * 1000 / (now - lastT) else 0L
                RemoteDl.upd(id) { copy(done = done, total = maxOf(size, 1L), speed = maxOf(sp, 0L), note = "Seeds ${st.numSeeds()}  Peers ${st.numPeers()}") }
                lastT = now
                lastDone = done
                if (done >= size) {
                    // the chosen subtitle files are small: wait for them too, but not forever
                    if (subIdx.all { prog.getOrElse(it) { 0L } >= fs.fileSize(it) }) break
                    if (videoDoneAt == 0L) videoDoneAt = now
                    if (now - videoDoneAt > 120_000) break
                }
                delay(1000)
            }
            val finalProg = if (already) LongArray(fs.numFiles()) { i -> File(dir, fs.filePath(i)).let { f -> if (f.isFile && f.length() == fs.fileSize(i)) fs.fileSize(i) else 0L } } else handle.fileProgress()
            // let go of the torrent first, so nothing is still writing while the files are moved
            live -= id
            claims.remove(id)
            handles.remove(id)
            AppLog.add("torrent", "Finished downloading $name, finishing up")
            val last = !othersOn(hashLc, id)
            if (last) {
                // do NOT tear the torrent down while the finished file is still being moved: the app was closing by itself
                // a few seconds after "finishing up" (inside the torrent engine). Stop and flush it now, remove it later.
                AppLog.add("torrent", "step: pausing torrent")
                try {
                    handle.pause()
                } catch (e: Exception) {
                }
                try {
                    handle.flushCache()
                } catch (e: Exception) {
                }
                AppLog.add("torrent", "step: paused")
                if (!already) delay(1500)
                scheduleRemove(hashLc, sha)
            } else {
                // other episodes of this torrent are still downloading: keep the torrent, let libtorrent move this file itself
                refresh(handle, hashLc)
                var rel = fs.filePath(idx)
                if (!already && rel.contains('/')) {
                    try {
                        handle.renameFile(idx, name)
                        val t2 = System.currentTimeMillis()
                        while (System.currentTimeMillis() - t2 < 5000 && !(File(dir, name).isFile && !File(dir, rel).exists())) delay(200)
                        if (File(dir, name).isFile && !File(dir, rel).exists()) rel = name
                    } catch (e: Exception) {
                    }
                }
                movedRel = rel
            }
            // the video goes straight into the chosen folder, no folder of the torrent's own
            val src = File(dir, movedRel ?: fs.filePath(idx))
            val dst = if (already) File(dir, name) else if (src.name == name && src.parentFile == dir) src else File(dir, name).also { d ->
                if (src.renameTo(d)) {
                    AppLog.add("torrent", "Moved video to ${d.path}")
                } else {
                    AppLog.add("torrent", "Rename failed, copying video to ${d.path}")
                    // copy under a temporary name first, so a half-copied file is never mistaken for the video
                    val tmp = File(dir, ".$name.moving")
                    src.copyTo(tmp, overwrite = true)
                    if (!tmp.renameTo(d)) { tmp.copyTo(d, overwrite = true); tmp.delete() }
                    src.delete()
                    AppLog.add("torrent", "Copy done, original removed")
                }
            }
            // subtitle files go next to the video and take its name: Movie.srt (several of one kind: Movie.eng.srt, Movie.may.srt)
            val subs = ArrayList<Triple<File, String, String>>() // file, language label, extension
            for (si in subIdx) {
                if (finalProg.getOrElse(si) { 0L } < fs.fileSize(si)) continue
                val ssrc = File(dir, fs.filePath(si))
                if (!ssrc.isFile) continue
                val lower = ssrc.name.lowercase()
                val label = when {
                    Regex("(^|[^a-z])(eng|english|en)([^a-z]|$)").containsMatchIn(lower) -> "eng"
                    Regex("(^|[^a-z])(may|malay|melayu|msa|ms|bm)([^a-z]|$)").containsMatchIn(lower) -> "may"
                    Regex("(^|[^a-z])(ind|indo|indonesian)([^a-z]|$)").containsMatchIn(lower) -> "ind"
                    else -> "sub"
                }
                subs.add(Triple(ssrc, label, ssrc.extension.lowercase()))
            }
            val parent = dst.parentFile ?: dir
            val vbase = dst.nameWithoutExtension
            var subCount = 0
            for ((ssrc, label, ext) in subs) {
                val alone = subs.count { it.third == ext } == 1
                var sd = File(parent, if (alone) "$vbase.$ext" else "$vbase.$label.$ext")
                if (!alone) {
                    var k = 2
                    while (sd.exists() && sd.absolutePath != ssrc.absolutePath) sd = File(parent, "$vbase.$label.${k++}.$ext")
                }
                if (sd.absolutePath != ssrc.absolutePath && !ssrc.renameTo(sd)) {
                    ssrc.copyTo(sd, overwrite = true)
                    ssrc.delete()
                }
                subCount++
            }
            // no leftovers: the torrent's folders are removed when they are empty now (never anything that holds files)
            if (fs.filePath(idx).contains('/')) pruneEmpty(File(dir, fs.filePath(idx).substringBefore('/')))
            try {
                File(dir, ".${hashHex.lowercase()}.parts").delete()
            } catch (e: Exception) {
            }
            try {
                MediaScannerConnection.scanFile(App.instance, arrayOf(dst.path), null, null)
            } catch (e: Exception) {
            }
            RemoteDl.upd(id) { copy(st = "done", done = dst.length(), total = dst.length(), speed = 0, path = dst.path, note = if (subIdx.isEmpty()) null else "$subCount subtitle file(s) saved next to the video", err = null) }
        } catch (e: CancellationException) {
            throw e
        } finally {
            // a pause, a failure or a cancel: this job stops asking for its files; the torrent pauses when nobody else uses it
            live -= id
            val c = claims[id]
            val h = handles[id]
            if (c != null && h != null) refresh(h, c.hash)
        }
    }
}
