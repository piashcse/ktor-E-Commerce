@file:Suppress("LongMethod")

package com.piashcse.database

import com.piashcse.constants.B2bAccountStatus
import com.piashcse.constants.B2bInvoiceStatus
import com.piashcse.constants.B2bQuoteStatus
import com.piashcse.constants.BillingInterval
import com.piashcse.constants.InventoryStatus
import com.piashcse.constants.KycStatus
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.PurchaseOrderStatus
import com.piashcse.constants.ShopStatus
import com.piashcse.constants.SubscriptionStatus
import com.piashcse.constants.UserType
import com.piashcse.database.entities.B2bQuoteDAO
import com.piashcse.database.entities.InventoryDAO
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.ProductCategoryDAO
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.ShopCategoryDAO
import com.piashcse.database.entities.ShopDAO
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.WarehouseDAO
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.feature.b2b.B2bAccountRequest
import com.piashcse.feature.b2b.B2bAccountUpdateRequest
import com.piashcse.feature.b2b.B2bService
import com.piashcse.feature.b2b.QuoteItemRequest
import com.piashcse.feature.b2b.QuotePricedItem
import com.piashcse.feature.b2b.QuoteRequest
import com.piashcse.feature.b2b.QuoteRespondRequest
import com.piashcse.feature.loyalty.LoyaltyService
import com.piashcse.feature.payment.ManualPaymentGateway
import com.piashcse.feature.subscription.SubscribeRequest
import com.piashcse.feature.subscription.SubscriptionBillingService
import com.piashcse.feature.subscription.SubscriptionPlanRequest
import com.piashcse.feature.subscription.SubscriptionService
import com.piashcse.service.DigitalDeliveryService
import com.piashcse.utils.validator.ValidationException
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** B2B accounts, quotes, purchase orders and credit terms against PostgreSQL. */
class B2bIntegrationTest {
    @Test
    fun `quotes convert to purchase orders within the credit limit`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            runB2bFlow(jdbcUrl, user, password)
        }
    }

    private fun runB2bFlow(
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
        lateinit var buyerId: String
        lateinit var sellerUserId: String
        lateinit var productA: String
        lateinit var productB: String

        transaction {
            val buyer =
                UserDAO.new {
                    email = "b2b-buyer-$suffix@example.com"
                    userType = UserType.CUSTOMER
                    password = "hashed"
                    isVerified = true
                }
            val sellerUser =
                UserDAO.new {
                    email = "b2b-seller-$suffix@example.com"
                    userType = UserType.SELLER
                    password = "hashed"
                    isVerified = true
                }
            buyerId = buyer.id.value
            sellerUserId = sellerUser.id.value
            val shopCategory = ShopCategoryDAO.new { name = "B2B $suffix" }
            val shop =
                ShopDAO.new {
                    userId = sellerUser.id
                    categoryId = shopCategory.id
                    name = "B2B Shop $suffix"
                    status = ShopStatus.APPROVED
                }
            SellerDAO.new {
                userId = sellerUser.id
                shopId = shop.id
                status = ShopStatus.APPROVED
                kycStatus = KycStatus.NOT_SUBMITTED
            }
            val warehouse =
                WarehouseDAO.new {
                    this.shopId = shop.id
                    name = "B2B Warehouse $suffix"
                    code = "B2B-$suffix"
                }
            val category = ProductCategoryDAO.new { name = "B2B Cat $suffix" }
            val productARow =
                ProductDAO.new {
                    userId = sellerUser.id
                    shopId = shop.id
                    categoryId = category.id
                    name = "Wholesale A $suffix"
                    description = "Wholesale product A"
                    sku = "B2B-A-$suffix"
                    price = BigDecimal("50.00")
                }
            productA = productARow.id.value
            val productBRow =
                ProductDAO.new {
                    userId = sellerUser.id
                    shopId = shop.id
                    categoryId = category.id
                    name = "Wholesale B $suffix"
                    description = "Wholesale product B"
                    sku = "B2B-B-$suffix"
                    price = BigDecimal("50.00")
                }
            productB = productBRow.id.value
            listOf(productARow, productBRow).forEach { product ->
                InventoryDAO.new {
                    productId = product.id
                    this.shopId = shop.id
                    this.warehouseId = warehouse.id
                    stockQuantity = 100
                    status = InventoryStatus.IN_STOCK
                }
            }
        }

        val b2b = B2bService(LoyaltyService(), DigitalDeliveryService())
        val applied =
            kotlinx.coroutines.runBlocking {
                b2b.apply(buyerId, B2bAccountRequest("Acme Wholesale $suffix", "TAX-$suffix"))
            }
        assertEquals(B2bAccountStatus.PENDING, applied.status)
        val approved =
            kotlinx.coroutines.runBlocking {
                b2b.updateAccount(
                    buyerId,
                    sellerUserId,
                    B2bAccountUpdateRequest(
                        status = B2bAccountStatus.APPROVED,
                        creditLimit = BigDecimal("500.00"),
                        paymentTermsDays = 30,
                    ),
                )
            }
        assertEquals(B2bAccountStatus.APPROVED, approved.status)

        val quote =
            kotlinx.coroutines.runBlocking {
                b2b.createQuote(
                    buyerId,
                    QuoteRequest(
                        items = listOf(QuoteItemRequest(productA, 2), QuoteItemRequest(productB, 3)),
                        notes = "Please quote wholesale pricing",
                    ),
                )
            }
        assertEquals(B2bQuoteStatus.REQUESTED, quote.status)
        assertEquals("250.00", quote.total)

        val sent =
            kotlinx.coroutines.runBlocking {
                b2b.respond(
                    sellerUserId,
                    quote.id,
                    QuoteRespondRequest(
                        status = B2bQuoteStatus.SENT,
                        items =
                            listOf(
                                QuotePricedItem(productA, 2, BigDecimal("45.00")),
                                QuotePricedItem(productB, 3, BigDecimal("40.00")),
                            ),
                    ),
                )
            }
        assertEquals(B2bQuoteStatus.SENT, sent.status)
        assertEquals("210.00", sent.total)

        val po = kotlinx.coroutines.runBlocking { b2b.accept(buyerId, quote.id) }
        assertEquals(PurchaseOrderStatus.OPEN, po.status)
        assertEquals("210.00", po.total)
        assertEquals(30, po.netTermsDays)
        assertTrue(po.dueDate != null)

        // A second quote that would exceed the remaining credit must be rejected.
        val bigQuote =
            kotlinx.coroutines.runBlocking {
                b2b.createQuote(buyerId, QuoteRequest(items = listOf(QuoteItemRequest(productA, 10))))
            }
        val bigSent =
            kotlinx.coroutines.runBlocking {
                b2b.respond(
                    sellerUserId,
                    bigQuote.id,
                    QuoteRespondRequest(status = B2bQuoteStatus.SENT),
                )
            }
        assertEquals("500.00", bigSent.total)
        assertFailsWith<ValidationException> {
            kotlinx.coroutines.runBlocking { b2b.accept(buyerId, bigQuote.id) }
        }

        val fulfilled = kotlinx.coroutines.runBlocking { b2b.fulfill(sellerUserId, po.id) }
        assertEquals(PurchaseOrderStatus.FULFILLED, fulfilled.status)
        assertTrue(fulfilled.orderId != null)
        transaction {
            val order = OrderDAO.findById(fulfilled.orderId!!)!!
            assertEquals(buyerId, order.userId.value)
            assertEquals("210.00", order.total.toPlainString())
            assertEquals(PaymentStatus.PENDING, order.paymentStatus)
        }
        assertEquals(
            1,
            kotlinx.coroutines
                .runBlocking { b2b.myPurchaseOrders(buyerId, 10, 0) }
                .data.size,
        )

        val invoice =
            kotlinx.coroutines
                .runBlocking { b2b.myInvoices(buyerId, 10, 0) }
                .data
                .first { it.purchaseOrderId == po.id }
        assertEquals(B2bInvoiceStatus.PENDING, invoice.status)
        assertEquals("210.00", invoice.amount)
        assertEquals(fulfilled.orderId, invoice.orderId)

        val dunning = kotlinx.coroutines.runBlocking { b2b.runDunning(currentUtc().plusDays(31)) }
        assertTrue(dunning.reminded >= 1)
        assertEquals(
            B2bInvoiceStatus.OVERDUE,
            kotlinx.coroutines
                .runBlocking { b2b.myInvoices(buyerId, 10, 0) }
                .data
                .first { it.id == invoice.id }
                .status,
        )
        val paid = kotlinx.coroutines.runBlocking { b2b.markInvoicePaid(invoice.id, "wire-123") }
        assertEquals(B2bInvoiceStatus.PAID, paid.status)
        transaction {
            assertEquals(PaymentStatus.COMPLETED, OrderDAO.findById(fulfilled.orderId!!)!!.paymentStatus)
        }
        assertEquals(
            1,
            kotlinx.coroutines
                .runBlocking { b2b.sellerPurchaseOrders(sellerUserId, null, 10, 0) }
                .data.size,
        )
        assertEquals(
            1,
            kotlinx.coroutines
                .runBlocking { b2b.adminAccounts(null, 10, 0) }
                .data
                .count { it.userId == buyerId },
        )

        // Expired quote accept persists EXPIRED in a committed transaction before failing.
        val expiringQuote =
            kotlinx.coroutines.runBlocking {
                b2b.createQuote(
                    buyerId,
                    QuoteRequest(items = listOf(QuoteItemRequest(productB, 1)), validDays = 1),
                )
            }
        kotlinx.coroutines.runBlocking {
            b2b.respond(
                sellerUserId,
                expiringQuote.id,
                QuoteRespondRequest(status = B2bQuoteStatus.SENT, taxRate = BigDecimal("0.10")),
            )
        }
        transaction {
            B2bQuoteDAO.findById(expiringQuote.id)!!.validUntil = currentUtc().minusDays(1)
        }
        assertFailsWith<ValidationException> {
            kotlinx.coroutines.runBlocking { b2b.accept(buyerId, expiringQuote.id) }
        }
        transaction {
            assertEquals(B2bQuoteStatus.EXPIRED, B2bQuoteDAO.findById(expiringQuote.id)!!.status)
        }

        // Expiry sweep transitions overdue SENT quotes.
        val sweepQuote =
            kotlinx.coroutines.runBlocking {
                b2b.createQuote(buyerId, QuoteRequest(items = listOf(QuoteItemRequest(productA, 1))))
            }
        kotlinx.coroutines.runBlocking {
            b2b.respond(sellerUserId, sweepQuote.id, QuoteRespondRequest(status = B2bQuoteStatus.SENT))
        }
        transaction {
            B2bQuoteDAO.findById(sweepQuote.id)!!.validUntil = currentUtc().minusDays(1)
        }
        assertTrue(kotlinx.coroutines.runBlocking { b2b.expireQuotes() } >= 1)
        transaction {
            assertEquals(B2bQuoteStatus.EXPIRED, B2bQuoteDAO.findById(sweepQuote.id)!!.status)
        }

        // Subscription regression flows: pending expiry, manual grace, trial billing.
        val plans =
            SubscriptionService(
                DigitalDeliveryService(),
                SubscriptionBillingService(DigitalDeliveryService(), ManualPaymentGateway()),
            )
        val expiringPlan =
            kotlinx.coroutines.runBlocking {
                plans.createPlan(
                    SubscriptionPlanRequest(
                        name = "Abandoned Monthly $suffix",
                        description = "Pending expiry",
                        productId = productB,
                        interval = BillingInterval.MONTH,
                        price = BigDecimal("1.99"),
                    ),
                )
            }
        val abandoned =
            kotlinx.coroutines.runBlocking {
                plans.subscribe(buyerId, SubscribeRequest(expiringPlan.id, paymentReference = "pay_abandoned"))
            }
        assertEquals(SubscriptionStatus.PENDING, abandoned.status)
        val expiryRun = kotlinx.coroutines.runBlocking { plans.runBilling(currentUtc().plusHours(25)) }
        assertTrue(expiryRun.pendingExpired >= 1)
        assertEquals(
            SubscriptionStatus.CANCELED,
            kotlinx.coroutines
                .runBlocking { plans.mySubscriptions(buyerId) }
                .first { it.id == abandoned.id }
                .status,
        )
        val resubscribed =
            kotlinx.coroutines.runBlocking {
                plans.subscribe(buyerId, SubscribeRequest(expiringPlan.id, paymentReference = "pay_again"))
            }
        assertEquals(SubscriptionStatus.PENDING, resubscribed.status)

        val manualPlan =
            kotlinx.coroutines.runBlocking {
                plans.createPlan(
                    SubscriptionPlanRequest(
                        name = "Manual Grace $suffix",
                        description = "Manual renewal grace",
                        productId = productB,
                        interval = BillingInterval.MONTH,
                        price = BigDecimal("3.99"),
                    ),
                )
            }
        val manualSubscription =
            kotlinx.coroutines.runBlocking {
                plans.subscribe(buyerId, SubscribeRequest(manualPlan.id, paymentReference = "pay_manual"))
            }
        kotlinx.coroutines.runBlocking { plans.activate(manualSubscription.id, "pay_manual") }
        val dueAt = currentUtc().plusDays(40)
        val graceRun = kotlinx.coroutines.runBlocking { plans.runBilling(dueAt) }
        assertTrue(graceRun.invoicesCreated >= 1)
        val pastDue =
            kotlinx.coroutines
                .runBlocking { plans.mySubscriptions(buyerId) }
                .first { it.id == manualSubscription.id }
        assertEquals(SubscriptionStatus.PAST_DUE, pastDue.status)
        assertTrue(pastDue.graceUntil != null)
        val expiredRun = kotlinx.coroutines.runBlocking { plans.runBilling(dueAt.plusDays(4)) }
        assertTrue(expiredRun.expired >= 1)
        assertEquals(
            SubscriptionStatus.EXPIRED,
            kotlinx.coroutines
                .runBlocking { plans.mySubscriptions(buyerId) }
                .first { it.id == manualSubscription.id }
                .status,
        )

        val trialPlan =
            kotlinx.coroutines.runBlocking {
                plans.createPlan(
                    SubscriptionPlanRequest(
                        name = "Trial Monthly $suffix",
                        description = "Trial billing",
                        productId = productB,
                        interval = BillingInterval.MONTH,
                        price = BigDecimal("5.99"),
                        trialDays = 7,
                    ),
                )
            }
        val trialSubscription =
            kotlinx.coroutines.runBlocking {
                plans.subscribe(buyerId, SubscribeRequest(trialPlan.id, paymentReference = "pay_trial"))
            }
        val trialInvoice =
            kotlinx.coroutines.runBlocking { plans.invoicesForUser(buyerId, trialSubscription.id) }.single()
        val formatter = java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val trialStart = java.time.LocalDateTime.parse(trialInvoice.periodStart, formatter)
        val subStart = java.time.LocalDateTime.parse(trialSubscription.startedAt, formatter)
        assertEquals(
            7L,
            java.time.Duration
                .between(subStart, trialStart)
                .toDays(),
        )
    }
}
