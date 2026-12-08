package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.EcCurve
import io.github.firebirks.booruvault.vault.crypto.EcKeys
import io.github.firebirks.booruvault.vault.crypto.HybridKem
import io.github.firebirks.booruvault.vault.crypto.HybridKeys
import io.github.firebirks.booruvault.vault.crypto.HybridRecipient
import io.github.firebirks.booruvault.vault.crypto.P256Keys
import io.github.firebirks.booruvault.vault.crypto.P256Recipient
import io.github.firebirks.booruvault.vault.crypto.SealedBlob
import io.github.firebirks.booruvault.vault.crypto.SyncedFileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import kotlin.concurrent.thread

class SealedBlobTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val pair = EcKeys.generate(EcCurve.P256)
    private val p256Keys = P256Keys(P256Recipient.fromEncoded(pair.public.encoded), pair.private)
    private val keys = HybridKem.generate().let { HybridKeys(HybridRecipient(it.publicKey), it.privateKey) }

    @Test
    fun aSyncedStreamClosedAgainThrowsNothing() {
        val out = SyncedFileOutputStream(tmp.newFile())
        out.write(1)
        out.close()
        // As Android's finalizer of a FileOutputStream does, closed or not.
        out.close()
    }

    @Test
    fun writesRacingForOneFileLeaveItWhole() {
        // As a save of the cookie jar does when the vault locks while another save is running.
        val file = File(tmp.root, "cookies.bin")
        val contents = List(4) { i -> ByteArray(200_000) { i.toByte() } }
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        contents.map { bytes ->
            thread {
                repeat(25) {
                    try {
                        SealedBlob.write(file, keys.recipient, bytes)
                    } catch (e: Exception) {
                        failures += e
                    }
                }
            }
        }.forEach { it.join() }

        assertEquals(emptyList<Throwable>(), failures)
        val read = SealedBlob.read(file, keys)!!
        assertTrue(contents.any { it.contentEquals(read) })
    }

    @Test
    fun aP256VaultStillWritesAndReadsABlob() {
        val file = File(tmp.root, "config.bin")
        SealedBlob.write(file, p256Keys.recipient, byteArrayOf(1, 2, 3))
        assertEquals(2.toByte(), io.github.firebirks.booruvault.vault.crypto.SealedFormat.versionOf(file))
        assertEquals(listOf<Byte>(1, 2, 3), SealedBlob.read(file, p256Keys)!!.toList())
    }
}
