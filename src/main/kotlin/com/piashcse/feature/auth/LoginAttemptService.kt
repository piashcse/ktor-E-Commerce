package com.piashcse.feature.auth

import com.piashcse.constants.AppConstants
import com.piashcse.constants.UserType
import com.piashcse.database.entities.LoginAttemptDAO
import com.piashcse.database.entities.LoginAttemptTable
import com.piashcse.utils.common.AppClock
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import java.util.UUID

/**
 * Per-account (`ip_address IS NULL`) and per-IP login lockout tracking.
 *
 * V73's unique index is `(email, user_type, COALESCE(ip_address, ''))`, so the
 * account-level row (`ip_address = NULL`) is a distinct key from any per-IP row.
 * Every failure increments the account row and, when an IP is known, the IP row.
 */
class LoginAttemptService {
    private fun attemptPredicate(
        normalizedEmail: String,
        userType: UserType,
        ipAddress: String?,
    ) = (LoginAttemptTable.email eq normalizedEmail) and
        (LoginAttemptTable.userType eq userType) and
        if (ipAddress == null) {
            LoginAttemptTable.ipAddress.isNull()
        } else {
            LoginAttemptTable.ipAddress eq ipAddress
        }

    private fun accountPredicate(
        email: String,
        userType: UserType,
    ) = attemptPredicate(normalizeEmail(email), userType, null)

    private fun loginAttemptPredicate(
        email: String,
        userType: UserType,
        ipAddress: String? = null,
    ) = attemptPredicate(normalizeEmail(email), userType, ipAddress)

    /** Time-based decay: expired locks (and stale saturated counters) reset before reuse. */
    private fun decayIfNeeded(row: LoginAttemptDAO) {
        val now = AppClock.now()
        val lock = row.lockedUntil
        if (lock != null && !lock.isAfter(now)) {
            row.lockedUntil = null
            row.attemptCount = 0
        } else if (lock == null && row.attemptCount >= AppConstants.Authentication.MAX_LOGIN_ATTEMPTS) {
            row.attemptCount = 0
        }
    }

    /**
     * Conflict-safe ensure row exists, then lock it. Concurrent first attempts
     * collide on the unique index; INSERT ... ON CONFLICT DO NOTHING waits for
     * the other transaction and the subsequent SELECT FOR UPDATE serializes.
     */
    private fun lockOrCreateRow(
        email: String,
        userType: UserType,
        ipAddress: String?,
    ): LoginAttemptDAO {
        val normalized = normalizeEmail(email)
        val predicate = attemptPredicate(normalized, userType, ipAddress)
        LoginAttemptDAO
            .find { predicate }
            .forUpdate()
            .singleOrNull()
            ?.let {
                decayIfNeeded(it)
                return it
            }
        val now = AppClock.nowUtc()
        LoginAttemptTable.insertIgnore {
            it[LoginAttemptTable.id] = UUID.randomUUID().toString().entityID(LoginAttemptTable)
            it[LoginAttemptTable.createdAt] = now
            it[LoginAttemptTable.email] = normalized
            it[LoginAttemptTable.userType] = userType
            it[LoginAttemptTable.ipAddress] = ipAddress
            it[LoginAttemptTable.attemptCount] = 0
        }
        return LoginAttemptDAO
            .find { predicate }
            .forUpdate()
            .single()
    }

    private fun bump(
        email: String,
        userType: UserType,
        ipAddress: String?,
    ): Int {
        val row = lockOrCreateRow(email, userType, ipAddress)
        row.attemptCount = row.attemptCount + 1
        return row.attemptCount
    }

    suspend fun recordFailedAttempt(
        email: String,
        userType: UserType,
        ipAddress: String?,
    ): Int =
        query {
            val accountCount = bump(email, userType, null)
            if (ipAddress != null) bump(email, userType, ipAddress)
            accountCount
        }

    suspend fun resetLoginAttempts(
        email: String,
        userType: UserType,
        ipAddress: String?,
    ) = query {
        LoginAttemptDAO.find { accountPredicate(email, userType) }.forUpdate().singleOrNull()?.apply {
            attemptCount = 0
            lockedUntil = null
        }
        if (ipAddress != null) {
            LoginAttemptDAO.find { loginAttemptPredicate(email, userType, ipAddress) }.forUpdate().singleOrNull()?.apply {
                attemptCount = 0
                lockedUntil = null
            }
        }
        Unit
    }

    suspend fun getLoginAttempt(
        email: String,
        userType: UserType,
        ipAddress: String?,
    ): LoginAttemptDAO? =
        query {
            val account = LoginAttemptDAO.find { accountPredicate(email, userType) }.forUpdate().singleOrNull()
            if (account != null) {
                decayIfNeeded(account)
                return@query account
            }
            // Legacy rows created before account-level tracking only have an IP row.
            if (ipAddress != null) {
                LoginAttemptDAO
                    .find { loginAttemptPredicate(email, userType, ipAddress) }
                    .singleOrNull()
                    ?.also { decayIfNeeded(it) }
            } else {
                null
            }
        }

    suspend fun lockAccount(
        email: String,
        userType: UserType,
        lockDurationMinutes: Long,
        ipAddress: String?,
    ): Boolean =
        query {
            val lockUntil = AppClock.now().plusSeconds(lockDurationMinutes * 60)
            val account = lockOrCreateRow(email, userType, null)
            account.lockedUntil = lockUntil
            if (ipAddress != null) {
                val ipRow = lockOrCreateRow(email, userType, ipAddress)
                ipRow.lockedUntil = lockUntil
            }
            true
        }
}
