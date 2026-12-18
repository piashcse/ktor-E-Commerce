package com.piashcse.database

import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentMethod
import com.piashcse.constants.PaymentProvider
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.RiskDecision
import com.piashcse.constants.ScaStatus
import com.piashcse.constants.UserType
import com.piashcse.constants.WebhookEventStatus
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.PaymentDAO
import com.piashcse.database.entities.PaymentWebhookEventDAO
import com.piashcse.database.entities.PaymentWebhookEventTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.feature.fraud.FraudService
import com.piashcse.feature.loyalty.LoyaltyService
import com.piashcse.feature.payment.PaymentRepositoryImpl
import com.piashcse.feature.refund_request.RefundRequestRepositoryImpl
import com.piashcse.feature.subscription.SubscriptionBillingService
import com.piashcse.service.DigitalDeliveryService
import com.piashcse.service.payment.*
import com.piashcse.service.payment.GatewayChargeResult
import com.piashcse.service.payment.GatewayEventType
import com.piashcse.service.payment.GatewayRefundResult
import com.piashcse.service.payment.GatewayWebhookEvent
import com.piashcse.service.payment.PaymentGateway
import com.piashcse.utils.validator.ValidationException
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Signed provider webhooks against a real PostgreSQL database. */
class PaymentWebhookIntegrationTest {
    @Test
    fun `signed webhook completes a payment exactly once`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            runWebhookFlow(jdbcUrl, user, password)
        }
    }

    @Test
    fun `late payment for a canceled order is refunded`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            runLatePaymentFlow(jdbcUrl, user, password)
        }
    }

    @Test
    fun `duplicate captured payment is auto-refunded idempotently`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            Flyway
                .configure()
                .dataSource(jdbcUrl, user, password)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            Database.connect(jdbcUrl, user = user, password = password)
            val suffix = UUID.randomUUID().toString().take(8)
            lateinit var duplicatePaymentId: String
            transaction {
                val customer =
                    UserDAO.new {
                        email = "dup-$suffix@example.com"
                        userType = UserType.CUSTOMER
                        this.password = "hashed"
                        isVerified = true
                    }
                val order =
                    OrderDAO.new {
                        userId = customer.id
                        orderNumber = "DUP-$suffix"
                        subTotal = BigDecimal("10.00")
                        total = BigDecimal("10.00")
                        status = OrderStatus.PAID
                        paymentStatus = PaymentStatus.COMPLETED
                    }
                PaymentDAO.new {
                    this.orderId = order.id
                    this.userId = customer.id
                    amount = BigDecimal("10.00")
                    currency = "USD"
                    paymentMethod = PaymentMethod.CREDIT_CARD
                    status = PaymentStatus.COMPLETED
                    provider = PaymentProvider.STRIPE
                    providerReference = "pi_first_$suffix"
                    transactionId = "pi_first_$suffix"
                }
                duplicatePaymentId =
                    PaymentDAO
                        .new {
                            this.orderId = order.id
                            this.userId = customer.id
                            amount = BigDecimal("10.00")
                            currency = "USD"
                            paymentMethod = PaymentMethod.CREDIT_CARD
                            status = PaymentStatus.PENDING
                            provider = PaymentProvider.STRIPE
                            providerReference = "pi_dup_$suffix"
                            transactionId = "pi_dup_$suffix"
                        }.id.value
            }
            val refundedKeys = mutableListOf<String>()
            val gateway =
                object : PaymentGateway {
                    override val name: String = "fake-stripe"
                    override val provider: PaymentProvider = PaymentProvider.STRIPE

                    override fun supports(paymentMethod: PaymentMethod) = true

                    override suspend fun charge(
                        orderId: String,
                        amount: BigDecimal,
                        currency: String,
                        paymentMethod: PaymentMethod,
                        transactionId: String?,
                        returnUrl: String?,
                        idempotencyKey: String?,
                        require3ds: Boolean,
                    ) = GatewayChargeResult(true)

                    override suspend fun refund(
                        providerReference: String,
                        amount: BigDecimal,
                        currency: String,
                        idempotencyKey: String,
                    ): GatewayRefundResult {
                        refundedKeys += idempotencyKey
                        return GatewayRefundResult(true, "re_dup", "succeeded")
                    }

                    override fun verifyWebhook(
                        payload: String,
                        signature: String?,
                    ) = signature == "sig"

                    override fun parseWebhook(payload: String) =
                        GatewayWebhookEvent(
                            eventId = "evt_dup_$suffix",
                            provider = PaymentProvider.STRIPE,
                            type = GatewayEventType.PAYMENT_SUCCEEDED,
                            providerReference = "pi_dup_$suffix",
                            amount = BigDecimal("10.00"),
                            currency = "USD",
                        )
                }
            val repo =
                PaymentRepositoryImpl(
                    gateway,
                    FraudService(),
                    LoyaltyService(),
                    DigitalDeliveryService(),
                    SubscriptionBillingService(DigitalDeliveryService(), gateway),
                    RefundRequestRepositoryImpl(gateway),
                )
            val result = kotlinx.coroutines.runBlocking { repo.handleWebhook("stripe", "{}", "sig") }
            assertTrue(result.accepted)
            assertEquals(listOf("duplicate-capture:$duplicatePaymentId"), refundedKeys)
            transaction {
                val duplicate = PaymentDAO.findById(duplicatePaymentId)!!
                assertEquals(PaymentStatus.REFUNDED, duplicate.status)
                assertEquals("duplicate_capture_refunded", duplicate.providerStatus)
                val record =
                    PaymentWebhookEventDAO.find { PaymentWebhookEventTable.eventId eq "evt_dup_$suffix" }.single()
                assertEquals(WebhookEventStatus.PROCESSED, record.status)
            }
        }
    }

    @Test
    fun `amount mismatch webhook is recorded failed and flagged for review`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            Flyway
                .configure()
                .dataSource(jdbcUrl, user, password)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            Database.connect(jdbcUrl, user = user, password = password)
            val suffix = UUID.randomUUID().toString().take(8)
            lateinit var paymentId: String
            transaction {
                val customer =
                    UserDAO.new {
                        email = "mismatch-$suffix@example.com"
                        userType = UserType.CUSTOMER
                        this.password = "hashed"
                        isVerified = true
                    }
                val order =
                    OrderDAO.new {
                        userId = customer.id
                        orderNumber = "MISMATCH-$suffix"
                        subTotal = BigDecimal("10.00")
                        total = BigDecimal("10.00")
                    }
                paymentId =
                    PaymentDAO
                        .new {
                            this.orderId = order.id
                            this.userId = customer.id
                            amount = BigDecimal("10.00")
                            currency = "USD"
                            paymentMethod = PaymentMethod.CREDIT_CARD
                            status = PaymentStatus.PENDING
                            provider = PaymentProvider.STRIPE
                            providerReference = "pi_mismatch_$suffix"
                            transactionId = "pi_mismatch_$suffix"
                        }.id.value
            }
            val gateway =
                object : PaymentGateway {
                    override val name: String = "fake-stripe"
                    override val provider: PaymentProvider = PaymentProvider.STRIPE

                    override fun supports(paymentMethod: PaymentMethod) = true

                    override suspend fun charge(
                        orderId: String,
                        amount: BigDecimal,
                        currency: String,
                        paymentMethod: PaymentMethod,
                        transactionId: String?,
                        returnUrl: String?,
                        idempotencyKey: String?,
                        require3ds: Boolean,
                    ) = GatewayChargeResult(true)

                    override suspend fun refund(
                        providerReference: String,
                        amount: BigDecimal,
                        currency: String,
                        idempotencyKey: String,
                    ) = GatewayRefundResult(false, message = "unused")

                    override fun verifyWebhook(
                        payload: String,
                        signature: String?,
                    ) = signature == "sig"

                    override fun parseWebhook(payload: String) =
                        GatewayWebhookEvent(
                            eventId = "evt_mismatch_$suffix",
                            provider = PaymentProvider.STRIPE,
                            type = GatewayEventType.PAYMENT_SUCCEEDED,
                            providerReference = "pi_mismatch_$suffix",
                            amount = BigDecimal("9.00"),
                            currency = "USD",
                        )
                }
            val repo =
                PaymentRepositoryImpl(
                    gateway,
                    FraudService(),
                    LoyaltyService(),
                    DigitalDeliveryService(),
                    SubscriptionBillingService(DigitalDeliveryService(), gateway),
                    RefundRequestRepositoryImpl(gateway),
                )
            val result = kotlinx.coroutines.runBlocking { repo.handleWebhook("stripe", "{}", "sig") }
            assertTrue(result.accepted)
            assertTrue(result.message.contains("flagged for review"))
            transaction {
                val payment = PaymentDAO.findById(paymentId)!!
                assertEquals(PaymentStatus.PENDING, payment.status)
                assertEquals(RiskDecision.REVIEW, payment.riskDecision)
                assertTrue(payment.providerStatus.orEmpty().startsWith("webhook_review:"))
                val record =
                    PaymentWebhookEventDAO.find { PaymentWebhookEventTable.eventId eq "evt_mismatch_$suffix" }.single()
                assertEquals(WebhookEventStatus.FAILED, record.status)
                assertTrue(record.error.orEmpty().contains("amount mismatch"))
            }
        }
    }

    @Test
    fun `refund webhook for unknown provider refund id stays retryable`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            Flyway
                .configure()
                .dataSource(jdbcUrl, user, password)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            Database.connect(jdbcUrl, user = user, password = password)
            val suffix = UUID.randomUUID().toString().take(8)
            val gateway =
                object : PaymentGateway {
                    override val name: String = "fake-stripe"
                    override val provider: PaymentProvider = PaymentProvider.STRIPE

                    override fun supports(paymentMethod: PaymentMethod) = true

                    override suspend fun charge(
                        orderId: String,
                        amount: BigDecimal,
                        currency: String,
                        paymentMethod: PaymentMethod,
                        transactionId: String?,
                        returnUrl: String?,
                        idempotencyKey: String?,
                        require3ds: Boolean,
                    ) = GatewayChargeResult(true)

                    override suspend fun refund(
                        providerReference: String,
                        amount: BigDecimal,
                        currency: String,
                        idempotencyKey: String,
                    ) = GatewayRefundResult(false, message = "unused")

                    override fun verifyWebhook(
                        payload: String,
                        signature: String?,
                    ) = signature == "sig"

                    override fun parseWebhook(payload: String) =
                        GatewayWebhookEvent(
                            eventId = "evt_refund_$suffix",
                            provider = PaymentProvider.STRIPE,
                            type = GatewayEventType.REFUND_UPDATED,
                            currency = "USD",
                            refund =
                                GatewayRefundUpdate(
                                    providerRefundId = "re_unknown_$suffix",
                                    status = "succeeded",
                                    amount = BigDecimal("10.00"),
                                ),
                        )
                }
            val repo =
                PaymentRepositoryImpl(
                    gateway,
                    FraudService(),
                    LoyaltyService(),
                    DigitalDeliveryService(),
                    SubscriptionBillingService(DigitalDeliveryService(), gateway),
                    RefundRequestRepositoryImpl(gateway),
                )
            val result = kotlinx.coroutines.runBlocking { repo.handleWebhook("stripe", "{}", "sig") }
            assertTrue(!result.accepted)
            transaction {
                val record =
                    PaymentWebhookEventDAO.find { PaymentWebhookEventTable.eventId eq "evt_refund_$suffix" }.single()
                assertEquals(WebhookEventStatus.RECEIVED, record.status)
                assertTrue(record.error.orEmpty().contains("not found"))
            }
        }
    }

    private fun runLatePaymentFlow(
        jdbcUrl: String,
        user: String,
        dbPassword: String,
    ) {
        Flyway
            .configure()
            .dataSource(jdbcUrl, user, dbPassword)
            .locations("classpath:db/migration")
            .load()
            .migrate()
        Database.connect(jdbcUrl, user = user, password = dbPassword)

        val suffix = UUID.randomUUID().toString().take(8)
        val lateReference = "pi_late_$suffix"
        lateinit var orderId: String
        lateinit var paymentId: String
        transaction {
            val customer =
                UserDAO.new {
                    email = "late-webhook-$suffix@example.com"
                    userType = UserType.CUSTOMER
                    this.password = "hashed"
                    isVerified = true
                }
            val order =
                OrderDAO.new {
                    userId = customer.id
                    orderNumber = "LATE-$suffix"
                    subTotal = BigDecimal("10.00")
                    total = BigDecimal("10.00")
                    status = OrderStatus.CANCELED
                    paymentStatus = PaymentStatus.PENDING
                }
            orderId = order.id.value
            val payment =
                PaymentDAO.new {
                    this.orderId = order.id
                    this.userId = customer.id
                    amount = BigDecimal("10.00")
                    currency = "USD"
                    paymentMethod = PaymentMethod.CREDIT_CARD
                    status = PaymentStatus.PENDING
                    provider = PaymentProvider.STRIPE
                    providerReference = lateReference
                    transactionId = lateReference
                }
            paymentId = payment.id.value
        }

        var refunds = 0
        val gateway =
            object : PaymentGateway {
                override val name = "fake-stripe"
                override val provider = PaymentProvider.STRIPE

                override fun supports(paymentMethod: PaymentMethod) = true

                override suspend fun charge(
                    orderId: String,
                    amount: BigDecimal,
                    currency: String,
                    paymentMethod: PaymentMethod,
                    transactionId: String?,
                    returnUrl: String?,
                    idempotencyKey: String?,
                    require3ds: Boolean,
                ) = GatewayChargeResult(true)

                override suspend fun refund(
                    providerReference: String,
                    amount: BigDecimal,
                    currency: String,
                    idempotencyKey: String,
                ): GatewayRefundResult {
                    refunds += 1
                    return GatewayRefundResult(true, "re_late", "succeeded")
                }

                override fun verifyWebhook(
                    payload: String,
                    signature: String?,
                ) = signature == "sig"

                override fun parseWebhook(payload: String) =
                    GatewayWebhookEvent(
                        eventId = "evt_late_$suffix",
                        provider = PaymentProvider.STRIPE,
                        type = GatewayEventType.PAYMENT_SUCCEEDED,
                        providerReference = lateReference,
                        amount = BigDecimal("10.00"),
                        currency = "USD",
                    )
            }

        val result =
            kotlinx.coroutines.runBlocking {
                PaymentRepositoryImpl(
                    gateway,
                    FraudService(),
                    LoyaltyService(),
                    DigitalDeliveryService(),
                    SubscriptionBillingService(DigitalDeliveryService(), gateway),
                    RefundRequestRepositoryImpl(gateway),
                ).handleWebhook("stripe", "{}", "sig")
            }
        assertTrue(result.accepted)
        assertEquals(1, refunds)
        transaction {
            assertEquals(PaymentStatus.REFUNDED, PaymentDAO.findById(paymentId)!!.status)
            assertEquals(OrderStatus.CANCELED, OrderDAO.findById(orderId)!!.status)
        }
    }

    private fun runWebhookFlow(
        jdbcUrl: String,
        user: String,
        dbPassword: String,
    ) {
        Flyway
            .configure()
            .dataSource(jdbcUrl, user, dbPassword)
            .locations("classpath:db/migration")
            .load()
            .migrate()
        Database.connect(jdbcUrl, user = user, password = dbPassword)

        val suffix = UUID.randomUUID().toString().take(8)
        lateinit var orderId: String
        lateinit var paymentId: String
        lateinit var replayEventId: String
        val reference = "pi_$suffix"

        transaction {
            val customer =
                UserDAO.new {
                    email = "webhook-customer-$suffix@example.com"
                    userType = UserType.CUSTOMER
                    this.password = "hashed"
                    isVerified = true
                }
            val order =
                OrderDAO.new {
                    userId = customer.id
                    orderNumber = "WEBHOOK-$suffix"
                    subTotal = BigDecimal("10.00")
                    total = BigDecimal("10.00")
                }
            orderId = order.id.value
            val payment =
                PaymentDAO.new {
                    this.orderId = order.id
                    this.userId = customer.id
                    amount = BigDecimal("10.00")
                    currency = "USD"
                    paymentMethod = PaymentMethod.CREDIT_CARD
                    status = PaymentStatus.PENDING
                    provider = PaymentProvider.STRIPE
                    providerReference = reference
                    providerStatus = "requires_action"
                    scaStatus = ScaStatus.REQUIRED
                    transactionId = reference
                }
            paymentId = payment.id.value
            replayEventId =
                PaymentWebhookEventDAO
                    .new {
                        provider = PaymentProvider.STRIPE
                        eventId = "replay-$suffix"
                        eventType = "PAYMENT_SUCCEEDED"
                        this.payload = "{}"
                        status = WebhookEventStatus.IGNORED
                        error = "Stored for replay test"
                    }.id.value
        }

        val gateway =
            object : PaymentGateway {
                override val name: String = "fake-stripe"
                override val provider: PaymentProvider = PaymentProvider.STRIPE

                override fun supports(paymentMethod: PaymentMethod): Boolean = true

                override suspend fun charge(
                    orderId: String,
                    amount: BigDecimal,
                    currency: String,
                    paymentMethod: PaymentMethod,
                    transactionId: String?,
                    returnUrl: String?,
                    idempotencyKey: String?,
                    require3ds: Boolean,
                ): GatewayChargeResult = GatewayChargeResult(true)

                override suspend fun refund(
                    providerReference: String,
                    amount: BigDecimal,
                    currency: String,
                    idempotencyKey: String,
                ): GatewayRefundResult = GatewayRefundResult(true, "re_1", "succeeded")

                override fun verifyWebhook(
                    payload: String,
                    signature: String?,
                ): Boolean = signature == "sig"

                override fun parseWebhook(payload: String): GatewayWebhookEvent =
                    GatewayWebhookEvent(
                        eventId = "evt_$suffix",
                        provider = PaymentProvider.STRIPE,
                        type = GatewayEventType.PAYMENT_SUCCEEDED,
                        providerReference = reference,
                        amount = BigDecimal("10.00"),
                        currency = "USD",
                        scaStatus = ScaStatus.AUTHENTICATED,
                        providerStatus = "succeeded",
                    )
            }

        val repo =
            PaymentRepositoryImpl(
                gateway,
                FraudService(),
                LoyaltyService(),
                DigitalDeliveryService(),
                SubscriptionBillingService(DigitalDeliveryService(), gateway),
                RefundRequestRepositoryImpl(gateway),
            )
        val first = kotlinx.coroutines.runBlocking { repo.handleWebhook("stripe", "{}", "sig") }
        assertTrue(first.accepted)
        assertTrue(!first.duplicate)

        transaction {
            val payment = PaymentDAO.findById(paymentId)!!
            assertEquals(PaymentStatus.COMPLETED, payment.status)
            assertEquals(ScaStatus.AUTHENTICATED, payment.scaStatus)
            val order = OrderDAO.findById(orderId)!!
            assertEquals(PaymentStatus.COMPLETED, order.paymentStatus)
            assertEquals(OrderStatus.PAID, order.status)
            assertEquals(
                1,
                PaymentWebhookEventDAO.find { PaymentWebhookEventTable.eventId eq "evt_$suffix" }.count().toInt(),
            )
        }

        val duplicate = kotlinx.coroutines.runBlocking { repo.handleWebhook("stripe", "{}", "sig") }
        assertTrue(duplicate.accepted)
        assertTrue(duplicate.duplicate)

        assertFailsWith<ValidationException> {
            kotlinx.coroutines.runBlocking { repo.handleWebhook("stripe", "{}", "bad") }
        }
        assertFailsWith<com.piashcse.utils.validator.NotFoundException> {
            kotlinx.coroutines.runBlocking { repo.handleWebhook("unknown", "{}", "sig") }
        }

        val replayed = kotlinx.coroutines.runBlocking { repo.replayWebhook(replayEventId, "admin-1") }
        assertTrue(replayed.accepted)
        transaction {
            val record = PaymentWebhookEventDAO.findById(replayEventId)!!
            assertEquals(WebhookEventStatus.PROCESSED, record.status)
            assertEquals(null, record.error)
        }
    }
}
