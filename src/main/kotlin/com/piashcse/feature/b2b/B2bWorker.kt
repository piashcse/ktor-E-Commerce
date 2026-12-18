package com.piashcse.feature.b2b

import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import java.time.Duration
import kotlin.random.Random

/**
 * Background B2B maintenance: sends invoice dunning reminders and expires
 * overdue quotes so they cannot block new quote requests.
 *
 * WIRING NOTE: Application.kt is owned by the platform layer; start this worker
 * next to SubscriptionBillingWorker under a DatabaseLeadership guard:
 * `B2bWorker.start(this, get<B2bService>())` and stop it on ApplicationStopping.
 */
object B2bWorker {
    private val log = LoggerFactory.getLogger(B2bWorker::class.java)
    private var job: Job? = null

    fun start(
        scope: CoroutineScope,
        b2bService: B2bService,
        interval: Duration = Duration.ofHours(6),
    ) {
        if (job != null) return
        job =
            scope.launch(Dispatchers.IO) {
                while (isActive) {
                    runCatching {
                        b2bService.runDunning()
                        b2bService.expireQuotes()
                    }.onFailure { log.error("B2B maintenance run failed", it) }
                    val base = interval.toMillis().coerceAtLeast(1_000L)
                    val jitter = (base * 0.1).toLong().coerceAtLeast(1L)
                    delay(base + Random.nextLong(-jitter, jitter + 1))
                }
            }
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}
