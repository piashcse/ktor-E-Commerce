package com.piashcse.feature.payout

import com.piashcse.constants.AppConstants
import com.piashcse.constants.PayoutStatus
import com.piashcse.utils.common.PaginatedResponse
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import org.valiktor.functions.isGreaterThan
import org.valiktor.functions.isNotNull
import org.valiktor.validate
import java.math.BigDecimal

@Serializable
data class PayoutResponse(
    val id: String,
    val sellerId: String,
    val orderId: String,
    val subTotal: String,
    val commissionAmount: String,
    val payoutAmount: String,
    val currency: String = AppConstants.DEFAULT_CURRENCY,
    val status: String,
    val payoutRequestId: String? = null,
    val rejectionReason: String? = null,
    val orderNumber: String? = null,
    val sellerEmail: String? = null,
    val allowedActions: List<String> = emptyList(),
    val requestedAt: String? = null,
    val approvedAt: String? = null,
    val rejectedAt: String? = null,
    val paidAt: String? = null,
    val createdAt: String,
)

@Serializable
data class PayoutRequestResponse(
    val id: String,
    val sellerId: String,
    val sellerEmail: String? = null,
    val amount: String,
    val currency: String,
    val status: String,
    val rejectionReason: String? = null,
    val rowCount: Int = 0,
    val allowedActions: List<String> = emptyList(),
    val createdAt: String?,
    val payoutMethod: String? = null,
    val transferReference: String? = null,
    val approvedBy: String? = null,
    val approvedAt: String? = null,
    val paidBy: String? = null,
    val paidAt: String? = null,
)

@Serializable
data class PayoutRequestDetailResponse(
    val request: PayoutRequestResponse,
    val rows: List<PayoutResponse> = emptyList(),
)

@Serializable
data class PayoutDecisionRequest(
    val reason: String? = null,
    val payoutMethod: String? = null,
    val transferReference: String? = null,
)

@Serializable
data class PayoutBalanceResponse(
    val available: String,
    val currency: String = AppConstants.DEFAULT_CURRENCY,
    val pendingRequestAmount: String = "0.00",
    /** Available balance per ISO currency (multi-currency sellers). */
    val balances: Map<String, String> = emptyMap(),
)

@Serializable
data class SellerStatementRow(
    val payoutId: String,
    val orderId: String,
    val subTotal: String,
    val commissionAmount: String,
    val payoutAmount: String,
    val currency: String,
    val status: String,
    val createdAt: String,
    val refunded: Boolean = status == "REFUNDED",
)

@Serializable
data class SellerStatementResponse(
    val from: String?,
    val to: String?,
    val currency: String,
    val grossSales: String,
    val commission: String,
    val netPayout: String,
    val paid: String,
    val pending: String,
    val available: String,
    val taxCollected: String,
    val rowCount: Int,
    val rows: List<SellerStatementRow>,
    val refunded: String = "0.00",
    val taxRefunded: String = "0.00",
    val debtRecovered: String = "0.00",
    val debtOutstanding: String = "0.00",
)

interface PayoutRepository {
    suspend fun availableBalance(sellerUserId: String): PayoutBalanceResponse

    suspend fun statement(
        sellerUserId: String,
        from: String?,
        to: String?,
        currency: String? = null,
    ): SellerStatementResponse

    suspend fun sellerPayouts(
        sellerUserId: String,
        limit: Int,
        offset: Int,
        status: PayoutStatus? = null,
        from: java.time.LocalDate? = null,
        to: java.time.LocalDate? = null,
    ): PaginatedResponse<PayoutResponse>

    suspend fun allPayouts(
        limit: Int,
        offset: Int,
        status: PayoutStatus? = null,
        sellerQuery: String? = null,
        from: java.time.LocalDate? = null,
        to: java.time.LocalDate? = null,
    ): PaginatedResponse<PayoutResponse>

    suspend fun sellerPayoutRequests(
        sellerUserId: String,
        status: PayoutStatus?,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<PayoutRequestResponse>

    suspend fun allPayoutRequests(
        status: PayoutStatus?,
        sellerQuery: String?,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<PayoutRequestResponse>

    suspend fun approvePayoutRequest(
        requestId: String,
        actorId: String? = null,
    ): PayoutRequestResponse

    suspend fun rejectPayoutRequest(
        requestId: String,
        reason: String?,
        actorId: String? = null,
    ): PayoutRequestResponse

    suspend fun payPayoutRequest(
        requestId: String,
        actorId: String? = null,
        payoutMethod: String? = null,
        transferReference: String? = null,
    ): PayoutRequestResponse

    suspend fun sellerPayoutRequestDetail(
        sellerUserId: String,
        requestId: String,
    ): PayoutRequestDetailResponse

    suspend fun adminPayoutRequestDetail(requestId: String): PayoutRequestDetailResponse

    suspend fun markPaid(
        payoutId: String,
        actorId: String? = null,
    ): PayoutResponse

    suspend fun requestPayout(
        sellerUserId: String,
        amount: BigDecimal,
        requestKey: String?,
        currency: String? = null,
        payoutMethod: String? = null,
    ): List<PayoutResponse>

    suspend fun approvePayout(
        payoutId: String,
        actorId: String? = null,
    ): PayoutResponse

    suspend fun rejectPayout(
        payoutId: String,
        reason: String? = null,
        actorId: String? = null,
    ): PayoutResponse
}

@Serializable
data class PayoutRequest(
    @Contextual val amount: BigDecimal,
    /** ISO currency; required when the seller has balances in multiple currencies. */
    val currency: String? = null,
    /** Optional payout rail metadata (e.g. BANK_TRANSFER, WALLET). */
    val payoutMethod: String? = null,
) {
    init {
        validate(this) {
            validate(PayoutRequest::amount).isNotNull().isGreaterThan(BigDecimal.ZERO)
        }
    }
}
