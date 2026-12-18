@file:Suppress("LongMethod", "LoopWithTooManyJumpStatements")

package com.piashcse.service

import com.piashcse.database.entities.AnalyticsEventTable
import com.piashcse.database.entities.BlacklistedTokenTable
import com.piashcse.database.entities.CarrierWebhookEventTable
import com.piashcse.database.entities.CartItemTable
import com.piashcse.database.entities.DigitalEntitlementTable
import com.piashcse.database.entities.LoginAttemptTable
import com.piashcse.database.entities.NotificationTable
import com.piashcse.database.entities.OtpAttemptTable
import com.piashcse.database.entities.OutboxDeadLetterTable
import com.piashcse.database.entities.OutboxTable
import com.piashcse.database.entities.PasskeyChallengeTable
import com.piashcse.database.entities.PaymentChargeLockTable
import com.piashcse.database.entities.PaymentWebhookEventTable
import com.piashcse.database.entities.RefreshTokenTable
import com.piashcse.database.entities.SupportAttachmentTable
import com.piashcse.database.entities.SupportTicketTable
import com.piashcse.database.entities.base.BaseIdTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.utils.common.AppClock
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import kotlinx.coroutines.*
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.slf4j.LoggerFactory
import java.time.Duration

/**
 * Daily retention job. Flyway is the schema source of truth, but these tables
 * grow monotonically without a cleanup policy:
 * - published outbox rows
 * - expired/revoked refresh tokens
 * - expired blacklisted access tokens
 * - old login/OTP attempt counters
 * - read notifications
 * - provider webhook inboxes (90 days)
 * - analytics events (13 months)
 * - expired digital entitlements
 * - idle carts (30 days)
 * - resolved support tickets (3 years)
 *
 * Deletes are chunked in separate transactions so a large purge does not hold
 * long locks or bloat a single transaction; every deleted row is counted in
 * the retention metric.
 */
object MaintenanceCleanup {
    private val log = LoggerFactory.getLogger(MaintenanceCleanup::class.java)
    private const val BATCH_SIZE = 500
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        if (job != null) return
        job =
            scope.launch {
                while (isActive) {
                    try {
                        clean()
                        AppMetrics.retentionCleanupRuns.increment()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppMetrics.retentionCleanupFailures.increment()
                        log.error("Maintenance cleanup failed", e)
                    }
                    delay(Duration.ofHours(24).toMillis())
                }
            }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    suspend fun clean(): Int {
        val now = AppClock.now()
        val nowLocal = currentUtc()
        var purged = 0

        val outboxCutoff = nowLocal.minusDays(7)
        purged +=
            deleteBatched(OutboxTable) {
                (OutboxTable.publishedAt.isNotNull()) and
                    (OutboxTable.publishedAt less outboxCutoff)
            }

        val refreshExpiry = now
        val refreshRevokedCutoff = now.minus(Duration.ofDays(30))
        purged +=
            deleteBatched(RefreshTokenTable) {
                (RefreshTokenTable.expiresAt less refreshExpiry) or
                    (
                        RefreshTokenTable.revokedAt.isNotNull() and
                            (RefreshTokenTable.revokedAt less refreshRevokedCutoff)
                    )
            }

        val blacklistCutoff = now.minus(Duration.ofDays(2))
        purged +=
            deleteBatched(BlacklistedTokenTable) {
                BlacklistedTokenTable.blacklistedAt less blacklistCutoff
            }

        val attemptsCutoff = nowLocal.minusDays(30)
        purged +=
            deleteBatched(LoginAttemptTable) {
                (LoginAttemptTable.createdAt less attemptsCutoff) and
                    (LoginAttemptTable.lockedUntil.isNull())
            }

        purged +=
            deleteBatched(OtpAttemptTable) {
                (OtpAttemptTable.createdAt less attemptsCutoff) and
                    (OtpAttemptTable.lockedUntil.isNull())
            }

        val notificationCutoff = nowLocal.minusDays(365)
        purged +=
            deleteBatched(NotificationTable) {
                (NotificationTable.isRead eq true) and
                    (NotificationTable.type neq "NOTIFICATION_PREFS") and
                    (NotificationTable.createdAt less notificationCutoff)
            }

        val deadLetterCutoff = nowLocal.minusDays(90)
        purged +=
            deleteBatched(OutboxDeadLetterTable) {
                OutboxDeadLetterTable.createdAt less deadLetterCutoff
            }

        purged +=
            deleteBatched(PasskeyChallengeTable) {
                PasskeyChallengeTable.expiresAt less nowLocal
            }

        purged +=
            deleteBatched(PaymentChargeLockTable) {
                PaymentChargeLockTable.lockedUntil less nowLocal
            }

        // Provider webhook payloads are only needed for replay/debugging for 90 days.
        purged +=
            deleteBatched(PaymentWebhookEventTable) {
                PaymentWebhookEventTable.receivedAt less deadLetterCutoff
            }
        purged +=
            deleteBatched(CarrierWebhookEventTable) {
                CarrierWebhookEventTable.receivedAt less deadLetterCutoff
            }

        // Analytics identifiers/events roll out after 13 months.
        val analyticsCutoff = nowLocal.minusMonths(13)
        purged +=
            deleteBatched(AnalyticsEventTable) {
                AnalyticsEventTable.occurredAt less analyticsCutoff
            }

        purged +=
            deleteBatched(DigitalEntitlementTable) {
                (DigitalEntitlementTable.expiresAt.isNotNull()) and
                    (DigitalEntitlementTable.expiresAt less nowLocal)
            }

        // Abandoned carts are removed after 30 idle days. `createdAt`
        // never changes when the cart is used, so use the latest of
        // updatedAt/createdAt.
        val cartCutoff = nowLocal.minusDays(30)
        purged +=
            deleteBatched(CartItemTable) {
                (CartItemTable.updatedAt.isNotNull() and (CartItemTable.updatedAt less cartCutoff)) or
                    (CartItemTable.updatedAt.isNull() and (CartItemTable.createdAt less cartCutoff))
            }

        // Closed support tickets follow the 3-year retention window. Delete
        // attachment files on disk before removing their ticket rows.
        val ticketCutoff = nowLocal.minusYears(3)
        while (true) {
            val ticketIds =
                query {
                    SupportTicketTable
                        .select(SupportTicketTable.id)
                        .where {
                            (SupportTicketTable.resolvedAt.isNotNull()) and
                                (SupportTicketTable.resolvedAt less ticketCutoff)
                        }.limit(BATCH_SIZE)
                        .map { it[SupportTicketTable.id].value }
                }
            if (ticketIds.isEmpty()) break
            val entityIds = ticketIds.map { it.entityID(SupportTicketTable) }
            val storageNames =
                query {
                    SupportAttachmentTable
                        .selectAll()
                        .where { SupportAttachmentTable.ticketId inList entityIds }
                        .map { it[SupportAttachmentTable.storageName] }
                }
            storageNames.forEach { UploadService.delete(UploadPurpose.SUPPORT, it) }
            val deleted =
                query {
                    SupportTicketTable.deleteWhere { SupportTicketTable.id inList entityIds }
                }
            purged += deleted
            if (deleted < BATCH_SIZE) break
        }

        if (purged > 0) AppMetrics.retentionPurged.increment(purged.toDouble())
        return purged
    }

    private suspend fun <T : BaseIdTable> deleteBatched(
        table: T,
        predicate: () -> Op<Boolean>,
    ): Int {
        var total = 0
        while (true) {
            val ids =
                query {
                    table
                        .select(table.id)
                        .where(predicate)
                        .limit(BATCH_SIZE)
                        .map { it[table.id] }
                }
            if (ids.isEmpty()) break
            val deleted = query { table.deleteWhere { table.id inList ids } }
            total += deleted
            if (ids.size < BATCH_SIZE) break
        }
        return total
    }
}
