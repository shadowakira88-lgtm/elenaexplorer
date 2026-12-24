package com.elena.explorer

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder

/**
 * Shares the paired devices with ElenaKodi (same signing key only), so videos on a paired phone
 * can be played there without pairing again. Returns one row with a JSON array.
 */
class PeersProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        val c = context ?: return null
        val uid = Binder.getCallingUid()
        if (c.packageManager.checkSignatures(uid, android.os.Process.myUid()) != PackageManager.SIGNATURE_MATCH) {
            throw SecurityException("Not allowed")
        }
        val raw = c.getSharedPreferences("elena_explorer", Context.MODE_PRIVATE).getString("peers", "[]") ?: "[]"
        val cur = MatrixCursor(arrayOf("json", "self"))
        cur.addRow(arrayOf<Any>(raw, Prefs.deviceId))
        return cur
    }

    override fun getType(uri: Uri): String = "application/json"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 0
}
