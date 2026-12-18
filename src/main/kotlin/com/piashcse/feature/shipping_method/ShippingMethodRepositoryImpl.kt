package com.piashcse.feature.shipping_method

import com.piashcse.database.entities.ShippingMethodDAO
import com.piashcse.database.entities.ShippingMethodTable
import com.piashcse.database.entities.ShopTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.mapper.toShippingMethodResponse
import com.piashcse.model.request.ShippingMethodRequest
import com.piashcse.model.response.ShippingMethodResponse
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.ForbiddenException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll

class ShippingMethodRepositoryImpl : ShippingMethodRepository {
    private fun findMethod(methodId: String): ShippingMethodDAO =
        ShippingMethodDAO.findById(methodId) ?: methodId.throwNotFound("ShippingMethod")

    private fun ShippingMethodDAO.applyCommonFields(request: ShippingMethodRequest) {
        name = request.name
        type = request.type
        price = request.price
        deliveryTime = request.deliveryTime
    }

    private fun ShippingMethodDAO.applyUpdate(request: ShippingMethodRequest) {
        applyCommonFields(request)
        request.isActive?.let { isActive = it }
    }

    private fun ShippingMethodDAO.softDelete() {
        if (deletedAt == null) {
            deletedAt = currentUtc()
            isActive = false
        }
    }

    private fun createMethod(
        request: ShippingMethodRequest,
        shopId: EntityID<String>?,
    ): ShippingMethodResponse =
        ShippingMethodDAO
            .new {
                applyCommonFields(request)
                if (shopId != null) this.shopId = shopId
                isActive = request.isActive ?: true
            }.toShippingMethodResponse()

    override suspend fun createShippingMethod(request: ShippingMethodRequest): ShippingMethodResponse =
        query { createMethod(request, null) }

    override suspend fun getShippingMethods(
        limit: Int,
        offset: Int,
        shopId: String?,
    ): PaginatedResponse<ShippingMethodResponse> =
        query {
            ShippingMethodTable
                .selectAll()
                .andWhere {
                    (ShippingMethodTable.isActive eq true) and ShippingMethodTable.deletedAt.isNull()
                }.also { query ->
                    shopId?.takeIf { it.isNotBlank() }?.let { value ->
                        query.andWhere {
                            (ShippingMethodTable.shopId.isNull()) or
                                (ShippingMethodTable.shopId eq value.entityID(ShopTable))
                        }
                    }
                }.orderBy(ShippingMethodTable.createdAt to SortOrder.DESC)
                .toPaginatedResponse(limit, offset) { ShippingMethodDAO.wrapRow(it).toShippingMethodResponse() }
        }

    override suspend fun updateShippingMethod(
        methodId: String,
        request: ShippingMethodRequest,
    ): ShippingMethodResponse =
        query {
            val method = findMethod(methodId)
            if (method.deletedAt != null) throw methodId.throwNotFound("ShippingMethod")
            method.apply { applyUpdate(request) }.toShippingMethodResponse()
        }

    override suspend fun deleteShippingMethod(methodId: String): Boolean =
        query {
            findMethod(methodId).softDelete()
            true
        }

    override suspend fun getSellerShippingMethods(
        shopId: String,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<ShippingMethodResponse> =
        query {
            ShippingMethodTable
                .selectAll()
                .andWhere {
                    (ShippingMethodTable.shopId eq shopId.entityID(ShopTable)) and
                        ShippingMethodTable.deletedAt.isNull()
                }.orderBy(ShippingMethodTable.createdAt to SortOrder.DESC)
                .toPaginatedResponse(limit, offset) { ShippingMethodDAO.wrapRow(it).toShippingMethodResponse() }
        }

    override suspend fun createSellerShippingMethod(
        shopId: String,
        request: ShippingMethodRequest,
    ): ShippingMethodResponse = query { createMethod(request, shopId.entityID(ShopTable)) }

    override suspend fun updateSellerShippingMethod(
        shopId: String,
        methodId: String,
        request: ShippingMethodRequest,
    ): ShippingMethodResponse =
        query {
            val method = findMethod(methodId)
            if (method.shopId?.value != shopId) throw ForbiddenException("Shipping method belongs to another shop")
            if (method.deletedAt != null) throw methodId.throwNotFound("ShippingMethod")
            method.apply { applyUpdate(request) }.toShippingMethodResponse()
        }

    override suspend fun deleteSellerShippingMethod(
        shopId: String,
        methodId: String,
    ): Boolean =
        query {
            val method = findMethod(methodId)
            if (method.shopId?.value != shopId) throw ForbiddenException("Shipping method belongs to another shop")
            method.softDelete()
            true
        }
}
