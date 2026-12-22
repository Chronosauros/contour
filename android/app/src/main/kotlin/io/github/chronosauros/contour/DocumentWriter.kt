package io.github.chronosauros.contour

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import java.io.OutputStream

/** One write to a CreateDocument result. Run on the I/O dispatcher. */
internal class DocumentWriter(
    private val open: () -> OutputStream?,
    private val isEmpty: () -> Boolean,
    private val delete: () -> Unit,
) {
    constructor(resolver: ContentResolver, uri: Uri) : this(
        open = { resolver.openOutputStream(uri, "wt") },
        isEmpty = { resolver.openInputStream(uri)?.use { it.read() == -1 } == true },
        delete = { DocumentsContract.deleteDocument(resolver, uri) },
    )

    fun write(bytes: ByteArray?): Boolean {
        var opened = false
        val saved = bytes != null && runCatching {
            val out = checkNotNull(open())
            opened = true // "wt" has truncated the document. Remove partial writes, including close failures.
            out.use { it.write(bytes) }
        }.isSuccess
        if (!saved) runCatching { if (opened || isEmpty()) delete() }
        return saved
    }
}

internal fun Context.showFileResult(saved: Boolean) {
    Toast.makeText(this, if (saved) R.string.save_txt_saved else R.string.save_txt_failed, Toast.LENGTH_SHORT).show()
}
