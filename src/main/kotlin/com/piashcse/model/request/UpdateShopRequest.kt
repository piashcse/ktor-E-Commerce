package com.piashcse.model.request

import com.piashcse.feature.product.CatalogValidation
import com.piashcse.utils.validator.ValidationException
import kotlinx.serialization.Serializable

@Serializable
data class UpdateShopRequest(
    val name: String? = null,
    val description: String? = null,
    val address: String? = null,
    val phone: String? = null,
    val email: String? = null,
    val logo: String? = null,
    val coverImage: String? = null,
) {
    init {
        name?.let { if (it.isBlank()) throw ValidationException("Shop name cannot be blank") }
        logo?.let { CatalogValidation.validateImageUrl(it, "logo") }
        coverImage?.let { CatalogValidation.validateImageUrl(it, "coverImage") }
    }
}
