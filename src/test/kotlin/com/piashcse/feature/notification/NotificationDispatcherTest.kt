package com.piashcse.feature.notification

import com.piashcse.utils.validator.ValidationException
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NotificationDispatcherTest {
    private val repo = mockk<NotificationPreferenceRepository>()
    private val preferences = NotificationPreferencesService(repo)
    private val dispatcher = NotificationDispatcher(preferences)

    private fun message(channel: String?) =
        NotificationMessage(
            userId = "user-1",
            email = null,
            eventType = "ORDER_PLACED",
            title = "Title",
            body = "Body",
            channel = channel,
        )

    @Test
    fun `explicit in-app channel does not call external providers`() =
        runBlocking {
            val outcome = dispatcher.deliverExternal(message("in_app"))
            assertEquals(NotificationDeliveryOutcome.DELIVERED, outcome.status)
            assertEquals("IN_APP", outcome.channel)
        }

    @Test
    fun `unavailable sms provider returns skipped status`() =
        runBlocking {
            val outcome = dispatcher.deliverExternal(message("sms"))
            assertEquals(NotificationDeliveryOutcome.SKIPPED, outcome.status)
            assertEquals("SMS", outcome.channel)
        }

    @Test
    fun `preference channel is used when explicit channel is absent`() =
        runBlocking {
            coEvery { repo.override("user-1", "ORDER_PLACED") } returns "SMS"
            coEvery { repo.defaultChannel("user-1") } returns null
            val outcome = dispatcher.deliverExternal(message(null))
            assertEquals(NotificationDeliveryOutcome.SKIPPED, outcome.status)
            assertEquals("SMS", outcome.channel)
        }

    @Test
    fun `unsupported explicit channel is rejected`() {
        assertFailsWith<ValidationException> {
            runBlocking { dispatcher.deliverExternal(message("FAX")) }
        }
    }
}
