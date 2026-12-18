package com.piashcse.feature.notification

import com.piashcse.utils.validator.ValidationException
import io.ktor.server.request.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import org.valiktor.functions.isNotEmpty
import org.valiktor.functions.isNotNull
import org.valiktor.validate

/** Supported notification channels and channel/default normalization rules. */
object NotificationChannels {
    const val IN_APP = "IN_APP"
    const val EMAIL = "EMAIL"
    const val SMS = "SMS"
    const val PUSH = "PUSH"
    const val DEFAULT = IN_APP
    const val DEFAULT_PREFERENCE_EVENT = "DEFAULT"
    val SUPPORTED = setOf(IN_APP, EMAIL, SMS, PUSH)

    fun normalizeChannel(channel: String): String {
        val normalized = channel.trim().uppercase()
        if (normalized !in SUPPORTED) {
            throw ValidationException("Invalid channel: $channel. Allowed: ${SUPPORTED.joinToString(", ")}")
        }
        return normalized
    }

    fun normalizeOptional(channel: String?): String? = channel?.trim()?.takeIf { it.isNotBlank() }?.let { normalizeChannel(it) }

    fun tryNormalizeChannel(channel: String?): String? = channel?.trim()?.uppercase()?.takeIf { it in SUPPORTED }

    fun normalizeEventType(eventType: String): String = eventType.trim().uppercase()
}

@Serializable
data class MarkAllReadResponse(
    val markedRead: Long,
)

@Serializable
data class SendNotificationRequest(
    val userId: String,
    val title: String,
    val body: String,
    val channel: String? = null,
    val type: String? = null,
) {
    init {
        validate(this) {
            validate(SendNotificationRequest::userId).isNotNull().isNotEmpty()
            validate(SendNotificationRequest::title).isNotNull().isNotEmpty()
            validate(SendNotificationRequest::body).isNotNull().isNotEmpty()
        }
    }
}

@Serializable
data class UpdateNotificationPreferencesRequest(
    val channel: String,
) {
    init {
        validate(this) {
            validate(UpdateNotificationPreferencesRequest::channel).isNotNull().isNotEmpty()
        }
    }
}
