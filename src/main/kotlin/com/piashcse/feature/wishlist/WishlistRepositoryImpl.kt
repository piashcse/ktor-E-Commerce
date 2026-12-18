package com.piashcse.feature.wishlist

import com.piashcse.constants.Message
import com.piashcse.constants.ProductStatus
import com.piashcse.constants.ShopStatus
import com.piashcse.database.entities.*
import com.piashcse.feature.cart.requireApprovedProductShop
import com.piashcse.feature.cart.requireProduct
import com.piashcse.feature.cart.requireProductWithStock
import com.piashcse.feature.cart.requireWishlistItem
import com.piashcse.mapper.toCartResponse
import com.piashcse.mapper.toProductResponse
import com.piashcse.mapper.toWishlistResponse
import com.piashcse.model.response.ProductResponse
import com.piashcse.service.CatalogCache
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.*
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll

class WishlistRepositoryImpl : WishlistRepository {
    private fun approvedShopIdsQuery() = ShopTable.select(ShopTable.id).where { ShopTable.status eq ShopStatus.APPROVED }

    override suspend fun addToWishlist(
        userId: String,
        productId: String,
    ): Wishlist =
        query {
            val product = requireProduct(productId, "ProductResponse")
            if (product.deletedAt != null || product.status != ProductStatus.ACTIVE) {
                throw ValidationException("Cannot add an inactive product to the wishlist")
            }
            requireApprovedProductShop(product, "ProductResponse")

            val existing =
                WishlistDAO.find { WishlistTable.userId eq userId and (WishlistTable.productId eq productId) }
                    .firstOrNull()

            if (existing == null) {
                WishlistDAO.new {
                    this.userId = userId.entityID(UserTable)
                    this.productId = productId.entityID(ProductTable)
                }.toWishlistResponse(
                    product.toProductResponse(
                        stockQuantity = productStockByProductIds(listOf(product.id.value))[product.id.value] ?: 0,
                    ),
                )
            } else {
                throw productId.throwConflict("ProductResponse")
            }
        }.also { CatalogCache.invalidateUserRecommendations(userId) }

    override suspend fun getWishlist(
        userId: String,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<ProductResponse> =
        query {
            WishlistTable.innerJoin(ProductTable)
                .selectAll()
                .andWhere {
                    (WishlistTable.userId eq userId) and
                        (ProductTable.status inList listOf(ProductStatus.ACTIVE, ProductStatus.OUT_OF_STOCK)) and
                        ProductTable.deletedAt.isNull() and
                        (ProductTable.shopId inSubQuery approvedShopIdsQuery())
                }
                .paginateWithPreload(
                    limit,
                    offset,
                    rowMapper = { ProductDAO.wrapRow(it) },
                ) { products ->
                    val images = ProductImageDAO.imagesForProducts(products.map { it.id })
                    val stock = productStockByProductIds(products.map { it.id.value })
                    products.map {
                        it.toProductResponse(images[it.id.value], stockQuantity = stock[it.id.value] ?: 0)
                    }
                }
        }

    override suspend fun removeFromWishlist(
        userId: String,
        productId: String,
    ): ProductResponse =
        query {
            val wishlistItem = requireWishlistItem(userId, productId)
            val product =
                requireProduct(productId, "ProductResponse").toProductResponse(
                    stockQuantity = productStockByProductIds(listOf(productId))[productId] ?: 0,
                )
            wishlistItem.delete()
            product
        }.also { CatalogCache.invalidateUserRecommendations(userId) }

    override suspend fun moveToCart(
        userId: String,
        productId: String,
        quantity: Int,
        variantId: String?,
    ): Cart =
        query {
            if (quantity <= 0) {
                throw ValidationException(
                    Message.Validation.notPositive("Quantity"),
                )
            }
            val product = requireProduct(productId, "ProductResponse")
            if (product.deletedAt != null || product.status != ProductStatus.ACTIVE) {
                throw ValidationException("Cannot move an inactive product to the cart")
            }
            requireApprovedProductShop(product, "ProductResponse")
            val item = requireWishlistItem(userId, productId)
            val variantFilter =
                if (variantId == null) {
                    CartItemTable.variantId.isNull()
                } else {
                    CartItemTable.variantId eq variantId.entityID(ProductVariantTable)
                }
            val existing =
                CartItemDAO.find {
                    (CartItemTable.userId eq userId) and (CartItemTable.productId eq productId) and variantFilter
                }.singleOrNull()
            val requestedQuantity = (existing?.quantity ?: 0) + quantity
            requireProductWithStock(productId, requestedQuantity, "ProductResponse", variantId = variantId)

            val cart =
                if (existing != null) {
                    existing.quantity = requestedQuantity
                    existing.toCartResponse()
                } else {
                    CartItemDAO.new {
                        this.userId = userId.entityID(UserTable)
                        this.productId = productId.entityID(ProductTable)
                        this.variantId = variantId?.entityID(ProductVariantTable)
                        this.quantity = requestedQuantity
                    }.toCartResponse()
                }
            item.delete()
            cart
        }.also { CatalogCache.invalidateUserRecommendations(userId) }

    override suspend fun isProductInWishlist(
        userId: String,
        productId: String,
    ): Boolean =
        query {
            !WishlistDAO.find { WishlistTable.userId eq userId and (WishlistTable.productId eq productId) }
                .empty()
        }

    override suspend fun productIds(userId: String): List<String> =
        query {
            WishlistDAO.find { WishlistTable.userId eq userId }
                .map { it.productId.value }
                .distinct()
        }
}
