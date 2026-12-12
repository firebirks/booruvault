package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.Aead
import io.github.firebirks.booruvault.vault.crypto.EcCurve
import io.github.firebirks.booruvault.vault.crypto.EciesBox
import io.github.firebirks.booruvault.vault.crypto.EcKeys
import io.github.firebirks.booruvault.vault.crypto.Kdf
import io.github.firebirks.booruvault.vault.crypto.KdfParams
import io.github.firebirks.booruvault.vault.crypto.P256Keys
import io.github.firebirks.booruvault.vault.crypto.P256Recipient
import io.github.firebirks.booruvault.vault.crypto.toBase64
import kotlinx.serialization.json.Json
import java.io.File
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Builds vaults as 0.7.x left them, which the app no longer writes. */
object LegacyVaults {
    class Made(val keys: P256Keys, val biometricKey: SecretKey?)

    /** A vault exactly as 0.7.x left it: version 1 header, P-256 pair, optionally retired P-256 pairs and a biometric copy. */
    fun create(root: File, password: String, json: Json, kdf: KdfParams, retired: Int = 0, biometric: Boolean = false): Made {
        val pair = EcKeys.generate(EcCurve.P256)
        val recipient = P256Recipient.fromEncoded(pair.public.encoded)
        val kek = Kdf.derive(password.toCharArray(), kdf)
        val wrapped = Aead.seal(kek, pair.private.encoded, VaultManager.PASSWORD_AAD_V1)
        val old = List(retired) {
            val oldPair = EcKeys.generate(EcCurve.P256)
            P256Keys(P256Recipient.fromEncoded(oldPair.public.encoded), oldPair.private)
        }
        val boxed = old.map {
            RetiredKey(
                it.recipient.encoded.toBase64(),
                EciesBox.seal(recipient, it.privateKey.encoded, VaultManager.RETIRED_AAD_V1).toBase64(),
            )
        }
        // A plain AES key stands in for the Keystore one, which only exists on a device.
        val biometricKey = if (biometric) KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() else null
        val cipher = biometricKey?.let { Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, it) } }
        val header = VaultHeader(
            version = 1,
            createdAt = System.currentTimeMillis(),
            kdf = kdf,
            publicKey = recipient.encoded.toBase64(),
            wrappedPrivateKey = wrapped.toBase64(),
            biometricWrapped = cipher?.doFinal(pair.private.encoded)?.toBase64(),
            biometricIv = cipher?.iv?.toBase64(),
            retired = boxed,
        )
        root.mkdirs()
        File(root, "vault.json").writeText(json.encodeToString(VaultHeader.serializer(), header))
        return Made(P256Keys(recipient, pair.private, old), biometricKey)
    }
}
