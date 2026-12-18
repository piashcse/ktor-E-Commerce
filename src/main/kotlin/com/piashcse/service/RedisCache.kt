package com.piashcse.service

import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.ScanArgs
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.sync.RedisCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Minimal command surface needed by [RedisCache]; allows failure-injection tests. */
internal interface RedisCacheCommands : AutoCloseable {
    fun ping(): String?

    fun get(key: String): String?

    fun setex(
        key: String,
        seconds: Long,
        value: String,
    )

    fun del(vararg keys: String): Long

    fun scanKeys(pattern: String): List<String>

    override fun close()
}

private class LettuceRedisCacheCommands(
    redisUrl: String,
) : RedisCacheCommands {
    private val client =
        RedisClient.create(
            RedisURI.create(redisUrl).apply { timeout = Duration.ofSeconds(2) },
        )
    private val connection: StatefulRedisConnection<String, String> = client.connect()
    private val commands: RedisCommands<String, String> = connection.sync()

    override fun ping(): String? = commands.ping()

    override fun get(key: String): String? = commands.get(key)

    override fun setex(
        key: String,
        seconds: Long,
        value: String,
    ) {
        commands.setex(key, seconds, value)
    }

    override fun del(vararg keys: String): Long = if (keys.isEmpty()) 0 else commands.del(*keys)

    override fun scanKeys(pattern: String): List<String> {
        val keys = mutableSetOf<String>()
        var cursor = commands.scan(ScanArgs.Builder.matches(pattern).limit(500))
        while (true) {
            keys += cursor.keys
            if (cursor.isFinished) break
            cursor = commands.scan(cursor, ScanArgs.Builder.matches(pattern).limit(500))
        }
        return keys.toList()
    }

    override fun close() {
        runCatching { connection.close() }
        runCatching { client.shutdown() }
    }
}

/**
 * Optional Redis-backed [Cache] for multi-instance deployments.
 *
 * Values are stored as versioned JSON with a type descriptor so arbitrary
 * `@Serializable` DTOs round-trip without Java deserialization. Every command
 * degrades to an in-process [MemoryCache] on Redis failures and records cache
 * fallback/error metrics.
 */
class RedisCache internal constructor(
    private val commands: RedisCacheCommands,
    private val defaultTtlSeconds: Long,
    private val keyPrefix: String,
) : Cache {
    constructor(
        redisUrl: String,
        defaultTtlSeconds: Long = 300,
        keyPrefix: String = "ktor-ecom:",
    ) : this(LettuceRedisCacheCommands(redisUrl), defaultTtlSeconds, keyPrefix)

    private val log = LoggerFactory.getLogger(RedisCache::class.java)
    private val fallback = MemoryCache(defaultTtlSeconds = defaultTtlSeconds)
    private val closed = AtomicBoolean(false)
    private val lastFailureLogAt = AtomicLong(0)

    fun ping(): String = commands.ping() ?: error("Redis PING returned no response")

    suspend fun pingOrNull(): Boolean =
        try {
            withTimeoutOrNull(1_000) {
                withContext(Dispatchers.IO) { commands.ping() != null }
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logFailure("ping", e)
            false
        }

    override suspend fun getPayload(key: String): String? =
        try {
            withContext(Dispatchers.IO) { commands.get(keyPrefix + key) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            recordFailure(key, "get", e)
            fallback.getPayload(key)
        }

    override suspend fun setPayload(
        key: String,
        payload: String,
        ttlSeconds: Long,
    ) {
        val ttl = if (ttlSeconds > 0) ttlSeconds else defaultTtlSeconds
        try {
            withContext(Dispatchers.IO) { commands.setex(keyPrefix + key, ttl, payload) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            recordFailure(key, "set", e)
            fallback.setPayload(key, payload, ttlSeconds)
        }
    }

    override suspend fun invalidate(key: String) {
        try {
            withContext(Dispatchers.IO) { commands.del(keyPrefix + key) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            recordFailure(key, "invalidate", e)
        } finally {
            fallback.invalidate(key)
        }
    }

    @Suppress("SpreadOperator")
    override suspend fun invalidatePattern(pattern: String) {
        try {
            withContext(Dispatchers.IO) {
                val regex = pattern.toRegex()
                val glob = pattern.replace(".*", "*")
                val matching =
                    commands
                        .scanKeys(keyPrefix + glob)
                        .filter { it.removePrefix(keyPrefix).matches(regex) }
                if (matching.isNotEmpty()) commands.del(*matching.toTypedArray())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            recordFailure(pattern, "invalidatePattern", e)
        } finally {
            fallback.invalidatePattern(pattern)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { commands.close() }.onFailure { log.warn("Failed to close Redis cache client", it) }
        fallback.close()
    }

    private suspend fun recordFailure(
        key: String,
        operation: String,
        error: Throwable,
    ) {
        AppMetrics.cacheErrors.increment()
        AppMetrics.cacheFallbacks.increment()
        logFailure("$operation (key=$key)", error)
    }

    private fun logFailure(
        operation: String,
        error: Throwable,
    ) {
        val now = System.currentTimeMillis()
        val last = lastFailureLogAt.get()
        if (now - last >= 30_000 && lastFailureLogAt.compareAndSet(last, now)) {
            log.warn("Redis cache $operation failed; using local fallback: ${error.message}", error)
        } else if (log.isDebugEnabled) {
            log.debug("Redis cache $operation failed: ${error.message}")
        }
    }
}
