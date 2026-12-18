@file:OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)

@file:Suppress("MatchingDeclarationName")

package com.piashcse.feature.auth

import com.piashcse.constants.AppConstants
import com.piashcse.constants.Message
import com.piashcse.constants.UserType
import com.piashcse.database.entities.ChangePassword
import com.piashcse.model.request.*
import com.piashcse.model.response.RegistrationResult
import com.piashcse.model.response.ResetResult
import com.piashcse.plugin.adminWriteRateLimit
import com.piashcse.plugin.authRateLimit
import com.piashcse.plugin.created
import com.piashcse.plugin.jsonBody
import com.piashcse.plugin.ok
import com.piashcse.plugin.otpRateLimit
import com.piashcse.plugin.refreshTokenRateLimit
import com.piashcse.plugin.requireJwtSession
import com.piashcse.plugin.requireRole
import com.piashcse.plugin.standardErrors
import com.piashcse.utils.common.MessageResponse
import com.piashcse.utils.extension.bearerToken
import com.piashcse.utils.extension.clientIp
import com.piashcse.utils.extension.currentUserId
import com.piashcse.utils.extension.parseEnum
import com.piashcse.utils.extension.requireNotBlank
import com.piashcse.utils.extension.respondCreated
import com.piashcse.utils.extension.respondDeleted
import com.piashcse.utils.extension.respondMessage
import com.piashcse.utils.extension.respondOk
import com.piashcse.utils.validator.MissingParameterException
import com.piashcse.utils.validator.RateLimitExceededException
import com.piashcse.utils.validator.UnauthorizedException
import com.piashcse.utils.validator.ValidationException
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.routing.openapi.describe
import org.koin.ktor.ext.inject

/**
 * Authentication and registration routes.
 */
fun Route.authRoutes() {
    val userAuthService: UserAuthenticationService by inject()
    val authRepo: AuthRepository by inject()
    val passkeyService: PasskeyService by inject()
    authCredentialRoutes()

    /**
     * Verify user account with OTP
     */
    otpRateLimit {
        post("otp-verification") {
            // Body-only: OTPs in query strings leak to proxy/APM/browser logs.
            val body =
                runCatching { call.receive<OtpVerificationRequest>() }.getOrElse {
                    throw MissingParameterException("userId")
                }
            body.userId.requireNotBlank("userId")
            body.otp.requireNotBlank("otp")
            val userId = body.userId
            val otp = body.otp
            if (!userAuthService.otpVerification(userId, otp)) {
                throw ValidationException(Message.Auth.OTP_INVALID)
            }
            call.respondMessage("OTP verified successfully")
        }.describe {
            summary = "Verify account OTP"
            requestBody { jsonBody<OtpVerificationRequest>() }
            responses {
                ok<MessageResponse>("OTP verified")
                standardErrors()
            }
        }
    }

    /**
     * Refresh access token using refresh token
     */
    refreshTokenRateLimit {
        post("refresh-token") {
            call.respondOk(authRepo.refreshAccessToken(call.receive<RefreshTokenRequest>()))
        }.describe {
            summary = "Refresh access token"
            description = "Refresh tokens rotate and reuse revokes the session family"
            requestBody { jsonBody<RefreshTokenRequest>() }
            responses {
                ok<TokenPair>("New token pair")
                standardErrors()
            }
        }
    }

    requireRole {
        /**
         * Logout authenticated user
         */
        post("logout") {
            call.requireJwtSession()
            call.bearerToken()?.let { authRepo.blacklistToken(it) }

            // Body is optional — access token is already blacklisted above even if refresh token missing.
            val refreshToken = runCatching { call.receive<LogoutRequest>().refreshToken }.getOrNull()
            authRepo.logout(call.currentUserId, refreshToken)
            call.respondMessage("Logged out successfully")
        }.describe { summary = "Logout authenticated user" }

        /**
         * Change password for authenticated user
         */
        put("change-password") {
            call.requireJwtSession()
            if (authRepo.changePassword(
                    call.currentUserId,
                    call.receive<ChangePasswordRequest>().let {
                        ChangePassword(it.oldPassword, it.newPassword)
                    },
                )
            ) {
                // Invalidate the access token used for this request as well.
                call.bearerToken()?.let { authRepo.blacklistToken(it) }
                call.respondMessage(Message.Auth.PASSWORD_CHANGE_SUCCESS)
            } else {
                throw UnauthorizedException(Message.Auth.INVALID_CREDENTIALS)
            }
        }.describe { summary = "Change password for authenticated user" }

        get("passkeys") {
            call.respondOk(passkeyService.list(call.currentUserId))
        }.describe { summary = "List my passkeys" }

        post("passkeys/register/options") {
            call.requireJwtSession()
            call.respondOk(passkeyService.registerOptions(call.currentUserId))
        }.describe { summary = "Start passkey registration" }

        post("passkeys/register") {
            call.requireJwtSession()
            call.respondOk(passkeyService.register(call.currentUserId, call.receive<PasskeyRegisterRequest>()))
        }.describe {
            summary = "Finish passkey registration"
            requestBody { jsonBody<PasskeyRegisterRequest>() }
        }

        delete("passkeys/{id}") {
            call.requireJwtSession()
            val id = call.requirePathParameter("id")
            if (!passkeyService.delete(call.currentUserId, id, call.receive<PasskeyDeleteRequest>())) {
                throw com.piashcse.utils.validator.NotFoundException("Passkey not found")
            }
            call.respondDeleted("Passkey deleted")
        }.describe {
            summary = "Delete a passkey"
            requestBody { jsonBody<PasskeyDeleteRequest>() }
        }

        mfaRoutes()
    }
}

/**
 * TOTP multi-factor authentication routes for the authenticated user.
 */
private fun Route.mfaRoutes() {
    val mfaService: MfaService by inject()
    val authRepo: AuthRepository by inject()
    // Step-up endpoints are brute-force targets; keep them on the auth limiter.
    authRateLimit {
        /**
         * Start MFA setup (authenticated + password re-authentication)
         */
        post("mfa/setup") {
            call.requireJwtSession()
            val body = call.receive<MfaSetupRequest>()
            if (!authRepo.verifyUserPassword(call.currentUserId, body.password)) {
                throw ValidationException("Invalid password")
            }
            call.respondOk(mfaService.setup(call.currentUserId))
        }.describe {
            summary = "Start MFA setup"
            description = "Password re-authentication is required; returns a TOTP secret and otpauth URL"
            requestBody { jsonBody<MfaSetupRequest>() }
            responses { ok<MfaSetupResponse>("MFA setup") }
        }

        /**
         * Enable MFA after verifying a TOTP code. Password re-authentication prevents a
         * stolen access token from enrolling an attacker-controlled authenticator.
         */
        post("mfa/enable") {
            call.requireJwtSession()
            val body = call.receive<MfaCodeRequest>()
            val password = body.password?.takeIf { it.isNotBlank() } ?: throw ValidationException("Password is required")
            if (!authRepo.verifyUserPassword(call.currentUserId, password)) {
                throw ValidationException("Invalid password")
            }
            mfaService.enable(call.currentUserId, body.code)
            val recoveryCodes = mfaService.issueRecoveryCodes(call.currentUserId)
            call.respondOk(MfaEnableResponse(recoveryCodes = recoveryCodes))
        }.describe {
            summary = "Enable MFA"
            description = "Returns one-time recovery codes in addition to enabling TOTP"
            requestBody { jsonBody<MfaCodeRequest>() }
            responses {
                ok<MfaEnableResponse>("MFA enabled")
                standardErrors()
            }
        }

        /**
         * Disable MFA after verifying a TOTP code
         */
        post("mfa/disable") {
            call.requireJwtSession()
            val body = call.receive<MfaCodeRequest>()
            val password =
                body.password?.takeIf { it.isNotBlank() }
                    ?: throw ValidationException("Password is required")
            if (!authRepo.verifyUserPassword(call.currentUserId, password)) {
                throw ValidationException("Invalid password")
            }
            mfaService.disable(call.currentUserId, body.code)
            call.respondMessage("MFA disabled")
        }.describe {
            summary = "Disable MFA"
            requestBody { jsonBody<MfaCodeRequest>() }
            responses {
                ok<MessageResponse>("MFA disabled")
                standardErrors()
            }
        }

        /**
         * Regenerate MFA backup recovery codes after password step-up.
         */
        post("mfa/recovery-codes") {
            call.requireJwtSession()
            val body = call.receive<MfaSetupRequest>()
            if (!authRepo.verifyUserPassword(call.currentUserId, body.password)) {
                throw ValidationException("Invalid password")
            }
            val recoveryCodes = mfaService.issueRecoveryCodes(call.currentUserId)
            call.respondOk(MfaRecoveryCodesResponse(recoveryCodes))
        }.describe {
            summary = "Regenerate MFA recovery codes"
            description = "Password re-authentication is required; previous recovery codes are invalidated"
            requestBody { jsonBody<MfaSetupRequest>() }
            responses {
                ok<MfaRecoveryCodesResponse>("Recovery codes")
                standardErrors()
            }
        }
    }
}

/**
 * Administrative authentication/user management routes.
 */
fun Route.authAdminRoutes() {
    val authRepo: AuthRepository by inject()
    adminWriteRateLimit {
        /**
         * Admin - Change user type
         *
         */
        put("/{userId}/change-user-type") {
            val userId = call.requirePathParameter("userId")

            authRepo.changeUserType(
                call.currentUserId,
                userId,
                call.requireQueryParameter("userType").parseEnum<UserType>("userType"),
            )
            call.respondMessage("User type updated successfully")
        }.describe { summary = "Admin - Change user type" }

        /**
         * Admin - Deactivate a user account
         *
         */
        put("/{userId}/deactivate") {
            val userId = call.requirePathParameter("userId")
            authRepo.deactivateUser(call.currentUserId, userId)
            call.respondMessage("User deactivated successfully")
        }.describe { summary = "Admin - Deactivate a user account" }

        /**
         * Admin - activate a user account
         *
         */
        put("/{userId}/activate") {
            val userId = call.requirePathParameter("userId")
            authRepo.activateUser(call.currentUserId, userId)
            call.respondMessage(Message.Auth.ACCOUNT_ACTIVATED)
        }.describe { summary = "Admin - activate a user account" }
    }
}

private fun Route.authCredentialRoutes() {
    val userAuthService: UserAuthenticationService by inject()
    val authRepo: AuthRepository by inject()
    val socialAuthService: SocialAuthService by inject()
    val passkeyService: PasskeyService by inject()
    authRateLimit {
        /**
         * Authenticate user with email, password and user type
         */
        post("login") {
            call.respondOk(userAuthService.login(call.receive<LoginRequest>(), call.clientIp))
        }.describe {
            summary = "Login"
            description = "Returns an access token and rotating refresh token"
            requestBody { jsonBody<LoginRequest>() }
            responses {
                ok<TokenPair>("Authenticated")
                standardErrors()
            }
        }

        /**
         * Social login with a Google ID token
         */
        post("social/google") {
            val body = call.receive<SocialLoginRequest>()
            call.respondOk(socialAuthService.googleLogin(body.idToken, body.mfaCode, call.clientIp))
        }.describe {
            summary = "Google social login"
            description = "Verifies a Google ID token and returns app tokens"
            requestBody { jsonBody<SocialLoginRequest>() }
        }

        /**
         * Passkey login options
         */
        post("passkeys/login/options") {
            call.respondOk(passkeyService.loginOptions(call.receive<PasskeyLoginOptionsRequest>()))
        }.describe {
            summary = "Start passkey login"
            requestBody { jsonBody<PasskeyLoginOptionsRequest>() }
        }

        /**
         * Passkey login assertion
         */
        post("passkeys/login") {
            call.respondOk(passkeyService.login(call.receive<PasskeyLoginRequest>(), call.clientIp))
        }.describe {
            summary = "Finish passkey login"
            requestBody { jsonBody<PasskeyLoginRequest>() }
        }

        /**
         * Register a new user account
         */
        post("register") {
            call.respondCreated(userAuthService.register(call.receive<RegisterRequest>()))
        }.describe {
            summary = "Register"
            description = "Creates/refreshes an unverified account and sends an OTP"
            requestBody { jsonBody<RegisterRequest>() }
            responses {
                created<RegistrationResult>("Registration result")
                standardErrors()
            }
        }

        /**
         * Request password reset OTP
         */
        post("forgot-password") {
            userAuthService.forgotPassword(call.receive<ForgotPasswordRequest>())
            call.respondMessage(Message.Auth.OTP_SENT)
        }.describe {
            summary = "Request password reset OTP"
            requestBody { jsonBody<ForgotPasswordRequest>() }
            responses {
                ok<MessageResponse>("OTP sent")
                standardErrors()
            }
        }

        /**
         * Reset password using OTP verification
         */
        post("reset-password") {
            when (authRepo.resetPassword(call.receive<ResetRequest>())) {
                is ResetResult.Success -> {
                    call.respond(HttpStatusCode.OK, MessageResponse(Message.Auth.PASSWORD_CHANGE_SUCCESS))
                }

                is ResetResult.InvalidOrExpiredOtp -> {
                    throw ValidationException(Message.Auth.OTP_INVALID)
                }

                is ResetResult.Locked -> {
                    throw RateLimitExceededException(
                        Message.Auth.accountLocked(AppConstants.Authentication.OTP_LOCKOUT_MINUTES),
                    )
                }
            }
        }.describe {
            summary = "Reset password with OTP"
            requestBody { jsonBody<ResetRequest>() }
            responses {
                ok<MessageResponse>("Password reset")
                standardErrors()
            }
        }
    }
}
