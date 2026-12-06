package com.nannan.echo.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EchoCryptoTest {

    @Test
    fun ecdhAndSafetyFingerprintMatchOnBothSides() {
        val kpA = EchoCrypto.generateEcKeyPair()
        val kpB = EchoCrypto.generateEcKeyPair()
        val pubA = kpA.public.encoded
        val pubB = kpB.public.encoded

        val transcriptA = EchoCrypto.deriveTranscript(pubA, pubB, "room-1".toByteArray())
        val transcriptB = EchoCrypto.deriveTranscript(pubB, pubA, "room-1".toByteArray())
        assertArrayEquals(transcriptA, transcriptB)

        val keyA = EchoCrypto.deriveSharedAesKey(kpA, pubB, transcriptA)
        val keyB = EchoCrypto.deriveSharedAesKey(kpB, pubA, transcriptB)
        assertArrayEquals(keyA.encoded, keyB.encoded)

        assertEquals(EchoCrypto.safetyFingerprint(keyA), EchoCrypto.safetyFingerprint(keyB))
    }

    @Test
    fun sessionCipherRejectsReplayAndTamperingAndAllowsOutOfOrder() {
        val key = EchoCrypto.deriveAesKey("test", "secret".toByteArray())
        val tx = SessionCipher(key)
        val rx = SessionCipher(key)

        val p1 = tx.seal("one".toByteArray())
        val p2 = tx.seal("two".toByteArray())
        val p3 = tx.seal("three".toByteArray())

        // Deliver out of order: p3 then p1 then p2
        assertArrayEquals("three".toByteArray(), rx.open(p3))
        assertArrayEquals("one".toByteArray(), rx.open(p1))
        assertArrayEquals("two".toByteArray(), rx.open(p2))

        // Replaying any packet must fail
        assertNull(rx.open(p1))
        assertNull(rx.open(p2))
        assertNull(rx.open(p3))

        // Tampering with ciphertext or sequence must fail
        val p4 = tx.seal("four".toByteArray())
        val tampered = p4.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        assertNull(rx.open(tampered))

        // Original p4 must still succeed because tampered did not advance window
        assertArrayEquals("four".toByteArray(), rx.open(p4))
    }

    @Test
    fun generateRoomCodeProducesHighEntropyGroupedCode() {
        val c1 = EchoCrypto.generateRoomCode()
        val c2 = EchoCrypto.generateRoomCode()
        assertEquals(29, c1.length) // 24 chars + 5 dashes
        assertNotEquals(c1, c2)
        assertTrue(c1.matches(Regex("^[A-Z2-9]{4}(-[A-Z2-9]{4}){5}$")))
    }
}
