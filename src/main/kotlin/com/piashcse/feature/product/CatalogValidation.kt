package com.piashcse.feature.product

import com.piashcse.utils.validator.ValidationException

/**
 * Shared catalog input validation used by product, variant, category and
 * review write paths. Image URLs accept absolute http(s) URLs, site-relative
 * paths (the upload service returns `/uploads/...`) or safe file names.
 */
object CatalogValidation {
    const val MAX_PRODUCT_IMAGES = 10
    const val MAX_IMAGE_URL_LENGTH = 500

    private val SAFE_RELATIVE_NAME = Regex("^[A-Za-z0-9._/-]+$")
    private val SLUG_NON_ALNUM = Regex("[^a-z0-9]+")

    fun validateImageUrl(
        url: String,
        fieldName: String = "imageUrl",
    ) {
        if (url.isBlank()) throw ValidationException("$fieldName must not be blank")
        if (url.length > MAX_IMAGE_URL_LENGTH) {
            throw ValidationException("$fieldName must be at most $MAX_IMAGE_URL_LENGTH characters")
        }
        val hasUnsafeChar =
            url.any { it.code < 0x20 || it.code == 0x7f || it.isWhitespace() } || url.contains("..")
        if (hasUnsafeChar) {
            throw ValidationException("$fieldName is not a valid image URL")
        }
        val lower = url.lowercase()
        val isHttp = lower.startsWith("http://") || lower.startsWith("https://")
        if (isHttp) {
            val remainder = url.substringAfter("://")
            if (remainder.isBlank() || remainder.startsWith("/")) {
                throw ValidationException("$fieldName is not a valid image URL")
            }
            return
        }
        if (url.startsWith("/") || SAFE_RELATIVE_NAME.matches(url)) return
        throw ValidationException("$fieldName must be an http(s) URL, absolute path or safe relative file name")
    }

    fun validateImageUrls(
        urls: List<String>,
        fieldName: String = "images",
        maxCount: Int = MAX_PRODUCT_IMAGES,
    ) {
        if (urls.size > maxCount) throw ValidationException("At most $maxCount images are allowed")
        urls.forEachIndexed { index, url -> validateImageUrl(url, "$fieldName[$index]") }
    }

    /** Deterministic, URL-safe slug derived from a display name and entity id. */
    fun seoSlug(
        name: String,
        id: String,
    ): String {
        val base =
            name
                .lowercase()
                .trim()
                .replace(SLUG_NON_ALNUM, "-")
                .trim('-')
                .ifBlank { "item" }
        return "$base-$id"
    }
}
