package io.github.firebirks.booruvault.vault

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import io.github.firebirks.booruvault.util.HasProblem
import io.github.firebirks.booruvault.util.Mime
import io.github.firebirks.booruvault.util.Problem
import io.github.firebirks.booruvault.util.ProblemException
import io.github.firebirks.booruvault.util.safeFileName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Moving files between the device and the vault. Plaintext only ever streams through memory. */
class VaultTransfer(private val context: Context, private val store: VaultStore) {
    private val resolver: ContentResolver get() = context.contentResolver

    /** A file that could not be imported: which, and why. */
    data class Failure(val name: String, val problem: Problem)

    data class ImportResult(val imported: Int, val failures: List<Failure>, val originalsNotDeleted: Int) {
        val failed: Int get() = failures.size
    }

    /** How many of the files were written, where, and what stopped the first that was not. */
    data class ExportResult(val done: Int, val total: Int, val folderName: String?, val firstProblem: Problem?) {
        val failed: Int get() = total - done
    }

    suspend fun import(uris: List<Uri>, deleteOriginals: Boolean, onProgress: (Int, Int) -> Unit): ImportResult =
        withContext(Dispatchers.IO) {
            var imported = 0
            val failures = ArrayList<Failure>()
            var notDeleted = 0
            uris.forEachIndexed { index, uri ->
                ensureActive()
                onProgress(index, uris.size)
                val id = store.newId()
                var name = uri.lastPathSegment ?: "file"
                try {
                    val (described, declared) = describe(uri)
                    name = described
                    if (declared != null && declared > VaultStore.MAX_MEDIA_BYTES) throw MediaTooLargeException()
                    val mime = resolver.getType(uri)?.takeIf { it != "application/octet-stream" }
                        ?: Mime.fromExtension(name.substringAfterLast('.', ""))
                    val size = store.writeMedia(id) { out ->
                        resolver.openInputStream(uri)?.use { copyWiping(SourceStream(it), out) } ?: throw ProblemException(Problem.Code.FILE_UNREADABLE, name)
                    }
                    val thumb = store.openMedia(id).use { Thumbnails.from(it, mime) }
                    thumb.jpeg?.let {
                        try {
                            store.writeThumbnail(id, it)
                        } finally {
                            it.fill(0)
                        }
                    }
                    store.commit(
                        VaultItem(
                            id = id,
                            addedAt = System.currentTimeMillis(),
                            fileName = safeFileName(name),
                            mimeType = mime,
                            size = size,
                            width = thumb.width,
                            height = thumb.height,
                            hasThumbnail = thumb.jpeg != null,
                        ),
                    )
                    imported++
                    if (deleteOriginals) {
                        val deleted = runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)
                        if (!deleted) notDeleted++
                    }
                } catch (e: Exception) {
                    store.discard(id)
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    failures += Failure(name, e.importProblem(name))
                }
            }
            onProgress(uris.size, uris.size)
            ImportResult(imported, failures, notDeleted)
        }

    /**
     * Writes decrypted copies into a folder the user picked. A file the folder refuses, or that
     * cannot be written, is counted and the first reason kept, so the message can say what went
     * where rather than just how many.
     */
    suspend fun exportToFolder(items: List<VaultItem>, tree: Uri, onProgress: (Int, Int) -> Unit): ExportResult =
        withContext(Dispatchers.IO) {
            val folder = DocumentFile.fromTreeUri(context, tree) ?: throw ProblemException(Problem.Code.FOLDER_UNAVAILABLE)
            var done = 0
            var firstProblem: Problem? = null
            items.forEachIndexed { index, item ->
                ensureActive()
                onProgress(index, items.size)
                val target = folder.createFile(item.mimeType, item.fileName)
                if (target == null) {
                    if (firstProblem == null) firstProblem = Problem(Problem.Code.STORAGE_WRITE, item.fileName)
                    return@forEachIndexed
                }
                try {
                    write(item, target.uri)
                    done++
                } catch (e: Exception) {
                    // One that never opened is there all the same, empty.
                    target.delete()
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    if (firstProblem == null) firstProblem = e.writeProblem(item.fileName)
                }
            }
            onProgress(items.size, items.size)
            ExportResult(done, items.size, folder.name, firstProblem)
        }

    /** Writes a decrypted copy of [item] into the document the user picked; what stops it is thrown as a [ProblemException]. */
    suspend fun exportTo(item: VaultItem, target: Uri) = withContext(Dispatchers.IO) {
        try {
            write(item, target)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw ProblemException(e.writeProblem(item.fileName), e)
        }
    }

    private fun write(item: VaultItem, target: Uri) {
        // The item first: opening the document empties it, which one that does not open must not cost.
        store.openMedia(item.id).use { media ->
            writeCopy(
                open = { resolver.openOutputStream(target, "wt") ?: throw IOException("cannot write $target") },
                discard = { discard(target) },
            ) { copyWiping(media.inputStream(), it) }
        }
    }

    /** Deletes [target], or empties it where its provider does not delete: nothing of the copy stays in clear. */
    private fun discard(target: Uri) {
        val deleted = runCatching { DocumentsContract.deleteDocument(resolver, target) }.getOrDefault(false)
        if (!deleted) runCatching { resolver.openOutputStream(target, "wt")?.close() }
    }

    private fun describe(uri: Uri): Pair<String, Long?> {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val name = c.getString(0) ?: "file"
                val size = if (c.isNull(1)) null else c.getLong(1)
                return name to size
            }
        }
        return (uri.lastPathSegment ?: "file") to null
    }
}

/**
 * Writes a decrypted copy, with [copy], into what [open] opens. One that fails halfway, or as it is
 * closed, is not left where the user chose to save it, cut short and in clear: [discard] takes it
 * away. What [open] does not open was not written to, and is left alone.
 */
internal fun writeCopy(open: () -> OutputStream, discard: () -> Unit, copy: (OutputStream) -> Unit) {
    val out = open()
    try {
        out.use(copy)
    } catch (e: Throwable) {
        discard()
        throw e
    }
}

/** What stopped a file from being written out: the storage's own word, or the problem met. */
internal fun Throwable.writeProblem(name: String): Problem =
    if (this is HasProblem) problem else Problem(Problem.Code.STORAGE_WRITE, message?.takeIf { it.isNotBlank() } ?: name)

/** Like copyTo, but the plaintext passing through the buffer does not outlive the copy. */
internal fun copyWiping(input: InputStream, output: OutputStream) {
    val buffer = ByteArray(256 * 1024)
    try {
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
        }
    } finally {
        buffer.fill(0)
    }
}

/**
 * The file picked for an import, as it is read: a failure of its own is told, as [SourceUnreadable],
 * from one of the vault's storage, which the same copy writes to.
 */
internal class SourceStream(private val input: InputStream) : InputStream() {
    override fun read(): Int = reading { input.read() }
    override fun read(b: ByteArray, off: Int, len: Int): Int = reading { input.read(b, off, len) }
    override fun close() = input.close()

    private inline fun <T> reading(read: () -> T): T = try {
        read()
    } catch (e: IOException) {
        throw SourceUnreadable(e)
    }
}

/** The file picked could not be read. */
internal class SourceUnreadable(cause: IOException) : IOException(cause.message, cause)

/**
 * What stopped a file from being imported: the problem met, the file's own failure to be read,
 * or else the vault's storage refusing the write, in its own words.
 */
internal fun Throwable.importProblem(name: String): Problem {
    val detail = message?.takeIf { it.isNotBlank() } ?: name
    return when (this) {
        is HasProblem -> problem
        is SourceUnreadable -> Problem(Problem.Code.FILE_UNREADABLE, detail)
        is IOException -> Problem(Problem.Code.STORAGE_WRITE, detail)
        else -> Problem(Problem.Code.FILE_UNREADABLE, detail)
    }
}
