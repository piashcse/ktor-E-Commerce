package com.piashcse.database.entities

import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.javatime.datetime

object ShippingMethodTable : BaseIdTable("shipping_method") {
    val name = varchar("name", 50)
    val type = varchar("type", 50).nullable() // e.g., Standard, Express
    val price = decimal("price", 10, 2)
    val deliveryTime = varchar("delivery_time", 50).nullable() // e.g., 3-5 days

    /** Null for platform-wide methods; set for seller-specific rates. */
    val shopId = reference("shop_id", ShopTable.id).nullable().index()
    val isActive = bool("is_active").default(true).index()
    val deletedAt = datetime("deleted_at").nullable().index()
}

class ShippingMethodDAO(
    id: EntityID<String>,
) : BaseEntity(id, ShippingMethodTable) {
    companion object : BaseEntityClass<ShippingMethodDAO>(ShippingMethodTable, ShippingMethodDAO::class.java)

    var name by ShippingMethodTable.name
    var type by ShippingMethodTable.type
    var price by ShippingMethodTable.price
    var deliveryTime by ShippingMethodTable.deliveryTime
    var shopId by ShippingMethodTable.shopId
    var isActive by ShippingMethodTable.isActive
    var deletedAt by ShippingMethodTable.deletedAt

    fun isAvailable(): Boolean = isActive && deletedAt == null
}
