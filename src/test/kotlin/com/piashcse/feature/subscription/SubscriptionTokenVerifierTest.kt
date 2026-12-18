package com.piashcse.feature.subscription

import com.piashcse.feature.payment.ManualPaymentGateway
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse

class SubscriptionTokenVerifierTest {
    @Test
    fun `manual gateway cannot verify stored tokens and fails closed`() {
        val verifier = ProviderSubscriptionTokenVerifier(ManualPaymentGateway())
        assertFalse(
            runBlocking {
                verifier.verifyPaymentMethod("user-1", "cus_1", "pm_1")
            },
        )
    }

    @Test
    fun `blank token pair is rejected`() {
        val verifier = ProviderSubscriptionTokenVerifier(ManualPaymentGateway())
        assertFalse(runBlocking { verifier.verifyPaymentMethod("user-1", "", "pm_1") })
        assertFalse(runBlocking { verifier.verifyPaymentMethod("user-1", "cus_1", " ") })
    }
}
