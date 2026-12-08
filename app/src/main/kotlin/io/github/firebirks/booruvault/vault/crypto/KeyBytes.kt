package io.github.firebirks.booruvault.vault.crypto

import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.sec.ECPrivateKey
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import org.bouncycastle.crypto.ec.CustomNamedCurves

/**
 * A second opinion on EC key bytes the platform refused, from BouncyCastle's own ASN.1 and EC
 * code, in which no JCA provider and no native library takes part. Bytes it reads as a sound key
 * of the curve asked for were refused for the platform's own reasons, a native allocation that
 * failed for one, not for what they hold. Anything it cannot read is not well formed; nothing but
 * an [Error] is thrown.
 */
internal object KeyBytes {
    /**
     * Whether [pkcs8] is a PKCS#8 EC private key of [curve], named by its OID, its scalar in
     * 1..n-1. The scalar is read as a [java.math.BigInteger], which cannot be wiped.
     */
    fun wellFormedPrivate(pkcs8: ByteArray, curve: EcCurve): Boolean = try {
        val info = PrivateKeyInfo.getInstance(ASN1Primitive.fromByteArray(pkcs8))
        val algorithm = info.privateKeyAlgorithm
        if (!named(algorithm.algorithm, algorithm.parameters, curve)) {
            false
        } else {
            val s = ECPrivateKey.getInstance(info.parsePrivateKey()).key
            s.signum() > 0 && s < domain(curve).n
        }
    } catch (e: Exception) {
        false
    }

    /**
     * Whether [spki] is an X.509 EC public key of [curve], named by its OID, its point on the curve,
     * not the identity, and in the uncompressed form, the one the vault and every platform write:
     * BouncyCastle also reads the compressed and hybrid forms, which the platforms refuse.
     */
    fun wellFormedPublic(spki: ByteArray, curve: EcCurve): Boolean = try {
        val info = SubjectPublicKeyInfo.getInstance(ASN1Primitive.fromByteArray(spki))
        val algorithm = info.algorithm
        if (!named(algorithm.algorithm, algorithm.parameters, curve)) {
            false
        } else {
            val octets = info.publicKeyData.octets
            // Decoding validates the point: off the curve, it throws.
            val point = domain(curve).curve.decodePoint(octets)
            !point.isInfinity && point.isValid && point.getEncoded(false).contentEquals(octets)
        }
    } catch (e: Exception) {
        false
    }

    private fun named(algorithm: ASN1ObjectIdentifier, parameters: ASN1Encodable?, curve: EcCurve): Boolean =
        algorithm == X9ObjectIdentifiers.id_ecPublicKey && parameters != null &&
            ASN1ObjectIdentifier.getInstance(parameters) == CustomNamedCurves.getOID(curve.jcaName)

    private fun domain(curve: EcCurve) = CustomNamedCurves.getByName(curve.jcaName)
}
