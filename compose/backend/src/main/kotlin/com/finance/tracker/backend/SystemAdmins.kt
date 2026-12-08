package com.finance.tracker.backend

import java.util.Locale

internal const val SYSTEM_ADMIN_EMAILS_ENV = "FT_ADMIN_EMAILS"

/**
 * 部署方声明的系统管理员邮箱。该身份与工作区 admin／editor／viewer 角色正交：
 * 工作区管理员不因此获得运维权限，系统管理员也不因此获得任何账本写权限。
 */
internal fun configuredSystemAdmins(environment: Map<String, String> = System.getenv()): Set<String> {
    val raw = environment[SYSTEM_ADMIN_EMAILS_ENV] ?: return emptySet()
    val entries = raw.split(',').map(String::trim).filter { it.isNotEmpty() }
    entries.forEach { entry ->
        require('@' in entry && entry.none(Char::isWhitespace)) { "invalid $SYSTEM_ADMIN_EMAILS_ENV entry" }
    }
    return entries.map(::normalizeAdminEmail).toSet()
}

internal fun normalizeAdminEmail(email: String): String = email.trim().lowercase(Locale.ROOT)

/** 进程内只解析一次部署配置；测试通过构造参数注入自己的集合。 */
internal val deploymentSystemAdmins: Set<String> by lazy { configuredSystemAdmins() }
