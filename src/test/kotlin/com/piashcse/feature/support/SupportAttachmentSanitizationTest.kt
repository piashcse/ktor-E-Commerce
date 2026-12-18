package com.piashcse.feature.support

import com.piashcse.utils.validator.ValidationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SupportAttachmentSanitizationTest {
    @Test
    fun `attachment file names strip paths and control characters`() {
        assertEquals("proof.png", sanitizeAttachmentFileName("../../etc/proof.png"))
        assertEquals("proof.png", sanitizeAttachmentFileName("proof\r\n.png"))
        assertEquals("attachment", sanitizeAttachmentFileName("  "))
    }

    @Test
    fun `attachment content types are allowlisted`() {
        assertEquals("image/png", sanitizeAttachmentContentType("image/png; charset=binary"))
        assertEquals(null, sanitizeAttachmentContentType(null))
        assertFailsWith<ValidationException> {
            sanitizeAttachmentContentType("text/html")
        }
        assertFalse(sanitizeAttachmentFileName("a".repeat(400)).length > 255)
    }
}
