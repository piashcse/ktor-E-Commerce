package com.piashcse.feature.order

import com.piashcse.constants.AppConstants
import com.piashcse.constants.Message
import com.piashcse.feature.config.StorefrontSettings
import com.piashcse.feature.coupon.CouponLine
import com.piashcse.feature.coupon.CouponRules
import com.piashcse.feature.coupon.CouponSnapshot
import com.piashcse.feature.coupon.toSnapshot
import com.piashcse.feature.i18n.I18nService
import com.piashcse.feature.loyalty.LoyaltyService
import com.piashcse.feature.promotion.PromotionMatch
import com.piashcse.feature.promotion.PromotionService
import com.piashcse.feature.tax.TaxService
import com.piashcse.model.request.CheckoutRequest
import com.piashcse.model.response.CheckoutSummaryResponse
import com.piashcse.model.response.TaxLineResponse
import com.piashcse.service.FxService
import com.piashcse.service.PricingService
import com.piashcse.utils.common.Money
import com.piashcse.utils.extension.query
import com.piashcse.utils.validator.ValidationException
import java.math.BigDecimal
import java.math.RoundingMode

/** Builds the server-owned checkout quote shown before order placement. */
internal class CheckoutPreviewService(
    private val fxService: FxService,
    private val taxService: TaxService,
    private val promotionService: PromotionService,
    private val loyaltyService: LoyaltyService,
) {
    private val i18n = I18nService()

    private fun pricingLines(
        context: CheckoutContext,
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

    private fun applyWalletPreview(
        response: CheckoutSummaryResponse,
        request: CheckoutRequest,
        userId: String,
        fxRate: BigDecimal,
    ): CheckoutSummaryResponse {
        val giftError = CheckoutPricing.giftCardPreviewError(request.giftCardCode)
        val preview =
            loyaltyService.redemptionPreviewTx(
                userId = userId,
                points = request.usePoints,
                walletCreditUsd = request.walletCredit,
                giftCardCode = if (giftError == null) request.giftCardCode else null,
            )
        val responseTotal = BigDecimal(response.total)
        val totalUsd = responseTotal.divide(fxRate, 2, RoundingMode.HALF_UP)
        val walletUsd = preview.pointsUsd.add(preview.creditUsd).min(totalUsd)
        val giftUsd =
            if (giftError == null) {
                preview.giftCardUsd.min(totalUsd.subtract(walletUsd).max(BigDecimal.ZERO))
            } else {
                BigDecimal.ZERO
            }
        val walletDiscount = PricingService.toCurrency(walletUsd, fxRate).min(responseTotal)
        val giftDiscount =
            PricingService.toCurrency(giftUsd, fxRate).min(responseTotal.subtract(walletDiscount).max(BigDecimal.ZERO))
        return response.copy(
            walletDiscount = walletDiscount.toPlainString(),
            giftCardDiscount = giftDiscount.toPlainString(),
            giftCardError = giftError,
            total =
                Money.scale2(
                    responseTotal.subtract(walletDiscount).subtract(giftDiscount).max(BigDecimal.ZERO),
                ).toPlainString(),
            pointsBalance = preview.pointsAvailable,
            storeCreditBalance = preview.creditAvailable.toPlainString(),
        )
    }

    private fun formatSummary(
        response: CheckoutSummaryResponse,
        currency: String,
        checkoutRequest: CheckoutRequest,
        fxRate: BigDecimal,
        subUsd: BigDecimal,
    ): CheckoutSummaryResponse {
        val locale = com.piashcse.constants.Localization.normalize(checkoutRequest.locale)
        return response.copy(
            locale = locale,
            freeShippingThreshold =
                PricingService.toCurrency(StorefrontSettings.freeShippingThreshold, fxRate).toPlainString(),
            freeShippingRemaining =
                PricingService.toCurrency(StorefrontSettings.freeShippingRemaining(subUsd), fxRate).toPlainString(),
            formattedSubTotal = i18n.formatMoney(BigDecimal(response.subTotal), currency, locale),
            formattedShipping = i18n.formatMoney(BigDecimal(response.shippingCost), currency, locale),
            formattedTax = i18n.formatMoney(BigDecimal(response.taxAmount), currency, locale),
            formattedDiscount = i18n.formatMoney(BigDecimal(response.discountAmount), currency, locale),
            formattedTotal = i18n.formatMoney(BigDecimal(response.total), currency, locale),
        )
    }

    @Suppress("LongMethod")
    suspend fun summary(
        userId: String,
        checkoutRequest: CheckoutRequest,
    ): CheckoutSummaryResponse {
        val currency = checkoutRequest.currency.uppercase()
        val fxRate = if (currency != AppConstants.DEFAULT_CURRENCY) fxService.rateTo(currency) else BigDecimal.ONE
        return query {
            val context = CheckoutContextLoader.load(userId, checkoutRequest)
            val lines = pricingLines(context, userId, checkoutRequest.businessTaxId)
            if (lines.isEmpty()) throw ValidationException(Message.Cart.EMPTY_CART)
            val subtotalUsd = PricingService.subtotal(lines.map { it.unitPriceUsd to it.quantity })
            val shippingTaxQuote =
                taxService.resolve(
                    country = context.taxCountry,
                    region = context.taxRegion,
                    categoryId = null,
                    taxClassId = null,
                    userId = userId,
                    businessTaxId = checkoutRequest.businessTaxId,
                )

            val rawCoupon = checkoutRequest.couponCode?.trim()?.takeIf { it.isNotBlank() }
            val normalizedCoupon = rawCoupon?.let { CouponRules.normalize(it) }
            var couponSnapshot: CouponSnapshot? = null
            var couponDiscountUsd: BigDecimal? = null
            var couponError: String? = null
            var promotionByShop: Map<String, PromotionMatch> = emptyMap()

            if (normalizedCoupon != null) {
                try {
                    val coupon = CouponCheckoutSupport.load(normalizedCoupon, userId = userId)
                    val snapshot = coupon.toSnapshot()
                    val couponLines =
                        lines.map {
                            CouponLine(
                                productShopId = it.shopId,
                                productCategoryId = it.categoryId,
                                unitPriceUsd = it.unitPriceUsd,
                                quantity = it.quantity,
                            )
                        }
                    val eligibleUsd = CouponRules.eligibleSubtotalUsd(snapshot, couponLines)
                    CouponRules.eligibilityError(snapshot, eligibleUsd)?.let { throw ValidationException(it) }
                    val eligibleShopCount =
                        lines.filter { CouponRules.matches(snapshot, it.shopId, it.categoryId) }
                            .map { it.shopId }
                            .distinct()
                            .size
                    if (snapshot.usageLimit != null && snapshot.usageCount + eligibleShopCount > snapshot.usageLimit) {
                        throw ValidationException(Message.Orders.COUPON_LIMIT_REACHED)
                    }
                    couponSnapshot = snapshot
                    couponDiscountUsd = CouponRules.discountUsd(snapshot, eligibleUsd)
                } catch (error: ValidationException) {
                    couponError = error.message ?: "Coupon is not valid"
                }
            } else {
                val shopSubtotalsUsd =
                    lines.groupBy { it.shopId }
                        .mapValues { (_, shopLines) ->
                            PricingService.subtotal(shopLines.map { it.unitPriceUsd to it.quantity })
                        }
                val rawMatches = promotionService.evaluateForShopsTx(shopSubtotalsUsd)
                // Preview only displays a promotion when its remaining usage can
                // cover every matched split order (placement reserves atomically).
                promotionByShop =
                    rawMatches.entries
                        .groupBy { it.value.id }
                        .flatMap { (_, entries) ->
                            val limit = entries.first().value.usageLimit
                            val used = entries.first().value.usageCount
                            if (limit == null || used + entries.size <= limit) entries else emptyList()
                        }.associate { it.key to it.value }
            }

            val pricing =
                CheckoutPricing.compute(
                    lines = lines,
                    fxRate = fxRate,
                    currency = currency,
                    shippingMethodPriceUsd = context.shippingMethod.price,
                    pickup = context.pickupWarehouse != null,
                    freeShippingReached = StorefrontSettings.freeShippingReached(subtotalUsd),
                    shippingTaxQuote = shippingTaxQuote,
                    coupon = couponSnapshot,
                    couponDiscountUsd = couponDiscountUsd,
                    couponCode = normalizedCoupon,
                    promotionByShop = promotionByShop,
                )

            val lineOrder = lines.mapIndexed { index, line -> line.key to index }.toMap()
            val taxLines =
                pricing.orders.flatMap { it.lines }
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
            val subTotal = pricing.orders.fold(BigDecimal.ZERO) { acc, order -> acc.add(order.subTotal) }
            val shippingCost = pricing.orders.fold(BigDecimal.ZERO) { acc, order -> acc.add(order.shippingCost) }
            val taxAmount = pricing.orders.fold(BigDecimal.ZERO) { acc, order -> acc.add(order.taxAmount) }
            val discountAmount = pricing.orders.fold(BigDecimal.ZERO) { acc, order -> acc.add(order.discountAmount) }
            val total = pricing.orders.fold(BigDecimal.ZERO) { acc, order -> acc.add(order.total) }

            var response =
                CheckoutSummaryResponse(
                    subTotal = subTotal.toPlainString(),
                    shippingCost = shippingCost.toPlainString(),
                    taxAmount = taxAmount.toPlainString(),
                    taxInclusive = taxLines.any { it.inclusive } || (shippingCost > BigDecimal.ZERO && shippingTaxQuote.inclusive),
                    discountAmount = discountAmount.toPlainString(),
                    total = total.toPlainString(),
                    itemCount = context.cartItems.sumOf { it.quantity },
                    currency = currency,
                    taxLines = taxLines,
                    couponCode = normalizedCoupon,
                    couponValid = normalizedCoupon?.let { couponError == null },
                    couponError = couponError,
                )
            response = applyWalletPreview(response, checkoutRequest, userId, fxRate)
            formatSummary(response, currency, checkoutRequest, fxRate, subtotalUsd)
        }
    }
}
