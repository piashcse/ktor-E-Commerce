package com.piashcse.feature.product

import com.piashcse.constants.InventoryStatus
import com.piashcse.constants.Message
import com.piashcse.constants.ProductStatus
import com.piashcse.constants.ShopStatus
import com.piashcse.database.entities.InventoryDAO
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.ProductOptionDAO
import com.piashcse.database.entities.ProductOptionTable
import com.piashcse.database.entities.ProductOptionValueDAO
import com.piashcse.database.entities.ProductTable
import com.piashcse.database.entities.ProductVariantDAO
import com.piashcse.database.entities.ProductVariantOptionDAO
import com.piashcse.database.entities.ProductVariantOptionTable
import com.piashcse.database.entities.ProductVariantTable
import com.piashcse.database.entities.ShopDAO
import com.piashcse.database.entities.WarehouseDAO
import com.piashcse.database.entities.WarehouseTable
import com.piashcse.database.entities.optionResponses
import com.piashcse.database.entities.stockByVariantIds
import com.piashcse.database.entities.variantResponses
import com.piashcse.model.response.ProductOptionResponse
import com.piashcse.model.response.ProductOptionValueResponse
import com.piashcse.model.response.ProductVariantResponse
import com.piashcse.service.Cache
import com.piashcse.service.CacheService
import com.piashcse.service.CatalogCache
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.findSellerByUserId
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.sellerOwnsShop
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.ValidationException
import com.piashcse.utils.validator.requirePositivePrice
import com.piashcse.utils.validator.validateDiscountPrice
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import java.math.BigDecimal
import java.math.RoundingMode

private fun validateVariantTextLengths(
    sku: String?,
    name: String?,
) {
    if (sku != null && sku.length > 100) throw ValidationException("SKU must be at most 100 characters")
    if (name != null && name.length > 150) throw ValidationException("Variant name must be at most 150 characters")
}

@Serializable
data class ProductVariantUpdateRequest(
    val sku: String? = null,
    val name: String? = null,
    @Contextual val price: BigDecimal? = null,
    @Contextual val discountPrice: BigDecimal? = null,
    val clearDiscountPrice: Boolean = false,
    val barcode: String? = null,
    @Contextual val weight: BigDecimal? = null,
    val dimensions: String? = null,
    val imageUrl: String? = null,
    val status: ProductStatus? = null,
    val isDefault: Boolean? = null,
    val sortOrder: Int? = null,
) {
    init {
        price?.requirePositivePrice("Variant price")
        validateDiscountPrice(price, discountPrice)
        if (sku != null && sku.isBlank()) throw ValidationException("SKU cannot be blank")
        if (name != null && name.isBlank()) throw ValidationException("Variant name cannot be blank")
        validateVariantTextLengths(sku, name)
        imageUrl?.let { CatalogValidation.validateImageUrl(it, "imageUrl") }
    }
}

@Serializable
data class ProductVariantRequest(
    val sku: String,
    val name: String,
    @Contextual val price: BigDecimal,
    @Contextual val discountPrice: BigDecimal? = null,
    val barcode: String? = null,
    @Contextual val weight: BigDecimal? = null,
    val dimensions: String? = null,
    val imageUrl: String? = null,
    val status: ProductStatus = ProductStatus.ACTIVE,
    val isDefault: Boolean = false,
    val sortOrder: Int = 0,
) {
    init {
        if (sku.isBlank()) throw ValidationException("SKU is required")
        if (name.isBlank()) throw ValidationException("Variant name is required")
        validateVariantTextLengths(sku, name)
        price.requirePositivePrice("Variant price")
        validateDiscountPrice(price, discountPrice)
        imageUrl?.let { CatalogValidation.validateImageUrl(it, "imageUrl") }
    }
}

@Serializable
data class ProductOptionRequest(
    val name: String,
    val sortOrder: Int = 0,
) {
    init {
        if (name.isBlank()) throw ValidationException("Option name is required")
    }
}

@Serializable
data class ProductOptionValueRequest(
    val value: String,
    val sortOrder: Int = 0,
) {
    init {
        if (value.isBlank()) throw ValidationException("Option value is required")
    }
}

@Serializable
data class SetVariantOptionsRequest(
    val valueIds: List<String> = emptyList(),
)

/** Seller-facing variant/option management with public reads. */
class ProductVariantService(
    private val cache: Cache = CacheService.cache,
) {
    private suspend fun invalidateCatalog() = CatalogCache.invalidate(cache)

    suspend fun listVariants(productId: String): List<ProductVariantResponse> =
        query {
            requireProduct(productId)
            val variants =
                ProductVariantDAO
                    .find {
                        (ProductVariantTable.productId eq productId.entityID(ProductTable)) and
                            (ProductVariantTable.status eq ProductStatus.ACTIVE)
                    }.orderBy(ProductVariantTable.sortOrder to SortOrder.ASC)
                    .toList()
            val stockByVariant = stockByVariantIds(variants.map { it.id.value })
            variantResponses(variants, stockByVariant)
        }

    suspend fun listOptions(productId: String): List<ProductOptionResponse> =
        query {
            requireProduct(productId)
            optionResponses(
                ProductOptionDAO
                    .find { ProductOptionTable.productId eq productId.entityID(ProductTable) }
                    .orderBy(ProductOptionTable.sortOrder to SortOrder.ASC)
                    .toList(),
            )
        }

    suspend fun createVariant(
        actorUserId: String,
        productId: String,
        request: ProductVariantRequest,
    ): ProductVariantResponse =
        query {
            val product = requireOwnedProduct(actorUserId, productId)
            if (request.isDefault) clearDefault(product.id.value)
            val hasVariants =
                ProductVariantDAO.find { ProductVariantTable.productId eq product.id }.firstOrNull() != null
            val variant =
                ProductVariantDAO.new {
                    this.productId = product.id
                    applyRequest(request)
                    isDefault = request.isDefault || !hasVariants
                }
            // Give the variant an explicit bucket in every active warehouse so
            // checkout reports "insufficient stock" instead of "inventory not found".
            product.shopId?.let { shopId ->
                WarehouseDAO
                    .find {
                        (WarehouseTable.shopId eq shopId) and (WarehouseTable.isActive eq true)
                    }.forEach { warehouse ->
                        InventoryDAO.new {
                            this.productId = product.id
                            this.variantId = variant.id
                            this.shopId = shopId
                            this.warehouseId = warehouse.id
                            stockQuantity = 0
                            minimumStockLevel = 10
                            maximumStockLevel = 1000
                            status = InventoryStatus.OUT_OF_STOCK
                        }
                    }
            }
            variant.toResponseWithStock()
        }.also { invalidateCatalog() }

    suspend fun updateVariant(
        actorUserId: String,
        productId: String,
        variantId: String,
        request: ProductVariantUpdateRequest,
    ): ProductVariantResponse =
        query {
            val product = requireOwnedProduct(actorUserId, productId)
            val variant = requireVariant(product.id.value, variantId)
            val price = request.price ?: variant.price
            val discount =
                when {
                    request.clearDiscountPrice -> null
                    request.discountPrice != null -> request.discountPrice
                    else -> variant.discountPrice
                }
            if (discount != null && discount >= price) {
                throw ValidationException("Discount price must be lower than the regular price")
            }
            if (request.isDefault == true && !variant.isDefault) clearDefault(product.id.value)
            variant.apply {
                request.sku?.let { sku = it }
                request.name?.let { name = it }
                this.price = price
                discountPrice = discount
                discountPercentage = discountPercentage(price, discount)
                request.barcode?.let { barcode = it }
                request.weight?.let { weight = it }
                request.dimensions?.let { dimensions = it }
                request.imageUrl?.let { imageUrl = it }
                request.status?.let { status = it }
                request.isDefault?.let { isDefault = it }
                request.sortOrder?.let { sortOrder = it }
            }
            variant.toResponseWithStock()
        }.also { invalidateCatalog() }

    suspend fun deleteVariant(
        actorUserId: String,
        productId: String,
        variantId: String,
    ) {
        query {
            val product = requireOwnedProduct(actorUserId, productId)
            val variant = requireVariant(product.id.value, variantId)
            val wasDefault = variant.isDefault
            ProductVariantOptionTable.deleteWhere { ProductVariantOptionTable.variantId eq variant.id }
            variant.delete()
            if (wasDefault) {
                ProductVariantDAO
                    .find { ProductVariantTable.productId eq product.id }
                    .orderBy(ProductVariantTable.sortOrder to SortOrder.ASC)
                    .firstOrNull()
                    ?.let { it.isDefault = true }
            }
        }
        invalidateCatalog()
    }

    suspend fun setVariantOptions(
        actorUserId: String,
        productId: String,
        variantId: String,
        request: SetVariantOptionsRequest,
    ): ProductVariantResponse =
        query {
            val product = requireOwnedProduct(actorUserId, productId)
            val variant = requireVariant(product.id.value, variantId)
            val seenOptions = mutableSetOf<String>()
            val links =
                request.valueIds.distinct().map { valueId ->
                    val value = ProductOptionValueDAO.findById(valueId) ?: valueId.throwNotFound("Option value")
                    val option = ProductOptionDAO.findById(value.optionId.value) ?: valueId.throwNotFound("Option")
                    if (option.productId.value != product.id.value) {
                        throw ValidationException("Option value does not belong to this product")
                    }
                    if (!seenOptions.add(option.id.value)) {
                        throw ValidationException("Only one value per option is allowed")
                    }
                    option.id to value.id
                }
            ProductVariantOptionTable.deleteWhere { ProductVariantOptionTable.variantId eq variant.id }
            links.forEach { (optionId, valueId) ->
                ProductVariantOptionDAO.new {
                    this.variantId = variant.id
                    this.optionId = optionId
                    this.optionValueId = valueId
                }
            }
            variant.toResponseWithStock()
        }.also { invalidateCatalog() }

    suspend fun createOption(
        actorUserId: String,
        productId: String,
        request: ProductOptionRequest,
    ): ProductOptionResponse =
        query {
            val product = requireOwnedProduct(actorUserId, productId)
            ProductOptionDAO
                .new {
                    this.productId = product.id
                    name = request.name
                    sortOrder = request.sortOrder
                }.let {
                    ProductOptionResponse(it.id.value, it.productId.value, it.name, it.sortOrder)
                }
        }.also { invalidateCatalog() }

    suspend fun deleteOption(
        actorUserId: String,
        productId: String,
        optionId: String,
    ) {
        query {
            val product = requireOwnedProduct(actorUserId, productId)
            requireOwnedOption(product.id.value, optionId).delete()
        }
        invalidateCatalog()
    }

    suspend fun addOptionValue(
        actorUserId: String,
        productId: String,
        optionId: String,
        request: ProductOptionValueRequest,
    ): ProductOptionValueResponse =
        query {
            val product = requireOwnedProduct(actorUserId, productId)
            val option = requireOwnedOption(product.id.value, optionId)
            ProductOptionValueDAO
                .new {
                    this.optionId = option.id
                    value = request.value
                    sortOrder = request.sortOrder
                }.let {
                    ProductOptionValueResponse(it.id.value, it.optionId.value, it.value, it.sortOrder)
                }
        }.also { invalidateCatalog() }

    suspend fun deleteOptionValue(
        actorUserId: String,
        productId: String,
        optionId: String,
        valueId: String,
    ) {
        query {
            val product = requireOwnedProduct(actorUserId, productId)
            val value = ProductOptionValueDAO.findById(valueId) ?: valueId.throwNotFound("Option value")
            val option = ProductOptionDAO.findById(value.optionId.value) ?: valueId.throwNotFound("Option")
            if (option.id.value != optionId || option.productId.value != product.id.value) {
                throw ValidationException("Option value does not belong to this product option")
            }
            value.delete()
        }
        invalidateCatalog()
    }

    private fun requireProduct(productId: String): ProductDAO {
        val product =
            ProductDAO.findById(productId)?.takeIf { it.deletedAt == null }
                ?: productId.throwNotFound("Product")
        product.shopId?.value?.let { shopId ->
            val shop = ShopDAO.findById(shopId) ?: productId.throwNotFound("Product")
            if (shop.status != ShopStatus.APPROVED) productId.throwNotFound("Product")
        }
        return product
    }

    private fun requireOwnedOption(
        productId: String,
        optionId: String,
    ): ProductOptionDAO {
        val option = ProductOptionDAO.findById(optionId) ?: optionId.throwNotFound("Option")
        if (option.productId.value != productId) throw ValidationException("Option does not belong to this product")
        return option
    }

    private fun requireOwnedProduct(
        actorUserId: String,
        productId: String,
    ): ProductDAO {
        val product = requireProduct(productId)
        // Product owners and active shop staff (resolved via findSellerByUserId)
        // may manage listings for the shop they belong to.
        val owned =
            product.userId.value == actorUserId ||
                product.shopId?.value?.let { shopId ->
                    sellerOwnsShop(findSellerByUserId(actorUserId), shopId)
                } == true
        if (!owned) throw ForbiddenException(Message.Errors.notOwner("product"))
        return product
    }

    private fun ProductVariantDAO.toResponseWithStock(): ProductVariantResponse {
        val stock = stockByVariantIds(listOf(id.value))[id.value] ?: 0
        return toResponse(stockQuantity = stock)
    }

    private fun requireVariant(
        productId: String,
        variantId: String,
    ): ProductVariantDAO {
        val variant = ProductVariantDAO.findById(variantId) ?: variantId.throwNotFound("Variant")
        if (variant.productId.value != productId) throw ValidationException("Variant does not belong to this product")
        return variant
    }

    private fun ProductVariantDAO.applyRequest(request: ProductVariantRequest) {
        sku = request.sku
        name = request.name
        price = request.price
        discountPrice = request.discountPrice
        discountPercentage = discountPercentage(request.price, request.discountPrice)
        barcode = request.barcode
        weight = request.weight
        dimensions = request.dimensions
        imageUrl = request.imageUrl
        status = request.status
        isDefault = request.isDefault
        sortOrder = request.sortOrder
    }

    private fun clearDefault(productId: String) {
        ProductVariantDAO
            .find {
                (ProductVariantTable.productId eq productId.entityID(ProductTable)) and (ProductVariantTable.isDefault eq true)
            }.forEach { it.isDefault = false }
    }

    private fun discountPercentage(
        price: BigDecimal,
        discountPrice: BigDecimal?,
    ): BigDecimal? =
        discountPrice?.let {
            price
                .subtract(it)
                .divide(price, 4, RoundingMode.HALF_UP)
                .multiply(BigDecimal(100))
                .setScale(2, RoundingMode.HALF_UP)
        }
}
