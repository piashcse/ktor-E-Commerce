package com.piashcse.mapper

import com.piashcse.constants.ProductStatus
import com.piashcse.database.entities.ProductDAO
import com.piashcse.database.entities.productStockByProductIds
import com.piashcse.feature.product.CatalogValidation
import com.piashcse.model.response.ProductResponse
import com.piashcse.model.response.ProductVariantResponse
import com.piashcse.utils.common.Money

fun ProductDAO.toProductResponse(
    images: List<String>? = null,
    variants: List<ProductVariantResponse> = emptyList(),
    stockQuantity: Int? = null,
) = ProductResponse(
    id = id.value,
    userId = userId.value,
    shopId = shopId?.value,
    categoryId = categoryId.value,
    subCategoryId = subCategoryId?.value,
    brandId = brandId?.value,
    name = name,
    description = description,
    sku = sku,
    barcode = barcode,
    weight = weight?.toDouble(),
    dimensions = dimensions,
    minOrderQuantity = minOrderQuantity,
    price = Money.str(price),
    discountPrice = discountPrice?.let { Money.str(it) },
    discountPercentage = discountPercentage?.toDouble(),
    videoLink = videoLink,
    hotDeal = hotDeal,
    featured = featured,
    bestSeller = bestSeller,
    newProduct = newProduct,
    freeShipping = freeShipping,
    isDigital = isDigital,
    images = images ?: imageUrls,
    status = status,
    viewCount = viewCount,
    rating = rating.toDouble(),
    totalReviews = totalReviews,
    totalSales = totalSales,
    stockQuantity = stockQuantity ?: 0,
    inStock =
        when {
            isDigital -> status == ProductStatus.ACTIVE
            variants.isNotEmpty() -> status == ProductStatus.ACTIVE && variants.any { it.inStock }
            else -> status == ProductStatus.ACTIVE && (stockQuantity ?: 0) > 0
        },
    variants = variants,
    slug = CatalogValidation.seoSlug(name, id.value),
)

/** Maps a single product while loading its effective stock in one query. */
fun ProductDAO.toProductResponseWithStock(
    images: List<String>? = null,
    variants: List<ProductVariantResponse> = emptyList(),
) = toProductResponse(
    images = images,
    variants = variants,
    stockQuantity = productStockByProductIds(listOf(id.value))[id.value] ?: 0,
)
