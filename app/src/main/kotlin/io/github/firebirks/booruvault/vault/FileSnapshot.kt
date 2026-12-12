package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.FileLocks
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.Objects

/**
 * A file as it was when looked at: its identity on storage, where the platform tells it, its time
 * and its length. A file put in place by a rename is another one, even when its time, to the
 * second, and its padded length are the same.
 */
internal class FileSnapshot private constructor(
    private val identity: Any?,
    /** The file's time when it was looked at. */
    val lastModified: Long,
    /** The file's length when it was looked at. */
    val length: Long,
) {
    /** Whether [file] is still there, the same file, with the same time and length. */
    fun matches(file: File): Boolean = file.isFile && of(file) == this

    override fun equals(other: Any?): Boolean =
        other is FileSnapshot && identity == other.identity && lastModified == other.lastModified && length == other.length

    override fun hashCode(): Int = Objects.hash(identity, lastModified, length)

    companion object {
        fun of(file: File): FileSnapshot = FileSnapshot(identityOf(file), file.lastModified(), file.length())

        private fun identityOf(file: File): Any? =
            runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey() }.getOrNull()
    }
}

/**
 * Under [FileLocks.of] [file], the lock the vault's saves and deletions take: deletes only if
 * [snapshot] still matches. A file rewritten or replaced since it was looked at is not the one
 * that was judged, and stays.
 */
internal fun deleteIfUnchanged(file: File, snapshot: FileSnapshot): Boolean =
    synchronized(FileLocks.of(file)) { snapshot.matches(file) && file.delete() }
