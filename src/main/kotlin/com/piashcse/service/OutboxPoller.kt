package com.piashcse.service

import com.piashcse.database.entities.OutboxDAO
import com.piashcse.database.entities.OutboxDeadLetterDAO
import com.piashcse.database.entities.OutboxTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.EventBus
import com.piashcse.event.OutboxPublisher
import com.piashcse.event.PoisonEvent
import com.piashcse.utils.extension.query
import io.ktor.server.application.*
import kotlinx.coroutines.*
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.slf4j.LoggerFactory
import java.time.LocalDateTime

/**
 * Polls `outbox` for unpublished rows and relays them to the in-memory bus. At-least-once.
 *
 * `claimed_at` doubles as the delivery lease / next-attempt deadline:
 * - a claim leases the row for [CLAIM_LEASE_MINUTES] minutes (crashed pollers recover);
 * - failures release the row into an exponential backoff window (5s → 30min);
 * - successful delivery sets `published_at` and clears the claim.
 */
object OutboxPoller {
    private val log = LoggerFactory.getLogger(OutboxPoller::class.java)
    private var job: Job? = null

    /** Capped retry budget; exponential backoff gives hours of coverage for outages. */
    private const val MAX_ATTEMPTS = 100
    private const val CLAIM_LEASE_MINUTES = 5L
    private const val BASE_BACKOFF_SECONDS = 5L
    private const val MAX_BACKOFF_SECONDS = 1_800L
    private const val ALERT_ATTEMPTS = 10

    fun start(
        scope: CoroutineScope,
        intervalMs: Long = 5_000L,
        batchSize: Int = 50,
    ) {
        if (job != null) return
        job =
            scope.launch(Dispatchers.IO) {
                while (isActive) {
                    runCatching { drain(batchSize) }.onFailure { log.warn("Outbox drain failed: ${it.message}") }
                    delay(intervalMs)
                }
            }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private data class PendingRow(
        val id: String,
        val eventType: String,
        val payload: String,
        val aggregateType: String,
        val aggregateId: String,
        val attempts: Int,
    )

    private fun deadLetter(
        row: OutboxDAO,
        error: String,
    ) {
        AppMetrics.outboxDeadLettered.increment()
        OutboxDeadLetterDAO.new {
            eventType = row.eventType
            aggregateType = row.aggregateType
            aggregateId = row.aggregateId
            payload = row.payload
            this.error = error
            attempts = row.attempts
        }
    }

    private fun backoffUntil(attempts: Int): LocalDateTime {
        val exponent = (attempts - 1).coerceIn(0, 10)
        val delaySeconds =
            (BASE_BACKOFF_SECONDS * (1L shl exponent))
                .coerceAtMost(MAX_BACKOFF_SECONDS)
        return currentUtc().plusSeconds(delaySeconds)
    }

    private fun retireRow(
        row: OutboxDAO,
        deadLetterError: String,
        retiredReason: String,
    ) {
        deadLetter(row, deadLetterError)
        row.publishedAt = currentUtc()
        row.claimedAt = null
        log.error("Outbox row ${row.id.value} retired after ${row.attempts} $retiredReason")
    }

    suspend fun drain(batchSize: Int = 50): Int {
        // Do not burn delivery attempts while the in-process bus is still starting
        // or has no subscribers. The next poll retries without incrementing.
        if (!EventBus.isReady()) return 0
        // Read + claim the batch in one short transaction. Delivery happens outside
        // the transaction because it waits for subscribers. `claimed_at` is the
        // lease deadline; once it passes, another poller (or a restarted one) can
        // safely reclaim the row.
        val now = currentUtc()
        val pending =
            query {
                OutboxDAO
                    .find {
                        (OutboxTable.publishedAt.isNull()) and
                            (OutboxTable.attempts less MAX_ATTEMPTS) and
                            (
                                OutboxTable.claimedAt.isNull() or
                                    (OutboxTable.claimedAt lessEq now)
                            )
                    }.forUpdate()
                    .orderBy(OutboxTable.createdAt to SortOrder.ASC)
                    .limit(batchSize)
                    .toList()
                    .map { row ->
                        row.claimedAt = now.plusMinutes(CLAIM_LEASE_MINUTES)
                        PendingRow(
                            id = row.id.value,
                            eventType = row.eventType,
                            payload = row.payload,
                            aggregateType = row.aggregateType,
                            aggregateId = row.aggregateId,
                            attempts = row.attempts,
                        )
                    }
            }

        var delivered = 0
        pending.forEach { pendingRow ->
            val event = OutboxPublisher.decode(pendingRow.eventType, pendingRow.payload)
            if (event == null) {
                query {
                    OutboxDAO.findById(pendingRow.id)?.let { row ->
                        row.attempts = row.attempts + 1
                        if (row.attempts >= MAX_ATTEMPTS) {
                            retireRow(
                                row,
                                "Undecodable event payload after ${row.attempts} attempts",
                                "undecodable attempts",
                            )
                        } else {
                            row.claimedAt = backoffUntil(row.attempts)
                        }
                    }
                }
                EventBus.reportPoison(
                    PoisonEvent(
                        outboxId = pendingRow.id,
                        eventType = pendingRow.eventType,
                        aggregateType = pendingRow.aggregateType,
                        aggregateId = pendingRow.aggregateId,
                        attempts = pendingRow.attempts + 1,
                    ),
                )
                return@forEach
            }

            val processed =
                EventBus.publishAndAwait(
                    event,
                    eventId = pendingRow.id,
                    attempt = pendingRow.attempts + 1,
                )
            query {
                OutboxDAO.findById(pendingRow.id)?.let { row ->
                    if (processed) {
                        row.publishedAt = currentUtc()
                        row.claimedAt = null
                        AppMetrics.outboxDelivered.increment()
                        delivered++
                    } else {
                        AppMetrics.outboxFailed.increment()
                        row.attempts = row.attempts + 1
                        if (row.attempts >= MAX_ATTEMPTS) {
                            retireRow(
                                row,
                                "Subscriber delivery failed after ${row.attempts} attempts",
                                "delivery failures",
                            )
                        } else {
                            row.claimedAt = backoffUntil(row.attempts)
                            if (row.attempts >= ALERT_ATTEMPTS) {
                                log.error(
                                    "ALERT outbox row ${row.id.value} (${row.eventType}) has failed ${row.attempts} times; " +
                                        "retry scheduled at ${row.claimedAt}",
                                )
                            }
                        }
                    }
                }
            }
        }
        return delivered
    }
}

fun Application.configureOutboxPoller() = OutboxPoller.start(this)
