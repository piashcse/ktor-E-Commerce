package com.piashcse.feature.recommendation

import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.ProductStatus
import com.piashcse.constants.ShopStatus
import com.piashcse.database.entities.CartItemDAO
import com.piashcse.database.entities.CartItemTable
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderItemDAO
import com.piashcse.database.entities.OrderItemTable
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.ProductCategoryTable
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.ProductImageDAO
import com.piashcse.database.entities.ProductTable
import com.piashcse.database.entities.ShopDAO
import com.piashcse.database.entities.ShopTable
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.WishlistDAO
import com.piashcse.database.entities.WishlistTable
import com.piashcse.database.entities.productStockByProductIds
import com.piashcse.mapper.toProductResponse
import com.piashcse.model.response.ProductResponse
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.jdbc.select

data class RecommendationProduct(
    val id: String,
    val categoryId: String,
    val subCategoryId: String?,
    val brandId: String? = null,
    val price: Double = 0.0,
    val totalSales: Int,
    val rating: Double,
    val bestSeller: Boolean,
    val shopId: String?,
    val status: ProductStatus,
    val deletedAt: java.time.LocalDateTime?,
)

interface RecommendationRepository {
    suspend fun findActive(productId: String): RecommendationProduct?

    suspend fun findByCategory(
        categoryId: String,
        excludeProductId: String,
    ): List<RecommendationProduct>

    suspend fun findByIds(ids: Collection<String>): List<RecommendationProduct>

    suspend fun findByCategories(categoryIds: Collection<String>): List<RecommendationProduct>

    suspend fun activeProducts(): List<RecommendationProduct>

    /** SQL-ordered best sellers restricted to ACTIVE products in approved shops. */
    suspend fun bestSellers(
        limit: Int,
        excludeIds: Collection<String>,
    ): List<RecommendationProduct>

    suspend fun approvedShopIds(shopIds: Collection<String>): Set<String>

    suspend fun orderIdsForProduct(productId: String): List<String>

    suspend fun paidOrderIds(orderIds: Collection<String>): List<String>

    suspend fun coPurchaseCounts(
        orderIds: Collection<String>,
        excludeProductId: String,
    ): Map<String, Int>

    suspend fun purchasedProductIds(userId: String): Set<String>

    suspend fun cartProductIds(userId: String): Set<String>

    suspend fun wishlistProductIds(userId: String): Set<String>

    suspend fun loadResponses(ids: List<String>): List<ProductResponse>
}

class RecommendationRepositoryImpl : RecommendationRepository {
    private fun approvedShopIdsQuery() = ShopTable.select(ShopTable.id).where { ShopTable.status eq ShopStatus.APPROVED }

    override suspend fun findActive(productId: String): RecommendationProduct? =
        query {
            val product = ProductDAO.findById(productId) ?: return@query null
            if (product.deletedAt != null || product.status != ProductStatus.ACTIVE) return@query null
            val shopId = product.shopId?.value ?: return@query null
            if (ShopDAO.findById(shopId)?.status != ShopStatus.APPROVED) return@query null
            product.toRecommendationProduct()
        }

    override suspend fun findByCategory(
        categoryId: String,
        excludeProductId: String,
    ): List<RecommendationProduct> =
        query {
            ProductDAO.find {
                (ProductTable.categoryId eq categoryId.entityID(ProductCategoryTable)) and
                    (ProductTable.id neq excludeProductId.entityID(ProductTable)) and
                    (ProductTable.status eq ProductStatus.ACTIVE) and
                    ProductTable.deletedAt.isNull() and
                    (ProductTable.shopId inSubQuery approvedShopIdsQuery())
            }.map { it.toRecommendationProduct() }
        }

    override suspend fun findByIds(ids: Collection<String>): List<RecommendationProduct> =
        query {
            if (ids.isEmpty()) {
                emptyList()
            } else {
                ProductDAO.find { ProductTable.id inList ids.map { it.entityID(ProductTable) } }
                    .map { it.toRecommendationProduct() }
            }
        }

    override suspend fun findByCategories(categoryIds: Collection<String>): List<RecommendationProduct> =
        query {
            if (categoryIds.isEmpty()) {
                emptyList()
            } else {
                ProductDAO.find {
                    (ProductTable.categoryId inList categoryIds.map { it.entityID(ProductCategoryTable) }) and
                        (ProductTable.status eq ProductStatus.ACTIVE) and
                        ProductTable.deletedAt.isNull() and
                        (ProductTable.shopId inSubQuery approvedShopIdsQuery())
                }.map { it.toRecommendationProduct() }
            }
        }

    override suspend fun activeProducts(): List<RecommendationProduct> =
        query {
            ProductDAO.find {
                (ProductTable.status eq ProductStatus.ACTIVE) and
                    ProductTable.deletedAt.isNull() and
                    (ProductTable.shopId inSubQuery approvedShopIdsQuery())
            }.map { it.toRecommendationProduct() }
        }

    override suspend fun bestSellers(
        limit: Int,
        excludeIds: Collection<String>,
    ): List<RecommendationProduct> =
        query {
            val baseCondition =
                (ProductTable.status eq ProductStatus.ACTIVE) and
                    ProductTable.deletedAt.isNull() and
                    (ProductTable.shopId inSubQuery approvedShopIdsQuery())
            val query =
                if (excludeIds.isEmpty()) {
                    ProductDAO.find { baseCondition }
                } else {
                    ProductDAO.find {
                        baseCondition and (ProductTable.id notInList excludeIds.map { it.entityID(ProductTable) })
                    }
                }
            query.orderBy(
                ProductTable.bestSeller to SortOrder.DESC,
                ProductTable.totalSales to SortOrder.DESC,
                ProductTable.rating to SortOrder.DESC,
                ProductTable.id to SortOrder.ASC,
            ).limit(limit.coerceIn(1, 50))
                .map { it.toRecommendationProduct() }
        }

    override suspend fun approvedShopIds(shopIds: Collection<String>): Set<String> =
        query {
            if (shopIds.isEmpty()) {
                emptySet()
            } else {
                ShopDAO.find {
                    (ShopTable.id inList shopIds.map { it.entityID(ShopTable) }) and
                        (ShopTable.status eq ShopStatus.APPROVED)
                }.map { it.id.value }.toSet()
            }
        }

    override suspend fun orderIdsForProduct(productId: String): List<String> =
        query {
            OrderItemDAO.find { OrderItemTable.productId eq productId.entityID(ProductTable) }
                .map { it.orderId.value }
                .distinct()
        }

    override suspend fun paidOrderIds(orderIds: Collection<String>): List<String> =
        query {
            if (orderIds.isEmpty()) {
                emptyList()
            } else {
                OrderDAO.find {
                    (OrderTable.id inList orderIds.map { it.entityID(OrderTable) }) and
                        (OrderTable.paymentStatus eq PaymentStatus.COMPLETED) and
                        (OrderTable.status neq OrderStatus.CANCELED)
                }.map { it.id.value }
            }
        }

    override suspend fun coPurchaseCounts(
        orderIds: Collection<String>,
        excludeProductId: String,
    ): Map<String, Int> =
        query {
            if (orderIds.isEmpty()) {
                emptyMap()
            } else {
                OrderItemDAO.find {
                    (OrderItemTable.orderId inList orderIds.map { it.entityID(OrderTable) }) and
                        (OrderItemTable.productId neq excludeProductId.entityID(ProductTable))
                }.groupingBy { it.productId.value }.eachCount()
            }
        }

    override suspend fun purchasedProductIds(userId: String): Set<String> =
        query {
            // Paid, non-canceled orders only — pending/failed/refunded carts must not
            // poison personalization signals.
            val paidOrderIds =
                OrderDAO.find {
                    (OrderTable.userId eq userId.entityID(UserTable)) and
                        (OrderTable.paymentStatus eq PaymentStatus.COMPLETED) and
                        (OrderTable.status neq OrderStatus.CANCELED)
                }.map { it.id }
            if (paidOrderIds.isEmpty()) {
                emptySet()
            } else {
                OrderItemDAO.find { OrderItemTable.orderId inList paidOrderIds }
                    .map { it.productId.value }
                    .toSet()
            }
        }

    override suspend fun cartProductIds(userId: String): Set<String> =
        query {
            CartItemDAO.find { CartItemTable.userId eq userId.entityID(UserTable) }
                .map { it.productId.value }
                .toSet()
        }

    override suspend fun wishlistProductIds(userId: String): Set<String> =
        query {
            WishlistDAO.find { WishlistTable.userId eq userId.entityID(UserTable) }
                .map { it.productId.value }
                .toSet()
        }

    override suspend fun loadResponses(ids: List<String>): List<ProductResponse> =
        query {
            if (ids.isEmpty()) return@query emptyList()
            val products =
                ProductDAO.find { ProductTable.id inList ids.map { it.entityID(ProductTable) } }
                    .associateBy { it.id.value }
            val ordered = ids.mapNotNull { products[it] }
            val images = ProductImageDAO.imagesForProducts(ordered.map { it.id })
            val stock = productStockByProductIds(ordered.map { it.id.value })
            ordered.map { it.toProductResponse(images[it.id.value], stockQuantity = stock[it.id.value] ?: 0) }
        }

    private fun ProductDAO.toRecommendationProduct() =
        RecommendationProduct(
            id = id.value,
            categoryId = categoryId.value,
            subCategoryId = subCategoryId?.value,
            brandId = brandId?.value,
            price = (discountPrice ?: price).toDouble(),
            totalSales = totalSales,
            rating = rating.toDouble(),
            bestSeller = bestSeller,
            shopId = shopId?.value,
            status = status,
            deletedAt = deletedAt,
        )
}
