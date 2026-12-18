package com.piashcse.feature.fraud

import com.piashcse.constants.ChargebackStatus
import com.piashcse.constants.PaymentProvider
import com.piashcse.constants.PaymentStatus
import com.piashcse.database.entities.ChargebackDAO
import com.piashcse.database.entities.ChargebackTable
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.PaymentDAO
import com.piashcse.database.entities.PaymentTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.database.entities.isResolved
import com.piashcse.feature.refund_request.RefundEffects
import com.piashcse.service.payment.GatewayDisputeUpdate
import com.piashcse.utils.common.DateTimes
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.common.Money
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.db.isUniqueViolation
import com.piashcse.utils.extension.applyCreatedRange
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.readQuery
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.ValidationException
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode

@Serializable
data class ChargebackRequest(
    val paymentId: String,
    val providerDisputeId: String? = null,
    @Contextual val amount: BigDecimal? = null,
    val reason: String? = null,
    val evidenceDueAt: String? = null,
    val evidenceUrl: String? = null,
)

@Serializable
data class ChargebackUpdateRequest(
    val status: ChargebackStatus,
    val outcome: String? = null,
    val reason: String? = null,
    val evidenceUrl: String? = null,
)

@Serializable
data class ChargebackResponse(
    val id: String,
    val paymentId: String,
    val orderId: String,
    val providerDisputeId: String?,
    val amount: String,
    val currency: String,
    val status: ChargebackStatus,
    val reason: String?,
    val outcome: String?,
    val evidenceDueAt: String?,
    val evidenceUrl: String? = null,
    val openedAt: String,
    val resolvedAt: String?,
    val createdAt: String?,
)

class ChargebackService {
    private val log = LoggerFactory.getLogger(ChargebackService::class.java)

    suspend fun list(
        limit: Int,
        offset: Int,
        status: ChargebackStatus? = null,
        dueBefore: java.time.Instant? = null,
        openedFrom: java.time.Instant? = null,
        openedTo: java.time.Instant? = null,
    ): PaginatedResponse<ChargebackResponse> =
        readQuery {
            ChargebackTable.selectAll()
                .also { query ->
                    status?.let { query.andWhere { ChargebackTable.status eq it } }
                    dueBefore?.let { date ->
                        query.andWhere {
                            ChargebackTable.evidenceDueAt lessEq
                                java.time.LocalDateTime.ofInstant(date, java.time.ZoneOffset.UTC)
                        }
                    }
                    query.applyCreatedRange(ChargebackTable.openedAt, openedFrom, openedTo)
                }
                .orderBy(ChargebackTable.evidenceDueAt to SortOrder.ASC)
                .toPaginatedResponse(limit, offset) { ChargebackDAO.wrapRow(it).toResponse() }
        }

    suspend fun attachEvidence(
        id: String,
        evidenceUrl: String,
    ): ChargebackResponse =
        query {
            val chargeback =
                ChargebackDAO.find { ChargebackTable.id eq id.entityID(ChargebackTable) }
                    .forUpdate()
                    .firstOrNull() ?: id.throwNotFound("Chargeback")
            if (chargeback.isResolved()) {
                throw ValidationException("Cannot attach evidence to a resolved chargeback")
            }
            chargeback.evidenceUrl = validateEvidenceUrl(evidenceUrl)
            chargeback.toResponse()
        }

    suspend fun get(id: String): ChargebackResponse =
        readQuery {
            val chargeback = ChargebackDAO.findById(id) ?: id.throwNotFound("Chargeback")
            chargeback.toResponse()
        }

    suspend fun create(request: ChargebackRequest): ChargebackResponse =
        try {
            query { createTx(request) }
        } catch (e: Exception) {
            // Concurrent provider ingestion may race the partial unique index on
            // provider_dispute_id; return the winner idempotently.
            val disputeId = request.providerDisputeId?.takeIf { it.isNotBlank() }
            if (e.isUniqueViolation() && disputeId != null) {
                query {
                    ChargebackDAO.find { ChargebackTable.providerDisputeId eq disputeId }
                        .firstOrNull()?.toResponse()
                        ?: throw e
                }
            } else {
                throw e
            }
        }

    /** Must run inside a transaction. Locks the payment row before opening a dispute. */
    fun createTx(request: ChargebackRequest): ChargebackResponse {
        val payment =
            PaymentDAO.find { PaymentTable.id eq request.paymentId.entityID(PaymentTable) }
                .forUpdate()
                .firstOrNull() ?: request.paymentId.throwNotFound("Payment")
        val disputeId = request.providerDisputeId?.takeIf { it.isNotBlank() }
        if (disputeId != null) {
            val existing =
                ChargebackDAO.find { ChargebackTable.providerDisputeId eq disputeId }
                    .forUpdate()
                    .firstOrNull()
            if (existing != null) {
                if (existing.paymentId.value != payment.id.value) {
                    throw ValidationException("Chargeback already recorded for dispute $disputeId")
                }
                return existing.toResponse()
            }
        }
        if (payment.status == PaymentStatus.REFUNDED) {
            throw ValidationException("Cannot open a chargeback on a refunded payment")
        }
        val amount = (request.amount ?: payment.amount).setScale(2, RoundingMode.HALF_UP)
        if (amount <= BigDecimal.ZERO) throw ValidationException("Chargeback amount must be positive")
        if (amount > payment.amount) throw ValidationException("Chargeback amount cannot exceed the payment amount")
        val evidenceUrl = request.evidenceUrl?.takeIf { it.isNotBlank() }?.let { validateEvidenceUrl(it) }
        return ChargebackDAO.new {
            this.paymentId = payment.id
            this.orderId = payment.orderId
            this.providerDisputeId = disputeId
            this.amount = amount
            this.currency = payment.currency
            this.status = ChargebackStatus.OPEN
            this.reason = request.reason
            this.evidenceDueAt = DateTimes.parseFlexibleOrNull(request.evidenceDueAt, "evidenceDueAt")
            this.evidenceUrl = evidenceUrl
        }.toResponse()
    }

    suspend fun update(
        id: String,
        request: ChargebackUpdateRequest,
    ): ChargebackResponse = query { updateTx(id, request) }

    /** Must run inside a transaction. Locks the chargeback/payment/order rows and is idempotent. */
    fun updateTx(
        id: String,
        request: ChargebackUpdateRequest,
    ): ChargebackResponse {
        val chargeback =
            ChargebackDAO.find { ChargebackTable.id eq id.entityID(ChargebackTable) }
                .forUpdate()
                .firstOrNull() ?: id.throwNotFound("Chargeback")
        if (chargeback.status == request.status) {
            // Idempotent retry / duplicate provider delivery: update descriptive fields
            // only and never apply loss effects twice.
            request.outcome?.let { chargeback.outcome = it }
            request.reason?.let { chargeback.reason = it }
            request.evidenceUrl?.takeIf { it.isNotBlank() }?.let { chargeback.evidenceUrl = validateEvidenceUrl(it) }
            return chargeback.toResponse()
        }
        if (chargeback.isResolved()) throw ValidationException("Chargeback is already resolved")
        if (!canTransition(chargeback.status, request.status)) {
            throw ValidationException("Invalid chargeback transition: ${chargeback.status} -> ${request.status}")
        }
        chargeback.status = request.status
        request.outcome?.let { chargeback.outcome = it }
        request.reason?.let { chargeback.reason = it }
        request.evidenceUrl?.takeIf { it.isNotBlank() }?.let { chargeback.evidenceUrl = validateEvidenceUrl(it) }
        if (request.status in listOf(ChargebackStatus.WON, ChargebackStatus.LOST, ChargebackStatus.CLOSED)) {
            chargeback.resolvedAt = currentUtc()
        }
        if (request.status == ChargebackStatus.LOST) {
            applyLostEffectsTx(chargeback)
        }
        return chargeback.toResponse()
    }

    private fun applyLostEffectsTx(chargeback: ChargebackDAO) {
        // A lost dispute is a realised loss. The payment row is locked so concurrent
        // updates/reconciliation cannot double-reverse seller balances.
        val payment =
            PaymentDAO.find { PaymentTable.id eq chargeback.paymentId }
                .forUpdate()
                .firstOrNull() ?: chargeback.paymentId.value.throwNotFound("Payment")
        if (payment.status == PaymentStatus.REFUNDED) {
            // Already terminal from another lost dispute/refund; do not double-reverse.
            log.warn("Chargeback ${chargeback.id.value} LOST but payment ${payment.id.value} is already REFUNDED")
            return
        }
        val order =
            OrderDAO.find { OrderTable.id eq chargeback.orderId }
                .forUpdate()
                .firstOrNull() ?: chargeback.orderId.value.throwNotFound("Order")
        val full = payment.amount > BigDecimal.ZERO && chargeback.amount >= payment.amount
        RefundEffects.applyChargebackLoss(
            order = order,
            payment = payment,
            chargebackAmount = chargeback.amount,
            chargebackId = chargeback.id.value,
        )
        payment.status = PaymentStatus.REFUNDED
        payment.providerStatus = if (full) "chargeback-lost" else "chargeback-lost:partial"
    }

    /**
     * Ingests a provider dispute webhook idempotently. Must run inside the webhook
     * transaction. Returns false when the disputed payment is not visible yet so the
     * webhook stays retryable.
     */
    fun ingestProviderDisputeTx(dispute: GatewayDisputeUpdate): Boolean {
        val reference = dispute.paymentReference?.takeIf { it.isNotBlank() } ?: return false
        val payment =
            PaymentDAO.find {
                (PaymentTable.providerReference eq reference) or
                    (PaymentTable.transactionId eq reference)
            }.forUpdate().firstOrNull() ?: return false
        if (payment.provider == PaymentProvider.MANUAL) {
            log.warn("Ignoring provider dispute ${dispute.providerDisputeId} for manual payment ${payment.id.value}")
            return true
        }
        if (payment.status == PaymentStatus.REFUNDED) {
            log.error(
                "ALERT rejecting provider dispute ${dispute.providerDisputeId} on already-refunded payment ${payment.id.value}",
            )
            return true
        }
        if (dispute.currency != null && !payment.currency.equals(dispute.currency, ignoreCase = true)) {
            log.error(
                "ALERT dispute ${dispute.providerDisputeId} currency mismatch: " +
                    "payment=${payment.currency}, provider=${dispute.currency}",
            )
        }
        val targetStatus = mapDisputeStatus(dispute.status)
        val disputeId = dispute.providerDisputeId.takeIf { it.isNotBlank() } ?: return false
        val existing =
            ChargebackDAO.find { ChargebackTable.providerDisputeId eq disputeId }
                .forUpdate()
                .firstOrNull()
        if (existing == null) {
            val created =
                createTx(
                    ChargebackRequest(
                        paymentId = payment.id.value,
                        providerDisputeId = disputeId,
                        amount = dispute.amount,
                        reason = dispute.reason,
                        evidenceDueAt = dispute.evidenceDueAt?.toString(),
                    ),
                )
            if (targetStatus != ChargebackStatus.OPEN) {
                val current = ChargebackDAO.findById(created.id)
                if (current != null && !current.isResolved() && canTransition(current.status, targetStatus)) {
                    updateTx(
                        created.id,
                        ChargebackUpdateRequest(status = targetStatus, outcome = dispute.status),
                    )
                }
            }
            return true
        }
        if (existing.paymentId.value != payment.id.value) {
            throw ValidationException("Provider dispute $disputeId already belongs to another payment")
        }
        when {
            existing.status == targetStatus -> {
                evidenceDueAt(dispute)?.let { existing.evidenceDueAt = it }
                dispute.reason?.let { existing.reason = it }
            }
            !existing.isResolved() && canTransition(existing.status, targetStatus) ->
                updateTx(existing.id.value, ChargebackUpdateRequest(status = targetStatus, outcome = dispute.status))
            else ->
                log.warn(
                    "Ignoring provider dispute $disputeId status ${dispute.status} for local ${existing.status}",
                )
        }
        return true
    }

    private fun evidenceDueAt(dispute: GatewayDisputeUpdate): java.time.LocalDateTime? = dispute.evidenceDueAt

    private fun mapDisputeStatus(status: String): ChargebackStatus =
        when (status.trim().lowercase()) {
            "won" -> ChargebackStatus.WON
            "lost" -> ChargebackStatus.LOST
            "closed", "warning_closed" -> ChargebackStatus.CLOSED
            "needs_response", "warning_needs_response", "under_review", "warning_under_review" ->
                ChargebackStatus.UNDER_REVIEW
            else -> ChargebackStatus.UNDER_REVIEW
        }

    private fun validateEvidenceUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.length > 2000) {
            throw ValidationException("Evidence URL must be between 1 and 2000 characters")
        }
        if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://") && !trimmed.startsWith("/")) {
            throw ValidationException("Evidence URL must be an http(s) URL or an uploaded file path")
        }
        return trimmed
    }

    private fun canTransition(
        current: ChargebackStatus,
        target: ChargebackStatus,
    ): Boolean =
        when (current) {
            ChargebackStatus.OPEN ->
                target in listOf(ChargebackStatus.UNDER_REVIEW, ChargebackStatus.WON, ChargebackStatus.LOST, ChargebackStatus.CLOSED)
            ChargebackStatus.UNDER_REVIEW ->
                target in listOf(ChargebackStatus.WON, ChargebackStatus.LOST, ChargebackStatus.CLOSED)
            ChargebackStatus.WON, ChargebackStatus.LOST, ChargebackStatus.CLOSED -> false
        }

    private fun ChargebackDAO.toResponse() =
        ChargebackResponse(
            id = id.value,
            paymentId = paymentId.value,
            orderId = orderId.value,
            providerDisputeId = providerDisputeId,
            amount = Money.str(amount),
            currency = currency,
            status = status,
            reason = reason,
            outcome = outcome,
            evidenceDueAt = evidenceDueAt?.toUtcString(),
            evidenceUrl = evidenceUrl,
            openedAt = openedAt.toUtcString(),
            resolvedAt = resolvedAt?.toUtcString(),
            createdAt = createdAt.toUtcString(),
        )
}
