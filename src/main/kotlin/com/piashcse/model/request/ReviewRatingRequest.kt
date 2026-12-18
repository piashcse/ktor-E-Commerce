package com.piashcse.model.request

import com.piashcse.feature.product.CatalogValidation
import com.piashcse.utils.validator.FieldValidationException
import com.piashcse.utils.validator.FieldViolation
import kotlinx.serialization.Serializable
import org.valiktor.functions.isBetween
import org.valiktor.functions.isNotEmpty
import org.valiktor.functions.isNotNull
import org.valiktor.validate

@Serializable
data class ReviewRatingRequest(
    val productId: String,
    val reviewText: String,
    val rating: Int,
    val images: List<String> = emptyList(),
    val title: String? = null,
) {
    init {
        validate(this) {
            validate(ReviewRatingRequest::productId).isNotNull().isNotEmpty()
            validate(ReviewRatingRequest::reviewText).isNotNull().isNotEmpty()
            validate(ReviewRatingRequest::rating).isNotNull().isBetween(1, 5)
        }
        val violations =
            buildList {
                if (reviewText.isBlank()) {
                    add(FieldViolation("reviewText", "Review text must not be blank"))
                }
                if (reviewText.length > MAX_REVIEW_TEXT_LENGTH) {
                    add(FieldViolation("reviewText", "Review text must be at most $MAX_REVIEW_TEXT_LENGTH characters"))
                }
                if (title != null) {
                    if (title.isBlank()) add(FieldViolation("title", "Title must not be blank"))
                    if (title.length > MAX_TITLE_LENGTH) {
                        add(FieldViolation("title", "Title must be at most $MAX_TITLE_LENGTH characters"))
                    }
                }
                if (images.size > MAX_IMAGES) {
                    add(FieldViolation("images", "At most $MAX_IMAGES images are allowed"))
                }
                images.forEachIndexed { index, url ->
                    if (url.isBlank()) {
                        add(FieldViolation("images", "Image URLs must not be blank"))
                    } else {
                        val error =
                            runCatching { CatalogValidation.validateImageUrl(url, "images[$index]") }
                                .exceptionOrNull()
                        if (error != null) {
                            add(FieldViolation("images", error.message ?: "Invalid image URL"))
                        }
                    }
                }
            }
        if (violations.isNotEmpty()) throw FieldValidationException(violations)
    }

    companion object {
        const val MAX_IMAGES = 8
        const val MAX_REVIEW_TEXT_LENGTH = 500
        const val MAX_TITLE_LENGTH = 200
    }
}
