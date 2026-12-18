package com.piashcse.plugin

import com.piashcse.event.AdminAudit
import com.piashcse.model.request.JwtTokenRequest
import com.piashcse.utils.extension.clientIp
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.CallFailed
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.auth.principal
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.util.AttributeKey

private val AdminAuditFailureLogged = AttributeKey<Boolean>("AdminAuditFailureLogged")

private data class RouteAuditTarget(
    val resourceType: String,
    val resourceId: String?,
)

private fun ApplicationCall.routeAuditTarget(): RouteAuditTarget {
    val segments = request.path().removePrefix("/api/v1/admin/").split('/').filter { it.isNotBlank() }
    val resourceType = (segments.firstOrNull() ?: "admin").take(100)
    val pathParameter =
        parameters.names()
            .filter { it.lowercase().endsWith("id") }
            .firstNotNullOfOrNull { name ->
                parameters.getAll(name)?.firstOrNull { it.isNotBlank() }
            }
    val fragmentId =
        segments.drop(1).firstOrNull { it.length >= 8 || it.any(Char::isDigit) || it.contains('-') }
    return RouteAuditTarget(
        resourceType = resourceType,
        resourceId = (pathParameter ?: fragmentId)?.take(100),
    )
}

private fun ApplicationCall.boundedAction(
    method: HttpMethod,
    failed: Boolean,
): String {
    val prefix = if (failed) "FAILED " else ""
    val raw = "$prefix${method.value} ${request.path()}"
    return raw.take(100)
}

private fun ApplicationCall.auditUserAgent(): String? =
    request.headers[HttpHeaders.UserAgent]?.trim()?.takeIf { it.isNotBlank() }?.take(512)

/**
 * Captures every admin mutation response (success and failure) so each module
 * gets a tamper-evident audit trail with actor, resource id, outcome, IP and
 * user-agent without repeating route code. Path/parameter lengths are clamped
 * to the audit schema; failed calls are logged once.
 */
val AdminAuditPlugin =
    createApplicationPlugin("AdminAudit") {
        on(ResponseSent) { call ->
            if (call.request.httpMethod == HttpMethod.Get) return@on
            val path = call.request.path()
            if (!path.startsWith("/api/v1/admin/")) return@on
            if (call.attributes.getOrNull(AdminAuditFailureLogged) == true) return@on
            val principal = call.principal<JwtTokenRequest>() ?: return@on
            val status = call.response.status()
            val success = status?.isSuccess() == true
            val target = call.routeAuditTarget()
            AdminAudit.publish(
                actorUserId = principal.userId,
                action = call.boundedAction(call.request.httpMethod, failed = !success),
                resourceType = target.resourceType,
                resourceId = target.resourceId,
                details = if (success) null else "HTTP ${status?.value ?: 500}",
                outcome = if (success) "SUCCESS" else "FAILURE",
                ipAddress = runCatching { call.clientIp }.getOrNull(),
                userAgent = call.auditUserAgent(),
            )
        }
        on(CallFailed) { call, cause ->
            if (call.request.httpMethod == HttpMethod.Get) return@on
            if (!call.request.path().startsWith("/api/v1/admin/")) return@on
            val principal = call.principal<JwtTokenRequest>() ?: return@on
            val target = call.routeAuditTarget()
            call.attributes.put(AdminAuditFailureLogged, true)
            AdminAudit.publish(
                actorUserId = principal.userId,
                action = call.boundedAction(call.request.httpMethod, failed = true),
                resourceType = target.resourceType,
                resourceId = target.resourceId,
                details = cause.message?.take(1000),
                outcome = "FAILURE",
                ipAddress = runCatching { call.clientIp }.getOrNull(),
                userAgent = call.auditUserAgent(),
            )
        }
    }
