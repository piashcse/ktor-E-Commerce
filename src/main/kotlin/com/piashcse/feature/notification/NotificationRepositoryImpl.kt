package com.piashcse.feature.notification

import com.piashcse.constants.UserType
import com.piashcse.database.entities.NotificationDAO
import com.piashcse.database.entities.NotificationTable
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.ShopTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.UserTable
import com.piashcse.utils.common.CursorPage
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.common.cursorPage
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.readQuery
import com.piashcse.utils.extension.requireSellerByUserId
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll

class NotificationRepositoryImpl(
    private val dispatcher: NotificationDispatcher,
) : NotificationRepository {
    private val preferences = NotificationPreferenceRepositoryImpl()

    private fun NotificationDAO.toResponse() =
        NotificationResponse(
            id = id.value,
            channel = channel,
            type = type,
            title = title,
            body = body,
            resourceType = resourceType,
            resourceId = resourceId,
            isRead = isRead,
            createdAt = createdAt.toUtcString(),
        )

    companion object {
        const val DEFAULT_CHANNEL = "IN_APP"
        const val DEFAULT_SEND_TYPE = "ANNOUNCEMENT"
        private const val PREFS_TYPE = "NOTIFICATION_PREFS"
    }

    override suspend fun list(
        userId: String,
        limit: Int,
        offset: Int,
        unreadOnly: Boolean,
    ) = readQuery {
        NotificationTable
            .selectAll()
            .andWhere { NotificationTable.userId eq userId }
            .also { q ->
                // Legacy preference rows share this table; they are never
                // user-visible notifications.
                q.andWhere { NotificationTable.type neq PREFS_TYPE }
                if (unreadOnly) q.andWhere { NotificationTable.isRead eq false }
                q.orderBy(NotificationTable.createdAt to SortOrder.DESC)
            }.toPaginatedResponse(limit, offset) { NotificationDAO.wrapRow(it).toResponse() }
    }

    override suspend fun listCursor(
        userId: String,
        limit: Int,
        cursor: String?,
        unreadOnly: Boolean,
    ): CursorPage<NotificationResponse> =
        readQuery {
            val query =
                NotificationTable.selectAll().andWhere {
                    (NotificationTable.userId eq userId) and (NotificationTable.type neq PREFS_TYPE)
                }
            if (unreadOnly) query.andWhere { NotificationTable.isRead eq false }
            query.cursorPage(limit, cursor, NotificationTable.createdAt, NotificationTable.id) {
                NotificationDAO.wrapRow(it).toResponse()
            }
        }

    override suspend fun unreadCount(userId: String): Long =
        readQuery {
            NotificationDAO
                .find {
                    (NotificationTable.userId eq userId) and
                        (NotificationTable.isRead eq false) and
                        (NotificationTable.type neq PREFS_TYPE)
                }.count()
        }

    override suspend fun markRead(
        userId: String,
        notificationId: String,
    ) = query {
        val n = NotificationDAO.findById(notificationId) ?: notificationId.throwNotFound("Notification")
        if (n.userId.value != userId) notificationId.throwNotFound("Notification")
        n.isRead = true
        n.toResponse()
    }

    override suspend fun markAllRead(userId: String): Long =
        query {
            val unread =
                NotificationDAO
                    .find {
                        (NotificationTable.userId eq userId) and
                            (NotificationTable.isRead eq false) and
                            (NotificationTable.type neq PREFS_TYPE)
                    }.toList()
            unread.forEach { it.isRead = true }
            unread.size.toLong()
        }

    override suspend fun send(
        actorUserId: String,
        actorType: UserType?,
        userId: String,
        title: String,
        body: String,
        channel: String?,
        type: String?,
    ): NotificationResponse {
        val normalizedType = type?.takeIf { it.isNotBlank() }?.uppercase() ?: DEFAULT_SEND_TYPE
        if (normalizedType == PREFS_TYPE) throw ValidationException("Reserved notification type")
        val explicitChannel = NotificationChannels.normalizeOptional(channel)
        if (title.isBlank()) throw ValidationException("Notification title cannot be blank")
        if (body.isBlank()) throw ValidationException("Notification body cannot be blank")
        val resolvedChannel =
            explicitChannel
                ?: dispatcher.resolveChannel(userId, normalizedType).takeIf { it.isNotBlank() }
                ?: DEFAULT_CHANNEL
        val (notification, message) =
            query {
                val recipient = UserDAO.findById(userId) ?: userId.throwNotFound("User")
                when (actorType) {
                    UserType.SELLER -> {
                        val shopId =
                            requireSellerByUserId(actorUserId).shopId?.value
                                ?: throw ForbiddenException("Seller has no shop")
                        val orderedFromShop =
                            OrderDAO
                                .find {
                                    (OrderTable.userId eq userId.entityID(UserTable)) and
                                        (OrderTable.shopId eq shopId.entityID(ShopTable))
                                }.firstOrNull() != null
                        if (!orderedFromShop) {
                            throw ForbiddenException("Seller may only notify customers of their own shop")
                        }
                    }
                    UserType.ADMIN, UserType.SUPER_ADMIN -> Unit
                    else -> throw ForbiddenException("Insufficient permissions to send notifications")
                }

                val row =
                    NotificationDAO.new {
                        this.userId = userId.entityID(UserTable)
                        this.channel = resolvedChannel
                        this.type = normalizedType
                        this.title = title
                        this.body = body
                    }
                row.toResponse() to
                    NotificationMessage(
                        userId = userId,
                        email = recipient.email,
                        eventType = normalizedType,
                        title = title,
                        body = body,
                        channel = explicitChannel,
                    )
            }
        // External channel delivery happens after the inbox row commits. The
        // response reports DELIVERED/SKIPPED/FAILED so clients can render status.
        val outcome = dispatcher.deliverExternal(message, defaultChannel = resolvedChannel)
        return notification.copy(deliveryStatus = outcome.status)
    }

    override suspend fun getPreferences(userId: String): NotificationPreferencesResponse =
        NotificationPreferencesResponse(
            userId,
            preferences.defaultChannel(userId) ?: DEFAULT_CHANNEL,
        )

    override suspend fun updatePreferences(
        userId: String,
        channel: String,
    ): NotificationPreferencesResponse {
        query {
            UserDAO.findById(userId) ?: userId.throwNotFound("User")
        }
        val normalized = NotificationChannels.normalizeChannel(channel)
        preferences.upsert(userId, NotificationChannels.DEFAULT_PREFERENCE_EVENT, normalized)
        return NotificationPreferencesResponse(userId, normalized)
    }
}
