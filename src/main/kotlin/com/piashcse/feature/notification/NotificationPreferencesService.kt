package com.piashcse.feature.notification

import com.piashcse.utils.validator.ValidationException
import kotlinx.serialization.Serializable

@Serializable
data class NotificationPreferenceResponse(
    val eventType: String,
    val channel: String,
)

@Serializable
data class NotificationPreferencesListResponse(
    val defaultChannel: String,
    val overrides: List<NotificationPreferenceResponse>,
)

class NotificationPreferencesService(
    private val repository: NotificationPreferenceRepository,
) {
    suspend fun resolve(
        userId: String,
        eventType: String,
    ): String? =
        repository.override(userId, NotificationChannels.normalizeEventType(eventType))
            ?: repository.defaultChannel(userId)

    suspend fun get(
        userId: String,
        eventType: String,
    ): NotificationPreferenceResponse {
        val normalized = NotificationChannels.normalizeEventType(eventType)
        val channel =
            repository.override(userId, normalized)
                ?: resolve(userId, normalized)
                ?: NotificationChannels.DEFAULT
        return NotificationPreferenceResponse(normalized, channel)
    }

    suspend fun list(userId: String): NotificationPreferencesListResponse =
        NotificationPreferencesListResponse(
            defaultChannel = repository.defaultChannel(userId) ?: NotificationChannels.DEFAULT,
            overrides = repository.listOverrides(userId),
        )

    suspend fun set(
        userId: String,
        eventType: String,
        channel: String,
    ): NotificationPreferenceResponse {
        if (eventType.isBlank()) throw ValidationException("eventType is required")
        val normalizedEvent = NotificationChannels.normalizeEventType(eventType)
        val normalizedChannel = NotificationChannels.normalizeChannel(channel)
        return repository.upsert(userId, normalizedEvent, normalizedChannel)
    }
}
