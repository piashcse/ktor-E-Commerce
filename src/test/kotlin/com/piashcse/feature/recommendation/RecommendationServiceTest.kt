package com.piashcse.feature.recommendation

import com.piashcse.constants.ProductStatus
import com.piashcse.model.response.ProductResponse
import com.piashcse.service.MemoryCache
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecommendationServiceTest {
    private fun product(
        id: String,
        categoryId: String = "cat-1",
        brandId: String? = "brand-1",
        price: Double = 10.0,
    ) = RecommendationProduct(
        id = id,
        categoryId = categoryId,
        subCategoryId = null,
        brandId = brandId,
        price = price,
        totalSales = 5,
        rating = 4.0,
        bestSeller = false,
        shopId = "shop-1",
        status = ProductStatus.ACTIVE,
        deletedAt = null,
    )

    private fun response(id: String) =
        ProductResponse(
            id = id,
            categoryId = "cat-1",
            subCategoryId = null,
            brandId = "brand-1",
            name = "Product $id",
            description = "Desc",
            minOrderQuantity = 1,
            price = "10.00",
            discountPrice = null,
            videoLink = null,
            hotDeal = false,
            featured = false,
            images = emptyList(),
            status = ProductStatus.ACTIVE,
        )

    @Test
    fun `personalized backfill excludes purchased cart and wishlist items`() =
        runBlocking {
            val repository = mockk<RecommendationRepository>()
            coEvery { repository.purchasedProductIds("u") } returns setOf("bought")
            coEvery { repository.cartProductIds("u") } returns setOf("in-cart")
            coEvery { repository.wishlistProductIds("u") } returns setOf("saved")
            coEvery { repository.findByIds(any()) } returns listOf(product("bought"))
            coEvery { repository.findByCategories(any()) } returns emptyList()
            val excludeSlot = slot<Collection<String>>()
            coEvery { repository.bestSellers(any(), capture(excludeSlot)) } returns listOf(product("fresh"))
            coEvery { repository.loadResponses(listOf("fresh")) } returns listOf(response("fresh"))

            val service = RecommendationService(repository, MemoryCache())
            val result = service.personalized("u", 5)

            assertEquals(listOf("fresh"), result.items.map { it.id })
            assertTrue(excludeSlot.captured.containsAll(listOf("bought", "in-cart", "saved")))
            coVerify(exactly = 1) { repository.bestSellers(5, any()) }
        }

    @Test
    fun `personalized limit is clamped and cache keys use normalized limit`() =
        runBlocking {
            val repository = mockk<RecommendationRepository>(relaxed = true)
            coEvery { repository.purchasedProductIds("u2") } returns emptySet()
            coEvery { repository.cartProductIds("u2") } returns emptySet()
            coEvery { repository.wishlistProductIds("u2") } returns emptySet()
            coEvery { repository.findByIds(any()) } returns emptyList()
            coEvery { repository.bestSellers(any(), any()) } returns emptyList()
            coEvery { repository.loadResponses(any()) } returns emptyList()

            val cache = MemoryCache()
            val service = RecommendationService(repository, cache)
            service.personalized("u2", 999)
            service.personalized("u2", 999)

            coVerify(exactly = 1) { repository.bestSellers(50, any()) }
        }
}
