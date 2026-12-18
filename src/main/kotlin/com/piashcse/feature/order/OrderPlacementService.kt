package com.piashcse.feature.order

import com.piashcse.constants.*
import com.piashcse.constants.AppConstants
import com.piashcse.database.entities.*
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.OrderPlacedEvent
import com.piashcse.event.OutboxAggregate
import com.piashcse.event.OutboxPublisher
import com.piashcse.feature.config.StorefrontSettings
import com.piashcse.feature.coupon.CouponLine
import com.piashcse.feature.coupon.CouponRules
import com.piashcse.feature.coupon.toSnapshot
import com.piashcse.feature.loyalty.LoyaltyService
import com.piashcse.feature.promotion.PromotionMatch
import com.piashcse.feature.promotion.PromotionService
import com.piashcse.feature.tax.TaxService
import com.piashcse.mapper.toOrderResponse
import com.piashcse.model.request.CheckoutRequest
import com.piashcse.model.response.CheckoutSummaryResponse
import com.piashcse.model.response.OrderResponse
import com.piashcse.service.CatalogCache
import com.piashcse.service.DigitalDeliveryService
import com.piashcse.service.FxService
import com.piashcse.service.PricingService
import com.piashcse.utils.common.Money
import com.piashcse.utils.common.sha256Hex
import com.piashcse.utils.extension.*
import com.piashcse.utils.validator.ConflictException
import com.piashcse.utils.validator.ValidationException
import kotlinx.coroutines.CancellationException
import org.jetbrains.exposed.v1.core.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.*

/** Order placement / checkout write-side use case. */
class OrderPlacementService(
    private val fxService: FxService,
    private val taxService: TaxService,
    private val promotionService: PromotionService,
    private val loyaltyService: LoyaltyService,
    private val digitalDelivery: DigitalDeliveryService,
) {
    private val checkoutPreview = CheckoutPreviewService(fxService, taxService, promotionService, loyaltyService)

    private fun generatePickupCode(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (1..6).map { alphabet[kotlin.random.Random.nextInt(alphabet.length)] }.joinToString("")
    }

    private fun generateOrderNumber(
        datePrefix: String,
        sequenceNumber: Int,
    ) = "ORD-$datePrefix-${sequenceNumber.toString().padStart(4, '0')}-${UUID.randomUUID().toString().take(8).uppercase()}"

    /** Stable fingerprint of the checkout payload (idempotency key excluded). */
    private fun requestFingerprint(
        request: CheckoutRequest,
        shippingAddressFingerprint: String,
    ): String {
        val attribution =
            request.attribution?.let {
                listOf(it.sessionId, it.source.orEmpty(), it.medium.orEmpty(), it.campaign.orEmpty(), it.referrer.orEmpty())
            }.orEmpty()
        val fields =
            listOf(
                shippingAddressFingerprint,
                request.shippingMethodId.orEmpty(),
                request.paymentMethod?.name.orEmpty(),
                request.notes.orEmpty(),
                request.couponCode?.trim()?.takeIf { it.isNotEmpty() }?.let { CouponRules.normalize(it) }.orEmpty(),
                request.currency.uppercase(),
                request.businessTaxId?.trim()?.uppercase().orEmpty(),
                request.usePoints.toString(),
                request.walletCredit?.stripTrailingZeros()?.toPlainString().orEmpty(),
                request.giftCardCode?.trim()?.uppercase().orEmpty(),
                request.locale.trim().lowercase(),
                request.fulfillmentType.name,
                request.pickupWarehouseId.orEmpty(),
            ) + attribution
        return sha256Hex(fields.joinToString("|") { "${it.length}:$it" })
    }

    private fun consumeCoupon(
        coupon: CouponDAO,
        userId: String,
        orders: List<OrderDAO>,
        checkoutReference: String,
    ) {
        if (orders.isEmpty()) return
        // One usage row per affected split order and one usageCount increment per
        // row keeps usageCount == ledger size, so limits and reversal stay exact.
        coupon.usageCount += orders.size
        orders.forEach { order ->
            CouponUsageDAO.new {
                this.couponId = coupon.id
                this.userId = userId.entityID(UserTable)
                this.orderId = order.id
                this.usedAt = currentUtc()
                this.checkoutReference = checkoutReference
            }
        }
    }

    private data class CheckoutQuote(
        val orders: List<OrderDAO>,
        val itemsByKey: Map<String, OrderItemDAO>,
        val shopSubtotalsUsd: Map<String, BigDecimal>,
    )

    suspend fun placeOrder(
        userId: String,
        checkoutRequest: CheckoutRequest,
    ): List<OrderResponse> {
        // Cached once: avoids N+1 UserDAO lookups per split order.
        val callerEmail = query { UserDAO.findById(userId)?.email.orEmpty() }
        val currency = checkoutRequest.currency.uppercase()
        // Fail closed: non-USD checkout requires a stored FX rate (no silent USD-under-foreign-label).
        val fxRate = if (currency != AppConstants.DEFAULT_CURRENCY) fxService.rateTo(currency) else BigDecimal.ONE
        val idempotencyKey =
            checkoutRequest.idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
        if (idempotencyKey != null && idempotencyKey.length > 60) {
            throw ValidationException("Idempotency-Key must be at most 60 characters")
        }
        val request =
            if (checkoutRequest.idempotencyKey != idempotencyKey) {
                checkoutRequest.copy(idempotencyKey = idempotencyKey)
            } else {
                checkoutRequest
            }
        // Address semantics (not the row id) keep guest retries idempotent even
        // when the guest pipeline creates a fresh temporary address row.
        val shippingAddressId = request.shippingAddressId
        val shippingAddressFingerprint =
            if (request.fulfillmentType == FulfillmentType.DELIVERY && shippingAddressId != null && shippingAddressId.isNotBlank()) {
                query {
                    ShippingAddressDAO.findById(shippingAddressId)?.let { address ->
                        listOf(
                            address.firstName,
                            address.lastName,
                            address.email,
                            address.phoneNumber,
                            address.streetAddress,
                            address.city,
                            address.state.orEmpty(),
                            address.country,
                            address.zipCode,
                        ).joinToString("|") { "${it.length}:$it" }
                    } ?: "id:$shippingAddressId"
                }
            } else {
                request.pickupWarehouseId?.let { "pickup:$it" }.orEmpty()
            }
        val fingerprint = requestFingerprint(request, shippingAddressFingerprint)

        val responses =
            try {
                retryQuery {
                    existingOrderResponses(userId, idempotencyKey, fingerprint) ?: run {
                        val checkoutReference = UUID.randomUUID().toString()
                        val context = CheckoutContextLoader.load(userId, request)
                        val quote = createOrders(context, userId, request, currency, fxRate, fingerprint)
                        applyCheckoutPricing(quote, context, userId, request, currency, fxRate, checkoutReference)
                        applyWalletRedemptions(quote, request, userId, fxRate)
                        createOfflinePayments(quote.orders)
                        context.cartItems.forEach { it.delete() }
                        completeZeroTotalOrders(quote.orders)
                        finalizePlacedOrders(quote.orders, userId, callerEmail)
                        val itemsMap = loadItemsForOrders(quote.orders)
                        quote.orders.map { it.toOrderResponse(itemsMap[it.id.value]) }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Failure-safe retry: a concurrent same-key request may have
                // committed and consumed the cart (EMPTY_CART) or hit the unique
                // index. Re-read the winner in a fresh transaction before failing.
                if (idempotencyKey != null) {
                    val replay =
                        try {
                            query { existingOrderResponses(userId, idempotencyKey, fingerprint) }
                        } catch (conflict: ConflictException) {
                            throw conflict
                        } catch (_: Exception) {
                            null
                        }
                    if (replay != null) {
                        CatalogCache.invalidate()
                        return replay
                    }
                }
                throw error
            }
        CatalogCache.invalidate()
        return responses
    }

    private fun existingOrderResponses(
        userId: String,
        idempotencyKey: String?,
        fingerprint: String,
    ): List<OrderResponse>? {
        if (idempotencyKey == null) return null
        val escapedKey = idempotencyKey.escapeLike()
        val existing =
            OrderDAO.find {
                (
                    (OrderTable.idempotencyKey eq idempotencyKey) or
                        (OrderTable.idempotencyKey like "$escapedKey:%")
                ) and (OrderTable.userId eq userId)
            }.toList()
        if (existing.isEmpty()) return null
        val storedHashes = existing.mapNotNull { it.idempotencyHash }.toSet()
        if (storedHashes.isNotEmpty() && (storedHashes.size > 1 || storedHashes.first() != fingerprint)) {
            throw ConflictException("Idempotency-Key was already used with a different checkout payload")
        }
        val itemsMap = loadItemsForOrders(existing)
        return existing.map { it.toOrderResponse(itemsMap[it.id.value]) }
    }

    private fun createOrders(
        context: CheckoutContext,
        userId: String,
        checkoutRequest: CheckoutRequest,
        currency: String,
        fxRate: BigDecimal,
        fingerprint: String,
    ): CheckoutQuote {
        val today = LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE)
        val orders = mutableListOf<OrderDAO>()
        val itemsByKey = mutableMapOf<String, OrderItemDAO>()
        val shopSubtotalsUsd = linkedMapOf<String, BigDecimal>()
        context.itemsByShop.entries.forEachIndexed { index, (shopIdValue, items) ->
            val order = createOrderShell(context, shopIdValue, index, userId, checkoutRequest, currency, fxRate, today, fingerprint)
            orders.add(order)
            var shopUsdSubTotal = BigDecimal.ZERO
            items.forEach { cartItem ->
                val product =
                    context.productsMap[cartItem.productId.value]
                        ?: cartItem.productId.value.throwNotFound("Product")
                val variant = resolveCheckoutVariant(product, cartItem, context.variantsMap)
                val pickupWarehouseId = context.pickupWarehouse?.id?.value
                if (!product.isDigital) {
                    val available =
                        if (pickupWarehouseId != null) {
                            product.effectiveStockForAt(pickupWarehouseId, variant?.id?.value)
                        } else {
                            product.effectiveStockFor(variant?.id?.value, forUpdate = true)
                        }
                    if (available < cartItem.quantity) {
                        throw ValidationException(Message.Validation.insufficientStock(product.name, available))
                    }
                }

                // Product prices are stored in USD; persist the order-currency unit
                // price so refunds and payouts use the same unit as the order.
                val unitPriceUsd = PricingService.unitPriceUsd(product, variant)
                val unitPrice = PricingService.toCurrency(unitPriceUsd, fxRate)
                val itemTotal = Money.unitTotal(unitPrice, cartItem.quantity)
                shopUsdSubTotal = shopUsdSubTotal.add(unitPriceUsd.multiply(BigDecimal(cartItem.quantity)))

                val orderItem =
                    OrderItemDAO.new {
                        orderId = order.id
                        productId = product.id
                        variantId = variant?.id
                        this.shopId = shopIdValue.entityID(ShopTable)
                        quantity = cartItem.quantity
                        price = unitPrice
                        total = itemTotal
                        discountAmount = BigDecimal.ZERO.setScale(2)
                        taxAmount = BigDecimal.ZERO.setScale(2)
                        taxRate = BigDecimal.ZERO
                        taxInclusive = false
                        taxClassId = null
                        sku = variant?.sku ?: product.sku
                        productName = product.name
                        variantName = variant?.name
                        isDigital = product.isDigital
                    }
                itemsByKey[cartItem.id.value] = orderItem

                val allocations =
                    if (product.isDigital) {
                        emptyList()
                    } else {
                        when {
                            pickupWarehouseId != null ->
                                product.decrementStockAt(pickupWarehouseId, variant?.id?.value, cartItem.quantity)
                            variant == null -> product.decrementStock(cartItem.quantity)
                            else -> product.decrementStockFor(variant.id.value, cartItem.quantity)
                        }
                    }
                product.addSales(cartItem.quantity)

                val offline =
                    checkoutRequest.paymentMethod in
                        listOf(PaymentMethod.COD, PaymentMethod.BANK_TRANSFER)
                val expiresAt = currentUtc().plusHours(if (offline) 24L * 30 else 24)
                if (product.isDigital) {
                    // Digital lines have no inventory row, but still get a
                    // reservation window so the cleanup job can auto-cancel
                    // unpaid digital checkouts like physical ones.
                    StockReservationDAO.new {
                        this.orderId = order.id
                        this.orderItemId = orderItem.id
                        this.productId = product.id
                        this.variantId = variant?.id
                        this.shopId = shopIdValue.entityID(ShopTable)
                        this.warehouseId = null
                        this.quantity = cartItem.quantity
                        this.restoredQuantity = 0
                        this.status = ReservationStatus.ACTIVE
                        this.expiresAt = expiresAt
                    }
                } else {
                    allocations.forEach { allocation ->
                        StockReservationDAO.new {
                            this.orderId = order.id
                            this.orderItemId = orderItem.id
                            this.productId = product.id
                            this.variantId = variant?.id
                            this.shopId = shopIdValue.entityID(ShopTable)
                            this.warehouseId = allocation.warehouseId.entityID(WarehouseTable)
                            this.quantity = allocation.quantity
                            this.restoredQuantity = 0
                            this.status = ReservationStatus.ACTIVE
                            this.expiresAt = expiresAt
                        }
                    }
                }
            }
            shopSubtotalsUsd[shopIdValue] = Money.scale2(shopUsdSubTotal)
        }
        return CheckoutQuote(orders, itemsByKey, shopSubtotalsUsd)
    }

    private fun createOrderShell(
        context: CheckoutContext,
        shopIdValue: String,
        index: Int,
        userId: String,
        checkoutRequest: CheckoutRequest,
        currency: String,
        fxRate: BigDecimal,
        today: String,
        fingerprint: String,
    ): OrderDAO =
        OrderDAO.new {
            this.userId = userId.entityID(UserTable)
            this.shopId = shopIdValue.entityID(ShopTable)
            this.orderNumber = generateOrderNumber(today, index + 1)
            this.idempotencyKey = checkoutRequest.idempotencyKey?.let { "$it:$shopIdValue" }
            this.idempotencyHash = fingerprint
            this.status = OrderStatus.PENDING
            this.paymentStatus = PaymentStatus.PENDING
            this.subTotal = BigDecimal.ZERO
            this.shippingCost = BigDecimal.ZERO
            this.shippingTaxAmount = BigDecimal.ZERO
            this.shippingMethod = context.shippingMethod.name
            this.shippingMethodId = context.shippingMethod.methodId?.entityID(ShippingMethodTable)
            this.shippingMethodPrice = if (context.pickupWarehouse != null) null else context.shippingMethod.price
            this.total = BigDecimal.ZERO
            this.shippingAddress = context.fullAddress
            this.contactEmail = context.contactEmail
            this.paymentMethod = checkoutRequest.paymentMethod
            this.notes = checkoutRequest.notes
            this.currency = currency
            this.fxRate = fxRate
            this.businessTaxId = checkoutRequest.businessTaxId
            this.taxExempt = taxService.isExempt(userId, checkoutRequest.businessTaxId, context.taxCountry)
            this.locale = com.piashcse.constants.Localization.normalize(checkoutRequest.locale)
            this.fulfillmentType = checkoutRequest.fulfillmentType
            this.pickupWarehouseId = context.pickupWarehouse?.id
            if (context.pickupWarehouse != null) {
                this.shippingMethod = "PICKUP"
                this.pickupCode = generatePickupCode()
                this.pickupStatus = com.piashcse.constants.PickupStatus.PENDING
            }
            this.attributionSessionId = checkoutRequest.attribution?.sessionId
            this.attributionSource = checkoutRequest.attribution?.source
            this.attributionMedium = checkoutRequest.attribution?.medium
            this.attributionCampaign = checkoutRequest.attribution?.campaign
            this.attributionReferrer = checkoutRequest.attribution?.referrer
        }

    private fun resolveCheckoutVariant(
        product: ProductDAO,
        cartItem: CartItemDAO,
        variantsMap: Map<String, ProductVariantDAO>,
    ): ProductVariantDAO? {
        if (product.deletedAt != null || product.status != ProductStatus.ACTIVE) {
            throw ValidationException(Message.Products.OUT_OF_STOCK)
        }
        if (cartItem.quantity < product.minOrderQuantity) {
            throw ValidationException("Minimum order quantity for ${product.name} is ${product.minOrderQuantity}")
        }
        val variant = cartItem.variantId?.value?.let { id -> variantsMap[id] ?: id.throwNotFound("Variant") }
        if (variant != null && variant.productId.value != product.id.value) {
            throw ValidationException("Variant does not belong to product ${product.name}")
        }
        if (variant == null) {
            val requiresVariant =
                ProductVariantDAO.find { ProductVariantTable.productId eq product.id }.firstOrNull() != null
            if (requiresVariant) throw ValidationException("Select a variant for ${product.name}")
        }
        if (variant != null && variant.status != ProductStatus.ACTIVE) {
            throw ValidationException(Message.Products.OUT_OF_STOCK)
        }
        return variant
    }

    /**
     * Computes and persists one unified allocation for every line/order:
     * coupon on eligible lines or seller/platform promotions per shop, exact
     * remainder distribution, post-discount inclusive/exclusive tax and
     * shipping tax. Preview and guest quote call the same [CheckoutPricing].
     */
    @Suppress("LongMethod")
    private fun applyCheckoutPricing(
        quote: CheckoutQuote,
        context: CheckoutContext,
        userId: String,
        checkoutRequest: CheckoutRequest,
        currency: String,
        fxRate: BigDecimal,
        checkoutReference: String,
    ) {
        val pricingLines =
            context.cartItems.map { cartItem ->
                val product =
                    context.productsMap[cartItem.productId.value]
                        ?: throw ValidationException(Message.Orders.PRODUCT_NOT_FOUND)
                val variant = cartItem.variantId?.value?.let { context.variantsMap[it] }
                val shopId =
                    product.shopId?.value
                        ?: throw ValidationException(Message.Orders.productDoesNotBelongToShop(product.id.value))
                val taxQuote =
                    taxService.resolve(
                        country = context.taxCountry,
                        region = context.taxRegion,
                        categoryId = product.categoryId.value,
                        taxClassId = product.taxClassId?.value,
                        userId = userId,
                        businessTaxId = checkoutRequest.businessTaxId,
                    )
                PricingLineInput(
                    key = cartItem.id.value,
                    shopId = shopId,
                    productId = product.id.value,
                    categoryId = product.categoryId.value,
                    taxQuote = taxQuote,
                    unitPriceUsd = PricingService.unitPriceUsd(product, variant),
                    quantity = cartItem.quantity,
                    isDigital = product.isDigital,
                    freeShipping = product.freeShipping,
                )
            }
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
        var couponDao: CouponDAO? = null
        var couponSnapshot: com.piashcse.feature.coupon.CouponSnapshot? = null
        var couponDiscountUsd: BigDecimal? = null
        var promotionByShop: Map<String, PromotionMatch> = emptyMap()

        if (normalizedCoupon != null) {
            val loadedCoupon = CouponCheckoutSupport.load(normalizedCoupon, forUpdate = true, userId = userId)
            couponDao = loadedCoupon
            val snapshot = loadedCoupon.toSnapshot()
            couponSnapshot = snapshot
            val couponLines =
                pricingLines.map {
                    CouponLine(
                        productShopId = it.shopId,
                        productCategoryId = it.categoryId,
                        unitPriceUsd = it.unitPriceUsd,
                        quantity = it.quantity,
                    )
                }
            val eligibleUsd = CouponRules.eligibleSubtotalUsd(snapshot, couponLines)
            CouponRules.eligibilityError(snapshot, eligibleUsd)?.let { throw ValidationException(it) }
            couponDiscountUsd = CouponRules.discountUsd(snapshot, eligibleUsd)
        } else {
            promotionByShop = promotionService.evaluateForShopsTx(quote.shopSubtotalsUsd)
        }

        val orderByShop = quote.orders.associateBy { it.shopId!!.value }
        if (promotionByShop.isNotEmpty()) {
            val orderIdByShop = orderByShop.mapValues { it.value.id.value }
            // Atomic all-or-nothing reservation: rejects if the remaining limit
            // cannot cover every matched split order, before discounts commit.
            promotionService.markMatchesUsedTx(promotionByShop, orderIdByShop, userId, checkoutReference)
        }

        val pricing =
            CheckoutPricing.compute(
                lines = pricingLines,
                fxRate = fxRate,
                currency = currency,
                shippingMethodPriceUsd = context.shippingMethod.price,
                pickup = context.pickupWarehouse != null,
                freeShippingReached =
                    StorefrontSettings.freeShippingReached(
                        PricingService.subtotal(pricingLines.map { it.unitPriceUsd to it.quantity }),
                    ),
                shippingTaxQuote = shippingTaxQuote,
                coupon = couponSnapshot,
                couponDiscountUsd = couponDiscountUsd,
                couponCode = normalizedCoupon,
                couponId = couponDao?.id?.value,
                promotionByShop = promotionByShop,
            )

        val reservedCoupon = couponDao
        val reservedSnapshot = couponSnapshot
        if (reservedCoupon != null && reservedSnapshot != null) {
            val affectedOrders =
                pricing.orders.filter { it.couponApplied }.mapNotNull { orderByShop[it.shopId] }
            if (affectedOrders.isNotEmpty()) {
                val limit = reservedSnapshot.usageLimit
                if (limit != null && reservedCoupon.usageCount + affectedOrders.size > limit) {
                    throw ValidationException(Message.Orders.COUPON_LIMIT_REACHED)
                }
                consumeCoupon(reservedCoupon, userId, affectedOrders, checkoutReference)
            }
        }

        pricing.orders.forEach { priced ->
            val order = orderByShop[priced.shopId] ?: return@forEach
            order.subTotal = priced.subTotal
            order.shippingCost = priced.shippingCost
            order.shippingTaxAmount = priced.shippingTaxAmount
            order.taxAmount = priced.taxAmount
            order.discountAmount = priced.discountAmount
            order.couponCode = priced.couponCode
            order.couponId = priced.couponId?.entityID(CouponTable)
            order.couponDiscountAmount =
                if (priced.couponApplied) priced.discountAmount else BigDecimal.ZERO.setScale(2)
            order.promotionId = priced.promotionId?.entityID(PromotionTable)
            order.promotionDiscountAmount =
                if (normalizedCoupon == null && promotionByShop.containsKey(priced.shopId)) {
                    priced.discountAmount
                } else {
                    BigDecimal.ZERO.setScale(2)
                }
            order.total = priced.total
            priced.lines.forEach { line ->
                val item = quote.itemsByKey[line.key] ?: return@forEach
                item.discountAmount = line.discountAmount
                item.taxAmount = line.taxAmount
                item.taxRate = line.taxRate
                item.taxInclusive = line.taxInclusive
                item.taxClassId = line.taxClassId?.entityID(TaxClassTable)
                // Enforce documented order_item.total semantics: pre-discount line gross.
                item.total = line.total
            }
        }
    }

    private fun applyWalletRedemptions(
        quote: CheckoutQuote,
        request: CheckoutRequest,
        userId: String,
        fxRate: BigDecimal,
    ) {
        val points = request.usePoints.coerceAtLeast(0)
        val creditUsd = request.walletCredit?.takeIf { it > BigDecimal.ZERO }
        val giftCode = request.giftCardCode?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
        if (points == 0 && creditUsd == null && giftCode == null) return
        giftCode?.let { code ->
            CheckoutPricing.giftCardPreviewError(code)?.let { throw ValidationException(it) }
        }

        val orders = quote.orders
        val total = orders.fold(BigDecimal.ZERO) { acc, order -> acc.add(order.total) }
        if (total <= BigDecimal.ZERO) return
        val totalUsd = total.divide(fxRate, 2, RoundingMode.HALF_UP)
        var remainingUsd = totalUsd
        val balances = loyaltyService.redemptionPreviewTx(userId, points, creditUsd, giftCode)

        // Cap every redemption before debiting it; never burn points/credit that
        // cannot be applied.
        val pointsToRedeem =
            if (points > 0) {
                points
                    .coerceAtMost(balances.pointsAvailable)
                    .coerceAtMost(
                        remainingUsd.multiply(BigDecimal(100)).setScale(0, RoundingMode.DOWN).toInt(),
                    )
            } else {
                0
            }
        val pointsUsd =
            BigDecimal(pointsToRedeem)
                .divide(BigDecimal(100), 4, RoundingMode.HALF_UP)
        remainingUsd = remainingUsd.subtract(pointsUsd).max(BigDecimal.ZERO)
        val creditToRedeem =
            creditUsd
                ?.min(remainingUsd)
                ?.min(balances.creditAvailable)
                ?.max(BigDecimal.ZERO)
                ?: BigDecimal.ZERO
        remainingUsd = remainingUsd.subtract(creditToRedeem).max(BigDecimal.ZERO)
        val giftBudgetUsd = remainingUsd

        // Allocate redemptions per order so cancelling one split order reverses
        // only that order's share instead of the whole checkout.
        val orderTotals = orders.map { it.total }
        val pointsShares = allocateIntegerShares(pointsToRedeem, orderTotals)
        val creditShares = CheckoutPricing.allocate(creditToRedeem, orderTotals)
        val giftShares = CheckoutPricing.allocate(giftBudgetUsd, orderTotals)
        val walletUsdByOrder = mutableMapOf<String, BigDecimal>()
        val giftUsdByOrder = mutableMapOf<String, BigDecimal>()
        orders.forEachIndexed { index, order ->
            val pointsShare = pointsShares[index]
            val redeemedPoints =
                if (pointsShare > 0) {
                    loyaltyService.redeemPointsTx(userId, pointsShare, order.id.value)
                } else {
                    BigDecimal.ZERO
                }

            val creditShare = creditShares[index]
            val redeemedCredit =
                if (creditShare > BigDecimal.ZERO) {
                    loyaltyService.redeemCreditTx(userId, creditShare, order.id.value)
                } else {
                    BigDecimal.ZERO
                }

            val giftShare = giftShares[index]
            val redeemedGift =
                giftCode?.let {
                    if (giftShare > BigDecimal.ZERO) {
                        loyaltyService.redeemGiftCardTx(it, userId, order.id.value, giftShare)
                    } else {
                        BigDecimal.ZERO
                    }
                } ?: BigDecimal.ZERO

            walletUsdByOrder[order.id.value] = redeemedPoints.add(redeemedCredit)
            giftUsdByOrder[order.id.value] = redeemedGift
        }

        orders.forEach { order ->
            val walletTotal =
                Money.scale2(
                    walletUsdByOrder[order.id.value].orZero().multiply(fxRate).min(order.total),
                )
            order.walletDiscount = walletTotal
            order.total = Money.scale2(order.total.subtract(walletTotal))
            val giftTotal =
                Money.scale2(
                    giftUsdByOrder[order.id.value]
                        .orZero()
                        .multiply(fxRate)
                        .min(order.total.subtract(walletTotal).max(BigDecimal.ZERO)),
                )
            order.giftCardDiscount = giftTotal
            order.giftCardCode = giftCode
            order.total = Money.scale2(order.total.subtract(giftTotal))
            order.discountAmount = Money.scale2(order.discountAmount.add(walletTotal).add(giftTotal))
        }
    }

    private fun allocateIntegerShares(
        total: Int,
        weights: List<BigDecimal>,
    ): List<Int> {
        if (weights.isEmpty() || total <= 0) return weights.map { 0 }
        val cents = CheckoutPricing.allocate(BigDecimal(total).movePointLeft(2), weights)
        val shares = cents.map { it.movePointRight(2).toInt() }.toMutableList()
        val diff = total - shares.sum()
        if (diff > 0) {
            val weightTotal = weights.fold(BigDecimal.ZERO) { acc, weight -> acc.add(weight) }
            val index =
                if (weightTotal > BigDecimal.ZERO) {
                    weights.indices.maxByOrNull { weights[it] } ?: 0
                } else {
                    0
                }
            shares[index] += diff
        }
        return shares
    }

    private fun BigDecimal?.orZero(): BigDecimal = this ?: BigDecimal.ZERO

    /**
     * COD and bank-transfer orders need a provider-visible payment row before
     * collection. Without it an admin has nothing to confirm and a seller
     * cannot ship a COD order. The row stays PENDING until an admin confirms
     * the cash/transfer.
     */
    private fun createOfflinePayments(orders: List<OrderDAO>) {
        val payable =
            orders.filter {
                it.total > BigDecimal.ZERO &&
                    it.paymentMethod in listOf(PaymentMethod.COD, PaymentMethod.BANK_TRANSFER)
            }
        if (payable.isEmpty()) return
        val existing =
            PaymentDAO.find {
                (PaymentTable.orderId inList payable.map { it.id }) and
                    (PaymentTable.status eq PaymentStatus.PENDING)
            }.map { it.orderId.value }.toSet()
        payable.filterNot { it.id.value in existing }.forEach { order ->
            val method = order.paymentMethod ?: return@forEach
            PaymentDAO.new {
                this.orderId = order.id
                this.userId = order.userId
                amount = order.total
                currency = order.currency
                status = PaymentStatus.PENDING
                paymentMethod = method
                transactionId = "offline:${order.id.value}"
                provider = PaymentProvider.MANUAL
                providerStatus = "awaiting-${method.name.lowercase()}"
                scaStatus = ScaStatus.NOT_REQUIRED
            }
        }
    }

    /**
     * Wallet credit, gift cards or a 100% coupon can make an order total zero.
     * There is no remaining amount for `POST /payments`, so complete those
     * orders here with the same side effects as a successful payment.
     */
    private fun completeZeroTotalOrders(orders: List<OrderDAO>) {
        orders
            .filter { it.total <= BigDecimal.ZERO && it.paymentStatus != PaymentStatus.COMPLETED }
            .forEach { OrderCompletion.completeZeroTotalTx(it, loyaltyService, digitalDelivery) }
    }

    private fun finalizePlacedOrders(
        orders: List<OrderDAO>,
        userId: String,
        callerEmail: String,
    ) {
        orders.forEach {
            OrderStatusHistory.log(it.id.value, it.status, "Order placed", userId)
            // Durable: outbox row commits atomically; OutboxPoller relays (no ghost on rollback/retry).
            OutboxPublisher.enqueueTx(
                OutboxAggregate.ORDER,
                it.id.value,
                OrderPlacedEvent(
                    orderId = it.id.value,
                    userId = userId,
                    email = callerEmail,
                    shopId = it.shopId?.value,
                    orderNumber = it.orderNumber,
                    total = it.total,
                ),
            )
        }
    }

    suspend fun checkoutSummary(
        userId: String,
        checkoutRequest: CheckoutRequest,
    ): CheckoutSummaryResponse = checkoutPreview.summary(userId, checkoutRequest)
}
