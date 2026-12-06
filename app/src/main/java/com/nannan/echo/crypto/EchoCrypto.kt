package com.nannan.echo.crypto

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object EchoCrypto {

    private val rng = SecureRandom()
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in parts) md.update(p)
        return md.digest()
    }

    fun deriveAesKey(purpose: String, secret: ByteArray): SecretKey {
        val digest = sha256(purpose.toByteArray(Charsets.UTF_8), byteArrayOf(0), secret)
        return SecretKeySpec(digest, "AES")
    }

    fun encryptAesGcm(key: SecretKey, plaintext: ByteArray): ByteArray {
        val iv = ByteArray(IV_LEN).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintext)
        val out = ByteArray(IV_LEN + ciphertext.size)
        System.arraycopy(iv, 0, out, 0, IV_LEN)
        System.arraycopy(ciphertext, 0, out, IV_LEN, ciphertext.size)
        return out
    }

    fun decryptAesGcm(key: SecretKey, data: ByteArray): ByteArray? {
        if (data.size <= IV_LEN + 16) return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, data, 0, IV_LEN))
            cipher.doFinal(data, IV_LEN, data.size - IV_LEN)
        } catch (_: Exception) {
            null
        }
    }

    fun generateEcKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), rng)
        return kpg.generateKeyPair()
    }

    fun deriveSharedAesKey(
        myKeyPair: KeyPair,
        peerPublicKeyBytes: ByteArray,
        contextSalt: ByteArray = ByteArray(0)
    ): SecretKey {
        val kf = KeyFactory.getInstance("EC")
        val peerPub = kf.generatePublic(X509EncodedKeySpec(peerPublicKeyBytes))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(myKeyPair.private)
        ka.doPhase(peerPub, true)
        val sharedSecret = ka.generateSecret()
        val keyBytes = sha256("echo-session-v1".toByteArray(Charsets.UTF_8), sharedSecret, contextSalt)
        return SecretKeySpec(keyBytes, "AES")
    }

    fun deriveTranscript(
        pubA: ByteArray,
        pubB: ByteArray,
        extra: ByteArray = ByteArray(0)
    ): ByteArray {
        val cmp = compareBytes(pubA, pubB)
        val first = if (cmp <= 0) pubA else pubB
        val second = if (cmp <= 0) pubB else pubA
        return extra + first + second
    }

    private fun compareBytes(a: ByteArray, b: ByteArray): Int {
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    private val SAFETY_EMOJIS = arrayOf(
        "🎧", "🔐", "🚀", "🌊", "⚡", "🌙", "🔥", "💎",
        "🎵", "🦊", "🛰️", "🍀", "🧊", "🌈", "🛡️", "🎯",
        "🐙", "🌸", "🔮", "🎸", "🦋", "🧭", "🏔️", "🌻",
        "🎭", "🦄", "🪐", "🔔", "🍒", "🦅", "⚓", "🗝️"
    )

    fun safetyFingerprint(key: SecretKey): String {
        val hash = sha256("echo-fingerprint-v1".toByteArray(Charsets.UTF_8), key.encoded)
        val e0 = SAFETY_EMOJIS[(hash[0].toInt() and 0xFF) % SAFETY_EMOJIS.size]
        val e1 = SAFETY_EMOJIS[(hash[1].toInt() and 0xFF) % SAFETY_EMOJIS.size]
        val e2 = SAFETY_EMOJIS[(hash[2].toInt() and 0xFF) % SAFETY_EMOJIS.size]
        val e3 = SAFETY_EMOJIS[(hash[3].toInt() and 0xFF) % SAFETY_EMOJIS.size]
        val hex = toHex(hash.copyOfRange(4, 6)).uppercase()
        return "$e0 $e1 $e2 $e3 · $hex"
    }

    private const val ROOM_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    /**
     * Generates a 120-bit high-entropy room code formatted as 6 groups of 4 characters
     * (24 chars, ~120 bits of entropy) suitable for QR sharing and resistant to brute-force.
     */
    fun generateRoomCode(): String {
        val sb = StringBuilder(29)
        for (i in 0 until 24) {
            if (i > 0 && i % 4 == 0) sb.append('-')
            sb.append(ROOM_ALPHABET[rng.nextInt(ROOM_ALPHABET.length)])
        }
        return sb.toString()
    }

    fun toHex(bytes: ByteArray, maxBytes: Int = bytes.size): String {
        val limit = minOf(maxBytes, bytes.size)
        val sb = StringBuilder(limit * 2)
        for (i in 0 until limit) {
            sb.append(String.format("%02x", bytes[i].toInt() and 0xFF))
        }
        return sb.toString()
    }
}

/**
 * Stateful AES-256-GCM session cipher with monotonic sequence numbers bound via AAD
 * and a 64-packet sliding-window replay filter.
 */
class SessionCipher(private val key: SecretKey) {
    private val rng = SecureRandom()
    private val txSeq = AtomicLong(0L)
    private val rxLock = Any()
    private var rxMaxSeq = 0L
    private var rxWindow = 0L

    fun seal(plaintext: ByteArray): ByteArray {
        val seq = txSeq.incrementAndGet()
        val seqBytes = ByteBuffer.allocate(8).putLong(seq).array()
        val iv = ByteArray(12).also { rng.nextBytes(it) }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(seqBytes)
        val ciphertext = cipher.doFinal(plaintext)

        val out = ByteArray(8 + 12 + ciphertext.size)
        System.arraycopy(seqBytes, 0, out, 0, 8)
        System.arraycopy(iv, 0, out, 8, 12)
        System.arraycopy(ciphertext, 0, out, 20, ciphertext.size)
        return out
    }

    fun open(data: ByteArray): ByteArray? {
        if (data.size <= 8 + 12 + 16) return null
        val seq = ByteBuffer.wrap(data, 0, 8).long
        if (seq <= 0L) return null

        synchronized(rxLock) {
            if (isReplayLocked(seq)) return null
        }

        val plain = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 8, 12))
            cipher.updateAAD(data, 0, 8)
            cipher.doFinal(data, 20, data.size - 20)
        } catch (_: Exception) {
            return null
        }

        synchronized(rxLock) {
            if (isReplayLocked(seq)) return null
            markSeenLocked(seq)
        }
        return plain
    }

    private fun isReplayLocked(seq: Long): Boolean {
        if (seq > rxMaxSeq) return false
        val diff = rxMaxSeq - seq
        if (diff >= 64L) return true
        return ((rxWindow ushr diff.toInt()) and 1L) != 0L
    }

    private fun markSeenLocked(seq: Long) {
        if (seq > rxMaxSeq) {
            val shift = (seq - rxMaxSeq).toInt()
            rxWindow = if (shift >= 64) 1L else ((rxWindow shl shift) or 1L)
            rxMaxSeq = seq
        } else {
            val diff = (rxMaxSeq - seq).toInt()
            rxWindow = rxWindow or (1L shl diff)
        }
    }
}
