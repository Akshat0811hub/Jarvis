package com.jarvis.ecosystem.security

import com.jarvis.ecosystem.model.EncryptedEnvelope
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cross-platform cryptographic engine using NIST P-256 ECDSA, P-256 ECDH,
 * HKDF-SHA256, and AES-256-GCM. Wire-compatible with Windows Jarvis.Core.Security.CryptoEngine.
 */
object JarvisCryptoEngine {
    private const val AES_KEY_BYTES = 32
    private const val GCM_NONCE_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private val secureRandom = SecureRandom()

    data class GeneratedDeviceKeys(
        val signingPrivatePkcs8: ByteArray,
        val signingPublicSpki: ByteArray,
        val ecdhPrivatePkcs8: ByteArray,
        val ecdhPublicSpki: ByteArray
    )

    fun generateDeviceKeyPair(): GeneratedDeviceKeys {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val signPair = kpg.generateKeyPair()
        val ecdhPair = kpg.generateKeyPair()
        return GeneratedDeviceKeys(
            signingPrivatePkcs8 = signPair.private.encoded,
            signingPublicSpki = signPair.public.encoded,
            ecdhPrivatePkcs8 = ecdhPair.private.encoded,
            ecdhPublicSpki = ecdhPair.public.encoded
        )
    }

    fun generateSecureToken(numBytes: Int = 16): String {
        val buf = ByteArray(numBytes)
        secureRandom.nextBytes(buf)
        return Base64.getEncoder().encodeToString(buf)
    }

    fun deriveSessionKey(
        localEcdhPrivatePkcs8: ByteArray,
        peerEcdhPublicSpki: ByteArray,
        sessionSalt: String
    ): ByteArray {
        val kf = KeyFactory.getInstance("EC")
        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(localEcdhPrivatePkcs8))
        val pub = kf.generatePublic(X509EncodedKeySpec(peerEcdhPublicSpki))

        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(priv)
        ka.doPhase(pub, true)
        val rawShared = ka.generateSecret()

        val salt = sha256(sessionSalt.toByteArray(Charsets.UTF_8))
        val info = "JARVIS-Mesh-Session-v1".toByteArray(Charsets.UTF_8)
        return hkdfSha256(rawShared, salt, info, AES_KEY_BYTES)
    }

    fun signData(signingPrivatePkcs8: ByteArray, data: ByteArray): ByteArray {
        val kf = KeyFactory.getInstance("EC")
        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(signingPrivatePkcs8))
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(priv, secureRandom)
        sig.update(data)
        return sig.sign()
    }

    fun verifySignature(signingPublicSpki: ByteArray, data: ByteArray, signature: ByteArray): Boolean {
        return try {
            val kf = KeyFactory.getInstance("EC")
            val pub = kf.generatePublic(X509EncodedKeySpec(signingPublicSpki))
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(pub)
            sig.update(data)
            sig.verify(signature)
        } catch (_: Exception) {
            false
        }
    }

    fun sealEnvelope(
        senderDeviceId: String,
        targetDeviceId: String,
        sessionId: String,
        messageType: String,
        plaintextJson: String,
        sessionKey: ByteArray,
        senderSigningPrivatePkcs8: ByteArray
    ): EncryptedEnvelope {
        val messageId = UUID.randomUUID().toString()
        val now = Instant.now()
        val aad = buildCanonicalHeader(messageId, now.toEpochMilli(), senderDeviceId, targetDeviceId, sessionId, messageType)

        val nonce = ByteArray(GCM_NONCE_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val combined = cipher.doFinal(plaintextJson.toByteArray(Charsets.UTF_8))

        val tagLen = GCM_TAG_BITS / 8
        val ciphertext = combined.copyOfRange(0, combined.size - tagLen)
        val tag = combined.copyOfRange(combined.size - tagLen, combined.size)

        val signInput = aad + nonce + ciphertext + tag
        val signature = signData(senderSigningPrivatePkcs8, signInput)

        val b64 = Base64.getEncoder()
        return EncryptedEnvelope(
            version = "1.0.0",
            messageId = messageId,
            timestampUtc = now.toString(),
            senderDeviceId = senderDeviceId,
            targetDeviceId = targetDeviceId,
            sessionId = sessionId,
            messageType = messageType,
            nonceBase64 = b64.encodeToString(nonce),
            ciphertextBase64 = b64.encodeToString(ciphertext),
            tagBase64 = b64.encodeToString(tag),
            signatureBase64 = b64.encodeToString(signature)
        )
    }

    fun openEnvelope(
        envelope: EncryptedEnvelope,
        sessionKey: ByteArray,
        senderSigningPublicSpki: ByteArray
    ): String {
        val instant = Instant.parse(envelope.timestampUtc)
        val aad = buildCanonicalHeader(
            envelope.messageId,
            instant.toEpochMilli(),
            envelope.senderDeviceId,
            envelope.targetDeviceId,
            envelope.sessionId,
            envelope.messageType
        )
        val b64 = Base64.getDecoder()
        val nonce = b64.decode(envelope.nonceBase64)
        val ciphertext = b64.decode(envelope.ciphertextBase64)
        val tag = b64.decode(envelope.tagBase64)
        val signature = b64.decode(envelope.signatureBase64)

        val signInput = aad + nonce + ciphertext + tag
        if (!verifySignature(senderSigningPublicSpki, signInput, signature)) {
            throw SecurityException("Envelope ECDSA signature verification failed.")
        }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val plaintext = cipher.doFinal(ciphertext + tag)
        return String(plaintext, Charsets.UTF_8)
    }

    fun sha256Hex(data: ByteArray): String =
        sha256(data).joinToString("") { "%02x".format(it) }

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        val result = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter: Byte = 1
        while (offset < length) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter)
            t = mac.doFinal()
            val copyLen = minOf(t.size, length - offset)
            System.arraycopy(t, 0, result, offset, copyLen)
            offset += copyLen
            counter++
        }
        return result
    }

    private fun buildCanonicalHeader(
        messageId: String,
        epochMillis: Long,
        senderId: String,
        targetId: String,
        sessionId: String,
        messageType: String
    ): ByteArray = "1.0.0|$messageId|$epochMillis|$senderId|$targetId|$sessionId|$messageType".toByteArray(Charsets.UTF_8)
}
