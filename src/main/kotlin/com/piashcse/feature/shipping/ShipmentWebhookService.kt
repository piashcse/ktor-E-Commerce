package com.piashcse.feature.shipping

import com.piashcse.constants.OrderStatus
import com.piashcse.constants.ShipmentStatus
import com.piashcse.constants.WebhookEventStatus
import com.piashcse.database.entities.CarrierWebhookEventDAO
import com.piashcse.database.entities.CarrierWebhookEventTable
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.ShipmentDAO
import com.piashcse.database.entities.ShipmentTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.AdminAudit
import com.piashcse.feature.order.OrderEvents
import com.piashcse.service.AppMetrics
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.validator.NotFoundException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq

/** Carrier webhook verification, idempotency and tracking reconciliation. */
class ShipmentWebhookService(
    private val carrier: CarrierGateway,
) {
    private enum class ApplyOutcome {
        PROCESSED,
        UNMATCHED_RETRYABLE,
        IGNORED,
    }

    suspend fun handleWebhook(
        provider: String,
        payload: String,
        signature: String?,
    ): CarrierWebhookResult {
        if (!carrier.provider.equals(provider, ignoreCase = true)) {
            throw NotFoundException("Unknown shipping carrier: $provider")
        }
        if (!carrier.verifyWebhook(payload, signature)) {
            throw ValidationException("Invalid carrier webhook signature")
        }
        val event =
            runCatching { carrier.parseWebhook(payload) }
                .getOrElse { throw ValidationException("Invalid carrier webhook payload") }
        AppMetrics.carrierWebhooks.increment()

        return query {
            val existing =
                CarrierWebhookEventDAO.find {
                    (CarrierWebhookEventTable.provider eq carrier.provider) and
                        (CarrierWebhookEventTable.eventId eq event.eventId)
                }.forUpdate().firstOrNull()
            if (existing != null &&
                (
                    existing.status == WebhookEventStatus.PROCESSED ||
                        existing.status == WebhookEventStatus.IGNORED ||
                        (existing.status == WebhookEventStatus.RECEIVED && existing.processedAt != null)
                )
            ) {
                return@query CarrierWebhookResult(true, duplicate = true, message = "Duplicate webhook ignored")
            }
            val record =
                existing
                    ?: CarrierWebhookEventDAO.new {
                        this.provider = carrier.provider
                        this.eventId = event.eventId
                        this.eventType = event.eventType
                        this.payload = payload
                        this.status = WebhookEventStatus.RECEIVED
                    }
            if (existing != null) {
                record.status = WebhookEventStatus.RECEIVED
                record.error = null
                record.processedAt = null
            }
            val outcome =
                try {
                    applyTrackingEvent(event)
                } catch (e: Exception) {
                    record.status = WebhookEventStatus.FAILED
                    record.error = e.message
                    record.processedAt = currentUtc()
                    return@query CarrierWebhookResult(false, message = "Webhook processing failed; retry")
                }
            when (outcome) {
                ApplyOutcome.PROCESSED -> {
                    record.status = WebhookEventStatus.PROCESSED
                    record.error = null
                    record.processedAt = currentUtc()
                    CarrierWebhookResult(true, message = "Webhook processed")
                }
                ApplyOutcome.IGNORED -> {
                    record.status = WebhookEventStatus.IGNORED
                    record.error = "Terminal/unmatched carrier event ignored"
                    record.processedAt = currentUtc()
                    CarrierWebhookResult(true, message = "Webhook ignored")
                }
                ApplyOutcome.UNMATCHED_RETRYABLE -> {
                    // Keep RECEIVED with no processedAt so the next carrier
                    // retry (or admin replay) can apply it once the label is saved.
                    record.status = WebhookEventStatus.RECEIVED
                    record.error = "No matching shipment yet for ${event.trackingNumber ?: event.providerReference}"
                    record.processedAt = null
                    CarrierWebhookResult(
                        accepted = false,
                        message = "No matching shipment yet; webhook queued for retry",
                    )
                }
            }
        }
    }

    suspend fun replayWebhook(
        eventId: String,
        actorUserId: String,
    ): CarrierWebhookResult =
        query {
            val record =
                CarrierWebhookEventDAO.find {
                    CarrierWebhookEventTable.id eq eventId.entityID(CarrierWebhookEventTable)
                }.forUpdate().firstOrNull() ?: eventId.throwNotFound("Carrier webhook event")
            val event =
                runCatching { carrier.parseWebhook(record.payload) }
                    .getOrElse { error ->
                        record.status = WebhookEventStatus.FAILED
                        record.error = error.message ?: "Invalid stored carrier payload"
                        record.processedAt = currentUtc()
                        AdminAudit.publish(
                            actorUserId,
                            "WEBHOOK_REPLAY_FAILED",
                            "CARRIER_WEBHOOK",
                            eventId,
                            record.error,
                        )
                        return@query CarrierWebhookResult(false, message = "Invalid stored carrier payload")
                    }
            val outcome =
                try {
                    applyTrackingEvent(event)
                } catch (error: Exception) {
                    record.status = WebhookEventStatus.FAILED
                    record.error = error.message
                    record.processedAt = currentUtc()
                    AdminAudit.publish(
                        actorUserId,
                        "WEBHOOK_REPLAY_FAILED",
                        "CARRIER_WEBHOOK",
                        eventId,
                        record.error,
                    )
                    return@query CarrierWebhookResult(false, message = "Webhook replay failed; retry")
                }
            when (outcome) {
                ApplyOutcome.PROCESSED -> {
                    record.status = WebhookEventStatus.PROCESSED
                    record.error = null
                    record.processedAt = currentUtc()
                    AdminAudit.publish(
                        actorUserId,
                        "WEBHOOK_REPLAYED",
                        "CARRIER_WEBHOOK",
                        eventId,
                        "${event.eventType}: ${record.status}",
                    )
                    CarrierWebhookResult(true, message = "Carrier webhook replayed")
                }
                ApplyOutcome.IGNORED -> {
                    record.status = WebhookEventStatus.IGNORED
                    record.error = "Terminal/unmatched carrier event ignored"
                    record.processedAt = currentUtc()
                    AdminAudit.publish(
                        actorUserId,
                        "WEBHOOK_REPLAYED",
                        "CARRIER_WEBHOOK",
                        eventId,
                        "${event.eventType}: ${record.status}",
                    )
                    CarrierWebhookResult(true, message = "Carrier webhook replay ignored terminal event")
                }
                ApplyOutcome.UNMATCHED_RETRYABLE -> {
                    record.status = WebhookEventStatus.RECEIVED
                    record.error = "No matching shipment yet for ${event.trackingNumber ?: event.providerReference}"
                    record.processedAt = null
                    AdminAudit.publish(
                        actorUserId,
                        "WEBHOOK_REPLAY_PENDING",
                        "CARRIER_WEBHOOK",
                        eventId,
                        record.error,
                    )
                    CarrierWebhookResult(false, message = "No matching shipment yet; replay later")
                }
            }
        }

    private fun findShipmentForEvent(event: CarrierWebhookEvent): ShipmentDAO? {
        val reference = event.providerReference?.takeIf { it.isNotBlank() }
        if (reference != null) {
            ShipmentDAO.find { ShipmentTable.providerReference eq reference }
                .forUpdate()
                .firstOrNull()
                ?.let { return it }
        }
        val tracking = event.trackingNumber?.takeIf { it.isNotBlank() } ?: return null
        val matches =
            ShipmentDAO.find { ShipmentTable.trackingNumber eq tracking }
                .forUpdate()
                .toList()
        if (matches.isEmpty()) return null
        return matches.firstOrNull { it.carrier.equals(carrier.provider, ignoreCase = true) } ?: matches.first()
    }

    private fun applyTrackingEvent(event: CarrierWebhookEvent): ApplyOutcome {
        val status = event.status ?: return ApplyOutcome.IGNORED
        val hasIdentifier = !event.trackingNumber.isNullOrBlank() || !event.providerReference.isNullOrBlank()
        if (!hasIdentifier) return ApplyOutcome.IGNORED
        val shipment = findShipmentForEvent(event) ?: return ApplyOutcome.UNMATCHED_RETRYABLE

        if (shipment.status == ShipmentStatus.DELIVERED) return ApplyOutcome.PROCESSED
        // Keep happy-path statuses monotonic. Terminal exceptions may still
        // override (carrier reports a return/failure after transit).
        val rank =
            mapOf(
                ShipmentStatus.PENDING to 0,
                ShipmentStatus.LABEL_PURCHASED to 1,
                ShipmentStatus.IN_TRANSIT to 2,
                ShipmentStatus.DELIVERED to 3,
            )
        if (status in rank && (rank[shipment.status] ?: -1) > (rank[status] ?: -1)) return ApplyOutcome.PROCESSED
        shipment.status = status
        if (status == ShipmentStatus.DELIVERED) {
            shipment.deliveredAt = currentUtc()
            val order = OrderDAO.findById(shipment.orderId.value) ?: return ApplyOutcome.PROCESSED
            val relevantShipments =
                ShipmentDAO.find { ShipmentTable.orderId eq order.id }
                    .filter { it.status !in listOf(ShipmentStatus.CANCELED, ShipmentStatus.FAILED) }
            val allDelivered =
                relevantShipments.isNotEmpty() && relevantShipments.all { it.status == ShipmentStatus.DELIVERED }
            if (allDelivered && order.status == OrderStatus.SHIPPED) {
                val from = order.status
                order.status = OrderStatus.DELIVERED
                order.deliveredDate = currentUtc()
                OrderEvents.statusChangedTx(order, from, OrderStatus.DELIVERED, order.trackingNumber)
            }
        }
        return ApplyOutcome.PROCESSED
    }
}
