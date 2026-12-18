package com.piashcse.database

import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.UserType
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.UserDAO
import com.piashcse.feature.loyalty.AdminCreditRequest
import com.piashcse.feature.loyalty.GiftCardIssueRequest
import com.piashcse.feature.loyalty.LoyaltyService
import com.piashcse.utils.validator.FieldValidationException
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Loyalty points, referrals, store credit and gift cards against PostgreSQL. */
class LoyaltyIntegrationTest {
    @Test
    fun `points referrals credit and gift cards persist`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            runLoyaltyFlow(jdbcUrl, user, password)
        }
    }

    private fun runLoyaltyFlow(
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
        lateinit var referrerId: String
        lateinit var refereeId: String
        lateinit var orderId: String

        transaction {
            val referrer =
                UserDAO.new {
                    email = "loyalty-referrer-$suffix@example.com"
                    userType = UserType.CUSTOMER
                    password = "hashed"
                    isVerified = true
                }
            val referee =
                UserDAO.new {
                    email = "loyalty-referee-$suffix@example.com"
                    userType = UserType.CUSTOMER
                    password = "hashed"
                    isVerified = true
                }
            referrerId = referrer.id.value
            refereeId = referee.id.value
            val order =
                OrderDAO.new {
                    userId = referee.id
                    orderNumber = "LOYALTY-$suffix"
                    subTotal = BigDecimal("100.00")
                    total = BigDecimal("100.00")
                    paymentStatus = PaymentStatus.PENDING
                }
            orderId = order.id.value
        }

        val loyalty = LoyaltyService()
        val referrerWallet = kotlinx.coroutines.runBlocking { loyalty.wallet(referrerId) }
        assertEquals("0.00", referrerWallet.creditBalance)
        val refereeWallet = kotlinx.coroutines.runBlocking { loyalty.wallet(refereeId) }
        assertTrue(refereeWallet.referralCode.isNotBlank())

        val referral =
            kotlinx.coroutines.runBlocking {
                loyalty.claimReferral(refereeId, referrerWallet.referralCode)
            }
        assertEquals("PENDING", referral.status.name)

        transaction { loyalty.earnForPaidOrderTx(refereeId, orderId, BigDecimal("100.00")) }
        // Paid-order points are idempotent.
        transaction { loyalty.earnForPaidOrderTx(refereeId, orderId, BigDecimal("100.00")) }

        val refereeAfter = kotlinx.coroutines.runBlocking { loyalty.wallet(refereeId) }
        val referrerAfter = kotlinx.coroutines.runBlocking { loyalty.wallet(referrerId) }
        assertEquals(200, refereeAfter.pointsBalance)
        assertEquals(100, referrerAfter.pointsBalance)
        assertTrue(
            kotlinx.coroutines
                .runBlocking { loyalty.listReferrals(refereeId) }
                .any { it.id == referral.id && it.status.name == "COMPLETED" },
        )

        val pointsUsd = transaction { loyalty.redeemPointsTx(refereeId, 50, "checkout:$orderId") }
        assertEquals(0, pointsUsd.compareTo(BigDecimal("0.50")))
        assertEquals(150, kotlinx.coroutines.runBlocking { loyalty.wallet(refereeId) }.pointsBalance)

        kotlinx.coroutines.runBlocking {
            loyalty.adminCredit(referrerId, AdminCreditRequest(BigDecimal("25.00"), "Goodwill"))
        }
        val creditUsd = transaction { loyalty.redeemCreditTx(referrerId, BigDecimal("10.00"), "checkout:credit-$suffix") }
        assertEquals(0, creditUsd.compareTo(BigDecimal("10.00")))
        assertEquals("15.00", kotlinx.coroutines.runBlocking { loyalty.wallet(referrerId) }.creditBalance)

        kotlinx.coroutines.runBlocking {
            assertFailsWith<FieldValidationException> {
                loyalty.issueGiftCard(referrerId, GiftCardIssueRequest(BigDecimal("10.00"), code = "SHORT"))
            }
        }
        val gift =
            kotlinx.coroutines.runBlocking {
                loyalty.issueGiftCard(referrerId, GiftCardIssueRequest(BigDecimal("20.00")))
            }
        assertEquals(16, gift.code.length)
        val maskedLookup = kotlinx.coroutines.runBlocking { loyalty.giftCard(gift.code, refereeId) }
        assertTrue(maskedLookup.code.contains("****"))
        assertTrue(maskedLookup.code != gift.code)
        assertEquals("20.00", maskedLookup.balance)
        val giftUsd = transaction { loyalty.redeemGiftCardTx(gift.code, refereeId, orderId, BigDecimal("7.00")) }
        assertEquals(0, giftUsd.compareTo(BigDecimal("7.00")))
        // Replaying redemption for the same gift card/order is a no-op.
        val replayed = transaction { loyalty.redeemGiftCardTx(gift.code, refereeId, orderId, BigDecimal("7.00")) }
        assertEquals(0, replayed.compareTo(BigDecimal.ZERO))
        assertEquals("13.00", kotlinx.coroutines.runBlocking { loyalty.giftCard(gift.code, refereeId) }.balance)

        // Cancelling/refunding the order restores the gift-card balance.
        transaction { loyalty.reverseOrderTx(refereeId, orderId) }
        assertEquals("20.00", kotlinx.coroutines.runBlocking { loyalty.giftCard(gift.code, refereeId) }.balance)

        val ledger = kotlinx.coroutines.runBlocking { loyalty.ledger(refereeId, 20, 0) }
        assertTrue(ledger.data.any { it.type.name == "POINTS_EARN" })
        assertTrue(ledger.data.any { it.type.name == "POINTS_REDEEM" })
        assertTrue(ledger.data.any { it.type.name == "REFERRAL_BONUS" })
    }
}
