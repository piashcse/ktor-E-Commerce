package com.piashcse.event.subscriber

import com.piashcse.constants.PayoutStatus
import com.piashcse.event.*
import com.piashcse.feature.audit_log.AuditLogRepository
import org.slf4j.LoggerFactory

class AuditLogSubscriber(
    private val auditLogRepository: AuditLogRepository,
) : Subscriber {
    private val log = LoggerFactory.getLogger(AuditLogSubscriber::class.java)

    private suspend fun logOnce(
        event: DomainEvent,
        actorId: String,
        actorEmail: String,
        actorRole: String,
        action: String,
        resourceType: String,
        resourceId: String?,
        details: String? = null,
        outcome: String = "SUCCESS",
        ipAddress: String? = null,
        userAgent: String? = null,
        requestId: String? = null,
    ) {
        val executedAt = event.occurredAt
        val normalizedOutcome = outcome.take(20).uppercase().ifBlank { "SUCCESS" }
        val normalizedAction = action.take(100)
        val normalizedResourceType = resourceType.take(100)
        val normalizedResourceId = resourceId?.take(100)
        if (auditLogRepository.existsDuplicate(
                actorId,
                normalizedAction,
                normalizedResourceType,
                normalizedResourceId,
                normalizedOutcome,
                executedAt,
            )
        ) {
            return
        }
        auditLogRepository.log(
            actorId = actorId,
            actorEmail = actorEmail.take(255),
            actorRole = actorRole.take(50),
            action = normalizedAction,
            resourceType = normalizedResourceType,
            resourceId = normalizedResourceId,
            details = details,
            ipAddress = ipAddress,
            userAgent = userAgent,
            outcome = normalizedOutcome,
            executedAt = executedAt,
            requestId = requestId,
        )
    }

    @Suppress("LongMethod")
    override suspend fun onEvent(event: DomainEvent) {
        try {
            when (event) {
                is OrderPlacedEvent ->
                    logOnce(
                        event,
                        actorId = event.userId,
                        actorEmail = event.email,
                        actorRole = "CUSTOMER",
                        action = "ORDER_PLACED",
                        resourceType = "ORDER",
                        resourceId = event.orderId,
                        details = "Order ${event.orderNumber} placed, total ${event.total.toPlainString()}",
                    )
                is OrderStatusChangedEvent ->
                    logOnce(
                        event,
                        actorId = event.userId,
                        actorEmail = event.email,
                        actorRole = "CUSTOMER",
                        action = "ORDER_${event.toStatus}",
                        resourceType = "ORDER",
                        resourceId = event.orderId,
                        details = "Order ${event.orderNumber}: ${event.fromStatus} -> ${event.toStatus}",
                    )
                is UserRegisteredEvent ->
                    logOnce(
                        event,
                        actorId = event.userId,
                        actorEmail = event.email,
                        actorRole = event.userType,
                        action = "USER_REGISTERED",
                        resourceType = "USER",
                        resourceId = event.userId,
                    )
                is PaymentCompletedEvent ->
                    logOnce(
                        event,
                        actorId = event.userId,
                        actorEmail = event.email,
                        actorRole = "CUSTOMER",
                        action = "PAYMENT_COMPLETED",
                        resourceType = "PAYMENT",
                        resourceId = event.paymentId,
                        details = "Payment for order ${event.orderId}, amount ${event.amount.toPlainString()}",
                    )
                is AdminActionEvent -> {
                    val parsed = AdminAudit.parseDetails(event.details)
                    val fallbackOutcome =
                        if (event.action.startsWith("FAILED") || event.action == "LOGIN_FAILED") "FAILURE" else "SUCCESS"
                    logOnce(
                        event,
                        actorId = event.actorId,
                        actorEmail = event.actorEmail,
                        actorRole = event.actorRole,
                        action = event.action,
                        resourceType = event.resourceType,
                        resourceId = event.resourceId,
                        details = parsed.details,
                        outcome = parsed.outcome.ifBlank { fallbackOutcome },
                        ipAddress = parsed.ipAddress,
                        userAgent = parsed.userAgent,
                        requestId = event.requestId,
                    )
                }
                is RefundStatusChangedEvent ->
                    logOnce(
                        event,
                        actorId = event.userId,
                        actorEmail = event.email,
                        actorRole = "SELLER",
                        action = "REFUND_${event.toStatus}",
                        resourceType = "REFUND",
                        resourceId = event.refundId,
                        details = "Refund for order ${event.orderId}: ${event.fromStatus} -> ${event.toStatus}",
                    )
                is RmaStatusChangedEvent ->
                    logOnce(
                        event,
                        actorId = event.userId,
                        actorEmail = event.email,
                        actorRole = "CUSTOMER",
                        action = "RMA_${event.toStatus}",
                        resourceType = "RMA",
                        resourceId = event.rmaId,
                        details = "RMA for order ${event.orderId}: ${event.fromStatus} -> ${event.toStatus}",
                    )
                is SellerReviewCreatedEvent ->
                    logOnce(
                        event,
                        actorId = event.userId,
                        actorEmail = "",
                        actorRole = "CUSTOMER",
                        action = "SELLER_REVIEW_CREATED",
                        resourceType = "SELLER_REVIEW",
                        resourceId = event.reviewId,
                        details = "Rating ${event.rating}",
                    )
                is ProductReviewCreatedEvent ->
                    logOnce(
                        event,
                        actorId = event.userId,
                        actorEmail = "",
                        actorRole = "CUSTOMER",
                        action = "PRODUCT_REVIEW_CREATED",
                        resourceType = "PRODUCT_REVIEW",
                        resourceId = event.reviewId,
                        details = "Product ${event.productId}, rating ${event.rating}",
                    )
                is DisputeCreatedEvent ->
                    logOnce(
                        event,
                        actorId = event.userId,
                        actorEmail = "",
                        actorRole = "CUSTOMER",
                        action = "DISPUTE_CREATED",
                        resourceType = "DISPUTE",
                        resourceId = event.disputeId,
                        details = event.subject,
                    )
                is KycStatusChangedEvent -> {
                    // KYC actions explicitly emit AdminAudit with the real actor
                    // (seller submission or admin decision); do not duplicate here.
                    Unit
                }
                is ShopStatusChangedEvent ->
                    logOnce(
                        event,
                        actorId = event.userId,
                        actorEmail = "",
                        actorRole = "SELLER",
                        action = "SHOP_${event.status}",
                        resourceType = "SHOP",
                        resourceId = event.shopId,
                        details = event.reason,
                    )
                is PayoutStatusChangedEvent -> {
                    // Seller request creation is audited here; admin transitions
                    // emit AdminAudit with the acting admin (no seller misattribution).
                    if (event.status == PayoutStatus.REQUESTED.name) {
                        logOnce(
                            event,
                            actorId = event.userId,
                            actorEmail = "",
                            actorRole = "SELLER",
                            action = "PAYOUT_REQUESTED",
                            resourceType = "PAYOUT_REQUEST",
                            resourceId = event.payoutRequestId,
                            details = "${event.currency} ${event.amount.toPlainString()}",
                        )
                    }
                }
                is SendEmailEvent -> Unit
                is BackInStockEvent -> Unit
                is LowStockEvent -> Unit
                is ReviewReplyEvent -> Unit
            }
        } catch (e: Exception) {
            log.error("Failed to write audit log for event ${event::class.simpleName}", e)
            // Do not ACK the outbox row when the audit record was not written.
            throw e
        }
    }
}
