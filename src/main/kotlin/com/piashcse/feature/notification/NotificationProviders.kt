package com.piashcse.feature.notification

import com.piashcse.config.DotEnvConfig
import com.piashcse.database.entities.NotificationDAO
import com.piashcse.database.entities.NotificationTable
import com.piashcse.database.entities.UserTable
import com.piashcse.utils.email.EmailSender
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import kotlinx.coroutines.CancellationException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.slf4j.LoggerFactory

data class NotificationMessage(
    val userId: String,
    val email: String?,
    val eventType: String,
    val title: String,
    val body: String,
    val resourceType: String? = null,
    val resourceId: String? = null,
    /** Explicit delivery channel; null means use the user's preference (in-app is always written). */
    val channel: String? = null,
    /** Stable per-recipient event idempotency key for in-app deduplication. */
    val dedupeKey: String? = null,
)

data class NotificationDeliveryOutcome(
    val status: String,
    val channel: String? = null,
    val message: String? = null,
    val cause: Throwable? = null,
) {
    companion object {
        const val DELIVERED = "DELIVERED"
        const val SKIPPED = "SKIPPED"
        const val FAILED = "FAILED"
    }
}

interface NotificationProvider {
    val channel: String

    /** False when the provider is not configured; dispatcher reports SKIPPED without calling send. */
    fun isAvailable(): Boolean = true

    suspend fun send(message: NotificationMessage): Boolean
}

class InAppNotificationProvider : NotificationProvider {
    override val channel = NotificationChannels.IN_APP

    override suspend fun send(message: NotificationMessage): Boolean {
        val key = message.dedupeKey?.takeIf { it.isNotBlank() }
        query {
            val user = message.userId.entityID(UserTable)
            if (key != null) {
                val exists =
                    NotificationDAO
                        .find {
                            (NotificationTable.userId eq user) and (NotificationTable.eventKey eq key)
                        }.any()
                if (exists) return@query
            }
            NotificationDAO.new {
                userId = user
                channel = message.channel?.let { NotificationChannels.tryNormalizeChannel(it) }
                    ?: NotificationChannels.IN_APP
                type = message.eventType
                title = message.title
                body = message.body
                resourceType = message.resourceType
                resourceId = message.resourceId
                eventKey = key
            }
        }
        return true
    }
}

class EmailNotificationProvider : NotificationProvider {
    override val channel = NotificationChannels.EMAIL

    override fun isAvailable(): Boolean =
        runCatching {
            DotEnvConfig.emailUsername.isNotBlank() && DotEnvConfig.emailHost.isNotBlank()
        }.getOrDefault(false)

    override suspend fun send(message: NotificationMessage): Boolean {
        val to = message.email?.takeIf { it.isNotBlank() } ?: return false
        return EmailSender.send(to, message.title, message.body)
    }
}

/**
 * SMS/push adapters are intentionally inert until a provider is configured;
 * dispatcher reports SKIPPED so callers can distinguish "not configured" from
 * a failed delivery.
 */
class SmsNotificationProvider : NotificationProvider {
    private val log = LoggerFactory.getLogger(SmsNotificationProvider::class.java)
    override val channel = NotificationChannels.SMS

    override fun isAvailable(): Boolean = false

    override suspend fun send(message: NotificationMessage): Boolean {
        log.info("SMS provider not configured; skipped ${message.eventType} for user ${message.userId}")
        return false
    }
}

class PushNotificationProvider : NotificationProvider {
    private val log = LoggerFactory.getLogger(PushNotificationProvider::class.java)
    override val channel = NotificationChannels.PUSH

    override fun isAvailable(): Boolean = false

    override suspend fun send(message: NotificationMessage): Boolean {
        log.info("Push provider not configured; skipped ${message.eventType} for user ${message.userId}")
        return false
    }
}

/**
 * Delivers every event to the in-app inbox and to the user's preferred extra
 * channel, or only to an explicit channel when [NotificationMessage.channel] is
 * supplied. IN_APP is the default so the API-reported default and delivery agree.
 */
class NotificationDispatcher(
    private val preferences: NotificationPreferencesService,
) {
    private val providers =
        listOf(
            InAppNotificationProvider(),
            EmailNotificationProvider(),
            SmsNotificationProvider(),
            PushNotificationProvider(),
        ).associateBy { it.channel }

    suspend fun resolveChannel(
        userId: String,
        eventType: String,
    ): String =
        NotificationChannels.tryNormalizeChannel(preferences.resolve(userId, eventType))
            ?: NotificationChannels.DEFAULT

    suspend fun dispatch(
        message: NotificationMessage,
        defaultChannel: String = NotificationChannels.IN_APP,
    ): NotificationDeliveryOutcome {
        val inApp = providers.getValue(NotificationChannels.IN_APP)
        val inAppFailure =
            try {
                inApp.send(message)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e
            }
        if (inAppFailure != null) {
            return NotificationDeliveryOutcome(
                NotificationDeliveryOutcome.FAILED,
                NotificationChannels.IN_APP,
                inAppFailure.message ?: "In-app notification failed",
                inAppFailure,
            )
        }
        return deliverExternal(message, defaultChannel)
    }

    /**
     * Sends only the explicit or preferred extra channel (no duplicate in-app
     * row). Returns a status describing delivered/skipped/failed delivery.
     */
    suspend fun deliverExternal(
        message: NotificationMessage,
        defaultChannel: String = NotificationChannels.IN_APP,
    ): NotificationDeliveryOutcome {
        val explicit = message.channel?.let { NotificationChannels.normalizeChannel(it) }
        val effective =
            explicit
                ?: NotificationChannels.tryNormalizeChannel(preferences.resolve(message.userId, message.eventType))
                ?: NotificationChannels.tryNormalizeChannel(defaultChannel)
                ?: NotificationChannels.DEFAULT
        if (effective == NotificationChannels.IN_APP) {
            return NotificationDeliveryOutcome(NotificationDeliveryOutcome.DELIVERED, effective)
        }
        val provider =
            providers[effective]
                ?: return NotificationDeliveryOutcome(
                    NotificationDeliveryOutcome.SKIPPED,
                    effective,
                    "Unsupported notification channel: $effective",
                )
        if (!provider.isAvailable()) {
            return NotificationDeliveryOutcome(
                NotificationDeliveryOutcome.SKIPPED,
                effective,
                "Provider unavailable for $effective",
            )
        }
        return try {
            if (provider.send(message)) {
                NotificationDeliveryOutcome(NotificationDeliveryOutcome.DELIVERED, effective)
            } else {
                NotificationDeliveryOutcome(
                    NotificationDeliveryOutcome.FAILED,
                    effective,
                    "Delivery failed for $effective",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            NotificationDeliveryOutcome(
                NotificationDeliveryOutcome.FAILED,
                effective,
                e.message ?: "Delivery failed for $effective",
                e,
            )
        }
    }
}
