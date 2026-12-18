package com.piashcse.feature.payment

import com.piashcse.constants.PaymentMethod
import com.piashcse.constants.PaymentProvider
import com.piashcse.constants.ScaStatus
import com.piashcse.service.payment.*
import kotlinx.coroutines.runBlocking
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StripePaymentGatewayTest {
    private val secretKey = "sk_test_123"
    private val webhookSecret = "whsec_test_123"
    private val now = 1_700_000_000_000L

    private class FakeTransport(
        private val respond: (Map<String, String>) -> GatewayHttpResponse,
    ) : HttpTransport {
        val requests = mutableListOf<Pair<String, Map<String, String>>>()

        override suspend fun postForm(
            url: String,
            headers: Map<String, String>,
            form: Map<String, String>,
        ): GatewayHttpResponse {
            requests += url to form
            return respond(form)
        }
    }

    private fun gateway(transport: HttpTransport) =
        StripePaymentGateway(
            secretKey = secretKey,
            webhookSecret = webhookSecret,
            baseUrl = "https://stripe.test",
            transport = transport,
            clock = { now },
        )

    @Test
    fun `charge returns client secret and 3DS action`() =
        runBlocking {
            val transport =
                FakeTransport {
                    GatewayHttpResponse(
                        200,
                        """
                        {"id":"pi_123","status":"requires_action","client_secret":"pi_123_secret",
                         "next_action":{"redirect_to_url":{"url":"https://3ds.example/redirect"}}}
                        """.trimIndent(),
                    )
                }
            val result =
                gateway(transport).charge(
                    orderId = "order-1",
                    amount = BigDecimal("25.00"),
                    currency = "usd",
                    paymentMethod = PaymentMethod.CREDIT_CARD,
                    transactionId = "tx-1",
                    returnUrl = "https://shop.example/return",
                    idempotencyKey = "charge-1",
                )

            assertTrue(result.success)
            assertFalse(result.captured)
            assertEquals("pi_123", result.gatewayTransactionId)
            assertEquals("pi_123_secret", result.clientSecret)
            assertEquals("https://3ds.example/redirect", result.nextActionUrl)
            assertEquals(ScaStatus.REQUIRED, result.scaStatus)
            assertEquals("2500", transport.requests.single().second["amount"])
            assertEquals("usd", transport.requests.single().second["currency"])
            assertEquals("tx-1", transport.requests.single().second["metadata[transaction_id]"])
        }

    @Test
    fun `charge reports an immediate capture`() =
        runBlocking {
            val transport =
                FakeTransport {
                    GatewayHttpResponse(200, """{"id":"pi_ok","status":"succeeded","client_secret":"pi_ok_secret"}""")
                }
            val result =
                gateway(transport).charge("order-1", BigDecimal("10.00"), "USD", PaymentMethod.CREDIT_CARD, null)

            assertTrue(result.success)
            assertTrue(result.captured)
            assertEquals(ScaStatus.AUTHENTICATED, result.scaStatus)
        }

    @Test
    fun `charge surfaces provider errors`() =
        runBlocking {
            val transport =
                FakeTransport {
                    GatewayHttpResponse(402, """{"error":{"message":"Your card was declined."}}""")
                }
            val result =
                gateway(transport).charge("order-1", BigDecimal("10.00"), "USD", PaymentMethod.CREDIT_CARD, null)

            assertFalse(result.success)
            assertEquals("Your card was declined.", result.message)
        }

    @Test
    fun `refund returns the provider refund id`() =
        runBlocking {
            val transport =
                FakeTransport {
                    GatewayHttpResponse(200, """{"id":"re_1","status":"succeeded","amount":2500,"currency":"usd"}""")
                }
            val result = gateway(transport).refund("pi_123", BigDecimal("25.00"), "usd", "refund:req-1")

            assertTrue(result.success)
            assertEquals("re_1", result.providerRefundId)
            assertEquals("succeeded", result.status)
            assertEquals("2500", transport.requests.single().second["amount"])
        }

    @Test
    fun `zero decimal and three decimal currencies use currency-aware minor units`() =
        runBlocking {
            val transport =
                FakeTransport { form ->
                    if ("amount" in form && form["currency"] == "jpy") {
                        GatewayHttpResponse(200, """{"id":"pi_jpy","status":"succeeded"}""")
                    } else if (form["currency"] == "kwd") {
                        GatewayHttpResponse(200, """{"id":"pi_kwd","status":"succeeded"}""")
                    } else {
                        GatewayHttpResponse(200, """{"id":"re_1","status":"succeeded"}""")
                    }
                }
            val gw = gateway(transport)
            gw.charge("order-jpy", BigDecimal("1500"), "JPY", PaymentMethod.CREDIT_CARD, null)
            assertEquals("1500", transport.requests.last().second["amount"])
            gw.charge("order-kwd", BigDecimal("1.234"), "KWD", PaymentMethod.CREDIT_CARD, null)
            assertEquals("1234", transport.requests.last().second["amount"])
            gw.refund("pi_jpy", BigDecimal("1500"), "JPY", "refund:jpy")
            assertEquals("1500", transport.requests.last().second["amount"])

            val parsed =
                gw.parseWebhook(
                    """
                    {"id":"evt_jpy","type":"payment_intent.succeeded",
                     "data":{"object":{"id":"pi_jpy","status":"succeeded","amount_received":1500,"currency":"jpy"}}}
                    """.trimIndent(),
                )
            assertEquals(BigDecimal("1500.00"), parsed.amount)
        }

    @Test
    fun `parses provider dispute webhooks`() {
        val gateway = gateway(FakeTransport { GatewayHttpResponse(200, "{}") })
        val dispute =
            gateway.parseWebhook(
                """
                {"id":"evt_dispute","type":"charge.dispute.created",
                 "data":{"object":{"id":"dp_1","payment_intent":"pi_123","amount":2500,"currency":"usd",
                   "status":"needs_response","reason":"fraudulent",
                   "evidence_details":{"due_by":1700000000}}}}
                """.trimIndent(),
            )
        assertEquals(GatewayEventType.DISPUTE_UPDATED, dispute.type)
        assertEquals("dp_1", dispute.dispute?.providerDisputeId)
        assertEquals("pi_123", dispute.dispute?.paymentReference)
        assertEquals(BigDecimal("25.00"), dispute.dispute?.amount)
        assertEquals("needs_response", dispute.dispute?.status)
        assertEquals("fraudulent", dispute.dispute?.reason)
        assertTrue(dispute.dispute?.evidenceDueAt != null)
    }

    @Test
    fun `webhook signature is verified against the raw payload`() {
        val payload = """{"id":"evt_1","type":"payment_intent.succeeded"}"""
        val timestamp = now / 1000
        val signature = StripePaymentGateway.hmacSha256(webhookSecret, "$timestamp.$payload")
        val gateway = gateway(FakeTransport { GatewayHttpResponse(200, "{}") })

        assertTrue(gateway.verifyWebhook(payload, "t=$timestamp,v1=$signature"))
        assertFalse(gateway.verifyWebhook("$payload ", "t=$timestamp,v1=$signature"))
        assertFalse(gateway.verifyWebhook(payload, "t=$timestamp,v1=deadbeef"))
        assertFalse(gateway.verifyWebhook(payload, "t=1,v1=$signature"))
        assertFalse(gateway.verifyWebhook(payload, null))
    }

    @Test
    fun `parses payment and refund webhook events`() {
        val gateway = gateway(FakeTransport { GatewayHttpResponse(200, "{}") })

        val succeeded =
            gateway.parseWebhook(
                """
                {"id":"evt_1","type":"payment_intent.succeeded",
                 "data":{"object":{"id":"pi_123","status":"succeeded","amount_received":2500,"currency":"usd"}}}
                """.trimIndent(),
            )
        assertEquals(GatewayEventType.PAYMENT_SUCCEEDED, succeeded.type)
        assertEquals("pi_123", succeeded.providerReference)
        assertEquals(BigDecimal("25.00"), succeeded.amount)
        assertEquals(ScaStatus.AUTHENTICATED, succeeded.scaStatus)

        val failed =
            gateway.parseWebhook(
                """
                {"id":"evt_2","type":"payment_intent.payment_failed",
                 "data":{"object":{"id":"pi_124","status":"requires_payment_method","amount":2500,"currency":"usd"}}}
                """.trimIndent(),
            )
        assertEquals(GatewayEventType.PAYMENT_FAILED, failed.type)
        assertEquals(ScaStatus.FAILED, failed.scaStatus)

        val refund =
            gateway.parseWebhook(
                """
                {"id":"evt_3","type":"refund.updated",
                 "data":{"object":{"id":"re_1","payment_intent":"pi_123","status":"succeeded","amount":2500,"currency":"usd"}}}
                """.trimIndent(),
            )
        assertEquals(GatewayEventType.REFUND_UPDATED, refund.type)
        assertEquals("re_1", refund.refund?.providerRefundId)
        assertEquals("succeeded", refund.refund?.status)
        assertEquals("pi_123", refund.providerReference)
    }

    @Test
    fun `subscription renewal charges the stored payment method off session`() =
        runBlocking {
            val transport =
                FakeTransport {
                    GatewayHttpResponse(200, """{"id":"pi_renew","status":"succeeded"}""")
                }
            val result =
                gateway(transport).chargeSubscription(
                    subscriptionId = "sub-1",
                    invoiceId = "inv-1",
                    amount = BigDecimal("9.99"),
                    currency = "USD",
                    providerCustomerReference = "cus_1",
                    paymentMethodReference = "pm_1",
                    idempotencyKey = "renew:inv-1:1",
                )

            assertTrue(result.success)
            assertTrue(result.captured)
            assertEquals("pi_renew", result.gatewayTransactionId)
            val form = transport.requests.single().second
            assertEquals("999", form["amount"])
            assertEquals("pm_1", form["payment_method"])
            assertEquals("cus_1", form["customer"])
            assertEquals("true", form["off_session"])
            assertEquals("true", form["confirm"])
            assertEquals("sub-1", form["metadata[subscription_id]"])
            assertEquals("inv-1", form["metadata[subscription_invoice_id]"])
        }

    @Test
    fun `subscription webhook exposes invoice metadata`() {
        val gateway = gateway(FakeTransport { GatewayHttpResponse(200, "{}") })
        val event =
            gateway.parseWebhook(
                """
                {"id":"evt_sub","type":"payment_intent.succeeded",
                 "data":{"object":{"id":"pi_sub","status":"succeeded","amount_received":999,"currency":"usd",
                   "metadata":{"subscription_id":"sub-1","subscription_invoice_id":"inv-1"}}}}
                """.trimIndent(),
            )
        assertEquals("inv-1", event.metadata["subscription_invoice_id"])
        assertEquals("sub-1", event.metadata["subscription_id"])
    }

    @Test
    fun `unknown events do not mutate anything`() {
        val gateway = gateway(FakeTransport { GatewayHttpResponse(200, "{}") })
        val event =
            gateway.parseWebhook(
                """{"id":"evt_unknown","type":"customer.created","data":{"object":{"id":"cus_1"}}}""",
            )
        assertEquals(GatewayEventType.UNKNOWN, event.type)
        assertNull(event.providerReference)
    }

    @Test
    fun `manual gateway supports cash on delivery and bank transfer`() =
        runBlocking {
            val gateway = ManualPaymentGateway()
            assertEquals(PaymentProvider.MANUAL, gateway.provider)
            assertTrue(gateway.supports(PaymentMethod.COD))
            assertTrue(gateway.supports(PaymentMethod.BANK_TRANSFER))
            assertFalse(gateway.supports(PaymentMethod.CREDIT_CARD))
            assertFalse(gateway.ownsProviderReference("offline:order-1"))
            assertFalse(gateway.verifyWebhook("{}", "sig"))
            assertFalse(gateway.refund("pi_1", BigDecimal.ONE, "USD", "refund:1").success)
        }
}
