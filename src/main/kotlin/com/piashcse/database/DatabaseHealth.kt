@file:Suppress("MatchingDeclarationName")

package com.piashcse.database

import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.sql.Connection

/** Result of the bounded readiness probes (primary and optional replica). */
data class DatabaseProbeResult(
    val primary: Boolean,
    val replica: Boolean,
    val replicaConfigured: Boolean = false,
) {
    val ready: Boolean get() = primary && replica
}

/**
 * Readiness check used by the HTTP edge. Uses dedicated small probe pools and
 * JDBC query timeouts so a saturated application pool cannot hang readiness,
 * and the whole check is bounded to 3 seconds.
 */
suspend fun checkDatabase(): DatabaseProbeResult =
    withTimeoutOrNull(3_000) {
        coroutineScope {
            val replicaDataSource = getReadProbeDataSource()
            val primaryDeferred =
                async(Dispatchers.IO) {
                    val primaryDataSource = runCatching { getProbeDataSource() }.getOrNull()
                    primaryDataSource?.let { probe(it) } ?: false
                }
            val replicaDeferred =
                async(Dispatchers.IO) {
                    replicaDataSource?.let { probe(it) } ?: true
                }
            DatabaseProbeResult(
                primary = primaryDeferred.await(),
                replica = replicaDeferred.await(),
                replicaConfigured = replicaDataSource != null,
            )
        }
    } ?: DatabaseProbeResult(primary = false, replica = false)

suspend fun isDatabaseReachable(): Boolean = checkDatabase().ready

private fun probe(dataSource: HikariDataSource): Boolean = runCatching { probeConnection(dataSource.connection) }.getOrDefault(false)

internal fun probeConnection(connection: Connection): Boolean =
    runCatching {
        connection.use { conn ->
            if (conn.isClosed) return@use false
            conn.prepareStatement("SELECT 1").use { statement ->
                statement.queryTimeout = 2
                statement.executeQuery().use { rows ->
                    rows.next() && rows.getInt(1) == 1
                }
            }
        }
    }.getOrDefault(false)
