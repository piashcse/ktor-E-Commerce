package com.piashcse.feature.order

import com.piashcse.constants.CouponDiscountType
import com.piashcse.feature.coupon.CouponSnapshot
import com.piashcse.feature.promotion.PromotionMatch
import com.piashcse.feature.tax.TaxQuote
import java.math.BigDecimal
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class CheckoutPricingTest {
    private val zeroTax = TaxQuote(rate = BigDecimal.ZERO, inclusive = false)
    private val lineTax = TaxQuote(rate = BigDecimal("0.10"), inclusive = false)

    private fun coupon(categoryId: String? = null) =
        CouponSnapshot(
            discountType = CouponDiscountType.FIXED,
            discountValue = BigDecimal("10.00"),
            minOrderAmount = BigDecimal.ZERO,
            maxDiscountAmount = null,
            startDate = LocalDateTime.of(2026, 1, 1, 0, 0),
            endDate = LocalDateTime.of(2027, 1, 1, 0, 0),
            usageLimit = null,
            usageCount = 0,
            perUserLimit = 1,
            shopId = null,
            categoryId = categoryId,
            isActive = true,
        )

    private fun line(
        key: String,
        shop: String,
        category: String = "cat-1",
        price: String = "100.00",
        quantity: Int = 1,
        tax: TaxQuote = zeroTax,
        digital: Boolean = false,
        freeShipping: Boolean = false,
    ) = PricingLineInput(
        key = key,
        shopId = shop,
        productId = "product-$key",
        categoryId = category,
        taxQuote = tax,
        unitPriceUsd = BigDecimal(price),
        quantity = quantity,
        isDigital = digital,
        freeShipping = freeShipping,
    )

    @Test
    fun `allocation distributes exact remainder cents`() {
        val shares = CheckoutPricing.allocate(BigDecimal("10.00"), listOf(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE))
        assertEquals(listOf(BigDecimal("3.34"), BigDecimal("3.33"), BigDecimal("3.33")), shares)
        assertEquals(BigDecimal("10.00"), shares.fold(BigDecimal.ZERO, BigDecimal::add))
    }

    @Test
    fun `coupon only discounts eligible lines and taxes exclusive lines post-discount`() {
        val result =
            CheckoutPricing.compute(
                lines =
                    listOf(
                        line("a", "shop-1", category = "cat-1", price = "100.00", tax = lineTax),
                        line("b", "shop-1", category = "cat-2", price = "50.00", tax = lineTax),
                    ),
                fxRate = BigDecimal.ONE,
                currency = "USD",
                shippingMethodPriceUsd = BigDecimal.ZERO,
                pickup = false,
                freeShippingReached = true,
                shippingTaxQuote = zeroTax,
                coupon = coupon(categoryId = "cat-1"),
                couponDiscountUsd = BigDecimal("10.00"),
                couponCode = "SAVE10",
                couponId = "coupon-1",
            )
        val order = result.orders.single()
        assertEquals(BigDecimal("10.00"), order.lines.first { it.key == "a" }.discountAmount)
        assertEquals(BigDecimal("9.00"), order.lines.first { it.key == "a" }.taxAmount)
        assertEquals(BigDecimal("50.00"), order.lines.first { it.key == "b" }.taxableAmount)
        assertEquals(BigDecimal("5.00"), order.lines.first { it.key == "b" }.taxAmount)
        assertEquals(BigDecimal("150.00"), order.subTotal)
        assertEquals(BigDecimal("10.00"), order.discountAmount)
        assertEquals(BigDecimal("14.00"), order.taxAmount)
        assertEquals(BigDecimal("154.00"), order.total)
        assertEquals("SAVE10", order.couponCode)
        assertEquals("coupon-1", order.couponId)
    }

    @Test
    fun `inclusive line tax is carved from the post-discount gross`() {
        val inclusive = TaxQuote(rate = BigDecimal("0.10"), inclusive = true)
        val result =
            CheckoutPricing.compute(
                lines = listOf(line("a", "shop-1", price = "110.00", tax = inclusive)),
                fxRate = BigDecimal.ONE,
                currency = "USD",
                shippingMethodPriceUsd = BigDecimal.ZERO,
                pickup = false,
                freeShippingReached = true,
                shippingTaxQuote = zeroTax,
                coupon = coupon(),
                couponDiscountUsd = BigDecimal("11.00"),
                couponCode = "SAVE11",
            )
        val order = result.orders.single()
        val priced = order.lines.single()
        assertEquals(BigDecimal("99.00"), priced.taxableAmount)
        assertEquals(BigDecimal("90.00"), priced.netAmount)
        assertEquals(BigDecimal("9.00"), priced.taxAmount)
        assertEquals(BigDecimal("99.00"), order.total)
        assertEquals(BigDecimal("0.00"), order.exclusiveTax)
    }

    @Test
    fun `split shop coupon remainder adds up to the exact discount`() {
        val result =
            CheckoutPricing.compute(
                lines =
                    listOf(
                        line("a", "shop-1", price = "10.00"),
                        line("b", "shop-2", price = "10.00"),
                        line("c", "shop-3", price = "10.00"),
                    ),
                fxRate = BigDecimal.ONE,
                currency = "USD",
                shippingMethodPriceUsd = BigDecimal.ZERO,
                pickup = false,
                freeShippingReached = true,
                shippingTaxQuote = zeroTax,
                coupon = coupon(),
                couponDiscountUsd = BigDecimal("10.00"),
                couponCode = "SAVE10",
            )
        val discounts = result.orders.map { it.discountAmount }
        assertEquals(BigDecimal("10.00"), discounts.fold(BigDecimal.ZERO, BigDecimal::add))
        assertEquals(BigDecimal("20.00"), result.orders.fold(BigDecimal.ZERO) { acc, o -> acc.add(o.total) })
    }

    @Test
    fun `seller promotion applies only to its shop`() {
        val promotion =
            PromotionMatch(
                id = "promo-1",
                name = "Seller promo",
                type = com.piashcse.constants.PromotionType.FIXED,
                discount = BigDecimal("10.00"),
                freeShipping = false,
            )
        val result =
            CheckoutPricing.compute(
                lines =
                    listOf(
                        line("a", "shop-1", price = "100.00"),
                        line("b", "shop-2", price = "100.00"),
                    ),
                fxRate = BigDecimal.ONE,
                currency = "USD",
                shippingMethodPriceUsd = BigDecimal.ZERO,
                pickup = false,
                freeShippingReached = true,
                shippingTaxQuote = zeroTax,
                promotionByShop = mapOf("shop-1" to promotion),
            )
        val shopOne = result.orders.first { it.shopId == "shop-1" }
        val shopTwo = result.orders.first { it.shopId == "shop-2" }
        assertEquals(BigDecimal("10.00"), shopOne.discountAmount)
        assertEquals("promo-1", shopOne.promotionId)
        assertEquals(BigDecimal("0.00"), shopTwo.discountAmount)
        assertEquals("promo-1", shopOne.promotionId)
        assertEquals(null, shopTwo.promotionId)
    }

    @Test
    fun `shipping is taxed with exclusive or inclusive quote`() {
        val exclusive =
            CheckoutPricing
                .compute(
                    lines = listOf(line("a", "shop-1", price = "100.00")),
                    fxRate = BigDecimal.ONE,
                    currency = "USD",
                    shippingMethodPriceUsd = BigDecimal("10.00"),
                    pickup = false,
                    freeShippingReached = false,
                    shippingTaxQuote = lineTax,
                ).orders
                .single()
        assertEquals(BigDecimal("10.00"), exclusive.shippingCost)
        assertEquals(BigDecimal("1.00"), exclusive.shippingTaxAmount)
        assertEquals(BigDecimal("1.00"), exclusive.taxAmount)
        assertEquals(BigDecimal("111.00"), exclusive.total)

        val inclusiveQuote = TaxQuote(rate = BigDecimal("0.10"), inclusive = true)
        val inclusive =
            CheckoutPricing
                .compute(
                    lines = listOf(line("a", "shop-1", price = "100.00")),
                    fxRate = BigDecimal.ONE,
                    currency = "USD",
                    shippingMethodPriceUsd = BigDecimal("10.00"),
                    pickup = false,
                    freeShippingReached = false,
                    shippingTaxQuote = inclusiveQuote,
                ).orders
                .single()
        assertEquals(BigDecimal("10.00"), inclusive.shippingCost)
        assertEquals(BigDecimal("0.91"), inclusive.shippingTaxAmount)
        assertEquals(BigDecimal("0.00"), inclusive.exclusiveTax)
        assertEquals(BigDecimal("110.00"), inclusive.total)
    }
}
