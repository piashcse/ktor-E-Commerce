package com.piashcse.database

import com.piashcse.config.DotEnvConfig
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

private lateinit var hikariDataSource: HikariDataSource
private var readHikariDataSource: HikariDataSource? = null
private var readDatabase: Database? = null
private var probeHikariDataSource: HikariDataSource? = null
private var readProbeHikariDataSource: HikariDataSource? = null
private var leadershipHikariDataSource: HikariDataSource? = null

internal fun getHikariDataSource(): HikariDataSource = hikariDataSource

/** Optional read-only Exposed database for replica routing. */
internal fun getReadDatabase(): Database? = readDatabase

/** Small dedicated pool for readiness probes so exhaustion of the main pool is visible/isolated. */
internal fun getProbeDataSource(): HikariDataSource = probeHikariDataSource ?: error("Probe pool is not initialized")

internal fun getReadProbeDataSource(): HikariDataSource? = readProbeHikariDataSource

/** Dedicated pool for pinned PostgreSQL advisory-lock connections (never consumes app query slots). */
internal fun getLeadershipDataSource(): HikariDataSource = leadershipHikariDataSource ?: error("Leadership pool is not initialized")

fun closeDataSource() {
    if (::hikariDataSource.isInitialized && !hikariDataSource.isClosed) hikariDataSource.close()
    readHikariDataSource?.takeIf { !it.isClosed }?.close()
    probeHikariDataSource?.takeIf { !it.isClosed }?.close()
    readProbeHikariDataSource?.takeIf { !it.isClosed }?.close()
    leadershipHikariDataSource?.takeIf { !it.isClosed }?.close()
    readHikariDataSource = null
    readDatabase = null
    probeHikariDataSource = null
    readProbeHikariDataSource = null
    leadershipHikariDataSource = null
}

fun configureDatabase() {
    val primaryUrl = "jdbc:postgresql://${DotEnvConfig.dbHost}:${DotEnvConfig.dbPort}/${DotEnvConfig.dbName}"
    hikariDataSource = createDataSource(primaryUrl)
    val flyway =
        Flyway.configure()
            .dataSource(hikariDataSource)
            .locations("classpath:db/migration")
            .baselineOnMigrate(true)
            // outOfOrder(false) is intentional: applied migrations are immutable; out-of-order
            // runs stay disabled so a stray older migration fails fast instead of running late.
            .validateOnMigrate(true)
            .load()
    // migrate() validates already-applied migrations itself; calling validate()
    // first fails on a fresh database because no history exists yet.
    flyway.migrate()
    val primary = Database.connect(hikariDataSource)
    // Exposed registers databases in a deque and `transaction {}` falls back to
    // `databases.first()` when no default is set. Connecting the read replica
    // second would therefore make it the implicit primary for every unqualified
    // transaction. Pin the default to the primary before registering the replica.
    TransactionManager.defaultDatabase = primary
    probeHikariDataSource = createProbeDataSource(primaryUrl, readOnly = false)
    leadershipHikariDataSource = createLeadershipDataSource(primaryUrl)

    DotEnvConfig.dbReadUrl?.takeIf { it.isNotBlank() }?.let { readUrl ->
        val readDs = createDataSource(readUrl, readOnly = true)
        readHikariDataSource = readDs
        readProbeHikariDataSource = createProbeDataSource(readUrl, readOnly = true)
        readDatabase = Database.connect(readDs)
    }
}

private fun baseConfig(
    targetJdbcUrl: String,
    poolNameValue: String,
    poolSize: Int,
    minIdle: Int,
    connectionTimeoutMs: Long,
    readOnly: Boolean = false,
): HikariConfig =
    HikariConfig().apply {
        driverClassName = "org.postgresql.Driver"
        jdbcUrl = targetJdbcUrl
        username = DotEnvConfig.dbUser
        password = DotEnvConfig.dbPassword
        maximumPoolSize = poolSize
        minimumIdle = minIdle
        idleTimeout = 30_000
        maxLifetime = 600_000
        connectionTimeout = connectionTimeoutMs
        validationTimeout = minOf(5_000L, connectionTimeoutMs).coerceAtLeast(250L)
        isReadOnly = readOnly
        poolName = poolNameValue
        connectionInitSql =
            "SET statement_timeout = ${DotEnvConfig.dbStatementTimeoutMs}; " +
            "SET lock_timeout = ${DotEnvConfig.dbLockTimeoutMs}; " +
            "SET idle_in_transaction_session_timeout = ${DotEnvConfig.dbIdleTxTimeoutMs}"
    }

private fun createDataSource(
    jdbcUrl: String,
    readOnly: Boolean = false,
) = HikariDataSource(
    baseConfig(
        targetJdbcUrl = jdbcUrl,
        poolNameValue = if (readOnly) "ktor-ecom-read" else "ktor-ecom-primary",
        poolSize = DotEnvConfig.dbPoolSize,
        minIdle = DotEnvConfig.dbMinIdle,
        connectionTimeoutMs = DotEnvConfig.dbConnectionTimeoutMs,
        readOnly = readOnly,
    ).apply {
        leakDetectionThreshold = 60_000
    },
)

private fun createProbeDataSource(
    jdbcUrl: String,
    readOnly: Boolean,
) = HikariDataSource(
    baseConfig(
        targetJdbcUrl = jdbcUrl,
        poolNameValue = if (readOnly) "ktor-ecom-read-probe" else "ktor-ecom-probe",
        poolSize = 2,
        minIdle = 0,
        connectionTimeoutMs = minOf(DotEnvConfig.dbConnectionTimeoutMs, 2_000L).coerceAtLeast(250L),
        readOnly = readOnly,
    ).apply {
        initializationFailTimeout = -1
        idleTimeout = 15_000
    },
)

private fun createLeadershipDataSource(jdbcUrl: String) =
    HikariDataSource(
        baseConfig(
            targetJdbcUrl = jdbcUrl,
            poolNameValue = "ktor-ecom-leadership",
            poolSize = DotEnvConfig.dbLeadershipPoolSize,
            minIdle = 0,
            connectionTimeoutMs = minOf(DotEnvConfig.dbConnectionTimeoutMs, 5_000L).coerceAtLeast(250L),
        ).apply {
            initializationFailTimeout = -1
            idleTimeout = 0
        },
    )
