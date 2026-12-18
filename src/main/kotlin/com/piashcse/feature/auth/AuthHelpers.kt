package com.piashcse.feature.auth

import com.piashcse.constants.AppConstants
import com.piashcse.constants.Message
import com.piashcse.constants.UserType
import com.piashcse.utils.validator.ValidationException
import java.util.Base64

internal fun normalizeEmail(value: String): String = value.trim().lowercase()

internal fun userTypeOrNull(raw: String): UserType? = runCatching { UserType.valueOf(raw.uppercase()) }.getOrNull()

internal fun decodeBase64Url(value: String): ByteArray {
    val normalized = value.replace('-', '+').replace('_', '/')
    val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
    return Base64.getDecoder().decode(padded)
}

/** Throws the shared lockout error when the account or IP is locked; decays saturated counters. */
internal suspend fun AuthRepository.checkLoginLockout(
    email: String,
    userType: UserType,
    ipAddress: String?,
) {
    val attempt = getLoginAttempt(email, userType, ipAddress)
    if (attempt?.isLocked == true) {
        throw ValidationException(Message.Auth.accountLocked(AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES))
    }
    if (attempt != null && attempt.attemptCount >= AppConstants.Authentication.MAX_LOGIN_ATTEMPTS) {
        resetLoginAttempts(email, userType, ipAddress)
    }
}
