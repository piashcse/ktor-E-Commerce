package com.piashcse.service

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
data class CachedTestDto(
    val id: String,
    val amount: Int,
    val tags: List<String> = emptyList(),
)

@Serializable
data class CachedTestBox<T>(
    val items: List<T>,
)

private class FakeRedisCommands(
    val store: MutableMap<String, String> = ConcurrentHashMap(),
) : RedisCacheCommands {
    private val failing = AtomicBoolean(false)
    val closed = AtomicBoolean(false)

    fun setFailing(value: Boolean) = failing.set(value)

    private fun check() {
        if (failing.get()) throw IOException("simulated Redis outage")
    }

    override fun ping(): String? {
        check()
        return "PONG"
    }

    override fun get(key: String): String? {
        check()
        return store[key]
    }

    override fun setex(
        key: String,
        seconds: Long,
        value: String,
    ) {
        check()
        store[key] = value
    }

    override fun del(vararg keys: String): Long {
        check()
        var removed = 0L
        keys.forEach { key ->
            if (store.remove(key) != null) removed += 1
        }
        return removed
    }

    override fun scanKeys(pattern: String): List<String> {
        check()
        val prefix = pattern.removeSuffix("*")
        return store.keys.filter { if (pattern.endsWith("*")) it.startsWith(prefix) else it == pattern }
    }

    override fun close() {
        closed.set(true)
    }
}

class CacheSerializationTest {
    @Test
    fun `memory cache round trips arbitrary DTOs and collections`() =
        runBlocking {
            val cache = MemoryCache()
            val dto = CachedTestDto("p-1", 42, listOf("a", "b"))
            cache.set("dto", dto, 60)
            assertEquals(dto, cache.get<CachedTestDto>("dto"))

            val box = CachedTestBox(listOf("x", "y"))
            cache.set("box", box)
            assertEquals(box, cache.get<CachedTestBox<String>>("box"))

            cache.set("set", setOf("a", "b"))
            assertEquals(setOf("a", "b"), cache.get<Set<String>>("set"))

            cache.set("empty-set", emptySet<String>())
            assertEquals(emptySet<String>(), cache.get<Set<String>>("empty-set"))

            cache.set("list", listOf("x", "y"))
            assertEquals(listOf("x", "y"), cache.get<List<String>>("list"))

            cache.set("int", 7)
            assertEquals(7, cache.get<Int>("int"))
            cache.set("flag", true)
            assertEquals(true, cache.get<Boolean>("flag"))
        }

    @Test
    fun `explicit serializer overload round trips arbitrary DTO`() =
        runBlocking {
            val cache = MemoryCache()
            val dto = CachedTestDto("explicit", 1, listOf("tag"))
            cache.set("explicit", dto, CachedTestDto.serializer(), 60)
            assertEquals(dto, cache.get("explicit", CachedTestDto.serializer()))
        }

    @Test
    fun `corrupt cached payload is treated as a miss`() =
        runBlocking {
            val cache = MemoryCache()
            cache.setPayload("bad", "v2|kotlin.Int|not-json", 60)
            assertNull(cache.get<Int>("bad"))
            assertNull(cache.getPayload("bad"))
        }

    @Test
    fun `redis cache stores typed json and degrades to local fallback on failures`() =
        runBlocking {
            val fake = FakeRedisCommands()
            val cache = RedisCache(fake, 300, "test:")
            val dto = CachedTestDto("redis-1", 99, listOf("json"))

            cache.set("dto", dto, 60)
            assertEquals(dto, cache.get<CachedTestDto>("dto"))
            assertTrue(fake.store.getValue("test:dto").startsWith("v2|"))

            cache.set("products:1", "one")
            cache.set("products:2", "two")
            cache.set("orders:1", "order")
            cache.invalidatePattern("products:.*")
            assertNull(cache.get<String>("products:1"))
            assertNull(cache.get<String>("products:2"))
            assertEquals("order", cache.get<String>("orders:1"))

            val fallbacksBefore = AppMetrics.cacheFallbacks.count()
            fake.setFailing(true)
            cache.set("outage", dto, 60)
            assertEquals(dto, cache.get<CachedTestDto>("outage"))
            cache.invalidate("dto")
            cache.invalidatePattern("products:.*")
            assertTrue(AppMetrics.cacheFallbacks.count() >= fallbacksBefore + 2)

            fake.setFailing(false)
            fake.store.remove("test:outage")
            cache.set("recovered", dto, 60)
            assertEquals(dto, cache.get<CachedTestDto>("recovered"))

            cache.close()
            assertTrue(fake.closed.get())
        }
}
