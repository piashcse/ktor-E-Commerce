package com.piashcse.feature.payment

import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentProvider
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.RiskDecision
import com.piashcse.constants.ScaStatus
import com.piashcse.constants.WebhookEventStatus
import com.piashcse.database.entities.*
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.AdminAudit
import com.piashcse.feature.fraud.ChargebackService
import com.piashcse.feature.loyalty.LoyaltyService
import com.piashcse.service.AppMetrics
import com.piashcse.service.DigitalDeliveryService
import com.piashcse.service.payment.*
import com.piashcse.utils.db.isUniqueViolation
import com.piashcse.utils.extension.*
import com.piashcse.utils.resilience.CircuitBreaker
import com.piashcse.utils.validator.NotFoundException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.or
import org.slf4j.LoggerFactory

/** Payment provider webhook verification, state reconciliation and replay. */
class PaymentWebhookService(
    private val gateway: PaymentGateway,
    private val refunds: com.piashcse.service.payment.RefundReconciliationPort,
    private val subscriptionBilling: com.piashcse.service.payment.SubscriptionBillingPort,
    private val loyaltyService: LoyaltyService,
    private val digitalDelivery: DigitalDeliveryService,
    private val gatewayBreaker: CircuitBreaker,
) {
    private val log = LoggerFactory.getLogger(PaymentWebhookService::class.java)

    private enum class TxOutcome {
        APPLIED,
        IGNORED,
        RETRY,
        REVIEW,
    }

    private sealed interface PostAction {
        data class LatePaymentRefund(
            val paymentId: String,
        ) : PostAction

        data class DuplicateCaptureRefund(
            val paymentId: String,
        ) : PostAction
    }

    private data class ApplyResult(
        val outcome: TxOutcome,
        val message: String,
        val error: String? = null,
        val action: PostAction? = null,
    )

    private sealed interface Decision {
        data class Duplicate(
            val result: WebhookResult,
        ) : Decision

        data class Done(
            val result: WebhookResult,
        ) : Decision

        data class ContinueActions(
            val action: PostAction,
            val recordId: String,
        ) : Decision
    }

    private sealed interface RecordPreparation {
        data class Duplicate(
            val result: WebhookResult,
        ) : RecordPreparation

        data class Ready(
            val recordId: String,
        ) : RecordPreparation
    }

    suspend fun handleWebhook(
        provider: String,
        payload: String,
        signature: String?,
    ): WebhookResult {
        if (!gateway.provider.name.equals(provider, ignoreCase = true)) {
            throw NotFoundException("Unknown payment provider: $provider")
        }
        if (!gateway.verifyWebhook(payload, signature)) {
            throw ValidationException("Invalid webhook signature")
        }
        if (payload.length > MAX_WEBHOOK_PAYLOAD_CHARS) {
            throw ValidationException("Webhook payload is too large")
        }
        val event =
            runCatching { gateway.parseWebhook(payload) }
                .getOrElse { throw ValidationException("Invalid webhook payload") }
        AppMetrics.paymentWebhooks.increment()
        return processEvent(event, payload, replayRecordId = null, replay = false)
    }

    private suspend fun processEvent(
        event: GatewayWebhookEvent,
        payload: String,
        replayRecordId: String?,
        replay: Boolean,
    ): WebhookResult {
        if (event.type == GatewayEventType.REFUND_UPDATED && event.refund != null) {
            return processRefundEvent(event, payload, replayRecordId, replay)
        }
        val decision =
            try {
                query {
                    val record =
                        if (replayRecordId != null) {
                            val row =
                                PaymentWebhookEventDAO.find {
                                    PaymentWebhookEventTable.id eq replayRecordId.entityID(PaymentWebhookEventTable)
                                }.forUpdate().firstOrNull()
                                    ?: replayRecordId.throwNotFound("Webhook event")
                            row.status = WebhookEventStatus.RECEIVED
                            row.error = null
                            row.processedAt = null
                            row
                        } else {
                            val existing =
                                PaymentWebhookEventDAO.find {
                                    (PaymentWebhookEventTable.provider eq event.provider) and
                                        (PaymentWebhookEventTable.eventId eq event.eventId)
                                }.forUpdate().firstOrNull()
                            if (existing != null &&
                                existing.status in listOf(WebhookEventStatus.PROCESSED, WebhookEventStatus.IGNORED)
                            ) {
                                return@query Decision.Duplicate(
                                    WebhookResult(true, duplicate = true, message = "Duplicate webhook ignored"),
                                )
                            }
                            // A retry of an unprocessed delivery reuses the stored row.
                            val row =
                                existing ?: PaymentWebhookEventDAO.new {
                                    this.provider = event.provider
                                    this.eventId = event.eventId
                                    this.eventType = event.type.name
                                    this.payload = payload
                                    this.status = WebhookEventStatus.RECEIVED
                                }
                            row.status = WebhookEventStatus.RECEIVED
                            row.error = null
                            row.processedAt = null
                            row
                        }

                    val applied = applyWebhookEvent(event)
                    when (applied.outcome) {
                        TxOutcome.APPLIED -> {
                            record.status = WebhookEventStatus.PROCESSED
                            record.error = null
                            record.processedAt = currentUtc()
                            Decision.Done(WebhookResult(true, message = applied.message))
                        }
                        TxOutcome.IGNORED -> {
                            record.status = WebhookEventStatus.IGNORED
                            record.error = applied.error ?: applied.message
                            record.processedAt = currentUtc()
                            Decision.Done(WebhookResult(true, message = applied.message))
                        }
                        TxOutcome.REVIEW -> {
                            record.status = WebhookEventStatus.FAILED
                            record.error = applied.error ?: applied.message
                            record.processedAt = currentUtc()
                            Decision.Done(WebhookResult(true, message = applied.message))
                        }
                        TxOutcome.RETRY -> {
                            record.status = WebhookEventStatus.RECEIVED
                            record.error = applied.error ?: applied.message
                            record.processedAt = null
                            val action = applied.action
                            if (action == null) {
                                Decision.Done(WebhookResult(false, message = applied.message))
                            } else {
                                Decision.ContinueActions(action, record.id.value)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (e.isUniqueViolation()) {
                    // Concurrent duplicate first delivery won the inbox insert; let
                    // the provider retry once the winner commits.
                    return WebhookResult(false, message = "Webhook duplicate in flight; retry later")
                }
                throw e
            }

        return when (decision) {
            is Decision.Duplicate -> decision.result
            is Decision.Done -> decision.result
            is Decision.ContinueActions -> {
                val (succeeded, message) =
                    when (val action = decision.action) {
                        is PostAction.LatePaymentRefund ->
                            refundLatePayment(action.paymentId) to "Late payment refunded"
                        is PostAction.DuplicateCaptureRefund ->
                            refundDuplicateCapture(action.paymentId) to "Duplicate captured payment refunded"
                    }
                if (succeeded) {
                    query {
                        PaymentWebhookEventDAO.find {
                            PaymentWebhookEventTable.id eq decision.recordId.entityID(PaymentWebhookEventTable)
                        }.forUpdate().firstOrNull()?.apply {
                            status = WebhookEventStatus.PROCESSED
                            error = message
                            processedAt = currentUtc()
                        }
                    }
                    WebhookResult(true, message = message)
                } else {
                    WebhookResult(false, message = "Webhook queued for retry after refund failure")
                }
            }
        }
    }

    private suspend fun processRefundEvent(
        event: GatewayWebhookEvent,
        payload: String,
        replayRecordId: String?,
        replay: Boolean,
    ): WebhookResult {
        val refund = event.refund ?: return WebhookResult(false, message = "Invalid refund webhook")
        val preparation =
            try {
                query {
                    val existing =
                        if (replayRecordId != null) {
                            PaymentWebhookEventDAO.find {
                                PaymentWebhookEventTable.id eq replayRecordId.entityID(PaymentWebhookEventTable)
                            }.forUpdate().firstOrNull()
                                ?: replayRecordId.throwNotFound("Webhook event")
                        } else {
                            PaymentWebhookEventDAO.find {
                                (PaymentWebhookEventTable.provider eq event.provider) and
                                    (PaymentWebhookEventTable.eventId eq event.eventId)
                            }.forUpdate().firstOrNull()
                        }
                    if (!replay && existing != null &&
                        existing.status in listOf(WebhookEventStatus.PROCESSED, WebhookEventStatus.IGNORED)
                    ) {
                        return@query RecordPreparation.Duplicate(
                            WebhookResult(true, duplicate = true, message = "Duplicate webhook ignored"),
                        )
                    }
                    val record =
                        existing ?: PaymentWebhookEventDAO.new {
                            provider = event.provider
                            eventId = event.eventId
                            eventType = event.type.name
                            this.payload = payload
                            status = WebhookEventStatus.RECEIVED
                        }
                    // Persist RECEIVED before the reconciliation call so a crash/retry
                    // never acknowledges an unknown provider refund id.
                    record.status = WebhookEventStatus.RECEIVED
                    record.error = null
                    record.processedAt = null
                    RecordPreparation.Ready(record.id.value)
                }
            } catch (e: Exception) {
                if (e.isUniqueViolation()) {
                    return WebhookResult(false, message = "Webhook duplicate in flight; retry later")
                }
                throw e
            }

        if (preparation is RecordPreparation.Duplicate) return preparation.result
        val recordId = (preparation as RecordPreparation.Ready).recordId
        val reconciled =
            try {
                refunds.reconcileProviderRefund(
                    refund.providerRefundId,
                    refund.status,
                    refund.amount,
                    event.currency,
                )
            } catch (e: Exception) {
                runCatching {
                    query {
                        PaymentWebhookEventDAO.find {
                            PaymentWebhookEventTable.id eq recordId.entityID(PaymentWebhookEventTable)
                        }.forUpdate().firstOrNull()?.apply {
                            status = WebhookEventStatus.RECEIVED
                            error = "Refund reconciliation error: ${e.message}"
                        }
                    }
                }
                throw e
            }
        if (reconciled) {
            query {
                PaymentWebhookEventDAO.find {
                    PaymentWebhookEventTable.id eq recordId.entityID(PaymentWebhookEventTable)
                }.forUpdate().firstOrNull()?.apply {
                    status = WebhookEventStatus.PROCESSED
                    error = null
                    processedAt = currentUtc()
                }
            }
            return WebhookResult(true, message = "Refund update reconciled")
        }
        query {
            PaymentWebhookEventDAO.find {
                PaymentWebhookEventTable.id eq recordId.entityID(PaymentWebhookEventTable)
            }.forUpdate().firstOrNull()?.apply {
                status = WebhookEventStatus.RECEIVED
                error = "Refund provider id ${refund.providerRefundId} not found locally yet; provider should retry"
                processedAt = null
            }
        }
        log.warn(
            "ALERT refund webhook ${event.eventId} references unknown provider refund id ${refund.providerRefundId}; " +
                "staying retryable",
        )
        return WebhookResult(false, message = "Refund update queued for retry")
    }

    /** Refunds a captured payment whose order is no longer payable. Must run outside a transaction. */
    private suspend fun refundLatePayment(paymentId: String): Boolean {
        val payment =
            query {
                PaymentDAO.find { PaymentTable.id eq paymentId.entityID(PaymentTable) }.firstOrNull()
            } ?: return false
        if (payment.status == PaymentStatus.REFUNDED) return true
        if (payment.provider == PaymentProvider.MANUAL) return false
        val providerReference = payment.providerReference ?: return false
        if (!gateway.ownsProviderReference(providerReference)) {
            log.error("ALERT late payment $paymentId has provider reference not owned by ${gateway.name}")
            return false
        }
        val order = query { OrderDAO.findById(payment.orderId.value) } ?: return false
        val unpayable =
            order.status == OrderStatus.CANCELED ||
                order.status == OrderStatus.RECEIVED ||
                order.paymentStatus == PaymentStatus.REFUNDED
        if (!unpayable) return false
        val refund =
            runCatching {
                gatewayBreaker.execute {
                    gateway.refund(
                        providerReference = providerReference,
                        amount = payment.amount,
                        currency = payment.currency,
                        idempotencyKey = "late-cancel:${payment.id.value}",
                    )
                }
            }.getOrNull() ?: return false
        if (!refund.success || ProviderRefundState.isFailed(refund.status)) return false
        query {
            val row =
                PaymentDAO.find { PaymentTable.id eq payment.id }
                    .forUpdate()
                    .firstOrNull() ?: return@query false
            if (row.status != PaymentStatus.REFUNDED) {
                row.status = PaymentStatus.REFUNDED
                row.providerStatus = "paid_on_canceled_order_refunded"
            }
            true
        }
        return true
    }

    /**
     * Auto-refunds a duplicate captured payment for an order already settled by
     * another payment. Uses a deterministic idempotency key so webhook retries never
     * double-refund; the local duplicate row is only marked terminal after success.
     */
    private suspend fun refundDuplicateCapture(paymentId: String): Boolean {
        val payment =
            query {
                PaymentDAO.find { PaymentTable.id eq paymentId.entityID(PaymentTable) }.firstOrNull()
            } ?: return false
        if (payment.status == PaymentStatus.REFUNDED) return true
        if (payment.provider == PaymentProvider.MANUAL) return false
        val providerReference = payment.providerReference ?: return false
        if (!gateway.ownsProviderReference(providerReference)) {
            log.error("ALERT duplicate capture $paymentId reference not owned by ${gateway.name}")
            return false
        }
        val refund =
            runCatching {
                gatewayBreaker.execute {
                    gateway.refund(
                        providerReference = providerReference,
                        amount = payment.amount,
                        currency = payment.currency,
                        idempotencyKey = "duplicate-capture:${payment.id.value}",
                    )
                }
            }.getOrNull() ?: return false
        if (!refund.success || ProviderRefundState.isFailed(refund.status)) return false
        query {
            val row =
                PaymentDAO.find { PaymentTable.id eq payment.id }
                    .forUpdate()
                    .firstOrNull() ?: return@query false
            if (row.status != PaymentStatus.REFUNDED) {
                row.status = PaymentStatus.REFUNDED
                row.providerStatus = "duplicate_capture_refunded"
            }
            true
        }
        return true
    }

    /** Must run inside the webhook transaction. */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // payment state machine intentionally exhaustive
    private fun applyWebhookEvent(event: GatewayWebhookEvent): ApplyResult {
        // Subscription renewals are PaymentIntents without an order; route them by invoice metadata.
        val subscriptionInvoiceId = event.metadata["subscription_invoice_id"]
        if (!subscriptionInvoiceId.isNullOrBlank()) {
            return when (event.type) {
                GatewayEventType.PAYMENT_SUCCEEDED ->
                    if (subscriptionBilling.applyPaidInvoiceTx(
                            subscriptionInvoiceId,
                            event.providerReference,
                            event.amount,
                            event.currency,
                        )
                    ) {
                        ApplyResult(TxOutcome.APPLIED, "Subscription payment applied")
                    } else {
                        ApplyResult(
                            TxOutcome.IGNORED,
                            "Subscription invoice was not applied",
                            "Subscription invoice not found or already settled",
                        )
                    }
                GatewayEventType.PAYMENT_FAILED ->
                    if (subscriptionBilling.applyFailedInvoiceTx(
                            subscriptionInvoiceId,
                            event.providerStatus ?: "Subscription payment failed at provider",
                        )
                    ) {
                        ApplyResult(TxOutcome.APPLIED, "Subscription failure applied")
                    } else {
                        ApplyResult(
                            TxOutcome.IGNORED,
                            "Subscription invoice failure was not applied",
                            "Subscription invoice not found or already settled",
                        )
                    }
                else -> ApplyResult(TxOutcome.IGNORED, "Unsupported subscription event", "Unsupported subscription event")
            }
        }
        return when (event.type) {
            GatewayEventType.PAYMENT_SUCCEEDED,
            GatewayEventType.PAYMENT_FAILED,
            GatewayEventType.PAYMENT_REQUIRES_ACTION,
            GatewayEventType.PAYMENT_PROCESSING,
            -> {
                val reference =
                    event.providerReference
                        ?: return ApplyResult(TxOutcome.IGNORED, "Webhook has no provider reference", "Missing provider reference")
                val payment =
                    PaymentDAO.find {
                        (PaymentTable.providerReference eq reference) or (PaymentTable.transactionId eq reference)
                    }.forUpdate().firstOrNull()
                        ?: return ApplyResult(
                            TxOutcome.RETRY,
                            "Payment not found yet; provider should retry",
                            "Payment not found yet",
                        )

                val mismatch =
                    when {
                        event.amount != null && event.amount.compareTo(payment.amount) != 0 ->
                            "amount mismatch (expected ${payment.amount.toPlainString()}, got ${event.amount.toPlainString()})"
                        event.currency != null && !event.currency.equals(payment.currency, ignoreCase = true) ->
                            "currency mismatch (expected ${payment.currency}, got ${event.currency})"
                        else -> null
                    }
                if (mismatch != null) {
                    flagForReview(payment, event, mismatch)
                    log.error("ALERT payment webhook ${event.eventId} ${event.type} $mismatch for payment ${payment.id.value}")
                    return ApplyResult(
                        TxOutcome.REVIEW,
                        "Payment webhook $mismatch flagged for review",
                        mismatch,
                    )
                }

                if (payment.status == PaymentStatus.REFUNDED) {
                    return ApplyResult(TxOutcome.APPLIED, "Payment already refunded")
                }
                if (payment.status == PaymentStatus.COMPLETED && event.type == GatewayEventType.PAYMENT_FAILED) {
                    event.providerStatus?.let { payment.providerStatus = it }
                    return ApplyResult(TxOutcome.APPLIED, "Late failure recorded for completed payment")
                }
                if (payment.status == PaymentStatus.COMPLETED && event.type == GatewayEventType.PAYMENT_SUCCEEDED) {
                    event.providerStatus?.let { payment.providerStatus = it }
                    return ApplyResult(TxOutcome.APPLIED, "Payment already completed")
                }

                event.providerStatus?.let { payment.providerStatus = it }
                when (event.type) {
                    GatewayEventType.PAYMENT_SUCCEEDED -> {
                        val order =
                            OrderDAO.find { OrderTable.id eq payment.orderId }
                                .forUpdate()
                                .firstOrNull()
                                ?: return ApplyResult(TxOutcome.RETRY, "Order not found yet", "Order not found yet")
                        // The order may have been auto-canceled while an async
                        // payment was in flight. Do not resurrect it; refund it.
                        if (order.status == OrderStatus.CANCELED || order.status == OrderStatus.RECEIVED) {
                            payment.providerStatus = "paid_on_canceled_order"
                            return ApplyResult(
                                TxOutcome.RETRY,
                                "Captured payment for canceled order queued for refund",
                                "Payment on canceled order must be refunded",
                                PostAction.LatePaymentRefund(payment.id.value),
                            )
                        }
                        if (order.paymentStatus == PaymentStatus.REFUNDED) {
                            payment.providerStatus = "paid_on_refunded_order"
                            return ApplyResult(
                                TxOutcome.RETRY,
                                "Captured payment for refunded order queued for refund",
                                "Payment on refunded order must be refunded",
                                PostAction.LatePaymentRefund(payment.id.value),
                            )
                        }
                        val otherCompleted =
                            PaymentDAO.find {
                                (PaymentTable.orderId eq order.id) and
                                    (PaymentTable.status eq PaymentStatus.COMPLETED)
                            }.any { it.id.value != payment.id.value }
                        if (order.paymentStatus == PaymentStatus.COMPLETED || otherCompleted) {
                            payment.providerStatus = "duplicate_capture_detected"
                            return ApplyResult(
                                TxOutcome.RETRY,
                                "Duplicate captured payment queued for auto-refund",
                                "Order already settled by another payment",
                                PostAction.DuplicateCaptureRefund(payment.id.value),
                            )
                        }
                        payment.status = PaymentStatus.COMPLETED
                        payment.scaStatus = ScaStatus.AUTHENTICATED
                        PaymentCompletion.completeIfFullyPaid(order, payment, loyaltyService, digitalDelivery)
                        ApplyResult(TxOutcome.APPLIED, "Webhook processed")
                    }
                    GatewayEventType.PAYMENT_FAILED -> {
                        payment.status = PaymentStatus.FAILED
                        payment.scaStatus = ScaStatus.FAILED
                        ApplyResult(TxOutcome.APPLIED, "Webhook processed")
                    }
                    GatewayEventType.PAYMENT_REQUIRES_ACTION -> {
                        payment.scaStatus = ScaStatus.REQUIRED
                        ApplyResult(TxOutcome.APPLIED, "Webhook processed")
                    }
                    GatewayEventType.PAYMENT_PROCESSING -> {
                        payment.scaStatus = ScaStatus.PENDING
                        ApplyResult(TxOutcome.APPLIED, "Webhook processed")
                    }
                    else -> ApplyResult(TxOutcome.IGNORED, "Unsupported payment event", "Unsupported payment event")
                }
            }
            GatewayEventType.DISPUTE_UPDATED -> {
                val dispute =
                    event.dispute
                        ?: return ApplyResult(TxOutcome.IGNORED, "Webhook has no dispute payload", "Missing dispute payload")
                val ingested = ChargebackService().ingestProviderDisputeTx(dispute)
                if (ingested) {
                    ApplyResult(TxOutcome.APPLIED, "Dispute reconciled")
                } else {
                    ApplyResult(
                        TxOutcome.RETRY,
                        "Payment for dispute not found yet; provider should retry",
                        "Disputed payment not found yet",
                    )
                }
            }
            GatewayEventType.REFUND_UPDATED -> {
                // Refund updates are handled outside the payment transaction.
                val refund = event.refund
                if (refund == null) {
                    ApplyResult(TxOutcome.IGNORED, "Webhook has no refund payload", "Missing refund payload")
                } else {
                    val request =
                        RefundRequestDAO.find { RefundRequestTable.providerRefundId eq refund.providerRefundId }
                            .forUpdate()
                            .firstOrNull()
                    if (request == null) {
                        ApplyResult(
                            TxOutcome.RETRY,
                            "Refund not found yet; provider should retry",
                            "Refund not found yet",
                        )
                    } else {
                        request.providerRefundStatus =
                            ProviderRefundState.normalize(refund.status) ?: refund.status.take(50)
                        ApplyResult(TxOutcome.APPLIED, "Refund status updated")
                    }
                }
            }
            GatewayEventType.UNKNOWN -> ApplyResult(TxOutcome.IGNORED, "Webhook ignored", "Unknown event type")
        }
    }

    private fun flagForReview(
        payment: PaymentDAO,
        event: GatewayWebhookEvent,
        mismatch: String,
    ) {
        val decision = if (payment.riskDecision == RiskDecision.BLOCK) RiskDecision.BLOCK else RiskDecision.REVIEW
        payment.riskDecision = decision
        payment.providerStatus = "webhook_review:${event.type.name.lowercase()}"
        PaymentRiskDAO.new {
            this.paymentId = payment.id
            this.score = payment.riskScore
            this.decision = decision
            this.reasons = "Provider webhook ${event.eventId} $mismatch"
            this.avsStatus = payment.avsStatus
            this.cvvStatus = payment.cvvStatus
            this.requires3ds = payment.threeDsEnforced
        }
    }

    suspend fun replayWebhook(
        eventId: String,
        actorUserId: String,
    ): WebhookResult {
        val record =
            query { PaymentWebhookEventDAO.findById(eventId) } ?: eventId.throwNotFound("Webhook event")
        val event =
            runCatching { gateway.parseWebhook(record.payload) }
                .getOrElse { error ->
                    val message = error.message ?: "Invalid stored webhook payload"
                    query {
                        PaymentWebhookEventDAO.find {
                            PaymentWebhookEventTable.id eq eventId.entityID(PaymentWebhookEventTable)
                        }.forUpdate().firstOrNull()?.apply {
                            status = WebhookEventStatus.FAILED
                            this.error = message
                            processedAt = currentUtc()
                        }
                    }
                    AdminAudit.publish(
                        actorUserId,
                        "WEBHOOK_REPLAY_FAILED",
                        "PAYMENT_WEBHOOK",
                        eventId,
                        message,
                    )
                    return WebhookResult(false, message = "Invalid stored webhook payload")
                }
        // Admin replay runs through the same live processor as a provider delivery
        // (refund reconciliation, late-payment/duplicate-capture auto-refund).
        val result = processEvent(event, record.payload, replayRecordId = eventId, replay = true)
        AdminAudit.publish(
            actorUserId,
            if (result.accepted) "WEBHOOK_REPLAYED" else "WEBHOOK_REPLAY_QUEUED",
            "PAYMENT_WEBHOOK",
            eventId,
            "${event.type}: ${result.message}",
        )
        return result
    }

    companion object {
        /** Hard cap protecting the public webhook route from oversized bodies. */
        const val MAX_WEBHOOK_PAYLOAD_CHARS = 1_000_000
    }
}
