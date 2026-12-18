package com.piashcse.database.entities

import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import com.piashcse.utils.common.AppClock
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.javatime.timestamp

/** Reason values stored in [RefreshTokenTable.revokedReason]. */
object RefreshTokenRevokedReason {
    const val ROTATED = "ROTATED"
    const val LOGOUT = "LOGOUT"
    const val LOGOUT_ALL = "LOGOUT_ALL"
    const val REVOKED = "REVOKED"
    const val REVOKED_ALL = "REVOKED_ALL"
    const val REUSE_DETECTED = "REUSE_DETECTED"
}

object RefreshTokenTable : BaseIdTable("refresh_token") {
    val userId = reference("user_id", UserTable.id)
    val tokenHash = varchar("token_hash", 255).uniqueIndex()
    val expiresAt = timestamp("expires_at")
    val revokedAt = timestamp("revoked_at").nullable()

    /** Session family shared by every rotation/descendant of one login. */
    val familyId = varchar("family_id", 50).nullable().index()

    /** Distinguishes explicit revocation from rotation reuse detection. */
    val revokedReason = varchar("revoked_reason", 30).nullable()
}

class RefreshTokenDAO(
    id: EntityID<String>,
) : BaseEntity(id, RefreshTokenTable) {
    companion object : BaseEntityClass<RefreshTokenDAO>(RefreshTokenTable, RefreshTokenDAO::class.java)

    var userId by RefreshTokenTable.userId
    var tokenHash by RefreshTokenTable.tokenHash
    var expiresAt by RefreshTokenTable.expiresAt
    var revokedAt by RefreshTokenTable.revokedAt
    var familyId by RefreshTokenTable.familyId
    var revokedReason by RefreshTokenTable.revokedReason

    val isExpired: Boolean get() = expiresAt.isBefore(AppClock.now())
    val isRevoked: Boolean get() = revokedAt != null
    val isValid: Boolean get() = !isExpired && !isRevoked
    val isRotated: Boolean get() = revokedReason == RefreshTokenRevokedReason.ROTATED
}
