package com.piashcse.service

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
data class RedisIntegrationDto(
    val id: String,
    val values: List<String>,
)

/**
 * Opt-in real-Redis check. CI sets `TEST_REDIS_URL` with a Redis service; local
 * runs skip when no URL is present (unit fallback tests always run).
 */
class RedisCacheIntegrationTest {
    @Test
    fun `redis cache round trips typed json and closes cleanly`() =
        runBlocking {
            val url =
                System.getenv("TEST_REDIS_URL")?.takeIf { it.isNotBlank() }
                    ?: System.getenv("REDIS_URL")?.takeIf { it.isNotBlank() }
                    ?: return@runBlocking
            val cache = RedisCache(url, keyPrefix = "ktor-ecom-test-${UUID.randomUUID()}:")
            try {
                assertTrue(cache.pingOrNull())
                val dto = RedisIntegrationDto("r-1", listOf("a", "b"))
                cache.set("dto", dto, 30)
                assertEquals(dto, cache.get<RedisIntegrationDto>("dto"))
                cache.invalidate("dto")
                assertNull(cache.get<RedisIntegrationDto>("dto"))
                cache.set("pattern:1", "v1")
                cache.invalidatePattern("pattern:.*")
                assertNull(cache.get<String>("pattern:1"))
            } finally {
                cache.close()
            }
        }
}
