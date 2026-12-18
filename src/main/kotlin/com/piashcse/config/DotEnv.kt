package com.piashcse.config

import io.github.cdimascio.dotenv.Dotenv
import io.github.cdimascio.dotenv.dotenv

object DotEnv {
    private val source: Dotenv =
        dotenv {
            directory = "./"
            filename = ".env"
            ignoreIfMissing = true
            // Malformed lines are configuration bugs: fail at startup instead of
            // silently dropping a key and falling back to defaults.
            ignoreIfMalformed = false
        }

    // 12-factor: process environment wins over a local .env file so container
    // deployments can always override a stale developer .env.
    fun get(key: String): String? = System.getenv(key) ?: source[key]

    fun get(
        key: String,
        defaultValue: String,
    ): String = System.getenv(key) ?: source[key] ?: defaultValue

    fun getInt(
        key: String,
        defaultValue: Int,
    ): Int {
        val raw = (System.getenv(key) ?: source[key])?.trim() ?: return defaultValue
        if (raw.isEmpty()) return defaultValue
        return raw.toIntOrNull() ?: error("$key must be an integer (was '$raw').")
    }

    data class RateLimitConfig(val limit: Int, val refillMinutes: Long)

    fun getRateLimit(
        key: String,
        defaultLimit: Int,
        defaultPeriodMinutes: Long,
    ): RateLimitConfig {
        val raw = (System.getenv(key) ?: source[key])?.trim()
        return parseRateLimit(key, raw, defaultLimit, defaultPeriodMinutes)
    }

    internal fun parseRateLimit(
        key: String,
        raw: String?,
        defaultLimit: Int,
        defaultPeriodMinutes: Long,
    ): RateLimitConfig {
        val trimmed = raw?.trim()
        if (trimmed.isNullOrEmpty()) return RateLimitConfig(defaultLimit, defaultPeriodMinutes)
        val parts = trimmed.split(":")
        require(parts.size == 2) {
            "$key must use the format limit:refillMinutes (was '$trimmed')."
        }
        val limit =
            parts[0].trim().toIntOrNull()
                ?: error("$key limit must be an integer (was '${parts[0]}').")
        val minutes =
            parts[1].trim().toLongOrNull()
                ?: error("$key refill period must be an integer number of minutes (was '${parts[1]}').")
        require(limit > 0) { "$key limit must be positive (was $limit)." }
        require(minutes > 0) { "$key refill period must be positive (was $minutes)." }
        return RateLimitConfig(limit, minutes)
    }

    fun getBoolean(
        key: String,
        defaultValue: Boolean,
    ): Boolean {
        val raw = (System.getenv(key) ?: source[key])?.trim() ?: return defaultValue
        if (raw.isEmpty()) return defaultValue
        return when (raw.lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> error("$key must be a boolean (true/false, was '$raw').")
        }
    }
}
