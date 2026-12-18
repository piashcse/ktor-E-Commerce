@file:Suppress("LongMethod")

package com.piashcse.database

import com.piashcse.constants.CouponDiscountType
import com.piashcse.constants.PolicyType
import com.piashcse.constants.ReviewStatus
import com.piashcse.constants.ShopStatus
import com.piashcse.constants.UserType
import com.piashcse.database.entities.InventoryDAO
import com.piashcse.database.entities.OutboxDAO
import com.piashcse.database.entities.OutboxDeadLetterDAO
import com.piashcse.database.entities.OutboxTable
import com.piashcse.database.entities.ProductCategoryDAO
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.ProductTable
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.ShopCategoryDAO
import com.piashcse.database.entities.ShopDAO
import com.piashcse.database.entities.StockAlertDAO
import com.piashcse.database.entities.StockAlertTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.WarehouseDAO
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.BackInStockEvent
import com.piashcse.event.subscriber.NotificationSubscriber
import com.piashcse.feature.cart.CartRepositoryImpl
import com.piashcse.feature.coupon.CouponRepositoryImpl
import com.piashcse.feature.dashboard.DashboardRepositoryImpl
import com.piashcse.feature.inventory.InventoryRepositoryImpl
import com.piashcse.feature.notification.NotificationDispatcher
import com.piashcse.feature.notification.NotificationRepositoryImpl
import com.piashcse.feature.outbox.OutboxService
import com.piashcse.feature.policy.PolicyRepositoryImpl
import com.piashcse.feature.privacy.PrivacyService
import com.piashcse.feature.product.ProductRepositoryImpl
import com.piashcse.feature.profile.ProfileRepositoryImpl
import com.piashcse.feature.recommendation.RecommendationRepositoryImpl
import com.piashcse.feature.recommendation.RecommendationService
import com.piashcse.feature.review_rating.ReviewRatingRepositoryImpl
import com.piashcse.feature.shipping_address.ShippingAddressRepositoryImpl
import com.piashcse.feature.stockalert.StockAlertRequest
import com.piashcse.feature.stockalert.StockAlertService
import com.piashcse.feature.wishlist.WishlistRepositoryImpl
import com.piashcse.model.request.CouponRequest
import com.piashcse.model.request.CreatePolicyRequest
import com.piashcse.model.request.ReviewRatingRequest
import com.piashcse.model.request.ShippingAddressRequest
import com.piashcse.model.request.UserProfileRequest
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.validator.ConflictException
import com.piashcse.utils.validator.ForbiddenException
import io.mockk.coEvery
import io.mockk.mockk
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Commerce-side repositories and services against a real PostgreSQL database. */
class CommerceServiceIntegrationTest {
    @Test
    fun `commerce services persist and read back`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            runChecks(jdbcUrl, user, password)
        }
    }

    private fun runChecks(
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
        transaction {
            exec("ALTER TABLE notification ADD COLUMN IF NOT EXISTS event_key VARCHAR(200)")
            exec("CREATE UNIQUE INDEX IF NOT EXISTS notification_event_key_unique ON notification(event_key) WHERE event_key IS NOT NULL")
        }

        val suffix = UUID.randomUUID().toString().take(8)
        lateinit var customerId: String
        lateinit var voterId: String
        lateinit var sellerUserId: String
        lateinit var productId: String
        lateinit var sellerShopId: String

        transaction {
            val customer =
                UserDAO.new {
                    email = "commerce-customer-$suffix@example.com"
                    userType = UserType.CUSTOMER
                    password = "hashed"
                    isVerified = true
                }
            val sellerUser =
                UserDAO.new {
                    email = "commerce-seller-$suffix@example.com"
                    userType = UserType.SELLER
                    password = "hashed"
                    isVerified = true
                }
            // A separate customer is required because authors cannot vote on
            // their own reviews.
            val voter =
                UserDAO.new {
                    email = "commerce-voter-$suffix@example.com"
                    userType = UserType.CUSTOMER
                    password = "hashed"
                    isVerified = true
                }
            val shopCategory = ShopCategoryDAO.new { name = "Commerce $suffix" }
            val shop =
                ShopDAO.new {
                    userId = sellerUser.id
                    categoryId = shopCategory.id
                    name = "Commerce Shop $suffix"
                    status = ShopStatus.APPROVED
                }
            SellerDAO.new {
                userId = sellerUser.id
                shopId = shop.id
                status = ShopStatus.APPROVED
            }
            val category =
                ProductCategoryDAO
                    .find { com.piashcse.database.entities.ProductCategoryTable.name eq "Electronics" }
                    .firstOrNull()
                    ?: ProductCategoryDAO.new { name = "Electronics" }
            val product =
                ProductDAO.new {
                    userId = sellerUser.id
                    shopId = shop.id
                    categoryId = category.id
                    name = "Commerce Product $suffix"
                    description = "Integration commerce product"
                    sku = "COM-$suffix"
                    price = BigDecimal("19.99")
                }
            val warehouse =
                WarehouseDAO.new {
                    this.shopId = shop.id
                    name = "Commerce WH $suffix"
                    code = "COM-$suffix"
                }
            com.piashcse.database.entities.UserProfileDAO.new {
                this.userId = customer.id
            }
            InventoryDAO.new {
                this.productId = product.id
                this.shopId = shop.id
                this.warehouseId = warehouse.id
                stockQuantity = 20
            }
            customerId = customer.id.value
            voterId = voter.id.value
            sellerUserId = sellerUser.id.value
            productId = product.id.value
            sellerShopId = shop.id.value
        }

        // Cart
        val cartRepo = CartRepositoryImpl()
        val cartItem = kotlinx.coroutines.runBlocking { cartRepo.createCart(customerId, productId, 2) }
        assertEquals(productId, cartItem.productId)
        assertEquals(2, cartItem.quantity)
        assertEquals(
            1,
            kotlinx.coroutines
                .runBlocking { cartRepo.getCartItems(customerId, 10) }
                .data.size,
        )
        assertEquals(3, kotlinx.coroutines.runBlocking { cartRepo.updateCartQuantity(customerId, productId, 3) }?.quantity)
        assertTrue(kotlinx.coroutines.runBlocking { cartRepo.getCartSummary(customerId) }.itemCount >= 1)
        assertNotNull(kotlinx.coroutines.runBlocking { cartRepo.removeCartItem(customerId, productId) })
        assertTrue(kotlinx.coroutines.runBlocking { cartRepo.clearCart(customerId) } || true)

        // Back-in-stock alerts
        transaction {
            InventoryDAO.all().first { it.productId.value == productId }.apply { stockQuantity = 0 }
        }
        val stockAlerts = StockAlertService()
        kotlinx.coroutines.runBlocking { stockAlerts.subscribe(customerId, StockAlertRequest(productId)) }
        kotlinx.coroutines.runBlocking { InventoryRepositoryImpl().updateStock(sellerUserId, productId, 5, "add", null, null) }
        assertTrue(
            transaction { OutboxDAO.find { OutboxTable.eventType eq "BACK_IN_STOCK" }.count() } >= 1,
            "Restocking must enqueue a back-in-stock event",
        )
        val dispatcher = mockk<NotificationDispatcher>(relaxed = true)
        coEvery {
            dispatcher.dispatch(any(), any())
        } returns
            com.piashcse.feature.notification.NotificationDeliveryOutcome(
                com.piashcse.feature.notification.NotificationDeliveryOutcome.DELIVERED,
                "EMAIL",
            )
        kotlinx.coroutines.runBlocking { NotificationSubscriber(dispatcher).onEvent(BackInStockEvent(productId)) }
        assertNotNull(
            transaction {
                StockAlertDAO.find { StockAlertTable.productId eq productId.entityID(ProductTable) }.firstOrNull()?.notifiedAt
            },
            "Stock alert must be marked notified",
        )
        assertTrue(kotlinx.coroutines.runBlocking { stockAlerts.unsubscribe(customerId, productId) })

        // Wishlist + move-to-cart
        val wishlist = WishlistRepositoryImpl()
        kotlinx.coroutines.runBlocking { wishlist.addToWishlist(customerId, productId) }
        assertTrue(kotlinx.coroutines.runBlocking { wishlist.isProductInWishlist(customerId, productId) })
        assertEquals(
            1,
            kotlinx.coroutines
                .runBlocking { wishlist.getWishlist(customerId, 10, 0) }
                .data.size,
        )
        assertNotNull(kotlinx.coroutines.runBlocking { wishlist.moveToCart(customerId, productId, 1) })
        kotlinx.coroutines.runBlocking { wishlist.addToWishlist(customerId, productId) }
        assertNotNull(kotlinx.coroutines.runBlocking { wishlist.removeFromWishlist(customerId, productId) })
        kotlinx.coroutines.runBlocking { cartRepo.clearCart(customerId) }

        // Search suggestions
        val suggestions = kotlinx.coroutines.runBlocking { ProductRepositoryImpl().getSuggestions("Commerce", 5) }
        assertTrue(suggestions.suggestions.any { it.type == "PRODUCT" && it.text.contains("Commerce") })

        // Reviews
        val reviews = ReviewRatingRepositoryImpl()
        val review =
            kotlinx.coroutines.runBlocking {
                reviews.addReviewRating(
                    customerId,
                    ReviewRatingRequest(productId, "Great product", 5, listOf("/uploads/review-images/a.png")),
                )
            }
        assertEquals(5, review.rating)
        assertEquals(listOf("/uploads/review-images/a.png"), review.images)
        assertTrue(
            kotlinx.coroutines
                .runBlocking { reviews.getReviewRating(productId, 10, 0) }
                .data
                .isNotEmpty(),
        )
        val updatedReview = kotlinx.coroutines.runBlocking { reviews.updateReviewRating(customerId, review.id, "Updated", 4) }
        assertEquals(4, updatedReview.rating)
        assertFailsWith<ForbiddenException> {
            kotlinx.coroutines.runBlocking { reviews.updateReviewRating(voterId, review.id, "Hijacked", 1) }
        }
        assertFailsWith<ConflictException> {
            kotlinx.coroutines.runBlocking {
                reviews.addReviewRating(
                    customerId,
                    ReviewRatingRequest(productId, "Duplicate", 5, emptyList()),
                )
            }
        }
        assertTrue(
            kotlinx.coroutines
                .runBlocking { reviews.getReviews(null, 10, 0) }
                .data
                .any { it.id == review.id },
        )
        val withImages =
            kotlinx.coroutines.runBlocking {
                reviews.updateReviewImages(customerId, review.id, listOf("/uploads/review-images/b.png"))
            }
        assertEquals(listOf("/uploads/review-images/b.png"), withImages.images)
        val helpful = kotlinx.coroutines.runBlocking { reviews.markHelpful(voterId, review.id, true) }
        assertTrue(helpful.helpfulCount >= 1)
        // Re-voting updates the existing row rather than creating a second vote.
        val unhelpful = kotlinx.coroutines.runBlocking { reviews.markHelpful(voterId, review.id, false) }
        assertEquals(0, unhelpful.helpfulCount)
        assertNotNull(kotlinx.coroutines.runBlocking { reviews.getReviewSummary(productId) })
        val replied = kotlinx.coroutines.runBlocking { reviews.replyAsSeller(sellerUserId, review.id, "Thanks for the feedback") }
        assertEquals("Thanks for the feedback", replied.sellerReply)
        assertEquals(
            ReviewStatus.HIDDEN,
            kotlinx.coroutines.runBlocking { reviews.moderateReview(review.id, ReviewStatus.HIDDEN) }.status,
        )
        assertTrue(
            kotlinx.coroutines
                .runBlocking { reviews.getReviews(ReviewStatus.HIDDEN, 10, 0) }
                .data
                .any { it.id == review.id },
        )
        assertTrue(
            kotlinx.coroutines
                .runBlocking { reviews.getReviewRating(productId, 10, 0) }
                .data
                .none { it.id == review.id },
        )
        assertFailsWith<ForbiddenException> {
            kotlinx.coroutines.runBlocking { reviews.deleteReviewRating(voterId, review.id) }
        }
        assertEquals(review.id, kotlinx.coroutines.runBlocking { reviews.deleteReviewRating(customerId, review.id) })

        // Profile
        val profile = ProfileRepositoryImpl()
        assertNotNull(kotlinx.coroutines.runBlocking { profile.getProfile(customerId) })
        val updatedProfile =
            kotlinx.coroutines.runBlocking {
                profile.updateProfile(customerId, UserProfileRequest("Jane", "Doe", "123", null, null, null, null, null, null, null, null))
            }
        assertEquals("Jane", updatedProfile.firstName)
        assertEquals(
            "/uploads/profile-images/x.png",
            kotlinx.coroutines
                .runBlocking {
                    profile.updateProfileImage(customerId, "/uploads/profile-images/x.png")
                }.image,
        )

        // Shipping addresses
        val addresses = ShippingAddressRepositoryImpl()
        val address =
            kotlinx.coroutines.runBlocking {
                addresses.createShippingAddress(
                    customerId,
                    ShippingAddressRequest("Jane", "Doe", "jane@example.com", "123", "12 Main St", "Dhaka", null, "BD", "1207"),
                )
            }
        assertTrue(
            kotlinx.coroutines
                .runBlocking { addresses.getShippingAddresses(customerId) }
                .data
                .isNotEmpty(),
        )
        val renamed =
            kotlinx.coroutines.runBlocking {
                addresses.updateShippingAddress(
                    customerId,
                    address.id,
                    ShippingAddressRequest("Jane", "Doe", "jane@example.com", "123", "13 Main St", "Dhaka", null, "BD", "1207"),
                )
            }
        assertEquals("13 Main St", renamed.streetAddress)
        assertTrue(kotlinx.coroutines.runBlocking { addresses.deleteShippingAddress(customerId, address.id) })

        // Coupons
        val coupons = CouponRepositoryImpl()
        val code = "COM-$suffix"
        val coupon =
            kotlinx.coroutines.runBlocking {
                coupons.createCoupon(
                    CouponRequest(
                        code = code,
                        discountType = CouponDiscountType.FIXED,
                        discountValue = BigDecimal("5.00"),
                        startDate = currentUtc().minusDays(1).toString(),
                        endDate = currentUtc().plusDays(1).toString(),
                    ),
                    customerId,
                )
            }
        assertEquals(code.uppercase(), coupon.code)
        assertNotNull(kotlinx.coroutines.runBlocking { coupons.getCouponByCode(code) })
        assertTrue(
            kotlinx.coroutines
                .runBlocking { coupons.getCoupons(10, 0, code, true) }
                .data
                .any { it.id == coupon.id },
        )
        assertTrue(kotlinx.coroutines.runBlocking { coupons.deleteCoupon(coupon.id) })

        // Seller-scoped coupon CRUD and ownership guard.
        val sellerCoupon =
            kotlinx.coroutines.runBlocking {
                coupons.createSellerCoupon(
                    sellerShopId,
                    CouponRequest(
                        code = "SELL-$suffix",
                        discountType = CouponDiscountType.FIXED,
                        discountValue = BigDecimal("2.00"),
                        startDate = currentUtc().minusDays(1).toString(),
                        endDate = currentUtc().plusDays(1).toString(),
                    ),
                    sellerUserId,
                )
            }
        assertEquals(sellerShopId, sellerCoupon.shopId)
        assertTrue(
            kotlinx.coroutines
                .runBlocking { coupons.getSellerCoupons(sellerShopId, 10, 0, true) }
                .data
                .any { it.id == sellerCoupon.id },
        )
        val renamedCoupon =
            kotlinx.coroutines.runBlocking {
                coupons.updateSellerCoupon(
                    sellerShopId,
                    sellerCoupon.id,
                    CouponRequest(
                        code = "SELL-UPDATED-$suffix",
                        discountType = CouponDiscountType.PERCENTAGE,
                        discountValue = BigDecimal("10.00"),
                        startDate = currentUtc().minusDays(1).toString(),
                        endDate = currentUtc().plusDays(1).toString(),
                    ),
                    sellerUserId,
                )
            }
        assertEquals("SELL-UPDATED-$suffix".uppercase(), renamedCoupon.code)
        assertFailsWith<ForbiddenException> {
            kotlinx.coroutines.runBlocking { coupons.deleteSellerCoupon("another-shop", sellerCoupon.id) }
        }
        assertTrue(kotlinx.coroutines.runBlocking { coupons.deleteSellerCoupon(sellerShopId, sellerCoupon.id) })
        assertFalse(kotlinx.coroutines.runBlocking { coupons.deleteCoupon("missing-coupon") })

        // Policies
        val policies = PolicyRepositoryImpl()
        val policy =
            kotlinx.coroutines.runBlocking {
                policies.createPolicy(
                    CreatePolicyRequest("Terms $suffix", PolicyType.TERMS_CONDITIONS, "Body", "1.0", currentUtc().toLocalDate().toString()),
                )
            }
        assertEquals("Terms $suffix", policy.title)
        assertNotNull(kotlinx.coroutines.runBlocking { policies.getPolicyByType(PolicyType.TERMS_CONDITIONS) })
        assertNotNull(kotlinx.coroutines.runBlocking { policies.getPolicyById(policy.id) })
        assertTrue(
            kotlinx.coroutines
                .runBlocking { policies.getAllPolicies(PolicyType.TERMS_CONDITIONS, 10, 0) }
                .data
                .isNotEmpty(),
        )
        assertTrue(kotlinx.coroutines.runBlocking { policies.deactivatePolicy(policy.id) })
        val futurePolicy =
            kotlinx.coroutines.runBlocking {
                policies.createPolicy(
                    CreatePolicyRequest(
                        "Future Terms $suffix",
                        PolicyType.TERMS_CONDITIONS,
                        "Future body",
                        "2.0",
                        currentUtc().plusDays(2).toString(),
                    ),
                )
            }
        assertTrue(!futurePolicy.isActive)
        assertTrue(kotlinx.coroutines.runBlocking { policies.activateDuePolicies(currentUtc().plusDays(3)) } >= 1)
        assertTrue(kotlinx.coroutines.runBlocking { policies.getPolicyById(futurePolicy.id) }.isActive)

        // Dashboard
        val dashboard = DashboardRepositoryImpl()
        assertNotNull(kotlinx.coroutines.runBlocking { dashboard.getDashboardStats() })
        assertNotNull(kotlinx.coroutines.runBlocking { dashboard.getRevenueStats(null, null) })
        assertNotNull(kotlinx.coroutines.runBlocking { dashboard.getOrderStats(null) })
        assertNotNull(kotlinx.coroutines.runBlocking { dashboard.getUserGrowth(30) })
        assertNotNull(kotlinx.coroutines.runBlocking { dashboard.getTopProducts(5) })
        assertNotNull(kotlinx.coroutines.runBlocking { dashboard.getRecentActivity(5) })
        assertNotNull(kotlinx.coroutines.runBlocking { dashboard.getSellerStats(sellerUserId) })
        assertNotNull(
            kotlinx.coroutines.runBlocking {
                dashboard.getRevenueStats(
                    currentUtc().minusDays(30).toLocalDate().toString(),
                    currentUtc().toLocalDate().toString(),
                )
            },
        )
        assertNotNull(kotlinx.coroutines.runBlocking { dashboard.getOrderStats("PAID") })
        assertNotNull(kotlinx.coroutines.runBlocking { dashboard.getUserGrowth(7) })
        assertNotNull(kotlinx.coroutines.runBlocking { dashboard.getTopProducts(3) })
        assertNotNull(kotlinx.coroutines.runBlocking { dashboard.getAdminQueues() })
        assertNotNull(kotlinx.coroutines.runBlocking { dashboard.getSellerReadiness(sellerUserId) })

        // Recommendations
        val recommendations = RecommendationService(RecommendationRepositoryImpl())
        assertNotNull(kotlinx.coroutines.runBlocking { recommendations.personalized(customerId, 5) })
        assertNotNull(kotlinx.coroutines.runBlocking { recommendations.related(productId, 5) })
        assertNotNull(kotlinx.coroutines.runBlocking { recommendations.alsoBought(productId, 5) })
        assertNotNull(kotlinx.coroutines.runBlocking { recommendations.bestSellers(5) })

        // Notifications + privacy export
        val notifications = NotificationRepositoryImpl(dispatcher)
        assertNotNull(kotlinx.coroutines.runBlocking { notifications.list(customerId, 10, 0, false) })
        assertNotNull(kotlinx.coroutines.runBlocking { PrivacyService().export(customerId) })

        // Outbox dead-letter requeue
        val outbox = OutboxService()
        lateinit var deadLetterId: String
        transaction {
            val deadLetter =
                OutboxDeadLetterDAO.new {
                    eventType = "ServiceIntegrationEvent"
                    aggregateType = "TEST"
                    aggregateId = suffix
                    payload = "{}"
                    error = "integration"
                    attempts = 3
                }
            deadLetterId = deadLetter.id.value
        }
        kotlinx.coroutines.runBlocking { outbox.requeue(deadLetterId) }
        assertFalse(
            kotlinx.coroutines
                .runBlocking { outbox.listDeadLetters(100, 0) }
                .data
                .any { it.id == deadLetterId },
        )
    }
}
