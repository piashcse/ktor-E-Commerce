package com.piashcse.database.entities

import com.piashcse.constants.AppConstants
import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.javatime.datetime

/**
 * Aggregate for a seller payout request. Rows in [SellerPayoutTable] point at a
 * request so idempotency is scoped per seller and a request can span many ledger
 * rows without violating a per-row unique constraint.
 */
object PayoutRequestTable : BaseIdTable("payout_request") {
    val sellerId = reference("seller_id", SellerTable.id).index()
    val idempotencyKey = varchar("idempotency_key", 100).nullable()
    val amount = decimal("amount", 12, 2)
    val currency = varchar("currency", 3).default(AppConstants.DEFAULT_CURRENCY)
    val status = varchar("status", 20).default("REQUESTED").index()
    val rejectionReason = text("rejection_reason").nullable()

    init {
        index(customIndexName = "payout_request_seller_idx", isUnique = false, sellerId)
    }
}

class PayoutRequestDAO(
    id: EntityID<String>,
) : BaseEntity(id, PayoutRequestTable) {
    companion object : BaseEntityClass<PayoutRequestDAO>(PayoutRequestTable, PayoutRequestDAO::class.java)

    var sellerId by PayoutRequestTable.sellerId
    var idempotencyKey by PayoutRequestTable.idempotencyKey
    var amount by PayoutRequestTable.amount
    var currency by PayoutRequestTable.currency
    var status by PayoutRequestTable.status
    var rejectionReason by PayoutRequestTable.rejectionReason
}

/**
 * Payout rail and settlement metadata kept separate so older deployments keep
 * working while upgraded databases persist transfer references and approvers.
 */
object PayoutRequestMetadataTable : BaseIdTable("payout_request_metadata") {
    val requestId = reference("request_id", PayoutRequestTable.id).uniqueIndex()
    val sellerId = reference("seller_id", SellerTable.id).index()
    val payoutMethod = varchar("payout_method", 50).nullable()
    val transferReference = varchar("transfer_reference", 150).nullable()
    val approvedBy = reference("approved_by", UserTable.id).nullable()
    val approvedAt = datetime("approved_at").nullable()
    val paidBy = reference("paid_by", UserTable.id).nullable()
    val paidAt = datetime("paid_at").nullable()
}

class PayoutRequestMetadataDAO(
    id: EntityID<String>,
) : BaseEntity(id, PayoutRequestMetadataTable) {
    companion object :
        BaseEntityClass<PayoutRequestMetadataDAO>(PayoutRequestMetadataTable, PayoutRequestMetadataDAO::class.java)

    var requestId by PayoutRequestMetadataTable.requestId
    var sellerId by PayoutRequestMetadataTable.sellerId
    var payoutMethod by PayoutRequestMetadataTable.payoutMethod
    var transferReference by PayoutRequestMetadataTable.transferReference
    var approvedBy by PayoutRequestMetadataTable.approvedBy
    var approvedAt by PayoutRequestMetadataTable.approvedAt
    var paidBy by PayoutRequestMetadataTable.paidBy
    var paidAt by PayoutRequestMetadataTable.paidAt
}
