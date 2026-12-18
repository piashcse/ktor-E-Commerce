package com.piashcse.feature.loyalty

import com.piashcse.utils.validator.ValidationException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GiftCardGuardTest {
    @Test
    fun `lookup attempts are limited per user`() {
        val user = "guard-${UUID.randomUUID()}"
        repeat(20) { GiftCardGuard.ensureLookupAllowed(user) }
        assertFailsWith<ValidationException> { GiftCardGuard.ensureLookupAllowed(user) }
        // A different user is unaffected by the exhausted bucket.
        GiftCardGuard.ensureLookupAllowed("other-$user")
    }

    @Test
    fun `redemption attempts are limited per user`() {
        val user = "redeem-${UUID.randomUUID()}"
        repeat(10) { GiftCardGuard.ensureRedeemAllowed(user) }
        val error = assertFailsWith<ValidationException> { GiftCardGuard.ensureRedeemAllowed(user) }
        assertTrue(error.message.orEmpty().contains("Too many"))
    }
}
