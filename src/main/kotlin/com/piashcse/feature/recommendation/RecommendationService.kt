package com.piashcse.feature.recommendation

import com.piashcse.constants.ProductStatus
import com.piashcse.model.response.ProductResponse
import com.piashcse.service.Cache
import com.piashcse.service.CacheService
import com.piashcse.utils.extension.throwNotFound
import kotlinx.serialization.Serializable

@Serializable
data class RecommendationResponse(
    val strategy: String,
    val sourceProductId: String? = null,
    val items: List<ProductResponse>,
)

data class RecommendationCandidate(
    val productId: String,
    val score: Int,
    val totalSales: Int,
    val rating: Double,
)

/** Deterministic ranking so results are easy to test and explain. */
object RecommendationRanking {
    fun rank(
        candidates: List<RecommendationCandidate>,
        limit: Int,
    ): List<String> =
        candidates
            .distinctBy { it.productId }
            .sortedWith(
                compareByDescending<RecommendationCandidate> { it.score }
                    .thenByDescending { it.totalSales }
                    .thenByDescending { it.rating }
                    .thenBy { it.productId },
            ).take(limit.coerceIn(1, MAX_LIMIT))
            .map { it.productId }

    const val MAX_LIMIT = 50
}

class RecommendationService(
    private val repository: RecommendationRepository,
    private val cache: Cache = CacheService.cache,
) {
    private fun cappedLimit(limit: Int): Int = limit.coerceIn(1, RecommendationRanking.MAX_LIMIT)

    suspend fun related(
        productId: String,
        limit: Int,
    ): RecommendationResponse {
        val capped = cappedLimit(limit)
        return cached("recommendations:related:$productId:$capped") {
            val target = requireProduct(productId)
            val candidates = validProducts(repository.findByCategory(target.categoryId, productId))
            val ranked = rankCandidates(target, candidates, capped)
            val products = repository.loadResponses(ranked)
            if (products.isEmpty()) {
                fallbackResponse(productId, "related", capped, exclude = setOf(productId))
            } else {
                response("related", productId, products)
            }
        }
    }

    suspend fun alsoBought(
        productId: String,
        limit: Int,
    ): RecommendationResponse {
        val capped = cappedLimit(limit)
        return cached("recommendations:also-bought:$productId:$capped") {
            val target = requireProduct(productId)
            val orderIds = repository.orderIdsForProduct(target.id)
            val paidOrderIds = repository.paidOrderIds(orderIds)
            val counts = repository.coPurchaseCounts(paidOrderIds, target.id)
            val candidates = validProducts(repository.findByIds(counts.keys))
            val ranked =
                RecommendationRanking.rank(
                    candidates.map {
                        RecommendationCandidate(
                            productId = it.id,
                            score = counts[it.id] ?: 0,
                            totalSales = it.totalSales,
                            rating = it.rating,
                        )
                    },
                    capped,
                )
            val products = repository.loadResponses(ranked)
            if (products.isEmpty()) {
                related(productId, capped).copy(strategy = "also-bought")
            } else {
                response("also-bought", productId, products)
            }
        }
    }

    suspend fun personalized(
        userId: String,
        limit: Int,
    ): RecommendationResponse {
        val capped = cappedLimit(limit)
        return cached("recommendations:user:$userId:$capped") {
            val purchased = repository.purchasedProductIds(userId)
            val cartIds = repository.cartProductIds(userId)
            val wishlistIds = repository.wishlistProductIds(userId)
            val excluded = (purchased + cartIds + wishlistIds).filter { it.isNotBlank() }.toSet()
            val signalProducts =
                repository.findByIds(excluded).associateBy { it.id }
            val categoryWeights = mutableMapOf<String, Int>()
            val brandWeights = mutableMapOf<String, Int>()

            fun applySignals(
                ids: Set<String>,
                weight: Int,
            ) {
                ids.forEach { id ->
                    val signal = signalProducts[id] ?: return@forEach
                    categoryWeights.merge(signal.categoryId, weight, Int::plus)
                    signal.brandId?.let { brandWeights.merge(it, weight, Int::plus) }
                }
            }
            applySignals(purchased, PURCHASED_WEIGHT)
            applySignals(cartIds, CART_WEIGHT)
            applySignals(wishlistIds, WISHLIST_WEIGHT)
            val averageSignalPrice =
                signalProducts.values
                    .map { it.price }
                    .filter { it > 0.0 }
                    .takeIf { it.isNotEmpty() }
                    ?.average()

            val candidates =
                validProducts(repository.findByCategories(categoryWeights.keys))
                    .filterNot { it.id in excluded }
            val ranked =
                if (candidates.isEmpty()) {
                    emptyList()
                } else {
                    RecommendationRanking.rank(
                        candidates.map { candidate ->
                            val categoryScore = (categoryWeights[candidate.categoryId] ?: 0) * 10
                            val brandScore = (candidate.brandId?.let { brandWeights[it] } ?: 0) * 4
                            val priceScore =
                                if (averageSignalPrice != null &&
                                    candidate.price > 0.0 &&
                                    candidate.price >= averageSignalPrice * 0.75 &&
                                    candidate.price <= averageSignalPrice * 1.25
                                ) {
                                    2
                                } else {
                                    0
                                }
                            RecommendationCandidate(
                                productId = candidate.id,
                                score = categoryScore + brandScore + priceScore,
                                totalSales = candidate.totalSales,
                                rating = candidate.rating,
                            )
                        },
                        capped,
                    )
                }
            val products =
                if (ranked.isEmpty()) {
                    mutableListOf()
                } else {
                    repository.loadResponses(ranked).toMutableList()
                }
            if (products.size < capped) {
                val seen = excluded + products.map { it.id }
                products += bestSellerProducts(capped - products.size, excludeIds = seen)
            }
            if (products.isEmpty()) {
                response("best-sellers", null, emptyList())
            } else if (ranked.isEmpty()) {
                response("best-sellers", null, products)
            } else {
                response("personalized", null, products)
            }
        }
    }

    suspend fun bestSellers(limit: Int): RecommendationResponse {
        val capped = cappedLimit(limit)
        return cached("recommendations:best-sellers:$capped") {
            response("best-sellers", null, bestSellerProducts(capped, emptySet()))
        }
    }

    private suspend fun bestSellerProducts(
        limit: Int,
        excludeIds: Set<String>,
    ): List<ProductResponse> {
        val bounded = limit.coerceIn(1, RecommendationRanking.MAX_LIMIT)
        val ids = repository.bestSellers(bounded, excludeIds).map { it.id }
        return repository.loadResponses(ids)
    }

    private suspend fun requireProduct(productId: String): RecommendationProduct =
        repository.findActive(productId) ?: productId.throwNotFound("Product")

    private fun rankCandidates(
        target: RecommendationProduct,
        candidates: List<RecommendationProduct>,
        limit: Int,
    ): List<String> =
        RecommendationRanking.rank(
            candidates.map {
                RecommendationCandidate(
                    productId = it.id,
                    score = if (it.subCategoryId == target.subCategoryId) 2 else 1,
                    totalSales = it.totalSales,
                    rating = it.rating,
                )
            },
            limit,
        )

    private suspend fun fallbackResponse(
        productId: String,
        strategy: String,
        limit: Int,
        exclude: Set<String>,
    ): RecommendationResponse = response(strategy, productId, bestSellerProducts(limit, exclude))

    private suspend fun validProducts(products: List<RecommendationProduct>): List<RecommendationProduct> {
        val active = products.filter { it.status == ProductStatus.ACTIVE && it.deletedAt == null }
        val shopIds = active.mapNotNull { it.shopId }.distinct()
        if (shopIds.isEmpty()) return active
        val approved = repository.approvedShopIds(shopIds)
        return active.filter { product -> product.shopId == null || product.shopId in approved }
    }

    private fun response(
        strategy: String,
        productId: String?,
        products: List<ProductResponse>,
    ) = RecommendationResponse(strategy, productId, products)

    private suspend fun cached(
        key: String,
        block: suspend () -> RecommendationResponse,
    ): RecommendationResponse {
        cache.get<RecommendationResponse>(key)?.let { return it }
        return block().also { cache.set(key, it) }
    }

    private companion object {
        const val PURCHASED_WEIGHT = 3
        const val CART_WEIGHT = 2
        const val WISHLIST_WEIGHT = 1
    }
}
