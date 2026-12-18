package com.piashcse.database.entities

import com.piashcse.constants.ShopStatus
import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import java.math.BigDecimal

object ShopTable : BaseIdTable("shop") {
    val userId = reference("user_id", UserTable.id)
    val categoryId = reference("category_id", ShopCategoryTable.id)
    val name = text("name")
    val description = text("description").nullable()
    val address = text("address").nullable()
    val phone = varchar("phone", 20).nullable()
    val email = varchar("email", 255).nullable()
    val logo = varchar("logo", 500).nullable()
    val coverImage = varchar("cover_image", 500).nullable()
    val status = enumerationByName<ShopStatus>("status", 50).default(ShopStatus.PENDING)
    val rejectionReason = text("rejection_reason").nullable()
    val suspendedReason = text("suspended_reason").nullable()
    val rating = decimal("rating", 3, 2).default(BigDecimal("0.00"))
    val totalReviews = integer("total_reviews").default(0)
    // createdAt and updatedAt are inherited from BaseIdTable, so we don't need to redeclare them
}

class ShopDAO(
    id: EntityID<String>,
) : BaseEntity(id, ShopTable) {
    companion object : BaseEntityClass<ShopDAO>(ShopTable, ShopDAO::class.java)

    var userId by ShopTable.userId
    var categoryId by ShopTable.categoryId
    var name by ShopTable.name
    var description by ShopTable.description
    var address by ShopTable.address
    var phone by ShopTable.phone
    var email by ShopTable.email
    var logo by ShopTable.logo
    var coverImage by ShopTable.coverImage
    var status by ShopTable.status
    var rejectionReason by ShopTable.rejectionReason
    var suspendedReason by ShopTable.suspendedReason
    var rating by ShopTable.rating
    var totalReviews by ShopTable.totalReviews
}
