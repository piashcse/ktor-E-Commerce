package com.piashcse.feature.policy

import com.piashcse.database.entities.base.currentUtc
import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import java.time.Duration
import kotlin.random.Random

/**
 * Activates future-effective policy documents when their effective date arrives.
 * Reading a policy also evaluates due activations lazily, so this worker makes
 * the transition proactive without being required for correctness.
 *
 * WIRING NOTE: Application.kt is owned by the platform layer; start this worker
 * next to the other DatabaseLeadership-guarded workers:
 * `PolicyActivationWorker.start(this, get<PolicyRepository>())` and stop it on
 * ApplicationStopping.
 */
object PolicyActivationWorker {
    private val log = LoggerFactory.getLogger(PolicyActivationWorker::class.java)
    private var job: Job? = null

    fun start(
        scope: CoroutineScope,
        repository: PolicyRepository,
        interval: Duration = Duration.ofMinutes(5),
    ) {
        if (job != null) return
        job =
            scope.launch(Dispatchers.IO) {
                while (isActive) {
                    runCatching { repository.activateDuePolicies(currentUtc()) }
                        .onFailure { log.error("Policy activation run failed", it) }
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
