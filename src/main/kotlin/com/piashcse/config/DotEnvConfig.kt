package com.piashcse.config

object DotEnvConfig {
    /** Deployment environment (`development`, `test`, `staging`, `production`). */
    val appEnv: String get() = DotEnv.get("APP_ENV", "development").trim().lowercase()
    val isProduction: Boolean get() = appEnv == "production"

    val dbHost: String get() = DotEnv.get("DB_HOST", "localhost")
    val dbPort: Int get() = DotEnv.getInt("DB_PORT", 5432)
    val dbName: String get() = DotEnv.get("DB_NAME", "ktor-ecommerce")
    val dbUser: String get() = DotEnv.get("DB_USER", "postgres")
    val dbPassword: String get() = requireEnv("DB_PASSWORD")
    val serverPort: Int get() = DotEnv.getInt("PORT", 8080)
    val serverHost: String get() = DotEnv.get("HOST", "localhost")
    val jwtSecret: String get() =
        requireEnv("JWT_SECRET").also {
            require(it.length >= 32) { "JWT_SECRET must be at least 32 characters." }
            require(!it.contains("generate-a-secure-random", ignoreCase = true)) {
                "JWT_SECRET is still the public example placeholder; generate a unique secret."
            }
        }
    val jwtIssuer: String get() = DotEnv.get("JWT_ISSUER", "piashcse")
    val jwtAudience: String get() = DotEnv.get("JWT_AUDIENCE", "ktor-ecommerce")
    val jwtRealm: String get() = DotEnv.get("JWT_REALM", "ktor-ecommerce")
    val allowedOrigins: String get() = DotEnv.get("ALLOWED_ORIGINS", "http://localhost:3000,http://localhost:8080")

    /** Absolute storefront base used by sitemap.xml/robots.txt and canonical URLs. */
    val publicBaseUrl: String get() = DotEnv.get("PUBLIC_BASE_URL", "http://localhost:8080").trimEnd('/')

    // Encryption key for TOTP secrets at rest (falls back to a derived subkey in dev).
    val mfaEncryptionKey: String get() = DotEnv.get("MFA_ENCRYPTION_KEY", "")

    // Signing key for short-lived digital download URLs (falls back to a derived subkey in dev).
    val digitalUrlSecret: String get() = DotEnv.get("DIGITAL_URL_SECRET", "")

    // Social login
    val googleClientId: String get() = DotEnv.get("GOOGLE_CLIENT_ID", "")

    // WebAuthn / passkeys
    val webauthnRpId: String get() = DotEnv.get("WEBAUTHN_RP_ID", "localhost")
    val webauthnRpName: String get() = DotEnv.get("WEBAUTHN_RP_NAME", "Ktor E-Commerce")
    val webauthnOrigin: String get() = DotEnv.get("WEBAUTHN_ORIGIN", "http://localhost:3000")
    val webauthnRequireUv: Boolean get() = DotEnv.getBoolean("WEBAUTHN_REQUIRE_UV", false)

    /** Pretty JSON is opt-in (dev only) because it increases payload size and CPU. */
    val jsonPrettyPrint: Boolean get() = DotEnv.getBoolean("JSON_PRETTY_PRINT", false)

    /** Emit HSTS only when the deployment terminates TLS. */
    val forceHttps: Boolean get() = DotEnv.getBoolean("FORCE_HTTPS", false)

    val emailHost: String get() = DotEnv.get("EMAIL_HOST", "smtp.gmail.com")
    val emailPort: Int get() = DotEnv.getInt("EMAIL_PORT", 587)
    val emailUsername: String get() = requireEnv("EMAIL_USERNAME")
    val emailPassword: String get() = requireEnv("EMAIL_PASSWORD")
    val emailSslEnabled: Boolean get() = DotEnv.getBoolean("EMAIL_SSL", false)
    val supportEmail: String get() = DotEnv.get("SUPPORT_EMAIL", emailUsername)
    val uploadDir: String get() = DotEnv.get("UPLOAD_DIR", "uploads")

    /** Request body limits (bytes). JSON defaults to 1 MiB; multipart leaves room for a 5 MiB image. */
    val maxJsonBodyBytes: Long get() = DotEnv.getInt("MAX_JSON_BODY_BYTES", 1_048_576).toLong()
    val maxMultipartBodyBytes: Long get() = DotEnv.getInt("MAX_MULTIPART_BODY_BYTES", 8_388_608).toLong()
    val maxFormFieldBytes: Long get() = DotEnv.getInt("MAX_FORM_FIELD_BYTES", 65_536).toLong()

    /** "manual" keeps COD-only behaviour; "stripe" enables card payments + webhooks. */
    val paymentProvider: String get() = DotEnv.get("PAYMENT_PROVIDER", "manual").trim().lowercase()
    val stripeSecretKey: String get() = DotEnv.get("STRIPE_SECRET_KEY", "")
    val stripeWebhookSecret: String get() = DotEnv.get("STRIPE_WEBHOOK_SECRET", "")
    val stripeBaseUrl: String get() = DotEnv.get("STRIPE_BASE_URL", "https://api.stripe.com")
    val stripeWebhookToleranceSeconds: Long get() = DotEnv.getInt("STRIPE_WEBHOOK_TOLERANCE_SECONDS", 300).toLong()

    /** "manual" keeps seller-entered tracking; "shippo" enables rate quotes and labels. */
    val shippingProvider: String get() = DotEnv.get("SHIPPING_PROVIDER", "manual").trim().lowercase()
    val shippoApiToken: String get() = DotEnv.get("SHIPPO_API_TOKEN", "")
    val shippoBaseUrl: String get() = DotEnv.get("SHIPPO_BASE_URL", "https://api.goshippo.com")
    val carrierWebhookSecret: String get() = DotEnv.get("CARRIER_WEBHOOK_SECRET", "")

    /** Optional read-replica JDBC URL; when absent reads use the primary. */
    val dbReadUrl: String? get() = DotEnv.get("DB_READ_URL")
    val dbPoolSize: Int get() = DotEnv.getInt("DB_POOL_SIZE", 10)
    val dbMinIdle: Int get() = DotEnv.getInt("DB_MIN_IDLE", 2)
    val dbConnectionTimeoutMs: Long get() = DotEnv.getInt("DB_CONNECTION_TIMEOUT_MS", 30_000).toLong()
    val dbStatementTimeoutMs: Long get() = DotEnv.getInt("DB_STATEMENT_TIMEOUT_MS", 30_000).toLong()
    val dbLockTimeoutMs: Long get() = DotEnv.getInt("DB_LOCK_TIMEOUT_MS", 5_000).toLong()
    val dbIdleTxTimeoutMs: Long get() = DotEnv.getInt("DB_IDLE_TX_TIMEOUT_MS", 60_000).toLong()
    val dbLeadershipPoolSize: Int get() = DotEnv.getInt("DB_LEADERSHIP_POOL_SIZE", 8)

    val redisUrl: String? get() = DotEnv.get("REDIS_URL")?.trim()?.takeIf { it.isNotBlank() }

    // Internal token guarding /metrics. Empty (dev/test default) allows loopback only;
    // set METRICS_TOKEN in production to require the X-Metrics-Token header.
    val metricsToken: String get() = DotEnv.get("METRICS_TOKEN", "")

    private fun requireEnv(key: String): String {
        val value = DotEnv.get(key)
        require(!value.isNullOrBlank()) { "$key must be specified in the environment or .env file." }
        return value
    }
}
