package com.piashcse.feature.auth

import at.favre.lib.crypto.bcrypt.BCrypt
import com.piashcse.constants.AppConstants
import com.piashcse.constants.Message
import com.piashcse.constants.UserType
import com.piashcse.database.entities.LoginResponse
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.UserProfileDAO
import com.piashcse.mapper.toUserResponse
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.validator.InvalidMfaCodeException
import com.piashcse.utils.validator.MfaRequiredException
import com.piashcse.utils.validator.ValidationException
import java.util.UUID

/** Exchanges a verified Google identity for an app session. */
class SocialAuthService(
    private val authRepo: AuthRepository,
    private val googleVerifier: GoogleTokenVerifier,
    private val mfaService: MfaService,
) {
    suspend fun googleLogin(
        idToken: String,
        mfaCode: String? = null,
        ipAddress: String? = null,
    ): LoginResponse {
        val identity = googleVerifier.verify(idToken)
        val userType = UserType.CUSTOMER
        checkLockout(identity.email, userType, ipAddress)

        val existing = authRepo.findUserByEmailAndType(identity.email, userType)
        val user =
            existing ?: query {
                UserDAO.new {
                    email = identity.email
                    this.userType = UserType.CUSTOMER
                    password =
                        BCrypt.withDefaults().hashToString(
                            AppConstants.BCRYPT_COST,
                            UUID.randomUUID().toString().toCharArray(),
                        )
                    isVerified = true
                    isActive = true
                    socialProvider = "GOOGLE"
                    socialSubject = identity.subject
                }.also { UserProfileDAO.new { userId = it.id } }
            }
        if (!user.isActive) throw ValidationException("Account has been deactivated")
        // A Google account must be linked to one immutable subject. Re-assigned
        // Google addresses must not silently take over an existing app account.
        if (user.socialSubject != null && user.socialSubject != identity.subject) {
            throw ValidationException("This email is linked to a different social identity")
        }
        if (user.mfaEnabled) {
            val secret = user.mfaSecret ?: throw ValidationException("MFA is not configured")
            if (mfaCode.isNullOrBlank()) throw MfaRequiredException()
            val mfaValid =
                mfaService.verifyAndConsumeLoginCode(
                    userId = user.id.value,
                    storedSecret = secret,
                    lastUsedStep = user.mfaLastUsedStep,
                    code = mfaCode,
                    authRepo = authRepo,
                )
            if (!mfaValid) {
                val attemptCount = authRepo.recordFailedAttempt(identity.email, userType, ipAddress)
                auditAuth(user.id.value, "USER_LOGIN_MFA_FAILED", "USER", user.id.value, outcome = "FAILURE", ipAddress = ipAddress)
                if (attemptCount >= AppConstants.Authentication.MAX_LOGIN_ATTEMPTS) {
                    lockAccount(identity.email, userType, ipAddress)
                    throw ValidationException(Message.Auth.accountLocked(AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES))
                }
                throw InvalidMfaCodeException()
            }
        }
        if (user.socialSubject == null || !user.isVerified) {
            query {
                val current = UserDAO.findById(user.id) ?: user.id.value.throwNotFound("User")
                current.socialProvider = "GOOGLE"
                current.socialSubject = identity.subject
                // A pre-hijacked unverified row may carry an attacker-chosen
                // password. Google proves ownership of the mailbox, so invalidate
                // that password and force a reset before password login works.
                if (!current.isVerified) {
                    current.password =
                        BCrypt.withDefaults().hashToString(
                            AppConstants.BCRYPT_COST,
                            UUID.randomUUID().toString().toCharArray(),
                        )
                }
                current.isVerified = true
                // Linking a social identity is a credential change.
                current.tokenVersion += 1
            }
        }
        resetLoginAttempts(identity.email, userType, ipAddress)
        val tokenPair = authRepo.generateTokenPair(user.id.value, user.email, user.userType.name)
        authRepo.storeRefreshToken(user.id.value, tokenPair.refreshToken)
        auditAuth(
            actorUserId = user.id.value,
            action = "USER_LOGIN_SUCCESS",
            resourceType = "USER",
            resourceId = user.id.value,
            details = "provider=GOOGLE",
            ipAddress = ipAddress,
        )
        return LoginResponse(user.toUserResponse(), tokenPair.accessToken, tokenPair.refreshToken, tokenPair.expiresIn)
    }

    private suspend fun checkLockout(
        email: String,
        userType: UserType,
        ipAddress: String?,
    ) {
        val attempt =
            if (ipAddress == null) {
                authRepo.getLoginAttempt(email, userType)
            } else {
                authRepo.getLoginAttempt(email, userType, ipAddress)
            }
        if (attempt?.isLocked == true) {
            throw ValidationException(Message.Auth.accountLocked(AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES))
        }
        if (attempt != null && attempt.attemptCount >= AppConstants.Authentication.MAX_LOGIN_ATTEMPTS) {
            if (ipAddress == null) {
                authRepo.resetLoginAttempts(email, userType)
            } else {
                authRepo.resetLoginAttempts(email, userType, ipAddress)
            }
        }
    }

    private suspend fun lockAccount(
        email: String,
        userType: UserType,
        ipAddress: String?,
    ) {
        if (ipAddress == null) {
            authRepo.lockAccount(email, userType, AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES)
        } else {
            authRepo.lockAccount(email, userType, AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES, ipAddress)
        }
    }

    private suspend fun resetLoginAttempts(
        email: String,
        userType: UserType,
        ipAddress: String?,
    ) {
        if (ipAddress == null) {
            authRepo.resetLoginAttempts(email, userType)
        } else {
            authRepo.resetLoginAttempts(email, userType, ipAddress)
        }
    }
}
