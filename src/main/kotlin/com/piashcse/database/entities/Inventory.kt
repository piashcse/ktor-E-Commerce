package com.piashcse.database.entities

import com.piashcse.constants.AppConstants
import com.piashcse.constants.InventoryStatus
import com.piashcse.constants.Message
import com.piashcse.constants.ProductStatus
import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.BackInStockEvent
import com.piashcse.event.LowStockEvent
import com.piashcse.event.OutboxAggregate
import com.piashcse.event.OutboxPublisher
import com.piashcse.utils.common.Money
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.javatime.datetime
import org.jetbrains.exposed.v1.jdbc.select
import java.math.BigDecimal

private fun variantCondition(variantId: String?) =
    if (variantId == null) {
        InventoryTable.variantId.isNull()
    } else {
        InventoryTable.variantId eq variantId.entityID(ProductVariantTable)
    }

/** All inventory rows (active warehouses) for a product in its shop, oldest warehouse first. */
fun ProductDAO.inventories(forUpdate: Boolean = false): List<InventoryDAO> {
    val productId = this.id
    val shopIdValue = this.shopId?.value ?: return emptyList()
    val activeWarehouses =
        WarehouseDAO
            .find {
                (WarehouseTable.shopId eq EntityID(shopIdValue, ShopTable)) and
                    (WarehouseTable.isActive eq true)
            }.orderBy(WarehouseTable.createdAt to SortOrder.ASC)
            .toList()
    if (activeWarehouses.isEmpty()) return emptyList()
    val warehouseRank = activeWarehouses.withIndex().associate { (index, warehouse) -> warehouse.id to index }
    val query =
        InventoryDAO.find {
            (InventoryTable.productId eq productId) and
                (InventoryTable.shopId eq EntityID(shopIdValue, ShopTable)) and
                (InventoryTable.warehouseId inList activeWarehouses.map { it.id })
        }
    return (if (forUpdate) query.forUpdate() else query)
        .toList()
        .sortedWith(
            compareBy<InventoryDAO>(
                { warehouseRank[it.warehouseId] ?: Int.MAX_VALUE },
                { it.createdAt },
            ),
        )
}

/** Inventory rows for a single variant across the product's active warehouses. */
fun ProductDAO.variantInventories(
    variantId: String,
    forUpdate: Boolean = false,
): List<InventoryDAO> = inventories(forUpdate = forUpdate).filter { it.variantId?.value == variantId }

/** Returns effective stock across all active warehouses (single source of truth). */
fun ProductDAO.effectiveStock(forUpdate: Boolean = false): Int =
    inventories(forUpdate = forUpdate).filter { it.variantId == null }.sumOf { it.stockQuantity }

/** Effective stock for a variant, or product-level stock when [variantId] is null. */
fun ProductDAO.effectiveStockFor(
    variantId: String?,
    forUpdate: Boolean = false,
): Int =
    if (variantId == null) {
        effectiveStock(forUpdate = forUpdate)
    } else {
        variantInventories(variantId, forUpdate = forUpdate).sumOf { it.stockQuantity }
    }

/** One warehouse-level stock movement produced by a decrement. */
data class StockAllocation(
    val warehouseId: String,
    val quantity: Int,
)

/**
 * Applies a stock level change to one inventory row: updates status and
 * lastRestocked, writes the immutable inventory movement ledger, and emits
 * low-stock / back-in-stock outbox events. Callers remain responsible for
 * refreshing the product's aggregate availability after batch mutations.
 */
fun InventoryDAO.applyStockChange(
    newStock: Int,
    reason: String,
    actorUserId: String? = null,
    referenceType: String? = null,
    referenceId: String? = null,
    note: String? = null,
): Int {
    if (newStock < 0) throw ValidationException(Message.Inventory.NEGATIVE_STOCK)
    val previousStock = stockQuantity
    val previousStatus = InventoryStatus.fromStockLevel(previousStock, minimumStockLevel)
    val delta = newStock - previousStock
    stockQuantity = newStock
    status = InventoryStatus.fromStockLevel(newStock, minimumStockLevel)
    if (newStock > previousStock) lastRestocked = currentUtc()

    if (delta != 0) {
        InventoryMovementDAO.new {
            this.productId = this@applyStockChange.productId
            this.variantId = this@applyStockChange.variantId
            this.shopId = this@applyStockChange.shopId
            this.warehouseId = this@applyStockChange.warehouseId
            this.delta = delta
            this.resultingStock = newStock
            this.reason = reason.take(50)
            this.referenceType = referenceType?.take(50)
            this.referenceId = referenceId?.take(100)
            this.actorUserId = actorUserId?.entityID(UserTable)
            this.note = note
        }
    }

    if (previousStock <= 0 && newStock > 0) {
        val warehouseActive = WarehouseDAO.findById(warehouseId.value)?.isActive == true
        if (warehouseActive) {
            OutboxPublisher.enqueueTx(
                OutboxAggregate.PRODUCT,
                productId.value,
                BackInStockEvent(productId.value, variantId?.value),
            )
        }
    }
    if (status.needsAttention && previousStatus != status) {
        OutboxPublisher.enqueueTx(
            OutboxAggregate.PRODUCT,
            productId.value,
            LowStockEvent(
                productId = productId.value,
                variantId = variantId?.value,
                shopId = shopId.value,
                stockQuantity = newStock,
            ),
        )
    }
    return delta
}

/** Decrements stock across active warehouses, oldest warehouse first, and throws if insufficient. */
fun ProductDAO.decrementStock(
    quantity: Int,
    reason: String = "STOCK_DECREMENT",
    actorUserId: String? = null,
    referenceType: String? = null,
    referenceId: String? = null,
): List<StockAllocation> = decrementStockFor(null, quantity, reason, actorUserId, referenceType, referenceId)

/** Decrements product-level stock at a specific warehouse (POS/BOPIS). */
fun ProductDAO.effectiveStockForAt(
    warehouseId: String,
    variantId: String?,
): Int =
    inventories()
        .filter { it.warehouseId.value == warehouseId && it.variantId?.value == variantId }
        .sumOf { it.stockQuantity }

fun ProductDAO.decrementStockAt(
    warehouseId: String,
    quantity: Int,
    reason: String = "STOCK_DECREMENT",
    actorUserId: String? = null,
    referenceType: String? = null,
    referenceId: String? = null,
): List<StockAllocation> = decrementStockAt(warehouseId, null, quantity, reason, actorUserId, referenceType, referenceId)

fun ProductDAO.decrementStockAt(
    warehouseId: String,
    variantId: String?,
    quantity: Int,
    reason: String = "STOCK_DECREMENT",
    actorUserId: String? = null,
    referenceType: String? = null,
    referenceId: String? = null,
): List<StockAllocation> =
    allocateStock(
        inventories(forUpdate = true).filter {
            it.warehouseId.value == warehouseId && it.variantId?.value == variantId
        },
        quantity,
        reason,
        actorUserId,
        referenceType,
        referenceId,
    )

fun ProductDAO.decrementStockFor(
    variantId: String?,
    quantity: Int,
    reason: String = "STOCK_DECREMENT",
    actorUserId: String? = null,
    referenceType: String? = null,
    referenceId: String? = null,
): List<StockAllocation> =
    allocateStock(
        inventories(forUpdate = true).filter { it.variantId?.value == variantId },
        quantity,
        reason,
        actorUserId,
        referenceType,
        referenceId,
    )

/** Shared allocation: validate, decrement oldest warehouse rows first, then sync statuses. */
private fun ProductDAO.allocateStock(
    rows: List<InventoryDAO>,
    quantity: Int,
    reason: String,
    actorUserId: String?,
    referenceType: String?,
    referenceId: String?,
): List<StockAllocation> {
    if (quantity <= 0) throw ValidationException(Message.Validation.notPositive("Quantity"))
    if (rows.isEmpty()) throw ValidationException(Message.Inventory.NOT_FOUND)
    val available = rows.sumOf { it.stockQuantity }
    if (available < quantity) {
        throw ValidationException(Message.Validation.insufficientStock(name, available))
    }
    val allocations = mutableListOf<StockAllocation>()
    var remaining = quantity
    rows.forEach { inv ->
        if (remaining <= 0) return@forEach
        val take = minOf(inv.stockQuantity, remaining)
        if (take > 0) {
            inv.applyStockChange(
                inv.stockQuantity - take,
                reason,
                actorUserId,
                referenceType,
                referenceId,
            )
            allocations += StockAllocation(inv.warehouseId.value, take)
            remaining -= take
        }
    }
    syncProductStatus(aggregateStock(inventories()))
    return allocations
}

private fun ProductDAO.aggregateStock(rows: List<InventoryDAO>): Int {
    val variantRows = rows.filter { it.variantId != null }
    return if (variantRows.isNotEmpty()) {
        variantRows.sumOf { it.stockQuantity }
    } else {
        rows.filter { it.variantId == null }.sumOf { it.stockQuantity }
    }
}

private fun ProductDAO.syncProductStatus(stock: Int) {
    if (deletedAt != null) return
    status = if (stock <= 0) ProductStatus.OUT_OF_STOCK else ProductStatus.ACTIVE
}

/** Re-derive product availability after an inventory write (restocks included). */
fun ProductDAO.refreshProductStatus() {
    syncProductStatus(aggregateStock(inventories()))
}

/** Restores stock to the oldest active (default) warehouse after cancellation. */
fun ProductDAO.restoreStock(
    quantity: Int,
    reason: String = "STOCK_RESTORE",
) = restoreStockFor(null, quantity, reason = reason)

/**
 * Restores stock to its original warehouse. When [warehouseId] is supplied the
 * row is resolved directly (including inactive warehouses) and the method never
 * falls back to a different warehouse. A null [warehouseId] is only retained
 * for legacy callers that did not record an allocation.
 */
fun ProductDAO.restoreStockFor(
    variantId: String?,
    quantity: Int,
    warehouseId: String? = null,
    reason: String = "STOCK_RESTORE",
    actorUserId: String? = null,
    referenceType: String? = null,
    referenceId: String? = null,
) {
    if (quantity <= 0) throw ValidationException(Message.Validation.notPositive("Quantity"))
    val shopIdValue = shopId?.value ?: throw ValidationException(Message.Inventory.NOT_FOUND)
    val shopEntityId = EntityID(shopIdValue, ShopTable)
    val inv =
        if (warehouseId != null) {
            InventoryDAO
                .find {
                    (InventoryTable.productId eq id) and
                        (InventoryTable.shopId eq shopEntityId) and
                        (InventoryTable.warehouseId eq warehouseId.entityID(WarehouseTable)) and
                        variantCondition(variantId)
                }.forUpdate()
                .firstOrNull()
                ?: throw ValidationException(Message.Inventory.NOT_FOUND)
        } else {
            val activeWarehouseIds =
                WarehouseDAO
                    .find {
                        (WarehouseTable.shopId eq shopEntityId) and (WarehouseTable.isActive eq true)
                    }.orderBy(WarehouseTable.createdAt to SortOrder.ASC)
                    .map { it.id }
            if (activeWarehouseIds.isEmpty()) throw ValidationException(Message.Inventory.NOT_FOUND)
            val warehouseRank = activeWarehouseIds.withIndex().associate { (index, id) -> id to index }
            InventoryDAO
                .find {
                    (InventoryTable.productId eq id) and
                        (InventoryTable.shopId eq shopEntityId) and
                        (InventoryTable.warehouseId inList activeWarehouseIds) and
                        variantCondition(variantId)
                }.forUpdate()
                .toList()
                .sortedWith(
                    compareBy<InventoryDAO>(
                        { warehouseRank[it.warehouseId] ?: Int.MAX_VALUE },
                        { it.createdAt },
                    ),
                ).firstOrNull()
                ?: throw ValidationException(Message.Inventory.NOT_FOUND)
        }
    val newStock =
        try {
            Math.addExact(inv.stockQuantity, quantity)
        } catch (_: ArithmeticException) {
            throw ValidationException("Stock quantity exceeds the supported range")
        }
    inv.applyStockChange(newStock, reason, actorUserId, referenceType, referenceId)
    syncProductStatus(aggregateStock(inventories()))
}

/** Calculates commission for an order subtotal. */
fun SellerDAO.calcCommission(orderSubTotal: BigDecimal): BigDecimal = Money.commission(orderSubTotal, commissionRate)

/** Records sales for a product and promotes it to best-seller once a threshold is crossed. */
fun ProductDAO.addSales(quantity: Int) {
    totalSales = totalSales + quantity
    if (totalSales >= AppConstants.Products.BEST_SELLER_THRESHOLD) {
        bestSeller = true
    }
}

/** Reverses recorded sales (e.g. on order cancellation) and demotes the product if it falls below the threshold. */
fun ProductDAO.removeSales(quantity: Int) {
    totalSales = (totalSales - quantity).coerceAtLeast(0)
    if (totalSales < AppConstants.Products.BEST_SELLER_THRESHOLD) {
        bestSeller = false
    }
}

object InventoryTable : BaseIdTable("inventory") {
    val productId = reference("product_id", ProductTable.id)
    val variantId = reference("variant_id", ProductVariantTable.id).nullable()
    val shopId = reference("shop_id", ShopTable.id) // Link inventory to specific shop
    val warehouseId = reference("warehouse_id", WarehouseTable.id).index()
    val stockQuantity = integer("stock_quantity").default(0)
    val reservedQuantity = integer("reserved_quantity").default(0) // Quantity reserved but not yet sold
    val minimumStockLevel = integer("minimum_stock_level").default(10) // When to trigger low stock alert
    val maximumStockLevel = integer("maximum_stock_level").default(1000) // Maximum stock level for the product
    val status = enumerationByName<InventoryStatus>("status", 50).default(InventoryStatus.IN_STOCK)
    val lastRestocked = datetime("last_restocked").nullable()
    // createdAt and updatedAt are inherited from BaseIdTable, so we don't need to redeclare them
}

class InventoryDAO(
    id: EntityID<String>,
) : BaseEntity(id, InventoryTable) {
    companion object : BaseEntityClass<InventoryDAO>(InventoryTable, InventoryDAO::class.java)

    var productId by InventoryTable.productId
    var variantId by InventoryTable.variantId
    var shopId by InventoryTable.shopId
    var warehouseId by InventoryTable.warehouseId
    var stockQuantity by InventoryTable.stockQuantity
    var reservedQuantity by InventoryTable.reservedQuantity
    var minimumStockLevel by InventoryTable.minimumStockLevel
    var maximumStockLevel by InventoryTable.maximumStockLevel
    var status by InventoryTable.status
    var lastRestocked by InventoryTable.lastRestocked
}

/** Immutable audit ledger of every warehouse-level stock mutation. */
object InventoryMovementTable : BaseIdTable("inventory_movement") {
    val productId = reference("product_id", ProductTable.id).index()
    val variantId = reference("variant_id", ProductVariantTable.id).nullable().index()
    val shopId = reference("shop_id", ShopTable.id).index()
    val warehouseId = reference("warehouse_id", WarehouseTable.id).index()
    val delta = integer("delta")
    val resultingStock = integer("resulting_stock")
    val reason = varchar("reason", 50)
    val referenceType = varchar("reference_type", 50).nullable()
    val referenceId = varchar("reference_id", 100).nullable()
    val actorUserId = reference("actor_user_id", UserTable.id).nullable()
    val note = text("note").nullable()

    init {
        index(customIndexName = "inventory_movement_product_idx", isUnique = false, productId, warehouseId)
        index(customIndexName = "inventory_movement_reference_idx", isUnique = false, referenceType, referenceId)
    }
}

class InventoryMovementDAO(
    id: EntityID<String>,
) : BaseEntity(id, InventoryMovementTable) {
    companion object : BaseEntityClass<InventoryMovementDAO>(InventoryMovementTable, InventoryMovementDAO::class.java)

    var productId by InventoryMovementTable.productId
    var variantId by InventoryMovementTable.variantId
    var shopId by InventoryMovementTable.shopId
    var warehouseId by InventoryMovementTable.warehouseId
    var delta by InventoryMovementTable.delta
    var resultingStock by InventoryMovementTable.resultingStock
    var reason by InventoryMovementTable.reason
    var referenceType by InventoryMovementTable.referenceType
    var referenceId by InventoryMovementTable.referenceId
    var actorUserId by InventoryMovementTable.actorUserId
    var note by InventoryMovementTable.note
}

/**
 * Aggregated availability for many products in a single query. Used by catalog
 * cards so stock badges never trigger an N+1 query per row.
 */
private fun activeWarehouseIds() = WarehouseTable.select(WarehouseTable.id).where { WarehouseTable.isActive eq true }

fun stockByProductIds(productIds: Collection<String>): Map<String, Int> {
    if (productIds.isEmpty()) return emptyMap()
    return InventoryDAO
        .find {
            (InventoryTable.productId inList productIds.distinct().map { it.entityID(ProductTable) }) and
                (InventoryTable.warehouseId inSubQuery activeWarehouseIds())
        }.groupBy { it.productId.value }
        .mapValues { (_, rows) -> rows.sumOf { it.stockQuantity } }
}

/** Aggregated availability per variant in a single query. */
fun stockByVariantIds(variantIds: Collection<String>): Map<String, Int> {
    if (variantIds.isEmpty()) return emptyMap()
    return InventoryDAO
        .find {
            (InventoryTable.variantId inList variantIds.distinct().map { it.entityID(ProductVariantTable) }) and
                (InventoryTable.warehouseId inSubQuery activeWarehouseIds())
        }.mapNotNull { row -> row.variantId?.value?.let { it to row.stockQuantity } }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, quantities) -> quantities.sum() }
}
