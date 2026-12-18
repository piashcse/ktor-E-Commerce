package com.piashcse.feature.subscription

import com.piashcse.config.DotEnvConfig
import com.piashcse.constants.PaymentProvider
import com.piashcse.service.payment.PaymentGateway
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * Verifies that a client-supplied provider payment-method token belongs to the
 * supplied provider customer before it is stored for off-session renewals.
 *
 * [com.piashcse.service.payment.PaymentGateway] intentionally has no token
 * lookup method, so the default implementation calls the provider's REST API
 * directly when the gateway is Stripe and fails closed for every provider whose
 * ownership cannot be verified. Tests (and future providers) can supply a
 * custom implementation through the billing service constructor.
 */
interface SubscriptionTokenVerifier {
    suspend fun verifyPaymentMethod(
        userId: String,
        providerCustomerReference: String,
        paymentMethodReference: String,
    ): Boolean
}

class ProviderSubscriptionTokenVerifier(
    private val gateway: PaymentGateway,
) : SubscriptionTokenVerifier {
    private val log = LoggerFactory.getLogger(ProviderSubscriptionTokenVerifier::class.java)
    private val json = Json { ignoreUnknownKeys = true }
    private val httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    override suspend fun verifyPaymentMethod(
        userId: String,
        providerCustomerReference: String,
        paymentMethodReference: String,
    ): Boolean {
        if (providerCustomerReference.isBlank() || paymentMethodReference.isBlank()) return false
        return when (gateway.provider) {
            PaymentProvider.MANUAL -> false
            PaymentProvider.STRIPE -> verifyStripe(userId, providerCustomerReference, paymentMethodReference)
        }
    }

    private suspend fun verifyStripe(
        userId: String,
        providerCustomerReference: String,
        paymentMethodReference: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val secret = DotEnvConfig.stripeSecretKey
            if (secret.isBlank()) {
                log.warn("Stripe secret is not configured; refusing to store unverified payment method")
                return@withContext false
            }
            val baseUrl = DotEnvConfig.stripeBaseUrl.trimEnd('/')
            val paymentMethod =
                getJson("$baseUrl/v1/payment_methods/${encode(paymentMethodReference)}", secret)
                    ?: return@withContext false
            val owner = paymentMethod.string("customer") ?: return@withContext false
            if (owner != providerCustomerReference) {
                log.warn("Payment method $paymentMethodReference is not owned by customer $providerCustomerReference")
                return@withContext false
            }
            val type = paymentMethod.string("type")
            if (type != null && type != "card") return@withContext false
            val pmBoundUser = paymentMethod["metadata"]?.safeObject()?.string("user_id")
            if (!pmBoundUser.isNullOrBlank() && pmBoundUser != userId) return@withContext false

            val customer =
                getJson("$baseUrl/v1/customers/${encode(providerCustomerReference)}", secret)
                    ?: return@withContext false
            if (customer["deleted"]?.jsonPrimitive?.booleanOrNull == true) return@withContext false
            val customerBoundUser = customer["metadata"]?.safeObject()?.string("user_id")
            if (!customerBoundUser.isNullOrBlank() && customerBoundUser != userId) return@withContext false
            true
        }

    private fun getJson(
        url: String,
        secret: String,
    ): JsonObject? =
        runCatching {
            val request =
                HttpRequest
                    .newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer $secret")
                    .GET()
                    .build()
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) {
                log.warn("Stripe token verification returned HTTP ${response.statusCode()}")
                null
            } else {
                json.parseToJsonElement(response.body()).jsonObject
            }
        }.onFailure { log.warn("Stripe token verification failed: ${it.message}") }
            .getOrNull()

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private fun kotlinx.serialization.json.JsonElement.safeObject(): JsonObject? = runCatching { jsonObject }.getOrNull()

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)
}
