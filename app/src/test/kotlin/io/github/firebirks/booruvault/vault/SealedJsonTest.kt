package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.EcCurve
import io.github.firebirks.booruvault.vault.crypto.EcKeys
import io.github.firebirks.booruvault.vault.crypto.HybridKem
import io.github.firebirks.booruvault.vault.crypto.HybridKeys
import io.github.firebirks.booruvault.vault.crypto.HybridRecipient
import io.github.firebirks.booruvault.vault.crypto.P256Keys
import io.github.firebirks.booruvault.vault.crypto.P256Recipient
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SealedJsonTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val pair = EcKeys.generate(EcCurve.P256)
    private val p256Keys = P256Keys(P256Recipient.fromEncoded(pair.public.encoded), pair.private)
    private val keys = HybridKem.generate().let { HybridKeys(HybridRecipient(it.publicKey), it.privateKey) }

    @Test
    fun ofTwoSavesRacingTheCopyTakenLaterIsLeft() {
        // As the cookie jar's queued save and the one made on lock do.
        val store = SealedJson(File(tmp.root, "cookies.bin"), String.serializer(), Json)
        var state = "old"
        val taken = CountDownLatch(1)
        val overtaken = CountDownLatch(1)
        val first = thread {
            store.write(keys.recipient) {
                val copy = state
                taken.countDown()
                // Left behind while the other save runs, unless it is held back.
                overtaken.await(500, TimeUnit.MILLISECONDS)
                copy
            }
        }
        taken.await()
        state = "new"
        store.write(keys.recipient) { state }
        overtaken.countDown()
        first.join()
        assertEquals("new", (store.read(keys) as SealedRead.Found).value)
    }

    @Test
    fun aP256VaultStillSavesAndReadsJson() {
        val store = SealedJson(File(tmp.root, "settings.bin"), String.serializer(), Json)
        store.write(p256Keys.recipient, "value")
        assertEquals("value", (store.read(p256Keys) as SealedRead.Found).value)
    }

    @Test
    fun aReadCutShortByAWipeOfItsKeysIsStaleAndTheFileStays() {
        val file = File(tmp.root, "settings.bin")
        val store = SealedJson(file, String.serializer(), Json)
        store.write(keys.recipient, "value")
        val before = file.readBytes()
        keys.destroyPrivateKeys()
        var told = false
        val read = store.read(keys, isCurrent = { false }) { told = true }
        assertSame(SealedRead.Stale, read)
        assertFalse("onUnreadable not called", told)
        assertTrue(file.exists())
        assertFalse(File(tmp.root, "settings.bin.corrupt").exists())
        assertArrayEquals(before, file.readBytes())
    }

    @Test
    fun aDamagedFileReadWithCurrentKeysIsSetAside() {
        val file = File(tmp.root, "settings.bin")
        val store = SealedJson(file, String.serializer(), Json)
        store.write(keys.recipient, "value")
        file.writeBytes(file.readBytes().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() })
        var told = false
        val read = store.read(keys, isCurrent = { true }) { told = true }
        assertSame(SealedRead.Absent, read)
        assertTrue(told)
        assertFalse(file.exists())
        assertTrue(File(tmp.root, "settings.bin.corrupt").exists())
    }

    @Test
    fun aFileSetAsideComesBackOnceItsKeyIsAtHand() {
        val file = File(tmp.root, "settings.bin")
        val setAside = File(tmp.root, "settings.bin.corrupt")
        val store = SealedJson(file, String.serializer(), Json)
        store.write(keys.recipient, "value")
        val sealed = file.readBytes()
        // Sound, but sealed to a key the vault could not read then.
        assertSame(SealedRead.Absent, store.read(p256Keys))
        assertSame(SealedRead.Absent, store.bringBack(p256Keys))
        assertArrayEquals("still aside, as it was", sealed, setAside.readBytes())
        store.write(p256Keys.recipient, "stand-in")

        assertEquals("value", (store.bringBack(keys) as SealedRead.Found).value)

        assertFalse(setAside.exists())
        assertArrayEquals(sealed, file.readBytes())
        assertSame("nothing is aside any more", SealedRead.Absent, store.bringBack(keys))
    }

    @Test
    fun bringingBackCutShortByAWipeOfTheKeysIsStaleAndLeavesTheFileAside() {
        val setAside = File(tmp.root, "settings.bin.corrupt")
        val store = SealedJson(File(tmp.root, "settings.bin"), String.serializer(), Json)
        SealedJson(setAside, String.serializer(), Json).write(keys.recipient, "value")
        keys.destroyPrivateKeys()
        assertSame(SealedRead.Stale, store.bringBack(keys, isCurrent = { false }))
        assertTrue(setAside.exists())
    }

    @Test
    fun noFileIsAbsentNotStale() {
        val store = SealedJson(File(tmp.root, "none.bin"), String.serializer(), Json)
        assertSame(SealedRead.Absent, store.read(keys, isCurrent = { false }))
    }
}
