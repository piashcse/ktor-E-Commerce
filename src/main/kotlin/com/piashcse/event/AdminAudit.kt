package com.piashcse.event

import com.piashcse.database.entities.UserDAO
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory

/**
 * Publishes a consistent audit event for an authenticated action. The actor's
 * email/role are resolved from the user row so callers only need the acting
 * user id. Outcome, IP and user-agent are carried in an internal details
 * envelope (AdminActionEvent has no dedicated fields) and unpacked by
 * [com.piashcse.event.subscriber.AuditLogSubscriber].
 *
 * The event is written to the transactional outbox so a crash after the audited
 * mutation cannot lose the audit trail; enqueue failures are logged and
 * propagated instead of silently swallowed.
 */
object AdminAudit {
    private val log = LoggerFactory.getLogger(AdminAudit::class.java)
    private const val META_PREFIX = "__audit_meta_v1__:"
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class AuditMeta(
        val outcome: String = "SUCCESS",
        val ipAddress: String? = null,
        val userAgent: String? = null,
    )

    data class ParsedAudit(
        val details: String?,
        val outcome: String,
        val ipAddress: String?,
        val userAgent: String?,
    )

    fun publish(
        actorUserId: String,
        action: String,
        resourceType: String,
        resourceId: String?,
        details: String? = null,
        outcome: String = "SUCCESS",
        ipAddress: String? = null,
        userAgent: String? = null,
        requestId: String? = null,
    ) {
        // Callers may be inside or outside a transaction; a nested transaction
        // reuses the outer one and keeps this helper safe in both cases.
        val actor =
            runCatching { transaction { UserDAO.findById(actorUserId) } }
                .onFailure { log.warn("Failed to resolve audit actor $actorUserId: ${it.message}") }
                .getOrNull()
        val meta =
            AuditMeta(
                outcome = outcome.take(20).uppercase().ifBlank { "SUCCESS" },
                ipAddress = ipAddress?.trim()?.take(45)?.takeIf { it.isNotBlank() },
                userAgent = userAgent?.trim()?.takeIf { it.isNotBlank() }?.take(512),
            )
        val encodedDetails =
            META_PREFIX +
                json.encodeToString(meta) +
                "\n" +
                details.orEmpty()
        val event =
            AdminActionEvent(
                actorId = actorUserId,
                actorEmail = actor?.email.orEmpty().take(255),
                actorRole = (actor?.userType?.name ?: "ADMIN").take(50),
                action = action.take(100),
                resourceType = resourceType.take(100),
                resourceId = resourceId?.take(100),
                details = encodedDetails,
                requestId = requestId?.take(100),
            )
        try {
            transaction {
                OutboxPublisher.enqueueTx(OutboxAggregate.AUDIT, resourceId?.take(100) ?: actorUserId, event)
            }
        } catch (e: Exception) {
            log.error(
                "Failed to enqueue admin audit action=$action actor=$actorUserId resource=$resourceType/$resourceId",
                e,
            )
            throw e
        }
    }

    fun parseDetails(raw: String?): ParsedAudit {
        if (raw == null || !raw.startsWith(META_PREFIX)) {
            return ParsedAudit(
                details = raw,
                outcome = if (raw?.startsWith("FAILED") == true) "FAILURE" else "SUCCESS",
                ipAddress = null,
                userAgent = null,
            )
        }
        val remainder = raw.removePrefix(META_PREFIX)
        val split = remainder.indexOf('\n')
        val metaJson = if (split >= 0) remainder.substring(0, split) else remainder
        val details = if (split >= 0) remainder.substring(split + 1).takeIf { it.isNotEmpty() } else null
        val meta =
            runCatching { json.decodeFromString<AuditMeta>(metaJson) }
                .getOrElse { AuditMeta() }
        return ParsedAudit(
            details = details,
            outcome = meta.outcome,
            ipAddress = meta.ipAddress,
            userAgent = meta.userAgent,
        )
    }
}
