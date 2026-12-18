package com.piashcse.database.entities

import com.piashcse.constants.AppConstants
import com.piashcse.constants.FulfillmentType
import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentMethod
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.PickupStatus
import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.javatime.datetime
import java.math.BigDecimal

object OrderTable : BaseIdTable("order") {
    val userId = reference("user_id", UserTable.id).index()
    val shopId = reference("shop_id", ShopTable.id).nullable().index()
    val orderNumber = varchar("order_number", 50).uniqueIndex() // Unique order number for tracking
    val idempotencyKey = varchar("idempotency_key", 100).nullable() // Per-user idempotency key (partial unique index in SQL)
    val idempotencyHash = varchar("idempotency_hash", 64).nullable() // SHA-256 of the checkout payload for replay safety
    val subTotal = decimal("sub_total", 12, 2)
    val shippingCost = decimal("shipping_cost", 12, 2).default(BigDecimal("0.00"))
    val shippingTaxAmount = decimal("shipping_tax_amount", 12, 2).default(BigDecimal("0.00"))
    val taxAmount = decimal("tax_amount", 12, 2).default(BigDecimal("0.00"))
    val discountAmount = decimal("discount_amount", 12, 2).default(BigDecimal("0.00"))
    val couponId = reference("coupon_id", CouponTable.id).nullable()
    val couponDiscountAmount = decimal("coupon_discount_amount", 12, 2).default(BigDecimal("0.00"))
    val promotionId = reference("promotion_id", PromotionTable.id).nullable()
    val promotionDiscountAmount = decimal("promotion_discount_amount", 12, 2).default(BigDecimal("0.00"))
    val couponCode = varchar("coupon_code", 50).nullable()
    val total = decimal("total", 12, 2)
    val currency = varchar("currency", 3).default(AppConstants.DEFAULT_CURRENCY) // Currency of the order
    val businessTaxId = varchar("business_tax_id", 50).nullable()
    val taxExempt = bool("tax_exempt").default(false)
    val walletDiscount = decimal("wallet_discount", 10, 2).default(BigDecimal("0.00"))
    val giftCardDiscount = decimal("gift_card_discount", 10, 2).default(BigDecimal("0.00"))
    val giftCardCode = varchar("gift_card_code", 50).nullable()
    val locale = varchar("locale", 10).default("en")
    val attributionSessionId = varchar("attribution_session_id", 100).nullable()
    val attributionSource = varchar("attribution_source", 100).nullable()
    val attributionMedium = varchar("attribution_medium", 100).nullable()
    val attributionCampaign = varchar("attribution_campaign", 150).nullable()
    val attributionReferrer = varchar("attribution_referrer", 500).nullable()
    val fulfillmentType = enumerationByName("fulfillment_type", 20, FulfillmentType::class).default(FulfillmentType.DELIVERY)
    val pickupWarehouseId = reference("pickup_warehouse_id", WarehouseTable.id).nullable()
    val pickupCode = varchar("pickup_code", 10).nullable()
    val pickupStatus = enumerationByName("pickup_status", 20, PickupStatus::class).nullable()
    val pickedUpAt = datetime("picked_up_at").nullable()
    val posSessionId = reference("pos_session_id", PosSessionTable.id).nullable()

    // USD → order-currency rate applied to all monetary fields in this order.
    val fxRate = decimal("fx_rate", 18, 6).default(BigDecimal.ONE)
    val paymentMethod = enumerationByName("payment_method", 50, PaymentMethod::class).nullable()
    val paymentStatus = enumerationByName<PaymentStatus>("payment_status", 30).default(PaymentStatus.PENDING)
    val status = enumerationByName<OrderStatus>("status", 30).default(OrderStatus.PENDING)
    val notes = text("notes").nullable() // Additional notes from customer
    val shippingMethod = varchar("shipping_method", 50).nullable() // Name of the shipping method
    val shippingMethodId = reference("shipping_method_id", ShippingMethodTable.id).nullable().index()
    val shippingMethodPrice = decimal("shipping_method_price", 10, 2).nullable() // Observed base price (USD) at placement
    val trackingNumber = varchar("tracking_number", 100).nullable()
    val contactEmail = varchar("contact_email", 255).nullable()
    val shippingAddress = text("shipping_address").nullable() // Complete shipping address
    val billingAddress = text("billing_address").nullable() // Complete billing address
    val shippingDate = datetime("shipping_date").nullable() // When the order was shipped
    val deliveredDate = datetime("delivered_date").nullable() // When the order was delivered
    val canceledDate = datetime("canceled_date").nullable() // When the order was canceled
    val completedDate = datetime("completed_date").nullable() // When the order was completed
    // createdAt and updatedAt are inherited from BaseIdTable

    init {
        index(customIndexName = "order_status_idx", isUnique = false, status)
        index(customIndexName = "order_created_at_idx", isUnique = false, createdAt)
        // Partial unique index in SQL: ON "order"(user_id, idempotency_key) WHERE idempotency_key IS NOT NULL.
        uniqueIndex(customIndexName = "order_user_idempotency_unique", userId, idempotencyKey)
    }
}

class OrderDAO(
    id: EntityID<String>,
) : BaseEntity(id, OrderTable) {
    companion object : BaseEntityClass<OrderDAO>(OrderTable, OrderDAO::class.java)

    var userId by OrderTable.userId
    var shopId by OrderTable.shopId
    var orderNumber by OrderTable.orderNumber
    var idempotencyKey by OrderTable.idempotencyKey
    var idempotencyHash by OrderTable.idempotencyHash
    var subTotal by OrderTable.subTotal
    var shippingCost by OrderTable.shippingCost
    var shippingTaxAmount by OrderTable.shippingTaxAmount
    var taxAmount by OrderTable.taxAmount
    var discountAmount by OrderTable.discountAmount
    var couponId by OrderTable.couponId
    var couponDiscountAmount by OrderTable.couponDiscountAmount
    var promotionId by OrderTable.promotionId
    var promotionDiscountAmount by OrderTable.promotionDiscountAmount
    var couponCode by OrderTable.couponCode
    var total by OrderTable.total
    var currency by OrderTable.currency
    var businessTaxId by OrderTable.businessTaxId
    var taxExempt by OrderTable.taxExempt
    var walletDiscount by OrderTable.walletDiscount
    var giftCardDiscount by OrderTable.giftCardDiscount
    var giftCardCode by OrderTable.giftCardCode
    var locale by OrderTable.locale
    var attributionSessionId by OrderTable.attributionSessionId
    var attributionSource by OrderTable.attributionSource
    var attributionMedium by OrderTable.attributionMedium
    var attributionCampaign by OrderTable.attributionCampaign
    var attributionReferrer by OrderTable.attributionReferrer
    var fulfillmentType by OrderTable.fulfillmentType
    var pickupWarehouseId by OrderTable.pickupWarehouseId
    var pickupCode by OrderTable.pickupCode
    var pickupStatus by OrderTable.pickupStatus
    var pickedUpAt by OrderTable.pickedUpAt
    var posSessionId by OrderTable.posSessionId
    var fxRate by OrderTable.fxRate
    var paymentMethod by OrderTable.paymentMethod
    var paymentStatus by OrderTable.paymentStatus
    var status by OrderTable.status
    var notes by OrderTable.notes
    var shippingMethod by OrderTable.shippingMethod
    var shippingMethodId by OrderTable.shippingMethodId
    var shippingMethodPrice by OrderTable.shippingMethodPrice
    var trackingNumber by OrderTable.trackingNumber
    var contactEmail by OrderTable.contactEmail
    var shippingAddress by OrderTable.shippingAddress
    var billingAddress by OrderTable.billingAddress
    var shippingDate by OrderTable.shippingDate
    var deliveredDate by OrderTable.deliveredDate
    var canceledDate by OrderTable.canceledDate
    var completedDate by OrderTable.completedDate
}
