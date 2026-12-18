package com.piashcse.feature.refund_request

import com.piashcse.constants.PaymentMethod
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.PayoutStatus
import com.piashcse.constants.RefundStatus
import com.piashcse.database.entities.*
import com.piashcse.feature.loyalty.LoyaltyService
import com.piashcse.feature.order.OrderCancellation
import com.piashcse.feature.promotion.PromotionService
import com.piashcse.feature.seller.SellerLedger
import com.piashcse.service.AppMetrics
import com.piashcse.service.DigitalDeliveryService
import com.piashcse.utils.common.Money
import com.piashcse.utils.extension.*
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import java.math.BigDecimal
import java.math.RoundingMode

/** Stock, seller, payout and instrument side effects of a completed refund. */
internal object RefundEffects {
    fun applyRefunded(
        refund: RefundRequestDAO,
        order: OrderDAO,
        orderItem: OrderItemDAO,
        maxRefundAmount: BigDecimal,
    ) {
        AppMetrics.refundsCompleted.increment()
        if (refund.refundMethod == null) {
            throw ValidationException("Refund method is required when marking a refund as REFUNDED")
        }
        val amount = refund.refundAmount ?: maxRefundAmount
        refund.refundAmount = amount
        restoreRefundEffects(
            refund.id.value,
            order,
            orderItem,
            amount,
            refund.quantity,
            refund.shippingRefund,
            refund.taxRefund,
        )

        // Full refund is decided by quantities, not a cash sum. Wallet/gift
        // payments make the cash total smaller than order.total even when every
        // unit has been returned.
        val refundedByItem =
            RefundRequestDAO.find {
                (RefundRequestTable.orderId eq order.id) and
                    (RefundRequestTable.status eq RefundStatus.REFUNDED)
            }.groupBy { it.orderItemId.value }
                .mapValues { (_, rows) -> rows.sumOf { it.quantity } }
        val fullyRefunded =
            OrderItemDAO.itemsForOrder(order.id).all { item ->
                (refundedByItem[item.id.value] ?: 0) >= item.quantity
            }
        if (!fullyRefunded && order.subTotal > BigDecimal.ZERO && orderItem.quantity > 0) {
            val valueRatio =
                orderItem.total.divide(order.subTotal, 8, RoundingMode.HALF_UP)
            val qtyRatio =
                BigDecimal(refund.quantity)
                    .divide(BigDecimal(orderItem.quantity), 8, RoundingMode.HALF_UP)
            val fx = order.fxRate.takeIf { it > BigDecimal.ZERO } ?: BigDecimal.ONE
            val walletUsd =
                order.walletDiscount
                    .multiply(valueRatio)
                    .multiply(qtyRatio)
                    .divide(fx, 2, RoundingMode.HALF_UP)
            val giftUsd =
                order.giftCardDiscount
                    .multiply(valueRatio)
                    .multiply(qtyRatio)
                    .divide(fx, 2, RoundingMode.HALF_UP)
            LoyaltyService().restorePartialInstrumentsTx(
                order.userId.value,
                order.id.value,
                walletUsd,
                giftUsd,
                refund.id.value,
            )
        }
        if (order.paymentStatus == PaymentStatus.COMPLETED && fullyRefunded) {
            reverseOrderPaymentEffects(order)
        }
    }

    /**
     * Applies the financial/stock effects of a lost chargeback. Partial chargebacks
     * reverse the seller's share (and paid-payout debt) pro-rata; a full chargeback
     * additionally applies the same order-level refund effects as a full refund.
     */
    fun applyChargebackLoss(
        order: OrderDAO,
        payment: PaymentDAO,
        chargebackAmount: BigDecimal,
        chargebackId: String,
    ) {
        val amount = Money.scale2(chargebackAmount)
        val full = payment.amount > BigDecimal.ZERO && amount >= payment.amount
        val ratio =
            if (payment.amount > BigDecimal.ZERO) {
                amount.divide(payment.amount, 8, RoundingMode.HALF_UP)
                    .min(BigDecimal.ONE)
                    .max(BigDecimal.ZERO)
            } else {
                BigDecimal.ONE
            }
        reverseSellerForChargeback(order, ratio, chargebackId)
        recordRefundLedgerEntry(
            transactionId = "chargeback:$chargebackId",
            order = order,
            amount = amount,
            providerStatus = "chargeback-lost",
        )
        if (!full) return

        val alreadyRefundedByItem =
            RefundRequestDAO.find {
                (RefundRequestTable.orderId eq order.id) and
                    (RefundRequestTable.status eq RefundStatus.REFUNDED)
            }.groupBy { it.orderItemId.value }
                .mapValues { (_, rows) -> rows.sumOf { it.quantity } }
        OrderItemDAO.itemsForOrder(order.id).forEach { item ->
            val remaining = (item.quantity - (alreadyRefundedByItem[item.id.value] ?: 0)).coerceAtLeast(0)
            if (remaining > 0) {
                restoreOrderItemStockAndSales(order, item, remaining)
            }
        }
        if (order.paymentStatus != PaymentStatus.REFUNDED) {
            reverseOrderPaymentEffects(order)
        }
    }

    private fun reverseOrderPaymentEffects(order: OrderDAO) {
        order.paymentStatus = PaymentStatus.REFUNDED
        PaymentDAO.find {
            (PaymentTable.orderId eq order.id) and (PaymentTable.status eq PaymentStatus.COMPLETED)
        }.forEach { it.status = PaymentStatus.REFUNDED }
        OrderCancellation.reverseCouponUsageForOrder(order.id.value)
        PromotionService().reverseForOrderTx(order.id.value)
        LoyaltyService().reverseOrderTx(order.userId.value, order.id.value)
        DigitalDeliveryService().revokeOrderTx(order.id.value)
    }

    private fun restoreRefundEffects(
        refundId: String,
        order: OrderDAO,
        orderItem: OrderItemDAO,
        refundAmount: BigDecimal,
        quantity: Int,
        shippingRefund: BigDecimal,
        taxRefund: BigDecimal,
    ) {
        restoreOrderItemStockAndSales(order, orderItem, quantity)

        // Seller totals and payout ledger. Seller-funded merchandise is
        // independent of how the customer paid (wallet/gift are platform
        // instruments and must not be clawed back from the seller). The seller
        // ledger owns per-line commission snapshots, payout/debt adjustments and
        // request detaching; RefundEffects only reverses the seller totals once.
        reverseSellerForRefund(order, orderItem, quantity)

        recordRefundLedgerEntry(
            transactionId = "refund:$refundId",
            order = order,
            amount = refundAmount.add(shippingRefund).add(taxRefund).setScale(2, RoundingMode.HALF_UP),
            providerStatus = null,
        )
    }

    private fun restoreOrderItemStockAndSales(
        order: OrderDAO,
        orderItem: OrderItemDAO,
        quantity: Int,
    ) {
        // Restore each warehouse allocation that is still outstanding for this
        // order line; fall back to the pickup/first warehouse for reservations
        // created before allocation tracking.
        ProductDAO.findById(orderItem.productId.value)?.takeUnless { it.isDigital }?.let { product ->
            val reservations =
                StockReservationDAO.find { StockReservationTable.orderItemId eq orderItem.id }
                    .orderBy(StockReservationTable.createdAt to SortOrder.ASC)
                    .toList()
            var remaining = quantity
            reservations.forEach { reservation ->
                val available = (reservation.quantity - reservation.restoredQuantity).coerceAtLeast(0)
                val take = minOf(available, remaining)
                if (take > 0) {
                    product.restoreStockFor(
                        orderItem.variantId?.value,
                        take,
                        reservation.warehouseId?.value,
                    )
                    reservation.restoredQuantity += take
                    remaining -= take
                }
            }
            if (remaining > 0) {
                product.restoreStockFor(orderItem.variantId?.value, remaining, order.pickupWarehouseId?.value)
            }
            product.removeSales(quantity)
        }
    }

    private fun reverseSellerForRefund(
        order: OrderDAO,
        orderItem: OrderItemDAO,
        quantity: Int,
    ) {
        // Seller-side helper captures per-line commission snapshots and returns the
        // exact reversal amounts; fall back gracefully when no payout row exists.
        val result = SellerLedger.applyRefund(order, orderItem, quantity) ?: return
        val seller = SellerDAO.find { SellerTable.shopId eq order.shopId }.firstOrNull() ?: return
        SellerLedger.reversePartial(seller, result.sellerRefundAmount, result.commissionReversed)
    }

    private fun reverseSellerForChargeback(
        order: OrderDAO,
        ratio: BigDecimal,
        chargebackId: String,
    ) {
        var totalSales = BigDecimal.ZERO
        var totalCommission = BigDecimal.ZERO
        SellerPayoutDAO.find { SellerPayoutTable.orderId eq order.id }.forEach { payout ->
            val salesShare = Money.scale2(payout.subTotal.multiply(ratio))
            val commissionShare = Money.scale2(payout.commissionAmount.multiply(ratio))
            val netShare = salesShare.subtract(commissionShare).max(BigDecimal.ZERO)
            val reason = "chargeback:$chargebackId"
            if (payout.status == PayoutStatus.PAID.name) {
                val alreadyAdjusted =
                    SellerBalanceAdjustmentDAO.find {
                        (SellerBalanceAdjustmentTable.sellerId eq payout.sellerId) and
                            (SellerBalanceAdjustmentTable.orderId eq payout.orderId) and
                            (SellerBalanceAdjustmentTable.reason eq reason)
                    }.any()
                if (!alreadyAdjusted) {
                    SellerBalanceAdjustmentDAO.new {
                        this.sellerId = payout.sellerId
                        this.orderId = payout.orderId
                        amount = netShare.negate()
                        currency = payout.currency
                        this.reason = reason
                    }
                }
            } else {
                payout.payoutAmount = payout.payoutAmount.subtract(netShare).max(BigDecimal.ZERO)
                payout.commissionAmount = payout.commissionAmount.subtract(commissionShare).max(BigDecimal.ZERO)
                payout.subTotal = payout.subTotal.subtract(salesShare).max(BigDecimal.ZERO)
                if (payout.payoutAmount.compareTo(BigDecimal.ZERO) <= 0) {
                    payout.payoutAmount = BigDecimal.ZERO.setScale(2)
                    payout.status = PayoutStatus.REFUNDED.name
                    com.piashcse.feature.seller.PayoutLedger.detachFromRequestTx(payout)
                }
            }
            totalSales = totalSales.add(salesShare)
            totalCommission = totalCommission.add(commissionShare)
        }
        if (totalSales > BigDecimal.ZERO || totalCommission > BigDecimal.ZERO) {
            SellerDAO.find { SellerTable.shopId eq order.shopId }.firstOrNull()?.let { seller ->
                SellerLedger.reversePartial(seller, totalSales, totalCommission)
            }
        }
    }

    private fun recordRefundLedgerEntry(
        transactionId: String,
        order: OrderDAO,
        amount: BigDecimal,
        providerStatus: String?,
    ) {
        val exists = PaymentDAO.find { PaymentTable.transactionId eq transactionId }.any()
        if (exists) return
        PaymentDAO.new {
            this.orderId = order.id
            this.userId = order.userId
            this.amount = Money.scale2(amount)
            this.currency = order.currency
            this.status = PaymentStatus.REFUNDED
            this.paymentMethod = order.paymentMethod ?: PaymentMethod.COD
            this.transactionId = transactionId
            this.provider = com.piashcse.constants.PaymentProvider.MANUAL
            this.providerStatus = providerStatus ?: "refund"
        }
    }
}
