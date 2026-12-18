package com.piashcse.feature.order

import com.piashcse.constants.AppConstants
import com.piashcse.constants.Message
import com.piashcse.database.entities.GiftCardDAO
import com.piashcse.database.entities.GiftCardTable
import com.piashcse.feature.coupon.CouponRules
import com.piashcse.feature.coupon.CouponSnapshot
import com.piashcse.feature.promotion.PromotionMatch
import com.piashcse.feature.tax.TaxQuote
import com.piashcse.feature.tax.TaxService
import com.piashcse.model.response.TaxLineResponse
import com.piashcse.service.PricingService
import com.piashcse.utils.common.Money
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.eq
import java.math.BigDecimal
import java.math.RoundingMode

/** One cart/request line with its resolved tax treatment, in USD pricing terms. */
internal data class PricingLineInput(
    val key: String,
    val shopId: String,
    val productId: String,
    val categoryId: String,
    val taxQuote: TaxQuote,
    val unitPriceUsd: BigDecimal,
    val quantity: Int,
    val isDigital: Boolean,
    val freeShipping: Boolean,
)

/** Fully allocated line amounts in the order currency. */
internal data class PricedLine(
    val key: String,
    val shopId: String,
    val productId: String,
    val discountAmount: BigDecimal,
    val taxAmount: BigDecimal,
    val taxRate: BigDecimal,
    val taxInclusive: Boolean,
    val taxClassId: String?,
    val unitPrice: BigDecimal,
    /** Pre-discount line gross (`unitPrice * quantity`); inclusive tax is inside this value. */
    val grossAmount: BigDecimal,
    /** Gross less allocated coupon/promotion discount; tax is computed on this base. */
    val taxableAmount: BigDecimal,
    val netAmount: BigDecimal,
    /** [com.piashcse.feature.tax.TaxAmounts.gross] (taxable + exclusive tax, or taxable for inclusive). */
    val taxGrossAmount: BigDecimal,
    /** Persisted `order_item.total` semantics: pre-discount line gross. */
    val total: BigDecimal,
)

/** Order-level totals for one shop after coupon/promotion and shipping tax. */
internal data class PricedOrder(
    val shopId: String,
    val lines: List<PricedLine>,
    val subTotal: BigDecimal,
    val shippingCost: BigDecimal,
    val shippingTaxAmount: BigDecimal,
    val taxAmount: BigDecimal,
    val exclusiveTax: BigDecimal,
    val discountAmount: BigDecimal,
    val couponApplied: Boolean,
    val couponCode: String?,
    val couponId: String?,
    val promotionId: String?,
    val total: BigDecimal,
)

internal data class PricingResult(
    val orders: List<PricedOrder>,
    val currency: String,
    val fxRate: BigDecimal,
)

/** Aggregated order-level totals across every split order in a checkout. */
internal data class CheckoutTotals(
    val subTotal: BigDecimal,
    val shippingCost: BigDecimal,
    val taxAmount: BigDecimal,
    val discountAmount: BigDecimal,
    val total: BigDecimal,
)

/**
 * Single allocation engine shared by checkout preview, guest quote and order
 * placement. It:
 * - allocates coupon discounts only to eligible lines and promotions per shop;
 * - distributes cents with a deterministic remainder so split-order totals add up;
 * - taxes inclusive and exclusive lines on the post-discount taxable base;
 * - taxes shipping with the destination shipping quote.
 */
internal object CheckoutPricing {
    private val ZERO = BigDecimal.ZERO.setScale(2)

    /**
     * Allocates an exact 2dp [total] across [weights]. Each share is floored to
     * cents and the remaining cents go to the largest fractional remainders
     * (ties by original order), so the shares always sum exactly to [total].
     */
    fun allocate(
        total: BigDecimal,
        weights: List<BigDecimal>,
    ): List<BigDecimal> {
        if (weights.isEmpty()) return emptyList()
        val target = Money.scale2(total.max(BigDecimal.ZERO))
        val positive = weights.map { it.max(BigDecimal.ZERO) }
        val weightTotal = positive.fold(BigDecimal.ZERO) { acc, weight -> acc.add(weight) }
        if (target <= BigDecimal.ZERO || weightTotal <= BigDecimal.ZERO) {
            return weights.map { ZERO }
        }
        val targetCents = target.movePointRight(2).longValueExact()
        val rawCents =
            positive.map { weight ->
                BigDecimal(targetCents)
                    .multiply(weight)
                    .divide(weightTotal, 12, RoundingMode.DOWN)
            }
        val floorCents = rawCents.map { it.setScale(0, RoundingMode.FLOOR).longValueExact() }
        var remainder = targetCents - floorCents.sum()
        val byRemainder =
            rawCents
                .mapIndexed { index, raw -> index to raw.subtract(BigDecimal(floorCents[index])) }
                .sortedWith(compareByDescending<Pair<Int, BigDecimal>> { it.second }.thenBy { it.first })
        val resultCents = floorCents.toMutableList()
        var cursor = 0
        while (remainder > 0) {
            val index = byRemainder[cursor % byRemainder.size].first
            resultCents[index] = resultCents[index] + 1
            remainder -= 1
            cursor += 1
        }
        return resultCents.map { BigDecimal(it).movePointLeft(2).setScale(2) }
    }

    /** Validates a gift card for a quote preview; null when valid or not supplied. */
    fun giftCardPreviewError(giftCardCode: String?): String? {
        val code = giftCardCode?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val card =
            GiftCardDAO.find { GiftCardTable.code eq code.uppercase() }.firstOrNull()
                ?: return "Gift card not found"
        if (!card.isUsable()) return "Gift card is not active or has expired"
        if (!card.currency.equals(AppConstants.DEFAULT_CURRENCY, ignoreCase = true)) {
            return "Only USD gift cards are supported"
        }
        return null
    }

    /** Builds priced line inputs from a locked checkout context. */
    fun pricingLines(
        context: CheckoutContext,
        taxService: TaxService,
        userId: String,
        businessTaxId: String?,
    ): List<PricingLineInput> =
        context.cartItems.map { cartItem ->
            val product =
                context.productsMap[cartItem.productId.value]
                    ?: throw ValidationException(Message.Orders.PRODUCT_NOT_FOUND)
            val variant = cartItem.variantId?.value?.let(context.variantsMap::get)
            val shopId =
                product.shopId?.value
                    ?: throw ValidationException(Message.Orders.productDoesNotBelongToShop(product.id.value))
            val quote =
                taxService.resolve(
                    country = context.taxCountry,
                    region = context.taxRegion,
                    categoryId = product.categoryId.value,
                    taxClassId = product.taxClassId?.value,
                    userId = userId,
                    businessTaxId = businessTaxId,
                )
            PricingLineInput(
                key = cartItem.id.value,
                shopId = shopId,
                productId = product.id.value,
                categoryId = product.categoryId.value,
                taxQuote = quote,
                unitPriceUsd = PricingService.unitPriceUsd(product, variant),
                quantity = cartItem.quantity,
                isDigital = product.isDigital,
                freeShipping = product.freeShipping,
            )
        }

    /** Resolves the shipping tax quote with the same destination as the cart lines. */
    fun shippingTaxQuote(
        context: CheckoutContext,
        taxService: TaxService,
        userId: String,
        businessTaxId: String?,
    ): TaxQuote =
        taxService.resolve(
            country = context.taxCountry,
            region = context.taxRegion,
            categoryId = null,
            taxClassId = null,
            userId = userId,
            businessTaxId = businessTaxId,
        )

    fun shopSubtotalsUsd(lines: List<PricingLineInput>): Map<String, BigDecimal> =
        lines
            .groupBy { it.shopId }
            .mapValues { (_, shopLines) ->
                PricingService.subtotal(shopLines.map { it.unitPriceUsd to it.quantity })
            }

    fun taxLines(
        lines: List<PricingLineInput>,
        orders: List<PricedOrder>,
    ): List<TaxLineResponse> {
        val lineOrder = lines.mapIndexed { index, line -> line.key to index }.toMap()
        return orders
            .flatMap { it.lines }
            .sortedBy { lineOrder[it.key] ?: Int.MAX_VALUE }
            .map { line ->
                TaxLineResponse(
                    productId = line.productId,
                    taxClassId = line.taxClassId,
                    rate = line.taxRate.toPlainString(),
                    inclusive = line.taxInclusive,
                    netAmount = line.netAmount.toPlainString(),
                    taxAmount = line.taxAmount.toPlainString(),
                    grossAmount = line.taxGrossAmount.toPlainString(),
                )
            }
    }

    fun totals(orders: List<PricedOrder>): CheckoutTotals {
        fun sum(selector: (PricedOrder) -> BigDecimal): BigDecimal = orders.fold(BigDecimal.ZERO) { acc, order -> acc.add(selector(order)) }
        return CheckoutTotals(
            subTotal = sum { it.subTotal },
            shippingCost = sum { it.shippingCost },
            taxAmount = sum { it.taxAmount },
            discountAmount = sum { it.discountAmount },
            total = sum { it.total },
        )
    }

    fun compute(
        lines: List<PricingLineInput>,
        fxRate: BigDecimal,
        currency: String,
        shippingMethodPriceUsd: BigDecimal,
        pickup: Boolean,
        freeShippingReached: Boolean,
        shippingTaxQuote: TaxQuote,
        coupon: CouponSnapshot? = null,
        couponDiscountUsd: BigDecimal? = null,
        couponCode: String? = null,
        couponId: String? = null,
        promotionByShop: Map<String, PromotionMatch> = emptyMap(),
    ): PricingResult {
        if (lines.isEmpty()) {
            return PricingResult(emptyList(), currency, fxRate)
        }
        val pricedInputs =
            lines.map { line ->
                val unitPrice = PricingService.toCurrency(line.unitPriceUsd, fxRate)
                Triple(line, unitPrice, Money.unitTotal(unitPrice, line.quantity))
            }
        val pricedByKey = pricedInputs.associateBy { it.first.key }
        val grossByKey = pricedInputs.associate { (line, _, gross) -> line.key to gross }

        val couponShares = mutableMapOf<String, BigDecimal>()
        val couponEligibleKeys = mutableSetOf<String>()
        if (coupon != null && couponDiscountUsd != null) {
            val eligible = pricedInputs.filter { (line, _, _) -> CouponRules.matches(coupon, line.shopId, line.categoryId) }
            eligible.forEach { (line, _, _) -> couponEligibleKeys.add(line.key) }
            val eligibleTotal = eligible.fold(BigDecimal.ZERO) { acc, (_, _, gross) -> acc.add(gross) }
            val appliedDiscount =
                PricingService
                    .toCurrency(couponDiscountUsd, fxRate)
                    .max(BigDecimal.ZERO)
                    .min(eligibleTotal)
                    .max(BigDecimal.ZERO)
            val shares = allocate(appliedDiscount, eligible.map { (_, _, gross) -> gross })
            eligible.forEachIndexed { index, (line, _, _) -> couponShares[line.key] = shares[index] }
        }

        val promotionShares = mutableMapOf<String, BigDecimal>()
        val orders = mutableListOf<PricedOrder>()

        lines.groupBy { it.shopId }.forEach { (shopId, shopLines) ->
            val shopSubtotal = shopLines.fold(BigDecimal.ZERO) { acc, line -> acc.add(grossByKey[line.key] ?: ZERO) }
            val promotion = promotionByShop[shopId]
            val promoDiscountOrderCurrency =
                if (coupon == null && promotion != null) {
                    PricingService
                        .toCurrency(promotion.discount, fxRate)
                        .max(BigDecimal.ZERO)
                        .min(shopSubtotal)
                        .max(BigDecimal.ZERO)
                } else {
                    ZERO
                }
            val promoShareList = allocate(promoDiscountOrderCurrency, shopLines.map { grossByKey[it.key] ?: ZERO })
            shopLines.forEachIndexed { index, line -> promotionShares[line.key] = promoShareList[index] }

            val pricedLines =
                shopLines.map { line ->
                    val (_, unitPrice, gross) = pricedByKey.getValue(line.key)
                    val combinedDiscount =
                        (couponShares[line.key] ?: ZERO)
                            .add(promotionShares[line.key] ?: ZERO)
                            .min(gross)
                            .max(BigDecimal.ZERO)
                    val taxable = gross.subtract(combinedDiscount).max(BigDecimal.ZERO)
                    val amounts = TaxService.applyTax(taxable, line.taxQuote)
                    PricedLine(
                        key = line.key,
                        shopId = shopId,
                        productId = line.productId,
                        discountAmount = Money.scale2(combinedDiscount),
                        taxAmount = Money.scale2(amounts.tax),
                        taxRate = line.taxQuote.rate,
                        taxInclusive = line.taxQuote.inclusive,
                        taxClassId = line.taxQuote.taxClassId,
                        unitPrice = unitPrice,
                        grossAmount = Money.scale2(gross),
                        taxableAmount = Money.scale2(taxable),
                        netAmount = Money.scale2(amounts.net),
                        taxGrossAmount = Money.scale2(amounts.gross),
                        total = Money.scale2(gross),
                    )
                }

            val allDigital = shopLines.all { it.isDigital }
            val allFreeShipping = shopLines.filter { !it.isDigital }.all { it.freeShipping }
            val baseShipping =
                if (pickup || freeShippingReached || allDigital || allFreeShipping) {
                    ZERO
                } else {
                    PricingService.toCurrency(shippingMethodPriceUsd, fxRate)
                }
            val shippingCost =
                if (coupon == null && promotion?.freeShipping == true) ZERO else baseShipping
            val shippingAmounts = TaxService.applyTax(shippingCost, shippingTaxQuote)
            val shippingTax = Money.scale2(shippingAmounts.tax)
            val shippingExclusiveTax = if (shippingTaxQuote.inclusive) ZERO else shippingTax

            val orderSubTotal = pricedLines.fold(BigDecimal.ZERO) { acc, line -> acc.add(line.grossAmount) }
            val orderDiscount = pricedLines.fold(BigDecimal.ZERO) { acc, line -> acc.add(line.discountAmount) }
            val itemTax = pricedLines.fold(BigDecimal.ZERO) { acc, line -> acc.add(line.taxAmount) }
            val itemExclusiveTax =
                pricedLines.filter { !it.taxInclusive }.fold(BigDecimal.ZERO) { acc, line -> acc.add(line.taxAmount) }
            val couponApplied = coupon != null && shopLines.any { it.key in couponEligibleKeys }
            val orderTotal =
                Money.scale2(
                    orderSubTotal
                        .subtract(orderDiscount)
                        .max(BigDecimal.ZERO)
                        .add(shippingCost)
                        .add(itemExclusiveTax)
                        .add(shippingExclusiveTax),
                )
            orders +=
                PricedOrder(
                    shopId = shopId,
                    lines = pricedLines,
                    subTotal = orderSubTotal,
                    shippingCost = Money.scale2(shippingCost),
                    shippingTaxAmount = shippingTax,
                    taxAmount = Money.scale2(itemTax.add(shippingTax)),
                    exclusiveTax = Money.scale2(itemExclusiveTax.add(shippingExclusiveTax)),
                    discountAmount = orderDiscount,
                    couponApplied = couponApplied,
                    couponCode = if (couponApplied) couponCode else null,
                    couponId = if (couponApplied) couponId else null,
                    promotionId = if (coupon == null) promotion?.id else null,
                    total = orderTotal,
                )
        }
        return PricingResult(orders, currency, fxRate)
    }
}
