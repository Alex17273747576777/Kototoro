package org.skepsun.kototoro.perf

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Serves the generated pages as `content://kototoro-test.pages/page_<w>x<h>.jpg`.
 *
 * The harness cannot simply hand the adapter an `http://` URL: [org.skepsun.kototoro.reader.image.AndroidRegionDecoderFactory]
 * probes a page through `ContentResolver.openInputStream`, which only understands file and content
 * URIs. With a URL the probe threw, the decode plan was never computed, and Coil decoded every page at
 * its original resolution - so the first run measured a path the reader never takes.
 *
 * A pipe-backed descriptor is deliberately not used: the region decoders seek, and a pipe cannot seek.
 * The file is opened directly instead, which is exactly what a real source does.
 */
class MeasurementContentProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = fileFor(uri) ?: throw FileNotFoundException("no page for $uri")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String = "image/jpeg"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        const val AUTHORITY = "kototoro-test.pages"

        private const val PREFIX = "page_"

        /** Registered here, drained by the provider: the provider is created before any test runs. */
        private val files = LinkedHashMap<String, File>()

        /** Publishes [file] and returns the URI the pipeline should be told about. */
        fun uriFor(file: File): Uri {
            val name = if (file.name.startsWith(PREFIX)) file.name else PREFIX + file.name
            synchronized(files) { files[name] = file }
            return Uri.parse("content://$AUTHORITY/$name")
        }

        fun fileFor(uri: Uri): File? = synchronized(files) { files[uri.lastPathSegment] }
    }
}
