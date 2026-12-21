package com.elena.explorer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream

enum class Policy { SKIP, REPLACE, KEEP_BOTH }

data class TransferState(
    val title: String,
    val currentFile: String = "",
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    val speed: Long = 0,
    val finished: Boolean = false,
    val cancelled: Boolean = false,
    val errors: List<String> = emptyList(),
    val skipped: Int = 0,
)

/** Copy / move / delete jobs between any two [FileSource]s. One job at a time. */
object Transfers {
    val state = MutableStateFlow<TransferState?>(null)

    /** Bumped when a job ends so the panes can refresh. */
    val doneTick = MutableStateFlow(0)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cancelFlag = false

    @Volatile
    private var job: Job? = null

    fun busy() = job?.isActive == true
    fun cancel() {
        cancelFlag = true
    }

    fun dismiss() {
        if (!busy()) state.value = null
    }

    private class Item(val src: String, val dst: String, val dir: Boolean, val size: Long, val mtime: Long)

    private class Top(
        val entry: FEntry,
        val dstPath: String,
        val fast: Boolean,
        val replaceFile: Boolean,
        val items: List<Item>,
    )

    private class Counting(
        private val inner: InputStream,
        private val isCancelled: () -> Boolean,
        private val onBytes: (Int) -> Unit,
    ) : InputStream() {
        override fun read(): Int {
            if (isCancelled()) throw IOException("Cancelled")
            val b = inner.read()
            if (b >= 0) onBytes(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (isCancelled()) throw IOException("Cancelled")
            val n = inner.read(b, off, len)
            if (n > 0) onBytes(n)
            return n
        }

        override fun close() = inner.close()
    }

    private class Cancelled : Exception("Cancelled")

    private fun check() {
        if (cancelFlag) throw Cancelled()
    }

    fun transfer(
        src: FileSource,
        entries: List<FEntry>,
        dst: FileSource,
        dstDir: String,
        move: Boolean,
        policy: Policy,
    ) {
        if (busy()) {
            toast("Another transfer is still running")
            return
        }
        cancelFlag = false
        val title = (if (move) "Moving " else "Copying ") + entries.size + " item(s) to " + dst.label
        state.value = TransferState(title, currentFile = "Preparing...")
        ExplorerService.start(App.instance)
        job = scope.launch {
            try {
                runTransfer(title, src, entries, dst, dstDir, move, policy)
            } finally {
                doneTick.value = doneTick.value + 1
            }
        }
    }

    fun delete(src: FileSource, entries: List<FEntry>) {
        if (busy()) {
            toast("Another transfer is still running")
            return
        }
        cancelFlag = false
        val title = "Deleting ${entries.size} item(s)"
        state.value = TransferState(title, filesTotal = entries.size)
        ExplorerService.start(App.instance)
        job = scope.launch {
            val errors = ArrayList<String>()
            var done = 0
            try {
                for (e in entries) {
                    check()
                    state.value = TransferState(title, currentFile = e.name, filesDone = done, filesTotal = entries.size)
                    try {
                        src.delete(e.path, true)
                    } catch (ex: Exception) {
                        errors += "${e.name}: ${ex.message}"
                        AppLog.add("delete", "FAILED ${e.path} on ${src.label}", ex)
                    }
                    done++
                }
                state.value = TransferState(title, filesDone = done, filesTotal = entries.size, finished = true, errors = errors)
            } catch (c: Cancelled) {
                state.value = TransferState(title, filesDone = done, filesTotal = entries.size, finished = true, cancelled = true, errors = errors)
            } finally {
                doneTick.value = doneTick.value + 1
            }
        }
    }

    private fun walk(src: FileSource, sPath: String, dPath: String, out: MutableList<Item>) {
        for (c in src.list(sPath)) {
            check()
            val dp = joinPath(dPath, c.name)
            out += Item(c.path, dp, c.dir, c.size, c.mtime)
            if (c.dir) walk(src, c.path, dp, out)
        }
    }

    private fun mkdirOk(s: FileSource, path: String) {
        try {
            s.mkdir(path)
        } catch (e: SourceException) {
            if (e.status != 409) throw e
        }
    }

    private fun runTransfer(
        title: String,
        src: FileSource,
        entries: List<FEntry>,
        dst: FileSource,
        dstDir: String,
        move: Boolean,
        policy: Policy,
    ) {
        val errors = ArrayList<String>()
        var skipped = 0
        val same = src.id == dst.id
        val tops = ArrayList<Top>()
        var bytesTotal = 0L
        var filesTotal = 0
        try {
            for (e in entries) {
                check()
                var target = joinPath(dstDir, e.name)
                var eff = policy
                if (same && target == e.path) {
                    if (move) {
                        skipped++
                        continue
                    }
                    eff = Policy.KEEP_BOTH
                }
                if (same && e.dir && (target == e.path || target.startsWith(e.path.trimEnd('/') + "/"))) {
                    errors += "${e.name}: cannot put a folder into itself"
                    continue
                }
                val ex = try {
                    dst.stat(target)
                } catch (x: Exception) {
                    null
                }
                var renamed = false
                if (ex != null) {
                    when (eff) {
                        Policy.SKIP -> {
                            skipped++
                            continue
                        }
                        Policy.KEEP_BOTH -> {
                            target = uniqueName(dst, dstDir, e.name)
                            renamed = true
                        }
                        Policy.REPLACE -> {
                            if (ex.dir != e.dir) dst.delete(target, true)
                        }
                    }
                }
                val noClash = ex == null || renamed
                val replaceFile = ex != null && !renamed && !ex.dir && !e.dir
                val fast = same && if (move) (noClash || replaceFile) else (src is RemoteSource)
                if (fast) {
                    filesTotal += 1
                    bytesTotal += e.size
                    tops += Top(e, target, true, replaceFile, emptyList())
                } else {
                    val items = ArrayList<Item>()
                    items += Item(e.path, target, e.dir, e.size, e.mtime)
                    if (e.dir) walk(src, e.path, target, items)
                    for (it in items) if (!it.dir) {
                        filesTotal++
                        bytesTotal += it.size
                    }
                    tops += Top(e, target, false, replaceFile, items)
                }
            }

            val t0 = System.nanoTime()
            var done = 0L
            var filesDone = 0
            var lastPush = 0L
            var current = ""

            fun push(force: Boolean) {
                val now = System.nanoTime()
                if (!force && now - lastPush < 200_000_000L) return
                lastPush = now
                val secs = (now - t0) / 1e9
                val speed = if (secs > 0.5) (done / secs).toLong() else 0L
                state.value = TransferState(
                    title, current, done, bytesTotal, filesDone, filesTotal, speed,
                    errors = errors.toList(), skipped = skipped,
                )
            }

            push(true)
            for (top in tops) {
                check()
                try {
                    if (top.fast) {
                        current = top.entry.name
                        push(true)
                        if (move) {
                            if (top.replaceFile) dst.delete(top.dstPath, false)
                            src.rename(top.entry.path, top.dstPath)
                        } else {
                            src.copyWithin(top.entry.path, top.dstPath)
                        }
                        done += top.entry.size
                        filesDone++
                    } else {
                        val dirs = ArrayList<Item>()
                        var topFailed = false
                        for (it in top.items) {
                            check()
                            if (it.dir) {
                                mkdirOk(dst, it.dst)
                                dirs += it
                                continue
                            }
                            current = nameOf(it.src)
                            push(true)
                            var attempt = 0
                            while (true) {
                                attempt++
                                var got = 0L
                                try {
                                    src.openRead(it.src).use { ins ->
                                        dst.write(
                                            it.dst, it.size, it.mtime,
                                            Counting(ins, { cancelFlag }) { n ->
                                                got += n
                                                done += n
                                                push(false)
                                            },
                                        )
                                    }
                                    if (move) src.delete(it.src, false)
                                    filesDone++
                                    break
                                } catch (c: Cancelled) {
                                    throw c
                                } catch (ex: Exception) {
                                    if (cancelFlag) throw Cancelled()
                                    done -= got
                                    val status = (ex as? SourceException)?.status ?: 0
                                    // a lost connection is worth another try; a refusal (403, 404, 409...) is not
                                    val again = attempt < 3 && (ex is IOException) && (status == 0 || status >= 500)
                                    AppLog.add(
                                        "transfer",
                                        "FAILED ${nameOf(it.src)} (${it.size} bytes) from ${src.label} to ${dst.label}, attempt $attempt, " +
                                            "sent $got bytes" + if (again) ", retrying" else "",
                                        ex,
                                    )
                                    if (again) {
                                        current = nameOf(it.src) + " (retry $attempt)"
                                        push(true)
                                        try {
                                            Thread.sleep(1500L * attempt)
                                        } catch (ie: InterruptedException) {
                                            throw Cancelled()
                                        }
                                        continue
                                    }
                                    topFailed = true
                                    errors += "${nameOf(it.src)}: ${ex.message}" + if (attempt > 1) " (tried $attempt times)" else ""
                                    break
                                }
                            }
                        }
                        if (move && !topFailed) {
                            for (d in dirs.reversed()) {
                                try {
                                    src.delete(d.src, false)
                                } catch (x: Exception) {
                                }
                            }
                        }
                    }
                } catch (c: Cancelled) {
                    throw c
                } catch (ex: Exception) {
                    AppLog.add("transfer", "FAILED ${top.entry.name}", ex)
                    errors += "${top.entry.name}: ${ex.message}"
                }
            }
            push(true)
            state.value = TransferState(
                title, "", done, bytesTotal, filesDone, filesTotal, 0,
                finished = true, errors = errors.toList(), skipped = skipped,
            )
        } catch (c: Cancelled) {
            val s = state.value
            state.value = (s ?: TransferState(title)).copy(finished = true, cancelled = true, errors = errors.toList())
        } catch (ex: Exception) {
            errors += ex.message ?: ex.toString()
            state.value = TransferState(title, finished = true, errors = errors.toList(), skipped = skipped)
        }
    }
}
