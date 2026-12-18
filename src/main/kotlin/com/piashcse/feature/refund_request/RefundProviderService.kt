package com.piashcse.feature.refund_request

import com.piashcse.constants.Message
import com.piashcse.constants.PaymentProvider
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.RefundMethod
import com.piashcse.constants.RefundStatus
import com.piashcse.constants.UserType
import com.piashcse.database.entities.*
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.model.request.UpdateRefundStatusRequest
import com.piashcse.service.payment.*
import com.piashcse.service.payment.PaymentGateway
import com.piashcse.utils.common.Money
import com.piashcse.utils.extension.*
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.ValidationException
import kotlinx.coroutines.CancellationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.neq
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Original-instrument refund execution and provider reconciliation.
 *
 * ORIGINAL refund semantics:
 * - manual/COD-only orders have no provider step and may be settled locally;
 * - a completed online payment requires a provider-side refund through the matching
 *   gateway; if that gateway/reference is unavailable we fail instead of silently
 *   marking the refund REFUNDED locally;
 * - provider failures are persisted as FAILED and can be retried/reissued;
 * - pending provider refunds stay open until provider confirmation / webhook.
 */
class RefundProviderService(
    private val gateway: PaymentGateway,
) {
    private val log = LoggerFactory.getLogger(RefundProviderService::class.java)

    data class ProviderRefundPlan(
        val providerReference: String,
        val amount: BigDecimal,
        val currency: String,
    )

    data class ProviderRefundResult(
        val providerRefundId: String?,
        val status: String?,
    )

    sealed interface ProviderRefundOutcome {
        /** No processor call is required (non-ORIGINAL method or manual/COD payment). */
        data object NoProviderStep : ProviderRefundOutcome

        /** A provider refund was already recorded / settled or was issued and accepted. */
        data class ProviderResult(
            val result: ProviderRefundResult,
        ) : ProviderRefundOutcome
    }

    private sealed interface Preparation {
        data object NoStep : Preparation

        data class Existing(
            val result: ProviderRefundResult,
        ) : Preparation

        data class Call(
            val plan: ProviderRefundPlan,
            val idempotencyKey: String,
        ) : Preparation
    }

    fun maxRefundableAmount(
        order: OrderDAO,
        orderItem: OrderItemDAO,
        quantity: Int,
    ): BigDecimal {
        // Use the discount actually persisted on this line. Applying the whole
        // order discount proportionally over-refunds ineligible lines and
        // under-refunds discounted ones when a coupon is item-scoped. Wallet
        // credit/gift-card amounts are payment instruments, not item discounts,
        // so they are subtracted from the cash-refund cap separately.
        val instrumentDiscount = order.walletDiscount.add(order.giftCardDiscount)
        val instrumentShare =
            if (order.subTotal > BigDecimal.ZERO) {
                Money.proportionalSplit(instrumentDiscount, orderItem.total, order.subTotal)
            } else {
                BigDecimal.ZERO.setScale(2)
            }
        val netItemTotal =
            orderItem.total
                .subtract(orderItem.discountAmount)
                .subtract(instrumentShare)
                .max(BigDecimal.ZERO)
        val unitNet = netItemTotal.divide(BigDecimal(orderItem.quantity), 4, RoundingMode.HALF_UP)
        return unitNet.multiply(BigDecimal(quantity)).setScale(2, RoundingMode.HALF_UP)
    }

    /**
     * Validates an ORIGINAL refund and, when a provider step is required, issues it.
     * Validation and the actor check run before the network call so an
     * unauthorized/invalid request never reaches the processor.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    suspend fun prepare(
        refundId: String,
        request: UpdateRefundStatusRequest,
        userId: String,
    ): ProviderRefundOutcome {
        if (request.status != RefundStatus.REFUNDED) return ProviderRefundOutcome.NoProviderStep

        val preparation =
            query {
                val refund =
                    RefundRequestDAO
                        .find { RefundRequestTable.id eq refundId.entityID(RefundRequestTable) }
                        .forUpdate()
                        .firstOrNull() ?: return@query Preparation.NoStep
                requireActor(refund, userId)
                // Money authority must be checked before the provider call. A
                // seller may approve/ship a refund but only an admin may move
                // the actual money.
                requireMoneyAuthority(userId)
                if (refund.status == RefundStatus.REFUNDED) return@query Preparation.NoStep
                if (!canTransitionTo(refund.status, request.status)) return@query Preparation.NoStep

                // Serialize shipping-refund reservations on the order row.
                val order =
                    OrderDAO
                        .find { OrderTable.id eq refund.orderId }
                        .forUpdate()
                        .firstOrNull()
                        ?: throw ValidationException(Message.Orders.NOT_FOUND)
                val orderItem =
                    OrderItemDAO.findById(refund.orderItemId.value)
                        ?: throw ValidationException(Message.Refunds.ITEM_NOT_FOUND)
                if (refund.status == RefundStatus.APPROVED &&
                    !orderItem.isDigital &&
                    !request.forceWithoutReturn
                ) {
                    throw ValidationException(
                        "Mark the return as shipped before refunding, or set forceWithoutReturn for a kept/damaged item",
                    )
                }
                val maxRefundAmount = maxRefundableAmount(order, orderItem, refund.quantity)
                validateAmounts(order, orderItem, refund.quantity, request, maxRefundAmount, refundId)
                if (request.refundAmount == null && refund.refundAmount == null) {
                    // Fail before the provider call: updateRefundStatus would
                    // otherwise reject the same request after money has moved.
                    throw ValidationException(Message.Refunds.REFUND_AMOUNT_REQUIRED)
                }

                val method = request.refundMethod ?: refund.refundMethod
                if (method != RefundMethod.ORIGINAL) return@query Preparation.NoStep

                // A previously issued provider refund must not be issued twice. A
                // FAILED provider refund is the only state that is reissued.
                val existingId = refund.providerRefundId
                val existingStatus = refund.providerRefundStatus
                if (existingId != null && !ProviderRefundState.isFailed(existingStatus)) {
                    return@query Preparation.Existing(
                        ProviderRefundResult(
                            providerRefundId = existingId,
                            status = existingStatus ?: ProviderRefundState.SUCCEEDED,
                        ),
                    )
                }

                val completedPayments =
                    PaymentDAO
                        .find {
                            (PaymentTable.orderId eq refund.orderId) and
                                (PaymentTable.status eq PaymentStatus.COMPLETED)
                        }.orderBy(PaymentTable.createdAt to SortOrder.DESC)
                        .toList()
                // Manual/COD rows are out-of-band instruments: never select them for a
                // provider refund, and never let a Stripe/other provider reference be
                // refunded by a different or unconfigured gateway.
                val onlinePayments =
                    completedPayments.filter { it.provider != PaymentProvider.MANUAL }
                val eligible =
                    onlinePayments.firstOrNull { payment ->
                        val reference = payment.providerReference
                        payment.provider == gateway.provider &&
                            reference != null &&
                            gateway.ownsProviderReference(reference)
                    }
                if (onlinePayments.isNotEmpty() && eligible == null) {
                    throw ValidationException(
                        "Original-instrument refund requires the payment provider that captured this order; " +
                            "the configured gateway cannot refund the completed payment",
                    )
                }
                if (eligible == null) {
                    // COD / bank-transfer (manual) orders have no provider step.
                    return@query Preparation.NoStep
                }
                val providerReference =
                    eligible.providerReference
                        ?: throw ValidationException("Completed payment has no provider reference")
                val refundAmount = request.refundAmount ?: refund.refundAmount ?: maxRefundAmount
                val amount =
                    refundAmount
                        .add(request.refundShippingAmount ?: refund.shippingRefund)
                        .add(request.refundTaxAmount ?: refund.taxRefund)
                        .setScale(2, RoundingMode.HALF_UP)
                if (amount > eligible.amount) {
                    throw ValidationException(
                        "Refund amount ${amount.toPlainString()} exceeds captured payment amount " +
                            eligible.amount.toPlainString(),
                    )
                }

                // Persist the attempt marker AND requested amounts before the network
                // call so shipping/tax reservations are held while the provider is
                // processing and an early webhook can identify this attempt. If the
                // process fails after money moves, a retry reuses the same gateway
                // idempotency key or reconciles the persisted provider id.
                request.refundAmount?.let { refund.refundAmount = it }
                request.refundShippingAmount?.let { refund.shippingRefund = it }
                request.refundTaxAmount?.let { refund.taxRefund = it }
                request.refundMethod?.let { refund.refundMethod = it }
                refund.providerRefundStatus = ProviderRefundState.PROCESSING
                val idempotencyKey =
                    if (ProviderRefundState.isFailed(existingStatus)) {
                        "refund:$refundId:retry:${existingId ?: "0"}"
                    } else {
                        "refund:$refundId"
                    }
                Preparation.Call(
                    ProviderRefundPlan(
                        providerReference = providerReference,
                        amount = amount,
                        currency = order.currency,
                    ),
                    idempotencyKey,
                )
            }

        return when (preparation) {
            Preparation.NoStep -> ProviderRefundOutcome.NoProviderStep
            is Preparation.Existing ->
                ProviderRefundOutcome.ProviderResult(preparation.result)
            is Preparation.Call -> {
                val result =
                    try {
                        gateway.refund(
                            preparation.plan.providerReference,
                            preparation.plan.amount,
                            preparation.plan.currency,
                            preparation.idempotencyKey,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        persistProviderOutcome(
                            refundId,
                            providerRefundId = null,
                            status = ProviderRefundState.FAILED,
                            failure = true,
                        )
                        throw ValidationException("Provider refund failed: ${e.message ?: "gateway error"}")
                    }
                val normalizedStatus = ProviderRefundState.normalize(result.status) ?: ProviderRefundState.SUCCEEDED
                if (!result.success || ProviderRefundState.isFailed(result.status)) {
                    persistProviderOutcome(
                        refundId,
                        result.providerRefundId,
                        ProviderRefundState.FAILED,
                        failure = true,
                    )
                    throw ValidationException(result.message ?: "Provider refund failed")
                }
                // Persist the provider id/status immediately (before the caller's
                // final status update) so early refund webhooks can reconcile it.
                persistProviderOutcome(refundId, result.providerRefundId, normalizedStatus)
                ProviderRefundOutcome.ProviderResult(
                    ProviderRefundResult(
                        providerRefundId = result.providerRefundId,
                        status = normalizedStatus,
                    ),
                )
            }
        }
    }

    private suspend fun persistProviderOutcome(
        refundId: String,
        providerRefundId: String?,
        status: String,
        failure: Boolean = false,
    ) {
        query {
            val refund =
                RefundRequestDAO
                    .find { RefundRequestTable.id eq refundId.entityID(RefundRequestTable) }
                    .forUpdate()
                    .firstOrNull() ?: return@query
            if (!providerRefundId.isNullOrBlank()) {
                val duplicate =
                    RefundRequestDAO
                        .find {
                            (RefundRequestTable.providerRefundId eq providerRefundId) and
                                (RefundRequestTable.id neq refund.id)
                        }.firstOrNull()
                if (duplicate != null) {
                    log.error(
                        "ALERT provider refund id $providerRefundId already linked to refund ${duplicate.id.value}; " +
                            "refusing to link it to $refundId",
                    )
                    refund.providerRefundStatus = ProviderRefundState.FAILED
                    return@query
                }
                refund.providerRefundId = providerRefundId
            }
            refund.providerRefundStatus =
                if (failure) ProviderRefundState.FAILED else ProviderRefundState.normalize(status) ?: status.take(50)
        }
    }

    private fun requireUser(userId: String): UserDAO = UserDAO.findById(userId) ?: throw ValidationException(Message.Errors.NOT_FOUND)

    fun requireMoneyAuthority(userId: String) {
        if (requireUser(userId).userType == UserType.SELLER) {
            throw ForbiddenException("Only an administrator can mark a refund as paid")
        }
    }

    fun requireActor(
        refund: RefundRequestDAO,
        userId: String,
    ) {
        val user = requireUser(userId)
        val isAdmin = user.userType == UserType.ADMIN || user.userType == UserType.SUPER_ADMIN
        val seller = findSellerByUserId(userId)
        if (!isAdmin && seller == null) {
            throw ForbiddenException(Message.Errors.FORBIDDEN)
        }
        if (seller != null) {
            val order =
                OrderDAO.findById(refund.orderId.value)
                    ?: throw ValidationException(Message.Orders.NOT_FOUND)
            val orderShopId = order.shopId?.value
            if (orderShopId == null || !sellerOwnsShop(seller, orderShopId)) {
                throw ForbiddenException(Message.Errors.FORBIDDEN)
            }
        }
    }

    fun validateAmounts(
        order: OrderDAO,
        orderItem: OrderItemDAO,
        refundQuantity: Int,
        request: UpdateRefundStatusRequest,
        maxRefundAmount: BigDecimal,
        excludeRefundId: String? = null,
    ) {
        request.refundShippingAmount?.let { amount ->
            // Reserve shipping refunds across every live status (and REFUNDED), not
            // just already-paid rows, so concurrent approvals cannot overspend it.
            val reservedShippingRows =
                if (excludeRefundId == null) {
                    RefundRequestDAO.find {
                        (RefundRequestTable.orderId eq order.id) and
                            (RefundRequestTable.status inList RESERVED_STATUSES)
                    }
                } else {
                    RefundRequestDAO.find {
                        (RefundRequestTable.orderId eq order.id) and
                            (RefundRequestTable.status inList RESERVED_STATUSES) and
                            (RefundRequestTable.id neq excludeRefundId.entityID(RefundRequestTable))
                    }
                }
            val alreadyReservedShipping =
                reservedShippingRows.fold(BigDecimal.ZERO) { acc, row -> acc.add(row.shippingRefund) }
            val remainingShipping = order.shippingCost.subtract(alreadyReservedShipping).max(BigDecimal.ZERO)
            if (amount < BigDecimal.ZERO || amount > remainingShipping) {
                throw ValidationException("Shipping refund cannot exceed the remaining order shipping cost")
            }
        }
        request.refundTaxAmount?.let { amount ->
            // Inclusive lines already contain tax in the item total; a separate tax refund would double-pay.
            if (orderItem.taxInclusive && amount > BigDecimal.ZERO) {
                throw ValidationException("Tax-inclusive items cannot be given a separate tax refund")
            }
            val itemTaxShare =
                if (orderItem.taxInclusive || orderItem.quantity == 0) {
                    BigDecimal.ZERO
                } else {
                    orderItem.taxAmount
                        .multiply(BigDecimal(refundQuantity))
                        .divide(BigDecimal(orderItem.quantity), 2, RoundingMode.HALF_UP)
                }
            val reservedTaxRows =
                if (excludeRefundId == null) {
                    RefundRequestDAO.find {
                        (RefundRequestTable.orderItemId eq orderItem.id) and
                            (RefundRequestTable.status inList RESERVED_STATUSES)
                    }
                } else {
                    RefundRequestDAO.find {
                        (RefundRequestTable.orderItemId eq orderItem.id) and
                            (RefundRequestTable.status inList RESERVED_STATUSES) and
                            (RefundRequestTable.id neq excludeRefundId.entityID(RefundRequestTable))
                    }
                }
            val alreadyRefundedTax =
                reservedTaxRows.fold(BigDecimal.ZERO) { acc, row -> acc.add(row.taxRefund) }
            if (amount < BigDecimal.ZERO || amount > itemTaxShare.subtract(alreadyRefundedTax).max(BigDecimal.ZERO)) {
                throw ValidationException("Tax refund cannot exceed the remaining tax on this item")
            }
        }
        request.refundAmount?.let { amount ->
            if (amount <= BigDecimal.ZERO || amount.stripTrailingZeros().scale() > 2) {
                throw ValidationException(Message.Refunds.AMOUNT_EXCEEDS_ITEM_TOTAL)
            }
            if (amount < BigDecimal("0.01")) {
                throw ValidationException("Refund amount must be at least 0.01")
            }
            if (amount > maxRefundAmount) {
                throw ValidationException(Message.Refunds.AMOUNT_EXCEEDS_ITEM_TOTAL)
            }
        }
    }

    fun canTransitionTo(
        current: RefundStatus,
        target: RefundStatus,
    ): Boolean = RefundStatus.canTransitionTo(current, target)

    suspend fun reconcile(
        providerRefundId: String,
        status: String,
        amount: BigDecimal?,
        currency: String? = null,
    ): Boolean =
        query {
            val refund =
                RefundRequestDAO
                    .find { RefundRequestTable.providerRefundId eq providerRefundId }
                    .forUpdate()
                    .firstOrNull()
                    ?: bindProcessingRefund(providerRefundId, amount)
                    ?: return@query false
            val normalized = ProviderRefundState.normalize(status) ?: status.lowercase().take(50)

            if (currency != null && !refund.currency.equals(currency, ignoreCase = true)) {
                refund.providerRefundStatus = ProviderRefundState.CURRENCY_MISMATCH
                log.error(
                    "ALERT refund $providerRefundId currency mismatch: local=${refund.currency}, provider=$currency",
                )
                return@query true
            }
            if (ProviderRefundState.isFailed(status)) {
                // Failed provider refund stays local-open; admin retry/reissue is allowed.
                refund.providerRefundStatus = ProviderRefundState.FAILED
                return@query true
            }
            if (ProviderRefundState.isPending(status)) {
                refund.providerRefundStatus = ProviderRefundState.PENDING
                return@query true
            }
            if (!ProviderRefundState.isSettled(status)) {
                refund.providerRefundStatus = normalized
                return@query true
            }

            refund.providerRefundStatus = ProviderRefundState.SUCCEEDED
            if (refund.status == RefundStatus.REFUNDED) return@query true

            val order =
                OrderDAO
                    .find { OrderTable.id eq refund.orderId }
                    .forUpdate()
                    .firstOrNull()
                    ?: throw ValidationException(Message.Orders.NOT_FOUND)
            val orderItem =
                OrderItemDAO.findById(refund.orderItemId.value)
                    ?: throw ValidationException(Message.Refunds.ITEM_NOT_FOUND)
            val maxRefundAmount = maxRefundableAmount(order, orderItem, refund.quantity)
            val refundAmount = refund.refundAmount ?: maxRefundAmount
            val expected =
                refundAmount.add(refund.shippingRefund).add(refund.taxRefund).setScale(2, RoundingMode.HALF_UP)
            if (amount != null && amount.setScale(2, RoundingMode.HALF_UP).compareTo(expected) != 0) {
                refund.providerRefundStatus = ProviderRefundState.AMOUNT_MISMATCH
                log.error(
                    "ALERT refund $providerRefundId amount mismatch: expected=${expected.toPlainString()}, " +
                        "provider=${amount.toPlainString()}",
                )
                return@query true
            }
            if (refund.refundMethod == null) refund.refundMethod = RefundMethod.ORIGINAL
            refund.refundAmount = refundAmount
            val fromStatus = refund.status
            refund.status = RefundStatus.REFUNDED
            refund.resolvedAt = currentUtc()
            RefundEffects.applyRefunded(refund, order, orderItem, maxRefundAmount)
            eventFor(refund, fromStatus.name, RefundStatus.REFUNDED.name)
            true
        }

    /**
     * Binds an early provider webhook to an in-flight attempt whose provider id was
     * returned by the gateway but not yet committed locally. This narrows the race
     * window; if no unique attempt matches, reconciliation stays retryable.
     */
    private fun bindProcessingRefund(
        providerRefundId: String,
        amount: BigDecimal?,
    ): RefundRequestDAO? {
        val candidates =
            RefundRequestDAO
                .find {
                    RefundRequestTable.providerRefundId.isNull() and
                        (RefundRequestTable.providerRefundStatus eq ProviderRefundState.PROCESSING)
                }.toList()
                .filter { refund ->
                    if (amount == null) {
                        true
                    } else {
                        val expected =
                            refund.refundAmount
                                ?.add(refund.shippingRefund)
                                ?.add(refund.taxRefund)
                                ?.setScale(2, RoundingMode.HALF_UP)
                        expected != null && expected.compareTo(amount.setScale(2, RoundingMode.HALF_UP)) == 0
                    }
                }
        if (candidates.size != 1) return null
        val candidateId = candidates.single().id
        val locked =
            RefundRequestDAO
                .find { RefundRequestTable.id eq candidateId }
                .forUpdate()
                .firstOrNull() ?: return null
        if (locked.providerRefundId != null) return null
        locked.providerRefundId = providerRefundId
        return locked
    }

    private companion object {
        val RESERVED_STATUSES =
            listOf(RefundStatus.PENDING, RefundStatus.APPROVED, RefundStatus.SHIPPED, RefundStatus.REFUNDED)
    }
}
