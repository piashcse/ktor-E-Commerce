package com.piashcse.feature.payout

import com.piashcse.constants.AppConstants
import com.piashcse.constants.PayoutStatus
import com.piashcse.database.entities.PayoutRequestDAO
import com.piashcse.database.entities.PayoutRequestTable
import com.piashcse.database.entities.SellerBalanceAdjustmentDAO
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SellerPayoutDAO
import com.piashcse.database.entities.SellerPayoutTable
import com.piashcse.database.entities.SellerTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.OutboxAggregate
import com.piashcse.event.OutboxPublisher
import com.piashcse.event.PayoutStatusChangedEvent
import com.piashcse.service.AppMetrics
import com.piashcse.utils.common.Money
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.retryQuery
import com.piashcse.utils.validator.ConflictException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import java.math.BigDecimal

/** Available balance, seller debt netting and payout request creation. */
internal object PayoutBalanceService {
    private val minimumPayoutAmount = BigDecimal("1.00")
    private val currencyPattern = Regex("^[A-Z]{3}$")

    private data class RequestResult(
        val rows: List<PayoutResponse>,
        val created: Boolean,
        val requestId: String? = null,
        val sellerId: String? = null,
        val sellerUserId: String? = null,
        val amount: BigDecimal = BigDecimal.ZERO,
        val currency: String = AppConstants.DEFAULT_CURRENCY,
    )

    suspend fun availableBalance(sellerUserId: String): PayoutBalanceResponse =
        query {
            val seller = PayoutSupport.requireActiveSeller(sellerUserId)
            val balances = PayoutSupport.balancesForSellersTx(listOf(seller.id))
            val available = balances.availableByCurrency
            val pending = balances.pendingRequestByCurrency
            val primaryCurrency =
                PayoutSupport.primaryCurrency(if (available.isNotEmpty()) available else pending)
            PayoutBalanceResponse(
                available = Money.str(available[primaryCurrency] ?: BigDecimal.ZERO),
                currency = primaryCurrency,
                pendingRequestAmount = Money.str(pending[primaryCurrency] ?: BigDecimal.ZERO),
                balances = PayoutSupport.stringBalances(available),
            )
        }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    suspend fun requestPayout(
        sellerUserId: String,
        amount: BigDecimal,
        requestKey: String?,
        currency: String?,
        payoutMethod: String? = null,
    ): List<PayoutResponse> {
        val normalizedCurrency =
            currency?.takeIf { it.isNotBlank() }?.trim()?.uppercase()?.also {
                if (!currencyPattern.matches(it)) {
                    throw ValidationException("Currency must be a 3-letter ISO code")
                }
            }
        val result =
            retryQuery {
                val seller = PayoutSupport.requireActiveSeller(sellerUserId)
                // Serialize request creation per seller so the one-open-request
                // rule and debt netting cannot race.
                val lockedSeller =
                    SellerDAO.find { SellerTable.id eq seller.id }.forUpdate().firstOrNull() ?: seller
                if (amount <= BigDecimal.ZERO) {
                    throw ValidationException("Payout amount must be greater than 0")
                }
                if (amount < minimumPayoutAmount) {
                    throw ValidationException("Minimum payout amount is ${minimumPayoutAmount.toPlainString()}")
                }
                if (requestKey != null && requestKey.length > 100) {
                    throw ValidationException("Idempotency-Key must be at most 100 characters")
                }

                // Retry-safe replay: validate the same amount/currency and return
                // rows bound to the existing request, without re-publishing events.
                if (requestKey != null) {
                    val existing =
                        PayoutRequestDAO.find {
                            (PayoutRequestTable.sellerId eq lockedSeller.id) and
                                (PayoutRequestTable.idempotencyKey eq requestKey)
                        }.firstOrNull()
                    if (existing != null) {
                        if (existing.amount.compareTo(amount) != 0) {
                            throw ConflictException("Idempotency-Key was already used with a different amount")
                        }
                        if (normalizedCurrency != null &&
                            !existing.currency.equals(normalizedCurrency, ignoreCase = true)
                        ) {
                            throw ConflictException("Idempotency-Key was already used with a different currency")
                        }
                        val existingRows =
                            SellerPayoutDAO.find {
                                SellerPayoutTable.payoutRequestId eq existing.id
                            }.map { it.toPayoutResponse() }
                        return@retryQuery RequestResult(existingRows, created = false)
                    }
                }

                val openRequest =
                    PayoutRequestDAO.find {
                        (PayoutRequestTable.sellerId eq lockedSeller.id) and
                            (
                                PayoutRequestTable.status inList
                                    listOf(PayoutStatus.REQUESTED.name, PayoutStatus.APPROVED.name)
                            )
                    }.firstOrNull()
                if (openRequest != null) {
                    throw ConflictException("An open payout request already exists for this seller")
                }

                val available =
                    SellerPayoutDAO.find {
                        (SellerPayoutTable.sellerId eq lockedSeller.id) and
                            (SellerPayoutTable.status eq PayoutStatus.PENDING.name) and
                            (SellerPayoutTable.requestedAt.isNull())
                    }.forUpdate()
                        .orderBy(SellerPayoutTable.createdAt to SortOrder.ASC)
                        .toList()
                        .filter { normalizedCurrency == null || it.currency.equals(normalizedCurrency, ignoreCase = true) }

                applyDebtToRows(lockedSeller.id.value, available)
                val claimable = available.filter { it.payoutAmount > BigDecimal.ZERO }
                val currencies = claimable.map { it.currency.uppercase() }.distinct()
                if (currencies.size > 1) {
                    throw ValidationException(
                        "Multiple currencies available (${currencies.joinToString()}); specify a currency",
                    )
                }
                val selectedCurrency = currencies.firstOrNull() ?: normalizedCurrency ?: AppConstants.DEFAULT_CURRENCY

                val balance = claimable.fold(BigDecimal.ZERO) { acc, row -> acc.add(row.payoutAmount) }
                if (balance <= BigDecimal.ZERO) throw ValidationException("No available payout balance to request")
                if (amount > balance) throw ValidationException("Requested amount exceeds available payout balance")
                // Payout rows are order-level and cannot be split safely without a
                // separate request-line table. Require a full withdrawal so a request
                // can never pay out more than the seller asked for.
                if (amount.compareTo(balance) != 0) {
                    throw ValidationException(
                        "Payout requests must withdraw the full available balance (${balance.toPlainString()})",
                    )
                }

                val request =
                    try {
                        PayoutRequestDAO.new {
                            this.sellerId = lockedSeller.id
                            this.idempotencyKey = requestKey
                            this.amount = Money.scale2(amount)
                            this.currency = selectedCurrency
                            this.status = PayoutStatus.REQUESTED.name
                        }
                    } catch (e: Exception) {
                        // Unique (seller, key) race: validate replay params and return winner's rows.
                        if (requestKey != null) {
                            val winner =
                                PayoutRequestDAO.find {
                                    (PayoutRequestTable.sellerId eq lockedSeller.id) and
                                        (PayoutRequestTable.idempotencyKey eq requestKey)
                                }.firstOrNull()
                            if (winner != null) {
                                if (winner.amount.compareTo(amount) != 0) {
                                    throw ConflictException("Idempotency-Key was already used with a different amount")
                                }
                                if (normalizedCurrency != null &&
                                    !winner.currency.equals(normalizedCurrency, ignoreCase = true)
                                ) {
                                    throw ConflictException("Idempotency-Key was already used with a different currency")
                                }
                                return@retryQuery RequestResult(
                                    SellerPayoutDAO.find {
                                        SellerPayoutTable.payoutRequestId eq winner.id
                                    }.map { it.toPayoutResponse() },
                                    created = false,
                                )
                            }
                        }
                        throw e
                    }

                PayoutRequestMetadataStore.updateTx(request.id.value, lockedSeller.id.value) { meta ->
                    meta.copy(payoutMethod = payoutMethod?.trim()?.takeIf { it.isNotBlank() } ?: meta.payoutMethod)
                }
                val now = currentUtc()
                var covered = BigDecimal.ZERO
                val claimed = mutableListOf<SellerPayoutDAO>()
                for (row in claimable) {
                    if (covered >= amount) break
                    row.requestedAt = now
                    row.payoutRequestId = request.id
                    row.status = PayoutStatus.REQUESTED.name
                    row.currency = selectedCurrency
                    row.rejectedAt = null
                    claimed.add(row)
                    covered = covered.add(row.payoutAmount)
                }
                if (covered.compareTo(amount) != 0) {
                    throw ConflictException(
                        "Payout request total ${amount.toPlainString()} does not match attached rows ${covered.toPlainString()}",
                    )
                }
                AppMetrics.payoutsRequested.increment()
                RequestResult(
                    rows = claimed.map { it.toPayoutResponse() },
                    created = true,
                    requestId = request.id.value,
                    sellerId = lockedSeller.id.value,
                    sellerUserId = lockedSeller.userId.value,
                    amount = request.amount,
                    currency = request.currency,
                )
            }
        if (result.created) {
            val requestId = result.requestId
            val userId = result.sellerUserId
            val sellerId = result.sellerId
            if (requestId != null && userId != null && sellerId != null) {
                OutboxPublisher.enqueue(
                    OutboxAggregate.PAYOUT,
                    requestId,
                    PayoutStatusChangedEvent(
                        payoutRequestId = requestId,
                        sellerId = sellerId,
                        userId = userId,
                        status = PayoutStatus.REQUESTED.name,
                        amount = result.amount,
                        currency = result.currency,
                    ),
                )
            }
        }
        return result.rows
    }

    /**
     * Consumes outstanding seller debt against available PENDING rows by
     * appending positive settlement lines to the immutable adjustment ledger.
     */
    private fun applyDebtToRows(
        sellerId: String,
        rows: List<SellerPayoutDAO>,
    ) {
        val debtByCurrency =
            PayoutSupport.outstandingDebtByCurrencyTx(listOf(sellerId.entityID(SellerTable)))
                .toMutableMap()
        if (debtByCurrency.isEmpty()) return
        rows.sortedBy { it.createdAt }.forEach { row ->
            val currency = row.currency.uppercase()
            val remaining = debtByCurrency[currency] ?: BigDecimal.ZERO
            if (remaining <= BigDecimal.ZERO || row.payoutAmount <= BigDecimal.ZERO) return@forEach
            val take = remaining.min(row.payoutAmount)
            if (take <= BigDecimal.ZERO) return@forEach
            row.payoutAmount = row.payoutAmount.subtract(take).max(BigDecimal.ZERO)
            SellerBalanceAdjustmentDAO.new {
                this.sellerId = sellerId.entityID(SellerTable)
                this.orderId = row.orderId
                amount = Money.scale2(take)
                this.currency = currency
                reason = "debt_settled"
            }
            debtByCurrency[currency] = remaining.subtract(take)
            if (row.payoutAmount <= BigDecimal.ZERO) {
                row.payoutAmount = BigDecimal.ZERO.setScale(2)
                row.rejectionReason = "Recovered against outstanding seller debt"
            }
        }
    }
}
