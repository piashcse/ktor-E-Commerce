package com.piashcse.service

import com.piashcse.config.DotEnv
import com.piashcse.utils.common.AppClock
import io.ktor.server.plugins.ratelimit.RateLimiter
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.sync.RedisCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

/**
 * Fixed-window rate limiter shared through Redis, used when `REDIS_URL` is set.
 * Falls back to an in-process limiter per key if Redis is unavailable so a cache
 * outage degrades to single-instance limits instead of failing requests.
 */
class RedisRateLimiter(
    private val zone: String,
    private val key: String,
    private val limit: Int,
    private val refillMillis: Long,
) : RateLimiter {
    private val log = LoggerFactory.getLogger(RedisRateLimiter::class.java)
    private val fallback = ConcurrentHashMap<String, RateLimiter>()

    companion object {
        private const val INCR_WITH_TTL_SCRIPT =
            "local used = redis.call('INCRBY', KEYS[1], ARGV[1]); " +
                "if used == tonumber(ARGV[1]) then redis.call('PEXPIRE', KEYS[1], ARGV[2]) end; " +
                "return used"
    }

    override suspend fun tryConsume(tokens: Int): RateLimiter.State {
        val commands = RedisRateLimitClient.commands()
        if (commands == null) return fallbackLimiter().useFallback(tokens)

        val now = AppClock.now().toEpochMilli()
        val window = now / refillMillis
        val redisKey = "ratelimit:$zone:$key:$window"
        return try {
            val count =
                withContext(Dispatchers.IO) {
                    commands.eval<Long>(
                        INCR_WITH_TTL_SCRIPT,
                        ScriptOutputType.INTEGER,
                        arrayOf(redisKey),
                        tokens.toString(),
                        refillMillis.toString(),
                    )
                }
            val refillAt = (window + 1) * refillMillis
            if (count <= limit) {
                RateLimiter.State.Available(
                    remainingTokens = (limit - count).toInt().coerceAtLeast(0),
                    limit = limit,
                    refillAtTimeMillis = refillAt,
                )
            } else {
                RateLimiter.State.Exhausted((refillAt - now).coerceAtLeast(1).milliseconds)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.warn("Redis rate limit failed for zone '$zone'; using in-process fallback", e)
            RedisRateLimitClient.markBroken()
            fallbackLimiter().useFallback(tokens)
        }
    }

    private suspend fun RateLimiter.useFallback(tokens: Int): RateLimiter.State {
        AppMetrics.rateLimitFallbacks.increment()
        return tryConsume(tokens)
    }

    private fun fallbackLimiter(): RateLimiter =
        fallback.computeIfAbsent(key) {
            RateLimiter.default(
                limit = limit,
                refillPeriod = refillMillis.milliseconds,
                clock = { AppClock.now().toEpochMilli() },
            )
        }
}

/** One shared, reconnecting Lettuce connection for all rate-limit zones. */
internal object RedisRateLimitClient {
    private const val RECONNECT_BACKOFF_MS = 30_000L
    private val log = LoggerFactory.getLogger(RedisRateLimitClient::class.java)
    private val lock = Any()

    @Volatile
    private var client: RedisClient? = null

    @Volatile
    private var connection: StatefulRedisConnection<String, String>? = null

    @Volatile
    private var cachedCommands: RedisCommands<String, String>? = null

    @Volatile
    private var nextAttemptAt = 0L

    fun commands(): RedisCommands<String, String>? {
        cachedCommands?.let { return it }
        val url = DotEnv.get("REDIS_URL", "").takeIf { it.isNotBlank() } ?: return null
        synchronized(lock) {
            cachedCommands?.let { return it }
            val now = System.currentTimeMillis()
            if (now < nextAttemptAt) return null
            nextAttemptAt = now + RECONNECT_BACKOFF_MS
            val newClient =
                runCatching { RedisClient.create(RedisURI.create(url).apply { timeout = Duration.ofSeconds(2) }) }
                    .getOrElse {
                        log.warn("Redis rate limiting unavailable; falling back to in-process limits", it)
                        return null
                    }
            return runCatching {
                val newConnection = newClient.connect()
                val newCommands = newConnection.sync()
                client = newClient
                connection = newConnection
                cachedCommands = newCommands
                newCommands
            }.onFailure {
                runCatching { newClient.shutdown() }
                log.warn("Redis rate limiting unavailable; falling back to in-process limits", it)
            }.getOrNull()
        }
    }

    fun markBroken() {
        synchronized(lock) {
            resetLocked()
            nextAttemptAt = System.currentTimeMillis() + RECONNECT_BACKOFF_MS
        }
    }

    fun close() {
        synchronized(lock) {
            resetLocked()
            nextAttemptAt = 0L
        }
    }

    private fun resetLocked() {
        runCatching { connection?.close() }
        runCatching { client?.shutdown() }
        connection = null
        client = null
        cachedCommands = null
    }
}
