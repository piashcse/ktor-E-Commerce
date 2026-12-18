package com.piashcse.feature.auth

import com.piashcse.config.DotEnvConfig
import com.piashcse.constants.AppConstants
import com.piashcse.database.entities.ApiKeyDAO
import com.piashcse.database.entities.ApiKeyTable
import com.piashcse.database.entities.RefreshTokenDAO
import com.piashcse.database.entities.RefreshTokenRevokedReason
import com.piashcse.database.entities.RefreshTokenTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.UserTable
import com.piashcse.model.request.JwtTokenRequest
import com.piashcse.model.request.TokenPair
import com.piashcse.utils.common.AppClock
import com.piashcse.utils.common.hmacSha256Hex
import com.piashcse.utils.common.sha256Hex
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import java.time.Instant
import java.util.UUID

/** Access/refresh token issuance, storage and revocation. */
class AuthTokenService {
    suspend fun generateTokenPair(
        userId: String,
        email: String,
        userType: String,
    ): TokenPair =
        query {
            val tokenVersion = UserDAO.findById(userId)?.tokenVersion ?: 0
            newTokenPair(userId, email, userType, tokenVersion)
        }

    fun newTokenPair(
        userId: String,
        email: String,
        userType: String,
        tokenVersion: Int,
    ): TokenPair {
        val accessToken = JwtConfig.tokenProvider(JwtTokenRequest(userId, email, userType), tokenVersion)
        return TokenPair(accessToken = accessToken, refreshToken = UUID.randomUUID().toString(), expiresIn = 900)
    }

    fun hashRefreshToken(token: String): String = sha256Hex(token)

    /** OTPs are bearer secrets; only a keyed digest is persisted. */
    fun hashOtp(otp: String): String = hmacSha256Hex(DotEnvConfig.jwtSecret, "otp:$otp")

    suspend fun storeRefreshToken(
        userId: String,
        refreshToken: String,
    ) = query {
        storeRefreshTokenTx(userId, refreshToken)
    }

    fun storeRefreshTokenTx(
        userId: String,
        refreshToken: String,
        familyId: String? = null,
    ) {
        val tokenHash = hashRefreshToken(refreshToken)
        val expiresAt = AppClock.now().plusSeconds(AppConstants.Authentication.REFRESH_TOKEN_EXPIRY_SECONDS)
        RefreshTokenDAO.new {
            this.userId = userId.entityID(UserTable)
            this.tokenHash = tokenHash
            this.expiresAt = expiresAt
            this.familyId = familyId ?: UUID.randomUUID().toString()
        }
    }

    suspend fun getRefreshTokenByHash(tokenHash: String): RefreshTokenDAO? =
        query {
            RefreshTokenDAO.find { RefreshTokenTable.tokenHash eq tokenHash }.singleOrNull()
        }

    private fun RefreshTokenDAO.revokeIfActive(
        reason: String,
        now: Instant? = null,
    ) {
        if (revokedAt == null) {
            revokedAt = now ?: AppClock.now()
            revokedReason = reason
        }
    }

    suspend fun revokeRefreshToken(
        tokenHash: String,
        reason: String = RefreshTokenRevokedReason.REVOKED,
    ): Boolean =
        query {
            RefreshTokenDAO
                .find { RefreshTokenTable.tokenHash eq tokenHash }
                .singleOrNull()
                ?.also { it.revokeIfActive(reason) } != null
        }

    /** Revokes a refresh token only when it belongs to [userId] (logout ownership). */
    fun revokeRefreshTokenForUserTx(
        userId: String,
        tokenHash: String,
        reason: String,
    ): Boolean {
        val token =
            RefreshTokenDAO.find { RefreshTokenTable.tokenHash eq tokenHash }.forUpdate().singleOrNull()
                ?: return false
        if (token.userId.value != userId) return false
        token.revokeIfActive(reason)
        return true
    }

    /** Revokes every active refresh token in one session family. */
    fun revokeFamilyTx(
        familyId: String,
        reason: String,
    ) {
        val now = AppClock.now()
        RefreshTokenDAO
            .find { RefreshTokenTable.familyId eq familyId }
            .forEach { it.revokeIfActive(reason, now) }
    }

    suspend fun revokeAllUserTokens(userId: String): Boolean =
        query {
            revokeAllUserTokensTx(userId)
            true
        }

    /** Revoke refresh tokens without touching machine API keys (logout-all). */
    fun revokeAllRefreshTokensTx(
        userId: String,
        reason: String,
    ) {
        val now = AppClock.now()
        RefreshTokenDAO
            .find { RefreshTokenTable.userId eq userId.entityID(UserTable) }
            .forEach { it.revokeIfActive(reason, now) }
    }

    fun revokeAllUserTokensTx(userId: String) {
        revokeAllRefreshTokensTx(userId, RefreshTokenRevokedReason.REVOKED_ALL)
        // Role changes, password resets and deactivation must invalidate API keys
        // as well; otherwise an old key keeps the previous role's access.
        ApiKeyDAO
            .find {
                (ApiKeyTable.userId eq userId.entityID(UserTable)) and (ApiKeyTable.isActive eq true)
            }.forEach { it.isActive = false }
    }
}
