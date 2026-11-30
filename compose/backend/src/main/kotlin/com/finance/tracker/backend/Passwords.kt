package com.finance.tracker.backend

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import com.finance.tracker.business.domain.sha256Hex
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

internal fun strictUtf8(value: String): ByteArray {
    val buffer = Charsets.UTF_8.newEncoder().encode(java.nio.CharBuffer.wrap(value))
    return ByteArray(buffer.remaining()).also { buffer.get(it) }
}

internal fun tokenDigest(value: String): String = sha256Hex(strictUtf8(value))

internal fun secureToken(): String = Base64.getUrlEncoder().withoutPadding()
    .encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })

private const val passwordMemoryKiB = 65_536
private const val passwordIterations = 3
private const val passwordLanes = 4
private const val passwordSaltBytes = 16
private const val passwordTagBytes = 32
private val passwordWorkingBlocks = PasswordWorkingBlocks(passwordMemoryKiB)

class Passwords {
    private val base64 = Base64.getEncoder().withoutPadding()

    fun hash(password: String): String {
        val salt = ByteArray(passwordSaltBytes).also { SecureRandom().nextBytes(it) }
        val output = derive(password, Argon2Parameters.ARGON2_id, Argon2Parameters.ARGON2_VERSION_13,
            passwordMemoryKiB, passwordIterations, passwordLanes, salt, passwordTagBytes)
        return "\$argon2id\$v=19\$m=$passwordMemoryKiB,t=$passwordIterations,p=$passwordLanes\$${base64.encodeToString(salt)}\$${base64.encodeToString(output)}"
            .also { output.fill(0); salt.fill(0) }
    }

    fun verify(encoded: String, password: String): Boolean {
        val match = Regex("^[$](argon2id|argon2i|argon2d)[$]v=(16|19)[$]m=([0-9]+),t=([0-9]+),p=([0-9]+)[$]([A-Za-z0-9+/]+)[$]([A-Za-z0-9+/]+)$")
            .matchEntire(encoded) ?: return false
        val values = match.groupValues
        val memory = values[3].toIntOrNull() ?: return false
        val iterations = values[4].toIntOrNull() ?: return false
        val lanes = values[5].toIntOrNull() ?: return false
        if (lanes !in 1..0xffffff || iterations < 1 || memory.toLong() < 8L * lanes) return false
        val salt: ByteArray
        val expected: ByteArray
        try {
            salt = Base64.getDecoder().decode(values[6])
            expected = Base64.getDecoder().decode(values[7])
        } catch (_: IllegalArgumentException) { return false }
        if (salt.size < 8 || expected.size < 4) return false
        val type = when (values[1]) { "argon2id" -> Argon2Parameters.ARGON2_id; "argon2i" -> Argon2Parameters.ARGON2_i; else -> Argon2Parameters.ARGON2_d }
        val actual = derive(password, type, values[2].toInt(), memory, iterations, lanes, salt, expected.size)
        return MessageDigest.isEqual(actual, expected).also { actual.fill(0); expected.fill(0); salt.fill(0) }
    }

    private fun derive(password: String, type: Int, version: Int, memory: Int, iterations: Int, lanes: Int, salt: ByteArray, length: Int): ByteArray {
        val bytes = strictUtf8(password)
        try {
            val builder = Argon2Parameters.Builder(type).withVersion(version).withMemoryAsKB(memory)
                .withIterations(iterations).withParallelism(lanes).withSalt(salt)
            try {
                if (type == Argon2Parameters.ARGON2_id && version == Argon2Parameters.ARGON2_VERSION_13 &&
                    memory == passwordMemoryKiB && iterations == passwordIterations && lanes == passwordLanes &&
                    salt.size == passwordSaltBytes && length == passwordTagBytes
                ) return passwordWorkingBlocks.use { pool ->
                    generate(bytes, length, builder.withBlockPool(pool).build())
                }
                return generate(bytes, length, builder.build())
            } finally {
                builder.clear()
            }
        } finally {
            bytes.fill(0)
        }
    }

    private fun generate(bytes: ByteArray, length: Int, parameters: Argon2Parameters): ByteArray {
        try {
            val output = ByteArray(length)
            try {
                Argon2BytesGenerator().apply { init(parameters) }.generateBytes(bytes, output)
                return output
            } catch (failure: Throwable) {
                output.fill(0)
                throw failure
            }
        } finally {
            parameters.clear()
        }
    }
}
