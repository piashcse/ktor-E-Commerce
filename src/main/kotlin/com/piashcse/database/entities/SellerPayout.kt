package com.piashcse.database.entities

import com.piashcse.constants.AppConstants
import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.javatime.datetime
import java.math.BigDecimal

object SellerPayoutTable : BaseIdTable("seller_payout") {
    val sellerId = reference("seller_id", SellerTable.id).index()
    val orderId = reference("order_id", OrderTable.id).index()
    val subTotal = decimal("sub_total", 12, 2)
    val commissionAmount = decimal("commission_amount", 12, 2)
    val commissionRate = decimal("commission_rate", 5, 2).nullable()
    val payoutAmount = decimal("payout_amount", 12, 2)
    val currency = varchar("currency", 3).default(AppConstants.DEFAULT_CURRENCY)
    val status = varchar("status", 20).default("PENDING").index()
    val paidAt = datetime("paid_at").nullable()
    val payoutRequestId = reference("payout_request_id", PayoutRequestTable.id).nullable().index()
    val rejectionReason = text("rejection_reason").nullable()

    // Payout request lifecycle (V17): there is no status enum, so REQUESTED /
    // APPROVED reuse PENDING plus timestamps. REQUESTED = requestedAt set,
    // APPROVED = approvedAt set, REJECTED = rejectedAt set and reset to PENDING
    // for re-request, PAID = terminal paid state. markPaid/approve require APPROVED.
    val requestedAt = datetime("requested_at").nullable()
    val approvedAt = datetime("approved_at").nullable()
    val rejectedAt = datetime("rejected_at").nullable()

    init {
        uniqueIndex("seller_payout_seller_order_unique", sellerId, orderId)
    }
}

class SellerPayoutDAO(
    id: EntityID<String>,
) : BaseEntity(id, SellerPayoutTable) {
    companion object : BaseEntityClass<SellerPayoutDAO>(SellerPayoutTable, SellerPayoutDAO::class.java)

    var sellerId by SellerPayoutTable.sellerId
    var orderId by SellerPayoutTable.orderId
    var subTotal by SellerPayoutTable.subTotal
    var commissionAmount by SellerPayoutTable.commissionAmount
    var commissionRate by SellerPayoutTable.commissionRate
    var payoutAmount by SellerPayoutTable.payoutAmount
    var currency by SellerPayoutTable.currency
    var status by SellerPayoutTable.status
    var paidAt by SellerPayoutTable.paidAt
    var payoutRequestId by SellerPayoutTable.payoutRequestId
    var rejectionReason by SellerPayoutTable.rejectionReason
    var requestedAt by SellerPayoutTable.requestedAt
    var approvedAt by SellerPayoutTable.approvedAt
    var rejectedAt by SellerPayoutTable.rejectedAt
}

/**
 * Per-order-line commission snapshot captured at payment completion. Refunds
 * reverse the exact stored rate/amount instead of resolving current rules.
 */
object SellerPayoutLineTable : BaseIdTable("seller_payout_line") {
    val payoutId = reference("payout_id", SellerPayoutTable.id).index()
    val orderItemId = reference("order_item_id", OrderItemTable.id).index()
    val productId = reference("product_id", ProductTable.id).nullable()
    val quantity = integer("quantity")
    val netAmount = decimal("net_amount", 12, 2)
    val commissionRate = decimal("commission_rate", 5, 2)
    val commissionAmount = decimal("commission_amount", 12, 2)
    val reversedQuantity = integer("reversed_quantity").default(0)
    val reversedCommissionAmount = decimal("reversed_commission_amount", 12, 2).default(BigDecimal.ZERO)

    init {
        uniqueIndex("seller_payout_line_payout_item_unique", payoutId, orderItemId)
    }
}

class SellerPayoutLineDAO(
    id: EntityID<String>,
) : BaseEntity(id, SellerPayoutLineTable) {
    companion object : BaseEntityClass<SellerPayoutLineDAO>(SellerPayoutLineTable, SellerPayoutLineDAO::class.java)

    var payoutId by SellerPayoutLineTable.payoutId
    var orderItemId by SellerPayoutLineTable.orderItemId
    var productId by SellerPayoutLineTable.productId
    var quantity by SellerPayoutLineTable.quantity
    var netAmount by SellerPayoutLineTable.netAmount
    var commissionRate by SellerPayoutLineTable.commissionRate
    var commissionAmount by SellerPayoutLineTable.commissionAmount
    var reversedQuantity by SellerPayoutLineTable.reversedQuantity
    var reversedCommissionAmount by SellerPayoutLineTable.reversedCommissionAmount
}

/**
 * Append-only double-entry seller ledger. Every business event writes balanced
 * DEBIT/CREDIT pairs so payouts, refunds and debt can be reconciled per seller.
 */
object SellerLedgerEntryTable : BaseIdTable("seller_ledger_entry") {
    val sellerId = reference("seller_id", SellerTable.id).index()
    val orderId = reference("order_id", OrderTable.id).nullable().index()
    val payoutId = reference("payout_id", SellerPayoutTable.id).nullable().index()
    val account = varchar("account", 40)
    val direction = varchar("direction", 10)
    val amount = decimal("amount", 12, 2)
    val currency = varchar("currency", 3)
    val entryType = varchar("entry_type", 40)
    val reference = varchar("reference", 100).nullable()
}

class SellerLedgerEntryDAO(
    id: EntityID<String>,
) : BaseEntity(id, SellerLedgerEntryTable) {
    companion object : BaseEntityClass<SellerLedgerEntryDAO>(SellerLedgerEntryTable, SellerLedgerEntryDAO::class.java)

    var sellerId by SellerLedgerEntryTable.sellerId
    var orderId by SellerLedgerEntryTable.orderId
    var payoutId by SellerLedgerEntryTable.payoutId
    var account by SellerLedgerEntryTable.account
    var direction by SellerLedgerEntryTable.direction
    var amount by SellerLedgerEntryTable.amount
    var currency by SellerLedgerEntryTable.currency
    var entryType by SellerLedgerEntryTable.entryType
    var reference by SellerLedgerEntryTable.reference
}
