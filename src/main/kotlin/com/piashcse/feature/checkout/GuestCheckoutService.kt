package com.piashcse.feature.checkout

import at.favre.lib.crypto.bcrypt.BCrypt
import com.piashcse.constants.AppConstants
import com.piashcse.constants.Message
import com.piashcse.constants.ProductStatus
import com.piashcse.constants.ShopStatus
import com.piashcse.constants.UserType
import com.piashcse.database.entities.CartItemDAO
import com.piashcse.database.entities.CartItemTable
import com.piashcse.database.entities.CouponDAO
import com.piashcse.database.entities.CouponTable
import com.piashcse.database.entities.CouponUsageDAO
import com.piashcse.database.entities.CouponUsageTable
import com.piashcse.database.entities.GiftCardDAO
import com.piashcse.database.entities.GiftCardTable
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.ProductTable
import com.piashcse.database.entities.ProductVariantDAO
import com.piashcse.database.entities.ProductVariantTable
import com.piashcse.database.entities.ShippingAddressDAO
import com.piashcse.database.entities.ShippingMethodDAO
import com.piashcse.database.entities.ShopDAO
import com.piashcse.database.entities.ShopTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.UserProfileDAO
import com.piashcse.database.entities.UserProfileTable
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.database.entities.effectiveStock
import com.piashcse.database.entities.effectiveStockFor
import com.piashcse.feature.config.StorefrontSettings
import com.piashcse.feature.coupon.CouponLine
import com.piashcse.feature.coupon.CouponRules
import com.piashcse.feature.coupon.CouponSnapshot
import com.piashcse.feature.coupon.toSnapshot
import com.piashcse.feature.order.CheckoutPricing
import com.piashcse.feature.order.OrderRepository
import com.piashcse.feature.order.PricingLineInput
import com.piashcse.feature.promotion.PromotionMatch
import com.piashcse.feature.promotion.PromotionService
import com.piashcse.feature.tax.TaxService
import com.piashcse.model.request.CheckoutRequest
import com.piashcse.model.request.GuestCheckoutRequest
import com.piashcse.model.response.CheckoutSummaryResponse
import com.piashcse.model.response.OrderResponse
import com.piashcse.model.response.TaxLineResponse
import com.piashcse.service.FxService
import com.piashcse.service.PricingService
import com.piashcse.utils.common.Money
import com.piashcse.utils.db.isUniqueViolation
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.validator.ValidationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Guest checkout reuses the normal order pipeline:
 * 1. find/create an unverified guest CUSTOMER for the email,
 * 2. create a temporary cart + shipping address,
 * 3. call the same `placeOrder` service used by signed-in customers.
 *
 * If the email belongs to a verified/non-guest account the request is rejected
 * so guests can never place orders into someone else's account. A guest account
 * is only claimed later when the customer registers and verifies the OTP for
 * that email (the guest flag is cleared by verification).
 */
data class GuestCheckoutResult(
    val orders: List<OrderResponse>,
    val userId: String,
)

class GuestCheckoutService(
    private val orderRepository: OrderRepository,
    private val taxService: TaxService,
    private val fxService: FxService,
    private val promotionService: PromotionService,
) {
    private data class GuestLine(
        val product: ProductDAO,
        val variant: ProductVariantDAO?,
        val quantity: Int,
        val key: String,
    )

    companion object {
        // Serializes same-email guest checkouts in-process so they cannot clobber
        // each other's shared guest cart/address rows.
        private val emailLocks = ConcurrentHashMap<String, Mutex>()
    }

    /** Aggregates duplicate request lines and validates products/variants/stock. */
    private fun loadGuestLines(request: GuestCheckoutRequest): List<GuestLine> {
        val merged = LinkedHashMap<Pair<String, String?>, Int>()
        request.items.forEach { item ->
            val productId = item.productId.trim()
            val variantId = item.variantId?.trim()?.takeIf { it.isNotEmpty() }
            val key = productId to variantId
            merged[key] = (merged[key] ?: 0) + item.quantity
        }
        val productIds = merged.keys.map { it.first }.distinct()
        val products =
            ProductDAO.find {
                ProductTable.id inList productIds.map { it.entityID(ProductTable) }
            }.associateBy { it.id.value }
        val variantIds = merged.keys.mapNotNull { it.second }.distinct()
        val variants =
            if (variantIds.isEmpty()) {
                emptyMap()
            } else {
                ProductVariantDAO.find {
                    ProductVariantTable.id inList variantIds.map { it.entityID(ProductVariantTable) }
                }.associateBy { it.id.value }
            }
        return merged.entries.map { (key, quantity) ->
            val (productId, variantId) = key
            val product =
                products[productId] ?: throw ValidationException(Message.Orders.PRODUCT_NOT_FOUND)
            if (product.deletedAt != null || product.status != ProductStatus.ACTIVE) {
                throw ValidationException(Message.Products.OUT_OF_STOCK)
            }
            val variant = variantId?.let { id -> variants[id] ?: id.throwNotFound("Product variant") }
            if (variant != null && variant.productId.value != product.id.value) {
                throw ValidationException("Variant does not belong to this product")
            }
            if (variant == null &&
                ProductVariantDAO.find { ProductVariantTable.productId eq product.id }.any()
            ) {
                throw ValidationException("Select a variant for ${product.name}")
            }
            if (variant != null && variant.status != ProductStatus.ACTIVE) {
                throw ValidationException(Message.Products.OUT_OF_STOCK)
            }
            if (quantity < product.minOrderQuantity) {
                throw ValidationException(
                    "Minimum order quantity for ${product.name} is ${product.minOrderQuantity}",
                )
            }
            if (!product.isDigital) {
                val stock =
                    if (variant == null) {
                        product.effectiveStock()
                    } else {
                        product.effectiveStockFor(variant.id.value)
                    }
                if (quantity > stock) {
                    throw ValidationException(Message.Validation.insufficientStock(product.name, stock))
                }
            }
            GuestLine(product, variant, quantity, "${product.id.value}:${variant?.id?.value.orEmpty()}")
        }
    }

    private fun validateGuestShopsApproved(shopIds: Collection<String>) {
        val distinct = shopIds.toSet()
        if (distinct.isEmpty()) throw ValidationException("Product does not belong to a shop")
        val shops =
            ShopDAO.find { ShopTable.id inList distinct.map { it.entityID(ShopTable) } }
                .associateBy { it.id.value }
        distinct.forEach { shopId ->
            val shop = shops[shopId] ?: throw ValidationException(Message.Orders.SHOP_NOT_FOUND)
            if (shop.status != ShopStatus.APPROVED) {
                throw ValidationException(Message.Orders.SHOP_INACTIVE)
            }
        }
    }

    private fun requireGuestShippingMethod(id: String): ShippingMethodDAO {
        val method =
            ShippingMethodDAO.findById(id)
                ?: throw ValidationException(Message.Orders.SHIPPING_METHOD_NOT_FOUND)
        if (!method.isAvailable()) throw ValidationException(Message.Orders.SHIPPING_METHOD_NOT_FOUND)
        return method
    }

    private fun validateGuestShippingScope(
        method: ShippingMethodDAO,
        shopIds: Set<String>,
    ) {
        method.shopId?.value?.let { methodShop ->
            if (shopIds.size != 1 || shopIds.first() != methodShop) {
                throw ValidationException("Shipping method is not available for these shops")
            }
        }
    }

    /**
     * Server-side quote for the guest checkout page so the total shown before
     * submitting matches the order that will be placed (tax + shipping + promo).
     */
    @Suppress("LongMethod")
    suspend fun quote(request: GuestCheckoutRequest): CheckoutSummaryResponse {
        if (request.items.isEmpty()) throw ValidationException(Message.Cart.EMPTY_CART)
        val currency = request.currency.uppercase()
        val fxRate = if (currency != AppConstants.DEFAULT_CURRENCY) fxService.rateTo(currency) else BigDecimal.ONE
        val normalizedCoupon = request.couponCode?.trim()?.takeIf { it.isNotBlank() }?.let { CouponRules.normalize(it) }
        val normalizedEmail = request.email.trim().lowercase()

        return query {
            val lines = loadGuestLines(request)
            val shippingMethod = requireGuestShippingMethod(request.shippingMethodId)
            val shopIds =
                lines.map { line ->
                    line.product.shopId?.value
                        ?: throw ValidationException(Message.Orders.productDoesNotBelongToShop(line.product.id.value))
                }.toSet()
            validateGuestShopsApproved(shopIds)
            validateGuestShippingScope(shippingMethod, shopIds)

            val existingGuestUser =
                UserDAO.find { UserTable.email eq normalizedEmail }.firstOrNull()
            val pricingUserId = existingGuestUser?.takeIf { it.isGuest }?.id?.value
            val shippingTaxQuote =
                taxService.resolve(
                    country = request.country,
                    region = request.state,
                    categoryId = null,
                    taxClassId = null,
                    userId = pricingUserId,
                )
            val pricingLines =
                lines.map { line ->
                    val product = line.product
                    val variant = line.variant
                    val shopId =
                        product.shopId?.value
                            ?: throw ValidationException(Message.Orders.productDoesNotBelongToShop(product.id.value))
                    val quote =
                        taxService.resolve(
                            country = request.country,
                            region = request.state,
                            categoryId = product.categoryId.value,
                            taxClassId = product.taxClassId?.value,
                            userId = pricingUserId,
                        )
                    PricingLineInput(
                        key = line.key,
                        shopId = shopId,
                        productId = product.id.value,
                        categoryId = product.categoryId.value,
                        taxQuote = quote,
                        unitPriceUsd = PricingService.unitPriceUsd(product, variant),
                        quantity = line.quantity,
                        isDigital = product.isDigital,
                        freeShipping = product.freeShipping,
                    )
                }
            val subtotalUsd = PricingService.subtotal(pricingLines.map { it.unitPriceUsd to it.quantity })

            var couponSnapshot: CouponSnapshot? = null
            var couponDiscountUsd: BigDecimal? = null
            var couponError: String? = null
            var promotionByShop: Map<String, PromotionMatch> = emptyMap()
            if (normalizedCoupon != null) {
                try {
                    val coupon =
                        CouponDAO.find {
                            (CouponTable.code eq normalizedCoupon) and (CouponTable.isActive eq true)
                        }.firstOrNull() ?: throw ValidationException(Message.Orders.INVALID_COUPON)
                    val snapshot = coupon.toSnapshot()
                    val usedByUser =
                        existingGuestUser?.let { user ->
                            CouponUsageDAO.find {
                                (CouponUsageTable.couponId eq coupon.id) and
                                    (CouponUsageTable.userId eq user.id)
                            }.map { it.checkoutReference ?: it.id.value }.distinct().size
                        } ?: 0
                    CouponRules.rejection(snapshot, currentUtc(), usedByUser)?.let {
                        throw ValidationException(it)
                    }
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
                    CouponRules.eligibilityError(snapshot, eligibleUsd)?.let {
                        throw ValidationException(it)
                    }
                    val eligibleShopCount =
                        pricingLines.filter { CouponRules.matches(snapshot, it.shopId, it.categoryId) }
                            .map { it.shopId }
                            .distinct()
                            .size
                    if (snapshot.usageLimit != null &&
                        snapshot.usageCount + eligibleShopCount > snapshot.usageLimit
                    ) {
                        throw ValidationException(Message.Orders.COUPON_LIMIT_REACHED)
                    }
                    couponSnapshot = snapshot
                    couponDiscountUsd = CouponRules.discountUsd(snapshot, eligibleUsd)
                } catch (error: ValidationException) {
                    couponError = error.message ?: Message.Orders.INVALID_COUPON
                }
            } else {
                val shopSubtotalsUsd =
                    pricingLines.groupBy { it.shopId }
                        .mapValues { (_, shopLines) ->
                            PricingService.subtotal(shopLines.map { it.unitPriceUsd to it.quantity })
                        }
                val rawMatches = promotionService.evaluateForShopsTx(shopSubtotalsUsd)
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
                    lines = pricingLines,
                    fxRate = fxRate,
                    currency = currency,
                    shippingMethodPriceUsd = shippingMethod.price,
                    pickup = false,
                    freeShippingReached = StorefrontSettings.freeShippingReached(subtotalUsd),
                    shippingTaxQuote = shippingTaxQuote,
                    coupon = couponSnapshot,
                    couponDiscountUsd = couponDiscountUsd,
                    couponCode = normalizedCoupon,
                    promotionByShop = promotionByShop,
                )
            val lineOrder = pricingLines.mapIndexed { index, line -> line.key to index }.toMap()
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
            var total = pricing.orders.fold(BigDecimal.ZERO) { acc, order -> acc.add(order.total) }

            var giftCardDiscount = BigDecimal.ZERO.setScale(2)
            val rawGiftCode = request.giftCardCode?.trim()?.takeIf { it.isNotEmpty() }
            val giftError = CheckoutPricing.giftCardPreviewError(rawGiftCode)
            if (giftError == null && rawGiftCode != null) {
                val card =
                    GiftCardDAO.find {
                        GiftCardTable.code eq rawGiftCode.uppercase()
                    }.firstOrNull()
                if (card != null) {
                    val remainingUsd = total.divide(fxRate, 2, RoundingMode.HALF_UP)
                    val giftUsd = card.balance.min(remainingUsd).max(BigDecimal.ZERO)
                    giftCardDiscount = PricingService.toCurrency(giftUsd, fxRate).min(total)
                    total = Money.scale2(total.subtract(giftCardDiscount).max(BigDecimal.ZERO))
                }
            }
            CheckoutSummaryResponse(
                subTotal = subTotal.toPlainString(),
                shippingCost = shippingCost.toPlainString(),
                taxAmount = taxAmount.toPlainString(),
                discountAmount = discountAmount.toPlainString(),
                total = total.toPlainString(),
                itemCount = lines.sumOf { it.quantity },
                currency = currency,
                taxLines = taxLines,
                giftCardDiscount = giftCardDiscount.toPlainString(),
                giftCardError = giftError,
                couponCode = normalizedCoupon,
                couponValid = normalizedCoupon?.let { couponError == null },
                couponError = couponError,
                freeShippingThreshold =
                    PricingService.toCurrency(StorefrontSettings.freeShippingThreshold, fxRate).toPlainString(),
                freeShippingRemaining =
                    PricingService.toCurrency(StorefrontSettings.freeShippingRemaining(subtotalUsd), fxRate).toPlainString(),
                locale = request.locale,
                taxInclusive = taxLines.any { it.inclusive } || (shippingCost > BigDecimal.ZERO && shippingTaxQuote.inclusive),
            )
        }
    }

    private suspend fun resolveGuestAccount(request: GuestCheckoutRequest): Pair<String, Boolean> {
        val normalizedEmail = request.email.trim().lowercase()
        var lastError: Exception? = null
        repeat(3) {
            try {
                return query {
                    val existingUsers = UserDAO.find { UserTable.email eq normalizedEmail }.toList()
                    if (existingUsers.any { it.isVerified || !it.isGuest }) {
                        throw ValidationException("This email is registered. Please sign in to place the order.")
                    }
                    val guest = existingUsers.find { it.userType == UserType.CUSTOMER }
                    if (guest != null) return@query guest.id.value to false
                    val created =
                        UserDAO.new {
                            this.email = normalizedEmail
                            userType = UserType.CUSTOMER
                            password =
                                BCrypt.withDefaults().hashToString(
                                    AppConstants.BCRYPT_COST,
                                    UUID.randomUUID().toString().toCharArray(),
                                )
                            isGuest = true
                            isVerified = false
                        }
                    UserProfileDAO.new {
                        userId = created.id
                        firstName = request.firstName
                        lastName = request.lastName
                        mobile = request.phoneNumber
                    }
                    created.id.value to true
                }
            } catch (error: Exception) {
                if (!error.isUniqueViolation()) throw error
                lastError = error
            }
        }
        throw lastError ?: ValidationException("Unable to resolve guest checkout account")
    }

    suspend fun placeOrder(request: GuestCheckoutRequest): GuestCheckoutResult {
        val normalizedEmail = request.email.trim().lowercase()
        val normalizedRequest =
            request.copy(
                email = normalizedEmail,
                couponCode = request.couponCode?.trim()?.takeIf { it.isNotBlank() },
                giftCardCode = request.giftCardCode?.trim()?.takeIf { it.isNotBlank() },
            )
        val lock = emailLocks.computeIfAbsent(normalizedEmail) { Mutex() }
        return lock.withLock {
            val (guestUserId, createdGuest) = resolveGuestAccount(normalizedRequest)
            var createdAddressId: String? = null
            try {
                val addressId =
                    query {
                        val lines = loadGuestLines(normalizedRequest)
                        val shippingMethod = requireGuestShippingMethod(normalizedRequest.shippingMethodId)
                        val shopIds =
                            lines.map { line ->
                                line.product.shopId?.value
                                    ?: throw ValidationException(
                                        Message.Orders.productDoesNotBelongToShop(line.product.id.value),
                                    )
                            }.toSet()
                        validateGuestShopsApproved(shopIds)
                        validateGuestShippingScope(shippingMethod, shopIds)

                        CartItemDAO.find { CartItemTable.userId eq guestUserId }.forEach { it.delete() }
                        lines.forEach { line ->
                            CartItemDAO.new {
                                userId = guestUserId.entityID(UserTable)
                                productId = line.product.id
                                variantId = line.variant?.id
                                quantity = line.quantity
                            }
                        }
                        val address =
                            ShippingAddressDAO.new {
                                userId = guestUserId.entityID(UserTable)
                                firstName = normalizedRequest.firstName
                                lastName = normalizedRequest.lastName
                                this.email = normalizedEmail
                                phoneNumber = normalizedRequest.phoneNumber
                                streetAddress = normalizedRequest.streetAddress
                                city = normalizedRequest.city
                                state = normalizedRequest.state
                                country = normalizedRequest.country
                                zipCode = normalizedRequest.postCode
                                isDefault = true
                            }
                        address.id.value
                    }
                createdAddressId = addressId
                val orderCountBefore =
                    query {
                        OrderDAO.find { OrderTable.userId eq guestUserId.entityID(UserTable) }.count()
                    }
                val orders =
                    orderRepository.placeOrder(
                        guestUserId,
                        CheckoutRequest(
                            shippingAddressId = addressId,
                            shippingMethodId = normalizedRequest.shippingMethodId,
                            paymentMethod = normalizedRequest.paymentMethod,
                            notes = normalizedRequest.notes,
                            idempotencyKey = normalizedRequest.idempotencyKey,
                            couponCode = normalizedRequest.couponCode,
                            currency = normalizedRequest.currency,
                            locale = normalizedRequest.locale,
                            attribution = normalizedRequest.attribution,
                            usePoints = normalizedRequest.usePoints,
                            walletCredit = normalizedRequest.walletCredit,
                            giftCardCode = normalizedRequest.giftCardCode,
                        ),
                    )
                val orderCountAfter =
                    query {
                        OrderDAO.find { OrderTable.userId eq guestUserId.entityID(UserTable) }.count()
                    }
                if (orderCountAfter == orderCountBefore) {
                    // Idempotent replay: no new order used the temporary address.
                    query {
                        createdAddressId?.let { address -> ShippingAddressDAO.findById(address)?.delete() }
                    }
                    createdAddressId = null
                }
                GuestCheckoutResult(orders, guestUserId)
            } catch (error: Exception) {
                // Remove validation-orphan guest/address/cart rows we created for
                // this failed attempt; existing guest accounts are preserved.
                runCatching {
                    query {
                        CartItemDAO.find { CartItemTable.userId eq guestUserId }.forEach { it.delete() }
                        createdAddressId?.let { address ->
                            ShippingAddressDAO.findById(address)?.delete()
                        }
                        if (createdGuest) {
                            UserProfileDAO.find { UserProfileTable.userId eq guestUserId.entityID(UserTable) }
                                .forEach { it.delete() }
                            UserDAO.findById(guestUserId)?.delete()
                        }
                    }
                }
                throw error
            } finally {
                // Clear on success, replay and failure so no half-built guest cart remains.
                runCatching {
                    query {
                        CartItemDAO.find { CartItemTable.userId eq guestUserId }.forEach { it.delete() }
                    }
                }
            }
        }
    }
}
