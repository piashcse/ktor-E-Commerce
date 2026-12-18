package com.piashcse.feature.payout

import com.piashcse.constants.AppConstants
import com.piashcse.constants.KycStatus
import com.piashcse.constants.PayoutStatus
import com.piashcse.constants.ShopStatus
import com.piashcse.database.entities.SellerBalanceAdjustmentDAO
import com.piashcse.database.entities.SellerBalanceAdjustmentTable
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SellerPayoutDAO
import com.piashcse.database.entities.SellerPayoutTable
import com.piashcse.database.entities.ShopDAO
import com.piashcse.database.entities.UserDAO
import com.piashcse.feature.seller.SellerScope
import com.piashcse.utils.common.Money
import com.piashcse.utils.extension.requireSellerByUserId
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import java.math.BigDecimal

/** Shared seller scope, eligibility and currency-grouped balance helpers. */
internal object PayoutSupport {
    private val currencyPattern = Regex("^[A-Z]{3}$")

    data class PayoutEligibility(
        val eligible: Boolean,
        val blockedReason: String?,
        val shopApproved: Boolean,
        val kycVerified: Boolean,
    )

    data class SellerBalances(
        val availableByCurrency: Map<String, BigDecimal>,
        val pendingRequestByCurrency: Map<String, BigDecimal>,
        val debtByCurrency: Map<String, BigDecimal>,
    )

    fun normalizeCurrency(currency: String?): String? =
        currency?.takeIf { it.isNotBlank() }?.trim()?.uppercase()?.also {
            if (!currencyPattern.matches(it)) throw ValidationException("Currency must be a 3-letter ISO code")
        }

    fun sellerIdsFor(sellerUserId: String): List<EntityID<String>> = SellerScope.sellerIdsForUserId(sellerUserId)

    fun sellersFor(sellerUserId: String): List<SellerDAO> = SellerScope.sellersForUserId(sellerUserId)

    fun eligibilityFor(
        seller: SellerDAO,
        actingUserId: String? = seller.userId.value,
    ): PayoutEligibility {
        val actingUser = UserDAO.findById(actingUserId ?: seller.userId.value)
        val userActive = actingUser?.isActive == true
        val shop = seller.shopId?.value?.let { ShopDAO.findById(it) }
        val shopApproved = seller.status == ShopStatus.APPROVED && shop?.status == ShopStatus.APPROVED
        val kycVerified = seller.kycStatus == KycStatus.VERIFIED
        val blocked =
            when {
                !userActive -> "Seller account is inactive"
                seller.status != ShopStatus.APPROVED -> "Seller is not approved for payouts"
                shop == null || shop.status != ShopStatus.APPROVED -> "Shop is not approved"
                !kycVerified -> "Seller KYC must be verified before payouts"
                else -> null
            }
        return PayoutEligibility(
            eligible = blocked == null,
            blockedReason = blocked,
            shopApproved = shopApproved,
            kycVerified = kycVerified,
        )
    }

    fun requireActiveSeller(sellerUserId: String): SellerDAO {
        val seller = requireSellerByUserId(sellerUserId)
        val eligibility = eligibilityFor(seller, sellerUserId)
        if (!eligibility.eligible) throw ForbiddenException(eligibility.blockedReason ?: "Seller is not eligible for payouts")
        return seller
    }

    /**
     * Outstanding debt is derived from the append-only adjustment ledger:
     * negative refund/chargeback lines minus positive debt-settlement credits.
     * Legacy rows already marked settled are ignored.
     */
    fun outstandingDebtByCurrencyTx(sellerIds: List<EntityID<String>>): Map<String, BigDecimal> {
        if (sellerIds.isEmpty()) return emptyMap()
        val rows =
            SellerBalanceAdjustmentDAO
                .find {
                    (SellerBalanceAdjustmentTable.sellerId inList sellerIds) and
                        SellerBalanceAdjustmentTable.settledAt.isNull()
                }.toList()
        return rows
            .groupBy { it.currency.uppercase() }
            .mapValues { (_, currencyRows) ->
                val net = currencyRows.fold(BigDecimal.ZERO) { acc, row -> acc.add(row.amount) }
                if (net < BigDecimal.ZERO) net.negate() else BigDecimal.ZERO
            }.filterValues { it > BigDecimal.ZERO }
    }

    /** Currency-grouped available (PENDING unreserved) and pending-request totals. */
    fun balancesForSellersTx(sellerIds: List<EntityID<String>>): SellerBalances {
        if (sellerIds.isEmpty()) {
            return SellerBalances(emptyMap(), emptyMap(), emptyMap())
        }
        val pendingRows =
            SellerPayoutDAO
                .find {
                    (SellerPayoutTable.sellerId inList sellerIds) and
                        (SellerPayoutTable.status eq PayoutStatus.PENDING.name) and
                        SellerPayoutTable.requestedAt.isNull()
                }.toList()
        val requestedRows =
            SellerPayoutDAO
                .find {
                    (SellerPayoutTable.sellerId inList sellerIds) and
                        (
                            SellerPayoutTable.status inList
                                listOf(PayoutStatus.REQUESTED.name, PayoutStatus.APPROVED.name)
                        )
                }.toList()
        val debt = outstandingDebtByCurrencyTx(sellerIds)
        val grossAvailable = sumByCurrency(pendingRows)
        val available =
            grossAvailable
                .mapValues { (currency, amount) ->
                    amount.subtract(debt[currency] ?: BigDecimal.ZERO).max(BigDecimal.ZERO)
                }.filterValues { it > BigDecimal.ZERO }
        val pendingRequests = sumByCurrency(requestedRows)
        return SellerBalances(available, pendingRequests, debt)
    }

    private fun sumByCurrency(rows: List<SellerPayoutDAO>): Map<String, BigDecimal> =
        rows
            .groupBy { it.currency.uppercase() }
            .mapValues { (_, currencyRows) ->
                currencyRows.fold(BigDecimal.ZERO) { acc, row -> acc.add(row.payoutAmount) }
            }

    fun primaryCurrency(balances: Map<String, BigDecimal>): String =
        if (balances.containsKey(AppConstants.DEFAULT_CURRENCY)) {
            AppConstants.DEFAULT_CURRENCY
        } else {
            balances.keys.sorted().firstOrNull() ?: AppConstants.DEFAULT_CURRENCY
        }

    fun stringBalances(balances: Map<String, BigDecimal>): Map<String, String> =
        balances.toSortedMap().mapValues { (_, value) -> Money.str(value) }
}
