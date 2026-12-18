package com.piashcse.database

import com.piashcse.service.AppMetrics
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.LinkedHashMap

/**
 * Startup leader election for in-process background workers.
 *
 * Each worker holds a Postgres session advisory lock for the lifetime of the
 * process. Only the instance that acquires the lock starts the worker, so
 * multiple API replicas do not run duplicate outbox/billing/cleanup loops.
 *
 * Connections are taken from a dedicated leadership pool (never the main query
 * pool). A periodic [heartbeat] validates pinned connections; lost locks are
 * reported so the application can re-elect at runtime without a restart.
 */
object DatabaseLeadership {
    private val log = LoggerFactory.getLogger(DatabaseLeadership::class.java)

    private data class Lease(
        val connection: Connection,
        val lockId: Long,
    )

    private val leases = LinkedHashMap<String, Lease>()
    private val knownNames = linkedSetOf<String>()
    private val deniedLogged = mutableSetOf<String>()

    @Synchronized
    fun tryAcquire(
        name: String,
        lockId: Long,
    ): Boolean {
        knownNames.add(name)
        leases[name]?.let { lease ->
            if (isAlive(lease.connection)) return true
            leases.remove(name)
            runCatching { lease.connection.close() }
            log.warn("Worker leadership connection for '$name' is no longer valid; re-acquiring")
        }
        return runCatching {
            val connection = getLeadershipDataSource().connection
            val acquired =
                connection.prepareStatement("SELECT pg_try_advisory_lock(?)").use { statement ->
                    statement.setLong(1, lockId)
                    statement.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
                }
            if (acquired) {
                leases[name] = Lease(connection, lockId)
                deniedLogged.remove(name)
                log.info("Acquired worker leadership lock '$name' ($lockId)")
                true
            } else {
                runCatching { connection.close() }
                if (deniedLogged.add(name)) {
                    log.info("Worker leadership lock '$name' is held by another instance; worker stays off")
                }
                false
            }
        }.onFailure {
            if (deniedLogged.add(name)) {
                log.warn("Could not acquire worker leadership lock '$name'", it)
            }
        }.getOrDefault(false)
    }

    @Synchronized
    fun isLeader(name: String): Boolean = leases[name]?.let { isAlive(it.connection) } ?: false

    /** Returns names of workers whose pinned lock connection was lost. */
    @Synchronized
    fun heartbeat(): Set<String> {
        val lost = mutableSetOf<String>()
        val iterator = leases.entries.iterator()
        while (iterator.hasNext()) {
            val (name, lease) = iterator.next()
            if (!isAlive(lease.connection)) {
                iterator.remove()
                deniedLogged.remove(name)
                runCatching { lease.connection.close() }
                lost.add(name)
                log.warn("Lost worker leadership lock '$name'; will re-elect")
                AppMetrics.workerLeadershipChanges.increment()
            }
        }
        return lost
    }

    @Synchronized
    fun statuses(): Map<String, Boolean> = knownNames.associateWith { leases.containsKey(it) }

    @Synchronized
    fun release(name: String) {
        leases.remove(name)?.let { lease ->
            runCatching {
                lease.connection.prepareStatement("SELECT pg_advisory_unlock(?)").use { statement ->
                    statement.setLong(1, lease.lockId)
                    statement.executeQuery().close()
                }
            }.onFailure { log.warn("Failed to release worker leadership lock '$name'", it) }
            runCatching { lease.connection.close() }
            deniedLogged.remove(name)
        }
    }

    @Synchronized
    fun releaseAll() {
        leases.keys.toList().forEach(::release)
        knownNames.clear()
        deniedLogged.clear()
    }

    private fun isAlive(connection: Connection): Boolean =
        runCatching {
            !connection.isClosed && connection.isValid(2)
        }.getOrDefault(false)
}
