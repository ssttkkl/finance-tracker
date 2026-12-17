package com.finance.tracker.backend

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 已加密的凭据；指纹只用于判断能否解密，不含密钥材料。 */
internal data class EncryptedSecret(val ciphertext: String, val fingerprint: String)

/**
 * 实例级系统配置的凭据加密。加密密钥只来自部署环境，密文与指纹随设置项落库。
 * 解密失败按“未配置”处理，由调用方降级，不在这里抛出内部异常。
 */
internal class SecretCipher private constructor(private val key: ByteArray) {
    val fingerprint: String = fingerprinted()

    fun encrypt(plaintext: String): EncryptedSecret {
        val iv = ByteArray(IV_BYTES).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, ALGORITHM), GCMParameterSpec(TAG_BITS, iv))
        }
        val sealed = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return EncryptedSecret(Base64.getEncoder().encodeToString(iv + sealed), fingerprint)
    }

    fun decrypt(ciphertext: String, fingerprint: String): String? {
        if (!MessageDigest.isEqual(fingerprint.toByteArray(), this.fingerprint.toByteArray())) return null
        val bytes = runCatching { Base64.getDecoder().decode(ciphertext) }.getOrNull() ?: return null
        if (bytes.size <= IV_BYTES) return null
        val cipher = runCatching { Cipher.getInstance(TRANSFORMATION) }.getOrNull() ?: return null
        return runCatching {
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, ALGORITHM),
                GCMParameterSpec(TAG_BITS, bytes.copyOfRange(0, IV_BYTES)),
            )
            String(cipher.doFinal(bytes.copyOfRange(IV_BYTES, bytes.size)), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun fingerprinted(): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        return Base64.getEncoder().withoutPadding().encodeToString(mac.doFinal(FINGERPRINT_LABEL) .copyOf(16))
    }

    companion object {
        private const val ALGORITHM = "AES"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val MIN_SECRET_LENGTH = 32
        private val FINGERPRINT_LABEL = "ft-config-key-v1".toByteArray()

        /** 缺失或空白表示部署方尚未提供加密能力，返回 null 让服务继续启动。 */
        fun create(secret: String?): SecretCipher? {
            if (secret.isNullOrBlank()) return null
            require(secret.length >= MIN_SECRET_LENGTH) {
                "FT_CONFIG_SECRET must be at least $MIN_SECRET_LENGTH characters"
            }
            val derived = MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8))
            return SecretCipher(derived)
        }
    }
}
