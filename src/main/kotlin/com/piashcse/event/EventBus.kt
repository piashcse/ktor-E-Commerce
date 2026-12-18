package com.piashcse.event

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Delivery metadata supplied by the outbox poller. Subscribers that need durable
 * idempotency can override the context-aware overload and use [eventId] as a dedup
 * key (or implement [IdempotentSubscriber]); legacy subscribers keep working via
 * the original [Subscriber.onEvent] method.
 */
data class EventContext(
    val eventId: String? = null,
    val attempt: Int = 1,
) {
    fun dedupKey(subscriberName: String): String? = eventId?.let { "$it:$subscriberName" }
}

interface Subscriber {
    suspend fun onEvent(event: DomainEvent)

    /**
     * Context-aware delivery hook. The default delegates to [onEvent] so existing
     * subscribers stay source-compatible while the bus still enforces in-process
     * per-(event, subscriber) deduplication for outbox deliveries.
     */
    suspend fun onEvent(
        event: DomainEvent,
        context: EventContext,
    ) = onEvent(event)
}

/**
 * Optional helper for subscribers that persist their own dedup record. The event
 * bus calls this before invoking the subscriber for an event with a stable id.
 */
interface IdempotentSubscriber : Subscriber {
    /** Returns true when this subscriber already durably handled [eventId]. */
    suspend fun isAlreadyProcessed(
        eventId: String,
        event: DomainEvent,
    ): Boolean = false

    /** Marks [eventId] as processed for this subscriber after [onEvent] succeeds. */
    suspend fun markProcessed(
        eventId: String,
        event: DomainEvent,
    ) = Unit
}

data class DeadLetterEvent(
    val event: DomainEvent,
    val subscriberName: String,
    val lastError: Throwable,
    val attempts: Int,
)

data class PoisonEvent(
    val outboxId: String,
    val eventType: String,
    val aggregateType: String,
    val aggregateId: String,
    val attempts: Int,
)

data class EventBusMetrics(
    val published: Long,
    val consumed: Long,
    val failed: Long,
    val deadLetterCount: Int,
)

object EventBus {
    private val log = LoggerFactory.getLogger(EventBus::class.java)

    private data class Envelope(
        val event: DomainEvent,
        val ack: CompletableDeferred<Boolean>? = null,
        val context: EventContext = EventContext(),
    )

    private val eventBuffer = MutableSharedFlow<Envelope>(extraBufferCapacity = 256)
    private val events = eventBuffer.asSharedFlow()
    private val subscribers = CopyOnWriteArrayList<Subscriber>()

    /** In-process dedup for outbox deliveries keyed by (eventId, subscriber instance). */
    private data class DeliveryKey(
        val eventId: String,
        val subscriber: Subscriber,
    )

    private val deliveredKeys =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet<DeliveryKey>()

    @Volatile
    private var job: Job? = null

    private val publishedCount = AtomicLong(0)
    private val consumedCount = AtomicLong(0)
    private val failedCount = AtomicLong(0)
    private val deadLetterCounter = AtomicInteger(0)

    private val deadLetterBuffer = MutableSharedFlow<DeadLetterEvent>(extraBufferCapacity = 64)
    val deadLetterEvents = deadLetterBuffer.asSharedFlow()

    private val poisonEventBuffer = MutableSharedFlow<PoisonEvent>(extraBufferCapacity = 64)
    val poisonEvents = poisonEventBuffer.asSharedFlow()
    private val poisonCounter = AtomicInteger(0)

    fun poisonCount(): Int = poisonCounter.get()

    private const val MAX_RETRIES = 3
    private const val MAX_DELIVERY_KEYS = 50_000

    fun metrics(): EventBusMetrics =
        EventBusMetrics(
            published = publishedCount.get(),
            consumed = consumedCount.get(),
            failed = failedCount.get(),
            deadLetterCount = deadLetterCounter.get(),
        )

    fun subscribe(subscriber: Subscriber) {
        if (!subscribers.contains(subscriber)) subscribers.add(subscriber)
    }

    fun isReady(): Boolean = job != null && subscribers.isNotEmpty()

    /** Returns false when the bus is not running or the buffer is full. */
    fun publish(event: DomainEvent): Boolean {
        if (!isReady()) {
            log.error("EventBus not ready — dropped ${event::class.simpleName}")
            failedCount.incrementAndGet()
            return false
        }
        val accepted = eventBuffer.tryEmit(Envelope(event))
        if (accepted) {
            publishedCount.incrementAndGet()
        } else {
            log.error("EventBus buffer full — dropped ${event::class.simpleName}")
            failedCount.incrementAndGet()
        }
        return accepted
    }

    /**
     * Publishes and waits until every subscriber has processed the event. The
     * outbox poller uses this so `published_at` is only written after consumers
     * succeed (at-least-once delivery, no early ack).
     */
    suspend fun publishAndAwait(
        event: DomainEvent,
        timeoutMs: Long = 60_000L,
        eventId: String? = null,
        attempt: Int = 1,
    ): Boolean {
        if (!isReady()) return false
        val ack = CompletableDeferred<Boolean>()
        if (!eventBuffer.tryEmit(Envelope(event, ack, EventContext(eventId, attempt)))) return false
        publishedCount.incrementAndGet()
        return withTimeoutOrNull(timeoutMs) { ack.await() } ?: false
    }

    fun reportPoison(record: PoisonEvent) {
        log.error(
            "Outbox poison event id=${record.outboxId} type=${record.eventType} " +
                "aggregate=${record.aggregateType}:${record.aggregateId} (attempt ${record.attempts})",
        )
        poisonCounter.incrementAndGet()
        failedCount.incrementAndGet()
        poisonEventBuffer.tryEmit(record)
    }

    fun publishAdminAction(
        actor: Triple<String, String, String>,
        action: String,
        resourceType: String,
        resourceId: String?,
        details: String? = null,
    ): Boolean =
        publish(
            AdminActionEvent(
                actorId = actor.first,
                actorEmail = actor.second,
                actorRole = actor.third,
                action = action,
                resourceType = resourceType,
                resourceId = resourceId,
                details = details,
            ),
        )

    fun start(scope: CoroutineScope) {
        if (job != null) return
        job =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                events.collect { envelope ->
                    var allSucceeded = true
                    val eventId = envelope.context.eventId
                    subscribers.forEach { subscriber ->
                        val deliveryKey = eventId?.let { DeliveryKey(it, subscriber) }
                        if (deliveryKey != null && deliveryKey in deliveredKeys) {
                            log.debug(
                                "Skipping duplicate delivery of event $eventId to ${subscriber::class.simpleName}",
                            )
                            return@forEach
                        }
                        if (eventId != null && subscriber is IdempotentSubscriber) {
                            val already =
                                runCatching { subscriber.isAlreadyProcessed(eventId, envelope.event) }
                                    .getOrElse { error ->
                                        log.warn("Dedup check failed for ${subscriber::class.simpleName}: ${error.message}")
                                        false
                                    }
                            if (already) {
                                deliveryKey?.let { deliveredKeys.add(it) }
                                return@forEach
                            }
                        }
                        var lastError: Throwable? = null
                        var attempts = 0
                        for (attempt in 1..MAX_RETRIES) {
                            attempts = attempt
                            try {
                                subscriber.onEvent(envelope.event, envelope.context)
                                lastError = null
                                break
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                lastError = e
                                log.warn(
                                    "${subscriber::class.simpleName} failed (attempt $attempt/$MAX_RETRIES) " +
                                        "on ${envelope.event::class.simpleName}: ${e.message}",
                                )
                                if (attempt < MAX_RETRIES) {
                                    delay(100L * (1L shl (attempt - 1)))
                                }
                            }
                        }
                        if (lastError == null) {
                            deliveryKey?.let { deliveredKeys.add(it) }
                            if (eventId != null && subscriber is IdempotentSubscriber) {
                                runCatching { subscriber.markProcessed(eventId, envelope.event) }
                                    .onFailure {
                                        log.warn("Failed to record dedup marker for ${subscriber::class.simpleName}: ${it.message}")
                                    }
                            }
                            if (deliveredKeys.size > MAX_DELIVERY_KEYS) {
                                // Bounded memory: old in-process markers are safe to evict because
                                // outbox rows are acknowledged once all subscribers succeed.
                                deliveredKeys.clear()
                            }
                        } else {
                            allSucceeded = false
                            failedCount.incrementAndGet()
                            log.error(
                                "${subscriber::class.simpleName} permanently failed on ${envelope.event::class.simpleName}" +
                                    " after $MAX_RETRIES attempts",
                                lastError,
                            )
                            deadLetterBuffer.tryEmit(
                                DeadLetterEvent(
                                    event = envelope.event,
                                    subscriberName = subscriber::class.simpleName ?: "unknown",
                                    lastError = lastError,
                                    attempts = attempts,
                                ),
                            )
                            deadLetterCounter.incrementAndGet()
                        }
                    }
                    consumedCount.incrementAndGet()
                    envelope.ack?.complete(allSucceeded)
                }
            }
    }

    fun stop() {
        job?.cancel()
        job = null
        // Application restart (dev reload / multiple testApplication instances)
        // must not retain stale subscribers from the previous bus.
        subscribers.clear()
        deliveredKeys.clear()
    }
}
