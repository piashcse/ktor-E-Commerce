package com.piashcse.feature.outbox

import com.piashcse.event.AdminActionEvent
import com.piashcse.event.DomainEvent
import com.piashcse.event.EventBus
import com.piashcse.event.EventContext
import com.piashcse.event.Subscriber
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Outbox delivery context + per-(eventId, subscriber) idempotency contract. */
class EventBusDedupTest {
    @AfterTest
    fun cleanup() {
        EventBus.stop()
    }

    private fun event() =
        AdminActionEvent(
            actorId = "actor-1",
            actorEmail = "actor@example.com",
            actorRole = "ADMIN",
            action = "TEST",
            resourceType = "TEST",
            resourceId = "resource-1",
        )

    @Test
    fun `same outbox event id is delivered once per subscriber`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            EventBus.start(scope)
            val seen = AtomicInteger()
            val contexts = mutableListOf<EventContext>()
            EventBus.subscribe(
                object : Subscriber {
                    override suspend fun onEvent(event: DomainEvent) {
                        seen.incrementAndGet()
                    }

                    override suspend fun onEvent(
                        event: DomainEvent,
                        context: EventContext,
                    ) {
                        contexts += context
                        onEvent(event)
                    }
                },
            )
            assertTrue(EventBus.publishAndAwait(event(), eventId = "outbox-1", attempt = 1))
            assertTrue(EventBus.publishAndAwait(event(), eventId = "outbox-1", attempt = 2))
            assertEquals(1, seen.get())
            assertEquals(listOf("outbox-1"), contexts.map { it.eventId })
            EventBus.stop()
            scope.cancel()
        }
}
