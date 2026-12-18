package com.piashcse.plugin

import com.piashcse.constants.AppConstants
import com.piashcse.constants.UserType
import com.piashcse.database.entities.BlacklistedTokenDAO
import com.piashcse.database.entities.BlacklistedTokenTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.feature.apikey.ApiKeyService
import com.piashcse.feature.auth.AuthSessionService
import com.piashcse.feature.auth.JwtConfig
import com.piashcse.feature.rbac.RbacService
import com.piashcse.model.request.JwtTokenRequest
import com.piashcse.service.CacheService
import com.piashcse.utils.extension.bearerToken
import com.piashcse.utils.extension.query
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import org.jetbrains.exposed.v1.core.eq
import org.slf4j.LoggerFactory

private val authLog = LoggerFactory.getLogger("com.piashcse.plugin.ConfigureAuth")

private suspend inline fun <reified T> cached(key: String): T? = runCatching { CacheService.cache.get<T>(key) }.getOrNull()

private suspend fun cacheSet(
    key: String,
    value: Any,
    ttlSeconds: Long,
) {
    runCatching { CacheService.cache.set(key, value, ttlSeconds) }
}

fun Application.configureAuth() {
    val rbac = RbacService()
    install(Authentication) {
        bearer(AppConstants.Authentication.API_KEY_AUTHENTICATOR) {
            realm = "ecom-api"
            authenticate { credential ->
                ApiKeyService().authenticate(credential.token)
            }
        }
        jwt(AppConstants.Authentication.JWT_AUTHENTICATOR) {
            verifier(JwtConfig.verifier)
            realm = "ecom-api"
            validate { credential ->
                val token = bearerToken()
                val cacheKey = token?.let { "blacklisted_token:$it" }
                val cachedBlacklist = cacheKey?.let { cached<Boolean>(it) }
                if (cachedBlacklist == true) {
                    authLog.warn("Blacklisted token rejected (from cache)")
                    return@validate null
                }
                // Safe negative cache: entries are keyed by a global blacklist
                // epoch that rotates whenever any token is revoked, so a new
                // logout invalidates stale "not revoked" entries on every node.
                val blacklistEpoch = cached<String>(AuthSessionService.BLACKLIST_EPOCH_CACHE_KEY)
                val negativeCacheKey =
                    if (blacklistEpoch != null && token != null) "blacklist_ok:$blacklistEpoch:$token" else null
                val cachedNotBlacklisted = negativeCacheKey?.let { key -> cached<Boolean>(key) }

                val userId = credential.payload.getClaim("userId").asString()
                val email = credential.payload.getClaim("email").asString()
                val userTypeStr = credential.payload.getClaim("userType").asString()
                val tokenVersion = credential.payload.getClaim("tokenVersion").asInt() ?: 0

                if (UserType.fromString(userTypeStr) == null || userId.isBlank()) {
                    authLog.warn("Invalid claims in JWT payload (userId=$userId, userType=$userTypeStr)")
                    return@validate null
                }

                val (isBlacklisted, dbUser) =
                    query {
                        val blacklisted =
                            cachedNotBlacklisted != true &&
                                token != null &&
                                BlacklistedTokenDAO.find { BlacklistedTokenTable.token eq token }.firstOrNull() != null
                        val user = UserDAO.findById(userId)
                        blacklisted to user
                    }
                if (cacheKey != null && isBlacklisted) {
                    cacheSet(cacheKey, true, AppConstants.Authentication.JWT_EXPIRY_SECONDS)
                }
                if (negativeCacheKey != null && !isBlacklisted && cachedNotBlacklisted != true) {
                    cacheSet(negativeCacheKey, true, 10)
                }
                if (isBlacklisted) {
                    authLog.warn("Blacklisted token rejected (from database)")
                    return@validate null
                }
                if (dbUser == null || !dbUser.isActiveAndVerified()) {
                    authLog.warn("JWT rejected: user missing, inactive, or unverified")
                    return@validate null
                }
                if (dbUser.tokenVersion != tokenVersion) {
                    authLog.warn("JWT rejected: credential version is stale (password changed/reset)")
                    return@validate null
                }

                // Use DB role, not token claim — promotions/demotions apply immediately,
                // stale 15-min tokens cannot retain old privileges.
                val permissions = rbac.permissionsForUser(dbUser)
                JwtTokenRequest(
                    userId = userId,
                    email = dbUser.email,
                    userType = dbUser.userType.name,
                    permissions = permissions,
                    authzVersion = dbUser.authzVersion,
                )
            }
        }
    }
}
