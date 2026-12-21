package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.util.isAbsent
import io.github.firebirks.booruvault.util.moveOver
import io.github.firebirks.booruvault.vault.crypto.Aead
import io.github.firebirks.booruvault.vault.crypto.BoxFormatException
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
import io.github.firebirks.booruvault.vault.crypto.KeyBytes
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.BufferUnderflowException
import java.security.GeneralSecurityException
import java.security.NoSuchAlgorithmException
import java.security.ProviderException
import javax.crypto.BadPaddingException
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
class VaultHeaderException(
    message: String = "vault header public key does not match the private key",
    cause: Throwable? = null,
) : GeneralSecurityException(message, cause)

/**
 * The password could not be turned into the key: Argon2 asks for more memory than this process
 * has, or ran out of it. A state of the phone, not of the vault, which may pass once other apps
 * give some back; nothing was changed.
 */
class KdfMemoryException(message: String) : Exception(message)

/** Told to the user once after an upgrade: what it dropped on the way. The vault holds it until the settings have sealed it, and they keep it until the user has seen it. */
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

    /**
     * Open with [keys]. [missingRetired] counts the retired pairs the header lists that could not
     * be read for a reason that may pass, a provider short of an algorithm for one: while one is
     * missing, nothing sealed to it is known to be lost, and nothing may be deleted or dropped on
     * its account. A retired entry proven damaged is not missing: see [VaultManager.openKeys].
     */
    class Unlocked(val keys: VaultKeys, val missingRetired: Int = 0) : VaultState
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
    /** Called before each retired entry's box is opened; tests throw from it, for a failure that may pass. */
    private val openingRetired: (RetiredKey) -> Unit = {},
    /** Called before each retired entry's public key is decoded again; tests throw from it. */
    private val decodingRetiredKey: (RetiredKey) -> Unit = {},
    /**
     * Called as what a retired entry's box authenticates is decoded; tests throw from it, as the
     * platform's decoding would.
     */
    private val decodingRetiredContent: (RetiredKey) -> Unit = {},
    /**
     * Called once a header written by an upgrade or a password change has dropped the biometric
     * copy of the key, or the vault has been deleted: the Keystore key that wrapped it opens
     * nothing the vault uses any more, and goes too. The app deletes it; a failure here changes
     * nothing of the vault.
     */
    private val onBiometricDropped: () -> Unit = {},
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

    /** A header's sealing key, with the header it was decoded from. */
    private class Decoded(val header: VaultHeader, val recipient: Recipient)

    /** The last [recipient] decoded; one pair, swapped whole, so a racing reader sees one or the other. */
    @Volatile
    private var decoded: Decoded? = null

    /**
     * The sealing key, or null before a vault exists. Decoded once per header, the hybrid key's
     * strict checks included, rather than at every sealed write; again whenever the header changes.
     */
    val recipient: Recipient?
        get() {
            val current = header ?: return null
            decoded?.let { if (it.header === current) return it.recipient }
            return recipientOf(current).also { decoded = Decoded(current, it) }
        }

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

    private val _missingRetired = MutableStateFlow(0)

    private val _upgradeWriteFailed = MutableStateFlow(false)

    private val _upgradeDeletedPending = MutableStateFlow(0)

    /** True while the header is a version 1 one: the next password entry upgrades it. */
    val needsUpgrade: StateFlow<Boolean> = _needsUpgrade.asStateFlow()

    /** True while the header lists a P-256 pair retired by an upgrade, files sealed to it not yet re-sealed. */
    val upgradeResealing: StateFlow<Boolean> = _upgradeResealing.asStateFlow()

    /** Set by an upgrade, for the screen to tell the user once; cleared by [upgradeNoticeTaken]. */
    val upgradeNotice: StateFlow<UpgradeNotice?> = _upgradeNotice.asStateFlow()

    fun upgradeNoticeTaken() {
        _upgradeNotice.value = null
    }

    /**
     * The retired pairs the header lists that the open vault does not hold for a reason that may
     * pass (see [VaultState.Unlocked.missingRetired]); 0 while locked. [VaultRekeyer] deletes
     * nothing and drops nothing while one is missing, and the upgrade and a password change refuse
     * to write a header without it.
     */
    val missingRetired: StateFlow<Int> = _missingRetired.asStateFlow()

    /**
     * True when the last password entry on a version 1 vault opened it without upgrading it: the
     * new header could not be written, or a retired entry it lists could not be read for now.
     * Cleared by an upgrade that succeeds, and at a lock.
     */
    val upgradeWriteFailed: StateFlow<Boolean> = _upgradeWriteFailed.asStateFlow()

    /**
     * Damaged files the upgrade deleted that the sealed settings do not hold yet, kept here, in
     * memory and across locks, until they do: the settings copy the count whenever they are ready
     * and call [upgradeDeletedTaken] once it is sealed. Lost only if the process ends first.
     */
    val upgradeDeletedPending: StateFlow<Int> = _upgradeDeletedPending.asStateFlow()

    /** Told by [VaultRekeyer] as damaged files go, whatever the vault's state. */
    internal fun addUpgradeDeleted(count: Int) {
        if (count > 0) _upgradeDeletedPending.update { it + count }
    }

    /** The settings have sealed [count] of [upgradeDeletedPending]; one reported since stays. */
    fun upgradeDeletedTaken(count: Int) {
        _upgradeDeletedPending.update { (it - count).coerceAtLeast(0) }
    }

    /** Brings [missingRetired] in step with the state, after each change of it. */
    private fun syncMissing() {
        _missingRetired.value = (_state.value as? VaultState.Unlocked)?.missingRetired ?: 0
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

    /**
     * Makes a new vault, open, where there is none. Whatever is left in its folder, by a deletion
     * cut short for one, belongs to no vault and goes first: the new one would otherwise take it
     * in, and carry files that nothing opens. Throws [KdfMemoryException], with no vault made, when
     * the password cannot be turned into a key for want of memory. [password] is wiped by every
     * method that takes one.
     */
    suspend fun create(password: CharArray, kdf: KdfParams = Kdf.newParams()) = mutex.withLock {
        withContext(Dispatchers.Default) {
            // A header that could not be looked at is not one that is not there: the folder is about to be cleared.
            check(header == null && _state.value == VaultState.Missing && headerFile.isAbsent()) { "vault already exists" }
            val pair = HybridKem.generate()
            val created = try {
                val kek = deriveWithin(password, kdf)
                val wrapped = try {
                    wrapHybrid(kek, pair.privateKey)
                } finally {
                    kek.fill(0)
                }
                VaultHeader(
                    version = VaultHeader.CURRENT,
                    createdAt = System.currentTimeMillis(),
                    kdf = kdf,
                    publicKey = pair.publicKey.encoded.toBase64(),
                    wrappedPrivateKey = wrapped.toBase64(),
                ).also {
                    root.deleteRecursively()
                    root.mkdirs()
                    writeHeader(it)
                }
            } catch (e: Throwable) {
                // No vault was made: the new key goes to no one.
                pair.privateKey.wipe()
                throw e
            }
            publishHeader(created)
            _state.value = VaultState.Unlocked(HybridKeys(HybridRecipient(pair.publicKey), pair.privateKey))
            syncMissing()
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
            _state.close().also {
                syncMissing()
                _upgradeWriteFailed.value = false
            }
        }
        closed?.keys?.destroyPrivateKeys()
    }

    /**
     * Changes the password and replaces the key pair with it, so that an old copy of the header
     * opened with the old password is worth nothing once every file is re-sealed. The old pair is
     * kept boxed to the new public key until [VaultRekeyer] has re-sealed everything. The
     * biometric copy, which held the old key, is dropped; the user can enrol again.
     *
     * A retired entry proven damaged is left out of the new header. Throws [VaultHeaderException],
     * with nothing changed, when one could not be read for a reason that may pass: the new header
     * would not hold it, and the files sealed to it would be lost with it. Throws
     * [KdfMemoryException] when either password cannot be turned into a key for want of memory.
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
            val (updated, opened) = try {
                // Refused before the second, slow, key derivation.
                requireAllRetired(oldKeys)
                val kdf = Kdf.newParams()
                val kek = deriveWithin(new, kdf)
                try {
                    writeUpgrade(current, kek, oldKeys, kdf)
                } finally {
                    kek.fill(0)
                }
            } catch (e: Throwable) {
                Secrets.wipe(new)
                // Nothing was written: the keys the old password made go to no one.
                oldKeys.keys.destroyPrivateKeys()
                throw e
            }
            publishHeader(updated)
            if (current.version == 1) _upgradeNotice.value = UpgradeNotice(current.biometricWrapped != null)
            _upgradeWriteFailed.value = false
            // Locked meanwhile: the new keys go to no one.
            val replaced = _state.replaceKeys { VaultState.Unlocked(opened) }
            syncMissing()
            if (replaced == null) opened.destroyPrivateKeys() else replaced.keys.destroyPrivateKeys()
            true
        }
    }

    /**
     * For a vault open on P-256 keys, a fingerprint's doing: the same upgrade a password entry does,
     * done in place. [password] is wiped. [UpgradeResult.WRONG_PASSWORD] and [UpgradeResult.FAILED]
     * leave the vault as it was, FAILED also when a retired entry could not be read for a reason
     * that may pass; a vault locked meanwhile stays locked, with the header upgraded. Throws
     * [KdfMemoryException], the vault left as it was, when the password cannot be turned into a
     * key for want of memory.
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
                    val p256 = openKeys(current, secret)
                    val (updated, upgraded) = try {
                        writeUpgrade(current, kek, p256)
                    } catch (_: Exception) {
                        p256.keys.destroyPrivateKeys()
                        _upgradeWriteFailed.value = true
                        return@withContext UpgradeResult.FAILED
                    }
                    publishHeader(updated)
                    _upgradeNotice.value = UpgradeNotice(current.biometricWrapped != null)
                    _upgradeWriteFailed.value = false
                    val replaced = _state.replaceKeys { VaultState.Unlocked(upgraded) }
                    syncMissing()
                    if (replaced == null) upgraded.destroyPrivateKeys() else replaced.keys.destroyPrivateKeys()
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
     * The version 2 header that replaces [current], and the hybrid keys it holds, with the pair
     * [old] opened and the ones retired under it boxed to the new key, current first. The private
     * key is wrapped under [kek], the KDF is [kdf] (kept, unless a password change makes new ones),
     * and the biometric copy is dropped. Every retirement, an upgrade's or a password change's, is
     * built here. A retired entry proven damaged is left out, for good: it never yields a pair.
     * Nothing is written; the new private key is wiped if this throws. Throws
     * [VaultHeaderException] when a retired entry of [current] could not be read for a reason that
     * may pass: a header without it would lose its key for good.
     */
    private fun upgradeHeader(
        current: VaultHeader,
        kek: ByteArray,
        opened: Opened,
        kdf: KdfParams = current.kdf,
    ): Pair<VaultHeader, HybridKeys> {
        requireAllRetired(opened)
        val old = opened.keys
        val pair = HybridKem.generate()
        try {
            val retiredKeys = listOf(old.withRetired(emptyList())) + old.retired
            val updated = current.copy(
                version = VaultHeader.CURRENT,
                kdf = kdf,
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
    private fun writeUpgrade(
        current: VaultHeader,
        kek: ByteArray,
        old: Opened,
        kdf: KdfParams = current.kdf,
    ): Pair<VaultHeader, HybridKeys> {
        val built = upgradeHeader(current, kek, old, kdf)
        try {
            writeHeader(built.first)
        } catch (e: Throwable) {
            built.second.privateKey.wipe()
            throw e
        }
        if (current.biometricWrapped != null) runCatching { onBiometricDropped() }
        return built
    }

    /**
     * Throws [VaultHeaderException] when a retired entry of the header [opened] came from could not
     * be read for now.
     */
    private fun requireAllRetired(opened: Opened) {
        if (opened.unknown > 0) throw VaultHeaderException("a retired key the vault header lists could not be read")
    }

    /**
     * Called once no file is sealed to a retired pair any more, every one re-sealed to
     * [resealedTo]: the retired pairs are forgotten, unless a password change since has retired
     * [resealedTo] as well. A version 1 header keeps them: a password change 0.7.x left
     * unfinished, which the upgrade finishes, with the re-keying it starts.
     */
    suspend fun retireFinished(resealedTo: Recipient) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = header ?: return@withContext
            if (current.retired.isEmpty() || current.version == 1) return@withContext
            if (!current.publicKey.fromBase64().contentEquals(resealedTo.encoded)) return@withContext
            val updated = current.copy(retired = emptyList())
            writeHeader(updated)
            publishHeader(updated)
            _state.replaceKeys { VaultState.Unlocked(it.keys.withRetired(emptyList())) }
                ?.keys?.retired?.forEach { it.destroyPrivateKeys() }
            syncMissing()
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

    /**
     * The keys a header and its password open, with the retired pairs recovered; [unknown] counts
     * the retired entries that could not be read for a reason that may pass.
     */
    private class Opened(val keys: VaultKeys, val unknown: Int)

    /** What a retired entry of the header came to, once the vault's own key had opened. */
    private sealed interface Retired {
        class Recovered(val keys: VaultKeys) : Retired

        /**
         * Proven damaged, by the entry's own bytes: with the right key, its box fails
         * authentication or its own checks, or what the box authenticates is not a key of its kind,
         * or not the pair of its public key. It can never yield its pair: it is dropped with the
         * next header written. [why] names the failure, which a second read must meet again.
         */
        class Damaged(val why: String) : Retired

        /** Failed in a way that may pass, a provider short of an algorithm for one: missing. */
        data object Unknown : Retired
    }

    /** What the entry's own bytes, or what its box authenticates, failed to decode as; see [provenDamage]. */
    private class EntryDamage(cause: Throwable) : Exception(cause)

    /**
     * [keys] together with the retired pairs of [current] that they can recover, and how many
     * could not be read for now. A verdict of damage drops the entry for good, and the files only
     * it opened with it: it does not rest on one read of `vault.json`. The header is read again
     * from storage, and the entry is damaged only if it is there with the same bytes and fails
     * the same way; anything else is a failure that may pass.
     */
    private fun withRetired(current: VaultHeader, keys: VaultKeys): Opened {
        if (current.retired.isEmpty()) return Opened(keys, 0)
        val judged = ArrayList<Retired>(current.retired.size)
        try {
            for (entry in current.retired) judged += judgeRetired(entry, keys)
            val fresh = if (judged.any { it is Retired.Damaged }) runCatching { readHeader() }.getOrNull() else null
            for (i in judged.indices) {
                val verdict = judged[i] as? Retired.Damaged ?: continue
                val again = fresh?.retired?.firstOrNull { it == current.retired[i] }
                judged[i] = if (again == null) {
                    Retired.Unknown
                } else {
                    when (val second = judgeRetired(again, keys)) {
                        is Retired.Damaged -> if (second.why == verdict.why) second else Retired.Unknown
                        is Retired.Recovered -> Retired.Unknown.also { second.keys.destroyPrivateKeys() }
                        Retired.Unknown -> Retired.Unknown
                    }
                }
            }
        } catch (e: Throwable) {
            // Whatever stopped the judging, the pairs it had recovered go to no one.
            judged.filterIsInstance<Retired.Recovered>().forEach { it.keys.destroyPrivateKeys() }
            throw e
        }
        val recovered = judged.filterIsInstance<Retired.Recovered>().map { it.keys }
        return Opened(keys.withRetired(recovered), judged.count { it == Retired.Unknown })
    }

    private fun judgeRetired(entry: RetiredKey, keys: VaultKeys): Retired = when (keys) {
        is P256Keys -> retiredV1(entry, keys)
        is HybridKeys -> retiredV2(entry, keys)
    }

    /** The pair [entry] of a version 1 header holds, under the vault's P-256 [keys]; see [Retired]. */
    private fun retiredV1(entry: RetiredKey, keys: P256Keys): Retired = judgingRetired {
        val box = entryBytes { entry.boxedPrivateKey.fromBase64() }
        openingRetired(entry)
        val pkcs8 = EciesBox.open(keys, box, RETIRED_AAD_V1)
        try {
            val privateKey = entryBytes({ KeyBytes.wellFormedPrivate(pkcs8, EcCurve.P256) }) {
                decodingRetiredContent(entry)
                EcKeys.privateKey(pkcs8, EcCurve.P256)
            }
            val pair = P256Keys(retiredPublicKey(entry, P256Recipient::fromEncoded), privateKey)
            if (EcKeys.isPair(pair.privateKey, pair.recipient.key)) Retired.Recovered(pair) else Retired.Damaged(NOT_A_PAIR)
        } finally {
            pkcs8.fill(0)
        }
    }

    /** As [retiredV1], for a version 2 header, whose entries are of either kind. */
    private fun retiredV2(entry: RetiredKey, keys: HybridKeys): Retired = judgingRetired {
        if (entry.kind != RetiredKey.P256 && entry.kind != RetiredKey.HYBRID) return@judgingRetired Retired.Damaged("kind ${entry.kind}")
        val box = entryBytes { entry.boxedPrivateKey.fromBase64() }
        openingRetired(entry)
        val plain = HybridBox.open(keys.privateKey, keys.recipient.key, box, RETIRED_AAD_V2)
        try {
            if (entry.kind == RetiredKey.P256) {
                val privateKey = entryBytes({ KeyBytes.wellFormedPrivate(plain, EcCurve.P256) }) {
                    decodingRetiredContent(entry)
                    EcKeys.privateKey(plain, EcCurve.P256)
                }
                val pair = P256Keys(retiredPublicKey(entry, P256Recipient::fromEncoded), privateKey)
                if (EcKeys.isPair(pair.privateKey, pair.recipient.key)) Retired.Recovered(pair) else Retired.Damaged(NOT_A_PAIR)
            } else {
                val privateKey = entryBytes({ HybridPrivateKey.wellFormed(plain) }) {
                    decodingRetiredContent(entry)
                    HybridPrivateKey.decode(plain)
                }
                try {
                    val pair = HybridKeys(retiredPublicKey(entry, HybridRecipient::fromEncoded), privateKey)
                    if (HybridKem.isPair(pair.privateKey, pair.recipient.key)) {
                        Retired.Recovered(pair)
                    } else {
                        privateKey.wipe()
                        Retired.Damaged(NOT_A_PAIR)
                    }
                } catch (e: Throwable) {
                    privateKey.wipe()
                    throw e
                }
            }
        } finally {
            plain.fill(0)
        }
    }

    /**
     * [entry]'s public key, decoded as [readHeader] decoded it when the header was read: one that
     * fails now fails for a reason that may pass, not for the entry's bytes.
     */
    private fun <R> retiredPublicKey(entry: RetiredKey, decode: (ByteArray) -> R): R {
        decodingRetiredKey(entry)
        return decode(entry.publicKey.fromBase64())
    }

    /**
     * [decode] of the entry's own bytes, or of what its box authenticates: what fails it is the
     * entry's, and is thrown as [EntryDamage]. Not a provider short of an algorithm; nor a refusal
     * of bytes that [wellFormed], BouncyCastle's own reading, finds sound: the platform refused
     * them for its own reasons, and that failure is thrown as it is.
     */
    private inline fun <T> entryBytes(wellFormed: () -> Boolean = { false }, decode: () -> T): T = try {
        decode()
    } catch (e: NoSuchAlgorithmException) {
        throw e
    } catch (e: GeneralSecurityException) {
        if (wellFormed()) throw e
        throw EntryDamage(e)
    } catch (e: IllegalArgumentException) {
        // Base64 that does not decode, where nothing is asked of [wellFormed].
        if (wellFormed()) throw e
        throw EntryDamage(e)
    }

    /** [open]'s verdict on a retired entry, or one drawn from what it threw; see [provenDamage]. */
    private inline fun judgingRetired(open: () -> Retired): Retired = try {
        open()
    } catch (e: Exception) {
        if (provenDamage(e)) Retired.Damaged(causes(e).joinToString(" < ") { it.javaClass.name }) else Retired.Unknown
    }

    /** [e] and its causes, as far as a sane chain goes: a cycle among them ends there. */
    private fun causes(e: Throwable): List<Throwable> = generateSequence(e) { it.cause }.take(16).toList()

    /**
     * Whether [e], met opening a retired entry once the vault's own key has opened, is the entry's
     * own doing, which no later try mends: a box whose tag does not match
     * ([BadPaddingException], which only the AEAD itself throws), a box whose own bytes fail their
     * checks ([BoxFormatException]), or the entry's bytes, or what its box authenticates, that do
     * not decode ([EntryDamage]). Nothing else is proof: a key a provider refuses as it is set up,
     * the entry's public key failing to decode again, which it did when the header was read. Nor
     * is any failure with a provider short of an algorithm, a provider's own failure, an [Error],
     * or a runtime failure among its causes, the parsers' own aside (Base64 that does not decode,
     * a buffer read past its end): a native allocation that fails surfaces as one.
     */
    private fun provenDamage(e: Throwable): Boolean {
        val chain = causes(e)
        if (chain.any { it is NoSuchAlgorithmException || it is ProviderException || it is Error }) return false
        if (chain.any { it is RuntimeException && it !is IllegalArgumentException && it !is BufferUnderflowException }) return false
        return e is EntryDamage || e is BoxFormatException || e is BadPaddingException
    }

    /**
     * Stores the private key under [cipher], an ENCRYPT_MODE cipher the user just authorised.
     * Refused, nothing stored, when the vault locks meanwhile.
     */
    suspend fun enableBiometric(cipher: Cipher) = mutex.withLock {
        withContext(Dispatchers.Default) {
            val current = header ?: error("no vault")
            val unlocked = keys ?: error("vault locked")
            val encoded = when (unlocked) {
                is P256Keys -> unlocked.privateKey.encoded
                is HybridKeys -> unlocked.privateKey.encode()
            }
            val wrapped = try {
                // A lock, which does not wait for the mutex, closes the vault before it wipes the
                // keys: the keys still open after the encoding were whole while it was made.
                check(keys === unlocked) { "vault locked" }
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
            check(header == null && _state.value == VaultState.Missing && headerFile.isAbsent()) { "vault already exists" }
            val read = readHeader(File(staged, headerFile.name)) ?: throw VaultHeaderException("no vault header to restore")
            val adopted = read.copy(biometricWrapped = null, biometricIv = null)
            writeHeader(adopted, staged)
            // Whatever is left where the vault goes belongs to no vault: there is no header for it.
            root.deleteRecursively()
            if (!staged.moveOver(root)) throw java.io.IOException("cannot put the restored vault in place")
            publishHeader(adopted)
            forgetUpgradeState()
            _state.value = VaultState.Locked
        }
    }

    /**
     * Deletes the vault and everything in it. Irreversible. The header goes first, before the vault
     * is said to be missing: a deletion cut short from there on leaves nothing any password opens,
     * and what it did not reach goes as the next vault is made. The Keystore key of a biometric
     * copy goes from here too, as the screen that asked for the deletion may not outlive it.
     */
    suspend fun destroy() = mutex.withLock {
        withContext(Dispatchers.IO) {
            val unlocked = _state.value as? VaultState.Unlocked
            headerFile.delete()
            _state.value = VaultState.Missing
            publishHeader(null)
            forgetUpgradeState()
            unlocked?.keys?.destroyPrivateKeys()
            runCatching { onBiometricDropped() }
            root.deleteRecursively()
        }
    }

    /** What an upgrade left to tell, which belongs to the vault that is gone, not to the next one. */
    private fun forgetUpgradeState() {
        _upgradeNotice.value = null
        _upgradeDeletedPending.value = 0
        _upgradeWriteFailed.value = false
        syncMissing()
    }

    /**
     * The key that wraps the private key, from [password], which is wiped. The caller wipes the key.
     * Throws [VaultHeaderException] for parameters this app would not write, [KdfMemoryException]
     * for ones the phone has no memory for now.
     */
    private fun deriveKek(current: VaultHeader, password: CharArray): ByteArray {
        // Parameters this app would not write: the header was altered, and the unlock must say so
        // rather than end the app.
        if (!Kdf.sane(current.kdf)) {
            Secrets.wipe(password)
            throw VaultHeaderException("the vault's key derivation asks for more than this app would")
        }
        return deriveWithin(password, current.kdf)
    }

    /**
     * Argon2 of [password], which is wiped, with [kdf]. Memory it asks for that this process does
     * not have, or that runs out, throws [KdfMemoryException] rather than end the app.
     */
    private fun deriveWithin(password: CharArray, kdf: KdfParams): ByteArray {
        if (!Kdf.fits(kdf)) {
            Secrets.wipe(password)
            throw KdfMemoryException("the key derivation asks for more memory than the app has")
        }
        return try {
            derive(password, kdf)
        } catch (e: OutOfMemoryError) {
            throw KdfMemoryException("the key derivation ran out of memory")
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
     * make, with the retired pairs they recover. A retired entry proven damaged ([Retired.Damaged])
     * is left out for good; one that could not be read for a reason that may pass is left out and
     * counted in [Opened.unknown]: missing. Throws [VaultHeaderException] when the public key is not
     * this private key's, or either does not decode as the header's version says.
     */
    private fun openKeys(current: VaultHeader, secret: ByteArray): Opened {
        val keys: VaultKeys = try {
            if (current.version == 1) {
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
                try {
                    val recipient = HybridRecipient.fromEncoded(current.publicKey.fromBase64())
                    if (!HybridKem.isPair(privateKey, recipient.key)) throw VaultHeaderException()
                    HybridKeys(recipient, privateKey)
                } catch (e: Throwable) {
                    privateKey.wipe()
                    throw e
                }
            }
        } catch (e: VaultHeaderException) {
            throw e
        } catch (e: GeneralSecurityException) {
            // A key of another kind than the header's version says, a biometric copy of the
            // other version's key among them: the header was altered.
            throw VaultHeaderException("the vault's private key does not decode as its header says", e)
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
        val found = openKeys(current, secret)
        var keys = found.keys
        var missing = found.unknown
        var upgradeFailed = false
        // A password entry on a version 1 vault upgrades it. Should that fail, the header not written
        // or a retired entry it lists not read for now, the vault opens on its P-256 keys, the header
        // on disk as it was, to be upgraded at the next entry.
        if (kek != null && keys is P256Keys) {
            try {
                val (updated, upgraded) = writeUpgrade(current, kek, found)
                publishHeader(updated)
                _upgradeNotice.value = UpgradeNotice(current.biometricWrapped != null)
                keys = upgraded
                missing = 0
            } catch (_: Exception) {
                upgradeFailed = true
            }
        }
        val opened = synchronized(gate) {
            (locks == locksBefore).also {
                if (it) {
                    _state.value = VaultState.Unlocked(keys, missing)
                    syncMissing()
                    _upgradeWriteFailed.value = upgradeFailed
                }
            }
        }
        if (!opened) keys.destroyPrivateKeys()
    }

    /**
     * Null when there is certainly no header; throws when there is one this app cannot use, or one
     * that could not be looked at, so that the vault is reported as damaged at start rather than
     * failing at the unlock, or crashing, or passing for one still to be made.
     */
    private fun readHeader(from: File = headerFile): VaultHeader? {
        val file = from.takeUnless { it.isAbsent() } ?: return null
        val read = json.decodeFromString(VaultHeader.serializer(), file.readText())
        if (read.version != 1 && read.version != VaultHeader.CURRENT) {
            throw VaultHeaderException("vault header version ${read.version} is not known to this app")
        }
        // Everything the unlock will decode, decoded now: a field that is not what it says is a damaged header.
        try {
            recipientOf(read)
            read.retired.forEach {
                // In a version 1 header every entry is P-256, whatever its kind says.
                when (if (read.version == 1) RetiredKey.P256 else it.kind) {
                    RetiredKey.P256 -> P256Recipient.fromEncoded(it.publicKey.fromBase64())
                    RetiredKey.HYBRID -> HybridRecipient.fromEncoded(it.publicKey.fromBase64())
                    else -> throw VaultHeaderException("vault header holds a retired key of an unknown kind")
                }
            }
        } catch (e: VaultHeaderException) {
            throw e
        } catch (e: GeneralSecurityException) {
            throw VaultHeaderException("vault header holds a key that does not decode", e)
        } catch (e: IllegalArgumentException) {
            throw VaultHeaderException("vault header holds a key that does not decode", e)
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

        /** Why a retired entry whose box opened is damaged: what it holds is not its public key's pair. */
        const val NOT_A_PAIR = "not the pair of its public key"
    }
}
