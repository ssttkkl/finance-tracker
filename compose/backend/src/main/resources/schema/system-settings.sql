-- 实例级系统配置：一项一行，密钥项只存密文与指纹。
-- SQLite 与 PostgreSQL 共用；类型只用两者都接受的形式。
CREATE TABLE system_settings (
    setting_key VARCHAR(64) NOT NULL,
    value_type VARCHAR(16) NOT NULL,
    value_plain TEXT,
    value_cipher TEXT,
    key_fingerprint VARCHAR(64),
    revision BIGINT NOT NULL DEFAULT 1,
    updated_at_ms BIGINT NOT NULL,
    updated_by VARCHAR(320) NOT NULL,
    PRIMARY KEY (setting_key),
    CHECK (value_type IN ('text', 'integer', 'boolean', 'enum', 'secret')),
    CHECK ((value_type = 'secret') = (value_plain IS NULL)),
    CHECK ((value_type = 'secret') = (value_cipher IS NOT NULL)),
    CHECK ((value_type = 'secret') = (key_fingerprint IS NOT NULL)),
    CHECK (revision > 0)
);
