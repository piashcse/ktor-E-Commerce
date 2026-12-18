package com.piashcse

import com.piashcse.config.AppConfig
import com.piashcse.config.DotEnvConfig
import com.piashcse.database.DatabaseLeadership
import com.piashcse.database.closeDataSource
import com.piashcse.database.configureDatabase
import com.piashcse.event.EventBus
import com.piashcse.event.subscriber.AuditLogSubscriber
import com.piashcse.event.subscriber.EmailSubscriber
import com.piashcse.event.subscriber.NotificationSubscriber
import com.piashcse.feature.audit_log.AuditLogRepository
import com.piashcse.feature.b2b.B2bService
import com.piashcse.feature.b2b.B2bWorker
import com.piashcse.feature.order.StockReservationCleanup
import com.piashcse.feature.policy.PolicyActivationWorker
import com.piashcse.feature.policy.PolicyRepository
import com.piashcse.feature.subscription.SubscriptionBillingWorker
import com.piashcse.feature.subscription.SubscriptionService
import com.piashcse.plugin.*
import com.piashcse.service.AppMetrics
import com.piashcse.service.AsyncWorker
import com.piashcse.service.CacheService
import com.piashcse.service.MaintenanceCleanup
import com.piashcse.service.OutboxPoller
import com.piashcse.service.RedisRateLimitClient
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.netty.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.ktor.ext.get
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

private val appLog = LoggerFactory.getLogger("com.piashcse.Application")

private class WorkerBinding(
    val name: String,
    val lockId: Long,
    val start: () -> Unit,
    val stop: () -> Unit,
)

fun main() {
    AppConfig.validate()
    val port = DotEnvConfig.serverPort
    val host = DotEnvConfig.serverHost
    // Graceful shutdown: Ktor stops accepting connections on SIGTERM and drains in-flight
    // requests (30s grace target). If the Netty engine factory in use exposes a
    // shutdownTimeout/shutdownGracePeriod setting, wire 30s there; otherwise this relies on
    // Engine.stop grace plus the ApplicationStopped hook below for resource cleanup.
    val environment = applicationEnvironment { }
    embeddedServer(
        Netty,
        environment = environment,
        configure = {
            connectors =
                mutableListOf<io.ktor.server.engine.EngineConnectorConfig>(
                    EngineConnectorBuilder().apply {
                        this.host = host
                        this.port = port
                    },
                )
            shutdownGracePeriod = 30_000
            shutdownTimeout = 30_000
        },
    ) {
        configureAll()
    }.start(wait = true)
}

fun Application.configureAll() {
    // Also validate when configureAll is invoked directly (tests/embedders).
    AppConfig.validate()
    configureDatabase()
    configureBasic()
    configureMetrics()
    installRequestTracing()
    configureKoin()
    configureAuth()
    install(AdminAuditPlugin)
    configureRateLimiting()
    configureSwagger()
    configureStatusPage()
    configureStaticContent()
    configureRoute()
    EventBus.subscribe(EmailSubscriber())
    EventBus.subscribe(AuditLogSubscriber(get<AuditLogRepository>()))
    EventBus.subscribe(get<NotificationSubscriber>())
    EventBus.start(this)

    // Image processing is instance-local (uploads live on this replica's storage),
    // so every replica runs its own queue worker instead of electing a leader.
    AsyncWorker.start(this)

    val workers =
        listOf(
            WorkerBinding(
                name = "outbox-poller",
                lockId = 7_100_001L,
                start = { OutboxPoller.start(this) },
                stop = { OutboxPoller.stop() },
            ),
            WorkerBinding(
                name = "stock-reservation-cleanup",
                lockId = 7_100_003L,
                start = { StockReservationCleanup.start(this) },
                stop = { StockReservationCleanup.stop() },
            ),
            WorkerBinding(
                name = "maintenance-cleanup",
                lockId = 7_100_004L,
                start = { MaintenanceCleanup.start(this) },
                stop = { MaintenanceCleanup.stop() },
            ),
            WorkerBinding(
                name = "subscription-billing",
                lockId = 7_100_005L,
                start = { SubscriptionBillingWorker.start(this, get<SubscriptionService>()) },
                stop = { SubscriptionBillingWorker.stop() },
            ),
            WorkerBinding(
                name = "b2b-maintenance",
                lockId = 7_100_006L,
                start = { B2bWorker.start(this, get<B2bService>()) },
                stop = { B2bWorker.stop() },
            ),
            WorkerBinding(
                name = "policy-activation",
                lockId = 7_100_007L,
                start = { PolicyActivationWorker.start(this, get<PolicyRepository>()) },
                stop = { PolicyActivationWorker.stop() },
            ),
        )
    val coordinator = startWorkerReconciliation(workers)

    monitor.subscribe(ApplicationStopping) {
        // Stop producers and consumers before tearing down the datasource.
        coordinator.cancel()
        workers.forEach { runCatching { it.stop() } }
        AsyncWorker.stop()
        DatabaseLeadership.releaseAll()
        EventBus.stop()
        CacheService.close()
        RedisRateLimitClient.close()
    }
    monitor.subscribe(ApplicationStopped) {
        closeDataSource()
    }
}

/**
 * Runs leader-elected workers initially and reconciles them on a heartbeat
 * interval: validates pinned advisory-lock connections, stops workers whose
 * lock was lost, and re-attempts acquisition so a standby replica can take over
 * without a restart.
 */
private fun Application.startWorkerReconciliation(bindings: List<WorkerBinding>): Job {
    val started = ConcurrentHashMap.newKeySet<String>()

    fun reconcile() {
        bindings.forEach { binding ->
            val leader = DatabaseLeadership.isLeader(binding.name)
            if (!leader && binding.name in started) {
                runCatching { binding.stop() }.onFailure { appLog.warn("Failed to stop worker '${binding.name}'", it) }
                started.remove(binding.name)
                appLog.warn("Stopped worker '${binding.name}' after leadership loss")
                AppMetrics.workerLeadershipChanges.increment()
            }
            if (!DatabaseLeadership.isLeader(binding.name) && binding.name !in started) {
                if (DatabaseLeadership.tryAcquire(binding.name, binding.lockId)) {
                    runCatching { binding.start() }
                        .onSuccess {
                            started.add(binding.name)
                            AppMetrics.workerLeadershipChanges.increment()
                        }.onFailure {
                            appLog.error("Worker '${binding.name}' failed to start; releasing leadership", it)
                            DatabaseLeadership.release(binding.name)
                        }
                }
            }
        }
    }

    runCatching { reconcile() }.onFailure { appLog.warn("Initial worker reconciliation failed", it) }
    return launch(Dispatchers.IO) {
        while (isActive) {
            delay(15_000)
            runCatching { DatabaseLeadership.heartbeat() }
                .onFailure { appLog.warn("Worker leadership heartbeat failed", it) }
            runCatching { reconcile() }
                .onFailure { appLog.warn("Worker leadership reconciliation failed", it) }
        }
    }
}
