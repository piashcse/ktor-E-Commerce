package com.piashcse.config

import org.slf4j.LoggerFactory
import java.net.URI

/**
 * Startup configuration validation. Reads the required settings once so a
 * missing/placeholder secret, malformed URL/provider/limit or unsupported
 * environment fails the process at boot instead of on the first request.
 */
object AppConfig {
    private val log = LoggerFactory.getLogger(AppConfig::class.java)

    private val allowedEnvironments = setOf("development", "test", "staging", "production")
    private val paymentProviders = setOf("manual", "stripe")
    private val shippingProviders = setOf("manual", "shippo")
    private val redisSchemes = setOf("redis", "rediss")
    private val httpSchemes = setOf("http", "https")

    private val rateLimitDefaults =
        listOf(
            Triple("RATE_LIMIT_AUTH", 5, 10L),
            Triple("RATE_LIMIT_OTP", 10, 10L),
            Triple("RATE_LIMIT_REFRESH", 10, 10L),
            Triple("RATE_LIMIT_WRITE", 30, 1L),
            Triple("RATE_LIMIT_SEARCH", 60, 1L),
            Triple("RATE_LIMIT_SELLER_WRITE", 50, 1L),
            Triple("RATE_LIMIT_ADMIN_WRITE", 100, 1L),
            Triple("RATE_LIMIT_GENERAL", 100, 1L),
        )

    fun validate() {
        // Accessing these throws for missing/blank required values.
        require(DotEnvConfig.appEnv in allowedEnvironments) {
            "APP_ENV must be one of ${allowedEnvironments.sorted().joinToString(", ")} (was '${DotEnvConfig.appEnv}')."
        }
        DotEnvConfig.dbPassword
        DotEnvConfig.jwtSecret
        DotEnvConfig.emailUsername
        DotEnvConfig.emailPassword

        require(DotEnvConfig.dbHost.isNotBlank()) { "DB_HOST must not be blank." }
        require(DotEnvConfig.dbName.isNotBlank()) { "DB_NAME must not be blank." }
        require(DotEnvConfig.dbUser.isNotBlank()) { "DB_USER must not be blank." }
        require(DotEnvConfig.jwtIssuer.isNotBlank()) { "JWT_ISSUER must not be blank." }
        require(DotEnvConfig.jwtAudience.isNotBlank()) { "JWT_AUDIENCE must not be blank." }
        require(DotEnvConfig.serverHost.isNotBlank()) { "HOST must not be blank." }
        require(DotEnvConfig.serverPort in 1..65_535) { "PORT must be between 1 and 65535." }
        require(DotEnvConfig.dbPort in 1..65_535) { "DB_PORT must be between 1 and 65535." }
        require(DotEnvConfig.emailHost.isNotBlank()) { "EMAIL_HOST must not be blank." }
        require(DotEnvConfig.emailPort in 1..65_535) { "EMAIL_PORT must be between 1 and 65535." }
        require(DotEnvConfig.uploadDir.isNotBlank()) { "UPLOAD_DIR must not be blank." }

        validateHttpUrl("PUBLIC_BASE_URL", DotEnvConfig.publicBaseUrl)
        validateHttpUrl("STOREFRONT_URL", DotEnv.get("STOREFRONT_URL", "http://localhost:3000").trimEnd('/'))
        validateHttpUrl("WEBAUTHN_ORIGIN", DotEnvConfig.webauthnOrigin)
        validateHttpUrl("STRIPE_BASE_URL", DotEnvConfig.stripeBaseUrl)
        validateHttpUrl("SHIPPO_BASE_URL", DotEnvConfig.shippoBaseUrl)
        validateOrigins(DotEnvConfig.allowedOrigins)
        DotEnvConfig.dbReadUrl?.takeIf { it.isNotBlank() }?.let { url ->
            require(url.startsWith("jdbc:postgresql://")) {
                "DB_READ_URL must be a jdbc:postgresql:// URL."
            }
        }
        DotEnvConfig.redisUrl?.let(::validateRedisUrl)

        DotEnvConfig.webauthnRequireUv
        DotEnvConfig.jsonPrettyPrint
        DotEnvConfig.emailSslEnabled
        DotEnv.getBoolean("FORCE_HTTPS", false)
        DotEnv.getBoolean("TRUST_PROXY", false)
        DotEnv.getBoolean("REQUIRE_POLICY_CONSENT", false)

        requireAllowed("PAYMENT_PROVIDER", DotEnvConfig.paymentProvider, paymentProviders)
        if (DotEnvConfig.paymentProvider == "stripe") {
            require(DotEnvConfig.stripeSecretKey.isNotBlank()) {
                "STRIPE_SECRET_KEY must be set when PAYMENT_PROVIDER=stripe"
            }
            require(DotEnvConfig.stripeWebhookSecret.isNotBlank()) {
                "STRIPE_WEBHOOK_SECRET must be set when PAYMENT_PROVIDER=stripe"
            }
        }
        require(DotEnvConfig.stripeWebhookToleranceSeconds > 0) {
            "STRIPE_WEBHOOK_TOLERANCE_SECONDS must be positive."
        }

        requireAllowed("SHIPPING_PROVIDER", DotEnvConfig.shippingProvider, shippingProviders)
        if (DotEnvConfig.shippingProvider == "shippo") {
            require(DotEnvConfig.shippoApiToken.isNotBlank()) {
                "SHIPPO_API_TOKEN must be set when SHIPPING_PROVIDER=shippo"
            }
            require(DotEnvConfig.carrierWebhookSecret.isNotBlank()) {
                "CARRIER_WEBHOOK_SECRET must be set when SHIPPING_PROVIDER=shippo"
            }
        }

        // MFA/download signing keys are derived from JWT_SECRET outside production;
        // production must provide independent secrets so JWT rotation cannot orphan data.
        if (DotEnvConfig.isProduction) {
            require(DotEnvConfig.mfaEncryptionKey.isNotBlank()) {
                "MFA_ENCRYPTION_KEY must be set in production."
            }
            require(DotEnvConfig.digitalUrlSecret.isNotBlank()) {
                "DIGITAL_URL_SECRET must be set in production."
            }
        } else {
            if (DotEnvConfig.mfaEncryptionKey.isBlank()) {
                log.warn("MFA_ENCRYPTION_KEY is unset; deriving a development key from JWT_SECRET")
            }
            if (DotEnvConfig.digitalUrlSecret.isBlank()) {
                log.warn("DIGITAL_URL_SECRET is unset; deriving a development key from JWT_SECRET")
            }
        }

        require(DotEnvConfig.dbPoolSize in 1..100) { "DB_POOL_SIZE must be between 1 and 100." }
        require(DotEnvConfig.dbMinIdle in 0..DotEnvConfig.dbPoolSize) {
            "DB_MIN_IDLE must be between 0 and DB_POOL_SIZE."
        }
        require(DotEnvConfig.dbConnectionTimeoutMs >= 250) { "DB_CONNECTION_TIMEOUT_MS must be at least 250." }
        require(DotEnvConfig.dbStatementTimeoutMs > 0) { "DB_STATEMENT_TIMEOUT_MS must be positive." }
        require(DotEnvConfig.dbLockTimeoutMs > 0) { "DB_LOCK_TIMEOUT_MS must be positive." }
        require(DotEnvConfig.dbIdleTxTimeoutMs > 0) { "DB_IDLE_TX_TIMEOUT_MS must be positive." }
        require(DotEnvConfig.dbLeadershipPoolSize in 1..32) { "DB_LEADERSHIP_POOL_SIZE must be between 1 and 32." }

        require(DotEnvConfig.maxJsonBodyBytes in 1_024L..(10L * 1024 * 1024)) {
            "MAX_JSON_BODY_BYTES must be between 1024 and 10485760."
        }
        require(DotEnvConfig.maxMultipartBodyBytes in DotEnvConfig.maxJsonBodyBytes..(64L * 1024 * 1024)) {
            "MAX_MULTIPART_BODY_BYTES must be between MAX_JSON_BODY_BYTES and 67108864."
        }
        require(DotEnvConfig.maxFormFieldBytes in 1_024L..DotEnvConfig.maxMultipartBodyBytes) {
            "MAX_FORM_FIELD_BYTES must be between 1024 and MAX_MULTIPART_BODY_BYTES."
        }
        require(DotEnv.getInt("FX_MAX_AGE_HOURS", 168) >= 0) { "FX_MAX_AGE_HOURS must be >= 0." }
        require(DotEnv.getInt("RETURN_WINDOW_DAYS", 30) >= 0) { "RETURN_WINDOW_DAYS must be >= 0." }
        DotEnv.get("FREE_SHIPPING_THRESHOLD", "75").toBigDecimalOrNull()
            ?: error("FREE_SHIPPING_THRESHOLD must be a decimal number.")

        rateLimitDefaults.forEach { (key, defaultLimit, defaultMinutes) ->
            DotEnv.getRateLimit(key, defaultLimit, defaultMinutes)
        }
    }

    internal fun requireAllowed(
        name: String,
        value: String,
        allowed: Set<String>,
    ) {
        require(value in allowed) {
            "$name must be one of ${allowed.sorted().joinToString(", ")} (was '$value')."
        }
    }

    internal fun validateHttpUrl(
        name: String,
        value: String,
    ) {
        val uri =
            runCatching { URI(value) }.getOrElse {
                throw IllegalArgumentException("$name must be a valid absolute http(s) URL (was '$value').", it)
            }
        require(uri.isAbsolute && uri.scheme?.lowercase() in httpSchemes && !uri.host.isNullOrBlank()) {
            "$name must be a valid absolute http(s) URL (was '$value')."
        }
    }

    internal fun validateOrigins(value: String) {
        val origins = value.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        require(origins.isNotEmpty()) { "ALLOWED_ORIGINS must contain at least one origin." }
        origins.forEach { origin ->
            if (origin != "*") validateHttpUrl("ALLOWED_ORIGINS entry", origin)
        }
    }

    internal fun validateRedisUrl(value: String) {
        val uri =
            runCatching { URI(value) }.getOrElse {
                throw IllegalArgumentException("REDIS_URL must be a valid redis:// or rediss:// URL.", it)
            }
        require(uri.isAbsolute && uri.scheme?.lowercase() in redisSchemes && !uri.host.isNullOrBlank()) {
            "REDIS_URL must be a valid redis:// or rediss:// URL."
        }
    }
}
