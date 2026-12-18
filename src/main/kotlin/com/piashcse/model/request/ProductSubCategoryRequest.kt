package com.piashcse.model.request

import com.piashcse.feature.product.CatalogValidation
import com.piashcse.utils.extension.requireValidName
import kotlinx.serialization.Serializable
import org.valiktor.functions.isNotEmpty
import org.valiktor.functions.isNotNull
import org.valiktor.validate

@Serializable
data class ProductSubCategoryRequest(
    val categoryId: String,
    val name: String,
    val image: String? = null,
) {
    init {
        validate(this) {
            validate(ProductSubCategoryRequest::categoryId).isNotNull().isNotEmpty()
            validate(ProductSubCategoryRequest::name).isNotNull().isNotEmpty()
        }
        name.requireValidName("Subcategory")
        image?.let { CatalogValidation.validateImageUrl(it, "image") }
    }
}
