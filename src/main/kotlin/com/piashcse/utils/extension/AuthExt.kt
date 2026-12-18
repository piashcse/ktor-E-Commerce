package com.piashcse.utils.extension

import com.piashcse.constants.Message
import com.piashcse.constants.UserType
import com.piashcse.model.request.JwtTokenRequest
import com.piashcse.utils.validator.UnauthorizedException
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.util.*

// ============================================================================
//  AUTHENTICATION HELPERS (AttributeKey-based caching)
// ============================================================================

private val UserIdKey = AttributeKey<String>("UserId")
private val CurrentUserKey = AttributeKey<JwtTokenRequest>("CurrentUser")
internal val ShopIdAttributeKey = AttributeKey<String>("CurrentShopId")

fun ApplicationCall.currentUser(): JwtTokenRequest {
    return attributes.getOrNull(CurrentUserKey)
        ?: principal<JwtTokenRequest>()?.also { attributes.put(CurrentUserKey, it) }
        ?: error("No authenticated user found")
}

fun ApplicationCall.currentUserOrNull(): JwtTokenRequest? {
    return attributes.getOrNull(CurrentUserKey) ?: principal<JwtTokenRequest>()?.also {
        attributes.put(CurrentUserKey, it)
    }
}

val ApplicationCall.currentUserId: String
    get() =
        attributes.getOrNull(UserIdKey)
            ?: currentUser().userId.also { attributes.put(UserIdKey, it) }

/** Explicit shop context selected by ShopMemberAuthorizationPlugin (X-Shop-Id header). */
fun ApplicationCall.currentShopIdOrNull(): String? = attributes.getOrNull(ShopIdAttributeKey)

fun ApplicationCall.requireCurrentShopId(): String = currentShopIdOrNull() ?: throw UnauthorizedException("Shop context is required")

// ============================================================================
//  ROLE / PERMISSION HELPERS
// ============================================================================

fun ApplicationCall.hasRole(role: UserType): Boolean = currentUserOrNull()?.hasRole(role) ?: false

fun ApplicationCall.hasAccessTo(role: UserType): Boolean = currentUserOrNull()?.hasAccessTo(role) ?: false

fun ApplicationCall.getCurrentUserType(): UserType? = currentUserOrNull()?.getUserType()

/**
 * Returns (userId, email, userType-string) for audit/status calls.
 * Same exceptions as manual currentUserId/currentUserOrNull extraction.
 */
fun ApplicationCall.actor(): Triple<String, String?, String?> {
    val user = currentUserOrNull()
    return Triple(currentUserId, user?.email, user?.userType)
}

/**
 * Returns the caller's UserType or throws 401 — replaces the
 * copy-pasted getCurrentUserType() ?: throw UnauthorizedException triple.
 */
fun ApplicationCall.requireUserType(): UserType = getCurrentUserType() ?: throw UnauthorizedException(Message.Errors.UNAUTHORIZED)
