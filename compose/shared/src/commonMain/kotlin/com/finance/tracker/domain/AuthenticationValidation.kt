package com.finance.tracker.domain

enum class CredentialValidation {
    Valid,
    EmailRequired,
    EmailInvalid,
    PasswordRequired,
    PasswordTooShort,
    PasswordTooLong,
}

private fun String.scalarCount(): Int {
    var count = 0
    var index = 0
    while (index < length) {
        if (this[index++].isHighSurrogate() && index < length && this[index].isLowSurrogate()) index++
        count++
    }
    return count
}

fun validatePassword(password: String, registering: Boolean): CredentialValidation {
    if (password.isEmpty()) return CredentialValidation.PasswordRequired
    if (!registering) return CredentialValidation.Valid
    return when (password.scalarCount()) {
        in 0..11 -> CredentialValidation.PasswordTooShort
        in 12..256 -> CredentialValidation.Valid
        else -> CredentialValidation.PasswordTooLong
    }
}

fun validateCredentials(email: String, password: String, registering: Boolean = true): CredentialValidation {
    val normalizedEmail = email.trim()
    if (normalizedEmail.isEmpty()) return CredentialValidation.EmailRequired
    if (!EMAIL_PATTERN.matches(normalizedEmail) || normalizedEmail.lowercase().scalarCount() > 320)
        return CredentialValidation.EmailInvalid
    return validatePassword(password, registering)
}

fun normalizeWorkspaceName(value: String): String? =
    value.trim().takeIf { it.isNotEmpty() && it.length <= MAX_WORKSPACE_NAME_LENGTH }

private const val MAX_WORKSPACE_NAME_LENGTH = 255
private val EMAIL_PATTERN = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
