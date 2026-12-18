package com.piashcse.model.request

import com.piashcse.utils.validator.ValidationException
import kotlinx.serialization.Serializable
import org.valiktor.functions.isNotEmpty
import org.valiktor.functions.isNotNull
import org.valiktor.validate

@Serializable
data class ProductSearchRequest(
    val limit: Int = 20,
    val offset: Int = 0,
    val name: String,
    val maxPrice: Double? = null,
    val minPrice: Double? = null,
    val categoryId: String? = null,
    val subCategoryId: String? = null,
    val brandId: String? = null,
    val sortBy: String? = "relevance",
    val sortOrder: String? = "desc",
    val useFuzzy: Boolean? = true,
    val inStockOnly: Boolean? = null,
    val minRating: Double? = null,
) {
    init {
        validate(this) {
            validate(ProductSearchRequest::limit).isNotNull()
            validate(ProductSearchRequest::offset).isNotNull()
            validate(ProductSearchRequest::name).isNotNull().isNotEmpty()
        }
        if (name.isBlank()) throw ValidationException("Search name cannot be blank")
        if (limit !in 1..100) throw ValidationException("limit must be between 1 and 100")
        if (offset < 0) throw ValidationException("offset cannot be negative")
        if (minPrice != null && minPrice < 0) throw ValidationException("minPrice cannot be negative")
        if (maxPrice != null && maxPrice < 0) throw ValidationException("maxPrice cannot be negative")
        if (minPrice != null && maxPrice != null && minPrice > maxPrice) {
            throw ValidationException("minPrice cannot be greater than maxPrice")
        }
        if (minRating != null && (minRating < 0 || minRating > 5)) {
            throw ValidationException("minRating must be between 0 and 5")
        }
        val sort = sortBy?.lowercase() ?: "relevance"
        if (sort !in ALLOWED_SORT_VALUES) {
            throw ValidationException("sortBy must be one of: ${ALLOWED_SORT_VALUES.joinToString(", ")}")
        }
        val order = sortOrder?.lowercase() ?: "desc"
        if (order !in listOf("asc", "desc")) {
            throw ValidationException("sortOrder must be asc or desc")
        }
    }

    companion object {
        val ALLOWED_SORT_VALUES = setOf("relevance", "price", "name", "createdat", "created_at", "newest", "best-selling", "top-rated")
    }
}
