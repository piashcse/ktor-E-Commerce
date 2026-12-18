package com.piashcse.feature.subscription

import com.piashcse.constants.BillingInterval
import com.piashcse.constants.InvoiceStatus
import com.piashcse.constants.SubscriptionStatus
import com.piashcse.constants.WalletEntryType
import com.piashcse.database.entities.*
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.AdminAudit
import com.piashcse.event.OutboxPublisher
import com.piashcse.event.SendEmailEvent
import com.piashcse.service.AppMetrics
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.common.Money
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.common.PaginationMetadata
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.extension.toPaginatedList
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.LocalDateTime
import java.util.UUID

/** Subscription enrollment, activation, cancellation, billing and invoices. */
internal class SubscriptionLifecycleService(
    private val billing: SubscriptionBillingService,
) {
    private data class Proration(
        val oldCredit: BigDecimal,
        val newCharge: BigDecimal,
        val amountDue: BigDecimal,
        val downgrade: Boolean,
    )

    suspend fun subscribe(
        userId: String,
        request: SubscribeRequest,
    ): SubscriptionResponse {
        val (paymentMethodRef, customerRef) =
            verifyTokens(userId, request.paymentMethodReference, request.providerCustomerReference)
        return query {
            val plan = SubscriptionPlanDAO.findById(request.planId) ?: request.planId.throwNotFound("Subscription plan")
            if (!plan.isActive) throw ValidationException("Subscription plan is not active")
            val existing =
                SubscriptionDAO.find {
                    (SubscriptionTable.userId eq userId.entityID(UserTable)) and
                        (SubscriptionTable.planId eq plan.id) and
                        (
                            SubscriptionTable.status inList
                                listOf(
                                    SubscriptionStatus.PENDING,
                                    SubscriptionStatus.ACTIVE,
                                    SubscriptionStatus.PAST_DUE,
                                )
                        )
                }.firstOrNull()
            if (existing != null) {
                throw ValidationException("You already have a pending or active subscription for this plan")
            }
            if (paymentMethodRef != null && customerRef != null) {
                ensureTokenNotBoundToAnotherUser(userId, paymentMethodRef, customerRef)
            }
            val start = currentUtc()
            val trialDays = plan.trialDays.toLong().coerceAtLeast(0)
            // The trial is free and the first paid billing period starts when
            // it ends; the initial invoice always covers a full billing period.
            val firstPeriodStart = start.plusDays(trialDays)
            val end = periodEnd(firstPeriodStart, plan.interval)
            // Never activate from a client-supplied reference. Admin activation
            // (or a verified provider webhook) is the only path to PAID.
            val subscription =
                SubscriptionDAO.new {
                    this.userId = userId.entityID(UserTable)
                    this.planId = plan.id
                    this.status = SubscriptionStatus.PENDING
                    this.startedAt = start
                    this.currentPeriodStart = start
                    this.currentPeriodEnd = end
                    this.cancelAtPeriodEnd = false
                    this.externalReference = request.paymentReference
                    this.paymentMethodReference = paymentMethodRef
                    this.providerCustomerReference = customerRef
                }
            val invoice =
                SubscriptionInvoiceDAO.new {
                    this.subscriptionId = subscription.id
                    this.amount = plan.price
                    this.currency = plan.currency
                    this.status = InvoiceStatus.PENDING
                    this.periodStart = firstPeriodStart
                    this.periodEnd = end
                    this.providerReference = request.paymentReference
                    this.paidAt = null
                }
            notifySubscriptionEmailTx(
                userId,
                "Subscription pending activation",
                "Invoice ${invoice.id.value} for ${invoice.amount.toPlainString()} ${invoice.currency} " +
                    "is awaiting payment before your ${plan.name} subscription starts.",
            )
            AppMetrics.subscriptionsCreated.increment()
            subscription.toResponse(plan)
        }
    }

    suspend fun mySubscriptions(userId: String): List<SubscriptionResponse> =
        query {
            val subscriptions =
                SubscriptionDAO.find {
                    SubscriptionTable.userId eq userId.entityID(UserTable)
                }.toList()
            val plans = plansFor(subscriptions)
            subscriptions.map { it.toResponse(plans[it.planId.value]) }
        }

    suspend fun activate(
        subscriptionId: String,
        paymentReference: String,
        actorUserId: String? = null,
    ): SubscriptionResponse =
        query {
            if (paymentReference.isBlank()) throw ValidationException("paymentReference is required")
            val subscription =
                SubscriptionDAO.findById(subscriptionId)
                    ?: subscriptionId.throwNotFound("Subscription")
            if (subscription.status in listOf(SubscriptionStatus.CANCELED, SubscriptionStatus.EXPIRED)) {
                throw ValidationException("Subscription cannot be activated from ${subscription.status}")
            }
            val invoice =
                SubscriptionInvoiceDAO.find {
                    (SubscriptionInvoiceTable.subscriptionId eq subscription.id) and
                        (SubscriptionInvoiceTable.status inList listOf(InvoiceStatus.PENDING, InvoiceStatus.FAILED))
                }.orderBy(SubscriptionInvoiceTable.createdAt to SortOrder.DESC)
                    .firstOrNull() ?: throw ValidationException("No pending invoice for this subscription")
            if (!billing.applyPaidInvoiceTx(invoice.id.value, paymentReference)) {
                throw ValidationException("Invoice is already paid")
            }
            actorUserId?.let {
                AdminAudit.publish(
                    it,
                    "SUBSCRIPTION_ACTIVATED",
                    "SUBSCRIPTION",
                    subscription.id.value,
                    "Reference $paymentReference",
                )
            }
            val plan = SubscriptionPlanDAO.findById(subscription.planId.value)
            subscription.toResponse(plan)
        }

    suspend fun cancel(
        userId: String,
        subscriptionId: String,
    ): SubscriptionResponse =
        query {
            val subscription = SubscriptionDAO.findById(subscriptionId) ?: subscriptionId.throwNotFound("Subscription")
            if (subscription.userId.value != userId) throw ValidationException("Subscription not found")
            if (subscription.status !in
                listOf(SubscriptionStatus.PENDING, SubscriptionStatus.ACTIVE, SubscriptionStatus.PAST_DUE)
            ) {
                throw ValidationException("Subscription cannot be canceled from ${subscription.status}")
            }
            if (subscription.status == SubscriptionStatus.PENDING) {
                subscription.status = SubscriptionStatus.CANCELED
                subscription.cancelAtPeriodEnd = false
            } else {
                subscription.cancelAtPeriodEnd = true
            }
            subscription.toResponse(SubscriptionPlanDAO.findById(subscription.planId.value))
        }

    suspend fun updatePaymentMethod(
        userId: String,
        subscriptionId: String,
        request: UpdateSubscriptionPaymentMethodRequest,
    ): SubscriptionResponse {
        val rawMethod = request.paymentMethodReference?.trim()?.takeIf { it.isNotBlank() }
        val rawCustomer = request.providerCustomerReference?.trim()?.takeIf { it.isNotBlank() }
        if ((rawMethod == null) != (rawCustomer == null)) {
            throw ValidationException("Both paymentMethodReference and providerCustomerReference are required")
        }
        val (paymentMethodRef, customerRef) =
            if (rawMethod == null && rawCustomer == null) {
                null to null
            } else {
                verifyTokens(userId, rawMethod, rawCustomer)
            }
        return query {
            val subscription = SubscriptionDAO.findById(subscriptionId) ?: subscriptionId.throwNotFound("Subscription")
            if (subscription.userId.value != userId) throw ValidationException("Subscription not found")
            if (subscription.status in listOf(SubscriptionStatus.CANCELED, SubscriptionStatus.EXPIRED)) {
                throw ValidationException("Cannot update payment method for a ${subscription.status} subscription")
            }
            if (paymentMethodRef != null && customerRef != null) {
                ensureTokenNotBoundToAnotherUser(userId, paymentMethodRef, customerRef)
            }
            subscription.paymentMethodReference = paymentMethodRef
            subscription.providerCustomerReference = customerRef
            AdminAudit.publish(
                userId,
                "SUBSCRIPTION_PAYMENT_METHOD_UPDATED",
                "SUBSCRIPTION",
                subscription.id.value,
                if (paymentMethodRef == null) "Switched to manual renewal" else "Stored provider payment method updated",
            )
            subscription.toResponse(SubscriptionPlanDAO.findById(subscription.planId.value))
        }
    }

    suspend fun previewPlanChange(
        userId: String,
        subscriptionId: String,
        newPlanId: String,
    ): SubscriptionPlanChangePreviewResponse =
        query {
            val subscription = ownedSubscription(userId, subscriptionId)
            val currentPlan =
                SubscriptionPlanDAO.findById(subscription.planId.value)
                    ?: subscription.planId.value.throwNotFound("Subscription plan")
            val newPlan = SubscriptionPlanDAO.findById(newPlanId) ?: newPlanId.throwNotFound("Subscription plan")
            validatePlanChange(subscription, currentPlan, newPlan)
            val now = currentUtc()
            val proration = calculateProration(subscription, currentPlan, newPlan, now)
            SubscriptionPlanChangePreviewResponse(
                subscriptionId = subscription.id.value,
                currentPlanId = currentPlan.id.value,
                newPlanId = newPlan.id.value,
                currentPeriodEnd = subscription.currentPeriodEnd.toUtcString(),
                prorationCredit = Money.str(proration.oldCredit),
                proratedCharge = Money.str(proration.newCharge),
                amountDue = Money.str(proration.amountDue.max(BigDecimal.ZERO)),
                currency = currentPlan.currency,
                immediate = true,
                downgrade = proration.downgrade,
            )
        }

    suspend fun changePlan(
        userId: String,
        subscriptionId: String,
        request: ChangeSubscriptionPlanRequest,
    ): SubscriptionResponse =
        query {
            val subscription = ownedSubscription(userId, subscriptionId)
            val currentPlan =
                SubscriptionPlanDAO.findById(subscription.planId.value)
                    ?: subscription.planId.value.throwNotFound("Subscription plan")
            val newPlan = SubscriptionPlanDAO.findById(request.newPlanId) ?: request.newPlanId.throwNotFound("Subscription plan")
            validatePlanChange(subscription, currentPlan, newPlan)
            val now = currentUtc()
            val proration = calculateProration(subscription, currentPlan, newPlan, now)
            subscription.planId = newPlan.id
            subscription.cancelAtPeriodEnd = false
            var invoiceId: String? = null
            if (proration.amountDue > BigDecimal.ZERO) {
                val invoice =
                    SubscriptionInvoiceDAO.new {
                        this.subscriptionId = subscription.id
                        this.amount = proration.amountDue
                        this.currency = currentPlan.currency
                        this.status = InvoiceStatus.PENDING
                        this.periodStart = now
                        this.periodEnd = subscription.currentPeriodEnd
                        this.failureReason = "Prorated upgrade from ${currentPlan.name} to ${newPlan.name}"
                    }
                invoiceId = invoice.id.value
                notifySubscriptionEmailTx(
                    userId,
                    "Subscription upgrade invoice",
                    "Invoice ${invoice.id.value} for ${proration.amountDue.toPlainString()} ${currentPlan.currency} " +
                        "covers the prorated upgrade from ${currentPlan.name} to ${newPlan.name}.",
                )
            } else if (proration.amountDue < BigDecimal.ZERO) {
                creditProrationWalletTx(
                    userId = userId,
                    credit = proration.amountDue.negate().setScale(2, RoundingMode.HALF_UP),
                    subscriptionId = subscription.id.value,
                    note = "Proration credit for downgrade from ${currentPlan.name} to ${newPlan.name}",
                )
            }
            // Replace subscription-granted entitlements with the new plan's product.
            billing.replaceSubscriptionEntitlementTx(subscription.id.value, userId, newPlan.productId.value)
            AdminAudit.publish(
                userId,
                "SUBSCRIPTION_PLAN_CHANGED",
                "SUBSCRIPTION",
                subscription.id.value,
                "${currentPlan.name} -> ${newPlan.name}; proration due ${proration.amountDue.toPlainString()}" +
                    (invoiceId?.let { "; invoice $it" } ?: ""),
            )
            subscription.toResponse(newPlan)
        }

    suspend fun adminSubscriptions(
        limit: Int,
        offset: Int,
    ): PaginatedResponse<SubscriptionResponse> =
        query {
            val (total, rows) =
                SubscriptionTable.selectAll()
                    .orderBy(SubscriptionTable.createdAt to SortOrder.DESC)
                    .toPaginatedList(limit, offset) { SubscriptionDAO.wrapRow(it) }
            val plans = plansFor(rows)
            PaginatedResponse(
                data = rows.map { it.toResponse(plans[it.planId.value]) },
                metadata = PaginationMetadata(total, limit, offset),
            )
        }

    private fun plansFor(subscriptions: List<SubscriptionDAO>): Map<String, SubscriptionPlanDAO> {
        if (subscriptions.isEmpty()) return emptyMap()
        val planIds = subscriptions.map { it.planId }.distinct()
        return SubscriptionPlanDAO.find { SubscriptionPlanTable.id inList planIds }
            .associateBy { it.id.value }
    }

    /**
     * Renewal run for due subscriptions. Off-session charges paid via the configured
     * provider extend the period; failures move to PAST_DUE with retries and a grace
     * period. Without a stored payment method the invoice remains pending for manual
     * collection.
     */
    suspend fun runBilling(
        now: LocalDateTime = currentUtc(),
        actorUserId: String? = null,
    ): BillingRunResponse {
        val result = billing.run(now)
        actorUserId?.let {
            AdminAudit.publish(
                it,
                "SUBSCRIPTION_BILLING_RUN",
                "SUBSCRIPTION",
                null,
                "Created ${result.invoicesCreated}, paid ${result.invoicesPaid}, " +
                    "failed ${result.paymentFailures}, expired ${result.expired}, " +
                    "pending expired ${result.pendingExpired}",
            )
        }
        return BillingRunResponse(
            invoicesCreated = result.invoicesCreated,
            canceled = result.canceled,
            paid = result.invoicesPaid,
            failed = result.paymentFailures,
            expired = result.expired,
            pendingExpired = result.pendingExpired,
        )
    }

    suspend fun invoicesForUser(
        userId: String,
        subscriptionId: String,
    ): List<SubscriptionInvoiceResponse> =
        query {
            val subscription = SubscriptionDAO.findById(subscriptionId) ?: subscriptionId.throwNotFound("Subscription")
            if (subscription.userId.value != userId) throw ValidationException("Subscription not found")
            SubscriptionInvoiceTable.selectAll()
                .where { SubscriptionInvoiceTable.subscriptionId eq subscription.id }
                .orderBy(SubscriptionInvoiceTable.createdAt to SortOrder.DESC)
                .map { SubscriptionInvoiceDAO.wrapRow(it).toInvoiceResponse() }
        }

    suspend fun invoices(subscriptionId: String): List<SubscriptionInvoiceResponse> =
        query {
            SubscriptionInvoiceTable.selectAll()
                .where { SubscriptionInvoiceTable.subscriptionId eq subscriptionId.entityID(SubscriptionTable) }
                .orderBy(SubscriptionInvoiceTable.createdAt to SortOrder.DESC)
                .map { SubscriptionInvoiceDAO.wrapRow(it).toInvoiceResponse() }
        }

    private suspend fun verifyTokens(
        userId: String,
        rawMethod: String?,
        rawCustomer: String?,
    ): Pair<String?, String?> {
        val method = rawMethod?.trim()?.takeIf { it.isNotBlank() }
        val customer = rawCustomer?.trim()?.takeIf { it.isNotBlank() }
        if (method == null && customer == null) return null to null
        if (method == null || customer == null) {
            throw ValidationException("Both paymentMethodReference and providerCustomerReference are required")
        }
        if (!billing.verifyStoredPaymentMethod(userId, customer, method)) {
            throw ValidationException("Stored payment method could not be verified for this account")
        }
        return method to customer
    }

    private fun ensureTokenNotBoundToAnotherUser(
        userId: String,
        paymentMethodReference: String,
        providerCustomerReference: String,
    ) {
        val conflict =
            SubscriptionDAO.find {
                (SubscriptionTable.userId neq userId.entityID(UserTable)) and
                    (
                        (SubscriptionTable.paymentMethodReference eq paymentMethodReference) or
                            (SubscriptionTable.providerCustomerReference eq providerCustomerReference)
                    )
            }.any()
        if (conflict) throw ValidationException("Payment method is already bound to another account")
    }

    private fun ownedSubscription(
        userId: String,
        subscriptionId: String,
    ): SubscriptionDAO {
        val subscription = SubscriptionDAO.findById(subscriptionId) ?: subscriptionId.throwNotFound("Subscription")
        if (subscription.userId.value != userId) throw ValidationException("Subscription not found")
        return subscription
    }

    private fun validatePlanChange(
        subscription: SubscriptionDAO,
        currentPlan: SubscriptionPlanDAO,
        newPlan: SubscriptionPlanDAO,
    ) {
        if (subscription.status != SubscriptionStatus.ACTIVE) {
            throw ValidationException("Only active subscriptions can change plans")
        }
        if (!newPlan.isActive) throw ValidationException("Subscription plan is not active")
        if (newPlan.id.value == currentPlan.id.value) throw ValidationException("Subscription is already on this plan")
        if (!newPlan.currency.equals(currentPlan.currency, ignoreCase = true)) {
            throw ValidationException("New plan currency must match the current subscription currency")
        }
    }

    private fun calculateProration(
        subscription: SubscriptionDAO,
        currentPlan: SubscriptionPlanDAO,
        newPlan: SubscriptionPlanDAO,
        now: LocalDateTime,
    ): Proration {
        val totalSeconds = Duration.between(subscription.currentPeriodStart, subscription.currentPeriodEnd).seconds
        val remainingSeconds = Duration.between(now, subscription.currentPeriodEnd).seconds.coerceAtLeast(0)
        val ratio =
            if (totalSeconds <= 0) {
                BigDecimal.ZERO
            } else {
                BigDecimal.valueOf(remainingSeconds)
                    .divide(BigDecimal.valueOf(totalSeconds), 8, RoundingMode.HALF_UP)
            }
        val oldCredit = currentPlan.price.multiply(ratio).setScale(2, RoundingMode.HALF_UP)
        val newCharge = newPlan.price.multiply(ratio).setScale(2, RoundingMode.HALF_UP)
        val amountDue = newCharge.subtract(oldCredit).setScale(2, RoundingMode.HALF_UP)
        val downgrade = newPlan.price < currentPlan.price
        return Proration(oldCredit, newCharge, amountDue, downgrade)
    }

    private fun creditProrationWalletTx(
        userId: String,
        credit: BigDecimal,
        subscriptionId: String,
        note: String,
    ) {
        val userEntity = userId.entityID(UserTable)
        val account =
            WalletAccountDAO.find { WalletAccountTable.userId eq userEntity }
                .forUpdate()
                .firstOrNull()
                ?: WalletAccountDAO.new {
                    this.userId = userEntity
                    referralCode = uniqueReferralCodeTx()
                }
        account.creditBalance = account.creditBalance.add(credit).setScale(2, RoundingMode.HALF_UP)
        WalletLedgerDAO.new {
            this.userId = userEntity
            type = WalletEntryType.ADMIN_ADJUSTMENT
            creditDelta = credit
            referenceType = "SUBSCRIPTION"
            referenceId = subscriptionId
            this.note = note
        }
    }

    private fun uniqueReferralCodeTx(): String {
        repeat(10) {
            val code = UUID.randomUUID().toString().replace("-", "").take(10).uppercase()
            if (!WalletAccountDAO.find { WalletAccountTable.referralCode eq code }.any()) return code
        }
        throw ValidationException("Could not allocate a referral code")
    }

    private fun notifySubscriptionEmailTx(
        userId: String,
        subject: String,
        body: String,
    ) {
        val email = UserDAO.findById(userId)?.email?.takeIf { it.isNotBlank() } ?: return
        OutboxPublisher.enqueueTx("SUBSCRIPTION", userId, SendEmailEvent(to = email, subject = subject, body = body))
    }

    private fun periodEnd(
        start: LocalDateTime,
        interval: BillingInterval,
    ): LocalDateTime = if (interval == BillingInterval.YEAR) start.plusYears(1) else start.plusMonths(1)

    private fun SubscriptionPlanDAO.toPlanResponse() =
        SubscriptionPlanResponse(
            id = id.value,
            name = name,
            description = description,
            productId = productId.value,
            interval = interval,
            price = Money.str(price),
            currency = currency,
            trialDays = trialDays,
            isActive = isActive,
        )

    private fun SubscriptionDAO.toResponse(plan: SubscriptionPlanDAO?) =
        SubscriptionResponse(
            id = id.value,
            userId = userId.value,
            planId = planId.value,
            planName = plan?.name ?: planId.value,
            productId = plan?.productId?.value ?: "",
            status = status,
            startedAt = startedAt.toUtcString(),
            currentPeriodStart = currentPeriodStart.toUtcString(),
            currentPeriodEnd = currentPeriodEnd.toUtcString(),
            cancelAtPeriodEnd = cancelAtPeriodEnd,
            externalReference = externalReference,
            hasPaymentMethod = !paymentMethodReference.isNullOrBlank(),
            dunningAttempts = dunningAttempts,
            graceUntil = graceUntil?.toUtcString(),
        )

    private fun SubscriptionInvoiceDAO.toInvoiceResponse() =
        SubscriptionInvoiceResponse(
            id = id.value,
            subscriptionId = subscriptionId.value,
            amount = Money.str(amount),
            currency = currency,
            status = status,
            periodStart = periodStart.toUtcString(),
            periodEnd = periodEnd.toUtcString(),
            providerReference = providerReference,
            paidAt = paidAt?.toUtcString(),
            attemptCount = attemptCount,
            failureReason = failureReason,
            nextRetryAt = nextRetryAt?.toUtcString(),
            receiptNumber = if (status == InvoiceStatus.PAID) "RCPT-${id.value}" else null,
        )
}
