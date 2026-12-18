package com.piashcse.feature.seller

import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderItemDAO
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SellerPayoutDAO
import com.piashcse.database.entities.SellerTable
import com.piashcse.database.entities.ShopTable
import com.piashcse.utils.extension.entityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Seller dashboard totals use the same net revenue basis as [PayoutLedger]:
 * seller-funded discounts and inclusive tax are excluded; wallet credit/gift
 * cards are platform payment instruments.
 *
 * Totals are accrued on payment completion using the payout snapshot computed
 * by [CommissionService], and reversed from that stored snapshot so later rule
 * changes cannot rewrite history.
 */
object SellerTotals {
    /**
     * Accrues the completed-order payout snapshot. Called by [SellerLedger.completeOrder]
     * only when the payout row is first created.
     */
    fun accrueFromPayoutTx(
        seller: SellerDAO,
        payout: SellerPayoutDAO,
    ) {
        seller.totalSales = scaleMoney(seller.totalSales.add(payout.subTotal))
        seller.totalCommission = scaleMoney(seller.totalCommission.add(payout.commissionAmount))
    }

    /**
     * Direct accrual helper. Order placement no longer calls this: accrual
     * happens on payment completion so unpaid/canceled orders never inflate
     * seller totals.
     */
    fun applyOrderTx(
        order: OrderDAO,
        items: List<OrderItemDAO>? = null,
    ) {
        val seller =
            SellerDAO.find { SellerTable.shopId eq order.shopId }.firstOrNull()
                ?: return
        val lines = items ?: OrderItemDAO.itemsForOrder(order.id)
        val netSales = netSales(order, lines)
        val commission = CommissionService().breakdownForOrderTx(order, seller).total
        seller.totalSales = scaleMoney(seller.totalSales.add(netSales))
        seller.totalCommission = scaleMoney(seller.totalCommission.add(commission))
    }

    /** Batch variant retained for callers that explicitly want to accrue a batch. */
    fun applyOrdersTx(
        orders: List<OrderDAO>,
        itemsByOrder: Map<String, List<OrderItemDAO>>,
    ) {
        val shopIds = orders.mapNotNull { it.shopId?.value }.distinct()
        if (shopIds.isEmpty()) return
        val sellersByShop =
            SellerDAO
                .find {
                    SellerTable.shopId inList shopIds.map { it.entityID(ShopTable) }
                }.associateBy { it.shopId?.value }
        orders.forEach { order ->
            val seller = sellersByShop[order.shopId?.value] ?: return@forEach
            val lines = itemsByOrder[order.id.value].orEmpty()
            val netSales = netSales(order, lines)
            val commission = CommissionService().breakdownForOrderTx(order, seller).total
            seller.totalSales = scaleMoney(seller.totalSales.add(netSales))
            seller.totalCommission = scaleMoney(seller.totalCommission.add(commission))
        }
    }

    internal fun sellerFundedDiscount(order: OrderDAO): BigDecimal =
        order.discountAmount
            .subtract(order.walletDiscount)
            .subtract(order.giftCardDiscount)
            .max(BigDecimal.ZERO)

    fun netSales(
        order: OrderDAO,
        items: List<OrderItemDAO>,
    ): BigDecimal {
        val inclusiveTax =
            items.fold(BigDecimal.ZERO) { acc, item ->
                if (item.taxInclusive) acc.add(item.taxAmount) else acc
            }
        return order.subTotal
            .subtract(sellerFundedDiscount(order))
            .subtract(inclusiveTax)
            .max(BigDecimal.ZERO)
    }

    /**
     * Reverses the stored payout snapshot (cancellation/full refund). Orders
     * without a payout row (never completed) never contributed to totals, so
     * cancellation is a no-op for them.
     */
    fun reverseOrderTx(
        order: OrderDAO,
        items: List<OrderItemDAO>? = null,
    ) {
        val payout = PayoutLedger.findByOrderTx(order) ?: return
        val sales = payout.subTotal
        val commission = payout.commissionAmount
        val seller = SellerDAO.findById(payout.sellerId.value) ?: return
        payout.payoutRequestId?.let { PayoutLedger.detachFromRequestTx(payout) }
        PayoutLedger.voidForCanceledOrderTx(order)
        seller.totalSales = seller.totalSales.subtract(sales).max(BigDecimal.ZERO)
        seller.totalCommission = seller.totalCommission.subtract(commission).max(BigDecimal.ZERO)
    }

    /** Reverses an already-computed partial refund share (line-level refunds). */
    fun reversePartialTx(
        seller: SellerDAO,
        salesAmount: BigDecimal,
        commissionAmount: BigDecimal,
    ) {
        seller.totalSales = seller.totalSales.subtract(salesAmount).max(BigDecimal.ZERO)
        seller.totalCommission = seller.totalCommission.subtract(commissionAmount).max(BigDecimal.ZERO)
    }

    private fun scaleMoney(value: BigDecimal): BigDecimal = value.setScale(2, RoundingMode.HALF_UP)
}
