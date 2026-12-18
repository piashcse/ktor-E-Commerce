package com.piashcse.feature.review_rating

import com.piashcse.constants.ReviewStatus
import com.piashcse.feature.product.CatalogValidation
import com.piashcse.model.request.ReviewRatingRequest
import com.piashcse.utils.validator.FieldValidationException
import com.piashcse.utils.validator.FieldViolation
import io.ktor.server.request.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable

@Serializable
data class ReviewImagesRequest(
    val images: List<String>,
) {
    init {
        val violations =
            buildList {
                if (images.size > ReviewRatingRequest.MAX_IMAGES) {
                    add(FieldViolation("images", "At most ${ReviewRatingRequest.MAX_IMAGES} images are allowed"))
                }
                images.forEachIndexed { index, url ->
                    if (url.isBlank()) {
                        add(FieldViolation("images", "Image URLs must not be blank"))
                    } else {
                        runCatching { CatalogValidation.validateImageUrl(url, "images[$index]") }
                            .exceptionOrNull()
                            ?.let { add(FieldViolation("images", it.message ?: "Invalid image URL")) }
                    }
                }
            }
        if (violations.isNotEmpty()) throw FieldValidationException(violations)
    }
}

@Serializable
data class ReviewUpdateRequest(
    val review: String,
    val rating: Int,
    val title: String? = null,
)

@Serializable
data class ReviewModerationRequest(
    val status: ReviewStatus,
    val reason: String? = null,
)
