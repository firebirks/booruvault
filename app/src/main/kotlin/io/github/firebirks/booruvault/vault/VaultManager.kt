package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.util.moveOver
import io.github.firebirks.booruvault.vault.crypto.Aead
import io.github.firebirks.booruvault.vault.crypto.EcCurve
import io.github.firebirks.booruvault.vault.crypto.EcKeys
import io.github.firebirks.booruvault.vault.crypto.EciesBox
import io.github.firebirks.booruvault.vault.crypto.FileLocks
import io.github.firebirks.booruvault.vault.crypto.Kdf
import io.github.firebirks.booruvault.vault.crypto.KdfParams
import io.github.firebirks.booruvault.vault.crypto.P256Keys
import io.github.firebirks.booruvault.vault.crypto.P256Recipient
import io.github.firebirks.booruvault.vault.crypto.Recipient
import io.github.firebirks.booruvault.vault.crypto.Secrets
import io.github.firebirks.booruvault.vault.crypto.VaultKeys
import io.github.firebirks.booruvault.vault.crypto.fromBase64
import io.github.firebirks.booruvault.vault.crypto.toBase64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.GeneralSecurityException
import javax.crypto.Cipher

/** The vault's only clear-text file: how to turn the password into the private key. */
@Serializable
data class VaultHeader(
    val version: Int = 1,
    val createdAt: Long,
    val kdf: KdfParams,
    /** X.509 P-256 public key; everything in the vault is sealed to it. */
    val publicKey: String,
    /** PKCS#8 private key, AES-GCM under the Argon2id key. */
    val wrappedPrivateKey: String,
    /** The same private key under a biometric-gated Keystore key, when enabled. */
    val biometricWrapped: String? = null,
    val biometricIv: String? = null,
    /** Pairs replaced by a password change whose files are still being re-sealed. */
    val retired: List<RetiredKey> = emptyList(),
)

/** A replaced key pair: its private key is boxed to the current public key, so any unlock recovers it. */
@Serializable
data class RetiredKey(val publicKey: String, val boxedPrivateKey: String)

/** The header does not hold together: altered, damaged, or not this app's to read. */
class VaultHeaderException(message: String = "vault header public key does not match the private key") : GeneralSecurityException(message)

sealed interface VaultState {
    data object Missing : VaultState

    /**
     * A header is there but cannot be read: not JSON, a version this app does not know, or
     * fields that do not decode. Nothing in the vault can be reached; it can only be deleted.
     */
    data object Damaged : VaultState
    data object Locked : VaultState
    class Unlocked(val keys: VaultKeys) : VaultState
}

/**
 * Gives an open vault what [make] returns, in one atomic step: a vault that locks meanwhile stays
 * locked, never opened again. Returns the state replaced, null if the vault was not open.
 */
internal fun MutableStateFlow<VaultState>.replaceKeys(make: (VaultState.Unlocked) -> VaultState.Unlocked): VaultState.Unlocked? =
    getAndUpdate { if (it is VaultState.Unlocked) make(it) else it } as? VaultState.Unlocked

/** Locks an open vault in one atomic step. Returns the state closed, null if it was not open. */
internal fun MutableStateFlow<VaultState>.close(): VaultState.Unlocked? =
    getAndUpdate { if (it is VaultState.Unlocked) VaultState.Locked else it } as? VaultState.Unlocked

/**
 * Owns the vault's keys. The private key exists in memory only while unlocked; the public key is
 * always available, so new content can be sealed into a locked vault.
 */
class VaultManager(
    private val root: File,
    private val json: Json,
    /** Turns a password into the key that wraps the private key: Argon2id, slow by design. */
    private val derive: (CharArray, KdfParams) -> ByteArray = Kdf::derive,
) {
    private val headerFile = File(root, "vault.json")
    private val mutex = Mutex()

    /** Guards the step that opens the vault against a lock asked for meanwhile, which [locks] counts. */
    private val gate = Any()
    private var locks = 0

    /** The header as found at start: null when there is none, a failure when it cannot be read. */
    private val found: Result<VaultHeader?> = runCatching { readHeader() }

    @Volatile
    private var header: VaultHeader? = found.getOrNull()
    private val _state = MutableStateFlow<VaultState>(stateOf(found))

    private fun stateOf(read: Result<VaultHeader?>): VaultState = when {
        read.isFailure -> VaultState.Damaged
        read.getOrNull() == null -> VaultState.Missing
        else -> VaultState.Locked
    }

    /**
     * Reads the header again, from a [VaultState.Damaged] state: a failure to read it may have
     * been the storage's for a moment, and a header that reads now is the vault, locked. The
     * one way out is to a locked vault: a header that was there at start and is not found now
     * is the storage failing again, not a vault that is missing, which the setup screen would
     * write over.
     */
    suspend fun reread() = mutex.withLock {
        if (_state.value != VaultState.Damaged) return@withLock
        val read = withContext(Dispatchers.IO) { runCatching { readHeader() } }.getOrNull() ?: return@withLock
        header = read
        _biometric.value = read.biometricWrapped != null
        _rekeyPending.value = read.retired.isNotEmpty()
        _state.value = VaultState.Locked
    }
    val state: StateFlow<VaultState> = _state.asStateFlow()

    /** The sealing key, or null before a vault exists. */
    val recipient: P256Recipient?
        get() = header?.let { P256Recipient.fromEncoded(it.publicKey.fromBase64()) }

    @PublishedApi
    internal val sealingWrites = java.util.concurrent.atomic.AtomicInteger()

    /** Writes sealing to the key they read as they began, not yet in place: see [sealing]. */
    val writesInFlight: Int get() = sealingWrites.get()

    /**
     * Runs [write] with the key files are sealed to now, counted in [writesInFlight] from before
     * the key is read until [write] returns, its file in place. After a password change,
     * [VaultRekeyer] drops the retired pair only once none is left: one that read the old key
     * could otherwise land after the re-keyer's last look, sealed to a key the vault no longer
     * has. Every write of a sealed file goes through here. Null, with nothing run, without a vault.
     */
    inline fun <T> sealing(write: (P256Recipient) -> T): T? {
        sealingWrites.incrementAndGet()
        try {
            return write(recipient ?: return null)
        } finally {
            sealingWrites.decrementAndGet()
        }
    }

    val keys: VaultKeys? get() = (_state.value as? VaultState.Unlocked)?.keys

    private val _biometric = MutableStateFlow(header?.biometricWrapped != null)

    private val _rekeyPending = MutableStateFlow(header?.retired?.isNotEmpty() == true)

    /** True while files sealed to a retired pair may remain; [VaultRekeyer] clears it. */
    val rekeyPending: StateFlow<Boolean> = _rekeyPending.asStateFlow()

    /** Whether a biometric copy of the key exists; observed by the settings switch. */
    val biometric: StateFlow<Boolean> = _biometric.asStateFlow()

    val biometricEnabled: Boolean get() = _biometric.value

    val biometricIv: ByteArray? get() = header?.biometricIv?.fromBase64()

    /** [password] is wiped by every method that takes one. */
    suspend fun create(password: CharArray, kdf: KdfParams = Kdf.newParams()) = mutex.withLock {
        withContext(Dispatchers.Default) {
            check(header == null && !headerFile.exists()) { "vault already exists" }
            val pair = EcKeys.generate(EcCurve.P256)
            val pkcs8 = pair.private.encoded
            val kek = try {
                derive(password, kdf)
            } finally {
                Secrets.wipe(password)
            }
            val wrapped = try {
                Aead.seal(kek, pkcs8, PASSWORD_AAD)
            } finally {
                kek.fill(0)
                pkcs8.fill(0)
            }
            val created = VaultHeader(
                createdAt = System.currentTimeMillis(),
                kdf = kdf,
                publicKey = pair.public.encoded.toBase64(),
                wrappedPrivateKey = wrapped.toBase64(),
            )
            root.mkdirs()
            writeHeader(created)
            header = created
            _state.value = VaultState.Unlocked(P256Keys(P256Recipient.fromEncoded(pair.public.encoded), pair.private))
        }
    }

    /** Returns false for a wrong password. */
    suspend fun unlock(password: CharArray): Boolean = mutex.withLock {
        withContext(Dispatchers.Default) {
            val current = header ?: return@withContext false.also { Secrets.wipe(password) }
            val locksBefore = synchronized(gate) { locks }
            val pkcs8 = unwrapWithPassword(current, password) ?: return@withContext false
            finishUnlock(current, pkcs8, locksBefore)
            true
        }
    }

    /**
     * Drops the private keys, the retired ones with the current. The JCA key objects cannot be
     * overwritten from Kotlin; once nothing references them the GC frees their native copies,
     * which BoringSSL clears on release. Asked for while an unlock is still turning the password
     * into the key, which takes a while by design, it holds: the vault does not open after it.
     */
    fun lock() {
        val closed = synchronized(gate) {
            locks++
            _state.close()
        }
        closed?.keys?.destroyPrivateKeys()
    }

    /**
     * Changes the password and replaces the key pair with it, so that an old copy of the header
     * opened with the old password is worth nothing once every file is re-sealed. The old pair is
     * kept boxed to the new public key until [VaultRekeyer] has re-sealed everything. The
     * biometric copy, which held the old key, is dropped; the user can enrol again.
     */
    suspend fun changePassword(old: CharArray, new: CharArray): Boolean = mutex.withLock {
        withContext(Dispatchers.Default) {
            val current = header ?: return@withContext false.also {
                Secrets.wipe(old)
                Secrets.wipe(new)
            }
            val oldPkcs8 = unwrapWithPassword(current, old) ?: return@withContext false.also { Secrets.wipe(new) }
            val oldKeys = try {
                withRetired(current, P256Keys(P256Recipient.fromEncoded(current.publicKey.fromBase64()), EcKeys.privateKey(oldPkcs8, EcCurve.P256)))
            } finally {
                oldPkcs8.fill(0)
            }
            if (!EcKeys.isPair(oldKeys.privateKey, oldKeys.recipient.key)) throw VaultHeaderException()
            val pair = EcKeys.generate(EcCurve.P256)
            val recipient = P256Recipient.fromEncoded(pair.public.encoded)
            val kdf = Kdf.newParams()
            val kek = try {
                Kdf.derive(new, kdf)
            } finally {
                Secrets.wipe(new)
            }
            val pkcs8 = pair.private.encoded
            val wrapped = try {
                Aead.seal(kek, pkcs8, PASSWORD_AAD)
            } finally {
                kek.fill(0)
                pkcs8.fill(0)
            }
            val retiredKeys = listOf(oldKeys.withRetired(emptyList())) + oldKeys.retired
            val retired = retiredKeys.filterIsInstance<P256Keys>().map { boxRetired(recipient, it) }
            val updated = current.copy(
                kdf = kdf,
                publicKey = pair.public.encoded.toBase64(),
                wrappedPrivateKey = wrapped.toBase64(),
                biometricWrapped = null,
                biometricIv = null,
                retired = retired,
            )
            writeHeader(updated)
            header = updated
            _biometric.value = false
            _rekeyPending.value = true
            val opened = VaultState.Unlocked(P256Keys(recipient, pair.private, retiredKeys))
            // Locked meanwhile: the new keys go to no one.
            if (_state.replaceKeys { opened } == null) opened.keys.destroyPrivateKeys()
            true
        }
    }

    /**
     * Called once no file is sealed to a retired pair any more, every one re-sealed to
     * [resealedTo]: the retired pairs are forgotten, unless a password change since has retired
     * [resealedTo] as well.
     */
    suspend fun retireFinished(resealedTo: Recipient) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = header ?: return@withContext
            if (current.retired.isEmpty()) return@withContext
            if (!current.publicKey.fromBase64().contentEquals(resealedTo.encoded)) return@withContext
            val updated = current.copy(retired = emptyList())
            writeHeader(updated)
            header = updated
            _rekeyPending.value = false
            _state.replaceKeys { VaultState.Unlocked(it.keys.withRetired(emptyList())) }
                ?.keys?.retired?.forEach { it.destroyPrivateKeys() }
        }
    }

    private fun boxRetired(recipient: P256Recipient, keys: P256Keys): RetiredKey {
        val pkcs8 = keys.privateKey.encoded
        val boxed = try {
            EciesBox.seal(recipient, pkcs8, RETIRED_AAD)
        } finally {
            pkcs8.fill(0)
        }
        return RetiredKey(keys.recipient.encoded.toBase64(), boxed.toBase64())
    }

    /** [keys] together with the retired pairs of [current] that they can recover. */
    private fun withRetired(current: VaultHeader, keys: P256Keys): P256Keys {
        if (current.retired.isEmpty()) return keys
        val retired = current.retired.mapNotNull { entry ->
            val pkcs8 = try {
                EciesBox.open(keys, entry.boxedPrivateKey.fromBase64(), RETIRED_AAD)
            } catch (_: GeneralSecurityException) {
                // A damaged entry: its files are unreadable either way.
                return@mapNotNull null
            } catch (_: IllegalArgumentException) {
                return@mapNotNull null
            }
            val pair = try {
                P256Keys(P256Recipient.fromEncoded(entry.publicKey.fromBase64()), EcKeys.privateKey(pkcs8, EcCurve.P256))
            } finally {
                pkcs8.fill(0)
            }
            pair.takeIf { EcKeys.isPair(it.privateKey, it.recipient.key) }
        }
        return P256Keys(keys.recipient, keys.privateKey, retired)
    }

    /** Stores the private key under [cipher], an ENCRYPT_MODE cipher the user just authorised. */
    suspend fun enableBiometric(cipher: Cipher) = mutex.withLock {
        withContext(Dispatchers.Default) {
            val current = header ?: error("no vault")
            val unlocked = keys as? P256Keys ?: error("vault locked")
            val pkcs8 = unlocked.privateKey.encoded
            val wrapped = try {
                cipher.doFinal(pkcs8)
            } finally {
                pkcs8.fill(0)
            }
            val updated = current.copy(biometricWrapped = wrapped.toBase64(), biometricIv = cipher.iv.toBase64())
            writeHeader(updated)
            header = updated
            _biometric.value = true
        }
    }

    /** [cipher] is a DECRYPT_MODE cipher the user just authorised with a fingerprint or face. */
    suspend fun unlockWithBiometric(cipher: Cipher): Boolean = mutex.withLock {
        withContext(Dispatchers.Default) {
            val current = header ?: return@withContext false
            val wrapped = current.biometricWrapped?.fromBase64() ?: return@withContext false
            val locksBefore = synchronized(gate) { locks }
            val pkcs8 = try {
                cipher.doFinal(wrapped)
            } catch (_: GeneralSecurityException) {
                return@withContext false
            }
            finishUnlock(current, pkcs8, locksBefore)
            true
        }
    }

    suspend fun disableBiometric() = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = header ?: return@withContext
            if (current.biometricWrapped == null) return@withContext
            val updated = current.copy(biometricWrapped = null, biometricIv = null)
            writeHeader(updated)
            header = updated
            _biometric.value = false
        }
    }

    /**
     * The header as a backup carries it: without the biometric copy of the key, which only this
     * phone's Keystore opens. The retired pairs stay, for the files a password change has not
     * re-sealed yet. Null when there is no vault.
     */
    fun headerForBackup(): VaultHeader? = header?.copy(biometricWrapped = null, biometricIv = null)

    /**
     * Makes [staged], the files of a vault brought back from a backup, the vault, where there is
     * none: it comes locked, to be opened with the password it had when it was backed up. Its
     * header is read as any header is, and one this app cannot use is refused with the vault
     * still missing. A biometric copy of the key, were one there, is dropped: its Keystore key
     * stayed on the phone it was made on.
     */
    suspend fun adopt(staged: File) = mutex.withLock {
        withContext(Dispatchers.IO) {
            check(header == null && _state.value == VaultState.Missing && !headerFile.exists()) { "vault already exists" }
            val read = readHeader(File(staged, headerFile.name)) ?: throw VaultHeaderException("no vault header to restore")
            val adopted = read.copy(biometricWrapped = null, biometricIv = null)
            writeHeader(adopted, staged)
            // Whatever is left where the vault goes belongs to no vault: there is no header for it.
            root.deleteRecursively()
            if (!staged.moveOver(root)) throw java.io.IOException("cannot put the restored vault in place")
            header = adopted
            _biometric.value = false
            _rekeyPending.value = adopted.retired.isNotEmpty()
            _state.value = VaultState.Locked
        }
    }

    /** Deletes the vault and everything in it. Irreversible. */
    suspend fun destroy() = mutex.withLock {
        withContext(Dispatchers.IO) {
            val unlocked = _state.value as? VaultState.Unlocked
            _state.value = VaultState.Missing
            header = null
            _biometric.value = false
            _rekeyPending.value = false
            unlocked?.keys?.destroyPrivateKeys()
            root.deleteRecursively()
        }
    }

    private fun unwrapWithPassword(current: VaultHeader, password: CharArray): ByteArray? {
        // Parameters this app would not write, or that ask for more memory than the phone gives
        // the app: the header was altered, and the unlock must say so rather than end the app.
        if (!Kdf.sane(current.kdf) || !Kdf.fits(current.kdf)) {
            Secrets.wipe(password)
            throw VaultHeaderException("the vault's key derivation asks for more than this app would")
        }
        val kek = try {
            derive(password, current.kdf)
        } catch (e: OutOfMemoryError) {
            throw VaultHeaderException("the vault's key derivation asks for more memory than the app has")
        } finally {
            Secrets.wipe(password)
        }
        return try {
            Aead.open(kek, current.wrappedPrivateKey.fromBase64(), PASSWORD_AAD)
        } catch (_: GeneralSecurityException) {
            null
        } finally {
            kek.fill(0)
        }
    }

    /**
     * Opens the vault with the private key, unless a lock was asked for since [locksBefore] was
     * taken: then the key is dropped and the vault stays locked, as it was to be. Throws
     * [VaultHeaderException] when the header's public key is not this private key's.
     */
    private fun finishUnlock(current: VaultHeader, pkcs8: ByteArray, locksBefore: Int) {
        val privateKey = try {
            EcKeys.privateKey(pkcs8, EcCurve.P256)
        } finally {
            pkcs8.fill(0)
        }
        val recipient = P256Recipient.fromEncoded(current.publicKey.fromBase64())
        if (!EcKeys.isPair(privateKey, recipient.key)) throw VaultHeaderException()
        val keys = withRetired(current, P256Keys(recipient, privateKey))
        val opened = synchronized(gate) {
            (locks == locksBefore).also { if (it) _state.value = VaultState.Unlocked(keys) }
        }
        if (!opened) keys.destroyPrivateKeys()
    }

    /**
     * Null when there is no header; throws when there is one this app cannot use, so that the
     * vault is reported as damaged at start rather than failing at the unlock, or crashing.
     */
    private fun readHeader(from: File = headerFile): VaultHeader? {
        val file = from.takeIf { it.exists() } ?: return null
        val read = json.decodeFromString(VaultHeader.serializer(), file.readText())
        if (read.version != 1) throw VaultHeaderException("vault header version ${read.version} is not known to this app")
        // Everything the unlock will decode, decoded now: a field that is not what it says is a damaged header.
        P256Recipient.fromEncoded(read.publicKey.fromBase64())
        read.wrappedPrivateKey.fromBase64()
        read.biometricWrapped?.fromBase64()
        read.biometricIv?.fromBase64()
        read.retired.forEach {
            it.publicKey.fromBase64()
            it.boxedPrivateKey.fromBase64()
        }
        return read
    }

    // Under the header's lock, which the store's start-up sweep takes before it deletes a
    // vault.json.tmp left by an interrupted write: one being written now is not a leftover.
    private fun writeHeader(value: VaultHeader, dir: File = root) {
        val target = File(dir, headerFile.name)
        synchronized(FileLocks.of(target)) {
            val tmp = File(dir, "vault.json.tmp")
            tmp.outputStream().use { out ->
                out.write(json.encodeToString(VaultHeader.serializer(), value).toByteArray())
                out.fd.sync()
            }
            if (!tmp.moveOver(target)) throw java.io.IOException("cannot write vault header")
        }
    }

    private companion object {
        val PASSWORD_AAD = "BooruVault private key v1".toByteArray()
        val RETIRED_AAD = "BooruVault retired key v1".toByteArray()
    }
}
