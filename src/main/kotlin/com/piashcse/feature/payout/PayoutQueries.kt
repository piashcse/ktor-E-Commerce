package com.piashcse.feature.payout

import com.piashcse.constants.AppConstants
import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.PayoutStatus
import com.piashcse.constants.RefundStatus
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.PayoutRequestDAO
import com.piashcse.database.entities.PayoutRequestTable
import com.piashcse.database.entities.RefundRequestTable
import com.piashcse.database.entities.SellerBalanceAdjustmentDAO
import com.piashcse.database.entities.SellerBalanceAdjustmentTable
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SellerPayoutDAO
import com.piashcse.database.entities.SellerPayoutTable
import com.piashcse.database.entities.SellerTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.UserTable
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.common.Money
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.common.PaginationMetadata
import com.piashcse.utils.common.emptyPage
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.escapeLike
import com.piashcse.utils.extension.readQuery
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.extension.toPaginatedList
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal

/** Read-only payout statements, lists and request details. */
internal object PayoutQueries {
    private val currencyPattern = Regex("^[A-Z]{3}$")

    @Suppress("LongMethod")
    suspend fun statement(
        sellerUserId: String,
        from: String?,
        to: String?,
        currency: String?,
    ): SellerStatementResponse =
        readQuery {
            val seller = PayoutSupport.requireActiveSeller(sellerUserId)
            val fromDate =
                from?.takeIf { it.isNotBlank() }?.let {
                    runCatching { java.time.LocalDate.parse(it) }
                        .getOrElse { throw ValidationException("Invalid from date: $it") }
                }
            val toDate =
                to?.takeIf { it.isNotBlank() }?.let {
                    runCatching { java.time.LocalDate.parse(it) }
                        .getOrElse { throw ValidationException("Invalid to date: $it") }
                }
            if (fromDate != null && toDate != null && fromDate.isAfter(toDate)) {
                throw ValidationException("from must be before to")
            }
            val requestedCurrency =
                currency?.takeIf { it.isNotBlank() }?.trim()?.uppercase()?.also {
                    if (!currencyPattern.matches(it)) throw ValidationException("Currency must be a 3-letter ISO code")
                }
            val base = SellerPayoutTable.selectAll().andWhere { SellerPayoutTable.sellerId eq seller.id }
            fromDate?.let { base.andWhere { SellerPayoutTable.createdAt greaterEq it.atStartOfDay() } }
            toDate?.let { base.andWhere { SellerPayoutTable.createdAt lessEq it.atTime(java.time.LocalTime.MAX) } }
            val allPayouts =
                base.orderBy(SellerPayoutTable.createdAt to SortOrder.ASC)
                    .toList()
                    .map { SellerPayoutDAO.wrapRow(it) }
            val selectedCurrency =
                requestedCurrency
                    ?: allPayouts.firstOrNull()?.currency
                    ?: AppConstants.DEFAULT_CURRENCY
            val payouts = allPayouts.filter { it.currency.equals(selectedCurrency, ignoreCase = true) }
            val activePayouts = payouts.filter { it.status != PayoutStatus.REFUNDED.name }
            val refundedPayouts = payouts.filter { it.status == PayoutStatus.REFUNDED.name }

            data class TaxTotals(val collected: BigDecimal, val refunded: BigDecimal)

            val taxTotals =
                if (seller.shopId == null) {
                    TaxTotals(BigDecimal.ZERO, BigDecimal.ZERO)
                } else {
                    val shopId = seller.shopId
                    val taxQuery =
                        OrderTable.select(
                            OrderTable.id,
                            OrderTable.taxAmount,
                            OrderTable.paymentStatus,
                            OrderTable.status,
                        ).apply {
                            andWhere {
                                (OrderTable.shopId eq shopId) and
                                    (OrderTable.status neq OrderStatus.CANCELED) and
                                    (OrderTable.currency eq selectedCurrency)
                            }
                            fromDate?.let { date -> andWhere { OrderTable.createdAt greaterEq date.atStartOfDay() } }
                            toDate?.let { date -> andWhere { OrderTable.createdAt lessEq date.atTime(java.time.LocalTime.MAX) } }
                        }
                    val orderRows = taxQuery.toList()
                    val completedOrderIds =
                        orderRows.filter { it[OrderTable.paymentStatus] == PaymentStatus.COMPLETED }
                            .map { it[OrderTable.id].value }
                    val collected =
                        orderRows.filter { it[OrderTable.paymentStatus] == PaymentStatus.COMPLETED }
                            .fold(BigDecimal.ZERO) { acc, row -> acc.add(row[OrderTable.taxAmount]) }
                    val refunded =
                        if (completedOrderIds.isEmpty()) {
                            BigDecimal.ZERO
                        } else {
                            completedOrderIds.chunked(500).fold(BigDecimal.ZERO) { total, ids ->
                                val chunk =
                                    RefundRequestTable.join(
                                        OrderTable,
                                        JoinType.INNER,
                                        RefundRequestTable.orderId,
                                        OrderTable.id,
                                    ).select(RefundRequestTable.taxRefund)
                                        .where {
                                            (
                                                RefundRequestTable.orderId inList
                                                    ids.map {
                                                        it.entityID(
                                                            com.piashcse.database.entities.OrderTable,
                                                        )
                                                    }
                                            ) and
                                                (RefundRequestTable.status eq RefundStatus.REFUNDED) and
                                                (OrderTable.paymentStatus eq PaymentStatus.COMPLETED) and
                                                (OrderTable.status neq OrderStatus.CANCELED)
                                        }
                                        .fold(BigDecimal.ZERO) { acc, row ->
                                            acc.add(row[RefundRequestTable.taxRefund])
                                        }
                                total.add(chunk)
                            }
                        }
                    TaxTotals(collected, refunded)
                }

            val balances = PayoutSupport.balancesForSellersTx(listOf(seller.id))
            val debtOutstanding = balances.debtByCurrency[selectedCurrency] ?: BigDecimal.ZERO
            val debtRecoveredQuery =
                SellerBalanceAdjustmentTable.selectAll().apply {
                    andWhere {
                        (SellerBalanceAdjustmentTable.sellerId eq seller.id) and
                            (SellerBalanceAdjustmentTable.reason eq "debt_settled") and
                            (SellerBalanceAdjustmentTable.currency eq selectedCurrency)
                    }
                    fromDate?.let { date -> andWhere { SellerBalanceAdjustmentTable.createdAt greaterEq date.atStartOfDay() } }
                    toDate?.let { date -> andWhere { SellerBalanceAdjustmentTable.createdAt lessEq date.atTime(java.time.LocalTime.MAX) } }
                }
            val debtRecovered =
                debtRecoveredQuery.fold(BigDecimal.ZERO) { acc, row ->
                    val adjustment = SellerBalanceAdjustmentDAO.wrapRow(row)
                    if (adjustment.amount > BigDecimal.ZERO) acc.add(adjustment.amount) else acc
                }

            fun sum(
                rows: List<SellerPayoutDAO>,
                statuses: Set<String>?,
                extractor: (SellerPayoutDAO) -> BigDecimal,
            ) = rows.filter { statuses == null || it.status in statuses }
                .fold(BigDecimal.ZERO) { acc, row -> acc.add(extractor(row)) }

            val netTaxCollected = taxTotals.collected.subtract(taxTotals.refunded).max(BigDecimal.ZERO)
            SellerStatementResponse(
                from = fromDate?.toString(),
                to = toDate?.toString(),
                currency = selectedCurrency,
                grossSales = Money.str(sum(activePayouts, null) { it.subTotal }),
                commission = Money.str(sum(activePayouts, null) { it.commissionAmount }),
                netPayout = Money.str(sum(activePayouts, null) { it.payoutAmount }),
                paid = Money.str(sum(activePayouts, setOf(PayoutStatus.PAID.name)) { it.payoutAmount }),
                pending =
                    Money.str(
                        sum(activePayouts, setOf(PayoutStatus.PENDING.name, PayoutStatus.REQUESTED.name, PayoutStatus.APPROVED.name)) {
                            it.payoutAmount
                        },
                    ),
                available = Money.str(balances.availableByCurrency[selectedCurrency] ?: BigDecimal.ZERO),
                taxCollected = Money.str(netTaxCollected),
                rowCount = payouts.size,
                rows =
                    payouts.map {
                        SellerStatementRow(
                            payoutId = it.id.value,
                            orderId = it.orderId.value,
                            subTotal = Money.str(it.subTotal),
                            commissionAmount = Money.str(it.commissionAmount),
                            payoutAmount = Money.str(it.payoutAmount),
                            currency = it.currency,
                            status = it.status,
                            createdAt = it.createdAt.toUtcString(),
                            refunded = it.status == PayoutStatus.REFUNDED.name,
                        )
                    },
                refunded = Money.str(sum(refundedPayouts, null) { it.subTotal }),
                taxRefunded = Money.str(taxTotals.refunded),
                debtRecovered = Money.str(debtRecovered),
                debtOutstanding = Money.str(debtOutstanding),
            )
        }

    suspend fun sellerPayouts(
        sellerUserId: String,
        limit: Int,
        offset: Int,
        status: PayoutStatus?,
        from: java.time.LocalDate?,
        to: java.time.LocalDate?,
    ) = readQuery {
        val sellerIds = PayoutSupport.sellerIdsFor(sellerUserId)
        if (sellerIds.isEmpty()) {
            return@readQuery emptyPage(limit, offset)
        }
        val page =
            SellerPayoutTable.selectAll().andWhere { SellerPayoutTable.sellerId inList sellerIds }
                .also { q ->
                    status?.let { q.andWhere { SellerPayoutTable.status eq it.name } }
                    from?.let { date -> q.andWhere { SellerPayoutTable.createdAt greaterEq date.atStartOfDay() } }
                    to?.let { date -> q.andWhere { SellerPayoutTable.createdAt lessEq date.atTime(java.time.LocalTime.MAX) } }
                    q.orderBy(SellerPayoutTable.createdAt to SortOrder.DESC)
                }.toPaginatedResponse(limit, offset) { SellerPayoutDAO.wrapRow(it).toPayoutResponse() }
        enrichPayouts(page, includeSellerEmail = false)
    }

    suspend fun allPayouts(
        limit: Int,
        offset: Int,
        status: PayoutStatus?,
        sellerQuery: String?,
        from: java.time.LocalDate?,
        to: java.time.LocalDate?,
    ) = readQuery {
        val sellerIds =
            sellerQuery?.takeIf { it.isNotBlank() }?.let { query ->
                val escaped = query.trim().lowercase().escapeLike()
                val userIds =
                    UserDAO.find { UserTable.email like "%$escaped%" }.map { it.id }
                if (userIds.isEmpty()) {
                    emptyList()
                } else {
                    SellerDAO.find { SellerTable.userId inList userIds }.map { it.id }
                }
            }
        if (sellerIds != null && sellerIds.isEmpty()) {
            return@readQuery emptyPage(limit, offset)
        }
        val page =
            SellerPayoutTable.selectAll()
                .also { q ->
                    status?.let { q.andWhere { SellerPayoutTable.status eq it.name } }
                    sellerIds?.let { q.andWhere { SellerPayoutTable.sellerId inList it } }
                    from?.let { date -> q.andWhere { SellerPayoutTable.createdAt greaterEq date.atStartOfDay() } }
                    to?.let { date -> q.andWhere { SellerPayoutTable.createdAt lessEq date.atTime(java.time.LocalTime.MAX) } }
                    q.orderBy(SellerPayoutTable.createdAt to SortOrder.DESC)
                }.toPaginatedResponse(limit, offset) { SellerPayoutDAO.wrapRow(it).toPayoutResponse() }
        enrichPayouts(page, includeSellerEmail = true)
    }

    suspend fun sellerPayoutRequests(
        sellerUserId: String,
        status: PayoutStatus?,
        limit: Int,
        offset: Int,
    ) = readQuery {
        val sellerIds = PayoutSupport.sellerIdsFor(sellerUserId)
        if (sellerIds.isEmpty()) {
            return@readQuery emptyPage(limit, offset)
        }
        val (total, rows) =
            PayoutRequestTable.selectAll()
                .andWhere { PayoutRequestTable.sellerId inList sellerIds }
                .also { q ->
                    status?.let { q.andWhere { PayoutRequestTable.status eq it.name } }
                    q.orderBy(PayoutRequestTable.createdAt to SortOrder.DESC)
                }.toPaginatedList(limit, offset) { PayoutRequestDAO.wrapRow(it) }
        PaginatedResponse(payoutRequestResponses(rows, includeSellerEmail = false), PaginationMetadata(total, limit, offset))
    }

    suspend fun allPayoutRequests(
        status: PayoutStatus?,
        sellerQuery: String?,
        limit: Int,
        offset: Int,
    ) = readQuery {
        val sellerIds =
            sellerQuery?.takeIf { it.isNotBlank() }?.let { query ->
                val escaped = query.trim().lowercase().escapeLike()
                val userIds =
                    UserDAO.find { UserTable.email like "%$escaped%" }.map { it.id }
                if (userIds.isEmpty()) emptyList() else SellerDAO.find { SellerTable.userId inList userIds }.map { it.id }
            }
        if (sellerIds != null && sellerIds.isEmpty()) {
            return@readQuery emptyPage(limit, offset)
        }
        val (total, rows) =
            PayoutRequestTable.selectAll()
                .also { q ->
                    status?.let { q.andWhere { PayoutRequestTable.status eq it.name } }
                    sellerIds?.let { q.andWhere { PayoutRequestTable.sellerId inList it } }
                    q.orderBy(PayoutRequestTable.createdAt to SortOrder.DESC)
                }.toPaginatedList(limit, offset) { PayoutRequestDAO.wrapRow(it) }
        PaginatedResponse(payoutRequestResponses(rows, includeSellerEmail = true), PaginationMetadata(total, limit, offset))
    }

    suspend fun sellerPayoutRequestDetail(
        sellerUserId: String,
        requestId: String,
    ): PayoutRequestDetailResponse =
        readQuery {
            val request = PayoutRequestDAO.findById(requestId) ?: requestId.throwNotFound("Payout request")
            if (request.sellerId !in PayoutSupport.sellerIdsFor(sellerUserId)) {
                throw ForbiddenException("Payout request belongs to another seller")
            }
            buildRequestDetail(request)
        }

    suspend fun adminPayoutRequestDetail(requestId: String): PayoutRequestDetailResponse =
        readQuery {
            val request = PayoutRequestDAO.findById(requestId) ?: requestId.throwNotFound("Payout request")
            buildRequestDetail(request)
        }

    private fun buildRequestDetail(request: PayoutRequestDAO): PayoutRequestDetailResponse {
        val rows = SellerPayoutDAO.find { SellerPayoutTable.payoutRequestId eq request.id }.toList()
        val page =
            PaginatedResponse(
                rows.map { it.toPayoutResponse() },
                PaginationMetadata(rows.size.toLong(), rows.size.coerceAtLeast(1), 0),
            )
        val enriched = enrichPayouts(page, includeSellerEmail = true)
        return PayoutRequestDetailResponse(
            payoutRequestResponses(listOf(request), includeSellerEmail = true).single(),
            enriched.data,
        )
    }
}
