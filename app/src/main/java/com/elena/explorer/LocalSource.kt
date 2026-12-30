package com.elena.explorer

import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

/** Files on this phone. Every path is checked against the storage roots ("jail"). */
object LocalSource : FileSource {
    override val id = "local"
    override val label get() = "This phone"

    private class Vol(val dir: File, val label: String)

    @Volatile
    private var cache: List<Vol> = emptyList()

    @Volatile
    private var cacheAt = 0L

    /** Internal storage plus every mounted SD card / USB stick / USB hard disk (refreshed every few seconds). */
    private fun volumes(): List<Vol> {
        val now = System.currentTimeMillis()
        if (cache.isNotEmpty() && now - cacheAt < 3000) return cache
        val out = ArrayList<Vol>()
        val seen = HashSet<String>()
        val uuidRe = Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}|[0-9a-fA-F-]{36}")
        fun add(d: File, label: String, force: Boolean = false) {
            if (!d.isDirectory) return
            if (!force && !d.canRead()) return
            val uuid = d.name.takeIf { uuidRe.matches(it) }
            val cp = canon(d).path
            if (d.path in seen || cp in seen || (uuid != null && uuid in seen)) return
            seen += d.path
            seen += cp
            if (uuid != null) seen += uuid
            out += Vol(d, label)
        }
        add(Environment.getExternalStorageDirectory(), "Internal storage", force = true)
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val sm = App.instance.getSystemService(StorageManager::class.java)
                for (v in sm.storageVolumes) {
                    val d = v.directory ?: continue
                    val st = v.state
                    if (st == Environment.MEDIA_MOUNTED || st == Environment.MEDIA_MOUNTED_READ_ONLY) {
                        add(d, v.getDescription(App.instance) ?: d.name, force = true)
                    }
                }
            }
        } catch (e: Exception) {
        }
        File("/storage").listFiles()?.forEach { f ->
            if (f.name != "emulated" && f.name != "self") add(f, "SD card / USB (${f.name})")
        }
        // Android TV boxes and older phones mount drives in other places.
        for (base in listOf("/mnt/media_rw", "/mnt/usb", "/mnt/usbhost", "/mnt/usb_storage", "/storage/usb")) {
            File(base).listFiles()?.forEach { f -> add(f, "USB drive (${f.name})") }
        }
        for (p in listOf("/mnt/sdcard2", "/mnt/external_sd", "/mnt/extsd", "/mnt/ext_sdcard")) add(File(p), "SD card")
        cache = out
        cacheAt = now
        return out
    }

    private fun rootDirs(): List<File> = volumes().map { it.dir }

    override fun roots(): List<RootInfo> = volumes().map {
        RootInfo(it.dir.path, it.label, it.dir.totalSpace, it.dir.freeSpace)
    }

    private fun canon(f: File): File = try {
        f.canonicalFile
    } catch (e: IOException) {
        f.absoluteFile
    }

    private fun isRoot(f: File): Boolean = rootDirs().any { canon(it).path == f.path }

    fun jail(path: String): File {
        val f = canon(File(path))
        val p = f.path
        for (r in rootDirs()) {
            val rp = canon(r).path
            if (p == rp || p.startsWith("$rp/")) return f
        }
        throw SourceException("Path is outside the storage area", 403)
    }

    private fun entry(f: File) = FEntry(
        f.name, f.path, f.isDirectory, if (f.isDirectory) 0L else f.length(), f.lastModified(),
    )

    override fun list(path: String): List<FEntry> {
        val d = jail(path)
        if (!d.isDirectory) throw SourceException("Not a folder", 404)
        if (!Perm.hasAllFiles()) {
            throw SourceException(
                "All files access is OFF on this phone. Open Shadow Explorer on it and tap Allow file access.",
                403,
            )
        }
        val arr = d.listFiles() ?: throw SourceException("Cannot read this folder", 403)
        return arr.filterNot { it.isDirectory && Prefs.isHiddenFolder(it.path, it.name) }.map { entry(it) }
    }

    override fun setShareHidden(path: String, hidden: Boolean) {
        Prefs.setShareHidden(jail(path).path, hidden)
    }

    override fun setHidden(path: String, hidden: Boolean) {
        val f = jail(path)
        if (!f.isDirectory) throw SourceException("Not a folder", 404)
        Prefs.setHiddenFolder(f.path, hidden)
    }

    override fun stat(path: String): FEntry? {
        val f = jail(path)
        return if (f.exists()) entry(f) else null
    }

    override fun mkdir(path: String) {
        val f = jail(path)
        if (f.exists()) throw SourceException("Already exists", 409)
        if (!f.mkdirs()) throw SourceException("Cannot create folder", 500)
    }

    override fun delete(path: String, recursive: Boolean) {
        val f = jail(path)
        if (!f.exists() && !Files.isSymbolicLink(f.toPath())) return
        if (isRoot(f)) throw SourceException("Cannot delete a storage root", 403)
        if (f.isDirectory) {
            if (recursive) deleteRec(f)
            else if (!f.delete()) throw SourceException("Folder is not empty", 409)
        } else if (!f.delete()) {
            throw SourceException("Cannot delete ${f.name}", 500)
        }
    }

    private fun deleteRec(f: File) {
        val link = Files.isSymbolicLink(f.toPath())
        if (f.isDirectory && !link) {
            f.listFiles()?.forEach { deleteRec(it) }
        }
        var why = ""
        // a folder can refuse for a moment (USB drive busy, a scanner or player has it open): try a few times
        for (attempt in 1..4) {
            try {
                Files.delete(f.toPath())
                return
            } catch (e: java.nio.file.NoSuchFileException) {
                return
            } catch (e: java.io.IOException) {
                why = e.message ?: e.javaClass.simpleName
            }
            if (attempt < 4) {
                Thread.sleep(400L * attempt)
                if (f.isDirectory && !link) f.listFiles()?.forEach { deleteRec(it) }
            }
        }
        if (!f.exists() && !link) return
        var extra = ""
        if (f.isDirectory && !link) {
            val left = f.list()
            extra = when {
                left == null -> " (cannot read the folder contents)"
                left.isEmpty() -> " (folder is empty but the drive refuses to remove it)"
                else -> " (${left.size} item(s) left, e.g. ${left.take(3).joinToString(", ")})"
            }
        }
        throw SourceException("Cannot delete ${f.name}: $why$extra", 500)
    }

    override fun rename(from: String, to: String) {
        val a = jail(from)
        val b = jail(to)
        if (isRoot(a)) throw SourceException("Cannot move a storage root", 403)
        if (b.exists()) throw SourceException("Already exists", 409)
        if (b.path.startsWith(a.path + "/")) throw SourceException("Cannot move a folder into itself", 400)
        b.parentFile?.mkdirs()
        if (!a.renameTo(b)) {
            copyRec(a, b)
            deleteRec(a)
        }
    }

    override fun copyWithin(from: String, to: String) {
        val a = jail(from)
        val b = jail(to)
        if (b.path == a.path || b.path.startsWith(a.path + "/")) {
            throw SourceException("Cannot copy a folder into itself", 400)
        }
        copyRec(a, b)
    }

    private fun copyRec(a: File, b: File) {
        if (a.isDirectory) {
            b.mkdirs()
            a.listFiles()?.forEach { copyRec(it, File(b, it.name)) }
        } else {
            b.parentFile?.mkdirs()
            a.inputStream().use { i -> b.outputStream().use { o -> i.copyTo(o, 256 * 1024) } }
            b.setLastModified(a.lastModified())
        }
    }

    override fun thumb(path: String): ByteArray? = Thumbs.make(jail(path))

    override fun openRead(path: String): InputStream {
        val f = jail(path)
        if (!f.isFile) throw SourceException("Not a file", 404)
        return FileInputStream(f)
    }

    override fun write(path: String, size: Long, mtime: Long, input: InputStream) {
        val f = jail(path)
        if (f.isDirectory) throw SourceException("A folder with this name already exists", 409)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".elpart")
        var ok = false
        try {
            tmp.outputStream().use { out -> input.copyTo(out, 256 * 1024) }
            if (f.exists() && !f.delete()) throw SourceException("Cannot replace ${f.name}", 500)
            if (!tmp.renameTo(f)) throw SourceException("Cannot write ${f.name}", 500)
            if (mtime > 0) f.setLastModified(mtime)
            ok = true
        } finally {
            if (!ok) tmp.delete()
        }
    }
}
