package com.piashcse.utils.extension

import com.piashcse.constants.MembershipStatus
import com.piashcse.constants.Message
import com.piashcse.constants.Permission
import com.piashcse.constants.UserType
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SellerTable
import com.piashcse.database.entities.ShopMemberTable
import com.piashcse.database.entities.ShopTable
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.feature.rbac.resolveShopPermissions
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

/**
 * Verifies that the resource is owned by the specified user ID.
 * Throws ForbiddenException if the user is not the owner.
 */
fun <T : BaseEntity> T.verifyOwnership(
    expectedUserId: String,
    resourceName: String,
    getUserId: (T) -> String,
): T {
    if (getUserId(this) != expectedUserId) {
        throw ForbiddenException(Message.Errors.notOwner(resourceName))
    }
    return this
}

/**
 * Finds the seller record for a user. Shop staff are not sellers themselves;
 * for an accepted invitation, resolve the inviting shop's seller record so the
 * existing seller-scoped repositories work for members too.
 */
fun findSellerByUserId(userId: String): SellerDAO? {
    // The account's own seller row (including pre-shop onboarding rows) wins.
    SellerDAO.find { SellerTable.userId eq userId }.firstOrNull()?.let { return it }
    val activeShopIds =
        ShopMemberTable
            .select(ShopMemberTable.shopId)
            .where {
                (ShopMemberTable.userId eq userId.entityID(UserTable)) and
                    (ShopMemberTable.status eq MembershipStatus.ACTIVE)
            }.map { it[ShopMemberTable.shopId].value }
            .distinct()
    // Ambiguous multi-shop staff must fail closed rather than guess a shop.
    if (activeShopIds.size != 1) return null
    return SellerDAO
        .find {
            SellerTable.shopId eq activeShopIds.single().entityID(ShopTable)
        }.firstOrNull()
}

/** Shop-scoped permission check for service-level guards (explicit shop context). */
suspend fun requireShopPermission(
    userId: String,
    shopId: String,
    permission: Permission,
) {
    val permissions = resolveShopPermissions(userId, shopId)
    if (permission.code !in permissions && permission.name !in permissions) {
        throw ForbiddenException("Permission Denied: missing ${permission.code}")
    }
}

/** Finds the seller record for a given user ID or throws ForbiddenException. */
fun requireSellerByUserId(userId: String): SellerDAO =
    findSellerByUserId(userId) ?: throw ForbiddenException(Message.Errors.SELLER_REQUIRED)

/** Seller record + approved shop ID in one call; the shared guard for seller-scoped writes. */
fun requireSellerShopId(userId: String): String =
    requireSellerByUserId(userId).shopId?.value
        ?: throw ForbiddenException(Message.Orders.NO_SHOP_ASSOCIATED)

/** Checks if a seller owns a specific shop. Uses the provided seller or looks it up. */
fun sellerOwnsShop(
    userId: String,
    shopId: String,
): Boolean = sellerOwnsShop(findSellerByUserId(userId), shopId)

fun sellerOwnsShop(
    seller: SellerDAO?,
    shopId: String,
): Boolean = seller?.shopId?.value == shopId

/**
 * Shared order gate: customer owner, shop seller, or admin. Replaces the
 * copy-pasted isCustomer/isSeller/isAdmin triple.
 */
fun requireOrderAccess(
    orderUserId: String,
    orderShopId: String?,
    callerUserId: String,
    callerType: UserType,
) {
    // Cheap checks first — seller lookup hits the DB, so admins/owners skip it.
    if (orderUserId == callerUserId) return
    if (callerType == UserType.ADMIN || callerType == UserType.SUPER_ADMIN) return
    val isSeller = orderShopId?.let { sellerOwnsShop(callerUserId, it) } == true
    if (!isSeller) throw ForbiddenException(Message.Orders.UNAUTHORIZED)
}

/**
 * Refund access = order access (customer owner, shop seller, or admin).
 * Converts ForbiddenException to ValidationException to preserve the
 * historic refund-repository guard type (400, same message).
 */
fun requireRefundAccess(
    orderUserId: String,
    orderShopId: String?,
    callerUserId: String,
    callerType: UserType,
) {
    try {
        requireOrderAccess(orderUserId, orderShopId, callerUserId, callerType)
    } catch (e: ForbiddenException) {
        throw ValidationException(e.message ?: Message.Orders.UNAUTHORIZED)
    }
}
