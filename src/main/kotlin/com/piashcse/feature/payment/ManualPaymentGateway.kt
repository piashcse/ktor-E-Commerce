package com.piashcse.feature.payment

import com.piashcse.constants.PaymentMethod
import com.piashcse.constants.PaymentProvider
import com.piashcse.service.payment.*
import java.math.BigDecimal

class ManualPaymentGateway : PaymentGateway {
    override val name: String = "CASH_ON_DELIVERY"
    override val provider: PaymentProvider = PaymentProvider.MANUAL

    override fun supports(paymentMethod: PaymentMethod): Boolean =
        paymentMethod == PaymentMethod.COD || paymentMethod == PaymentMethod.BANK_TRANSFER

    override fun ownsProviderReference(providerReference: String): Boolean = false

    override suspend fun charge(
        orderId: String,
        amount: BigDecimal,
        currency: String,
        paymentMethod: PaymentMethod,
        transactionId: String?,
        returnUrl: String?,
        idempotencyKey: String?,
        require3ds: Boolean,
    ): GatewayChargeResult =
        if (supports(paymentMethod)) {
            val status = if (paymentMethod == PaymentMethod.COD) "manual_cod" else "manual_bank_transfer"
            GatewayChargeResult(
                success = true,
                captured = false,
                gatewayTransactionId = transactionId,
                providerStatus = status,
                message =
                    if (paymentMethod == PaymentMethod.COD) {
                        "Cash on delivery recorded; payment will be confirmed on collection"
                    } else {
                        "Bank transfer recorded; payment will be confirmed when the transfer clears"
                    },
            )
        } else {
            GatewayChargeResult(
                success = false,
                message = "No payment provider is configured for $paymentMethod. Use COD or BANK_TRANSFER, or configure a gateway.",
            )
        }

    override suspend fun refund(
        providerReference: String,
        amount: BigDecimal,
        currency: String,
        idempotencyKey: String,
    ): GatewayRefundResult = GatewayRefundResult(false, message = "Manual payments must be refunded out-of-band")

    override fun verifyWebhook(
        payload: String,
        signature: String?,
    ): Boolean = false

    override fun parseWebhook(payload: String): GatewayWebhookEvent =
        GatewayWebhookEvent("manual", PaymentProvider.MANUAL, GatewayEventType.UNKNOWN)
}
