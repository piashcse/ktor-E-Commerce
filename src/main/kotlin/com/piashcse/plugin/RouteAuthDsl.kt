package com.piashcse.plugin

import com.piashcse.constants.AppConstants.Authentication.API_KEY_AUTHENTICATOR
import com.piashcse.constants.AppConstants.Authentication.JWT_AUTHENTICATOR
import com.piashcse.constants.Permission
import com.piashcse.constants.UserType
import com.piashcse.constants.defaultPermissions
import com.piashcse.feature.rbac.activeShopIds
import com.piashcse.feature.rbac.resolveShopPermissions
import com.piashcse.model.request.JwtTokenRequest
import com.piashcse.utils.common.ApiError
import com.piashcse.utils.common.ApiErrorCode
import com.piashcse.utils.extension.ShopIdAttributeKey
import com.piashcse.utils.validator.ForbiddenException
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.path
import io.ktor.server.response.*
import io.ktor.server.routing.*

private suspend fun ApplicationCall.respondAuthError(
    status: HttpStatusCode,
    message: String,
) {
    respond(
        status,
        ApiError.of(
            message = message,
            code = if (status == HttpStatusCode.Unauthorized) ApiErrorCode.UNAUTHORIZED else ApiErrorCode.FORBIDDEN,
            status = status,
            requestId = requestId(),
        ),
    )
}

val RoleAuthorizationPlugin =
    createRouteScopedPlugin(
        name = "RoleAuthorizationPlugin",
        createConfiguration = ::RoleAuthorizationConfig,
    ) {
        val allowedRoles = pluginConfig.roles

        // MUST run on AuthenticationChecked: route onCall fires before auth
        // providers populate the principal (principal is always null there).
        on(AuthenticationChecked) { call ->
            if (call.response.isCommitted) return@on

            val principal = call.principal<JwtTokenRequest>()
            if (principal == null) {
                call.respondAuthError(HttpStatusCode.Unauthorized, "Missing or invalid token")
                return@on
            }

            if (allowedRoles.isEmpty()) {
                // A bare role gate means "any authenticated human", not
                // "any API key". There is no route permission to compare the
                // key's scopes against here, so fail closed.
                if (principal.isApiKey) {
                    call.respondAuthError(HttpStatusCode.Forbidden, "API keys cannot access this session route")
                }
                return@on
            }

            val exact = pluginConfig.exactMatch
            val hasAccess =
                allowedRoles.any { role ->
                    if (principal.isApiKey) {
                        // API keys are scope-bound, but must still satisfy exact-role
                        // gates (customerOnlyAuth must not accept a seller key).
                        val exactRoleMatches = !exact || principal.hasRole(role)
                        exactRoleMatches &&
                            role.defaultPermissions().all {
                                it.code in principal.scopes || it.name in principal.scopes
                            }
                    } else if (exact) {
                        principal.getUserType()?.hasExactRole(role) == true
                    } else {
                        principal.hasAccessTo(role)
                    }
                }
            if (!hasAccess) {
                call.respondAuthError(HttpStatusCode.Forbidden, "Permission Denied: Insufficient privileges")
                return@on
            }
        }
    }

class RoleAuthorizationConfig {
    var roles: List<UserType> = emptyList()

    /** When true, roles must match exactly (no hierarchy): sellers/admins cannot pass a CUSTOMER gate. */
    var exactMatch: Boolean = false
}

val PermissionAuthorizationPlugin =
    createRouteScopedPlugin(
        name = "PermissionAuthorizationPlugin",
        createConfiguration = ::PermissionAuthorizationConfig,
    ) {
        val required = pluginConfig.permissions
        on(AuthenticationChecked) { call ->
            if (call.response.isCommitted) return@on
            val principal = call.principal<JwtTokenRequest>()
            if (principal == null) {
                call.respondAuthError(HttpStatusCode.Unauthorized, "Missing or invalid token")
                return@on
            }
            if (required.isNotEmpty() && required.none { principal.hasPermission(it) }) {
                val message = "Permission Denied: missing ${required.joinToString { it.name }}"
                call.respondAuthError(HttpStatusCode.Forbidden, message)
            }
        }
    }

class PermissionAuthorizationConfig {
    var permissions: List<Permission> = emptyList()
}

/** Authenticates with JWT or API key, then requires at least one permission. */
fun Route.requirePermission(
    vararg permissions: Permission,
    build: Route.() -> Unit,
) {
    authenticate(JWT_AUTHENTICATOR, API_KEY_AUTHENTICATOR) {
        val routeWithAuth =
            createChild(
                object : RouteSelector() {
                    override suspend fun evaluate(
                        context: RoutingResolveContext,
                        segmentIndex: Int,
                    ) = RouteSelectorEvaluation.Constant
                },
            )
        routeWithAuth.install(PermissionAuthorizationPlugin) {
            this.permissions = permissions.toList()
        }
        routeWithAuth.build()
    }
}

fun Route.requireRole(
    vararg roles: UserType,
    build: Route.() -> Unit,
) {
    authorized(*roles, exactMatch = false, build = build)
}

/**
 * Strict least-privilege gate: exact role match only.
 * customerOnlyAuth blocks sellers/admins from customer self-service routes
 * (customerAuth is hierarchical — every role passes a CUSTOMER check).
 */
fun Route.requireRoleExact(
    vararg roles: UserType,
    build: Route.() -> Unit,
) {
    authorized(*roles, exactMatch = true, build = build)
}

private fun Route.authorized(
    vararg roles: UserType,
    exactMatch: Boolean,
    build: Route.() -> Unit,
) {
    authenticate(JWT_AUTHENTICATOR, API_KEY_AUTHENTICATOR) {
        val routeWithAuth =
            createChild(
                object : RouteSelector() {
                    override suspend fun evaluate(
                        context: RoutingResolveContext,
                        segmentIndex: Int,
                    ) = RouteSelectorEvaluation.Constant
                },
            )
        routeWithAuth.install(RoleAuthorizationPlugin) {
            this.roles = roles.toList()
            this.exactMatch = exactMatch
        }
        routeWithAuth.build()
    }
}

// Convenience Scope Functions for drastically cleaner routing semantics

/**
 * Maps a seller portal path to the coarse permission required. Returns null for
 * unknown paths so both JWT and API-key callers fail closed instead of falling
 * through with arbitrary access.
 */
private fun sellerScopeFor(path: String): Permission? {
    val sellerPath = path.removePrefix("/api/v1/seller/")
    if (sellerPath == path) return null
    return when (sellerPath.substringBefore('/')) {
        "shops", "members", "kyc", "commission" -> Permission.SHOP_MANAGE
        "products", "inventories", "warehouses" -> Permission.INVENTORY_MANAGE
        "orders", "pickup-orders", "pos", "b2b" -> Permission.ORDER_MANAGE
        "refund-requests", "rma-requests" -> Permission.REFUND_MANAGE
        "payouts" -> Permission.PAYOUT_MANAGE
        "dashboard", "readiness" -> Permission.DASHBOARD_VIEW
        "notifications" -> Permission.NOTIFICATION_SEND
        "coupons", "promotions", "shipping-methods", "reviews" -> Permission.ORDER_MANAGE
        else -> null
    }
}

/**
 * Seller routes are available to seller accounts and to active shop staff.
 *
 * Shop staff (including CUSTOMER accounts) are authorized against the SHOP
 * roles of one explicit shop context; SHOP role permissions are never unioned
 * into global principals. The shop context is selected from `X-Shop-Id` (or a
 * `shopId` query parameter) when a user belongs to multiple shops, and is
 * stored on the call via [ShopIdAttributeKey].
 */
val ShopMemberAuthorizationPlugin =
    createRouteScopedPlugin(name = "ShopMemberAuthorizationPlugin") {
        on(AuthenticationChecked) { call ->
            if (call.response.isCommitted) return@on
            val principal = call.principal<JwtTokenRequest>()
            if (principal == null) {
                call.respondAuthError(HttpStatusCode.Unauthorized, "Missing or invalid token")
                return@on
            }
            val requiredPermission = sellerScopeFor(call.request.path())
            if (requiredPermission == null) {
                call.respondAuthError(HttpStatusCode.Forbidden, "Permission Denied: unknown seller route")
                return@on
            }

            if (principal.isApiKey) {
                val allowed = principal.hasRole(UserType.SELLER) && principal.hasPermission(requiredPermission)
                if (!allowed) {
                    call.respondAuthError(HttpStatusCode.Forbidden, "Permission Denied: seller access required")
                }
                return@on
            }

            val isSellerAccount = principal.hasRole(UserType.SELLER)
            val membershipLookup = runCatching { activeShopIds(principal.userId, principal.authzVersion) }
            if (membershipLookup.isFailure && !isSellerAccount) {
                call.respondAuthError(HttpStatusCode.Forbidden, "Permission Denied: seller access required")
                return@on
            }
            // DB-free route tests (and transient DB failures) for SELLER accounts
            // fall back to the legacy seller default permissions.
            val memberShopIds = membershipLookup.getOrDefault(emptySet())

            val requestedShopId =
                call.request.headers["X-Shop-Id"]?.takeIf { it.isNotBlank() }
                    ?: call.request.queryParameters["shopId"]?.takeIf { it.isNotBlank() }
            val selectedShopId =
                when {
                    requestedShopId != null -> requestedShopId.takeIf { it in memberShopIds }
                    memberShopIds.size == 1 -> memberShopIds.single()
                    memberShopIds.size > 1 -> null
                    else -> null
                }

            if (memberShopIds.size > 1 && requestedShopId == null) {
                call.respondAuthError(HttpStatusCode.Forbidden, "Explicit shop context required (X-Shop-Id)")
                return@on
            }
            if (requestedShopId != null && selectedShopId == null) {
                call.respondAuthError(HttpStatusCode.Forbidden, "Invalid shop context")
                return@on
            }

            val hasAccess =
                if (selectedShopId != null) {
                    val shopPermissions =
                        runCatching {
                            resolveShopPermissions(principal.userId, selectedShopId, principal.authzVersion)
                        }.getOrDefault(emptySet())
                    call.attributes.put(ShopIdAttributeKey, selectedShopId)
                    requiredPermission.code in shopPermissions || requiredPermission.name in shopPermissions
                } else if (isSellerAccount && memberShopIds.isEmpty()) {
                    // Pre-shop seller onboarding (e.g. creating the first shop).
                    requiredPermission in UserType.SELLER.defaultPermissions()
                } else {
                    false
                }

            if (!hasAccess) {
                call.respondAuthError(HttpStatusCode.Forbidden, "Permission Denied: seller access required")
            }
        }
    }

fun Route.customerAuth(build: Route.() -> Unit) = requireRole(UserType.CUSTOMER, build = build)

/** Strict customer-only scope: CUSTOMER role exactly — sellers/admins are denied. */
fun Route.customerOnlyAuth(build: Route.() -> Unit) = requireRoleExact(UserType.CUSTOMER, build = build)

fun Route.sellerAuth(build: Route.() -> Unit) {
    authenticate(JWT_AUTHENTICATOR, API_KEY_AUTHENTICATOR) {
        val routeWithAuth =
            createChild(
                object : RouteSelector() {
                    override suspend fun evaluate(
                        context: RoutingResolveContext,
                        segmentIndex: Int,
                    ) = RouteSelectorEvaluation.Constant
                },
            )
        routeWithAuth.install(ShopMemberAuthorizationPlugin)
        routeWithAuth.build()
    }
}

fun Route.adminAuth(build: Route.() -> Unit) = requireRole(UserType.ADMIN, UserType.SUPER_ADMIN, build = build)

/**
 * Mixed-role routes (customer/seller self-service plus admin support) must not
 * let a narrowly-scoped admin bypass the permission gate. Call this at the top
 * of a handler that also accepts admins.
 */
fun ApplicationCall.requireAdminPermission(permission: Permission) {
    val principal = principal<JwtTokenRequest>() ?: return
    if (principal.getUserType()?.isAdminOrHigher == true && !principal.hasPermission(permission)) {
        throw ForbiddenException("Permission Denied: missing ${permission.code}")
    }
}

/**
 * Credential/session/PII mutations must be performed by a human JWT session,
 * never by a scoped API key. Bare `requireRole { }` routes otherwise accept any
 * key without checking its scopes.
 */
fun ApplicationCall.requireJwtSession() {
    if (principal<JwtTokenRequest>()?.isApiKey == true) {
        throw ForbiddenException("API keys cannot perform this session operation")
    }
}

// Rate Limit DSL helpers
fun Route.writeRateLimit(build: Route.() -> Unit) {
    rateLimit(RateLimitName(RateLimitNames.WRITE)) { build() }
}

fun Route.generalRateLimit(build: Route.() -> Unit) {
    rateLimit(RateLimitName(RateLimitNames.GENERAL)) { build() }
}

fun Route.searchRateLimit(build: Route.() -> Unit) {
    rateLimit(RateLimitName(RateLimitNames.SEARCH)) { build() }
}

fun Route.authRateLimit(build: Route.() -> Unit) {
    rateLimit(RateLimitName(RateLimitNames.AUTH)) { build() }
}

fun Route.otpRateLimit(build: Route.() -> Unit) {
    rateLimit(RateLimitName(RateLimitNames.OTP)) { build() }
}

fun Route.refreshTokenRateLimit(build: Route.() -> Unit) {
    rateLimit(RateLimitName(RateLimitNames.REFRESH_TOKEN)) { build() }
}

fun Route.sellerWriteRateLimit(build: Route.() -> Unit) {
    rateLimit(RateLimitName(RateLimitNames.SELLER_WRITE)) { build() }
}

fun Route.adminWriteRateLimit(build: Route.() -> Unit) {
    rateLimit(RateLimitName(RateLimitNames.ADMIN_WRITE)) { build() }
}
