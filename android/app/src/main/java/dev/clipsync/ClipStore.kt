package dev.clipsync

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Serves the images ClipSync receives to whatever app pastes them, and to
 * nothing else: the provider is not exported, and the system hands a reader
 * access only for the clip it is reading.
 */
class ClipStore : ContentProvider() {

    companion object {
        const val AUTHORITY = "dev.clipsync.files"

        fun dir(context: Context): File {
            val folder = File(context.filesDir, "clips")
            if (!folder.exists()) folder.mkdirs()
            return folder
        }

        fun uriFor(context: Context, file: File): Uri =
            Uri.parse("content://" + AUTHORITY + "/clip/" + file.name)
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/png"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = uri.lastPathSegment ?: throw FileNotFoundException("no name")
        val file = File(dir(context ?: throw FileNotFoundException("no context")), name)
        if (!file.exists()) throw FileNotFoundException(name)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
