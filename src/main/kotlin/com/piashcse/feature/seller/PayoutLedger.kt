package com.piashcse.feature.seller

import com.piashcse.constants.PayoutStatus
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderItemDAO
import com.piashcse.database.entities.PayoutRequestDAO
import com.piashcse.database.entities.SellerBalanceAdjustmentDAO
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SellerLedgerEntryDAO
import com.piashcse.database.entities.SellerPayoutDAO
import com.piashcse.database.entities.SellerPayoutLineDAO
import com.piashcse.database.entities.SellerPayoutLineTable
import com.piashcse.database.entities.SellerPayoutTable
import com.piashcse.database.entities.SellerTable
import com.piashcse.database.entities.ShopTable
import com.piashcse.utils.common.Money
import com.piashcse.utils.extension.entityID
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.neq
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.ConcurrentHashMap

/**
 * Seller payout ledger, commission snapshots, refund/cancel reconciliation and
 * double-entry seller ledger entries.
 *
 * [createForOrderTx] runs inside payment completion. Refund/cancel callers use
 * [applyRefundTx] and [voidForCanceledOrderTx]; both are idempotent-safe and
 * keep request totals, debt and payout row state consistent.
 */
object PayoutLedger {
    data class PayoutRefundResult(
        val sellerRefundAmount: BigDecimal,
        val commissionReversed: BigDecimal,
        val netRefund: BigDecimal,
    )

    private data class MemoryLine(
        var quantity: Int,
        var commissionRate: BigDecimal,
        var commissionAmount: BigDecimal,
        var reversedQuantity: Int = 0,
        var reversedCommissionAmount: BigDecimal = BigDecimal.ZERO,
    )

    private val memoryLines = ConcurrentHashMap<String, ConcurrentHashMap<String, MemoryLine>>()

    /** Returns the created row, or null when the order has no seller or already has a payout. */
    fun createForOrderTx(order: OrderDAO): SellerPayoutDAO? {
        val shopId = order.shopId?.value ?: return null
        val seller =
            SellerDAO.find { SellerTable.shopId eq shopId.entityID(ShopTable) }.firstOrNull()
                ?: return null
        val exists =
            SellerPayoutDAO.find {
                (SellerPayoutTable.sellerId eq seller.id) and
                    (SellerPayoutTable.orderId eq order.id)
            }.firstOrNull() != null
        if (exists) return null

        val items = OrderItemDAO.itemsForOrder(order.id)
        // Seller is paid on the net product amount after seller-funded discounts
        // only. Wallet points/credit and gift cards are platform payment
        // instruments; they must not reduce seller pay.
        val breakdown = CommissionService().breakdownForOrderTx(order, seller)
        val netSubTotal = SellerTotals.netSales(order, items)
        val commission = breakdown.total
        val effectiveRate =
            if (netSubTotal > BigDecimal.ZERO) {
                commission
                    .multiply(BigDecimal(100))
                    .divide(netSubTotal, 2, RoundingMode.HALF_UP)
            } else {
                BigDecimal.ZERO.setScale(2)
            }
        val payout =
            SellerPayoutDAO.new {
                this.sellerId = seller.id
                this.orderId = order.id
                subTotal = netSubTotal
                commissionAmount = commission
                commissionRate = effectiveRate
                payoutAmount = netSubTotal.subtract(commission).max(BigDecimal.ZERO)
                currency = order.currency
                status = PayoutStatus.PENDING.name
            }
        payout.flush()
        persistSnapshotsTx(payout, breakdown)
        recordSaleEntriesTx(seller.id, order, payout)
        return payout
    }

    fun findByOrderTx(order: OrderDAO): SellerPayoutDAO? = SellerPayoutDAO.find { SellerPayoutTable.orderId eq order.id }.firstOrNull()

    private fun persistSnapshotsTx(
        payout: SellerPayoutDAO,
        breakdown: OrderCommissionBreakdown,
    ) {
        val payoutId = payout.id.value
        val memory = ConcurrentHashMap<String, MemoryLine>()
        breakdown.lines.forEach { line ->
            memory[line.orderItemId] =
                MemoryLine(
                    quantity = line.quantity,
                    commissionRate = line.rate,
                    commissionAmount = line.commissionAmount,
                )
        }
        memoryLines[payoutId] = memory
        if (!SellerSchemaSupport.tableExists("seller_payout_line")) return
        breakdown.lines.forEach { line ->
            SellerPayoutLineDAO.new {
                this.payoutId = payout.id
                this.orderItemId = line.orderItemId.entityID(com.piashcse.database.entities.OrderItemTable)
                this.productId = line.productId.entityID(com.piashcse.database.entities.ProductTable)
                this.quantity = line.quantity
                netAmount = line.netAmount
                commissionRate = line.rate
                commissionAmount = line.commissionAmount
            }
        }
    }

    /**
     * Reverses one order-line refund against the payout row using the stored
     * commission snapshot. Caller still calls [SellerLedger.reversePartial] with
     * the returned sales/commission amounts exactly once.
     */
    fun applyRefundTx(
        order: OrderDAO,
        orderItem: OrderItemDAO,
        refundQuantity: Int,
    ): PayoutRefundResult? {
        if (refundQuantity <= 0 || orderItem.quantity <= 0) return null
        val seller =
            SellerDAO.find { SellerTable.shopId eq order.shopId }.firstOrNull()
                ?: return null
        val payout =
            SellerPayoutDAO.find { SellerPayoutTable.orderId eq order.id }
                .forUpdate()
                .firstOrNull()
                ?: return null
        val inclusiveTaxShare =
            if (orderItem.taxInclusive) {
                orderItem.taxAmount
                    .multiply(BigDecimal(refundQuantity))
                    .divide(BigDecimal(orderItem.quantity), 2, RoundingMode.HALF_UP)
            } else {
                BigDecimal.ZERO.setScale(2)
            }
        val sellerRefundAmount =
            orderItem.total
                .subtract(orderItem.discountAmount)
                .subtract(inclusiveTaxShare)
                .multiply(BigDecimal(refundQuantity))
                .divide(BigDecimal(orderItem.quantity), 2, RoundingMode.HALF_UP)
                .max(BigDecimal.ZERO)
        val commissionReversed = commissionReversalTx(order, orderItem, payout, refundQuantity, sellerRefundAmount)
        val netRefund = sellerRefundAmount.subtract(commissionReversed).max(BigDecimal.ZERO)

        if (payout.status == PayoutStatus.PAID.name) {
            SellerBalanceAdjustmentDAO.new {
                this.sellerId = seller.id
                this.orderId = order.id
                amount = netRefund.negate()
                currency = payout.currency
                reason = "refund:${order.id.value}"
            }
        } else if (payout.status != PayoutStatus.REFUNDED.name) {
            payout.payoutAmount = payout.payoutAmount.subtract(netRefund).max(BigDecimal.ZERO)
            payout.commissionAmount = payout.commissionAmount.subtract(commissionReversed).max(BigDecimal.ZERO)
            payout.subTotal = payout.subTotal.subtract(sellerRefundAmount).max(BigDecimal.ZERO)
            if (payout.payoutAmount <= BigDecimal.ZERO) {
                payout.payoutAmount = BigDecimal.ZERO.setScale(2)
                payout.status = PayoutStatus.REFUNDED.name
                detachFromRequestTx(payout)
            } else if (payout.payoutRequestId != null) {
                syncRequestTotalTx(payout)
            }
        }
        recordRefundEntriesTx(seller.id.value, order, payout, sellerRefundAmount, commissionReversed, netRefund)
        return PayoutRefundResult(sellerRefundAmount, commissionReversed, netRefund)
    }

    private fun commissionReversalTx(
        order: OrderDAO,
        orderItem: OrderItemDAO,
        payout: SellerPayoutDAO,
        refundQuantity: Int,
        sellerRefundAmount: BigDecimal,
    ): BigDecimal {
        val payoutId = payout.id.value
        val orderItemId = orderItem.id.value
        val dbLine =
            if (SellerSchemaSupport.tableExists("seller_payout_line")) {
                SellerPayoutLineDAO.find {
                    (SellerPayoutLineTable.payoutId eq payout.id) and
                        (SellerPayoutLineTable.orderItemId eq orderItem.id)
                }.firstOrNull()
            } else {
                null
            }
        val memoryLine = memoryLines[payoutId]?.get(orderItemId)
        if (dbLine != null) {
            val newQty = (dbLine.reversedQuantity + refundQuantity).coerceAtMost(dbLine.quantity)
            val newReversedCommission =
                if (dbLine.quantity > 0) {
                    Money.scale2(
                        dbLine.commissionAmount
                            .multiply(BigDecimal(newQty))
                            .divide(BigDecimal(dbLine.quantity), 6, RoundingMode.HALF_UP),
                    )
                } else {
                    BigDecimal.ZERO.setScale(2)
                }
            val delta = newReversedCommission.subtract(dbLine.reversedCommissionAmount).max(BigDecimal.ZERO)
            dbLine.reversedQuantity = newQty
            dbLine.reversedCommissionAmount = dbLine.reversedCommissionAmount.add(delta)
            memoryLine?.let {
                it.reversedQuantity = newQty
                it.reversedCommissionAmount = dbLine.reversedCommissionAmount
            }
            return delta
        }
        if (memoryLine != null) {
            val newQty = (memoryLine.reversedQuantity + refundQuantity).coerceAtMost(memoryLine.quantity)
            val newReversedCommission =
                if (memoryLine.quantity > 0) {
                    Money.scale2(
                        memoryLine.commissionAmount
                            .multiply(BigDecimal(newQty))
                            .divide(BigDecimal(memoryLine.quantity), 6, RoundingMode.HALF_UP),
                    )
                } else {
                    BigDecimal.ZERO.setScale(2)
                }
            val delta = newReversedCommission.subtract(memoryLine.reversedCommissionAmount).max(BigDecimal.ZERO)
            memoryLine.reversedQuantity = newQty
            memoryLine.reversedCommissionAmount = memoryLine.reversedCommissionAmount.add(delta)
            return delta
        }
        // Legacy rows created before per-line snapshots: fall back to the stored
        // order-level rate, never the current commission rules.
        val categoryId =
            com.piashcse.database.entities.ProductDAO.findById(orderItem.productId.value)?.categoryId?.value
        val fallbackRate =
            payout.commissionRate
                ?: SellerDAO.findById(payout.sellerId.value)?.let { CommissionService().resolveRateTx(it, categoryId) }
                ?: BigDecimal.ZERO
        return Money.commission(sellerRefundAmount, fallbackRate)
    }

    /**
     * Zeroes a canceled order's payout row and releases it from any open
     * request so a refunded/canceled row can never be settled.
     */
    fun voidForCanceledOrderTx(order: OrderDAO): SellerPayoutDAO? {
        val payout =
            SellerPayoutDAO.find { SellerPayoutTable.orderId eq order.id }
                .forUpdate()
                .firstOrNull() ?: return null
        if (payout.status == PayoutStatus.PAID.name) {
            SellerBalanceAdjustmentDAO.new {
                this.sellerId = payout.sellerId
                this.orderId = order.id
                amount = payout.payoutAmount.negate()
                currency = payout.currency
                reason = "cancel:${order.id.value}"
            }
        }
        if (payout.status != PayoutStatus.REFUNDED.name) {
            payout.status = PayoutStatus.REFUNDED.name
        }
        payout.payoutAmount = BigDecimal.ZERO.setScale(2)
        payout.rejectionReason = "Order canceled"
        detachFromRequestTx(payout)
        return payout
    }

    /** Releases a row from its payout request and restores the request's amount invariant. */
    fun detachFromRequestTx(payout: SellerPayoutDAO) {
        val requestId = payout.payoutRequestId ?: return
        payout.payoutRequestId = null
        payout.requestedAt = null
        payout.approvedAt = null
        payout.rejectedAt = null
        val request = PayoutRequestDAO.findById(requestId.value) ?: return
        val remaining =
            SellerPayoutDAO.find {
                (SellerPayoutTable.payoutRequestId eq requestId) and
                    (SellerPayoutTable.id neq payout.id) and
                    (SellerPayoutTable.status neq PayoutStatus.REFUNDED.name)
            }.toList()
        val remainingSum =
            remaining.fold(BigDecimal.ZERO) { acc, row -> acc.add(row.payoutAmount) }.max(BigDecimal.ZERO)
        request.amount = Money.scale2(remainingSum)
        if (remainingSum <= BigDecimal.ZERO &&
            request.status in listOf(PayoutStatus.REQUESTED.name, PayoutStatus.APPROVED.name)
        ) {
            request.status = PayoutStatus.REJECTED.name
            request.rejectionReason = request.rejectionReason?.takeIf { it.isNotBlank() } ?: "No payable rows remaining"
        }
    }

    /** Keeps an open request's total equal to its attached non-refunded rows. */
    fun syncRequestTotalTx(payout: SellerPayoutDAO) {
        val requestId = payout.payoutRequestId ?: return
        val request = PayoutRequestDAO.findById(requestId.value) ?: return
        val rows =
            SellerPayoutDAO.find {
                (SellerPayoutTable.payoutRequestId eq requestId) and
                    (SellerPayoutTable.status neq PayoutStatus.REFUNDED.name)
            }.toList()
        val sum = rows.fold(BigDecimal.ZERO) { acc, row -> acc.add(row.payoutAmount) }.max(BigDecimal.ZERO)
        request.amount = Money.scale2(sum)
        if (sum <= BigDecimal.ZERO && request.status in listOf(PayoutStatus.REQUESTED.name, PayoutStatus.APPROVED.name)) {
            request.status = PayoutStatus.REJECTED.name
            request.rejectionReason = request.rejectionReason?.takeIf { it.isNotBlank() } ?: "No payable rows remaining"
        }
    }

    fun recordPayoutPaidTx(payout: SellerPayoutDAO) {
        val amount = payout.payoutAmount
        if (amount <= BigDecimal.ZERO) return
        recordEntriesTx(
            sellerId = payout.sellerId.value,
            orderId = payout.orderId.value,
            payoutId = payout.id.value,
            currency = payout.currency,
            entryType = "PAYOUT_PAID",
            reference = payout.payoutRequestId?.value,
            entries =
                listOf(
                    Triple("SELLER_PAYABLE", "DEBIT", amount),
                    Triple("PAYOUT_CLEARING", "CREDIT", amount),
                ),
        )
    }

    private fun recordSaleEntriesTx(
        sellerId: org.jetbrains.exposed.v1.core.dao.id.EntityID<String>,
        order: OrderDAO,
        payout: SellerPayoutDAO,
    ) {
        val subTotal = payout.subTotal
        val commission = payout.commissionAmount
        val net = payout.payoutAmount
        recordEntriesTx(
            sellerId = sellerId.value,
            orderId = order.id.value,
            payoutId = payout.id.value,
            currency = payout.currency,
            entryType = "ORDER_SALE",
            reference = order.orderNumber,
            entries =
                listOf(
                    Triple("PLATFORM_CLEARING", "DEBIT", subTotal),
                    Triple("SELLER_PAYABLE", "CREDIT", net),
                    Triple("COMMISSION_REVENUE", "CREDIT", commission),
                ),
        )
    }

    private fun recordRefundEntriesTx(
        sellerId: String,
        order: OrderDAO,
        payout: SellerPayoutDAO,
        salesAmount: BigDecimal,
        commissionReversed: BigDecimal,
        netRefund: BigDecimal,
    ) {
        recordEntriesTx(
            sellerId = sellerId,
            orderId = order.id.value,
            payoutId = payout.id.value,
            currency = payout.currency,
            entryType = if (payout.status == PayoutStatus.PAID.name) "REFUND_DEBT" else "ORDER_REFUND",
            reference = order.orderNumber,
            entries =
                listOf(
                    Triple("COMMISSION_REVENUE", "DEBIT", commissionReversed),
                    Triple("SELLER_PAYABLE", "DEBIT", netRefund),
                    Triple("PLATFORM_CLEARING", "CREDIT", salesAmount),
                ),
        )
    }

    private fun recordEntriesTx(
        sellerId: String,
        orderId: String?,
        payoutId: String?,
        currency: String,
        entryType: String,
        reference: String?,
        entries: List<Triple<String, String, BigDecimal>>,
    ) {
        if (!SellerSchemaSupport.tableExists("seller_ledger_entry")) return
        entries.filter { it.third > BigDecimal.ZERO }.forEach { (account, direction, amount) ->
            SellerLedgerEntryDAO.new {
                this.sellerId = sellerId.entityID(SellerTable)
                this.orderId = orderId?.entityID(com.piashcse.database.entities.OrderTable)
                this.payoutId = payoutId?.entityID(SellerPayoutTable)
                this.account = account
                this.direction = direction
                this.amount = Money.scale2(amount)
                this.currency = currency
                this.entryType = entryType
                this.reference = reference
            }
        }
    }
}
