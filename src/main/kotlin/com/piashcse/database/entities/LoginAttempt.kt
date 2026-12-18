package com.piashcse.database.entities

import com.piashcse.constants.UserType
import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import com.piashcse.utils.common.AppClock
import org.jetbrains.exposed.v1.core.coalesce
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.javatime.timestamp

object LoginAttemptTable : BaseIdTable("login_attempt") {
    val email = varchar("email", 255)
    val userType = enumerationByName("user_type", 20, UserType::class)
    val ipAddress = varchar("ip_address", 45).nullable()
    val attemptCount = integer("attempt_count").default(0)
    val lockedUntil = timestamp("locked_until").nullable()

    // Must mirror V73: unique on (email, user_type, COALESCE(ip_address, '')).
    init {
        uniqueIndex(
            "login_attempt_email_type_ip_idx",
            email,
            userType,
            functions = listOf(coalesce<String?, String?>(ipAddress, stringLiteral(""))),
        )
    }
}

class LoginAttemptDAO(
    id: EntityID<String>,
) : BaseEntity(id, LoginAttemptTable) {
    companion object : BaseEntityClass<LoginAttemptDAO>(LoginAttemptTable, LoginAttemptDAO::class.java)

    var email by LoginAttemptTable.email
    var userType by LoginAttemptTable.userType
    var ipAddress by LoginAttemptTable.ipAddress
    var attemptCount by LoginAttemptTable.attemptCount
    var lockedUntil by LoginAttemptTable.lockedUntil

    val isLocked: Boolean get() = lockedUntil?.isAfter(AppClock.now()) == true
    val isLockExpired: Boolean get() = lockedUntil?.isBefore(AppClock.now()) == true
}
