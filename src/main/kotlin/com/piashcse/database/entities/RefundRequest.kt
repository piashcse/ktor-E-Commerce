package com.piashcse.database.entities

import com.piashcse.constants.AppConstants
import com.piashcse.constants.RefundMethod
import com.piashcse.constants.RefundStatus
import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import com.piashcse.database.entities.base.currentUtc
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.javatime.datetime

object RefundRequestTable : BaseIdTable("refund_request") {
    val orderItemId = reference("order_item_id", OrderItemTable.id)
    val userId = reference("user_id", UserTable.id)
    val orderId = reference("order_id", OrderTable.id)
    val reason = text("reason")
    val images = varchar("images", 2000).nullable()

    /** Seller/admin decision note shown to the customer and support. */
    val decisionReason = text("decision_reason").nullable()
    val status = enumerationByName("status", 20, RefundStatus::class).default(RefundStatus.PENDING)
    val currency = varchar("currency", 3).default(AppConstants.DEFAULT_CURRENCY)
    val quantity = integer("quantity").default(1)
    val refundAmount = decimal("refund_amount", 12, 2).nullable()
    val shippingRefund = decimal("shipping_refund", 12, 2).default(java.math.BigDecimal("0.00"))
    val taxRefund = decimal("tax_refund", 12, 2).default(java.math.BigDecimal("0.00"))
    val refundMethod = enumerationByName("refund_method", 50, RefundMethod::class).nullable()
    val trackingNumber = varchar("tracking_number", 100).nullable()

    /** Provider refund object id when the refund is returned to the original instrument. */
    val providerRefundId = varchar("provider_refund_id", 150).nullable().uniqueIndex()
    val providerRefundStatus = varchar("provider_refund_status", 50).nullable()
    val requestedAt = datetime("requested_at").clientDefault { currentUtc() }
    val resolvedAt = datetime("resolved_at").nullable()
    // createdAt and updatedAt are inherited from BaseIdTable
}

class RefundRequestDAO(id: EntityID<String>) : BaseEntity(id, RefundRequestTable) {
    companion object : BaseEntityClass<RefundRequestDAO>(RefundRequestTable, RefundRequestDAO::class.java)

    var orderItemId by RefundRequestTable.orderItemId
    var userId by RefundRequestTable.userId
    var orderId by RefundRequestTable.orderId
    var reason by RefundRequestTable.reason
    var images by RefundRequestTable.images
    var decisionReason by RefundRequestTable.decisionReason
    var status by RefundRequestTable.status
    var currency by RefundRequestTable.currency
    var quantity by RefundRequestTable.quantity
    var refundAmount by RefundRequestTable.refundAmount
    var shippingRefund by RefundRequestTable.shippingRefund
    var taxRefund by RefundRequestTable.taxRefund
    var refundMethod by RefundRequestTable.refundMethod
    var trackingNumber by RefundRequestTable.trackingNumber
    var providerRefundId by RefundRequestTable.providerRefundId
    var providerRefundStatus by RefundRequestTable.providerRefundStatus
    var requestedAt by RefundRequestTable.requestedAt
    var resolvedAt by RefundRequestTable.resolvedAt
}

/**
 * Canonical provider-refund states stored in `refund_request.provider_refund_status`.
 * The column is a widened, normalized string rather than free text: every write goes
 * through these constants so reconciliation can reliably detect settled, pending and
 * failed provider results.
 */
object ProviderRefundState {
    const val PROCESSING = "processing"
    const val PENDING = "pending"
    const val SUCCEEDED = "succeeded"
    const val FAILED = "failed"
    const val CANCELED = "canceled"
    const val AMOUNT_MISMATCH = "amount_mismatch"
    const val CURRENCY_MISMATCH = "currency_mismatch"

    private val succeededValues = setOf("succeeded", "refunded", "completed")
    private val pendingValues = setOf("pending", "processing", "requires_action", "requires_confirmation")
    private val failedValues = setOf("failed", "canceled", "cancelled", "error")

    fun normalize(raw: String?): String? {
        val value = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return when (value) {
            in succeededValues -> SUCCEEDED
            in pendingValues -> PENDING
            in failedValues -> FAILED
            else -> value.take(50)
        }
    }

    fun isSettled(status: String?): Boolean {
        val value = status?.trim()?.lowercase() ?: return true
        return value in succeededValues
    }

    fun isPending(status: String?): Boolean {
        val value = status?.trim()?.lowercase() ?: return false
        return value == PROCESSING || value == PENDING || value in pendingValues
    }

    fun isFailed(status: String?): Boolean {
        val value = status?.trim()?.lowercase() ?: return false
        return value == FAILED || value in failedValues
    }
}
