package com.piashcse.feature.seller

import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderItemDAO
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SellerPayoutDAO
import java.math.BigDecimal

/**
 * Single entry point for seller ledger mutations: sale totals, reversals,
 * partial-refund clawbacks and payout capture.
 */
object SellerLedger {
    /**
     * Legacy placement hook. Intentionally a no-op: seller totals accrue on
     * payment completion via [completeOrder] so unpaid/canceled orders never
     * count and commission uses the actual rules at completion time.
     */
    @Suppress("UNUSED_PARAMETER")
    fun applyOrder(order: OrderDAO) = Unit

    /**
     * Legacy batch placement hook. See [applyOrder].
     */
    @Suppress("UNUSED_PARAMETER")
    fun applyOrders(
        orders: List<OrderDAO>,
        itemsByOrder: Map<String, List<OrderItemDAO>>,
    ) = Unit

    /**
     * Payment-completion entry point: creates the idempotent payout/snapshot
     * row and accrues seller totals from that snapshot.
     */
    fun completeOrder(order: OrderDAO): SellerPayoutDAO? {
        val payout = PayoutLedger.createForOrderTx(order) ?: return null
        val seller = SellerDAO.findById(payout.sellerId.value) ?: return payout
        SellerTotals.accrueFromPayoutTx(seller, payout)
        return payout
    }

    fun reverseOrder(order: OrderDAO) = SellerTotals.reverseOrderTx(order)

    fun reversePartial(
        seller: SellerDAO,
        salesAmount: BigDecimal,
        commissionAmount: BigDecimal,
    ) = SellerTotals.reversePartialTx(seller, salesAmount, commissionAmount)

    fun createPayout(order: OrderDAO) = PayoutLedger.createForOrderTx(order)

    /** Refund helper for RefundEffects: applies snapshot reversal to payout/debt/request. */
    fun applyRefund(
        order: OrderDAO,
        orderItem: OrderItemDAO,
        quantity: Int,
    ): PayoutLedger.PayoutRefundResult? = PayoutLedger.applyRefundTx(order, orderItem, quantity)
}
