package com.piashcse.database.entities

import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.javatime.datetime

/**
 * Table for tracking user consent to various policies
 */
object PolicyConsentTable : BaseIdTable("policy_consents") {
    val userId = reference("user_id", UserTable)
    val policyId = reference("policy_id", PolicyDocumentTable)
    val consentDate = datetime("consent_date").nullable()
    val ipAddress = varchar("ip_address", 50).nullable()
    val userAgent = varchar("user_agent", 255).nullable()
    val revokedAt = datetime("revoked_at").nullable()

    /** Snapshot of the accepted policy so later edits do not rewrite consent evidence. */
    val policyVersion = varchar("policy_version", 50).nullable()
    val policyContentHash = varchar("policy_content_hash", 64).nullable()

    override val primaryKey = PrimaryKey(id)
}

/**
 * Data Access Object for user policy consents
 */
class PolicyConsentDAO(
    id: EntityID<String>,
) : BaseEntity(id, PolicyConsentTable) {
    companion object : BaseEntityClass<PolicyConsentDAO>(PolicyConsentTable, PolicyConsentDAO::class.java)

    var userId by PolicyConsentTable.userId
    var policyId by PolicyDocumentDAO referencedOn PolicyConsentTable.policyId
    var consentDate by PolicyConsentTable.consentDate
    var ipAddress by PolicyConsentTable.ipAddress
    var userAgent by PolicyConsentTable.userAgent
    var revokedAt by PolicyConsentTable.revokedAt
    var policyVersion by PolicyConsentTable.policyVersion
    var policyContentHash by PolicyConsentTable.policyContentHash
}
