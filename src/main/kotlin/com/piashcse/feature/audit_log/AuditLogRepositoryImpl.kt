package com.piashcse.feature.audit_log

import com.piashcse.database.entities.AuditLogDAO
import com.piashcse.database.entities.AuditLogIntegrityDAO
import com.piashcse.database.entities.AuditLogIntegrityTable
import com.piashcse.database.entities.AuditLogTable
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.feature.seller.SellerSchemaSupport
import com.piashcse.model.response.AuditLogResponse
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.common.sha256Hex
import com.piashcse.utils.extension.*
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap

class AuditLogRepositoryImpl : AuditLogRepository {
    private data class Integrity(
        val requestId: String? = null,
        val prevHash: String? = null,
        val entryHash: String? = null,
    )

    private val memoryIntegrity = ConcurrentHashMap<String, Integrity>()

    @Volatile
    private var memoryLastHash: String? = null

    override suspend fun log(
        actorId: String,
        actorEmail: String,
        actorRole: String,
        action: String,
        resourceType: String,
        resourceId: String?,
        details: String?,
        ipAddress: String?,
        userAgent: String?,
        outcome: String,
        executedAt: LocalDateTime?,
        requestId: String?,
    ) = query {
        val timestamp = executedAt ?: currentUtc()
        val normalizedOutcome = outcome.take(20).uppercase().ifBlank { "SUCCESS" }
        val truncatedAction = action.take(100)
        val truncatedResourceType = resourceType.take(100)
        val truncatedResourceId = resourceId?.take(100)
        val truncatedEmail = actorEmail.take(255)
        val truncatedRole = actorRole.take(50)
        if (executedAt != null &&
            duplicateCountTx(
                actorId,
                truncatedAction,
                truncatedResourceType,
                truncatedResourceId,
                normalizedOutcome,
                timestamp,
            ) > 0L
        ) {
            return@query
        }
        val log =
            AuditLogDAO.new {
                this.actorId = actorId.entityID(UserTable)
                this.actorEmail = truncatedEmail
                this.actorRole = truncatedRole
                this.action = truncatedAction
                this.resourceType = truncatedResourceType
                this.resourceId = truncatedResourceId
                this.details = details
                this.ipAddress = ipAddress?.trim()?.take(45)?.takeIf { it.isNotBlank() }
                this.userAgent = userAgent?.trim()?.takeIf { it.isNotBlank() }?.take(512)
                this.outcome = normalizedOutcome
                this.executedAt = timestamp
            }
        log.flush()
        val previousHash = latestHashTx()
        val canonical =
            listOf(
                previousHash.orEmpty(),
                actorId,
                truncatedEmail,
                truncatedRole,
                truncatedAction,
                truncatedResourceType,
                truncatedResourceId.orEmpty(),
                normalizedOutcome,
                timestamp.toString(),
                details.orEmpty(),
            ).joinToString("|")
        val entryHash = sha256Hex(canonical)
        val integrity =
            Integrity(
                requestId = requestId?.take(100),
                prevHash = previousHash,
                entryHash = entryHash,
            )
        memoryIntegrity[log.id.value] = integrity
        memoryLastHash = entryHash
        if (SellerSchemaSupport.tableExists("audit_log_integrity")) {
            AuditLogIntegrityDAO.new {
                this.auditLogId = log.id
                this.requestId = integrity.requestId
                this.prevHash = integrity.prevHash
                this.entryHash = entryHash
            }
        }
        Unit
    }

    override suspend fun existsDuplicate(
        actorId: String,
        action: String,
        resourceType: String,
        resourceId: String?,
        outcome: String,
        executedAt: LocalDateTime,
    ): Boolean =
        readQuery {
            duplicateCountTx(
                actorId = actorId,
                action = action.take(100),
                resourceType = resourceType.take(100),
                resourceId = resourceId?.take(100),
                outcome = outcome.take(20).uppercase(),
                executedAt = executedAt,
            ) > 0L
        }

    private fun duplicateCountTx(
        actorId: String,
        action: String,
        resourceType: String,
        resourceId: String?,
        outcome: String,
        executedAt: LocalDateTime,
    ): Long =
        AuditLogTable
            .selectAll()
            .where {
                (AuditLogTable.actorId eq actorId.entityID(UserTable)) and
                    (AuditLogTable.action eq action) and
                    (AuditLogTable.resourceType eq resourceType) and
                    (AuditLogTable.outcome eq outcome) and
                    (AuditLogTable.executedAt eq executedAt)
            }.andWhere {
                if (resourceId == null) {
                    AuditLogTable.resourceId.isNull()
                } else {
                    AuditLogTable.resourceId eq resourceId
                }
            }.count()

    override suspend fun getAuditLogs(
        limit: Int,
        offset: Int,
        actorId: String?,
        action: String?,
        resourceType: String?,
        resourceId: String?,
        outcome: String?,
    ) = readQuery {
        AuditLogTable
            .selectAll()
            .also { q ->
                listOfNotNull(
                    actorId?.let { AuditLogTable.actorId eq it },
                    action?.let { AuditLogTable.action eq it },
                    resourceType?.let { AuditLogTable.resourceType eq it },
                    resourceId?.let { AuditLogTable.resourceId eq it },
                    outcome?.let { AuditLogTable.outcome eq it },
                ).forEach { q.andWhere { it } }
                q.orderBy(AuditLogTable.executedAt to SortOrder.DESC)
            }.toPaginatedResponse(limit, offset) { toResponse(AuditLogDAO.wrapRow(it)) }
    }

    override suspend fun getAuditLogById(logId: String) =
        readQuery {
            AuditLogDAO.findById(logId)?.let { toResponse(it) } ?: logId.throwNotFound("AuditLog")
        }

    private fun latestHashTx(): String? {
        if (SellerSchemaSupport.tableExists("audit_log_integrity")) {
            val row =
                (AuditLogIntegrityTable innerJoin AuditLogTable)
                    .select(AuditLogIntegrityTable.entryHash)
                    .orderBy(
                        AuditLogTable.executedAt to SortOrder.DESC,
                        AuditLogTable.id to SortOrder.DESC,
                    ).limit(1)
                    .firstOrNull()
            row?.get(AuditLogIntegrityTable.entryHash)?.let {
                memoryLastHash = it
                return it
            }
        }
        return memoryLastHash
    }

    private fun integrityForTx(logId: String): Integrity {
        if (SellerSchemaSupport.tableExists("audit_log_integrity")) {
            val row =
                AuditLogIntegrityDAO
                    .find {
                        AuditLogIntegrityTable.auditLogId eq logId.entityID(AuditLogTable)
                    }.firstOrNull()
            if (row != null) {
                return Integrity(
                    requestId = row.requestId,
                    prevHash = row.prevHash,
                    entryHash = row.entryHash,
                )
            }
        }
        return memoryIntegrity[logId] ?: Integrity()
    }

    private fun toResponse(dao: AuditLogDAO): AuditLogResponse {
        val integrity = integrityForTx(dao.id.value)
        return AuditLogResponse(
            id = dao.id.value,
            actorId = dao.actorId.value,
            actorEmail = dao.actorEmail,
            actorRole = dao.actorRole,
            action = dao.action,
            resourceType = dao.resourceType,
            resourceId = dao.resourceId,
            details = dao.details,
            ipAddress = dao.ipAddress,
            userAgent = dao.userAgent,
            outcome = dao.outcome,
            executedAt = dao.executedAt.toUtcString(),
            createdAt = dao.createdAt.toUtcString(),
            requestId = integrity.requestId,
            prevHash = integrity.prevHash,
            entryHash = integrity.entryHash,
        )
    }
}
