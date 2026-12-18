package com.piashcse.model.request

import com.piashcse.constants.ProductStatus
import com.piashcse.feature.product.CatalogValidation
import com.piashcse.utils.validator.ValidationException
import com.piashcse.utils.validator.validateDiscountPrice
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import org.valiktor.functions.isGreaterThan
import org.valiktor.functions.isNotEmpty
import org.valiktor.functions.isNotNull
import org.valiktor.validate
import java.math.BigDecimal

@Serializable
data class ProductRequest(
    val categoryId: String,
    val subCategoryId: String? = null,
    val brandId: String? = null,
    val name: String,
    val description: String,
    val productCode: String? = null,
    val barcode: String? = null,
    val weight: Double? = null,
    val dimensions: String? = null,
    val minOrderQuantity: Int = 1,
    val stockQuantity: Int = 0,
    @Contextual val price: BigDecimal,
    @Contextual val discountPrice: BigDecimal? = null,
    val status: ProductStatus? = null,
    val videoLink: String? = null,
    val hotDeal: Boolean = false,
    val featured: Boolean = false,
    val freeShipping: Boolean = false,
    val images: List<String> = emptyList(),
    val isDigital: Boolean = false,
    val digitalAssetUrl: String? = null,
    val digitalFileName: String? = null,
) {
    init {
        validate(this) {
            validate(ProductRequest::categoryId).isNotNull().isNotEmpty()
            validate(ProductRequest::name).isNotNull().isNotEmpty()
            validate(ProductRequest::description).isNotNull().isNotEmpty()
            validate(ProductRequest::price).isNotNull().isGreaterThan(BigDecimal.ZERO)
            validate(ProductRequest::stockQuantity).isGreaterThan(-1)
            validate(ProductRequest::minOrderQuantity).isGreaterThan(0)
        }
        validateDiscountPrice(price, discountPrice)
        if (name.isBlank()) throw ValidationException("Product name cannot be blank")
        if (description.isBlank()) throw ValidationException("Product description cannot be blank")
        CatalogValidation.validateImageUrls(images, maxCount = CatalogValidation.MAX_PRODUCT_IMAGES)
    }
}
