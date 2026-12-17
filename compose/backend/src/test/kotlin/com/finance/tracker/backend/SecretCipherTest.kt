package com.finance.tracker.backend

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** 系统配置的凭据加密：只在调用上游前解密，失败按未配置处理。 */
internal class SecretCipherTest {

    private val secret = "unit-test-config-secret-0123456789abcdef"

    @Test
    fun roundTripsWithoutLeavingPlaintextInCiphertext() {
        val cipher = requireNotNull(SecretCipher.create(secret))
        val encrypted = cipher.encrypt("sk-live-abcdef123456")

        assertEquals("sk-live-abcdef123456", cipher.decrypt(encrypted.ciphertext, encrypted.fingerprint))
        assertEquals(false, encrypted.ciphertext.contains("sk-live"))
    }

    @Test
    fun encryptingSamePlaintextTwiceProducesDifferentCiphertext() {
        val cipher = requireNotNull(SecretCipher.create(secret))

        val first = cipher.encrypt("sk-value")
        val second = cipher.encrypt("sk-value")

        assertNotEquals(first.ciphertext, second.ciphertext)
        assertEquals(first.fingerprint, second.fingerprint)
        assertEquals("sk-value", cipher.decrypt(second.ciphertext, second.fingerprint))
    }

    @Test
    fun fingerprintIdentifiesTheKeyWithoutRevealingIt() {
        val first = requireNotNull(SecretCipher.create(secret))
        val second = requireNotNull(SecretCipher.create(secret))
        val other = requireNotNull(SecretCipher.create("another-config-secret-0123456789abcdef"))

        assertEquals(first.fingerprint, second.fingerprint)
        assertNotEquals(first.fingerprint, other.fingerprint)
        assertEquals(false, first.fingerprint.contains("unit-test"))
    }

    @Test
    fun decryptingWithAnotherKeyReportsUnavailableInsteadOfThrowing() {
        val original = requireNotNull(SecretCipher.create(secret))
        val rotated = requireNotNull(SecretCipher.create("rotated-config-secret-0123456789abcdef"))
        val encrypted = original.encrypt("sk-live-value")

        assertNull(rotated.decrypt(encrypted.ciphertext, encrypted.fingerprint))
    }

    @Test
    fun tamperedCiphertextIsRejected() {
        val cipher = requireNotNull(SecretCipher.create(secret))
        val encrypted = cipher.encrypt("sk-live-value")
        val bytes = Base64.getDecoder().decode(encrypted.ciphertext)
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        val tampered = Base64.getEncoder().encodeToString(bytes)

        assertNull(cipher.decrypt(tampered, encrypted.fingerprint))
        assertNull(cipher.decrypt("not-base64!!!", encrypted.fingerprint))
        assertNull(cipher.decrypt(encrypted.ciphertext, "mismatched-fingerprint"))
    }

    @Test
    fun missingSecretLeavesEncryptionUnavailable() {
        assertNull(SecretCipher.create(null))
        assertNull(SecretCipher.create(""))
        assertNull(SecretCipher.create("   "))
    }

    @Test
    fun tooShortSecretIsRejectedAsMisconfiguration() {
        assertFailsWith<IllegalArgumentException> { SecretCipher.create("short-secret") }
    }

    @Test
    fun roundTripsMultibyteText() {
        val cipher = requireNotNull(SecretCipher.create(secret))

        val encrypted = cipher.encrypt("密钥-🔐-value")

        assertEquals("密钥-🔐-value", cipher.decrypt(encrypted.ciphertext, encrypted.fingerprint))
    }
}
