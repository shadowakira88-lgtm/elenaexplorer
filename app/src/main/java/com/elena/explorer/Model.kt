package com.elena.explorer

import java.io.IOException
import java.io.InputStream

data class FEntry(
    val name: String,
    val path: String,
    val dir: Boolean,
    val size: Long,
    val mtime: Long,
)

data class RootInfo(val path: String, val label: String, val total: Long, val free: Long)

/** A paired device. [addrs] are "host:port" strings. */
data class Peer(
    val id: String,
    val name: String,
    val token: String,
    val fp: String,
    val addrs: List<String>,
    /** Whether this device may open the files on THIS phone. */
    val share: Boolean = true,
)

class SourceException(msg: String, val status: Int = 500) : IOException(msg)

/** A place files live: this phone, or another phone reached over the network. All calls block. */
interface FileSource {
    val id: String
    val label: String
    fun roots(): List<RootInfo>
    fun list(path: String): List<FEntry>
    fun stat(path: String): FEntry?
    fun mkdir(path: String)
    fun delete(path: String, recursive: Boolean)
    fun rename(from: String, to: String)
    fun copyWithin(from: String, to: String)

    /** Hide or show a folder in the lists of this device (the owner keeps the list, so every paired device sees it). */
    fun setHidden(path: String, hidden: Boolean) {
        throw SourceException("Not supported here", 400)
    }

    /** Hide or show a storage or folder only for paired devices (the owner's own list keeps it). */
    fun setShareHidden(path: String, hidden: Boolean) {
        throw SourceException("Not supported here", 400)
    }
    fun openRead(path: String): InputStream

    /** Small JPEG preview of an image or video, or null. */
    fun thumb(path: String): ByteArray? = null
    fun write(path: String, size: Long, mtime: Long, input: InputStream)
}
