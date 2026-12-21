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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** How an import or an export ended: what [TransferRunner] keeps until it is shown. */
sealed interface TransferOutcome {
    /** The same, without the names of files and folders, which a locked vault does not leave in memory. */
    fun withoutNames(): TransferOutcome
}

/** A file that could not be imported: which, and why. */
data class ImportFailure(val name: String, val problem: Problem)

/** [leftOut] files were not imported because the vault locked first; one [failed] on its own account. */
data class ImportResult(
    val imported: Int,
    val failed: Int = 0,
    val firstFailure: ImportFailure? = null,
    val originalsNotDeleted: Int = 0,
    val leftOut: Int = 0,
) : TransferOutcome {
    override fun withoutNames() = copy(firstFailure = null)
}

/** How many of the files were written, where, and what stopped the first that was not, or the lock that stopped the rest. */
data class ExportResult(val done: Int, val total: Int, val folderName: String?, val firstProblem: Problem?) : TransferOutcome {
    val failed: Int get() = total - done

    override fun withoutNames() = copy(folderName = null, firstProblem = firstProblem?.copy(detail = null))
}

/** One file was exported where the user chose. */
data object FileExported : TransferOutcome {
    override fun withoutNames() = this
}

/** The work ended before it could tell one file from another. */
data class TransferFailed(val importing: Boolean, val problem: Problem) : TransferOutcome {
    override fun withoutNames() = copy(problem = problem.copy(detail = null))
}

/** Moving files between the device and the vault. Plaintext only ever streams through memory. */
class VaultTransfer(private val context: Context, private val store: VaultStore) {
    private val resolver: ContentResolver get() = context.contentResolver

    /** Imports [uris], one after the other, until the vault locks: see [importEach]. */
    suspend fun import(uris: List<Uri>, deleteOriginals: Boolean, onProgress: (Int, Int) -> Unit): ImportResult =
        withContext(Dispatchers.IO) { importEach(uris, store::unlocked, onProgress) { importOne(it, deleteOriginals) } }

    private suspend fun importOne(uri: Uri, deleteOriginal: Boolean): Imported {
        val id = store.newId()
        var name = uri.lastPathSegment ?: "file"
        try {
            val (described, declared) = describe(uri)
            name = described
            if (declared != null && declared > VaultStore.MAX_MEDIA_BYTES) throw MediaTooLargeException()
            val mime = resolver.getType(uri)?.takeIf { it != "application/octet-stream" }
                ?: Mime.fromExtension(name.substringAfterLast('.', ""))
            val size = store.writeMedia(id) { out ->
                resolver.openInputStream(uri)?.use { copyWiping(SourceStream(it), out, ::requireUnlocked) } ?: throw ProblemException(Problem.Code.FILE_UNREADABLE, name)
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
            val left = deleteOriginal && !runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)
            return Imported.Done(originalLeft = left)
        } catch (e: Exception) {
            store.discard(id)
            if (e is CancellationException) throw e
            return Imported.Failed(ImportFailure(name, e.importProblem(name)))
        }
    }

    /**
     * Writes decrypted copies into a folder the user picked, until the vault locks. A file the
     * folder refuses, or that cannot be written, is counted and the first reason kept, so the
     * message can say what went where rather than just how many.
     */
    suspend fun exportToFolder(items: List<VaultItem>, tree: Uri, onProgress: (Int, Int) -> Unit): ExportResult =
        withContext(Dispatchers.IO) {
            val folder = DocumentFile.fromTreeUri(context, tree) ?: throw ProblemException(Problem.Code.FOLDER_UNAVAILABLE)
            exportEach(items, folder.name, store::unlocked, onProgress) { item ->
                val target = folder.createFile(item.mimeType, item.fileName) ?: return@exportEach Problem(Problem.Code.STORAGE_WRITE, item.fileName)
                try {
                    write(item, target.uri)
                    null
                } catch (e: Exception) {
                    // One that never opened is there all the same, empty.
                    target.delete()
                    if (e is CancellationException) throw e
                    e.writeProblem(item.fileName)
                }
            }
        }

    /** Writes a decrypted copy of [item] into the document the user picked; what stops it is thrown as a [ProblemException]. */
    suspend fun exportTo(item: VaultItem, target: Uri) = withContext(Dispatchers.IO) {
        try {
            write(item, target)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            throw ProblemException(e.writeProblem(item.fileName), e)
        }
    }

    private fun write(item: VaultItem, target: Uri) {
        // The item first: opening the document empties it, which one that does not open must not cost.
        store.openMedia(item.id).use { media ->
            writeCopy(
                open = { resolver.openOutputStream(target, "wt") ?: throw IOException("cannot write $target") },
                discard = { discard(target) },
            ) { copyWiping(media.inputStream(), it, ::requireUnlocked) }
        }
    }

    /** A lock ends the copy under way too, between one buffer and the next. */
    private fun requireUnlocked() {
        if (!store.unlocked) throw VaultLockedException()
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

/** What became of one file of an import. */
internal sealed interface Imported {
    /** In the vault; [originalLeft] when its original was to be deleted and could not be. */
    data class Done(val originalLeft: Boolean = false) : Imported
    data class Failed(val failure: ImportFailure) : Imported
}

/**
 * Imports [files] with [one], in order. A lock stops it: the file it lands on, which then fails
 * for want of the keys, and those after it are left out, and counted as that.
 */
internal suspend fun <F> importEach(files: List<F>, unlocked: () -> Boolean, onProgress: (Int, Int) -> Unit, one: suspend (F) -> Imported): ImportResult {
    var result = ImportResult(0)
    for ((index, file) in files.withIndex()) {
        currentCoroutineContext().ensureActive()
        if (!unlocked()) return result.copy(leftOut = files.size - index)
        onProgress(index, files.size)
        result = when (val it = one(file)) {
            is Imported.Done -> result.copy(imported = result.imported + 1, originalsNotDeleted = result.originalsNotDeleted + if (it.originalLeft) 1 else 0)
            is Imported.Failed ->
                if (unlocked()) result.copy(failed = result.failed + 1, firstFailure = result.firstFailure ?: it.failure)
                else return result.copy(leftOut = files.size - index)
        }
    }
    onProgress(files.size, files.size)
    return result
}

/** Exports [items] into [folderName] with [one], which returns what stopped it, in order; a lock stops it, and is then the reason given. */
internal suspend fun <F> exportEach(items: List<F>, folderName: String?, unlocked: () -> Boolean, onProgress: (Int, Int) -> Unit, one: suspend (F) -> Problem?): ExportResult {
    var done = 0
    var firstProblem: Problem? = null
    for ((index, item) in items.withIndex()) {
        currentCoroutineContext().ensureActive()
        onProgress(index, items.size)
        val problem = if (unlocked()) one(item) else Problem(Problem.Code.VAULT_LOCKED)
        if (problem == null) done++
        else if (!unlocked()) return ExportResult(done, items.size, folderName, Problem(Problem.Code.VAULT_LOCKED))
        else if (firstProblem == null) firstProblem = problem
    }
    onProgress(items.size, items.size)
    return ExportResult(done, items.size, folderName, firstProblem)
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

/** Like copyTo, but the plaintext passing through the buffer does not outlive the copy, and [proceed] may end it, by throwing, before each. */
internal fun copyWiping(input: InputStream, output: OutputStream, proceed: () -> Unit = {}) {
    val buffer = ByteArray(256 * 1024)
    try {
        while (true) {
            proceed()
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
