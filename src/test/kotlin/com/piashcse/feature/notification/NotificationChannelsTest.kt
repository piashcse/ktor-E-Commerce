package com.piashcse.feature.notification

import com.piashcse.utils.validator.ValidationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NotificationChannelsTest {
    @Test
    fun `default channel is in-app and channels normalize to uppercase`() {
        assertEquals("IN_APP", NotificationChannels.DEFAULT)
        assertEquals("EMAIL", NotificationChannels.normalizeChannel(" email "))
        assertEquals(null, NotificationChannels.normalizeOptional("  "))
        assertEquals(null, NotificationChannels.tryNormalizeChannel("fax"))
    }

    @Test
    fun `unsupported explicit channels are rejected`() {
        assertFailsWith<ValidationException> { NotificationChannels.normalizeChannel("FAX") }
    }
}
