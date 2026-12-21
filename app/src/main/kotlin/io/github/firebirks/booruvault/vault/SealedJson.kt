package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.util.moveOver
import io.github.firebirks.booruvault.vault.crypto.FileLocks
import io.github.firebirks.booruvault.vault.crypto.Recipient
import io.github.firebirks.booruvault.vault.crypto.SealedBlob
import io.github.firebirks.booruvault.vault.crypto.VaultKeys
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * A value kept as JSON inside a sealed file. Writing needs only the public key; reading needs the
 * unlocked vault. The plaintext bytes are wiped as soon as they are encoded or decoded.
 */
class SealedJson<T>(private val file: File, private val serializer: KSerializer<T>, private val json: Json) {
    private val setAside = File(file.path + ".corrupt")

    /**
     * What there is to read. A file that cannot be read, or decoded, with keys that are still the
     * vault's own is taken for damaged: it is set aside as `.corrupt` rather than written over on
     * the next save, [onUnreadable] is told of it, and the result is [SealedRead.Absent], so that
     * whoever starts afresh for want of it can say so. It may be sound all the same, sealed to a
     * retired key the vault could not read for now: see [bringBack]. A failure after [isCurrent] has turned false, the
     * keys having been replaced or wiped by a lock or a key swap, says nothing about the file:
     * it is left where it is, [onUnreadable] is not called, and the result is [SealedRead.Stale].
     */
    fun read(keys: VaultKeys, isCurrent: () -> Boolean = { true }, onUnreadable: (Exception) -> Unit = {}): SealedRead<T> {
        val bytes = try {
            SealedBlob.read(file, keys) ?: return SealedRead.Absent
        } catch (e: Exception) {
            return failed(e, isCurrent, onUnreadable)
        }
        return try {
            SealedRead.Found(decoded(bytes))
        } catch (e: Exception) {
            failed(e, isCurrent, onUnreadable)
        }
    }

    /**
     * What an earlier [read] set aside, if it reads now, as it does once the key it was sealed to
     * is at hand again: the file is back in its place, over whatever was saved there since, which
     * is for the caller to have looked at first. [SealedRead.Absent] when nothing was set aside or
     * it still does not read, and then it stays where it is.
     */
    fun bringBack(keys: VaultKeys, isCurrent: () -> Boolean = { true }): SealedRead<T> = FileLocks.holdingBoth(setAside, file) {
        try {
            val value = SealedBlob.read(setAside, keys)?.let { SealedRead.Found(decoded(it)) }
            if (value != null && setAside.moveOver(file)) value else SealedRead.Absent
        } catch (e: Exception) {
            if (isCurrent()) SealedRead.Absent else SealedRead.Stale
        }
    }

    /** Deletes what an earlier [read] set aside: whoever clears the value means that copy too. */
    fun dropSetAside() {
        FileLocks.delete(setAside)
    }

    /** The value [bytes] hold, which are wiped either way. */
    private fun decoded(bytes: ByteArray): T = try {
        json.decodeFromString(serializer, bytes.decodeToString())
    } finally {
        bytes.fill(0)
    }

    private fun failed(cause: Exception, isCurrent: () -> Boolean, onUnreadable: (Exception) -> Unit): SealedRead<Nothing> {
        if (!isCurrent()) return SealedRead.Stale
        file.moveOver(setAside)
        onUnreadable(cause)
        return SealedRead.Absent
    }

    @Synchronized
    fun write(recipient: Recipient, value: T) {
        val bytes = json.encodeToString(serializer, value).toByteArray()
        try {
            SealedBlob.write(file, recipient, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * Writes the copy [take] returns, taken under the same lock as the write: of two saves that
     * race, the copy taken later is the one left. Null writes nothing.
     */
    @Synchronized
    fun write(recipient: Recipient, take: () -> T?) {
        write(recipient, take() ?: return)
    }

    fun delete() {
        file.delete()
    }
}

/** The outcome of [SealedJson.read]. */
sealed interface SealedRead<out T> {
    /** The value kept. */
    class Found<T>(val value: T) : SealedRead<T>

    /** No file, or one that was damaged and has been set aside. */
    data object Absent : SealedRead<kotlin.Nothing>

    /** The read failed after its keys stopped being the vault's: nothing is known of the file, read it again. */
    data object Stale : SealedRead<kotlin.Nothing>
}
