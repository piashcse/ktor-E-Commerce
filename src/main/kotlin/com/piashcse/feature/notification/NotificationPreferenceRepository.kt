package com.piashcse.feature.notification

import com.piashcse.database.entities.NotificationDAO
import com.piashcse.database.entities.NotificationPreferenceDAO
import com.piashcse.database.entities.NotificationPreferenceTable
import com.piashcse.database.entities.NotificationTable
import com.piashcse.database.entities.UserTable
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq

interface NotificationPreferenceRepository {
    suspend fun override(
        userId: String,
        eventType: String,
    ): String?

    suspend fun defaultChannel(userId: String): String?

    suspend fun listOverrides(userId: String): List<NotificationPreferenceResponse>

    suspend fun upsert(
        userId: String,
        eventType: String,
        channel: String,
    ): NotificationPreferenceResponse
}

/**
 * Preferences live in the dedicated `notification_preference` table. Event
 * types/channels are case-normalized to uppercase; the global default uses the
 * reserved `DEFAULT` event type. Legacy `notification` rows written by older
 * releases (`type = NOTIFICATION_PREFS`) remain readable as a fallback.
 */
class NotificationPreferenceRepositoryImpl : NotificationPreferenceRepository {
    override suspend fun override(
        userId: String,
        eventType: String,
    ): String? =
        query {
            val normalized = NotificationChannels.normalizeEventType(eventType)
            val user = userId.entityID(UserTable)
            NotificationPreferenceDAO
                .find { NotificationPreferenceTable.userId eq user }
                .toList()
                .firstOrNull { it.eventType.equals(normalized, ignoreCase = true) }
                ?.let { NotificationChannels.tryNormalizeChannel(it.channel) }
        }

    override suspend fun defaultChannel(userId: String): String? =
        query {
            val user = userId.entityID(UserTable)
            val dedicated =
                NotificationPreferenceDAO
                    .find { NotificationPreferenceTable.userId eq user }
                    .toList()
                    .firstOrNull {
                        NotificationChannels.tryNormalizeChannel(it.channel) != null &&
                            it.eventType.equals(NotificationChannels.DEFAULT_PREFERENCE_EVENT, ignoreCase = true)
                    }?.let { NotificationChannels.tryNormalizeChannel(it.channel) }
            if (dedicated != null) return@query dedicated
            // Backward compatibility for rows created before the dedicated table
            // was used for the global default; never used for new writes.
            NotificationDAO
                .find {
                    (NotificationTable.userId eq user) and (NotificationTable.type eq "NOTIFICATION_PREFS")
                }.orderBy(NotificationTable.createdAt to SortOrder.DESC)
                .firstOrNull()
                ?.let { NotificationChannels.tryNormalizeChannel(it.channel) }
        }

    override suspend fun listOverrides(userId: String): List<NotificationPreferenceResponse> =
        query {
            val user = userId.entityID(UserTable)
            NotificationPreferenceDAO
                .find { NotificationPreferenceTable.userId eq user }
                .toList()
                .filter { !it.eventType.equals(NotificationChannels.DEFAULT_PREFERENCE_EVENT, ignoreCase = true) }
                .mapNotNull { row ->
                    val channel = NotificationChannels.tryNormalizeChannel(row.channel) ?: return@mapNotNull null
                    NotificationPreferenceResponse(NotificationChannels.normalizeEventType(row.eventType), channel)
                }.distinctBy { it.eventType }
                .sortedBy { it.eventType }
        }

    override suspend fun upsert(
        userId: String,
        eventType: String,
        channel: String,
    ): NotificationPreferenceResponse =
        query {
            val user = userId.entityID(UserTable)
            val normalizedEvent = NotificationChannels.normalizeEventType(eventType)
            val normalizedChannel = NotificationChannels.normalizeChannel(channel)
            val existing =
                NotificationPreferenceDAO
                    .find { NotificationPreferenceTable.userId eq user }
                    .toList()
                    .firstOrNull { it.eventType.equals(normalizedEvent, ignoreCase = true) }
            if (existing != null) {
                existing.eventType = normalizedEvent
                existing.channel = normalizedChannel
                NotificationPreferenceResponse(normalizedEvent, normalizedChannel)
            } else {
                NotificationPreferenceDAO
                    .new {
                        this.userId = user
                        this.eventType = normalizedEvent
                        this.channel = normalizedChannel
                    }.let { NotificationPreferenceResponse(it.eventType, it.channel) }
            }
        }
}
