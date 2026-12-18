package com.piashcse.model.response

import kotlinx.serialization.Serializable

@Serializable
data class ShopCategoryResponse(
    val id: String,
    val name: String,
    val slug: String? = null,
)
