package com.piashcse.model.response

import com.piashcse.constants.AppConstants
import com.piashcse.constants.FulfillmentType
import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentMethod
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.PickupStatus
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import java.time.LocalDateTime

@Serializable
data class OrderResponse(
    val orderId: String,
    val orderNumber: String,
    val userId: String? = null,
    val shopId: String? = null,
    val subTotal: String,
    val shippingCost: String = "0.00",
    val taxAmount: String = "0.00",
    val discountAmount: String = "0.00",
    val total: String,
    val currency: String = AppConstants.DEFAULT_CURRENCY,
    val status: OrderStatus,
    val allowedActions: List<String> = emptyList(),
    val nextStatuses: List<String> = emptyList(),
    val paymentStatus: PaymentStatus? = null,
    val couponCode: String? = null,
    val paymentMethod: PaymentMethod? = null,
    val notes: String? = null,
    val contactEmail: String? = null,
    val shippingAddress: String? = null,
    val billingAddress: String? = null,
    val shippingMethod: String? = null,
    val trackingNumber: String? = null,
    val shippingDate: @Contextual LocalDateTime? = null,
    val deliveredDate: @Contextual LocalDateTime? = null,
    val canceledDate: @Contextual LocalDateTime? = null,
    val completedDate: @Contextual LocalDateTime? = null,
    val createdAt: @Contextual LocalDateTime? = null,
    val updatedAt: @Contextual LocalDateTime? = null,
    val items: List<OrderItemResponse>? = null,
    val businessTaxId: String? = null,
    val taxExempt: Boolean = false,
    val walletDiscount: String = "0.00",
    val giftCardDiscount: String = "0.00",
    val giftCardCode: String? = null,
    val locale: String = "en",
    val formattedTotal: String? = null,
    val attributionSource: String? = null,
    val attributionMedium: String? = null,
    val attributionCampaign: String? = null,
    val fulfillmentType: FulfillmentType = FulfillmentType.DELIVERY,
    val pickupWarehouseId: String? = null,
    val pickupCode: String? = null,
    val pickupStatus: PickupStatus? = null,
    val pickedUpAt: @Contextual LocalDateTime? = null,
    val shippingMethodId: String? = null,
    val shippingMethodPrice: String? = null,
    val shippingTaxAmount: String = "0.00",
    val couponId: String? = null,
    val couponDiscountAmount: String = "0.00",
    val promotionId: String? = null,
    val promotionDiscountAmount: String = "0.00",
    val fxRate: String = "1",
)
