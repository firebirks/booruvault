package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.util.moveOver
import io.github.firebirks.booruvault.vault.crypto.Aead
import io.github.firebirks.booruvault.vault.crypto.EcCurve
import io.github.firebirks.booruvault.vault.crypto.EcKeys
import io.github.firebirks.booruvault.vault.crypto.EciesBox
import io.github.firebirks.booruvault.vault.crypto.FileLocks
import io.github.firebirks.booruvault.vault.crypto.HybridBox
import io.github.firebirks.booruvault.vault.crypto.HybridKeys
import io.github.firebirks.booruvault.vault.crypto.HybridKem
import io.github.firebirks.booruvault.vault.crypto.HybridPrivateKey
import io.github.firebirks.booruvault.vault.crypto.HybridPublicKey
import io.github.firebirks.booruvault.vault.crypto.HybridRecipient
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

/**
 * The vault's only clear-text file: how to turn the password into the private key.
 *
 * Version 1, written by 0.7.x, holds a P-256 pair: [publicKey] is its X.509 encoding and the
 * wrapped private key is its PKCS#8 encoding under the v1 password label. Version 2 holds a hybrid
 * P-384 + ML-KEM-1024 pair: [publicKey] is the hybrid public key's encoding and the wrapped
 * private key is `HybridPrivateKey.encode()` under the v2 password label. A header without a
 * `version` field is a version 1 one.
 */
@Serializable
data class VaultHeader(
    val version: Int = 1,
    val createdAt: Long,
    val kdf: KdfParams,
    /** The key everything in the vault is sealed to, encoded as the version says. */
    val publicKey: String,
    /** The private key, AES-GCM under the Argon2id key, encoded as the version says. */
    val wrappedPrivateKey: String,
    /** The same private key under a biometric-gated Keystore key, when enabled. */
    val biometricWrapped: String? = null,
    val biometricIv: String? = null,
    /** Pairs replaced by a password change whose files are still being re-sealed. */
    val retired: List<RetiredKey> = emptyList(),
) {
    companion object {
        /** The version this app writes. */
        const val CURRENT = 2
    }
}

/**
 * A replaced key pair: its private key is boxed to the current public key, so any unlock recovers it.
 *
 * In a version 1 header every entry is a P-256 pair (public key X.509, private key PKCS#8, boxed
 * with ECIES under the retired v1 label), whatever [kind] says. In a version 2 header [kind] says
 * what the pair is: [publicKey] is the old recipient's encoding, and [boxedPrivateKey] is a
 * hybrid box to the current public key of the old private key's PKCS#8 (`p256`) or
 * `HybridPrivateKey.encode()` (`hybrid`).
 */
@Serializable
data class RetiredKey(val publicKey: String, val boxedPrivateKey: String, val kind: String = P256) {
    companion object {
        const val P256 = "p256"
        const val HYBRID = "hybrid"
    }
}

/** The header does not hold together: altered, damaged, or not this app's to read. */
class VaultHeaderException(message: String = "vault header public key does not match the private key") : GeneralSecurityException(message)

/** Told to the user once after an upgrade: what it dropped on the way. A later task keeps it until it is shown. */
@Serializable
data class UpgradeNotice(val biometricWasOn: Boolean)

enum class UpgradeResult { UPGRADED, WRONG_PASSWORD, FAILED, NOT_NEEDED }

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
        publishHeader(read)
        _state.value = VaultState.Locked
    }
    val state: StateFlow<VaultState> = _state.asStateFlow()

    /** The sealing key, or null before a vault exists. */
    val recipient: Recipient?
        get() = header?.let(::recipientOf)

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
    inline fun <T> sealing(write: (Recipient) -> T): T? {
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

    private val _needsUpgrade = MutableStateFlow(header?.version == 1)

    private val _upgradeResealing = MutableStateFlow(header?.let(::resealingAfterUpgrade) == true)

    private val _upgradeNotice = MutableStateFlow<UpgradeNotice?>(null)

    /** True while the header is a version 1 one: the next password entry upgrades it. */
    val needsUpgrade: StateFlow<Boolean> = _needsUpgrade.asStateFlow()

    /** True while the header lists a P-256 pair retired by an upgrade, files sealed to it not yet re-sealed. */
    val upgradeResealing: StateFlow<Boolean> = _upgradeResealing.asStateFlow()

    /** Set by an upgrade, for the screen to tell the user once; cleared by [upgradeNoticeTaken]. */
    val upgradeNotice: StateFlow<UpgradeNotice?> = _upgradeNotice.asStateFlow()

    fun upgradeNoticeTaken() {
        _upgradeNotice.value = null
    }

    private fun resealingAfterUpgrade(h: VaultHeader): Boolean =
        h.version != 1 && h.retired.any { it.kind == RetiredKey.P256 }

    /** Makes [value] the header and brings every flow derived from it in step. */
    private fun publishHeader(value: VaultHeader?) {
        header = value
        _biometric.value = value?.biometricWrapped != null
        _rekeyPending.value = value?.retired?.isNotEmpty() == true
        _needsUpgrade.value = value?.version == 1
        _upgradeResealing.value = value?.let(::resealingAfterUpgrade) == true
    }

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
            val pair = HybridKem.generate()
            val kek = try {
                derive(password, kdf)
            } finally {
                Secrets.wipe(password)
            }
            val wrapped = try {
                wrapHybrid(kek, pair.privateKey)
            } finally {
                kek.fill(0)
            }
            val created = VaultHeader(
                version = VaultHeader.CURRENT,
                createdAt = System.currentTimeMillis(),
                kdf = kdf,
                publicKey = pair.publicKey.encoded.toBase64(),
                wrappedPrivateKey = wrapped.toBase64(),
            )
            root.mkdirs()
            writeHeader(created)
            publishHeader(created)
            _state.value = VaultState.Unlocked(HybridKeys(HybridRecipient(pair.publicKey), pair.privateKey))
        }
    }

    /** Returns false for a wrong password. */
    suspend fun unlock(password: CharArray): Boolean = mutex.withLock {
        withContext(Dispatchers.Default) {
            val current = header ?: return@withContext false.also { Secrets.wipe(password) }
            val locksBefore = synchronized(gate) { locks }
            val kek = deriveKek(current, password)
            try {
                val secret = unwrap(current, kek) ?: return@withContext false
                finishUnlock(current, secret, locksBefore, kek)
            } finally {
                kek.fill(0)
            }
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
            val oldKeys = try {
                val oldKek = deriveKek(current, old)
                try {
                    val secret = unwrap(current, oldKek) ?: return@withContext false.also { Secrets.wipe(new) }
                    openKeys(current, secret)
                } finally {
                    oldKek.fill(0)
                }
            } catch (e: Throwable) {
                Secrets.wipe(new)
                throw e
            }
            val kdf = Kdf.newParams()
            val kek = try {
                Kdf.derive(new, kdf)
            } finally {
                Secrets.wipe(new)
            }
            val (updated, opened) = try {
                if (oldKeys is P256Keys) {
                    // A version 1 vault: the very upgrade a password entry does, under the new key.
                    upgradeHeader(current, kek, oldKeys).let { (header, keys) -> header.copy(kdf = kdf) to keys }
                } else {
                    val pair = HybridKem.generate()
                    try {
                        val retiredKeys = listOf(oldKeys.withRetired(emptyList())) + oldKeys.retired
                        current.copy(
                            version = VaultHeader.CURRENT,
                            kdf = kdf,
                            publicKey = pair.publicKey.encoded.toBase64(),
                            wrappedPrivateKey = wrapHybrid(kek, pair.privateKey).toBase64(),
                            biometricWrapped = null,
                            biometricIv = null,
                            retired = retiredKeys.map { boxRetired(pair.publicKey, it) },
                        ) to HybridKeys(HybridRecipient(pair.publicKey), pair.privateKey, retiredKeys)
                    } catch (e: Throwable) {
                        pair.privateKey.wipe()
                        throw e
                    }
                }
            } finally {
                kek.fill(0)
            }
            try {
                writeHeader(updated)
            } catch (e: Throwable) {
                opened.privateKey.wipe()
                throw e
            }
            publishHeader(updated)
            if (current.version == 1) _upgradeNotice.value = UpgradeNotice(current.biometricWrapped != null)
            // Locked meanwhile: the new keys go to no one.
            if (_state.replaceKeys { VaultState.Unlocked(opened) } == null) opened.destroyPrivateKeys()
            true
        }
    }

    /**
     * For a vault open on P-256 keys, a fingerprint's doing: the same upgrade a password entry does,
     * done in place. [password] is wiped. [UpgradeResult.WRONG_PASSWORD] and [UpgradeResult.FAILED]
     * leave the vault as it was; a vault locked meanwhile stays locked, with the header upgraded.
     */
    suspend fun upgrade(password: CharArray): UpgradeResult = mutex.withLock {
        withContext(Dispatchers.Default) {
            try {
                val current = header
                if (current == null || current.version != 1 || _state.value !is VaultState.Unlocked) {
                    return@withContext UpgradeResult.NOT_NEEDED
                }
                val kek = deriveKek(current, password)
                try {
                    val secret = unwrap(current, kek) ?: return@withContext UpgradeResult.WRONG_PASSWORD
                    // The keys the password makes, not the open ones: the vault may have locked meanwhile.
                    val p256 = openKeys(current, secret) as P256Keys
                    val (updated, upgraded) = try {
                        writeUpgrade(current, kek, p256)
                    } catch (_: Exception) {
                        p256.destroyPrivateKeys()
                        return@withContext UpgradeResult.FAILED
                    }
                    publishHeader(updated)
                    _upgradeNotice.value = UpgradeNotice(current.biometricWrapped != null)
                    if (_state.replaceKeys { VaultState.Unlocked(upgraded) } == null) upgraded.destroyPrivateKeys()
                    UpgradeResult.UPGRADED
                } finally {
                    kek.fill(0)
                }
            } finally {
                Secrets.wipe(password)
            }
        }
    }

    /**
     * The version 2 header that replaces the version 1 [current], and the hybrid keys it holds, with
     * the P-256 pair [p256] and the ones retired in [current] boxed to the new key, current first.
     * The private key is wrapped under [kek], the KDF is kept, and the biometric copy is dropped.
     * Nothing is written; the new private key is wiped if this throws.
     */
    private fun upgradeHeader(current: VaultHeader, kek: ByteArray, p256: P256Keys): Pair<VaultHeader, HybridKeys> {
        val pair = HybridKem.generate()
        try {
            val retiredKeys = listOf(p256.withRetired(emptyList())) + p256.retired
            val updated = current.copy(
                version = VaultHeader.CURRENT,
                publicKey = pair.publicKey.encoded.toBase64(),
                wrappedPrivateKey = wrapHybrid(kek, pair.privateKey).toBase64(),
                biometricWrapped = null,
                biometricIv = null,
                retired = retiredKeys.map { boxRetired(pair.publicKey, it) },
            )
            return updated to HybridKeys(HybridRecipient(pair.publicKey), pair.privateKey, retiredKeys)
        } catch (e: Throwable) {
            pair.privateKey.wipe()
            throw e
        }
    }

    /** [upgradeHeader], written to disk; the header on disk is unchanged and the new key wiped if it throws. */
    private fun writeUpgrade(current: VaultHeader, kek: ByteArray, p256: P256Keys): Pair<VaultHeader, HybridKeys> {
        val built = upgradeHeader(current, kek, p256)
        try {
            writeHeader(built.first)
        } catch (e: Throwable) {
            built.second.privateKey.wipe()
            throw e
        }
        return built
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
            publishHeader(updated)
            _state.replaceKeys { VaultState.Unlocked(it.keys.withRetired(emptyList())) }
                ?.keys?.retired?.forEach { it.destroyPrivateKeys() }
        }
    }

    /** AES-GCM of the hybrid private key's encoding under [kek]; the encoding is wiped. */
    private fun wrapHybrid(kek: ByteArray, privateKey: HybridPrivateKey): ByteArray {
        val encoded = privateKey.encode()
        return try {
            Aead.seal(kek, encoded, PASSWORD_AAD_V2)
        } finally {
            encoded.fill(0)
        }
    }

    /** [keys], of either kind, boxed to the hybrid key [recipient], with its kind recorded. */
    private fun boxRetired(recipient: HybridPublicKey, keys: VaultKeys): RetiredKey {
        val (plain, kind) = when (keys) {
            is P256Keys -> keys.privateKey.encoded to RetiredKey.P256
            is HybridKeys -> keys.privateKey.encode() to RetiredKey.HYBRID
        }
        val boxed = try {
            HybridBox.seal(recipient, plain, RETIRED_AAD_V2)
        } finally {
            plain.fill(0)
        }
        return RetiredKey(keys.recipient.encoded.toBase64(), boxed.toBase64(), kind)
    }

    /** [keys] together with the retired pairs of [current] that they can recover. */
    private fun withRetired(current: VaultHeader, keys: VaultKeys): VaultKeys {
        if (current.retired.isEmpty()) return keys
        val retired = when (keys) {
            is P256Keys -> current.retired.mapNotNull { retiredV1(it, keys) }
            is HybridKeys -> current.retired.mapNotNull { retiredV2(it, keys) }
        }
        return keys.withRetired(retired)
    }

    private fun retiredV1(entry: RetiredKey, keys: P256Keys): P256Keys? {
        val pkcs8 = try {
            EciesBox.open(keys, entry.boxedPrivateKey.fromBase64(), RETIRED_AAD_V1)
        } catch (_: GeneralSecurityException) {
            // A damaged entry: its files are unreadable either way.
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val pair = try {
            P256Keys(P256Recipient.fromEncoded(entry.publicKey.fromBase64()), EcKeys.privateKey(pkcs8, EcCurve.P256))
        } catch (_: GeneralSecurityException) {
            return null
        } finally {
            pkcs8.fill(0)
        }
        return pair.takeIf { EcKeys.isPair(it.privateKey, it.recipient.key) }
    }

    private fun retiredV2(entry: RetiredKey, keys: HybridKeys): VaultKeys? {
        val plain = try {
            HybridBox.open(keys.privateKey, keys.recipient.key, entry.boxedPrivateKey.fromBase64(), RETIRED_AAD_V2)
        } catch (_: GeneralSecurityException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val publicKey = entry.publicKey.fromBase64()
        return try {
            when (entry.kind) {
                RetiredKey.P256 -> {
                    val pair = P256Keys(P256Recipient.fromEncoded(publicKey), EcKeys.privateKey(plain, EcCurve.P256))
                    pair.takeIf { EcKeys.isPair(it.privateKey, it.recipient.key) }
                }
                RetiredKey.HYBRID -> {
                    val pair = HybridKeys(HybridRecipient.fromEncoded(publicKey), HybridPrivateKey.decode(plain))
                    if (HybridKem.isPair(pair.privateKey, pair.recipient.key)) pair else null.also { pair.privateKey.wipe() }
                }
                else -> null
            }
        } catch (_: GeneralSecurityException) {
            null
        } finally {
            plain.fill(0)
        }
    }

    /** Stores the private key under [cipher], an ENCRYPT_MODE cipher the user just authorised. */
    suspend fun enableBiometric(cipher: Cipher) = mutex.withLock {
        withContext(Dispatchers.Default) {
            val current = header ?: error("no vault")
            val encoded = when (val unlocked = keys ?: error("vault locked")) {
                is P256Keys -> unlocked.privateKey.encoded
                is HybridKeys -> unlocked.privateKey.encode()
            }
            val wrapped = try {
                cipher.doFinal(encoded)
            } finally {
                encoded.fill(0)
            }
            val updated = current.copy(biometricWrapped = wrapped.toBase64(), biometricIv = cipher.iv.toBase64())
            writeHeader(updated)
            publishHeader(updated)
        }
    }

    /** [cipher] is a DECRYPT_MODE cipher the user just authorised with a fingerprint or face. */
    suspend fun unlockWithBiometric(cipher: Cipher): Boolean = mutex.withLock {
        withContext(Dispatchers.Default) {
            val current = header ?: return@withContext false
            val wrapped = current.biometricWrapped?.fromBase64() ?: return@withContext false
            val locksBefore = synchronized(gate) { locks }
            val secret = try {
                cipher.doFinal(wrapped)
            } catch (_: GeneralSecurityException) {
                return@withContext false
            }
            finishUnlock(current, secret, locksBefore)
            true
        }
    }

    suspend fun disableBiometric() = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = header ?: return@withContext
            if (current.biometricWrapped == null) return@withContext
            val updated = current.copy(biometricWrapped = null, biometricIv = null)
            writeHeader(updated)
            publishHeader(updated)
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
            publishHeader(adopted)
            _state.value = VaultState.Locked
        }
    }

    /** Deletes the vault and everything in it. Irreversible. */
    suspend fun destroy() = mutex.withLock {
        withContext(Dispatchers.IO) {
            val unlocked = _state.value as? VaultState.Unlocked
            _state.value = VaultState.Missing
            publishHeader(null)
            unlocked?.keys?.destroyPrivateKeys()
            root.deleteRecursively()
        }
    }

    /** The key that wraps the private key, from [password], which is wiped. The caller wipes the key. */
    private fun deriveKek(current: VaultHeader, password: CharArray): ByteArray {
        // Parameters this app would not write, or that ask for more memory than the phone gives
        // the app: the header was altered, and the unlock must say so rather than end the app.
        if (!Kdf.sane(current.kdf) || !Kdf.fits(current.kdf)) {
            Secrets.wipe(password)
            throw VaultHeaderException("the vault's key derivation asks for more than this app would")
        }
        return try {
            derive(password, current.kdf)
        } catch (e: OutOfMemoryError) {
            throw VaultHeaderException("the vault's key derivation asks for more memory than the app has")
        } finally {
            Secrets.wipe(password)
        }
    }

    /** The wrapped private key's encoding, or null when [kek] does not open it. */
    private fun unwrap(current: VaultHeader, kek: ByteArray): ByteArray? = try {
        Aead.open(kek, current.wrappedPrivateKey.fromBase64(), if (current.version == 1) PASSWORD_AAD_V1 else PASSWORD_AAD_V2)
    } catch (_: GeneralSecurityException) {
        null
    }

    /**
     * The keys that [secret], a private key's encoding (wiped here), and the header's public key
     * make, with the retired pairs they recover. Throws [VaultHeaderException] when the public
     * key is not this private key's.
     */
    private fun openKeys(current: VaultHeader, secret: ByteArray): VaultKeys {
        val keys: VaultKeys = if (current.version == 1) {
            val privateKey = try {
                EcKeys.privateKey(secret, EcCurve.P256)
            } finally {
                secret.fill(0)
            }
            val recipient = P256Recipient.fromEncoded(current.publicKey.fromBase64())
            if (!EcKeys.isPair(privateKey, recipient.key)) throw VaultHeaderException()
            P256Keys(recipient, privateKey)
        } else {
            val privateKey = try {
                HybridPrivateKey.decode(secret)
            } finally {
                secret.fill(0)
            }
            val recipient = HybridRecipient.fromEncoded(current.publicKey.fromBase64())
            if (!HybridKem.isPair(privateKey, recipient.key)) {
                privateKey.wipe()
                throw VaultHeaderException()
            }
            HybridKeys(recipient, privateKey)
        }
        return try {
            withRetired(current, keys)
        } catch (e: Throwable) {
            keys.destroyPrivateKeys()
            throw e
        }
    }

    private fun recipientOf(header: VaultHeader): Recipient =
        if (header.version == 1) P256Recipient.fromEncoded(header.publicKey.fromBase64())
        else HybridRecipient.fromEncoded(header.publicKey.fromBase64())

    /**
     * Opens the vault with the private key, unless a lock was asked for since [locksBefore] was
     * taken: then the key is dropped and the vault stays locked, as it was to be. Throws
     * [VaultHeaderException] when the header's public key is not this private key's.
     */
    private fun finishUnlock(current: VaultHeader, secret: ByteArray, locksBefore: Int, kek: ByteArray? = null) {
        var keys = openKeys(current, secret)
        // A password entry on a version 1 vault upgrades it. Should that fail the vault opens as it
        // does today, on P-256 keys, the header on disk as it was, to be upgraded at the next entry.
        val p256 = keys as? P256Keys
        if (kek != null && p256 != null) {
            try {
                val (updated, upgraded) = writeUpgrade(current, kek, p256)
                publishHeader(updated)
                _upgradeNotice.value = UpgradeNotice(current.biometricWrapped != null)
                keys = upgraded
            } catch (_: Exception) {
                // Left as it was: see above.
            }
        }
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
        if (read.version != 1 && read.version != VaultHeader.CURRENT) {
            throw VaultHeaderException("vault header version ${read.version} is not known to this app")
        }
        // Everything the unlock will decode, decoded now: a field that is not what it says is a damaged header.
        recipientOf(read)
        read.retired.forEach {
            // In a version 1 header every entry is P-256, whatever its kind says.
            when (if (read.version == 1) RetiredKey.P256 else it.kind) {
                RetiredKey.P256 -> P256Recipient.fromEncoded(it.publicKey.fromBase64())
                RetiredKey.HYBRID -> HybridRecipient.fromEncoded(it.publicKey.fromBase64())
                else -> throw VaultHeaderException("vault header holds a retired key of an unknown kind")
            }
        }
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

    internal companion object {
        val PASSWORD_AAD_V1 = "BooruVault private key v1".toByteArray()
        val PASSWORD_AAD_V2 = "BooruVault private key v2".toByteArray()
        val RETIRED_AAD_V1 = "BooruVault retired key v1".toByteArray()
        val RETIRED_AAD_V2 = "BooruVault retired key v2".toByteArray()
    }
}
