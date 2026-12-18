package com.piashcse.feature.rbac

import com.piashcse.constants.MembershipStatus
import com.piashcse.constants.RbacDefaults
import com.piashcse.constants.RoleScope
import com.piashcse.constants.UserType
import com.piashcse.database.entities.AuthRoleTable
import com.piashcse.database.entities.AuthUserRoleTable
import com.piashcse.database.entities.ShopMemberTable
import com.piashcse.database.entities.ShopTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.event.AdminAudit
import com.piashcse.feature.auth.AuthTokenService
import com.piashcse.utils.extension.entityIDs
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.selectAll

/** Effective permissions and platform role assignment. */
class RbacUserService {
    private val tokens = AuthTokenService()

    suspend fun permissionsForUser(userId: String): Set<String> {
        val user = query { UserDAO.findById(userId) } ?: return emptySet()
        return resolvePermissions(user)
    }

    suspend fun permissionsForUser(user: UserDAO): Set<String> = resolvePermissions(user)

    suspend fun activeShopIds(
        userId: String,
        authzVersion: Int? = null,
    ): Set<String> =
        com.piashcse.feature.rbac
            .activeShopIds(userId, authzVersion)

    suspend fun permissionsForShop(
        userId: String,
        shopId: String,
        authzVersion: Int? = null,
    ): Set<String> = resolveShopPermissions(userId, shopId, authzVersion)

    /** True when the actor holds every permission in [roleCode]; super admin always passes. */
    suspend fun canGrantRole(
        actorUserId: String,
        roleCode: String,
    ): Boolean {
        val permissions =
            query {
                val roleId =
                    AuthRoleTable
                        .selectAll()
                        .where { AuthRoleTable.code eq roleCode }
                        .firstOrNull()
                        ?.get(AuthRoleTable.id)
                        ?.value
                        ?: return@query emptySet()
                rolePermissionCodes(listOf(roleId))
            }
        if (permissions.isEmpty()) return true
        if (isSuperAdmin(actorUserId)) return true
        val actor = permissionsForUser(actorUserId)
        return permissions.all { it in actor }
    }

    // ── Permissions ──────────────────────────────────────────────────────
    suspend fun getUserRoles(userId: String): EffectivePermissionsResponse = effectivePermissions(userId)

    suspend fun setUserRoles(
        actorUserId: String,
        userId: String,
        roleIds: List<String>,
    ): EffectivePermissionsResponse {
        val user = query { UserDAO.findById(userId) ?: userId.throwNotFound("User") }
        // Only a super admin may change roles on an admin account. Without this,
        // a lesser admin can strip another admin/super-admin back to no roles.
        if (user.userType in listOf(UserType.ADMIN, UserType.SUPER_ADMIN) && !isSuperAdmin(actorUserId)) {
            throw ForbiddenException("Only a super admin can modify admin role assignments")
        }
        if (roleIds.isNotEmpty() && user.userType != UserType.ADMIN && user.userType != UserType.SUPER_ADMIN) {
            throw ValidationException("Admin roles can only be assigned to ADMIN accounts")
        }
        val roles =
            if (roleIds.isEmpty()) {
                emptyList()
            } else {
                query {
                    rolesByIds(roleIds).values.map { it.toRoleRef() }
                }
            }
        val missing = roleIds.distinct().size - roles.size
        if (missing > 0) throw ValidationException("One or more roles were not found")
        if (roles.any { it.scopeType != RoleScope.GLOBAL }) throw ValidationException("Only GLOBAL roles can be assigned to platform users")

        val requestedPermissions = query { rolePermissionCodes(roles.map { it.id }) }
        ensureCanGrant(actorUserId, requestedPermissions)

        val superAdmin = isSuperAdmin(actorUserId)
        val targetIsSuper = roles.any { it.code == RbacDefaults.SUPER_ADMIN_ROLE_CODE }
        if (targetIsSuper && !superAdmin) throw ForbiddenException("Only a super admin can grant the super admin role")

        val targetId = user.id.value
        query {
            val current = UserDAO.findById(targetId) ?: targetId.throwNotFound("User")
            val currentlySuper = isSuperAdminTx(targetId)
            if (currentlySuper && !targetIsSuper) {
                if (superAdminCountTx() <= 1) {
                    throw ValidationException("Cannot remove the last super admin")
                }
            }
            replacePlatformRolesTx(targetId, roles.map { it.id }, actorUserId)
            current.authzVersion += 1
            // Privilege changes invalidate existing sessions and API keys.
            current.tokenVersion += 1
            tokens.revokeAllUserTokensTx(targetId)
        }
        invalidateMembershipCaches(targetId)
        AdminAudit.publish(actorUserId, "RBAC_USER_ROLES_UPDATED", "USER", userId, roleIds.joinToString())
        return effectivePermissions(userId)
    }

    suspend fun effectivePermissions(userId: String): EffectivePermissionsResponse {
        val user = query { UserDAO.findById(userId) } ?: userId.throwNotFound("User")
        val (roles, memberships) =
            query {
                val platformRoleIds =
                    AuthUserRoleTable
                        .selectAll()
                        .where { AuthUserRoleTable.userId eq user.id }
                        .map { it[AuthUserRoleTable.roleId].value }
                val roles = rolesByIds(platformRoleIds).values.map { it.toRoleRef() }.sortedBy { it.code }

                val memberRows =
                    ShopMemberTable
                        .selectAll()
                        .where { (ShopMemberTable.userId eq user.id) and (ShopMemberTable.status neq MembershipStatus.REMOVED) }
                        .orderBy(ShopMemberTable.createdAt to SortOrder.ASC)
                        .toList()
                val memberIds = memberRows.map { it[ShopMemberTable.id].value }
                val roleCodes = roleCodesByMemberIds(memberIds)

                val shopIds = memberRows.map { it[ShopMemberTable.shopId].value }.distinct()
                val shopNames =
                    if (shopIds.isEmpty()) {
                        emptyMap()
                    } else {
                        ShopTable
                            .selectAll()
                            .where { ShopTable.id inList shopIds.entityIDs(ShopTable) }
                            .associate { it[ShopTable.id].value to it[ShopTable.name] }
                    }
                val memberships =
                    memberRows.map { row ->
                        MembershipRef(
                            shopId = row[ShopMemberTable.shopId].value,
                            shopName = shopNames[row[ShopMemberTable.shopId].value],
                            isOwner = row[ShopMemberTable.isOwner],
                            roles = roleCodes[row[ShopMemberTable.id].value].orEmpty(),
                        )
                    }
                roles to memberships
            }
        return EffectivePermissionsResponse(
            userId = user.id.value,
            email = user.email,
            accountType = user.userType.name,
            roles = roles,
            memberships = memberships,
            permissions = permissionsForUser(user).sorted(),
        )
    }

    // ── Helpers ──────────────────────────────────────────────────────────
}
