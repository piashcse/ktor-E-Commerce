@file:Suppress("LongMethod")

package com.piashcse.database

import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentMethod
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.ProductStatus
import com.piashcse.constants.RmaResolution
import com.piashcse.constants.RmaStatus
import com.piashcse.constants.RmaType
import com.piashcse.constants.ShopStatus
import com.piashcse.constants.UserType
import com.piashcse.database.entities.InventoryDAO
import com.piashcse.database.entities.InventoryMovementDAO
import com.piashcse.database.entities.InventoryMovementTable
import com.piashcse.database.entities.InventoryTable
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderItemDAO
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.OutboxDAO
import com.piashcse.database.entities.OutboxTable
import com.piashcse.database.entities.ProductCategoryDAO
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.ProductTable
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.ShopCategoryDAO
import com.piashcse.database.entities.ShopDAO
import com.piashcse.database.entities.StockReservationDAO
import com.piashcse.database.entities.StockReservationTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.WarehouseDAO
import com.piashcse.database.entities.restoreStockFor
import com.piashcse.feature.cart.CartRepositoryImpl
import com.piashcse.feature.loyalty.LoyaltyService
import com.piashcse.feature.order.OrderPlacementService
import com.piashcse.feature.order.OrderRepositoryImpl
import com.piashcse.feature.promotion.PromotionService
import com.piashcse.feature.rma.RmaCreateRequest
import com.piashcse.feature.rma.RmaService
import com.piashcse.feature.rma.RmaStatusUpdateRequest
import com.piashcse.feature.shipping_address.ShippingAddressRepositoryImpl
import com.piashcse.feature.shipping_method.ShippingMethodRepositoryImpl
import com.piashcse.feature.tax.TaxService
import com.piashcse.model.request.CheckoutRequest
import com.piashcse.model.request.ShippingAddressRequest
import com.piashcse.service.DigitalDeliveryService
import com.piashcse.service.FxService
import com.piashcse.utils.extension.entityID
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Cancellation must restore stock to the warehouses that actually shipped it. */
class WarehouseAllocationIntegrationTest {
    @Test
    fun `cancellation restores each warehouse allocation`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            runFlow(jdbcUrl, user, password)
        }
    }

    private fun runFlow(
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
        lateinit var customerId: String
        lateinit var productId: String
        lateinit var firstWarehouse: String
        lateinit var secondWarehouse: String

        transaction {
            val customer =
                UserDAO.new {
                    email = "alloc-customer-$suffix@example.com"
                    userType = UserType.CUSTOMER
                    this.password = "hashed"
                    isVerified = true
                }
            val sellerUser =
                UserDAO.new {
                    email = "alloc-seller-$suffix@example.com"
                    userType = UserType.SELLER
                    this.password = "hashed"
                    isVerified = true
                }
            val shopCategory = ShopCategoryDAO.new { name = "Alloc Shops $suffix" }
            val shop =
                ShopDAO.new {
                    userId = sellerUser.id
                    categoryId = shopCategory.id
                    name = "Alloc Shop $suffix"
                    status = ShopStatus.APPROVED
                }
            SellerDAO.new {
                userId = sellerUser.id
                shopId = shop.id
                status = ShopStatus.APPROVED
            }
            val category = ProductCategoryDAO.new { name = "Alloc Cat $suffix" }
            val product =
                ProductDAO.new {
                    userId = sellerUser.id
                    shopId = shop.id
                    categoryId = category.id
                    name = "Alloc Product $suffix"
                    description = "allocation test"
                    sku = "ALLOC-$suffix"
                    price = BigDecimal("10.00")
                }
            val first =
                WarehouseDAO.new {
                    this.shopId = shop.id
                    name = "First WH $suffix"
                    code = "FIRST-$suffix"
                }
            val second =
                WarehouseDAO.new {
                    this.shopId = shop.id
                    name = "Second WH $suffix"
                    code = "SECOND-$suffix"
                }
            InventoryDAO.new {
                this.productId = product.id
                this.shopId = shop.id
                this.warehouseId = first.id
                stockQuantity = 1
            }
            InventoryDAO.new {
                this.productId = product.id
                this.shopId = shop.id
                this.warehouseId = second.id
                stockQuantity = 1
            }
            customerId = customer.id.value
            productId = product.id.value
            firstWarehouse = first.id.value
            secondWarehouse = second.id.value
        }

        val address =
            kotlinx.coroutines.runBlocking {
                ShippingAddressRepositoryImpl().createShippingAddress(
                    customerId,
                    ShippingAddressRequest("Alloc", "Customer", "alloc@example.com", "123", "1 Main St", "Dhaka", null, "BD", "1207"),
                )
            }
        val methodId =
            kotlinx.coroutines
                .runBlocking { ShippingMethodRepositoryImpl().getShippingMethods(10, 0) }
                .data
                .first()
                .id
        kotlinx.coroutines.runBlocking { CartRepositoryImpl().createCart(customerId, productId, 2) }
        val checkout =
            CheckoutRequest(
                shippingAddressId = address.id,
                shippingMethodId = methodId,
                paymentMethod = PaymentMethod.COD,
                idempotencyKey = "alloc-$suffix",
            )
        val order =
            kotlinx.coroutines
                .runBlocking {
                    OrderRepositoryImpl(
                        OrderPlacementService(FxService(), TaxService(), PromotionService(), LoyaltyService(), DigitalDeliveryService()),
                    ).placeOrder(customerId, checkout)
                }.first()

        transaction {
            val reservations =
                StockReservationDAO
                    .find {
                        StockReservationTable.orderId eq order.orderId.entityID(OrderTable)
                    }.toList()
            assertEquals(2, reservations.size, "Each warehouse take produces one reservation")
            assertEquals(1, reservations.count { it.warehouseId?.value == firstWarehouse })
            assertEquals(1, reservations.count { it.warehouseId?.value == secondWarehouse })
            assertEquals(0, InventoryDAO.all().filter { it.productId.value == productId }.sumOf { it.stockQuantity })
        }

        val canceled =
            kotlinx.coroutines.runBlocking {
                OrderRepositoryImpl(
                    OrderPlacementService(FxService(), TaxService(), PromotionService(), LoyaltyService(), DigitalDeliveryService()),
                ).cancelOrder(order.orderId, customerId, "allocation test", UserType.CUSTOMER)
            }
        assertEquals(OrderStatus.CANCELED, canceled.status)
        transaction {
            val byWarehouse =
                InventoryDAO
                    .find { InventoryTable.productId eq productId.entityID(com.piashcse.database.entities.ProductTable) }
                    .associate { it.warehouseId.value to it.stockQuantity }
            assertEquals(1, byWarehouse[firstWarehouse])
            assertEquals(1, byWarehouse[secondWarehouse])
            assertTrue(
                StockReservationDAO
                    .find {
                        StockReservationTable.orderId eq order.orderId.entityID(OrderTable)
                    }.all { it.restoredQuantity == it.quantity },
            )
        }
    }

    @Test
    fun `restore uses explicit inactive warehouse and writes movement ledger`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            Flyway
                .configure()
                .dataSource(jdbcUrl, user, password)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            Database.connect(jdbcUrl, user = user, password = password)
            val suffix = UUID.randomUUID().toString().take(8)
            lateinit var productId: String
            lateinit var inactiveWarehouse: String
            lateinit var activeWarehouse: String
            transaction {
                val sellerUser =
                    UserDAO.new {
                        email = "restore-seller-$suffix@example.com"
                        userType = UserType.SELLER
                        this.password = "hashed"
                        isVerified = true
                    }
                val shopCategory = ShopCategoryDAO.new { name = "Restore Shops $suffix" }
                val shop =
                    ShopDAO.new {
                        userId = sellerUser.id
                        categoryId = shopCategory.id
                        name = "Restore Shop $suffix"
                        status = ShopStatus.APPROVED
                    }
                val category = ProductCategoryDAO.new { name = "Restore Cat $suffix" }
                val product =
                    ProductDAO.new {
                        userId = sellerUser.id
                        shopId = shop.id
                        categoryId = category.id
                        name = "Restore Product $suffix"
                        description = "restore test"
                        sku = "RESTORE-$suffix"
                        price = BigDecimal("10.00")
                        status = ProductStatus.OUT_OF_STOCK
                    }
                val inactive =
                    WarehouseDAO.new {
                        this.shopId = shop.id
                        name = "Inactive $suffix"
                        code = "INACTIVE-$suffix"
                        isActive = false
                    }
                val active =
                    WarehouseDAO.new {
                        this.shopId = shop.id
                        name = "Active $suffix"
                        code = "ACTIVE-$suffix"
                    }
                InventoryDAO.new {
                    this.productId = product.id
                    this.shopId = shop.id
                    this.warehouseId = inactive.id
                    stockQuantity = 0
                }
                InventoryDAO.new {
                    this.productId = product.id
                    this.shopId = shop.id
                    this.warehouseId = active.id
                    stockQuantity = 0
                }
                productId = product.id.value
                inactiveWarehouse = inactive.id.value
                activeWarehouse = active.id.value
            }
            transaction {
                val product = ProductDAO.findById(productId)!!
                product.restoreStockFor(null, 3, inactiveWarehouse, reason = "TEST_RESTORE")
                val rows =
                    InventoryDAO.find { InventoryTable.productId eq productId.entityID(ProductTable) }.associate {
                        it.warehouseId.value to it.stockQuantity
                    }
                assertEquals(3, rows[inactiveWarehouse])
                assertEquals(0, rows[activeWarehouse])
                assertTrue(
                    InventoryMovementDAO
                        .find {
                            (InventoryMovementTable.productId eq productId.entityID(ProductTable)) and
                                (
                                    InventoryMovementTable.warehouseId eq
                                        inactiveWarehouse.entityID(
                                            com.piashcse.database.entities.WarehouseTable,
                                        )
                                )
                        }.any { it.delta == 3 && it.reason == "TEST_RESTORE" },
                    "Explicit warehouse restore must be recorded in the movement ledger",
                )
                assertEquals(
                    0,
                    OutboxDAO
                        .find {
                            (OutboxTable.eventType eq "BACK_IN_STOCK") and
                                (OutboxTable.aggregateId eq productId)
                        }.count()
                        .toInt(),
                    "Inactive warehouse restore must not emit a back-in-stock event",
                )

                product.restoreStockFor(null, 2, activeWarehouse, reason = "TEST_RESTORE")
                val activeRow =
                    InventoryDAO
                        .find {
                            (InventoryTable.productId eq productId.entityID(ProductTable)) and
                                (InventoryTable.warehouseId eq activeWarehouse.entityID(com.piashcse.database.entities.WarehouseTable))
                        }.single()
                assertEquals(2, activeRow.stockQuantity)
                assertTrue(activeRow.lastRestocked != null)
                assertTrue(
                    OutboxDAO
                        .find {
                            (OutboxTable.eventType eq "BACK_IN_STOCK") and
                                (OutboxTable.aggregateId eq productId)
                        }.count() >= 1,
                    "Active warehouse restock from zero must emit back-in-stock",
                )
            }
        }
    }

    @Test
    fun `rma replacement restores original warehouse allocation once`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            Flyway
                .configure()
                .dataSource(jdbcUrl, user, password)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            Database.connect(jdbcUrl, user = user, password = password)
            val suffix = UUID.randomUUID().toString().take(8)
            lateinit var customerId: String
            lateinit var sellerUserId: String
            lateinit var productId: String
            lateinit var warehouseId: String
            lateinit var orderId: String
            lateinit var itemId: String
            lateinit var replacementOrderId: String
            transaction {
                val customer =
                    UserDAO.new {
                        email = "rma-customer-$suffix@example.com"
                        userType = UserType.CUSTOMER
                        this.password = "hashed"
                        isVerified = true
                    }
                val sellerUser =
                    UserDAO.new {
                        email = "rma-seller-$suffix@example.com"
                        userType = UserType.SELLER
                        this.password = "hashed"
                        isVerified = true
                    }
                customerId = customer.id.value
                sellerUserId = sellerUser.id.value
                val shopCategory = ShopCategoryDAO.new { name = "RMA Shops $suffix" }
                val shop =
                    ShopDAO.new {
                        userId = sellerUser.id
                        categoryId = shopCategory.id
                        name = "RMA Shop $suffix"
                        status = ShopStatus.APPROVED
                    }
                SellerDAO.new {
                    userId = sellerUser.id
                    shopId = shop.id
                    status = ShopStatus.APPROVED
                }
                val category = ProductCategoryDAO.new { name = "RMA Cat $suffix" }
                val product =
                    ProductDAO.new {
                        userId = sellerUser.id
                        shopId = shop.id
                        categoryId = category.id
                        name = "RMA Product $suffix"
                        description = "rma stock restore"
                        sku = "RMA-$suffix"
                        price = BigDecimal("10.00")
                    }
                val warehouse =
                    WarehouseDAO.new {
                        this.shopId = shop.id
                        name = "RMA WH $suffix"
                        code = "RMA-$suffix"
                    }
                InventoryDAO.new {
                    this.productId = product.id
                    this.shopId = shop.id
                    this.warehouseId = warehouse.id
                    stockQuantity = 0
                }
                val order =
                    OrderDAO.new {
                        userId = customer.id
                        shopId = shop.id
                        orderNumber = "RMA-ORD-$suffix"
                        subTotal = BigDecimal("20.00")
                        total = BigDecimal("20.00")
                        status = OrderStatus.DELIVERED
                        paymentStatus = PaymentStatus.COMPLETED
                    }
                val item =
                    OrderItemDAO.new {
                        this.orderId = order.id
                        this.productId = product.id
                        this.shopId = shop.id
                        quantity = 2
                        price = BigDecimal("10.00")
                        total = BigDecimal("20.00")
                        productName = product.name
                    }
                StockReservationDAO.new {
                    this.orderId = order.id
                    this.orderItemId = item.id
                    this.productId = product.id
                    this.shopId = shop.id
                    this.warehouseId = warehouse.id
                    quantity = 2
                    restoredQuantity = 0
                    expiresAt =
                        com.piashcse.database.entities.base
                            .currentUtc()
                            .plusDays(1)
                }
                val replacement =
                    OrderDAO.new {
                        userId = customer.id
                        shopId = shop.id
                        orderNumber = "RMA-REPL-$suffix"
                        subTotal = BigDecimal("20.00")
                        total = BigDecimal("0.00")
                        status = OrderStatus.PAID
                        paymentStatus = PaymentStatus.COMPLETED
                    }
                OrderItemDAO.new {
                    this.orderId = replacement.id
                    this.productId = product.id
                    this.shopId = shop.id
                    quantity = 2
                    price = BigDecimal("10.00")
                    total = BigDecimal("20.00")
                    productName = product.name
                }
                productId = product.id.value
                warehouseId = warehouse.id.value
                orderId = order.id.value
                itemId = item.id.value
                replacementOrderId = replacement.id.value
            }
            val service = RmaService()
            val rma =
                kotlinx.coroutines.runBlocking {
                    service.create(
                        customerId,
                        RmaCreateRequest(orderId, itemId, 1, RmaType.EXCHANGE, "damaged"),
                    )
                }
            kotlinx.coroutines.runBlocking {
                service.updateStatus(
                    rma.id,
                    RmaStatusUpdateRequest(RmaStatus.APPROVED),
                    sellerUserId,
                    UserType.SELLER,
                )
                service.ship(rma.id, customerId, "TRACK-$suffix")
                service.updateStatus(
                    rma.id,
                    RmaStatusUpdateRequest(RmaStatus.RECEIVED),
                    sellerUserId,
                    UserType.SELLER,
                )
            }
            val completed =
                kotlinx.coroutines.runBlocking {
                    service.updateStatus(
                        rma.id,
                        RmaStatusUpdateRequest(
                            RmaStatus.COMPLETED,
                            resolution = RmaResolution.REPLACEMENT,
                            replacementOrderId = replacementOrderId,
                        ),
                        sellerUserId,
                        UserType.SELLER,
                    )
                }
            assertEquals(RmaStatus.COMPLETED, completed.status)
            assertEquals(replacementOrderId, completed.replacementOrderId)
            transaction {
                val row =
                    InventoryDAO
                        .find {
                            (InventoryTable.productId eq productId.entityID(ProductTable)) and
                                (InventoryTable.warehouseId eq warehouseId.entityID(com.piashcse.database.entities.WarehouseTable))
                        }.single()
                assertEquals(1, row.stockQuantity)
                val reservation =
                    StockReservationDAO
                        .find {
                            StockReservationTable.orderId eq orderId.entityID(OrderTable)
                        }.single()
                assertEquals(1, reservation.restoredQuantity)
                assertTrue(
                    InventoryMovementDAO
                        .find {
                            InventoryMovementTable.reason eq "RMA_REPLACEMENT"
                        }.any { it.delta == 1 },
                )
            }
        }
    }
}
