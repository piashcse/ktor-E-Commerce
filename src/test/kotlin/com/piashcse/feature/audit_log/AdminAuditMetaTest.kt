package com.piashcse.feature.audit_log

import com.piashcse.event.AdminAudit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdminAuditMetaTest {
    @Test
    fun `parses outcome and request metadata from details envelope`() {
        val parsed =
            AdminAudit.parseDetails(
                "__audit_meta_v1__:{\"outcome\":\"FAILURE\",\"ipAddress\":\"203.0.113.4\",\"userAgent\":\"test-agent\"}\nvalidation failed",
            )
        assertEquals("FAILURE", parsed.outcome)
        assertEquals("203.0.113.4", parsed.ipAddress)
        assertEquals("test-agent", parsed.userAgent)
        assertEquals("validation failed", parsed.details)
    }

    @Test
    fun `legacy plain details default to success unless failed prefix`() {
        val plain = AdminAudit.parseDetails("something happened")
        assertEquals("SUCCESS", plain.outcome)
        assertEquals("something happened", plain.details)
        assertNull(plain.ipAddress)
        val failed = AdminAudit.parseDetails("FAILED POST /api/v1/admin/x")
        assertEquals("FAILURE", failed.outcome)
        assertTrue(failed.details.orEmpty().startsWith("FAILED"))
    }
}
