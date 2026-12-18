package com.piashcse.feature.inventory

import com.piashcse.constants.InventoryStatus
import com.piashcse.constants.Message
import com.piashcse.database.entities.*
import com.piashcse.mapper.toInventoryResponse
import com.piashcse.model.request.InventoryRequest
import com.piashcse.model.response.InventoryResponse
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.db.isUniqueViolation
import com.piashcse.utils.extension.*
import com.piashcse.utils.validator.ConflictException
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.sql.SQLException
import java.sql.SQLTransientException

class InventoryRepositoryImpl : InventoryRepository {
    companion object {
        private const val DEFAULT_MIN_STOCK = 10
        private const val DEFAULT_MAX_STOCK = 1000
    }

    private fun requireOwnedProduct(
        actorUserId: String,
        productId: String,
    ): ProductDAO = requireProductForShop(requireSellerShopId(actorUserId), productId)

    private fun requireProductForShop(
        shopId: String,
        productId: String,
    ): ProductDAO {
        val product = ProductDAO.findById(productId) ?: productId.throwNotFound("Product")
        if (product.shopId?.value != shopId) throw ForbiddenException(Message.Errors.FORBIDDEN)
        return product
    }

    private fun requireVariant(
        productId: String,
        variantId: String?,
    ): ProductVariantDAO? {
        if (variantId == null) return null
        val variant = ProductVariantDAO.findById(variantId) ?: variantId.throwNotFound("Variant")
        if (variant.productId.value != productId) throw ValidationException("Variant does not belong to this product")
        return variant
    }

    private fun variantOp(variantId: String?) =
        if (variantId == null) {
            InventoryTable.variantId.isNull()
        } else {
            InventoryTable.variantId eq variantId.entityID(ProductVariantTable)
        }

    /**
     * Resolves the explicitly requested warehouse or the oldest active
     * warehouse (the shop's default). Inactive warehouses are never used for
     * stock adjustments.
     */
    private fun resolveWarehouse(
        shopId: String,
        warehouseId: String?,
    ): WarehouseDAO {
        if (warehouseId != null) {
            val warehouse = WarehouseDAO.findById(warehouseId) ?: warehouseId.throwNotFound("Warehouse")
            if (warehouse.shopId.value != shopId) throw ForbiddenException(Message.Errors.FORBIDDEN)
            if (!warehouse.isActive) throw ValidationException("Warehouse is inactive")
            return warehouse
        }
        val active =
            WarehouseDAO
                .find {
                    (WarehouseTable.shopId eq shopId.entityID(ShopTable)) and (WarehouseTable.isActive eq true)
                }.orderBy(WarehouseTable.createdAt to SortOrder.ASC)
                .firstOrNull()
        if (active != null) return active

        val anyWarehouse =
            WarehouseDAO
                .find { WarehouseTable.shopId eq shopId.entityID(ShopTable) }
                .orderBy(WarehouseTable.createdAt to SortOrder.ASC)
                .firstOrNull()
        if (anyWarehouse != null) throw ValidationException("Shop has no active warehouse")
        return WarehouseDAO.new {
            this.shopId = shopId.entityID(ShopTable)
            name = "Default"
            code = "DEFAULT"
        }
    }

    private fun requireValidStockLevels(
        stockQuantity: Int,
        minimumStockLevel: Int?,
        maximumStockLevel: Int?,
        existingMinimum: Int? = null,
        existingMaximum: Int? = null,
    ) {
        if (stockQuantity < 0) throw ValidationException(Message.Inventory.NEGATIVE_STOCK)
        if (minimumStockLevel != null && minimumStockLevel < 0) {
            throw ValidationException(Message.Validation.negativeValue("Minimum stock level"))
        }
        if (maximumStockLevel != null && maximumStockLevel < 0) {
            throw ValidationException(Message.Validation.negativeValue("Maximum stock level"))
        }
        val effectiveMin = minimumStockLevel ?: existingMinimum ?: DEFAULT_MIN_STOCK
        val effectiveMax = maximumStockLevel ?: existingMaximum ?: DEFAULT_MAX_STOCK
        if (effectiveMin > effectiveMax) {
            throw ValidationException("Minimum stock level cannot exceed maximum stock level")
        }
        if (stockQuantity > effectiveMax) {
            throw ValidationException("Maximum stock level cannot be below the current stock quantity")
        }
    }

    private suspend fun <T> inventoryWrite(block: () -> T): T =
        try {
            retryQuery(block = block)
        } catch (error: Exception) {
            if (error.isUniqueViolation()) {
                throw ConflictException("Inventory was updated concurrently; retry the request")
            }
            if (generateSequence<Throwable>(error) { it.cause }.any {
                    it is SQLTransientException ||
                        (it is SQLException && it.sqlState?.startsWith("40") == true)
                }
            ) {
                throw ConflictException("Inventory is temporarily locked by a concurrent update; retry the request")
            }
            throw error
        }

    private fun validateUpsertRequest(inventoryRequest: InventoryRequest) {
        inventoryRequest.productId.requireNotBlank("Product ID")
        inventoryRequest.shopId.requireNotBlank("Shop ID")
        if (inventoryRequest.stockQuantity < 0) throw ValidationException(Message.Inventory.NEGATIVE_STOCK)
        if (inventoryRequest.reservedQuantity < 0) {
            throw ValidationException(Message.Validation.negativeValue("Reserved quantity"))
        }
        if (inventoryRequest.reservedQuantity > inventoryRequest.stockQuantity) {
            throw ValidationException("Reserved quantity cannot exceed stock quantity")
        }
        if (inventoryRequest.minimumStockLevel != null && inventoryRequest.minimumStockLevel < 0) {
            throw ValidationException(Message.Validation.negativeValue("Minimum stock level"))
        }
        if (inventoryRequest.maximumStockLevel != null && inventoryRequest.maximumStockLevel < 0) {
            throw ValidationException(Message.Validation.negativeValue("Maximum stock level"))
        }
        if (inventoryRequest.maximumStockLevel != null &&
            inventoryRequest.maximumStockLevel < inventoryRequest.stockQuantity
        ) {
            throw ValidationException("Maximum stock level cannot be below the current stock quantity")
        }
    }

    override suspend fun createOrUpdateInventory(
        inventoryRequest: InventoryRequest,
        actorUserId: String,
    ): InventoryResponse =
        inventoryWrite {
            validateUpsertRequest(inventoryRequest)

            val sellerShopId = requireSellerShopId(actorUserId)
            if (inventoryRequest.shopId != sellerShopId) throw ForbiddenException(Message.Errors.FORBIDDEN)

            val product = requireProductForShop(sellerShopId, inventoryRequest.productId)
            val variant = requireVariant(product.id.value, inventoryRequest.variantId)
            val warehouse = resolveWarehouse(sellerShopId, inventoryRequest.warehouseId)

            val existing =
                InventoryDAO
                    .find {
                        (InventoryTable.productId eq product.id) and
                            (InventoryTable.shopId eq sellerShopId.entityID(ShopTable)) and
                            (InventoryTable.warehouseId eq warehouse.id) and
                            variantOp(inventoryRequest.variantId)
                    }.forUpdate()
                    .firstOrNull()

            requireValidStockLevels(
                inventoryRequest.stockQuantity,
                inventoryRequest.minimumStockLevel,
                inventoryRequest.maximumStockLevel,
                existing?.minimumStockLevel,
                existing?.maximumStockLevel,
            )

            val inventory =
                existing ?: InventoryDAO.new {
                    productId = product.id
                    variantId = variant?.id
                    shopId = sellerShopId.entityID(ShopTable)
                    warehouseId = warehouse.id
                    stockQuantity = 0
                    reservedQuantity = 0
                    minimumStockLevel = DEFAULT_MIN_STOCK
                    maximumStockLevel = DEFAULT_MAX_STOCK
                    status = InventoryStatus.OUT_OF_STOCK
                }
            inventory.minimumStockLevel = inventoryRequest.minimumStockLevel ?: inventory.minimumStockLevel
            inventory.maximumStockLevel = inventoryRequest.maximumStockLevel ?: inventory.maximumStockLevel
            inventory.reservedQuantity = inventoryRequest.reservedQuantity
            inventory.applyStockChange(
                inventoryRequest.stockQuantity,
                reason = if (existing == null) "INVENTORY_CREATED" else "INVENTORY_UPSERT",
                actorUserId = actorUserId,
                referenceType = "INVENTORY",
                referenceId = inventory.id.value,
            )
            product.refreshProductStatus()
            inventory.toInventoryResponse(product.name, product.sku)
        }

    override suspend fun getInventoryByProduct(
        productId: String,
        actorUserId: String,
        variantId: String?,
    ): InventoryResponse? =
        query {
            val product = requireOwnedProduct(actorUserId, productId)
            requireVariant(product.id.value, variantId)
            InventoryDAO
                .find {
                    (InventoryTable.productId eq product.id) and variantOp(variantId)
                }.orderBy(InventoryTable.createdAt to SortOrder.ASC)
                .firstOrNull()
                ?.toInventoryResponse(product.name, product.sku)
        }

    override suspend fun updateStock(
        actorUserId: String,
        productId: String,
        quantity: Int,
        operation: String,
        warehouseId: String?,
        variantId: String?,
    ): InventoryResponse =
        inventoryWrite {
            val product = requireOwnedProduct(actorUserId, productId)
            requireVariant(product.id.value, variantId)
            val shopId = product.shopId?.value ?: throw ForbiddenException(Message.Errors.FORBIDDEN)
            val warehouse = resolveWarehouse(shopId, warehouseId)
            val inventory =
                InventoryDAO
                    .find {
                        (InventoryTable.productId eq product.id) and
                            (InventoryTable.shopId eq shopId.entityID(ShopTable)) and
                            (InventoryTable.warehouseId eq warehouse.id) and
                            variantOp(variantId)
                    }.forUpdate()
                    .orderBy(InventoryTable.createdAt to SortOrder.ASC)
                    .firstOrNull()
                    ?: productId.throwNotFound("Inventory")

            val normalizedOp = operation.lowercase()
            if (normalizedOp !in listOf("add", "subtract", "set")) {
                throw ValidationException(Message.Inventory.invalidOperation(operation))
            }
            if (normalizedOp == "set") {
                if (quantity < 0) throw ValidationException(Message.Inventory.quantityNotPositive(operation))
            } else if (quantity <= 0) {
                throw ValidationException(Message.Inventory.quantityNotPositive(operation))
            }

            val newStock =
                when (normalizedOp) {
                    "add" -> {
                        try {
                            Math.addExact(inventory.stockQuantity, quantity)
                        } catch (_: ArithmeticException) {
                            throw ValidationException("Stock quantity exceeds the supported range")
                        }
                    }
                    "subtract" -> {
                        if (inventory.stockQuantity < quantity) {
                            throw ValidationException(Message.Inventory.insufficientStock(inventory.stockQuantity, quantity))
                        }
                        inventory.stockQuantity - quantity
                    }
                    "set" -> quantity
                    else -> throw ValidationException(Message.Inventory.invalidOperation(operation))
                }

            if (newStock > inventory.maximumStockLevel) {
                throw ValidationException("Stock cannot exceed the maximum level ${inventory.maximumStockLevel}")
            }

            inventory.applyStockChange(
                newStock,
                reason = "STOCK_${normalizedOp.uppercase()}",
                actorUserId = actorUserId,
                referenceType = "MANUAL_ADJUSTMENT",
                referenceId = product.id.value,
            )
            product.refreshProductStatus()
            inventory.toInventoryResponse(product.name, product.sku)
        }

    override suspend fun getLowStockProducts(
        actorUserId: String,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<InventoryResponse> =
        query {
            val shopId = requireSellerShopId(actorUserId)
            InventoryTable
                .selectAll()
                .andWhere { InventoryTable.shopId eq shopId }
                .andWhere { InventoryTable.stockQuantity lessEq InventoryTable.minimumStockLevel }
                .orderBy(InventoryTable.stockQuantity to SortOrder.ASC)
                .toPaginatedResponse(limit, offset) { InventoryDAO.wrapRow(it).toInventoryResponse() }
                .let { enrichInventoryPage(it) }
        }

    override suspend fun getInventoryByShop(
        actorUserId: String,
        shopId: String,
        search: String?,
        lowStockOnly: Boolean,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<InventoryResponse> =
        query {
            if (requireSellerShopId(actorUserId) != shopId) throw ForbiddenException(Message.Errors.FORBIDDEN)
            val matchingProductIds = matchingProductIds(search)
            InventoryTable
                .selectAll()
                .andWhere { InventoryTable.shopId eq shopId }
                .also { q ->
                    matchingProductIds?.let { q.andWhere { InventoryTable.productId inList it } }
                    if (lowStockOnly) q.andWhere { InventoryTable.stockQuantity lessEq InventoryTable.minimumStockLevel }
                }.orderBy(InventoryTable.stockQuantity to SortOrder.ASC)
                .toPaginatedResponse(limit, offset) { InventoryDAO.wrapRow(it).toInventoryResponse() }
                .let { enrichInventoryPage(it) }
        }

    override suspend fun getAllInventory(
        limit: Int,
        offset: Int,
        shopId: String?,
        search: String?,
        lowStockOnly: Boolean,
    ): PaginatedResponse<InventoryResponse> =
        query {
            val matchingProductIds = matchingProductIds(search)
            val baseQuery = InventoryTable.selectAll()
            shopId?.let { baseQuery.andWhere { InventoryTable.shopId eq it } }
            matchingProductIds?.let { baseQuery.andWhere { InventoryTable.productId inList it } }
            if (lowStockOnly) {
                baseQuery.andWhere { InventoryTable.stockQuantity lessEq InventoryTable.minimumStockLevel }
            }
            baseQuery
                .toPaginatedResponse(limit, offset) { InventoryDAO.wrapRow(it).toInventoryResponse() }
                .let { enrichInventoryPage(it) }
        }

    /** Null means no search term; empty list means the term matched nothing. */
    private fun matchingProductIds(search: String?): List<org.jetbrains.exposed.v1.core.dao.id.EntityID<String>>? {
        val term = search?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val pattern = "%${term.lowercase()}%"
        return ProductDAO
            .find {
                (ProductTable.name.lowerCase() like pattern) or (ProductTable.sku.lowerCase() like pattern)
            }.map { it.id }
    }

    private fun enrichInventoryPage(page: PaginatedResponse<InventoryResponse>): PaginatedResponse<InventoryResponse> {
        if (page.data.isEmpty()) return page
        val products =
            ProductDAO
                .find {
                    ProductTable.id inList
                        page.data
                            .map { it.productId }
                            .distinct()
                            .map { it.entityID(ProductTable) }
                }.associateBy { it.id.value }
        return page.copy(
            data =
                page.data.map {
                    val product = products[it.productId]
                    it.copy(productName = product?.name, sku = product?.sku)
                },
        )
    }
}
