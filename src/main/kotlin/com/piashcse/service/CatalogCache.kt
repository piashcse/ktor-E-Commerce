package com.piashcse.service

/**
 * Central catalog cache invalidation. Product/variant/review/inventory writes
 * all invalidate the same derived feeds, so the patterns live in one place.
 */
object CatalogCache {
    private const val PRODUCTS = "products:.*"
    private const val RECOMMENDATIONS = "recommendations:.*"
    private const val USER_RECOMMENDATIONS_PREFIX = "recommendations:user:"

    suspend fun invalidate(cache: Cache = CacheService.cache) {
        cache.invalidatePattern(PRODUCTS)
        cache.invalidatePattern(RECOMMENDATIONS)
    }

    /** Cart/wishlist mutations only affect that customer's personalized feed. */
    suspend fun invalidateUserRecommendations(
        userId: String,
        cache: Cache = CacheService.cache,
    ) {
        cache.invalidatePattern("$USER_RECOMMENDATIONS_PREFIX$userId:.*")
    }
}
