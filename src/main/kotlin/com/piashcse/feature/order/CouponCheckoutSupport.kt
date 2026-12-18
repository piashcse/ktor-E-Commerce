package com.piashcse.feature.order

import com.piashcse.constants.Message
import com.piashcse.database.entities.CouponDAO
import com.piashcse.database.entities.CouponTable
import com.piashcse.database.entities.CouponUsageDAO
import com.piashcse.database.entities.CouponUsageTable
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.feature.coupon.CouponLine
import com.piashcse.feature.coupon.CouponRules
import com.piashcse.feature.coupon.CouponSnapshot
import com.piashcse.feature.coupon.toSnapshot
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import java.math.BigDecimal

/** Coupon lookup and pricing helpers shared by placement and checkout preview. */
internal object CouponCheckoutSupport {
    /**
     * Loads and validates a coupon for the current pricing path. User/usage
     * checks live in [CouponRules] so every checkout entry point agrees.
     */
    fun load(
        code: String,
        forUpdate: Boolean = false,
        userId: String? = null,
    ): CouponDAO {
        val query = CouponDAO.find { (CouponTable.code eq CouponRules.normalize(code)) and (CouponTable.isActive eq true) }
        val coupon =
            (if (forUpdate) query.forUpdate() else query).firstOrNull()
                ?: throw ValidationException(Message.Orders.INVALID_COUPON)
        val usedByUser =
            userId?.let {
                CouponUsageDAO
                    .find {
                        (CouponUsageTable.couponId eq coupon.id) and
                            (CouponUsageTable.userId eq it.entityID(UserTable))
                    }.toList()
                    .map { row -> row.checkoutReference ?: row.id.value }
                    .distinct()
                    .size
            } ?: 0
        CouponRules.rejection(coupon.toSnapshot(), currentUtc(), usedByUser)?.let { throw ValidationException(it) }
        return coupon
    }

    private fun couponLines(lines: List<PricingLineInput>): List<CouponLine> =
        lines.map {
            CouponLine(
                productShopId = it.shopId,
                productCategoryId = it.categoryId,
                unitPriceUsd = it.unitPriceUsd,
                quantity = it.quantity,
            )
        }

    fun eligibleSubtotalUsd(
        coupon: CouponSnapshot,
        lines: List<PricingLineInput>,
    ): BigDecimal = CouponRules.eligibleSubtotalUsd(coupon, couponLines(lines))

    /** Validates coupon eligibility/usage for a quote and returns its USD discount. */
    fun quoteDiscount(
        coupon: CouponSnapshot,
        lines: List<PricingLineInput>,
    ): BigDecimal {
        val eligibleUsd = eligibleSubtotalUsd(coupon, lines)
        CouponRules.eligibilityError(coupon, eligibleUsd)?.let { throw ValidationException(it) }
        val eligibleShopCount =
            lines
                .filter { CouponRules.matches(coupon, it.shopId, it.categoryId) }
                .map { it.shopId }
                .distinct()
                .size
        if (coupon.usageLimit != null && coupon.usageCount + eligibleShopCount > coupon.usageLimit) {
            throw ValidationException(Message.Orders.COUPON_LIMIT_REACHED)
        }
        return CouponRules.discountUsd(coupon, eligibleUsd)
    }
}
