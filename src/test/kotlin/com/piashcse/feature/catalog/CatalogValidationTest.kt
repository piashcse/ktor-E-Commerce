package com.piashcse.feature.catalog

import com.piashcse.feature.product.CatalogValidation
import com.piashcse.model.request.NameRequest
import com.piashcse.model.request.ProductRequest
import com.piashcse.model.request.ProductSearchRequest
import com.piashcse.model.request.ProductSubCategoryRequest
import com.piashcse.model.request.ReviewRatingRequest
import com.piashcse.model.request.ShopRequest
import com.piashcse.model.request.UpdateProductRequest
import com.piashcse.model.request.UpdateShopRequest
import com.piashcse.utils.validator.FieldValidationException
import com.piashcse.utils.validator.ValidationException
import org.valiktor.ConstraintViolationException
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CatalogValidationTest {
    @Test
    fun `NameRequest accepts non-blank name`() {
        assertEquals("Nike", NameRequest("Nike").name)
    }

    @Test
    fun `NameRequest rejects blank name`() {
        assertFailsWith<ConstraintViolationException> { NameRequest("") }
    }

    @Test
    fun `ShopRequest accepts valid payload`() {
        val req =
            ShopRequest(
                name = "Tech Store",
                categoryId = "scat-1",
                description = null,
                address = null,
                phone = null,
                email = null,
                logo = null,
                coverImage = null,
            )
        assertEquals("Tech Store", req.name)
    }

    @Test
    fun `ShopRequest rejects blank name`() {
        assertFailsWith<ConstraintViolationException> {
            ShopRequest(
                name = "",
                categoryId = "scat-1",
                description = null,
                address = null,
                phone = null,
                email = null,
                logo = null,
                coverImage = null,
            )
        }
    }

    @Test
    fun `ShopRequest rejects blank categoryId`() {
        assertFailsWith<ConstraintViolationException> {
            ShopRequest(
                name = "Tech Store",
                categoryId = "",
                description = null,
                address = null,
                phone = null,
                email = null,
                logo = null,
                coverImage = null,
            )
        }
    }

    @Test
    fun `UpdateShopRequest allows all-null partial update`() {
        assertEquals(null, UpdateShopRequest().name)
    }

    @Test
    fun `ProductSubCategoryRequest accepts valid payload`() {
        assertEquals("Phones", ProductSubCategoryRequest(categoryId = "cat-1", name = "Phones").name)
    }

    @Test
    fun `ProductSubCategoryRequest rejects blank fields`() {
        assertFailsWith<ConstraintViolationException> { ProductSubCategoryRequest(categoryId = "", name = "Phones") }
        assertFailsWith<ConstraintViolationException> { ProductSubCategoryRequest(categoryId = "cat-1", name = "") }
    }

    private fun validProductRequest() =
        ProductRequest(
            categoryId = "cat-1",
            subCategoryId = "sub-1",
            brandId = "brand-1",
            name = "Phone",
            description = "Nice phone",
            productCode = "P1",
            stockQuantity = 5,
            price =
                BigDecimal(
                    "99.99",
                ),
            discountPrice = BigDecimal("79.99"),
            status = com.piashcse.constants.ProductStatus.ACTIVE,
            videoLink = null,
            hotDeal = false,
            featured = true,
            freeShipping = true,
            images = listOf("img1.jpg"),
        )

    @Test
    fun `ProductRequest accepts valid payload`() {
        assertEquals("Phone", validProductRequest().name)
    }

    @Test
    fun `ProductRequest rejects blank name`() {
        assertFailsWith<ConstraintViolationException> { validProductRequest().copy(name = "") }
    }

    @Test
    fun `ProductRequest rejects blank description`() {
        assertFailsWith<ConstraintViolationException> { validProductRequest().copy(description = "") }
    }

    @Test
    fun `ProductRequest rejects blank categoryId`() {
        assertFailsWith<ConstraintViolationException> { validProductRequest().copy(categoryId = "") }
    }

    @Test
    fun `ProductRequest rejects non-positive price`() {
        assertFailsWith<ConstraintViolationException> { validProductRequest().copy(price = BigDecimal.ZERO) }
        assertFailsWith<ConstraintViolationException> { validProductRequest().copy(price = BigDecimal("-5.00")) }
    }

    @Test
    fun `UpdateProductRequest accepts partial update`() {
        val req =
            UpdateProductRequest(
                categoryId = null,
                subCategoryId = null,
                brandId = null,
                name = "Phone Pro",
                description = null,
                price = BigDecimal("109.99"),
                discountPrice = null,
                status = null,
                videoLink = null,
                hotDeal = null,
                featured = null,
                freeShipping = null,
                images = emptyList(),
            )
        assertEquals("Phone Pro", req.name)
    }

    @Test
    fun `ReviewRatingRequest accepts valid payload`() {
        assertEquals(5, ReviewRatingRequest(productId = "prod-1", reviewText = "Great", rating = 5).rating)
    }

    @Test
    fun `ReviewRatingRequest rejects out-of-range rating`() {
        assertFailsWith<ConstraintViolationException> {
            ReviewRatingRequest(productId = "prod-1", reviewText = "Great", rating = 0)
        }
        assertFailsWith<ConstraintViolationException> {
            ReviewRatingRequest(productId = "prod-1", reviewText = "Great", rating = 6)
        }
    }

    @Test
    fun `ReviewRatingRequest rejects blank fields`() {
        assertFailsWith<ConstraintViolationException> {
            ReviewRatingRequest(productId = "", reviewText = "Great", rating = 5)
        }
        assertFailsWith<ConstraintViolationException> {
            ReviewRatingRequest(productId = "prod-1", reviewText = "", rating = 5)
        }
    }

    @Test
    fun `ProductSearchRequest accepts valid payload`() {
        val req = ProductSearchRequest(limit = 10, offset = 0, name = "phone", maxPrice = null, minPrice = null, categoryId = null)
        assertEquals("phone", req.name)
    }

    @Test
    fun `ProductSearchRequest rejects blank name`() {
        assertFailsWith<ConstraintViolationException> {
            ProductSearchRequest(limit = 10, offset = 0, name = "", maxPrice = null, minPrice = null, categoryId = null)
        }
    }

    @Test
    fun `ProductRequest rejects unsafe image URLs and too many images`() {
        assertFailsWith<ValidationException> {
            validProductRequest().copy(images = listOf("javascript:alert(1)"))
        }
        assertFailsWith<ValidationException> {
            validProductRequest().copy(images = List(CatalogValidation.MAX_PRODUCT_IMAGES + 1) { "img-$it.jpg" })
        }
    }

    @Test
    fun `UpdateProductRequest supports clearing nullable fields`() {
        val req =
            UpdateProductRequest(
                clearSubCategoryId = true,
                clearBrandId = true,
                clearBarcode = true,
                clearWeight = true,
                clearDimensions = true,
                clearVideoLink = true,
                clearDigitalAssetUrl = true,
                clearDigitalFileName = true,
            )
        assertEquals(true, req.clearSubCategoryId)
        assertEquals(true, req.clearBrandId)
    }

    @Test
    fun `ProductSearchRequest validates bounds and sort values`() {
        assertFailsWith<ValidationException> {
            ProductSearchRequest(limit = 0, name = "phone")
        }
        assertFailsWith<ValidationException> {
            ProductSearchRequest(limit = 10, name = "phone", sortBy = "bogus")
        }
        assertFailsWith<ValidationException> {
            ProductSearchRequest(limit = 10, name = "phone", minPrice = 10.0, maxPrice = 5.0)
        }
        assertFailsWith<ValidationException> {
            ProductSearchRequest(limit = 10, name = "phone", minRating = 6.0)
        }
        val req =
            ProductSearchRequest(
                limit = 20,
                name = "phone",
                subCategoryId = "sub-1",
                sortBy = "createdAt",
                sortOrder = "asc",
            )
        assertEquals("sub-1", req.subCategoryId)
    }

    @Test
    fun `ReviewRatingRequest validates title and image URLs`() {
        val review =
            ReviewRatingRequest(
                productId = "prod-1",
                reviewText = "Great",
                rating = 5,
                title = "Nice",
                images = listOf("/uploads/review-images/a.png"),
            )
        assertEquals("Nice", review.title)
        assertFailsWith<FieldValidationException> {
            ReviewRatingRequest(productId = "prod-1", reviewText = "Great", rating = 5, images = listOf("javascript:alert(1)"))
        }
        assertFailsWith<FieldValidationException> {
            ReviewRatingRequest(productId = "prod-1", reviewText = "Great", rating = 5, title = "x".repeat(201))
        }
    }

    @Test
    fun `ProductSubCategoryRequest validates optional image`() {
        assertEquals(
            "/uploads/category-images/a.png",
            ProductSubCategoryRequest(categoryId = "cat-1", name = "Phones", image = "/uploads/category-images/a.png").image,
        )
        assertFailsWith<ValidationException> {
            ProductSubCategoryRequest(categoryId = "cat-1", name = "Phones", image = "javascript:alert(1)")
        }
    }

    @Test
    fun `seo slug is deterministic and url safe`() {
        assertEquals("smart-watch-prod-1", CatalogValidation.seoSlug("Smart Watch", "prod-1"))
        assertEquals("item-x", CatalogValidation.seoSlug("!!!", "x"))
    }
}
