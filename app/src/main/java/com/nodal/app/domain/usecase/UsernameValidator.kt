package com.nodal.app.domain.usecase

sealed interface UsernameValidation { data class Valid(val value: String) : UsernameValidation; data class Invalid(val message: String) : UsernameValidation }

class UsernameValidator {
    fun validate(input: String): UsernameValidation {
        val value = input.trim()
        val points = value.codePointCount(0, value.length)
        return when {
            value.isBlank() -> UsernameValidation.Invalid("Enter a username.")
            points < 2 -> UsernameValidation.Invalid("Use at least 2 characters.")
            points > 32 -> UsernameValidation.Invalid("Use no more than 32 characters.")
            value.any { it.isISOControl() } -> UsernameValidation.Invalid("Control characters are not allowed.")
            else -> UsernameValidation.Valid(value)
        }
    }
}
