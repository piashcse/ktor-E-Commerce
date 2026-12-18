package com.piashcse.feature.auth

import com.piashcse.event.AdminAudit
import org.slf4j.LoggerFactory

private val authAuditLog = LoggerFactory.getLogger("com.piashcse.feature.auth.AuthAudit")

/**
 * Publishes an authentication/security audit event through the shared
 * transactional outbox. Failures are logged but must not break an otherwise
 * completed authentication flow.
 */
internal fun auditAuth(
    actorUserId: String,
    action: String,
    resourceType: String,
    resourceId: String?,
    details: String? = null,
    outcome: String = "SUCCESS",
    ipAddress: String? = null,
) {
    runCatching {
        AdminAudit.publish(
            actorUserId = actorUserId,
            action = action,
            resourceType = resourceType,
            resourceId = resourceId,
            details = details,
            outcome = outcome,
            ipAddress = ipAddress,
        )
    }.onFailure {
        authAuditLog.warn("Failed to enqueue auth audit event action=$action actor=$actorUserId", it)
    }
}
