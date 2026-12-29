// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.core

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import com.google.protobuf.ByteString
import java.io.OutputStream
import org.lineageos.pcquickshare.protocol.ProtocolError

/** Received files: the person's Download/Quick Share, through the MediaStore of their user. */
object Downloads {
    private const val FOLDER = "Quick Share"
    private const val MAX_NAME_LENGTH = 200
    private const val FORBIDDEN = "<>:\"|?*"

    fun hasSpaceFor(bytes: Long): Boolean = StatFs(Environment.getExternalStorageDirectory().path).availableBytes > bytes

    /** A pending entry the chunks go into; it shows up in Downloads once finished. */
    fun createSink(context: Context, name: String, mimeType: String, size: Long): FileSink {
        val resolver = context.contentResolver
        val values =
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, sanitizeName(name))
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: error("no MediaStore row for a received file")
        val output = resolver.openOutputStream(uri) ?: run {
            resolver.delete(uri, null, null)
            error("no output for a received file")
        }
        return FileSink(resolver, uri, output, size, mimeType)
    }

    /**
     * Only the last path segment, without control characters, characters storage refuses, or
     * leading dots (no hidden files, no `..`). The MediaStore renames on a clash.
     */
    fun sanitizeName(name: String): String =
        name.substringAfterLast('/')
            .substringAfterLast('\\')
            .filter { it >= ' ' && it !in FORBIDDEN }
            .trim()
            .trimStart('.')
            .take(MAX_NAME_LENGTH)
            .ifEmpty { "file" }
}

/** One received file: chunks in order, exactly the announced size, deleted when anything fails. */
class FileSink(
    private val resolver: ContentResolver,
    val uri: Uri,
    private val output: OutputStream,
    private val expectedSize: Long,
    val mimeType: String,
) {
    var written = 0L
        private set

    fun write(offset: Long, body: ByteString) {
        if (offset != written) throw ProtocolError("file chunk at $offset, expected $written")
        if (written + body.size() > expectedSize) throw ProtocolError("file longer than announced")
        body.writeTo(output)
        written += body.size()
    }

    fun finish(): Uri {
        output.close()
        if (written != expectedSize) throw ProtocolError("file shorter than announced")
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return uri
    }

    fun abort() {
        runCatching { output.close() }
        runCatching { resolver.delete(uri, null, null) }
    }
}
