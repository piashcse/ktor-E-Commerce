package com.piashcse.feature.subscription

import com.piashcse.constants.InvoiceStatus
import com.piashcse.constants.PaymentProvider
import com.piashcse.constants.SubscriptionStatus
import com.piashcse.database.entities.SubscriptionDAO
import com.piashcse.database.entities.SubscriptionInvoiceDAO
import com.piashcse.database.entities.SubscriptionInvoiceTable
import com.piashcse.database.entities.SubscriptionPlanDAO
import com.piashcse.database.entities.SubscriptionTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.OutboxPublisher
import com.piashcse.event.SendEmailEvent
import com.piashcse.service.AppMetrics
import com.piashcse.service.DigitalDeliveryService
import com.piashcse.service.payment.PaymentGateway
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import java.math.BigDecimal
import java.time.LocalDateTime

data class SubscriptionBillingResult(
    val invoicesCreated: Int,
    val invoicesPaid: Int,
    val paymentFailures: Int,
    val expired: Int,
    val canceled: Int,
    val pendingExpired: Int = 0,
)

/**
 * Recurring subscription billing and dunning.
 *
 * The first charge is completed by the client (paymentReference) or admin activation.
 * Renewals use the stored provider customer/payment-method references for an off-session
 * charge. Failures move the subscription to PAST_DUE, retry with backoff, and eventually
 * expire access after the grace period. Paid provider webhooks are applied idempotently
 * through [applyPaidInvoiceTx].
 */
class SubscriptionBillingService(
    private val digitalDelivery: DigitalDeliveryService,
    private val gateway: PaymentGateway,
    private val graceDays: Long = 3,
    private val maxAttempts: Int = 3,
    private val tokenVerifier: SubscriptionTokenVerifier = ProviderSubscriptionTokenVerifier(gateway),
    private val pendingExpiryHours: Long = 24,
) : com.piashcse.service.payment.SubscriptionBillingPort {
    private data class RenewalSnapshot(
        val subscriptionId: String,
        val amount: BigDecimal,
        val currency: String,
        val invoiceId: String,
        val attemptCount: Int,
        val paymentMethodReference: String?,
        val providerCustomerReference: String?,
        val chargeProvider: PaymentProvider,
        val manualRenewal: Boolean,
    )

    private sealed interface Loaded {
        data class Ready(
            val snapshot: RenewalSnapshot,
        ) : Loaded

        data object Expired : Loaded

        data object Canceled : Loaded

        data object Skipped : Loaded
    }

    suspend fun run(now: LocalDateTime = currentUtc()): SubscriptionBillingResult {
        val pendingExpired =
            query {
                val cutoff = now.minusHours(pendingExpiryHours)
                val abandoned =
                    SubscriptionDAO
                        .find {
                            (SubscriptionTable.status eq SubscriptionStatus.PENDING) and
                                (SubscriptionTable.startedAt less cutoff)
                        }.toList()
                abandoned.forEach { subscription ->
                    subscription.status = SubscriptionStatus.CANCELED
                    subscription.cancelAtPeriodEnd = false
                    SubscriptionInvoiceDAO
                        .find {
                            (SubscriptionInvoiceTable.subscriptionId eq subscription.id) and
                                (SubscriptionInvoiceTable.status inList listOf(InvoiceStatus.PENDING, InvoiceStatus.FAILED))
                        }.forEach { invoice ->
                            invoice.status = InvoiceStatus.FAILED
                            invoice.failureReason = "Subscription pending activation expired"
                            invoice.nextRetryAt = null
                        }
                }
                abandoned.size
            }
        val dueIds =
            query {
                val active =
                    SubscriptionDAO
                        .find {
                            (SubscriptionTable.status eq SubscriptionStatus.ACTIVE) and
                                (SubscriptionTable.currentPeriodEnd lessEq now)
                        }.map { it.id.value }
                val pastDue =
                    SubscriptionDAO
                        .find {
                            SubscriptionTable.status eq SubscriptionStatus.PAST_DUE
                        }.map { it.id.value }
                (active + pastDue).distinct()
            }
        var created = 0
        var paid = 0
        var failed = 0
        var expired = 0
        var canceled = 0
        dueIds.forEach { id ->
            when (val result = bill(id, now)) {
                is RenewalOutcome.InvoiceCreated -> created += 1
                is RenewalOutcome.Paid -> {
                    created += 1
                    paid += 1
                }
                is RenewalOutcome.Failed -> {
                    created += 1
                    failed += 1
                }
                RenewalOutcome.Expired -> expired += 1
                RenewalOutcome.Canceled -> canceled += 1
                RenewalOutcome.Skipped -> Unit
            }
        }
        return SubscriptionBillingResult(created, paid, failed, expired, canceled, pendingExpired)
    }

    /** Verifies client-supplied provider tokens before storing them for off-session charges. */
    suspend fun verifyStoredPaymentMethod(
        userId: String,
        providerCustomerReference: String,
        paymentMethodReference: String,
    ): Boolean = tokenVerifier.verifyPaymentMethod(userId, providerCustomerReference, paymentMethodReference)

    /** Replaces subscription-granted digital access after an immediate plan change. */
    fun replaceSubscriptionEntitlementTx(
        subscriptionId: String,
        userId: String,
        productId: String,
    ) {
        digitalDelivery.revokeSubscriptionTx(subscriptionId)
        digitalDelivery.grantSubscriptionTx(userId, productId, subscriptionId)
    }

    private sealed interface RenewalOutcome {
        data class InvoiceCreated(
            val invoiceId: String,
        ) : RenewalOutcome

        data class Paid(
            val invoiceId: String,
        ) : RenewalOutcome

        data class Failed(
            val invoiceId: String,
        ) : RenewalOutcome

        data object Expired : RenewalOutcome

        data object Canceled : RenewalOutcome

        data object Skipped : RenewalOutcome
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod") // billing state machine is intentionally exhaustive
    private suspend fun bill(
        subscriptionId: String,
        now: LocalDateTime,
    ): RenewalOutcome {
        val snapshot =
            query {
                val subscription =
                    SubscriptionDAO
                        .find { SubscriptionTable.id eq subscriptionId.entityID(SubscriptionTable) }
                        .forUpdate()
                        .firstOrNull() ?: return@query Loaded.Skipped
                val plan = SubscriptionPlanDAO.findById(subscription.planId.value) ?: return@query Loaded.Skipped
                if (subscription.cancelAtPeriodEnd && !subscription.currentPeriodEnd.isAfter(now)) {
                    revokeSubscriptionTx(subscription, SubscriptionStatus.CANCELED)
                    return@query Loaded.Canceled
                }
                // Re-check due-ness under the row lock: another billing run may
                // already have paid and extended the period while we waited.
                if (subscription.status == SubscriptionStatus.ACTIVE && subscription.currentPeriodEnd.isAfter(now)) {
                    return@query Loaded.Skipped
                }
                if (subscription.status !in listOf(SubscriptionStatus.ACTIVE, SubscriptionStatus.PAST_DUE)) {
                    return@query Loaded.Skipped
                }
                val openInvoice =
                    SubscriptionInvoiceDAO
                        .find {
                            (SubscriptionInvoiceTable.subscriptionId eq subscription.id) and
                                (
                                    SubscriptionInvoiceTable.status inList
                                        listOf(InvoiceStatus.PENDING, InvoiceStatus.FAILED)
                                )
                        }.orderBy(SubscriptionInvoiceTable.createdAt to SortOrder.DESC)
                        .forUpdate()
                        .firstOrNull()

                // Enter PAST_DUE and start the grace window BEFORE evaluating
                // expiration or manual renewal so manual/no-card renewals get
                // the full grace period instead of expiring immediately.
                if (subscription.status == SubscriptionStatus.ACTIVE) {
                    subscription.status = SubscriptionStatus.PAST_DUE
                    subscription.graceUntil = now.plusDays(graceDays)
                } else if (subscription.graceUntil == null) {
                    subscription.graceUntil = now.plusDays(graceDays)
                }
                val graceExpired = subscription.graceUntil?.isAfter(now) == false

                var createdInvoice = false
                val invoice =
                    openInvoice ?: if (!graceExpired) {
                        SubscriptionInvoiceDAO
                            .new {
                                this.subscriptionId = subscription.id
                                amount = plan.price
                                currency = plan.currency
                                status = InvoiceStatus.PENDING
                                periodStart = subscription.currentPeriodEnd
                                periodEnd = periodEnd(subscription.currentPeriodEnd, plan)
                            }.also { createdInvoice = true }
                    } else {
                        null
                    }
                if (invoice == null || (openInvoice != null && graceExpired)) {
                    if (graceExpired) {
                        expireSubscriptionTx(subscription)
                        return@query Loaded.Expired
                    }
                    return@query Loaded.Skipped
                }
                if (invoice.status == InvoiceStatus.FAILED && (invoice.attemptCount >= maxAttempts || graceExpired)) {
                    expireSubscriptionTx(subscription)
                    return@query Loaded.Expired
                }
                val manualRenewal =
                    subscription.paymentMethodReference.isNullOrBlank() ||
                        subscription.providerCustomerReference.isNullOrBlank() ||
                        gateway.provider == PaymentProvider.MANUAL
                if (manualRenewal && graceExpired) {
                    expireSubscriptionTx(subscription)
                    return@query Loaded.Expired
                }
                if (openInvoice != null && invoice.nextRetryAt?.isAfter(now) == true) {
                    return@query Loaded.Skipped
                }
                if (createdInvoice) {
                    notifyInvoiceCreatedTx(subscription, invoice)
                }
                Loaded.Ready(
                    RenewalSnapshot(
                        subscriptionId = subscription.id.value,
                        amount = invoice.amount,
                        currency = invoice.currency,
                        invoiceId = invoice.id.value,
                        attemptCount = invoice.attemptCount,
                        paymentMethodReference = subscription.paymentMethodReference,
                        providerCustomerReference = subscription.providerCustomerReference,
                        chargeProvider = gateway.provider,
                        manualRenewal = manualRenewal,
                    ),
                )
            }
        val ready =
            when (snapshot) {
                Loaded.Canceled -> return RenewalOutcome.Canceled
                Loaded.Expired -> return RenewalOutcome.Expired
                Loaded.Skipped -> return RenewalOutcome.Skipped
                is Loaded.Ready -> snapshot.snapshot
            }

        if (ready.manualRenewal) {
            return RenewalOutcome.InvoiceCreated(ready.invoiceId)
        }

        val charge =
            runCatching {
                gateway.chargeSubscription(
                    subscriptionId = ready.subscriptionId,
                    invoiceId = ready.invoiceId,
                    amount = ready.amount,
                    currency = ready.currency,
                    providerCustomerReference = ready.providerCustomerReference,
                    paymentMethodReference = ready.paymentMethodReference.orEmpty(),
                    idempotencyKey = "renew:${ready.invoiceId}:${ready.attemptCount + 1}",
                )
            }.getOrElse { error ->
                return recordFailure(ready, now, error.message ?: "Subscription charge failed")
            }
        if (!charge.success) {
            return recordFailure(ready, now, charge.message ?: "Subscription charge failed")
        }
        if (!charge.captured) {
            query {
                val invoice = SubscriptionInvoiceDAO.findById(ready.invoiceId) ?: return@query
                invoice.attemptCount += 1
                invoice.lastAttemptAt = now
                invoice.nextRetryAt = now.plusDays(1)
                invoice.failureReason = charge.providerStatus ?: charge.message ?: "Payment requires action"
                SubscriptionDAO.findById(ready.subscriptionId)?.let {
                    it.status = SubscriptionStatus.PAST_DUE
                    if (it.graceUntil == null) it.graceUntil = now.plusDays(graceDays)
                }
                AppMetrics.subscriptionBillingFailed.increment()
            }
            return RenewalOutcome.Failed(ready.invoiceId)
        }

        query {
            applyPaidInvoiceTx(ready.invoiceId, charge.gatewayTransactionId)
        }
        AppMetrics.subscriptionBillingSucceeded.increment()
        return RenewalOutcome.Paid(ready.invoiceId)
    }

    private suspend fun recordFailure(
        ready: RenewalSnapshot,
        now: LocalDateTime,
        reason: String,
    ): RenewalOutcome {
        val expired =
            query {
                val invoice = SubscriptionInvoiceDAO.findById(ready.invoiceId) ?: return@query false
                val subscription = SubscriptionDAO.findById(ready.subscriptionId) ?: return@query false
                invoice.status = InvoiceStatus.FAILED
                invoice.attemptCount += 1
                invoice.lastAttemptAt = now
                invoice.failureReason = reason
                invoice.nextRetryAt = now.plusDays(invoice.attemptCount.toLong())
                subscription.dunningAttempts += 1
                subscription.status = SubscriptionStatus.PAST_DUE
                if (subscription.graceUntil == null) subscription.graceUntil = now.plusDays(graceDays)
                subscription.graceUntil?.let { digitalDelivery.extendSubscriptionGraceTx(subscription.id.value, it) }
                val expireNow = invoice.attemptCount >= maxAttempts
                if (expireNow) expireSubscriptionTx(subscription)
                notifyInvoiceFailureTx(subscription, invoice, reason)
                expireNow
            }
        AppMetrics.subscriptionBillingFailed.increment()
        return if (expired) RenewalOutcome.Expired else RenewalOutcome.Failed(ready.invoiceId)
    }

    /** Applies a provider/admin-confirmed payment to an invoice. Safe to call twice. */
    suspend fun applyInvoicePayment(
        invoiceId: String,
        providerReference: String?,
    ): Boolean = query { applyPaidInvoiceTx(invoiceId, providerReference) }

    /** Must run inside the invoice transaction. */
    override fun applyPaidInvoiceTx(
        invoiceId: String,
        providerReference: String?,
        paidAmount: BigDecimal?,
        currency: String?,
    ): Boolean {
        val invoice =
            SubscriptionInvoiceDAO
                .find {
                    SubscriptionInvoiceTable.id eq invoiceId.entityID(SubscriptionInvoiceTable)
                }.forUpdate()
                .firstOrNull() ?: return false
        if (invoice.status == InvoiceStatus.PAID) return false
        if (paidAmount != null && paidAmount.compareTo(invoice.amount) != 0) return false
        if (currency != null && !currency.equals(invoice.currency, ignoreCase = true)) return false
        val subscription =
            SubscriptionDAO
                .find { SubscriptionTable.id eq invoice.subscriptionId }
                .forUpdate()
                .firstOrNull() ?: return false
        val plan = SubscriptionPlanDAO.findById(subscription.planId.value)
        invoice.status = InvoiceStatus.PAID
        invoice.providerReference = providerReference
        invoice.paidAt = currentUtc()
        invoice.failureReason = null
        invoice.nextRetryAt = null
        subscription.currentPeriodStart = invoice.periodStart
        subscription.currentPeriodEnd = invoice.periodEnd
        subscription.status = SubscriptionStatus.ACTIVE
        subscription.dunningAttempts = 0
        subscription.graceUntil = null
        subscription.externalReference = providerReference
        plan?.let {
            digitalDelivery.grantSubscriptionTx(subscription.userId.value, it.productId.value, subscription.id.value)
        }
        notifyInvoiceReceiptTx(subscription, invoice, plan)
        return true
    }

    /** Applies a provider failure event. Safe to call twice. */
    override fun applyFailedInvoiceTx(
        invoiceId: String,
        reason: String,
    ): Boolean {
        val invoice =
            SubscriptionInvoiceDAO
                .find {
                    SubscriptionInvoiceTable.id eq invoiceId.entityID(SubscriptionInvoiceTable)
                }.forUpdate()
                .firstOrNull() ?: return false
        if (invoice.status == InvoiceStatus.PAID) return false
        // A synchronous charge failure and its webhook describe the same
        // attempt; only count it once.
        if (invoice.status == InvoiceStatus.FAILED) return true
        val subscription = SubscriptionDAO.findById(invoice.subscriptionId.value) ?: return false
        invoice.status = InvoiceStatus.FAILED
        invoice.failureReason = reason
        invoice.attemptCount += 1
        invoice.lastAttemptAt = currentUtc()
        invoice.nextRetryAt = currentUtc().plusDays(invoice.attemptCount.toLong())
        subscription.status = SubscriptionStatus.PAST_DUE
        if (subscription.graceUntil == null) subscription.graceUntil = currentUtc().plusDays(graceDays)
        subscription.graceUntil?.let { digitalDelivery.extendSubscriptionGraceTx(subscription.id.value, it) }
        if (invoice.attemptCount >= maxAttempts) expireSubscriptionTx(subscription)
        notifyInvoiceFailureTx(subscription, invoice, reason)
        return true
    }

    private fun expireSubscriptionTx(subscription: SubscriptionDAO) {
        revokeSubscriptionTx(subscription, SubscriptionStatus.EXPIRED)
    }

    private fun revokeSubscriptionTx(
        subscription: SubscriptionDAO,
        status: SubscriptionStatus,
    ) {
        subscription.status = status
        digitalDelivery.revokeSubscriptionTx(subscription.id.value)
    }

    private fun notifyInvoiceCreatedTx(
        subscription: SubscriptionDAO,
        invoice: SubscriptionInvoiceDAO,
    ) {
        val planName = SubscriptionPlanDAO.findById(subscription.planId.value)?.name ?: "Subscription"
        sendInvoiceEmailTx(
            subscription,
            "Subscription renewal invoice for $planName",
            "Invoice ${invoice.id.value} for ${invoice.amount.toPlainString()} ${invoice.currency} " +
                "is due for your $planName subscription. Payment is pending.",
        )
    }

    private fun notifyInvoiceFailureTx(
        subscription: SubscriptionDAO,
        invoice: SubscriptionInvoiceDAO,
        reason: String,
    ) {
        sendInvoiceEmailTx(
            subscription,
            "Subscription payment failed",
            "Payment for invoice ${invoice.id.value} (${invoice.amount.toPlainString()} ${invoice.currency}) " +
                "failed: $reason. Update your payment method to avoid losing access.",
        )
    }

    private fun notifyInvoiceReceiptTx(
        subscription: SubscriptionDAO,
        invoice: SubscriptionInvoiceDAO,
        plan: SubscriptionPlanDAO?,
    ) {
        sendInvoiceEmailTx(
            subscription,
            "Subscription receipt: ${invoice.id.value}",
            "We received ${invoice.amount.toPlainString()} ${invoice.currency} for " +
                "${plan?.name ?: "your subscription"}. Receipt RCPT-${invoice.id.value}.",
        )
    }

    private fun sendInvoiceEmailTx(
        subscription: SubscriptionDAO,
        subject: String,
        body: String,
    ) {
        val email = UserDAO.findById(subscription.userId.value)?.email?.takeIf { it.isNotBlank() } ?: return
        OutboxPublisher.enqueueTx(
            SUBSCRIPTION_AGGREGATE,
            subscription.id.value,
            SendEmailEvent(to = email, subject = subject, body = body),
        )
    }

    private fun periodEnd(
        start: LocalDateTime,
        plan: SubscriptionPlanDAO,
    ): LocalDateTime = subscriptionPeriodEnd(start, plan.interval)

    private companion object {
        const val SUBSCRIPTION_AGGREGATE = "SUBSCRIPTION"
    }
}
