package com.piashcse.plugin

import com.piashcse.constants.AppConstants
import com.piashcse.database.DatabaseLeadership
import com.piashcse.database.checkDatabase
import com.piashcse.service.AsyncWorker
import com.piashcse.service.CacheService
import com.piashcse.utils.common.ApiError
import com.piashcse.utils.common.MessageResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.routing.openapi.*
import io.ktor.server.routing.openapi.describe
import io.ktor.utils.io.*
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/** Minimal liveness payload — service/infra detail stays out of the public contract. */
@Serializable
private data class HealthStatusResponse(
    val status: String,
    val version: String,
)

@Serializable
private data class ReadinessResponse(
    val message: String,
    val checks: Map<String, String>,
)

/** `/health`, `/health/live` and `/health/ready` probes. */
@OptIn(ExperimentalKtorApi::class)
internal fun Route.healthRoutes() {
    get("/health") {
        call.respond(
            HealthStatusResponse(status = "UP", version = AppConstants.APP_VERSION),
        )
    }.describe {
        summary = "Service health"
        description = "Version and overall status"
        tag(ApiTags.HEALTH)
    }
    get("/health/live") {
        call.respond(
            MessageResponse("UP"),
        )
    }.describe {
        summary = "Liveness probe"
        tag(ApiTags.HEALTH)
    }
    get("/health/ready") {
        val db = checkDatabase()
        val redis = withTimeoutOrNull(1_500) { CacheService.healthStatus() } ?: "DEGRADED"
        val leadership = DatabaseLeadership.statuses()
        val leaders = leadership.filterValues { it }.keys.sorted()
        val standby = leadership.filterValues { !it }.keys.sorted()
        val checks =
            linkedMapOf(
                "database" to if (db.primary) "UP" else "DOWN",
                "replica" to
                    when {
                        !db.replicaConfigured -> "DISABLED"
                        db.replica -> "UP"
                        else -> "DOWN"
                    },
                "redis" to redis,
                "workers" to
                    "async-worker=${if (AsyncWorker.isRunning()) "UP" else "DOWN"}; " +
                    "leaders=${leaders.joinToString(",").ifEmpty { "none" }}; " +
                    "standby=${standby.joinToString(",").ifEmpty { "none" }}",
            )
        // Keep the additive compact headers so load balancers/log pipelines can see
        // dependency health even when the 503 body uses the standard ApiError shape.
        call.response.header("X-Readiness-Database", checks.getValue("database"))
        call.response.header("X-Readiness-Redis", redis)
        call.response.header("X-Readiness-Workers", leaders.joinToString(",").ifEmpty { "none" })
        if (db.ready) {
            call.respond(ReadinessResponse("READY", checks))
        } else {
            call.respond(
                HttpStatusCode.ServiceUnavailable,
                ApiError.of(
                    message = "Database unreachable",
                    code = "SERVICE_UNAVAILABLE",
                    status = HttpStatusCode.ServiceUnavailable,
                    requestId = runCatching { call.requestId() }.getOrNull(),
                ),
            )
        }
    }.describe {
        summary = "Readiness probe"
        description = "Checks database connectivity, Redis cache health and worker leadership"
        tag(ApiTags.HEALTH)
    }
}
