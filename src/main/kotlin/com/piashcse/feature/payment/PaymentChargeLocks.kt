package com.piashcse.feature.payment

import com.piashcse.database.entities.*
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.utils.db.isUniqueViolation
import com.piashcse.utils.extension.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.update
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Process-local per-order serialization plus DB-backed charge leases. */
internal object PaymentChargeLocks {
    private const val LEASE_MINUTES = 5L

    /**
     * Serializes payment creation per order inside this process. The database
     * lease + fencing check still protects against cross-instance races.
     */
    private val orderLocks = ConcurrentHashMap<String, Mutex>()
    private val orderLockRefs = ConcurrentHashMap<String, AtomicInteger>()

    suspend fun <T> withLock(
        orderId: String,
        block: suspend () -> T,
    ): T {
        val mutex = orderLocks.computeIfAbsent(orderId) { Mutex() }
        orderLockRefs.computeIfAbsent(orderId) { AtomicInteger() }.incrementAndGet()
        return try {
            mutex.withLock { block() }
        } finally {
            if (orderLockRefs.computeIfAbsent(orderId) { AtomicInteger() }.decrementAndGet() <= 0) {
                orderLocks.remove(orderId, mutex)
                orderLockRefs.remove(orderId)
            }
        }
    }

    suspend fun acquire(
        orderId: String,
        owner: String,
    ): Boolean {
        val existing = query { PaymentChargeLockDAO.find { PaymentChargeLockTable.orderId eq orderId.entityID(OrderTable) }.firstOrNull() }
        if (existing == null) {
            return try {
                query {
                    PaymentChargeLockDAO.new {
                        this.orderId = orderId.entityID(OrderTable)
                        this.owner = owner
                        this.lockedUntil = currentUtc().plusMinutes(LEASE_MINUTES)
                    }
                }
                true
            } catch (e: Exception) {
                if (e.isUniqueViolation()) false else throw e
            }
        }
        if (existing.lockedUntil.isAfter(currentUtc())) return false
        return query {
            PaymentChargeLockTable.update(
                {
                    (PaymentChargeLockTable.orderId eq orderId.entityID(OrderTable)) and
                        (PaymentChargeLockTable.lockedUntil less currentUtc())
                },
            ) {
                it[PaymentChargeLockTable.owner] = owner
                it[PaymentChargeLockTable.lockedUntil] = currentUtc().plusMinutes(LEASE_MINUTES)
            } > 0
        }
    }

    /**
     * Fencing check executed inside the payment-persist transaction. A stale owner
     * whose lease expired/was reclaimed must not commit a payment (or complete an
     * order); its captured charge is compensated instead.
     */
    fun isLeaseOwnerTx(
        orderId: String,
        owner: String,
    ): Boolean {
        val lock =
            PaymentChargeLockDAO
                .find { PaymentChargeLockTable.orderId eq orderId.entityID(OrderTable) }
                .forUpdate()
                .firstOrNull() ?: return false
        return lock.owner == owner && lock.lockedUntil.isAfter(currentUtc())
    }

    suspend fun renew(
        orderId: String,
        owner: String,
    ): Boolean =
        query {
            PaymentChargeLockTable.update(
                {
                    (PaymentChargeLockTable.orderId eq orderId.entityID(OrderTable)) and
                        (PaymentChargeLockTable.owner eq owner) and
                        (PaymentChargeLockTable.lockedUntil greater currentUtc())
                },
            ) {
                it[PaymentChargeLockTable.lockedUntil] = currentUtc().plusMinutes(LEASE_MINUTES)
            } > 0
        }

    suspend fun release(
        orderId: String,
        owner: String,
    ) {
        query {
            PaymentChargeLockDAO
                .find {
                    (PaymentChargeLockTable.orderId eq orderId.entityID(OrderTable)) and
                        (PaymentChargeLockTable.owner eq owner)
                }.forEach { it.delete() }
        }
    }
}
