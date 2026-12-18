package com.piashcse.feature.auth

import com.piashcse.constants.AppConstants
import com.piashcse.constants.Message
import com.piashcse.database.entities.*
import com.piashcse.model.request.*
import com.piashcse.service.CacheService
import com.piashcse.utils.common.AppClock
import com.piashcse.utils.extension.*
import com.piashcse.utils.validator.NotFoundException
import com.piashcse.utils.validator.UnauthorizedException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import java.util.*

/** Refresh-token rotation, logout and token blacklisting. */
class AuthSessionService {
    companion object {
        const val BLACKLIST_EPOCH_CACHE_KEY = "blacklist:epoch"
    }

    private val tokens = AuthTokenService()

    private sealed interface RefreshOutcome {
        data class Success(
            val tokenPair: TokenPair,
        ) : RefreshOutcome

        data class Rejected(
            val failure: Exception,
            val reuseUserId: String? = null,
            val familyId: String? = null,
        ) : RefreshOutcome
    }

    suspend fun refreshAccessToken(request: RefreshTokenRequest): TokenPair {
        val tokenHash = tokens.hashRefreshToken(request.refreshToken)
        val outcome =
            query {
                val storedToken =
                    RefreshTokenDAO.find { RefreshTokenTable.tokenHash eq tokenHash }.forUpdate().singleOrNull()
                        ?: return@query RefreshOutcome.Rejected(UnauthorizedException(Message.Auth.INVALID_REFRESH_TOKEN))

                // A normally expired token is stale, not evidence of theft.
                if (storedToken.isExpired) {
                    return@query RefreshOutcome.Rejected(UnauthorizedException(Message.Auth.INVALID_REFRESH_TOKEN))
                }
                if (storedToken.isRevoked) {
                    // Rotated-token reuse is theft evidence: revoke only this session family,
                    // commit the revocation, and throw after the transaction completes.
                    if (storedToken.isRotated) {
                        val familyId = storedToken.familyId
                        if (familyId != null) {
                            tokens.revokeFamilyTx(familyId, RefreshTokenRevokedReason.REUSE_DETECTED)
                        } else {
                            // Legacy rows created before family ids existed cannot be
                            // narrowed to a family; fail closed for that user's sessions.
                            tokens.revokeAllRefreshTokensTx(
                                storedToken.userId.value,
                                RefreshTokenRevokedReason.REUSE_DETECTED,
                            )
                        }
                        return@query RefreshOutcome.Rejected(
                            failure = UnauthorizedException(Message.Auth.TOKEN_EXPIRED),
                            reuseUserId = storedToken.userId.value,
                            familyId = familyId,
                        )
                    }
                    // Explicit logout/revocation is not reuse: reject without killing
                    // unrelated active sessions.
                    return@query RefreshOutcome.Rejected(UnauthorizedException(Message.Auth.INVALID_REFRESH_TOKEN))
                }

                val user =
                    UserDAO.findById(storedToken.userId.value)
                        ?: return@query RefreshOutcome.Rejected(NotFoundException(Message.Errors.NOT_FOUND))
                if (!user.isActive) {
                    return@query RefreshOutcome.Rejected(ValidationException(Message.Auth.ACCOUNT_DEACTIVATED))
                }
                if (!user.isVerified) {
                    return@query RefreshOutcome.Rejected(ValidationException(Message.Auth.ACCOUNT_NOT_VERIFIED))
                }

                // Rotate old + persist replacement in the same transaction so a
                // concurrent password reset cannot leave a freshly minted token live.
                val familyId = storedToken.familyId ?: UUID.randomUUID().toString()
                storedToken.familyId = familyId
                storedToken.revokedAt = AppClock.now()
                storedToken.revokedReason = RefreshTokenRevokedReason.ROTATED
                val newTokenPair = tokens.newTokenPair(user.id.value, user.email, user.userType.name, user.tokenVersion)
                tokens.storeRefreshTokenTx(user.id.value, newTokenPair.refreshToken, familyId)
                RefreshOutcome.Success(newTokenPair)
            }
        return when (outcome) {
            is RefreshOutcome.Success -> outcome.tokenPair
            is RefreshOutcome.Rejected -> {
                if (outcome.reuseUserId != null) {
                    auditAuth(
                        actorUserId = outcome.reuseUserId,
                        action = "REFRESH_TOKEN_REUSE_DETECTED",
                        resourceType = "SESSION",
                        resourceId = outcome.familyId ?: outcome.reuseUserId,
                        details = "Rotated refresh token reuse revoked the session family",
                        outcome = "FAILURE",
                    )
                }
                throw outcome.failure
            }
        }
    }

    suspend fun logout(
        userId: String,
        refreshToken: String?,
    ): Boolean {
        val logoutAll = refreshToken.isNullOrBlank()
        if (!logoutAll) {
            val tokenHash = tokens.hashRefreshToken(refreshToken!!)
            val revoked =
                query {
                    tokens.revokeRefreshTokenForUserTx(userId, tokenHash, RefreshTokenRevokedReason.LOGOUT)
                }
            if (revoked) auditAuth(userId, "LOGOUT", "SESSION", userId)
        } else {
            // Logout-all invalidates every access token via tokenVersion and all
            // refresh tokens, but must not deactivate machine API keys.
            query {
                val user =
                    UserDAO.find { UserTable.id eq userId.entityID(UserTable) }.forUpdate().singleOrNull()
                if (user != null) user.tokenVersion += 1
                tokens.revokeAllRefreshTokensTx(userId, RefreshTokenRevokedReason.LOGOUT_ALL)
            }
            auditAuth(userId, "LOGOUT_ALL", "SESSION", userId)
        }
        return true
    }

    suspend fun blacklistToken(token: String): Boolean {
        val now = AppClock.now()
        val cutoff = now.minusSeconds(AppConstants.Authentication.JWT_EXPIRY_SECONDS)
        query {
            // Opportunistic purge keeps the table bounded; expired access tokens
            // are no longer accepted by the JWT verifier regardless.
            BlacklistedTokenDAO
                .find {
                    (BlacklistedTokenTable.expiresAt less now) or
                        ((BlacklistedTokenTable.expiresAt.isNull()) and (BlacklistedTokenTable.blacklistedAt less cutoff))
                }.forEach { it.delete() }
            // Conflict-safe insert: two concurrent logouts of the same token are idempotent.
            BlacklistedTokenTable.insertIgnore {
                it[BlacklistedTokenTable.id] = UUID.randomUUID().toString().entityID(BlacklistedTokenTable)
                it[BlacklistedTokenTable.createdAt] = AppClock.nowUtc()
                it[BlacklistedTokenTable.token] = token
                it[BlacklistedTokenTable.blacklistedAt] = now
                it[BlacklistedTokenTable.expiresAt] = now.plusSeconds(AppConstants.Authentication.JWT_EXPIRY_SECONDS)
            }
        }
        runCatching {
            CacheService.cache.set(
                "blacklisted_token:$token",
                true,
                AppConstants.Authentication.JWT_EXPIRY_SECONDS,
            )
            // Rotate the blacklist epoch so every node's safe negative cache is
            // invalidated immediately after this revocation is committed.
            CacheService.cache.set(BLACKLIST_EPOCH_CACHE_KEY, UUID.randomUUID().toString(), -1)
        }
        return true
    }
}
