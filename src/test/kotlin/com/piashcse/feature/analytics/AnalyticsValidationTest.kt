package com.piashcse.feature.analytics

import com.piashcse.constants.AnalyticsEventType
import com.piashcse.utils.validator.ValidationException
import kotlin.test.Test
import kotlin.test.assertFailsWith

class AnalyticsValidationTest {
    @Test
    fun `rejects empty and oversized batches`() {
        assertFailsWith<ValidationException> { AnalyticsBatchRequest(emptyList()) }
        val events = List(51) { AnalyticsEventRequest(AnalyticsEventType.PAGE_VIEW, "session-$it") }
        assertFailsWith<ValidationException> { AnalyticsBatchRequest(events) }
    }

    @Test
    fun `rejects excessive aggregate metadata`() {
        val event =
            AnalyticsEventRequest(
                eventType = AnalyticsEventType.PAGE_VIEW,
                sessionId = "s-1",
                metadata = "x".repeat(100_001),
            )
        assertFailsWith<ValidationException> { AnalyticsBatchRequest(listOf(event)) }
    }
}
