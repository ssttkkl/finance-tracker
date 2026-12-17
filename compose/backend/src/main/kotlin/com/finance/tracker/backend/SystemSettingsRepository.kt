package com.finance.tracker.backend

import com.finance.tracker.backend.persistence.generated.tables.references.SYSTEM_SETTINGS
import java.sql.Connection
import org.jooq.exception.DataAccessException
import java.time.Instant
import kotlinx.serialization.json.JsonPrimitive

/** 设置项类型；密钥项与非密钥项在存储上互斥。 */
internal enum class SystemSettingType(val stored: String) {
    TEXT("text"),
    INTEGER("integer"),
    BOOLEAN("boolean"),
    ENUM("enum"),
    SECRET("secret"),
    ;

    companion object {
        fun of(value: String): SystemSettingType =
            entries.firstOrNull { it.stored == value } ?: throw SystemSettingInvalid("system_setting_type_invalid")
    }
}

/** 已保存的设置项；密钥项不含明文。 */
internal data class SystemSetting(
    val key: String,
    val type: SystemSettingType,
    val value: String?,
    val ciphertext: String?,
    val fingerprint: String?,
    val revision: Long,
    val updatedAt: Instant,
    val updatedBy: String,
) {
    val secretConfigured: Boolean get() = type == SystemSettingType.SECRET && ciphertext != null
}

internal class SystemSettingConflict : RuntimeException("system_setting_conflict")

internal class SystemSettingInvalid(code: String) : IllegalArgumentException(code)

/**
 * 一项一行的系统配置存储。写入按设置项提交并比较版本，密钥项只保存密文与指纹。
 * 同一实例全局唯一，不带工作区维度。
 */
internal class SystemSettingsRepository(private val connection: Connection, private val sqlite: Boolean) {
    private val sql = connection.jooq(sqlite)
    private val table = SYSTEM_SETTINGS

    fun readAll(): Map<String, SystemSetting> =
        sql.selectFrom(table).orderBy(table.SETTING_KEY).fetch().associate { row ->
            checkNotNull(row.get(table.SETTING_KEY)) to row.toSetting()
        }

    fun read(keys: Collection<String>): Map<String, SystemSetting> {
        if (keys.isEmpty()) return emptyMap()
        return sql.selectFrom(table).where(table.SETTING_KEY.`in`(keys)).fetch()
            .associate { row -> checkNotNull(row.get(table.SETTING_KEY)) to row.toSetting() }
    }

    /**
     * 写入单个设置项。[expectedRevision] 为空表示首次创建；已有值时必须以读到的版本提交，
     * 版本不一致或重复创建都按冲突拒绝，不覆盖已保存值。
     */
    fun put(
        key: String,
        type: SystemSettingType,
        value: String?,
        secret: EncryptedSecret?,
        expectedRevision: Long?,
        updatedBy: String,
        now: Instant,
    ): SystemSetting {
        validate(key, type, value, secret)
        val existing = read(listOf(key))[key]
        val nextRevision = when {
            existing == null -> {
                if (expectedRevision != null && expectedRevision != 0L) throw SystemSettingConflict()
                1L
            }
            else -> {
                if (expectedRevision == null || expectedRevision != existing.revision) throw SystemSettingConflict()
                existing.revision + 1
            }
        }
        if (existing == null) {
            try {
                sql.insertInto(table)
                    .set(table.SETTING_KEY, key)
                    .set(table.VALUE_TYPE, type.stored)
                    .set(table.VALUE_PLAIN, value)
                    .set(table.VALUE_CIPHER, secret?.ciphertext)
                    .set(table.KEY_FINGERPRINT, secret?.fingerprint)
                    .set(table.REVISION, nextRevision)
                    .set(table.UPDATED_AT_MS, now.toEpochMilli())
                    .set(table.UPDATED_BY, updatedBy)
                    .execute()
            } catch (failure: DataAccessException) {
                // 并发首次创建：另一路径已插入，按冲突交给调用方重新读取。
                throw SystemSettingConflict().apply { addSuppressed(failure) }
            }
        } else {
            val updated = sql.update(table)
                .set(table.VALUE_TYPE, type.stored)
                .set(table.VALUE_PLAIN, value)
                .set(table.VALUE_CIPHER, secret?.ciphertext)
                .set(table.KEY_FINGERPRINT, secret?.fingerprint)
                .set(table.REVISION, nextRevision)
                .set(table.UPDATED_AT_MS, now.toEpochMilli())
                .set(table.UPDATED_BY, updatedBy)
                .where(table.SETTING_KEY.eq(key))
                .and(table.REVISION.eq(existing.revision))
                .execute()
            if (updated != 1) throw SystemSettingConflict()
        }
        return checkNotNull(read(listOf(key))[key]) { "system setting vanished after write" }
    }

    /**
     * 清除密钥项：删除该行即“未配置”。密钥行必须始终带密文，因此不能用空密文表示已清除。
     */
    fun clearSecret(key: String, expectedRevision: Long): Unit {
        val deleted = sql.deleteFrom(table)
            .where(table.SETTING_KEY.eq(key))
            .and(table.VALUE_TYPE.eq(SystemSettingType.SECRET.stored))
            .and(table.REVISION.eq(expectedRevision))
            .execute()
        if (deleted != 1) throw SystemSettingConflict()
    }

    /** 读取密钥项明文；密文不可解时返回 null，由调用方按“未配置”降级。 */
    fun secretValue(key: String, cipher: SecretCipher?): String? {
        val stored = read(listOf(key))[key] ?: return null
        if (stored.type != SystemSettingType.SECRET) return null
        val ciphertext = stored.ciphertext ?: return null
        val fingerprint = stored.fingerprint ?: return null
        return cipher?.decrypt(ciphertext, fingerprint)
    }

    private fun validate(key: String, type: SystemSettingType, value: String?, secret: EncryptedSecret?) {
        if (key.isBlank() || key.length > 64 || !KEY_SHAPE.matches(key)) throw SystemSettingInvalid("system_setting_key_invalid")
        if (type == SystemSettingType.SECRET) {
            if (secret == null || value != null) throw SystemSettingInvalid("system_setting_secret_invalid")
            return
        }
        if (secret != null) throw SystemSettingInvalid("system_setting_secret_invalid")
        if (value == null) throw SystemSettingInvalid("system_setting_value_invalid")
        when (type) {
            SystemSettingType.INTEGER -> value.toLongOrNull() ?: throw SystemSettingInvalid("system_setting_value_invalid")
            SystemSettingType.BOOLEAN -> if (value != "true" && value != "false") throw SystemSettingInvalid("system_setting_value_invalid")
            else -> Unit
        }
    }

    private fun org.jooq.Record.toSetting(): SystemSetting = SystemSetting(
        key = checkNotNull(get(table.SETTING_KEY)),
        type = SystemSettingType.of(checkNotNull(get(table.VALUE_TYPE))),
        value = get(table.VALUE_PLAIN),
        ciphertext = get(table.VALUE_CIPHER),
        fingerprint = get(table.KEY_FINGERPRINT),
        revision = checkNotNull(get(table.REVISION)),
        updatedAt = Instant.ofEpochMilli(checkNotNull(get(table.UPDATED_AT_MS))),
        updatedBy = checkNotNull(get(table.UPDATED_BY)),
    )

    private companion object {
        val KEY_SHAPE = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*")
    }
}

/** 便于日志与响应只读展示的类型名；JSON 由调用方决定字段名。 */
internal fun SystemSettingType.jsonLiteral(): JsonPrimitive = JsonPrimitive(stored)
