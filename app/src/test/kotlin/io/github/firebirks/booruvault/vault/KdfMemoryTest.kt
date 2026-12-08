package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.Kdf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * BouncyCastle keeps all of Argon2's memory on the heap. A derivation that asks for more than the
 * phone gives the app, though no more than the ceiling allows, or that runs out of it, must be
 * said, not end the app: as a want of memory, which may pass, not as a damaged vault.
 */
class KdfMemoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }
    private val mib = 1024L * 1024

    @Test
    fun `what the app writes fits a small heap, the ceiling only a large one`() {
        val written = Kdf.newParams()
        assertTrue(Kdf.fits(written, maxHeap = 128 * mib))
        val ceiling = written.copy(memoryKiB = Kdf.MAX_MEMORY_KIB)
        assertFalse(Kdf.fits(ceiling, maxHeap = 256 * mib))
        assertTrue(Kdf.fits(ceiling, maxHeap = 512 * mib))
    }

    @Test
    fun `an unlock that runs out of memory says so`() = runBlocking {
        val root = tmp.newFolder()
        VaultManager(root, json).create("password".toCharArray(), Kdf.newParams(memoryKiB = 1024, iterations = 1))
        val starved = VaultManager(root, json, derive = { _, _ -> throw OutOfMemoryError("Argon2") })
        try {
            starved.unlock("password".toCharArray())
            fail("the unlock must not succeed, nor end the app")
        } catch (_: KdfMemoryException) {
        }
        assertEquals(VaultState.Locked, starved.state.value)
    }

    @Test
    fun `a password change whose new key runs out of memory says so and changes nothing`() = runBlocking {
        val root = tmp.newFolder()
        VaultManager(root, json).create("password".toCharArray(), Kdf.newParams(memoryKiB = 1024, iterations = 1))
        val before = File(root, "vault.json").readBytes()
        var calls = 0
        // The old password's key derives; the new one's, with the app's own parameters, runs out.
        val vault = VaultManager(root, json, derive = { password, params ->
            if (++calls == 2) throw OutOfMemoryError("Argon2") else Kdf.derive(password, params)
        })
        val new = "another password".toCharArray()
        try {
            vault.changePassword("password".toCharArray(), new)
            fail("the password change must not succeed, nor end the app")
        } catch (_: KdfMemoryException) {
        }
        assertArrayEquals(before, File(root, "vault.json").readBytes())
        assertTrue(new.all { it == '\u0000' })
        assertTrue(vault.unlock("password".toCharArray()))
    }

    @Test
    fun `a header asking for more memory than the heap has is a want of memory, an altered one is damage`() = runBlocking {
        val root = tmp.newFolder()
        VaultManager(root, json).create("password".toCharArray(), Kdf.newParams(memoryKiB = 1024, iterations = 1))
        val header = json.decodeFromString(VaultHeader.serializer(), File(root, "vault.json").readText())
        val big = header.copy(kdf = header.kdf.copy(memoryKiB = Kdf.MAX_MEMORY_KIB))
        File(root, "vault.json").writeText(json.encodeToString(VaultHeader.serializer(), big))
        if (!Kdf.fits(big.kdf)) {
            try {
                VaultManager(root, json).unlock("password".toCharArray())
                fail("the unlock must not succeed, nor end the app")
            } catch (_: KdfMemoryException) {
            }
        }
        val altered = header.copy(kdf = header.kdf.copy(memoryKiB = Kdf.MAX_MEMORY_KIB * 2))
        File(root, "vault.json").writeText(json.encodeToString(VaultHeader.serializer(), altered))
        try {
            VaultManager(root, json).unlock("password".toCharArray())
            fail("the unlock must not succeed, nor end the app")
        } catch (_: VaultHeaderException) {
        }
    }
}
