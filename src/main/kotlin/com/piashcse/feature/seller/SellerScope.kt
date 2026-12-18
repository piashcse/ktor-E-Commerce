package com.piashcse.feature.seller

import com.piashcse.constants.MembershipStatus
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SellerTable
import com.piashcse.database.entities.ShopMemberTable
import com.piashcse.database.entities.UserTable
import com.piashcse.utils.extension.entityID
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.select

/**
 * Single shop-member/seller scope resolver shared by seller tools, payouts,
 * dashboards, disputes and KYC. A direct seller row wins; active shop members
 * resolve the seller record owning the inviting shop.
 */
object SellerScope {
    fun sellersForUserId(userId: String): List<SellerDAO> {
        val userIdEntity = userId.entityID(UserTable)
        val memberShopIds =
            ShopMemberTable
                .select(ShopMemberTable.shopId)
                .where {
                    (ShopMemberTable.userId eq userIdEntity) and
                        (ShopMemberTable.status eq MembershipStatus.ACTIVE)
                }.map { it[ShopMemberTable.shopId] }
        val condition =
            if (memberShopIds.isEmpty()) {
                SellerTable.userId eq userIdEntity
            } else {
                (SellerTable.userId eq userIdEntity) or (SellerTable.shopId inList memberShopIds)
            }
        return SellerDAO
            .find { condition }
            .toList()
            .sortedBy { if (it.userId.value == userId) 0 else 1 }
    }

    fun sellerIdsForUserId(userId: String): List<EntityID<String>> = sellersForUserId(userId).map { it.id }.distinct()

    fun primarySellerForUserId(userId: String): SellerDAO? = sellersForUserId(userId).firstOrNull()

    fun shopIdsForUserId(userId: String): List<String> = sellersForUserId(userId).mapNotNull { it.shopId?.value }.distinct()
}
