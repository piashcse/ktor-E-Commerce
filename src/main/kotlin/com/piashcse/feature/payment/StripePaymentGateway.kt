package com.piashcse.feature.payment

import com.piashcse.constants.PaymentMethod
import com.piashcse.constants.PaymentProvider
import com.piashcse.constants.ScaStatus
import com.piashcse.service.payment.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Stripe adapter using only the REST API (no SDK).
 *
 * Flow: create a PaymentIntent, return `clientSecret`/`nextActionUrl`, then let the
 * client confirm. 3DS/SCA outcomes and captures arrive through signed webhooks.
 */
class StripePaymentGateway(
    private val secretKey: String,
    private val webhookSecret: String,
    private val baseUrl: String = "https://api.stripe.com",
    private val transport: HttpTransport = JdkHttpTransport(),
    private val webhookToleranceSeconds: Long = 300,
    private val clock: () -> Long = System::currentTimeMillis,
) : PaymentGateway {
    override val name: String = "STRIPE"
    override val provider: PaymentProvider = PaymentProvider.STRIPE
    override val webhookSignatureHeaders: List<String> get() = listOf("Stripe-Signature")

    private val json = Json { ignoreUnknownKeys = true }

    override fun supports(paymentMethod: PaymentMethod): Boolean = paymentMethod == PaymentMethod.CREDIT_CARD

    override fun ownsProviderReference(providerReference: String): Boolean =
        providerReference.startsWith("pi_") || providerReference.startsWith("ch_")

    override suspend fun charge(
        orderId: String,
        amount: BigDecimal,
        currency: String,
        paymentMethod: PaymentMethod,
        transactionId: String?,
        returnUrl: String?,
        idempotencyKey: String?,
        require3ds: Boolean,
    ): GatewayChargeResult {
        if (!supports(paymentMethod)) {
            return GatewayChargeResult(false, message = "Stripe does not support $paymentMethod")
        }
        if (secretKey.isBlank()) {
            return GatewayChargeResult(false, message = "Stripe is not configured")
        }

        val response =
            transport.postForm(
                url = "$baseUrl/v1/payment_intents",
                headers =
                    buildMap {
                        put("Authorization", "Bearer $secretKey")
                        idempotencyKey?.let { put("Idempotency-Key", it) }
                    },
                form =
                    buildMap {
                        put("amount", amountToMinorUnits(amount, currency))
                        put("currency", currency.lowercase())
                        put("automatic_payment_methods[enabled]", "true")
                        put("metadata[order_id]", orderId)
                        put("description", "Order $orderId")
                        transactionId?.let { put("metadata[transaction_id]", it) }
                        put("automatic_payment_methods[allow_redirects]", "always")
                        if (require3ds) put("payment_method_options[card][request_three_d_secure]", "any")
                        // Return URL is metadata only: confirmation (and 3DS) is client-side.
                        returnUrl?.let { put("metadata[return_url]", it) }
                    },
            )

        val body = runCatching { json.parseToJsonElement(response.body).jsonObject }.getOrNull()
        if (response.status !in 200..299) {
            return GatewayChargeResult(false, message = stripeError(body, response.status))
        }
        val intent = body ?: return GatewayChargeResult(false, message = "Invalid Stripe response")
        val status = intent.string("status") ?: "unknown"
        val intentId = intent.string("id")
        val clientSecret = intent.string("client_secret")
        val nextActionUrl =
            intent["next_action"]
                ?.jsonObject
                ?.get("redirect_to_url")
                ?.jsonObject
                ?.get("url")
                ?.jsonPrimitive
                ?.contentOrNull

        return when (status) {
            "succeeded" ->
                GatewayChargeResult(
                    success = true,
                    captured = true,
                    gatewayTransactionId = intentId,
                    clientSecret = clientSecret,
                    scaStatus = ScaStatus.AUTHENTICATED,
                    providerStatus = status,
                )
            "requires_action" ->
                GatewayChargeResult(
                    success = true,
                    gatewayTransactionId = intentId,
                    clientSecret = clientSecret,
                    nextActionUrl = nextActionUrl,
                    scaStatus = ScaStatus.REQUIRED,
                    providerStatus = status,
                )
            "requires_confirmation" ->
                GatewayChargeResult(
                    success = true,
                    gatewayTransactionId = intentId,
                    clientSecret = clientSecret,
                    scaStatus = ScaStatus.REQUIRED,
                    providerStatus = status,
                )
            "processing" ->
                GatewayChargeResult(
                    success = true,
                    gatewayTransactionId = intentId,
                    clientSecret = clientSecret,
                    scaStatus = ScaStatus.PENDING,
                    providerStatus = status,
                )
            "requires_payment_method" ->
                GatewayChargeResult(
                    success = true,
                    gatewayTransactionId = intentId,
                    clientSecret = clientSecret,
                    scaStatus = ScaStatus.NOT_REQUIRED,
                    providerStatus = status,
                )
            "canceled" -> GatewayChargeResult(false, message = "Payment intent was canceled")
            else ->
                GatewayChargeResult(
                    success = true,
                    gatewayTransactionId = intentId,
                    clientSecret = clientSecret,
                    scaStatus = ScaStatus.PENDING,
                    providerStatus = status,
                )
        }
    }

    override suspend fun refund(
        providerReference: String,
        amount: BigDecimal,
        currency: String,
        idempotencyKey: String,
    ): GatewayRefundResult {
        if (secretKey.isBlank()) return GatewayRefundResult(false, message = "Stripe is not configured")
        val response =
            transport.postForm(
                url = "$baseUrl/v1/refunds",
                headers =
                    mapOf(
                        "Authorization" to "Bearer $secretKey",
                        "Idempotency-Key" to idempotencyKey,
                    ),
                form =
                    mapOf(
                        "payment_intent" to providerReference,
                        "amount" to amountToMinorUnits(amount, currency),
                    ),
            )
        val body = runCatching { json.parseToJsonElement(response.body).jsonObject }.getOrNull()
        if (response.status !in 200..299) {
            return GatewayRefundResult(false, message = stripeError(body, response.status))
        }
        val refund = body ?: return GatewayRefundResult(false, message = "Invalid Stripe response")
        val status = refund.string("status") ?: "unknown"
        return GatewayRefundResult(
            success = status in setOf("succeeded", "pending", "requires_action"),
            providerRefundId = refund.string("id"),
            status = status,
            message = if (status in setOf("succeeded", "pending", "requires_action")) null else "Refund failed: $status",
        )
    }

    override suspend fun chargeSubscription(
        subscriptionId: String,
        invoiceId: String,
        amount: BigDecimal,
        currency: String,
        providerCustomerReference: String?,
        paymentMethodReference: String,
        idempotencyKey: String,
    ): GatewayChargeResult {
        if (secretKey.isBlank()) return GatewayChargeResult(false, message = "Stripe is not configured")
        if (paymentMethodReference.isBlank()) {
            return GatewayChargeResult(false, message = "No stored payment method for this subscription")
        }
        val response =
            transport.postForm(
                url = "$baseUrl/v1/payment_intents",
                headers =
                    mapOf(
                        "Authorization" to "Bearer $secretKey",
                        "Idempotency-Key" to idempotencyKey,
                    ),
                form =
                    buildMap {
                        put("amount", amountToMinorUnits(amount, currency))
                        put("currency", currency.lowercase())
                        put("payment_method", paymentMethodReference)
                        put("off_session", "true")
                        put("confirm", "true")
                        put("description", "Subscription renewal $subscriptionId")
                        put("metadata[subscription_id]", subscriptionId)
                        put("metadata[subscription_invoice_id]", invoiceId)
                        providerCustomerReference?.let { put("customer", it) }
                    },
            )
        val body = runCatching { json.parseToJsonElement(response.body).jsonObject }.getOrNull()
        if (response.status !in 200..299) {
            return GatewayChargeResult(false, message = stripeError(body, response.status))
        }
        val intent = body ?: return GatewayChargeResult(false, message = "Invalid Stripe response")
        val status = intent.string("status") ?: "unknown"
        val intentId = intent.string("id")
        val nextActionUrl =
            intent["next_action"]
                ?.jsonObject
                ?.get("redirect_to_url")
                ?.jsonObject
                ?.get("url")
                ?.jsonPrimitive
                ?.contentOrNull
        return when (status) {
            "succeeded" ->
                GatewayChargeResult(
                    success = true,
                    captured = true,
                    gatewayTransactionId = intentId,
                    scaStatus = ScaStatus.AUTHENTICATED,
                    providerStatus = status,
                )
            "processing" ->
                GatewayChargeResult(
                    success = true,
                    gatewayTransactionId = intentId,
                    scaStatus = ScaStatus.PENDING,
                    providerStatus = status,
                )
            "requires_action" ->
                GatewayChargeResult(
                    success = true,
                    gatewayTransactionId = intentId,
                    nextActionUrl = nextActionUrl,
                    scaStatus = ScaStatus.REQUIRED,
                    providerStatus = status,
                )
            "requires_payment_method", "canceled" ->
                GatewayChargeResult(false, message = "Recurring charge failed: $status", providerStatus = status)
            else ->
                GatewayChargeResult(
                    success = true,
                    gatewayTransactionId = intentId,
                    scaStatus = ScaStatus.PENDING,
                    providerStatus = status,
                )
        }
    }

    override fun verifyWebhook(
        payload: String,
        signature: String?,
    ): Boolean {
        if (signature.isNullOrBlank() || webhookSecret.isBlank()) return false
        val parts =
            signature.split(',')
                .mapNotNull { part ->
                    val index = part.indexOf('=')
                    if (index <= 0) null else part.substring(0, index) to part.substring(index + 1)
                }
        val timestamp = parts.firstOrNull { it.first == "t" }?.second?.toLongOrNull() ?: return false
        val signatures = parts.filter { it.first == "v1" }.map { it.second }
        if (signatures.isEmpty()) return false
        if (kotlin.math.abs(clock() / 1000 - timestamp) > webhookToleranceSeconds) return false

        val expected = hmacSha256(webhookSecret, "$timestamp.$payload")
        return signatures.any { candidate ->
            MessageDigest.isEqual(expected.toByteArray(StandardCharsets.UTF_8), candidate.toByteArray(StandardCharsets.UTF_8))
        }
    }

    override fun parseWebhook(payload: String): GatewayWebhookEvent {
        val root = json.parseToJsonElement(payload).jsonObject
        val eventId = root.string("id") ?: "unknown"
        val type = root.string("type") ?: "unknown"
        val obj = root["data"]?.jsonObject?.get("object")?.jsonObject

        if (type.startsWith("charge.dispute.")) {
            val disputeId = obj?.string("id")
            val disputeCurrency = obj?.string("currency")?.uppercase(java.util.Locale.ROOT)
            val dueBy =
                obj?.get("evidence_details")
                    ?.jsonObject
                    ?.get("due_by")
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?.toLongOrNull()
                    ?.let { java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochSecond(it), java.time.ZoneOffset.UTC) }
            val paymentRef = obj?.string("payment_intent") ?: obj?.string("charge")
            return GatewayWebhookEvent(
                eventId = eventId,
                provider = provider,
                type = GatewayEventType.DISPUTE_UPDATED,
                providerReference = paymentRef,
                amount = obj?.minorUnits("amount", disputeCurrency),
                currency = disputeCurrency,
                dispute =
                    disputeId?.let {
                        GatewayDisputeUpdate(
                            providerDisputeId = it,
                            paymentReference = paymentRef,
                            status = obj.string("status") ?: "needs_response",
                            amount = obj.minorUnits("amount", disputeCurrency),
                            currency = disputeCurrency,
                            reason = obj.string("reason"),
                            evidenceDueAt = dueBy,
                        )
                    },
            )
        }

        if (type.startsWith("refund.") || type == "charge.refunded") {
            val refundObject =
                if (type == "charge.refunded") {
                    obj?.get("refunds")?.jsonObject?.get("data")?.let { data ->
                        runCatching { data.jsonArray.first().jsonObject }.getOrNull()
                    }
                } else {
                    obj
                }
            val refundId = refundObject?.string("id")
            val refundCurrency = refundObject?.string("currency") ?: obj?.string("currency")
            val refundAmount = refundObject?.minorUnits("amount", refundCurrency)
            return GatewayWebhookEvent(
                eventId = eventId,
                provider = provider,
                type = GatewayEventType.REFUND_UPDATED,
                providerReference = refundObject?.string("payment_intent"),
                amount = refundAmount,
                currency = refundCurrency,
                refund =
                    refundId?.let {
                        GatewayRefundUpdate(
                            providerRefundId = it,
                            status = refundObject.string("status") ?: "unknown",
                            amount = refundAmount,
                        )
                    },
            )
        }

        val intentId = obj?.string("id")
        val intentStatus = obj?.string("status")
        val currency = obj?.string("currency")
        val amount =
            obj?.minorUnits("amount_received", currency)?.takeIf { it > BigDecimal.ZERO }
                ?: obj?.minorUnits("amount", currency)
        val eventType =
            when (type) {
                "payment_intent.succeeded" -> GatewayEventType.PAYMENT_SUCCEEDED
                "payment_intent.payment_failed", "payment_intent.canceled" -> GatewayEventType.PAYMENT_FAILED
                "payment_intent.requires_action", "payment_intent.requires_confirmation" -> GatewayEventType.PAYMENT_REQUIRES_ACTION
                "payment_intent.processing",
                "payment_intent.created",
                "payment_intent.requires_capture",
                -> GatewayEventType.PAYMENT_PROCESSING
                else -> GatewayEventType.UNKNOWN
            }
        return GatewayWebhookEvent(
            eventId = eventId,
            provider = provider,
            type = eventType,
            providerReference = intentId.takeIf { eventType != GatewayEventType.UNKNOWN },
            amount = amount,
            currency = currency,
            scaStatus =
                when (eventType) {
                    GatewayEventType.PAYMENT_SUCCEEDED -> ScaStatus.AUTHENTICATED
                    GatewayEventType.PAYMENT_FAILED -> ScaStatus.FAILED
                    GatewayEventType.PAYMENT_REQUIRES_ACTION -> ScaStatus.REQUIRED
                    GatewayEventType.PAYMENT_PROCESSING -> ScaStatus.PENDING
                    else -> null
                },
            providerStatus = intentStatus,
            metadata =
                obj?.get("metadata")?.jsonObject?.mapValues {
                    it.value.jsonPrimitive.contentOrNull.orEmpty()
                }.orEmpty(),
        )
    }

    private fun stripeError(
        body: JsonObject?,
        statusCode: Int,
    ): String =
        body?.get("error")?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
            ?: "Stripe request failed with HTTP $statusCode"

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.minorUnits(
        key: String,
        currency: String?,
    ): BigDecimal? {
        val scale = currencyScale(currency)
        return this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()?.let {
            BigDecimal(it).movePointLeft(scale).setScale(maxOf(2, scale), RoundingMode.HALF_UP)
        }
    }

    private fun amountToMinorUnits(
        amount: BigDecimal,
        currency: String?,
    ): String = amount.movePointRight(currencyScale(currency)).setScale(0, RoundingMode.HALF_UP).toPlainString()

    /** Stripe expresses amounts in the currency's smallest unit, not always cents. */
    private fun currencyScale(currency: String?): Int =
        when (currency?.trim()?.uppercase(java.util.Locale.ROOT)) {
            "BIF", "CLP", "DJF", "GNF", "JPY", "KMF", "KRW", "MGA", "PYG", "RWF", "UGX", "VND", "VUV", "XAF", "XOF", "XPF" -> 0
            "BHD", "IQD", "JOD", "KWD", "LYD", "OMR", "TND" -> 3
            else -> 2
        }

    companion object {
        fun hmacSha256(
            secret: String,
            payload: String,
        ): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
            return HexFormat.of().formatHex(mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8)))
        }
    }
}
