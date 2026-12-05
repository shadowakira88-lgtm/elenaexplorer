package com.elena.explorer

import android.os.Environment
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

/** Files on this phone. Every path is checked against the storage roots ("jail"). */
object LocalSource : FileSource {
    override val id = "local"
    override val label get() = "This phone"

    private fun rootDirs(): List<File> {
        val out = ArrayList<File>()
        out += Environment.getExternalStorageDirectory()
        File("/storage").listFiles()?.forEach { f ->
            if (f.name != "emulated" && f.name != "self" && f.isDirectory && f.canRead()) out += f
        }
        return out
    }

    override fun roots(): List<RootInfo> = rootDirs().mapIndexed { i, f ->
        RootInfo(
            f.path,
            if (i == 0) "Internal storage" else "Card / USB (${f.name})",
            f.totalSpace,
            f.freeSpace,
        )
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
        val arr = d.listFiles() ?: throw SourceException("Cannot read this folder (no permission)", 403)
        return arr.map { entry(it) }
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
        if (f.isDirectory && !Files.isSymbolicLink(f.toPath())) {
            f.listFiles()?.forEach { deleteRec(it) }
        }
        if (!f.delete() && f.exists()) throw SourceException("Cannot delete ${f.name}", 500)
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
