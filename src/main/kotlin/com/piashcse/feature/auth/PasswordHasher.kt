package com.piashcse.feature.auth

import at.favre.lib.crypto.bcrypt.BCrypt
import com.piashcse.constants.AppConstants

/** Shared BCrypt hashing/verification for register, reset and password change. */
internal object PasswordHasher {
    // Precomputed once so unknown-account logins spend the same BCrypt work as
    // known-account failures (prevents timing-based account enumeration).
    private val dummyHash: String by lazy {
        BCrypt.withDefaults().hashToString(AppConstants.BCRYPT_COST, "dummy-password-never-matches".toCharArray())
    }

    fun hash(password: String): String = BCrypt.withDefaults().hashToString(AppConstants.BCRYPT_COST, password.toCharArray())

    fun verify(
        raw: String,
        hash: String,
    ): Boolean = BCrypt.verifyer().verify(raw.toCharArray(), hash).verified

    /** Constant-work password check used when the account does not exist. */
    fun verifyDummy(raw: String): Boolean {
        BCrypt.verifyer().verify(raw.toCharArray(), dummyHash)
        return false
    }
}
