package com.piashcse.feature.product

import com.piashcse.constants.ProductStatus
import kotlinx.serialization.Serializable

/** Admin-only merchandising and moderation fields for a product. */
@Serializable
data class ProductCurationRequest(
    val hotDeal: Boolean? = null,
    val featured: Boolean? = null,
    val bestSeller: Boolean? = null,
    val status: ProductStatus? = null,
)
