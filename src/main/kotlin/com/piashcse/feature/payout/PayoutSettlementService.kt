package com.piashcse.feature.payout

import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.PayoutStatus
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.PayoutRequestDAO
import com.piashcse.database.entities.PayoutRequestTable
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SellerPayoutDAO
import com.piashcse.database.entities.SellerPayoutTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.AdminAudit
import com.piashcse.event.OutboxAggregate
import com.piashcse.event.OutboxPublisher
import com.piashcse.event.PayoutStatusChangedEvent
import com.piashcse.feature.seller.PayoutLedger
import com.piashcse.service.AppMetrics
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.validator.ConflictException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import java.math.BigDecimal

/** Payout request transitions and individual payout settlement. */
internal object PayoutSettlementService {
    private data class TransitionResult(
        val response: PayoutRequestResponse,
        val changed: Boolean,
    )

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    suspend fun transitionRequest(
        requestId: String,
        target: PayoutStatus,
        reason: String? = null,
        actorId: String? = null,
        payoutMethod: String? = null,
        transferReference: String? = null,
    ): PayoutRequestResponse {
        val result =
            query {
                val request =
                    PayoutRequestDAO.find { PayoutRequestTable.id eq requestId.entityID(PayoutRequestTable) }
                        .forUpdate()
                        .firstOrNull() ?: requestId.throwNotFound("Payout request")
                val current = request.status
                if (current == target.name) {
                    return@query TransitionResult(
                        payoutRequestResponses(listOf(request), includeSellerEmail = true).single(),
                        changed = false,
                    )
                }
                val allowed =
                    when (current) {
                        PayoutStatus.REQUESTED.name -> setOf(PayoutStatus.APPROVED.name, PayoutStatus.REJECTED.name)
                        PayoutStatus.APPROVED.name -> setOf(PayoutStatus.PAID.name, PayoutStatus.REJECTED.name)
                        else -> emptySet()
                    }
                if (target.name !in allowed) {
                    throw ConflictException("Payout request $requestId cannot change from $current to ${target.name}")
                }

                val rows =
                    SellerPayoutDAO.find { SellerPayoutTable.payoutRequestId eq request.id }
                        .forUpdate()
                        .toList()
                val orders =
                    if (rows.isEmpty()) {
                        emptyMap()
                    } else {
                        OrderDAO.find {
                            OrderTable.id inList rows.map { it.orderId }.distinct()
                        }.associateBy { it.id.value }
                    }
                var reconciled = false
                rows.forEach { row ->
                    val order = orders[row.orderId.value]
                    val invalid =
                        row.status == PayoutStatus.REFUNDED.name ||
                            row.payoutAmount <= BigDecimal.ZERO ||
                            order == null ||
                            order.status == OrderStatus.CANCELED ||
                            order.paymentStatus != PaymentStatus.COMPLETED
                    if (invalid) {
                        reconciled = true
                        if (row.status != PayoutStatus.REFUNDED.name) {
                            row.status = PayoutStatus.REFUNDED.name
                            row.rejectionReason = row.rejectionReason?.takeIf { it.isNotBlank() } ?: "Order canceled or refunded"
                        }
                        row.payoutAmount = BigDecimal.ZERO.setScale(2)
                        PayoutLedger.detachFromRequestTx(row)
                    }
                }
                val activeRows =
                    rows.filter {
                        it.payoutRequestId?.value == request.id.value &&
                            it.status != PayoutStatus.REFUNDED.name &&
                            it.payoutAmount > BigDecimal.ZERO
                    }
                val attachedTotal =
                    activeRows.fold(BigDecimal.ZERO) { acc, row -> acc.add(row.payoutAmount) }
                if (attachedTotal > request.amount) {
                    throw ConflictException("Payout request total exceeds its attached rows")
                }
                if (attachedTotal < request.amount) {
                    if (!reconciled && activeRows.isNotEmpty()) {
                        throw ConflictException("Payout request total does not match its attached rows")
                    }
                    request.amount = attachedTotal.setScale(2)
                    reconciled = true
                }

                val now = currentUtc()
                when (target) {
                    PayoutStatus.APPROVED -> {
                        if (activeRows.isEmpty()) throw ConflictException("Payout request has no payable rows")
                        activeRows.forEach { row ->
                            if (row.status == PayoutStatus.REQUESTED.name || row.status == PayoutStatus.PENDING.name) {
                                row.status = PayoutStatus.APPROVED.name
                                row.approvedAt = now
                            }
                        }
                    }
                    PayoutStatus.PAID -> {
                        if (activeRows.isEmpty()) throw ConflictException("Payout request has no payable rows")
                        val notApproved =
                            activeRows.filter {
                                it.status != PayoutStatus.APPROVED.name && it.status != PayoutStatus.PAID.name
                            }
                        if (notApproved.isNotEmpty()) {
                            throw ConflictException("Payout request rows must be approved before payment")
                        }
                        activeRows.filter { it.status == PayoutStatus.APPROVED.name }.forEach { row ->
                            row.status = PayoutStatus.PAID.name
                            row.paidAt = now
                            PayoutLedger.recordPayoutPaidTx(row)
                        }
                    }
                    PayoutStatus.REJECTED -> {
                        if (activeRows.any { it.status == PayoutStatus.PAID.name }) {
                            throw ConflictException("Payout request contains already-paid rows and cannot be rejected")
                        }
                        activeRows.forEach { row ->
                            // Release the rows back to the seller's available balance.
                            row.rejectionReason = reason?.takeIf { it.isNotBlank() }
                            row.rejectedAt = now
                            row.status = PayoutStatus.PENDING.name
                            row.requestedAt = null
                            row.approvedAt = null
                            row.payoutRequestId = null
                        }
                        request.amount = BigDecimal.ZERO.setScale(2)
                    }
                    else -> Unit
                }
                request.status = target.name
                request.rejectionReason = if (target == PayoutStatus.REJECTED) reason?.takeIf { it.isNotBlank() } else null
                PayoutRequestMetadataStore.updateTx(request.id.value, request.sellerId.value) { meta ->
                    when (target) {
                        PayoutStatus.APPROVED ->
                            meta.copy(
                                payoutMethod = payoutMethod?.takeIf { it.isNotBlank() } ?: meta.payoutMethod,
                                approvedBy = actorId ?: meta.approvedBy,
                                approvedAt = meta.approvedAt ?: now,
                            )
                        PayoutStatus.PAID ->
                            meta.copy(
                                payoutMethod = payoutMethod?.takeIf { it.isNotBlank() } ?: meta.payoutMethod,
                                transferReference = transferReference?.takeIf { it.isNotBlank() } ?: meta.transferReference,
                                paidBy = actorId ?: meta.paidBy,
                                paidAt = meta.paidAt ?: now,
                            )
                        else -> meta
                    }
                }
                if (target == PayoutStatus.PAID) AppMetrics.payoutsPaid.increment()
                if (!actorId.isNullOrBlank()) {
                    AdminAudit.publish(
                        actorUserId = actorId,
                        action = "PAYOUT_${target.name}",
                        resourceType = "PAYOUT_REQUEST",
                        resourceId = request.id.value,
                        details =
                            buildString {
                                append("${request.currency} ${request.amount.toPlainString()} from $current to ${target.name}")
                                reason?.takeIf { it.isNotBlank() }?.let { append(" - $it") }
                                transferReference?.takeIf { it.isNotBlank() }?.let { append(" ref=$it") }
                            },
                    )
                }
                TransitionResult(
                    payoutRequestResponses(listOf(request), includeSellerEmail = true).single(),
                    changed = true,
                )
            }
        if (result.changed) publishPayoutEvent(result.response)
        return result.response
    }

    private suspend fun publishPayoutEvent(response: PayoutRequestResponse) {
        val sellerUserId = SellerDAO.findById(response.sellerId)?.userId?.value ?: return
        OutboxPublisher.enqueue(
            OutboxAggregate.PAYOUT,
            response.id,
            PayoutStatusChangedEvent(
                payoutRequestId = response.id,
                sellerId = response.sellerId,
                userId = sellerUserId,
                status = response.status,
                amount = response.amount.toBigDecimal(),
                currency = response.currency,
                reason = response.rejectionReason,
            ),
        )
    }

    suspend fun approveRequest(
        requestId: String,
        actorId: String? = null,
        payoutMethod: String? = null,
    ): PayoutRequestResponse = transitionRequest(requestId, PayoutStatus.APPROVED, actorId = actorId, payoutMethod = payoutMethod)

    suspend fun rejectRequest(
        requestId: String,
        reason: String?,
        actorId: String? = null,
    ): PayoutRequestResponse = transitionRequest(requestId, PayoutStatus.REJECTED, reason = reason, actorId = actorId)

    suspend fun payRequest(
        requestId: String,
        actorId: String? = null,
        payoutMethod: String? = null,
        transferReference: String? = null,
    ): PayoutRequestResponse =
        transitionRequest(
            requestId,
            PayoutStatus.PAID,
            actorId = actorId,
            payoutMethod = payoutMethod,
            transferReference = transferReference,
        )

    suspend fun markPaid(
        payoutId: String,
        actorId: String?,
    ) = query {
        val payout =
            SellerPayoutDAO.find { SellerPayoutTable.id eq payoutId.entityID(SellerPayoutTable) }
                .forUpdate()
                .firstOrNull() ?: payoutId.throwNotFound("Payout")
        if (payout.status == PayoutStatus.PAID.name) return@query payout.toPayoutResponse()
        if (payout.status != PayoutStatus.APPROVED.name) {
            throw ConflictException("Payout must be approved before it can be paid (current: ${payout.status})")
        }
        val order = OrderDAO.findById(payout.orderId.value)
        if (order == null ||
            order.status == OrderStatus.CANCELED ||
            order.paymentStatus != PaymentStatus.COMPLETED
        ) {
            payout.status = PayoutStatus.REFUNDED.name
            payout.payoutAmount = BigDecimal.ZERO.setScale(2)
            payout.rejectionReason = "Order canceled or refunded"
            PayoutLedger.detachFromRequestTx(payout)
            throw ConflictException("Cannot pay a payout for a canceled or refunded order")
        }
        if (payout.payoutAmount <= BigDecimal.ZERO) {
            payout.status = PayoutStatus.REFUNDED.name
            PayoutLedger.detachFromRequestTx(payout)
            throw ConflictException("Payout amount is zero and cannot be paid")
        }
        val now = currentUtc()
        payout.status = PayoutStatus.PAID.name
        payout.paidAt = now
        PayoutLedger.recordPayoutPaidTx(payout)
        AppMetrics.payoutsPaid.increment()
        payout.payoutRequestId?.let { requestId ->
            val request = PayoutRequestDAO.findById(requestId.value)
            if (request != null) {
                PayoutRequestMetadataStore.updateTx(request.id.value, request.sellerId.value) { meta ->
                    meta.copy(paidBy = actorId ?: meta.paidBy, paidAt = meta.paidAt ?: now)
                }
                val remaining =
                    SellerPayoutDAO.find {
                        (SellerPayoutTable.payoutRequestId eq requestId) and
                            (SellerPayoutTable.status neq PayoutStatus.PAID.name)
                    }.count()
                if (remaining == 0L) {
                    request.status = PayoutStatus.PAID.name
                }
            }
        }
        if (!actorId.isNullOrBlank()) {
            AdminAudit.publish(
                actorUserId = actorId,
                action = "PAYOUT_MARKED_PAID",
                resourceType = "PAYOUT",
                resourceId = payoutId,
                details = "${payout.currency} ${payout.payoutAmount.toPlainString()}",
            )
        }
        payout.toPayoutResponse()
    }

    suspend fun approve(
        payoutId: String,
        actorId: String? = null,
    ) = query {
        val payout =
            SellerPayoutDAO.find { SellerPayoutTable.id eq payoutId.entityID(SellerPayoutTable) }
                .forUpdate()
                .firstOrNull() ?: payoutId.throwNotFound("Payout")
        if (payout.status == PayoutStatus.APPROVED.name) return@query payout.toPayoutResponse()
        if (payout.status != PayoutStatus.REQUESTED.name) {
            throw ConflictException("Payout $payoutId cannot be approved from status ${payout.status}")
        }
        val order = OrderDAO.findById(payout.orderId.value)
        if (order == null ||
            order.status == OrderStatus.CANCELED ||
            order.paymentStatus != PaymentStatus.COMPLETED ||
            payout.payoutAmount <= BigDecimal.ZERO
        ) {
            payout.status = PayoutStatus.REFUNDED.name
            payout.payoutAmount = BigDecimal.ZERO.setScale(2)
            PayoutLedger.detachFromRequestTx(payout)
            throw ConflictException("Payout $payoutId cannot be approved for a canceled or refunded order")
        }
        val now = currentUtc()
        payout.status = PayoutStatus.APPROVED.name
        payout.approvedAt = now
        payout.payoutRequestId?.let { requestId ->
            val request = PayoutRequestDAO.findById(requestId.value)
            if (request != null) {
                if (request.status == PayoutStatus.REQUESTED.name) {
                    request.status = PayoutStatus.APPROVED.name
                }
                PayoutRequestMetadataStore.updateTx(request.id.value, request.sellerId.value) { meta ->
                    meta.copy(approvedBy = actorId ?: meta.approvedBy, approvedAt = meta.approvedAt ?: now)
                }
            }
        }
        if (!actorId.isNullOrBlank()) {
            AdminAudit.publish(
                actorUserId = actorId,
                action = "PAYOUT_APPROVED",
                resourceType = "PAYOUT",
                resourceId = payoutId,
                details = "${payout.currency} ${payout.payoutAmount.toPlainString()}",
            )
        }
        payout.toPayoutResponse()
    }

    suspend fun reject(
        payoutId: String,
        reason: String?,
        actorId: String? = null,
    ) = query {
        val payout =
            SellerPayoutDAO.find { SellerPayoutTable.id eq payoutId.entityID(SellerPayoutTable) }
                .forUpdate()
                .firstOrNull() ?: payoutId.throwNotFound("Payout")
        if (payout.status == PayoutStatus.REJECTED.name) return@query payout.toPayoutResponse()
        if (payout.status !in listOf(PayoutStatus.REQUESTED.name, PayoutStatus.APPROVED.name)) {
            throw ConflictException("Payout $payoutId cannot be rejected from status ${payout.status}")
        }
        val requestId = payout.payoutRequestId
        val now = currentUtc()
        payout.rejectedAt = now
        payout.rejectionReason = reason?.takeIf { it.isNotBlank() }
        payout.status = PayoutStatus.PENDING.name
        payout.requestedAt = null
        payout.approvedAt = null
        payout.payoutRequestId = null
        if (requestId != null) {
            val request = PayoutRequestDAO.findById(requestId.value)
            if (request != null) {
                val remaining =
                    SellerPayoutDAO.find {
                        (SellerPayoutTable.payoutRequestId eq requestId) and
                            (SellerPayoutTable.id neq payout.id) and
                            (SellerPayoutTable.status neq PayoutStatus.REFUNDED.name)
                    }.toList()
                val remainingSum =
                    remaining.fold(BigDecimal.ZERO) { acc, row -> acc.add(row.payoutAmount) }.max(BigDecimal.ZERO)
                request.amount = remainingSum.setScale(2)
                if (remaining.isEmpty() || remainingSum <= BigDecimal.ZERO) {
                    request.status = PayoutStatus.REJECTED.name
                    request.rejectionReason = reason?.takeIf { it.isNotBlank() }
                }
            }
        }
        if (!actorId.isNullOrBlank()) {
            AdminAudit.publish(
                actorUserId = actorId,
                action = "PAYOUT_REJECTED",
                resourceType = "PAYOUT",
                resourceId = payoutId,
                details = reason?.takeIf { it.isNotBlank() },
            )
        }
        payout.toPayoutResponse()
    }
}
