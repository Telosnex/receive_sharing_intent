package com.kasem.receive_sharing_intent_example

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.File

private const val AUTHORITY = "com.kasem.receive_sharing_intent_example.samename"

// For tool/android_cold_start_test.dart: `am` cannot build the list of Uris
// that ACTION_SEND_MULTIPLE needs, so this activity sends it.
class SameNameShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = ArrayList(listOf("one", "two", "three").map { Uri.parse("content://$AUTHORITY/$it") })
        startActivity(Intent(this, MainActivity::class.java)
                .setAction(Intent.ACTION_SEND_MULTIPLE)
                .setType("image/png")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris))
        finish()
    }
}

// Different files with one name. The content of each is its Uri's last segment.
class SameNameProvider : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri) = "image/png"

    override fun query(uri: Uri, projection: Array<String>?, selection: String?,
                       selectionArgs: Array<String>?, sortOrder: String?): Cursor {
        // A name with a path must not leave the share's own folder.
        val name = if (uri.lastPathSegment == "three") "../photo.png" else "photo.png"
        return MatrixCursor(arrayOf("_display_name")).apply { addRow(arrayOf(name)) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val content = uri.lastPathSegment!!
        val file = File(context!!.filesDir, "samename-$content")
        file.writeText(content)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<String>?) = 0
}
