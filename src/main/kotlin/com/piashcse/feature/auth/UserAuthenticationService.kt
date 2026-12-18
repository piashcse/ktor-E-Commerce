package com.piashcse.feature.auth

import com.piashcse.constants.AppConstants
import com.piashcse.constants.Message
import com.piashcse.constants.UserType
import com.piashcse.database.entities.LoginResponse
import com.piashcse.event.OutboxAggregate
import com.piashcse.event.OutboxPublisher
import com.piashcse.event.SendEmailEvent
import com.piashcse.event.UserRegisteredEvent
import com.piashcse.mapper.toUserResponse
import com.piashcse.model.request.ForgotPasswordRequest
import com.piashcse.model.request.LoginRequest
import com.piashcse.model.request.RegisterRequest
import com.piashcse.model.response.RegistrationResult
import com.piashcse.utils.extension.*
import com.piashcse.utils.validator.InvalidCredentialsException
import com.piashcse.utils.validator.InvalidMfaCodeException
import com.piashcse.utils.validator.MfaRequiredException
import com.piashcse.utils.validator.ValidationException

class UserAuthenticationService(
    private val authRepo: AuthRepository,
    private val mfaService: MfaService,
) {
    suspend fun register(registerRequest: RegisterRequest): RegistrationResult {
        val userType =
            UserType.fromString(registerRequest.userType)
                ?: throw ValidationException(Message.Validation.INVALID_USER_TYPE)
        if (userType == UserType.ADMIN || userType == UserType.SUPER_ADMIN) {
            throw ValidationException(Message.Auth.REGISTRATION_ROLE_FORBIDDEN)
        }
        val result = authRepo.register(registerRequest)
        when (result) {
            is RegistrationResult.Created -> {
                OutboxPublisher.enqueue(
                    OutboxAggregate.AUTH,
                    result.id,
                    UserRegisteredEvent(
                        userId = result.id,
                        email = result.email,
                        userType = registerRequest.userType,
                    ),
                )
                sendRegistrationOtp(result.id, result.email, result.otp)
            }
            is RegistrationResult.OtpResent -> sendRegistrationOtp(result.id, result.email, result.otp)
        }
        return result
    }

    private suspend fun sendRegistrationOtp(
        userId: String,
        email: String,
        otp: String? = null,
    ) {
        val code = otp ?: authRepo.getRegistrationOtp(userId)
        OutboxPublisher.enqueue(
            OutboxAggregate.AUTH,
            userId,
            SendEmailEvent(
                to = email,
                subject = AppConstants.SmtpServer.OTP_SUBJECT,
                body = "Your verification code is: ${code.orEmpty()}",
            ),
        )
    }

    private suspend fun loginAttempt(
        email: String,
        type: UserType,
        ip: String?,
    ) = if (ip == null) authRepo.getLoginAttempt(email, type) else authRepo.getLoginAttempt(email, type, ip)

    private suspend fun resetLoginAttempts(
        email: String,
        type: UserType,
        ip: String?,
    ) = if (ip == null) authRepo.resetLoginAttempts(email, type) else authRepo.resetLoginAttempts(email, type, ip)

    private suspend fun lockAccount(
        email: String,
        type: UserType,
        ip: String?,
    ) = if (ip == null) {
        authRepo.lockAccount(email, type, AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES)
    } else {
        authRepo.lockAccount(email, type, AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES, ip)
    }

    private suspend fun recordFailure(
        email: String,
        type: UserType,
        ip: String?,
        actorId: String?,
        action: String,
    ): Int {
        val attemptCount = authRepo.recordFailedAttempt(email, type, ip)
        actorId?.let { auditAuth(it, action, "USER", it, "Failed login attempt", outcome = "FAILURE", ipAddress = ip) }
        if (attemptCount >= AppConstants.Authentication.MAX_LOGIN_ATTEMPTS) {
            lockAccount(email, type, ip)
        }
        return attemptCount
    }

    suspend fun login(
        loginRequest: LoginRequest,
        ipAddress: String? = null,
    ): LoginResponse {
        val userTypeEnum =
            UserType.fromString(loginRequest.userType)
                ?: throw ValidationException(Message.Validation.INVALID_USER_TYPE)

        loginAttempt(loginRequest.email, userTypeEnum, ipAddress)?.let {
            if (it.isLocked) throw ValidationException(Message.Auth.accountLocked(AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES))
            if (it.attemptCount >= AppConstants.Authentication.MAX_LOGIN_ATTEMPTS) {
                resetLoginAttempts(loginRequest.email, userTypeEnum, ipAddress)
            }
        }

        val user = authRepo.findUserByEmailAndType(loginRequest.email, userTypeEnum)
        if (user == null) {
            // Spend the same BCrypt work as an existing account to avoid timing enumeration.
            PasswordHasher.verifyDummy(loginRequest.password)
            val attemptCount = recordFailure(loginRequest.email, userTypeEnum, ipAddress, null, "USER_LOGIN_FAILED")
            if (attemptCount >= AppConstants.Authentication.MAX_LOGIN_ATTEMPTS) {
                throw ValidationException(Message.Auth.accountLocked(AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES))
            }
            throw InvalidCredentialsException(remainingAttempts = AppConstants.Authentication.MAX_LOGIN_ATTEMPTS - attemptCount)
        }

        if (!PasswordHasher.verify(loginRequest.password, user.password)) {
            val attemptCount = recordFailure(loginRequest.email, userTypeEnum, ipAddress, user.id.value, "USER_LOGIN_FAILED")
            if (attemptCount >= AppConstants.Authentication.MAX_LOGIN_ATTEMPTS) {
                throw ValidationException(Message.Auth.accountLocked(AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES))
            }
            throw InvalidCredentialsException(remainingAttempts = AppConstants.Authentication.MAX_LOGIN_ATTEMPTS - attemptCount)
        }

        if (!user.isActive) throw ValidationException(Message.Auth.ACCOUNT_DEACTIVATED)
        if (!user.isVerified) throw ValidationException(Message.Auth.ACCOUNT_NOT_VERIFIED)

        if (user.mfaEnabled) {
            if (loginRequest.mfaCode.isNullOrBlank()) throw MfaRequiredException()
            val secret = user.mfaSecret ?: throw ValidationException("MFA is not configured")
            val mfaValid =
                mfaService.verifyAndConsumeLoginCode(
                    userId = user.id.value,
                    storedSecret = secret,
                    lastUsedStep = user.mfaLastUsedStep,
                    code = loginRequest.mfaCode,
                    authRepo = authRepo,
                )
            if (!mfaValid) {
                val attemptCount =
                    recordFailure(
                        loginRequest.email,
                        userTypeEnum,
                        ipAddress,
                        user.id.value,
                        "USER_LOGIN_MFA_FAILED",
                    )
                if (attemptCount >= AppConstants.Authentication.MAX_LOGIN_ATTEMPTS) {
                    throw ValidationException(Message.Auth.accountLocked(AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES))
                }
                throw InvalidMfaCodeException()
            }
        }

        resetLoginAttempts(loginRequest.email, userTypeEnum, ipAddress)
        val tokenPair = authRepo.generateTokenPair(user.id.value, user.email, user.userType.name)
        authRepo.storeRefreshToken(user.id.value, tokenPair.refreshToken)
        auditAuth(
            actorUserId = user.id.value,
            action = "USER_LOGIN_SUCCESS",
            resourceType = "USER",
            resourceId = user.id.value,
            ipAddress = ipAddress,
        )
        return LoginResponse(user.toUserResponse(), tokenPair.accessToken, tokenPair.refreshToken, tokenPair.expiresIn)
    }

    suspend fun otpVerification(
        userId: String,
        otp: String,
    ): Boolean =
        // Single repository transaction (check + count + lock under row-level locks):
        // splitting these into separate isLocked / count / verify / lock calls reopens
        // the OTP TOCTOU race between concurrent verifiers.
        authRepo.verifyOtp(userId, otp)

    suspend fun forgotPassword(forgotPasswordRequest: ForgotPasswordRequest) {
        // Anti-enumeration: unknown email/role returns success without sending email.
        // Caller (route) always responds OTP_SENT, so attacker cannot oracle accounts.
        val user =
            runCatching {
                authRepo.findResetUserByEmail(forgotPasswordRequest.email, forgotPasswordRequest.userType)
            }.getOrNull() ?: return
        val otp = authRepo.forgotPassword(forgotPasswordRequest)
        OutboxPublisher.enqueue(
            OutboxAggregate.AUTH,
            user.id.value,
            SendEmailEvent(
                to = user.email,
                subject = AppConstants.SmtpServer.RESET_SUBJECT,
                body = "Your password reset code is: $otp",
            ),
        )
    }
}
