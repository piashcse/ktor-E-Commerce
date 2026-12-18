package com.piashcse.feature.dashboard

import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.RefundStatus
import com.piashcse.database.entities.InventoryDAO
import com.piashcse.database.entities.InventoryTable
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderItemTable
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.RefundRequestTable
import com.piashcse.model.response.TopProductResponse
import com.piashcse.utils.common.Money
import com.piashcse.utils.extension.entityID
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.select
import java.math.BigDecimal
import java.time.LocalDateTime

/** Shared product and order revenue/refund aggregation for platform and seller dashboards. */
internal object DashboardRevenue {
    data class OrderRevenueLine(
        val orderId: String,
        val createdAt: LocalDateTime,
        val grossUsd: BigDecimal,
        val netUsd: BigDecimal,
    )

    /**
     * Canonical net revenue basis: paid, non-canceled orders converted with the
     * stored order FX rate, minus partial refunds that still belong to COMPLETED
     * orders. Fully refunded orders are excluded once (paymentStatus REFUNDED),
     * so refunds are never double-subtracted.
     */
    fun orderRevenueLinesTx(
        shopIds: List<EntityID<String>>? = null,
        from: LocalDateTime? = null,
        to: LocalDateTime? = null,
    ): List<OrderRevenueLine> {
        var condition: Op<Boolean> =
            (OrderTable.status neq OrderStatus.CANCELED) and
                (OrderTable.paymentStatus eq PaymentStatus.COMPLETED)
        if (shopIds != null) {
            if (shopIds.isEmpty()) return emptyList()
            condition = condition and (OrderTable.shopId inList shopIds)
        }
        if (from != null) condition = condition and (OrderTable.createdAt greaterEq from)
        if (to != null) condition = condition and (OrderTable.createdAt lessEq to)
        val orders = OrderDAO.find { condition }.toList()
        if (orders.isEmpty()) return emptyList()
        val refundsByOrder = partialRefundsByOrderTx(orders.map { it.id.value })
        return orders.map { order ->
            val gross = Money.toUsd(order.total, order.fxRate)
            val refundCurrency = refundsByOrder[order.id.value] ?: BigDecimal.ZERO
            val refundUsd = Money.toUsd(refundCurrency, order.fxRate)
            OrderRevenueLine(
                orderId = order.id.value,
                createdAt = order.createdAt,
                grossUsd = gross,
                netUsd = gross.subtract(refundUsd).max(BigDecimal.ZERO),
            )
        }
    }

    /** Builds top-product rows with scoped net revenue and aggregated stock. */
    fun topProductResponses(
        products: List<ProductDAO>,
        shopIds: List<EntityID<String>>? = null,
    ): List<TopProductResponse> {
        if (products.isEmpty()) return emptyList()
        val productIds = products.map { it.id }
        val revenue = productRevenueByProduct(productIds, shopIds)
        val inventoryMap =
            InventoryDAO
                .find { InventoryTable.productId inList productIds }
                .groupBy { it.productId.value }
                .mapValues { (_, rows) -> rows.sumOf { it.stockQuantity } }
        return products.map { product ->
            TopProductResponse(
                product.id.value,
                product.name,
                product.sku,
                product.totalSales,
                Money.str(revenue[product.id.value] ?: BigDecimal.ZERO),
                inventoryMap[product.id.value] ?: 0,
                Money.str(product.rating),
                product.status.name.lowercase(),
            )
        }
    }

    /** Partial customer refunds (item + shipping + tax) in order currency per order. */
    fun partialRefundsByOrderTx(orderIds: List<String>): Map<String, BigDecimal> {
        if (orderIds.isEmpty()) return emptyMap()
        val condition: Op<Boolean> = RefundRequestTable.status eq RefundStatus.REFUNDED
        val chunks = orderIds.distinct().chunked(500)
        val totals = mutableMapOf<String, BigDecimal>()
        chunks.forEach { chunk ->
            val chunkCondition =
                condition and (RefundRequestTable.orderId inList chunk.map { it.entityID(OrderTable) })
            RefundRequestTable
                .select(
                    RefundRequestTable.orderId,
                    RefundRequestTable.refundAmount,
                    RefundRequestTable.shippingRefund,
                    RefundRequestTable.taxRefund,
                ).where { chunkCondition }
                .forEach { row ->
                    val orderId = row[RefundRequestTable.orderId].value
                    val amount =
                        (row[RefundRequestTable.refundAmount] ?: BigDecimal.ZERO)
                            .add(row[RefundRequestTable.shippingRefund])
                            .add(row[RefundRequestTable.taxRefund])
                    totals[orderId] = (totals[orderId] ?: BigDecimal.ZERO).add(amount)
                }
        }
        return totals
    }

    fun productRevenueByProduct(
        productIds: List<EntityID<String>>,
        shopIds: List<EntityID<String>>? = null,
    ): Map<String, BigDecimal> {
        if (productIds.isEmpty()) return emptyMap()
        var condition: Op<Boolean> =
            (OrderItemTable.productId inList productIds) and
                (OrderTable.status neq OrderStatus.CANCELED) and
                (OrderTable.paymentStatus eq PaymentStatus.COMPLETED)
        if (shopIds != null) {
            condition = condition and (OrderTable.shopId inList shopIds)
        }
        val refunds = refundedByProduct(productIds, shopIds)
        return (OrderItemTable innerJoin OrderTable)
            .select(
                OrderItemTable.productId,
                OrderItemTable.total,
                OrderItemTable.discountAmount,
                OrderTable.fxRate,
            ).where { condition }
            .toList()
            .groupBy { it[OrderItemTable.productId].value }
            .mapValues { (productId, rows) ->
                val gross =
                    rows.fold(BigDecimal.ZERO) { acc, row ->
                        val net = row[OrderItemTable.total].subtract(row[OrderItemTable.discountAmount])
                        acc.add(Money.toUsd(net.max(BigDecimal.ZERO), row[OrderTable.fxRate]))
                    }
                gross.subtract(refunds[productId] ?: BigDecimal.ZERO).max(BigDecimal.ZERO)
            }
    }

    /** Customer refunds (item amount only) per product, converted to USD. */
    fun refundedByProduct(
        productIds: List<EntityID<String>>,
        shopIds: List<EntityID<String>>? = null,
    ): Map<String, BigDecimal> {
        if (productIds.isEmpty()) return emptyMap()
        // Only partial refunds remain on COMPLETED orders: fully refunded orders
        // are already excluded from gross product revenue.
        var condition: Op<Boolean> =
            (OrderItemTable.productId inList productIds) and
                (RefundRequestTable.status eq RefundStatus.REFUNDED) and
                (OrderTable.status neq OrderStatus.CANCELED) and
                (OrderTable.paymentStatus eq PaymentStatus.COMPLETED)
        if (shopIds != null) {
            condition = condition and (OrderTable.shopId inList shopIds)
        }
        return RefundRequestTable
            .join(OrderItemTable, JoinType.INNER, RefundRequestTable.orderItemId, OrderItemTable.id)
            .join(OrderTable, JoinType.INNER, RefundRequestTable.orderId, OrderTable.id)
            .select(OrderItemTable.productId, RefundRequestTable.refundAmount, OrderTable.fxRate)
            .where { condition }
            .toList()
            .groupBy { it[OrderItemTable.productId].value }
            .mapValues { (_, rows) ->
                rows.fold(BigDecimal.ZERO) { acc, row ->
                    val amount = row[RefundRequestTable.refundAmount] ?: BigDecimal.ZERO
                    acc.add(Money.toUsd(amount.max(BigDecimal.ZERO), row[OrderTable.fxRate]))
                }
            }
    }
}
