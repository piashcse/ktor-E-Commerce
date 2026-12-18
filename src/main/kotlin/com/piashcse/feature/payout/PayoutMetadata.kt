package com.piashcse.feature.payout

import com.piashcse.database.entities.PayoutRequestMetadataDAO
import com.piashcse.database.entities.PayoutRequestMetadataTable
import com.piashcse.database.entities.PayoutRequestTable
import com.piashcse.database.entities.SellerTable
import com.piashcse.database.entities.UserTable
import com.piashcse.feature.seller.SellerSchemaSupport
import com.piashcse.utils.extension.entityID
import org.jetbrains.exposed.v1.core.eq
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap

internal data class PayoutRequestMeta(
    val payoutMethod: String? = null,
    val transferReference: String? = null,
    val approvedBy: String? = null,
    val approvedAt: LocalDateTime? = null,
    val paidBy: String? = null,
    val paidAt: LocalDateTime? = null,
)

/**
 * Payout rail/approval/transfer metadata persisted when the additive metadata
 * table is available (with an in-process fallback for older schemas).
 */
internal object PayoutRequestMetadataStore {
    private val fallback = ConcurrentHashMap<String, PayoutRequestMeta>()

    fun getTx(requestId: String): PayoutRequestMeta {
        findRowTx(requestId)?.let { row ->
            return PayoutRequestMeta(
                payoutMethod = row.payoutMethod,
                transferReference = row.transferReference,
                approvedBy = row.approvedBy?.value,
                approvedAt = row.approvedAt,
                paidBy = row.paidBy?.value,
                paidAt = row.paidAt,
            )
        }
        return fallback[requestId] ?: PayoutRequestMeta()
    }

    fun updateTx(
        requestIdValue: String,
        sellerId: String,
        transform: (PayoutRequestMeta) -> PayoutRequestMeta,
    ): PayoutRequestMeta {
        val current = getTx(requestIdValue)
        val updated = transform(current)
        fallback[requestIdValue] = updated
        if (!SellerSchemaSupport.tableExists("payout_request_metadata")) return updated
        val row =
            PayoutRequestMetadataDAO
                .find {
                    PayoutRequestMetadataTable.requestId eq requestIdValue.entityID(PayoutRequestTable)
                }.firstOrNull()
        if (row == null) {
            PayoutRequestMetadataDAO.new {
                this.requestId = requestIdValue.entityID(PayoutRequestTable)
                this.sellerId = sellerId.entityID(SellerTable)
                applyMeta(updated)
            }
        } else {
            row.applyMeta(updated)
        }
        return updated
    }

    private fun findRowTx(requestId: String): PayoutRequestMetadataDAO? {
        if (!SellerSchemaSupport.tableExists("payout_request_metadata")) return null
        return PayoutRequestMetadataDAO
            .find {
                PayoutRequestMetadataTable.requestId eq requestId.entityID(PayoutRequestTable)
            }.firstOrNull()
    }

    private fun PayoutRequestMetadataDAO.applyMeta(updated: PayoutRequestMeta) {
        payoutMethod = updated.payoutMethod
        transferReference = updated.transferReference
        approvedBy = updated.approvedBy?.entityID(UserTable)
        approvedAt = updated.approvedAt
        paidBy = updated.paidBy?.entityID(UserTable)
        paidAt = updated.paidAt
    }
}
