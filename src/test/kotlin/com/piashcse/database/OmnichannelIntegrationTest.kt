@file:Suppress("LongMethod")

package com.piashcse.database

import com.piashcse.constants.FulfillmentType
import com.piashcse.constants.InventoryStatus
import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentMethod
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.PickupStatus
import com.piashcse.constants.PosSessionStatus
import com.piashcse.constants.ProductStatus
import com.piashcse.constants.ShopStatus
import com.piashcse.constants.UserType
import com.piashcse.database.entities.InventoryDAO
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderItemDAO
import com.piashcse.database.entities.ProductCategoryDAO
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.ShopCategoryDAO
import com.piashcse.database.entities.ShopDAO
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.WarehouseDAO
import com.piashcse.feature.cart.CartRepositoryImpl
import com.piashcse.feature.loyalty.LoyaltyService
import com.piashcse.feature.omnichannel.OmnichannelService
import com.piashcse.feature.omnichannel.PosSaleItem
import com.piashcse.feature.omnichannel.PosSaleRequest
import com.piashcse.feature.omnichannel.PosSessionCloseRequest
import com.piashcse.feature.omnichannel.PosSessionOpenRequest
import com.piashcse.feature.order.OrderPlacementService
import com.piashcse.feature.order.OrderRepositoryImpl
import com.piashcse.feature.promotion.PromotionService
import com.piashcse.feature.tax.TaxService
import com.piashcse.model.request.CheckoutRequest
import com.piashcse.service.DigitalDeliveryService
import com.piashcse.service.FxService
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.validator.ConflictException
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

/** Store locator, BOPIS and POS flows against PostgreSQL. */
class OmnichannelIntegrationTest {
    @Test
    fun `pickup and POS sales work end to end`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            runOmnichannelFlow(jdbcUrl, user, password)
        }
    }

    private fun runOmnichannelFlow(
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
        lateinit var sellerUserId: String
        lateinit var customerId: String
        lateinit var shopId: String
        lateinit var warehouseId: String
        lateinit var productId: String
        lateinit var pickupOrderId: String

        transaction {
            val sellerUser =
                UserDAO.new {
                    email = "omni-seller-$suffix@example.com"
                    userType = UserType.SELLER
                    this.password = "hashed"
                    isVerified = true
                }
            val customer =
                UserDAO.new {
                    email = "omni-customer-$suffix@example.com"
                    userType = UserType.CUSTOMER
                    this.password = "hashed"
                    isVerified = true
                }
            sellerUserId = sellerUser.id.value
            customerId = customer.id.value
            val shopCategory = ShopCategoryDAO.new { name = "Omni $suffix" }
            val shop =
                ShopDAO.new {
                    userId = sellerUser.id
                    categoryId = shopCategory.id
                    name = "Omni Shop $suffix"
                    status = ShopStatus.APPROVED
                }
            shopId = shop.id.value
            SellerDAO.new {
                userId = sellerUser.id
                this.shopId = shop.id
                status = ShopStatus.APPROVED
            }
            val warehouse =
                WarehouseDAO.new {
                    this.shopId = shop.id
                    name = "Dhaka Store $suffix"
                    code = "DHAKA-$suffix"
                    address = "12 Main St"
                    city = "Dhaka"
                    country = "BD"
                    latitude = BigDecimal("23.810300")
                    longitude = BigDecimal("90.412500")
                    phone = "+8801700000000"
                    openingHours = "09:00-21:00"
                    supportsPickup = true
                    supportsPos = true
                }
            warehouseId = warehouse.id.value
            val category = ProductCategoryDAO.new { name = "Omni Cat $suffix" }
            val product =
                ProductDAO.new {
                    userId = sellerUser.id
                    this.shopId = shop.id
                    this.categoryId = category.id
                    name = "Omni Product $suffix"
                    description = "Omnichannel product"
                    sku = "OMNI-$suffix"
                    price = BigDecimal("10.00")
                    status = ProductStatus.ACTIVE
                }
            productId = product.id.value
            InventoryDAO.new {
                this.productId = product.id
                this.shopId = shop.id
                this.warehouseId = warehouse.id
                stockQuantity = 10
                status = InventoryStatus.IN_STOCK
            }
            val pickup =
                OrderDAO.new {
                    userId = customer.id
                    this.shopId = shop.id
                    orderNumber = "PICK-$suffix"
                    subTotal = BigDecimal("10.00")
                    total = BigDecimal("10.00")
                    status = OrderStatus.PAID
                    paymentStatus = PaymentStatus.COMPLETED
                    fulfillmentType = FulfillmentType.PICKUP
                    pickupWarehouseId = warehouse.id
                    pickupCode = "ABC123"
                    pickupStatus = PickupStatus.PENDING
                    shippingMethod = "PICKUP"
                }
            pickupOrderId = pickup.id.value
            OrderItemDAO.new {
                this.orderId = pickup.id
                this.productId = product.id
                this.shopId = shop.id
                quantity = 1
                price = BigDecimal("10.00")
                total = BigDecimal("10.00")
                productName = product.name
            }
        }

        val service = OmnichannelService(DigitalDeliveryService(), TaxService(), LoyaltyService())
        val stores = kotlinx.coroutines.runBlocking { service.stores(23.80, 90.40, 5.0, 10) }
        assertTrue(stores.any { it.id == warehouseId && it.distanceKm != null && it.distanceKm!! < 5.0 })

        val ready = kotlinx.coroutines.runBlocking { service.markReady(sellerUserId, pickupOrderId) }
        assertEquals(PickupStatus.READY, ready.pickupStatus)
        val completed = kotlinx.coroutines.runBlocking { service.completePickup(sellerUserId, pickupOrderId, "abc123") }
        assertEquals(PickupStatus.PICKED_UP, completed.pickupStatus)
        assertEquals(OrderStatus.RECEIVED, completed.status)
        assertTrue(completed.pickedUpAt != null)

        val session =
            kotlinx.coroutines.runBlocking {
                service.openPosSession(
                    sellerUserId,
                    PosSessionOpenRequest(
                        openingFloat = BigDecimal("100.00"),
                        warehouseId = warehouseId,
                    ),
                )
            }
        assertEquals(PosSessionStatus.OPEN, session.status)
        val pos =
            kotlinx.coroutines.runBlocking {
                service.posSale(
                    sellerUserId,
                    PosSaleRequest(
                        items = listOf(PosSaleItem(productId, 2)),
                        warehouseId = warehouseId,
                        paymentMethod = PaymentMethod.COD,
                        posSessionId = session.id,
                    ),
                )
            }
        assertEquals(FulfillmentType.POS, pos.fulfillmentType)
        assertEquals(OrderStatus.PAID, pos.status)
        assertEquals("20.00", pos.total)
        assertEquals(
            1,
            kotlinx.coroutines
                .runBlocking { service.posSales(sellerUserId, 10, 0) }
                .data.size,
        )
        assertEquals(8, transaction { InventoryDAO.all().first { it.productId.value == productId }.stockQuantity })
        val closed =
            kotlinx.coroutines.runBlocking {
                service.closePosSession(sellerUserId, session.id, PosSessionCloseRequest(BigDecimal("120.00")))
            }
        assertEquals(PosSessionStatus.CLOSED, closed.status)
        assertEquals("20.00", closed.cashSales)
        assertEquals("120.00", closed.expectedCash)
        assertEquals("0.00", closed.variance)
        assertEquals(
            1,
            kotlinx.coroutines
                .runBlocking { service.posSessions(sellerUserId, 10, 0) }
                .data.size,
        )
        val receipt = kotlinx.coroutines.runBlocking { service.posReceipt(sellerUserId, pos.orderId) }
        assertTrue(receipt.contains("POS Receipt"))
        assertTrue(receipt.contains("Omni Product $suffix"))
        val report = kotlinx.coroutines.runBlocking { service.posSessionReport(sellerUserId, session.id) }
        assertTrue(report.contains("POS Session Report"))
        assertTrue(report.contains("Expected cash"))

        // BOPIS checkout no longer needs a shipping address/method and reserves from the store.
        kotlinx.coroutines.runBlocking { CartRepositoryImpl().createCart(customerId, productId, 1) }
        val bopis =
            kotlinx.coroutines
                .runBlocking {
                    OrderRepositoryImpl(
                        OrderPlacementService(FxService(), TaxService(), PromotionService(), LoyaltyService(), DigitalDeliveryService()),
                    ).placeOrder(
                        customerId,
                        CheckoutRequest(
                            fulfillmentType = FulfillmentType.PICKUP,
                            pickupWarehouseId = warehouseId,
                            paymentMethod = PaymentMethod.COD,
                            idempotencyKey = "bopis-$suffix",
                        ),
                    )
                }.first()
        assertEquals(FulfillmentType.PICKUP, bopis.fulfillmentType)
        assertEquals("0.00", bopis.shippingCost)
        assertTrue(bopis.pickupCode != null)
        assertEquals(7, transaction { InventoryDAO.all().first { it.productId.value == productId }.stockQuantity })
        assertEquals(
            2,
            kotlinx.coroutines
                .runBlocking { service.pickupOrders(sellerUserId, 10, 0) }
                .data.size,
        )
    }

    @Test
    fun `pos idempotency autolinks open session and radius excludes unknown coordinates`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            Flyway
                .configure()
                .dataSource(jdbcUrl, user, password)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            Database.connect(jdbcUrl, user = user, password = password)
            val suffix = UUID.randomUUID().toString().take(8)
            lateinit var sellerUserId: String
            lateinit var shopId: String
            lateinit var warehouseId: String
            lateinit var remoteWarehouseId: String
            lateinit var productId: String
            transaction {
                val sellerUser =
                    UserDAO.new {
                        email = "omni2-seller-$suffix@example.com"
                        userType = UserType.SELLER
                        this.password = "hashed"
                        isVerified = true
                    }
                sellerUserId = sellerUser.id.value
                val shopCategory = ShopCategoryDAO.new { name = "Omni2 $suffix" }
                val shop =
                    ShopDAO.new {
                        userId = sellerUser.id
                        categoryId = shopCategory.id
                        name = "Omni2 Shop $suffix"
                        status = ShopStatus.APPROVED
                    }
                shopId = shop.id.value
                SellerDAO.new {
                    userId = sellerUser.id
                    this.shopId = shop.id
                    status = ShopStatus.APPROVED
                }
                val warehouse =
                    WarehouseDAO.new {
                        this.shopId = shop.id
                        name = "Local Store $suffix"
                        code = "LOCAL-$suffix"
                        country = "BD"
                        latitude = BigDecimal("23.810300")
                        longitude = BigDecimal("90.412500")
                        supportsPickup = true
                        supportsPos = true
                    }
                warehouseId = warehouse.id.value
                val remote =
                    WarehouseDAO.new {
                        this.shopId = shop.id
                        name = "Unknown Coords $suffix"
                        code = "REMOTE-$suffix"
                        supportsPickup = true
                        supportsPos = true
                    }
                remoteWarehouseId = remote.id.value
                val category = ProductCategoryDAO.new { name = "Omni2 Cat $suffix" }
                val product =
                    ProductDAO.new {
                        userId = sellerUser.id
                        this.shopId = shop.id
                        this.categoryId = category.id
                        name = "Omni2 Product $suffix"
                        description = "POS idempotency product"
                        sku = "OMNI2-$suffix"
                        price = BigDecimal("10.00")
                        status = ProductStatus.ACTIVE
                    }
                productId = product.id.value
                InventoryDAO.new {
                    this.productId = product.id
                    this.shopId = shop.id
                    this.warehouseId = warehouse.id
                    stockQuantity = 10
                    status = InventoryStatus.IN_STOCK
                }
            }
            val service = OmnichannelService(DigitalDeliveryService(), TaxService(), LoyaltyService())
            val nearby = kotlinx.coroutines.runBlocking { service.stores(23.80, 90.40, 5.0, 10) }
            assertTrue(nearby.any { it.id == warehouseId })
            assertTrue(nearby.none { it.id == remoteWarehouseId })

            val session =
                kotlinx.coroutines.runBlocking {
                    service.openPosSession(sellerUserId, PosSessionOpenRequest(warehouseId = warehouseId))
                }
            assertFailsWith<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service.openPosSession(sellerUserId, PosSessionOpenRequest(warehouseId = warehouseId))
                }
            }
            val request =
                PosSaleRequest(
                    items = listOf(PosSaleItem(productId, 2)),
                    paymentMethod = PaymentMethod.COD,
                    customerEmail = "pos-guest-$suffix@example.com",
                    idempotencyKey = "pos-key-$suffix",
                )
            val first = kotlinx.coroutines.runBlocking { service.posSale(sellerUserId, request) }
            val replay = kotlinx.coroutines.runBlocking { service.posSale(sellerUserId, request) }
            assertEquals(first.orderId, replay.orderId)
            transaction {
                val order = OrderDAO.findById(first.orderId)!!
                assertEquals(session.id, order.posSessionId?.value, "Sale must link to the open POS session")
                assertEquals(
                    shopId,
                    order.shopId?.value,
                )
                val row =
                    InventoryDAO
                        .find {
                            com.piashcse.database.entities.InventoryTable.productId eq
                                productId.entityID(com.piashcse.database.entities.ProductTable)
                        }.single()
                assertEquals(8, row.stockQuantity, "Idempotent replay must not decrement stock twice")
            }
        }
    }
}
