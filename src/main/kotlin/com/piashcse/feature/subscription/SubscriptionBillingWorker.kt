package com.piashcse.feature.subscription

import com.piashcse.database.entities.base.currentUtc
import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import java.time.Duration
import kotlin.random.Random

/**
 * Daily subscription renewal/dunning run. The admin endpoint remains available
 * for manual runs, but billing must not depend on an operator.
 *
 * Runs are retried with exponential backoff when the database/provider fails
 * transiently, and the sleep between runs has ±10% jitter so multiple replicas
 * do not stampede at the same instant.
 */
object SubscriptionBillingWorker {
    private val log = LoggerFactory.getLogger(SubscriptionBillingWorker::class.java)
    private var job: Job? = null
    private const val MAX_ATTEMPTS = 3

    fun start(
        scope: CoroutineScope,
        subscriptionService: SubscriptionService,
        interval: Duration = Duration.ofHours(24),
    ) {
        if (job != null) return
        job =
            scope.launch(Dispatchers.IO) {
                while (isActive) {
                    runWithRetries(subscriptionService)
                    delay(jitteredMillis(interval))
                }
            }
    }

    private suspend fun runWithRetries(subscriptionService: SubscriptionService) {
        var lastError: Throwable? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                subscriptionService.runBilling(currentUtc())
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                log.warn("Subscription billing run failed (attempt $attempt/$MAX_ATTEMPTS): ${e.message}")
                if (attempt < MAX_ATTEMPTS) {
                    delay((30_000L shl (attempt - 1)))
                }
            }
        }
        log.error("Subscription billing run failed after $MAX_ATTEMPTS attempts", lastError)
    }

    private fun jitteredMillis(interval: Duration): Long {
        val base = interval.toMillis().coerceAtLeast(1_000L)
        val jitter = (base * 0.1).toLong().coerceAtLeast(1L)
        return base + Random.nextLong(-jitter, jitter + 1)
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}
