package com.piashcse.model.request

import com.piashcse.constants.AppConstants
import com.piashcse.constants.Localization
import com.piashcse.constants.PaymentMethod
import com.piashcse.utils.validator.FieldValidationException
import com.piashcse.utils.validator.FieldViolation
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import org.valiktor.functions.isEmail
import org.valiktor.functions.isGreaterThan
import org.valiktor.functions.isNotEmpty
import org.valiktor.functions.isNotNull
import org.valiktor.validate
import java.math.BigDecimal

@Serializable
data class GuestCheckoutItem(
    val productId: String,
    val quantity: Int,
    val variantId: String? = null,
) {
    init {
        validate(this) {
            validate(GuestCheckoutItem::productId).isNotNull().isNotEmpty()
            validate(GuestCheckoutItem::quantity).isNotNull().isGreaterThan(0)
        }
    }
}

@Serializable
data class GuestCheckoutRequest(
    val email: String,
    val firstName: String,
    val lastName: String,
    val phoneNumber: String,
    val streetAddress: String,
    val city: String,
    val state: String? = null,
    val country: String,
    val postCode: String,
    val shippingMethodId: String,
    val paymentMethod: PaymentMethod? = null,
    val couponCode: String? = null,
    val currency: String = AppConstants.DEFAULT_CURRENCY,
    val notes: String? = null,
    val idempotencyKey: String? = null,
    /** Checkout locale used for totals and transactional email. */
    val locale: String = Localization.DEFAULT_LOCALE,
    /** Optional first-touch attribution captured by the storefront. */
    val attribution: CheckoutAttribution? = null,
    /** Explicit acceptance when policy consent is enforced. */
    val consentAccepted: Boolean = false,
    val items: List<GuestCheckoutItem>,
    /** Loyalty points to redeem when the guest account has a balance (usually 0). */
    val usePoints: Int = 0,
    /** Store credit to spend in USD when the guest account has a balance (usually 0). */
    @Contextual val walletCredit: BigDecimal? = null,
    /** Gift card code; validated and surfaced as an error in quote previews. */
    val giftCardCode: String? = null,
) {
    init {
        validate(this) {
            validate(GuestCheckoutRequest::email).isNotNull().isEmail()
            validate(GuestCheckoutRequest::firstName).isNotNull().isNotEmpty()
            validate(GuestCheckoutRequest::lastName).isNotNull().isNotEmpty()
            validate(GuestCheckoutRequest::phoneNumber).isNotNull().isNotEmpty()
            validate(GuestCheckoutRequest::streetAddress).isNotNull().isNotEmpty()
            validate(GuestCheckoutRequest::city).isNotNull().isNotEmpty()
            validate(GuestCheckoutRequest::country).isNotNull().isNotEmpty()
            validate(GuestCheckoutRequest::postCode).isNotNull().isNotEmpty()
            validate(GuestCheckoutRequest::shippingMethodId).isNotNull().isNotEmpty()
            validate(GuestCheckoutRequest::items).isNotNull().isNotEmpty()
        }
        if (usePoints < 0) {
            throw FieldValidationException(listOf(FieldViolation("usePoints", "usePoints cannot be negative")))
        }
        if (walletCredit != null && walletCredit < BigDecimal.ZERO) {
            throw FieldValidationException(listOf(FieldViolation("walletCredit", "walletCredit cannot be negative")))
        }
    }
}
