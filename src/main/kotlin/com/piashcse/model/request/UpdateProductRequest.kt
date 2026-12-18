package com.piashcse.model.request

import com.piashcse.constants.ProductStatus
import com.piashcse.feature.product.CatalogValidation
import com.piashcse.utils.validator.ValidationException
import com.piashcse.utils.validator.requirePositivePrice
import com.piashcse.utils.validator.validateDiscountPrice
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import java.math.BigDecimal

@Serializable
data class UpdateProductRequest(
    val categoryId: String? = null,
    val subCategoryId: String? = null,
    val clearSubCategoryId: Boolean = false,
    val brandId: String? = null,
    val clearBrandId: Boolean = false,
    val name: String? = null,
    val description: String? = null,
    val productCode: String? = null,
    val barcode: String? = null,
    val clearBarcode: Boolean = false,
    val weight: Double? = null,
    val clearWeight: Boolean = false,
    val dimensions: String? = null,
    val clearDimensions: Boolean = false,
    val minOrderQuantity: Int? = null,
    @Contextual val price: BigDecimal? = null,
    @Contextual val discountPrice: BigDecimal? = null,
    val clearDiscountPrice: Boolean = false,
    val status: ProductStatus? = null,
    val videoLink: String? = null,
    val clearVideoLink: Boolean = false,
    val hotDeal: Boolean? = null,
    val featured: Boolean? = null,
    val freeShipping: Boolean? = null,
    val images: List<String> = emptyList(),
    val isDigital: Boolean? = null,
    val digitalAssetUrl: String? = null,
    val clearDigitalAssetUrl: Boolean = false,
    val digitalFileName: String? = null,
    val clearDigitalFileName: Boolean = false,
) {
    init {
        price?.requirePositivePrice()
        validateDiscountPrice(price, discountPrice)
        name?.let { if (it.isBlank()) throw ValidationException("Product name cannot be blank") }
        description?.let { if (it.isBlank()) throw ValidationException("Product description cannot be blank") }
        minOrderQuantity?.let { if (it < 1) throw ValidationException("minOrderQuantity must be positive") }
        weight?.let { if (it < 0.0) throw ValidationException("weight cannot be negative") }
        if (images.isNotEmpty()) {
            CatalogValidation.validateImageUrls(images, maxCount = CatalogValidation.MAX_PRODUCT_IMAGES)
        }
    }
}
