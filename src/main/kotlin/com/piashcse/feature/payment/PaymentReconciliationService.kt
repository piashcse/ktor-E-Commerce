package com.piashcse.feature.payment

import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentProvider
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.RiskDecision
import com.piashcse.constants.WebhookEventStatus
import com.piashcse.database.entities.*
import com.piashcse.feature.loyalty.LoyaltyService
import com.piashcse.service.DigitalDeliveryService
import com.piashcse.service.payment.RefundReconciliationPort
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal

@Serializable
data class PaymentReconciliationResponse(
    val repairedOrders: Int = 0,
    val canceledOrderPendingPaymentsFailed: Int = 0,
    val reconciledRefunds: Int = 0,
    val failedWebhooks: Long = 0,
    val pendingProviderRefunds: Long = 0,
)

/**
 * Idempotent repair sweep for payment state drift:
 * - completes orders whose confirmed payments already cover the total;
 * - fails lingering pending provider intents for canceled/received orders;
 * - replays locally-unsynced successful provider refunds;
 * - reports failed webhooks and pending provider refunds for alerting.
 */
class PaymentReconciliationService(
    private val loyaltyService: LoyaltyService,
    private val digitalDelivery: DigitalDeliveryService,
    private val refunds: RefundReconciliationPort,
) {
    suspend fun run(): PaymentReconciliationResponse {
        var repairedOrders = 0
        var failedPending = 0
        query {
            val completed = PaymentDAO.find { PaymentTable.status eq PaymentStatus.COMPLETED }.toList()
            completed.groupBy { it.orderId.value }.forEach { (orderId, payments) ->
                val order =
                    OrderDAO
                        .find { OrderTable.id eq orderId.entityID(OrderTable) }
                        .forUpdate()
                        .firstOrNull() ?: return@forEach
                if (order.paymentStatus == PaymentStatus.COMPLETED ||
                    order.paymentStatus == PaymentStatus.REFUNDED ||
                    order.status == OrderStatus.CANCELED ||
                    order.status == OrderStatus.RECEIVED
                ) {
                    return@forEach
                }
                val paid =
                    payments
                        .filter { it.currency == order.currency }
                        .fold(BigDecimal.ZERO) { acc, row -> acc.add(row.amount) }
                val representative = payments.firstOrNull { it.riskDecision == RiskDecision.ALLOW }
                if (paid >= order.total && representative != null) {
                    PaymentCompletion.completeIfFullyPaid(order, representative, loyaltyService, digitalDelivery)
                    repairedOrders++
                }
            }

            val pendingProviderPayments =
                PaymentDAO
                    .find {
                        (PaymentTable.status eq PaymentStatus.PENDING) and
                            (PaymentTable.provider neq PaymentProvider.MANUAL)
                    }.toList()
            pendingProviderPayments.forEach { payment ->
                val order = OrderDAO.findById(payment.orderId.value)
                if (order != null && (order.status == OrderStatus.CANCELED || order.status == OrderStatus.RECEIVED)) {
                    payment.status = PaymentStatus.FAILED
                    payment.providerStatus = "reconciliation_order_canceled"
                    failedPending++
                }
            }
        }

        val refundIds =
            query {
                RefundRequestDAO
                    .find {
                        (RefundRequestTable.providerRefundStatus eq ProviderRefundState.SUCCEEDED) and
                            (RefundRequestTable.status neq com.piashcse.constants.RefundStatus.REFUNDED) and
                            RefundRequestTable.providerRefundId.isNotNull()
                    }.mapNotNull { it.providerRefundId }
            }
        var reconciledRefunds = 0
        refundIds.forEach { providerRefundId ->
            val ok =
                runCatching {
                    refunds.reconcileProviderRefund(
                        providerRefundId,
                        ProviderRefundState.SUCCEEDED,
                        null,
                        null,
                    )
                }.getOrDefault(false)
            if (ok) reconciledRefunds++
        }

        val failedWebhooks =
            query {
                PaymentWebhookEventTable
                    .selectAll()
                    .where { PaymentWebhookEventTable.status eq WebhookEventStatus.FAILED }
                    .count()
            }
        val pendingProviderRefunds =
            query {
                RefundRequestDAO
                    .find {
                        RefundRequestTable.providerRefundStatus inList
                            listOf(
                                ProviderRefundState.PROCESSING,
                                ProviderRefundState.PENDING,
                                ProviderRefundState.FAILED,
                            )
                    }.count()
                    .toLong()
            }
        return PaymentReconciliationResponse(
            repairedOrders = repairedOrders,
            canceledOrderPendingPaymentsFailed = failedPending,
            reconciledRefunds = reconciledRefunds,
            failedWebhooks = failedWebhooks,
            pendingProviderRefunds = pendingProviderRefunds,
        )
    }
}
