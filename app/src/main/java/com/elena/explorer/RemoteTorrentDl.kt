package com.elena.explorer

import android.media.MediaScannerConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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

    /** Stops the torrent (and, if asked, its saved pieces) once a job is cancelled or finished. */
    fun forget(id: String, deleteFiles: Boolean) {
        val h = handles.remove(id) ?: return
        try {
            if (deleteFiles) sm?.remove(h, SessionHandle.DELETE_FILES) else sm?.remove(h)
        } catch (e: Exception) {
        }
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
        val job = currentCoroutineContext()[Job]
        val reg = job?.invokeOnCompletion {
            // a pause (job cancelled, job still in the list): keep the handle, just stop it from using the network
            handles[id]?.let { h -> try { h.pause() } catch (e: Exception) { } }
        }
        try {
            s.download(j.url, dir, TorrentFlags.DEFAULT)
            val hashHex = Regex("btih:([0-9a-fA-F]{40})").find(j.url)?.groupValues?.get(1)
                ?: throw DlPermanent("That is not a valid magnet link.")
            val sha = Sha1Hash.parseHex(hashHex.lowercase())
            var h: TorrentHandle? = null
            var ti: org.libtorrent4j.TorrentInfo? = null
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
            for (i in 0 until fs.numFiles()) handle.filePriority(i, if (i == idx) Priority.DEFAULT else Priority.IGNORE)
            handle.resume()
            val size = fs.fileSize(idx)
            // the torrent's own file name (with its real extension), never the client-supplied title
            val name = File(fs.filePath(idx)).name
            RemoteDl.upd(id) { copy(total = size, name = name, note = null) }

            var lastT = System.currentTimeMillis()
            var lastDone = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val prog = handle.fileProgress()
                val done = prog.getOrElse(idx) { 0L }
                val st = handle.status()
                val now = System.currentTimeMillis()
                val sp = if (now > lastT) (done - lastDone) * 1000 / (now - lastT) else 0L
                RemoteDl.upd(id) { copy(done = done, total = maxOf(size, 1L), speed = maxOf(sp, 0L), note = "Seeds ${st.numSeeds()}  Peers ${st.numPeers()}") }
                lastT = now
                lastDone = done
                if (done >= size) break
                delay(1000)
            }
            val src = File(dir, fs.filePath(idx))
            val dst = if (src.name == name) src else File(dir, name).also { d -> if (!src.renameTo(d)) src.copyTo(d, overwrite = true) }
            handles.remove(id)
            // keep seeding off: nothing else downloads this torrent on this phone
            try {
                s.remove(handle)
            } catch (e: Exception) {
            }
            try {
                MediaScannerConnection.scanFile(App.instance, arrayOf(dst.path), null, null)
            } catch (e: Exception) {
            }
            RemoteDl.upd(id) { copy(st = "done", done = dst.length(), total = dst.length(), speed = 0, path = dst.path, note = null, err = null) }
        } catch (e: CancellationException) {
            throw e
        } finally {
            reg?.dispose()
        }
    }
}
