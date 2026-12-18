package com.piashcse.feature.order

import com.piashcse.constants.AppConstants
import com.piashcse.constants.Message
import com.piashcse.feature.config.StorefrontSettings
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
                Money
                    .scale2(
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
        val locale =
            com.piashcse.constants.Localization
                .normalize(checkoutRequest.locale)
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
            val lines =
                CheckoutPricing.pricingLines(context, taxService, userId, checkoutRequest.businessTaxId)
            if (lines.isEmpty()) throw ValidationException(Message.Cart.EMPTY_CART)
            val subtotalUsd = PricingService.subtotal(lines.map { it.unitPriceUsd to it.quantity })
            val shippingTaxQuote =
                CheckoutPricing.shippingTaxQuote(context, taxService, userId, checkoutRequest.businessTaxId)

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
                    val discountUsd = CouponCheckoutSupport.quoteDiscount(snapshot, lines)
                    couponSnapshot = snapshot
                    couponDiscountUsd = discountUsd
                } catch (error: ValidationException) {
                    couponError = error.message ?: "Coupon is not valid"
                }
            } else {
                promotionByShop =
                    promotionService.evaluatePreviewForShopsTx(CheckoutPricing.shopSubtotalsUsd(lines))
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

            val taxLines = CheckoutPricing.taxLines(lines, pricing.orders)
            val totals = CheckoutPricing.totals(pricing.orders)

            var response =
                CheckoutSummaryResponse(
                    subTotal = totals.subTotal.toPlainString(),
                    shippingCost = totals.shippingCost.toPlainString(),
                    taxAmount = totals.taxAmount.toPlainString(),
                    taxInclusive =
                        taxLines.any { it.inclusive } ||
                            (totals.shippingCost > BigDecimal.ZERO && shippingTaxQuote.inclusive),
                    discountAmount = totals.discountAmount.toPlainString(),
                    total = totals.total.toPlainString(),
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
