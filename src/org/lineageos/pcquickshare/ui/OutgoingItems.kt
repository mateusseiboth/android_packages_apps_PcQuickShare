// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.ui

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Patterns
import org.lineageos.pcquickshare.transfer.OutgoingFile
import org.lineageos.pcquickshare.transfer.OutgoingText
import org.lineageos.pcquickshare.transfer.TextKind

/** What a share intent hands over: content uris, or text (a link when it is one). */
class SharedItems(val uris: List<Uri>, val text: String?) {
    val isEmpty: Boolean
        get() = uris.isEmpty() && text.isNullOrBlank()

    /** Opens every file now, while the sharing app's grant holds. Files that cannot be read are left out. */
    fun openFiles(resolver: ContentResolver): List<OutgoingFile> = uris.mapNotNull { uri -> openFile(resolver, uri) }

    fun buildTexts(): List<OutgoingText> {
        val value = text?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val isLink = Patterns.WEB_URL.matcher(value).matches() && value.contains("://")
        if (isLink) return listOf(OutgoingText(value, TextKind.URL, Uri.parse(value).host ?: value))
        return listOf(OutgoingText(value, TextKind.TEXT, value.take(TITLE_LENGTH)))
    }

    private fun openFile(resolver: ContentResolver, uri: Uri): OutgoingFile? {
        val (name, size) = queryNameAndSize(resolver, uri) ?: return null
        val input = runCatching { resolver.openInputStream(uri) }.getOrNull() ?: return null
        return OutgoingFile(name, size, resolver.getType(uri) ?: DEFAULT_MIME_TYPE, input)
    }

    private fun queryNameAndSize(resolver: ContentResolver, uri: Uri): Pair<String, Long>? =
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val name = cursor.getString(0) ?: uri.lastPathSegment ?: DEFAULT_NAME
                val size = cursor.getLong(1).takeIf { !cursor.isNull(1) } ?: sizeOf(resolver, uri)
                name to size
            }
        }.getOrNull()?.takeIf { it.second >= 0 }

    private fun sizeOf(resolver: ContentResolver, uri: Uri): Long =
        runCatching { resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1L

    companion object {
        private const val TITLE_LENGTH = 60
        private const val DEFAULT_MIME_TYPE = "application/octet-stream"
        private const val DEFAULT_NAME = "file"

        fun fromIntent(intent: Intent): SharedItems {
            val streams = buildList {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let(::add)
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let(::addAll)
            }
            val fromClip = intent.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } }.orEmpty()
            val uris = (streams + fromClip).distinct()
            return SharedItems(uris, intent.getStringExtra(Intent.EXTRA_TEXT).takeIf { uris.isEmpty() })
        }
    }
}
