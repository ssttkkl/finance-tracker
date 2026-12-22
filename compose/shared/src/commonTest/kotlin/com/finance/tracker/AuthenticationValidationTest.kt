package com.finance.tracker

import com.finance.tracker.domain.CredentialValidation
import com.finance.tracker.domain.validateCredentials
import kotlin.test.Test
import kotlin.test.assertEquals

class AuthenticationValidationTest {
    @Test fun registrationCountsUnicodeScalarsAndNeverTrimsThePassword() {
        val email = "person@example.com"
        assertEquals(CredentialValidation.PasswordTooShort, validateCredentials(email, "🌳".repeat(6)))
        assertEquals(CredentialValidation.Valid, validateCredentials(email, "🌳".repeat(11) + " "))
        assertEquals(CredentialValidation.Valid, validateCredentials(email, "🌳".repeat(256)))
        assertEquals(CredentialValidation.PasswordTooLong, validateCredentials(email, "🌳".repeat(257)))
    }

    @Test
    fun classifiesRegistrationInputErrorsForLocalizedPresentation() {
        assertEquals(CredentialValidation.EmailRequired, validateCredentials("  ", "a-valid-password"))
        assertEquals(CredentialValidation.EmailInvalid, validateCredentials("not-an-email", "a-valid-password"))
        assertEquals(CredentialValidation.PasswordRequired, validateCredentials("person@example.com", ""))
        assertEquals(CredentialValidation.PasswordTooShort, validateCredentials("person@example.com", "short"))
        assertEquals(CredentialValidation.Valid, validateCredentials(" person@example.com ", "a-valid-password"))
    }
}
