package com.piashcse.feature.shipping

import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentMethod
import com.piashcse.constants.ShipmentStatus
import com.piashcse.constants.UserType
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderItemTable
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.ShipmentDAO
import com.piashcse.database.entities.ShipmentItemDAO
import com.piashcse.database.entities.ShipmentTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.feature.order.OrderEvents
import com.piashcse.utils.db.isUniqueViolation
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.requireOrderAccess
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.validator.ConflictException
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq

/** Carrier label purchase, idempotency and shipment/order transitions. */
internal class ShipmentLabelService(
    private val carrier: CarrierGateway,
) {
    private data class ReplayState(
        val shipmentId: String,
        val status: ShipmentStatus,
        val rateId: String?,
        val response: ShipmentResponse?,
    )

    private data class PurchaseContext(
        val shipmentId: String,
        val orderId: String,
        val rateId: String,
        val idempotencyKey: String?,
    )

    private data class CancelContext(
        val shipmentId: String,
        val status: ShipmentStatus,
        val providerReference: String?,
        val trackingNumber: String?,
        val carrier: String,
    )

    private fun requireShippingActor(
        order: OrderDAO,
        userId: String,
    ) {
        val user = UserDAO.findById(userId) ?: userId.throwNotFound("User")
        if (user.userType !in listOf(UserType.SELLER, UserType.ADMIN, UserType.SUPER_ADMIN)) {
            throw ForbiddenException("Only sellers and admins can purchase shipping labels")
        }
        requireOrderAccess(order.userId.value, order.shopId?.value, userId, user.userType)
    }

    private suspend fun findReplay(
        orderId: String,
        userId: String,
        key: String,
    ): ReplayState? =
        query {
            val order = OrderDAO.findById(orderId) ?: orderId.throwNotFound("Order")
            requireShippingActor(order, userId)
            val shipment =
                ShipmentDAO.find {
                    (ShipmentTable.orderId eq order.id) and (ShipmentTable.idempotencyKey eq key)
                }.forUpdate().firstOrNull() ?: return@query null
            when (shipment.status) {
                ShipmentStatus.FAILED -> {
                    // A definitive carrier failure never created a label, so the
                    // retry may allocate again with the same client key.
                    shipment.delete()
                    null
                }
                ShipmentStatus.CANCELED -> throw ConflictException("Shipment with this idempotencyKey was canceled")
                ShipmentStatus.PENDING ->
                    ReplayState(
                        shipment.id.value,
                        shipment.status,
                        shipment.rateId,
                        null,
                    )
                else ->
                    ReplayState(
                        shipment.id.value,
                        shipment.status,
                        shipment.rateId,
                        shipment.toShipmentResponse(),
                    )
            }
        }

    suspend fun purchaseLabel(
        orderId: String,
        userId: String,
        request: PurchaseShipmentRequest,
    ): ShipmentResponse {
        if (request.rateId.isBlank()) throw ValidationException("rateId is required")
        val idempotencyKey = request.idempotencyKey?.takeIf { it.isNotBlank() }?.trim()
        if (idempotencyKey != null && idempotencyKey.length > 100) {
            throw ValidationException("idempotencyKey cannot exceed 100 characters")
        }

        if (idempotencyKey != null) {
            val existing = findReplay(orderId, userId, idempotencyKey)
            if (existing != null) {
                return handleReplay(existing, orderId, userId, request.rateId, idempotencyKey)
            }
        }

        // Reserve the allocation before calling the carrier. A PENDING shipment
        // counts against shipped quantities, so concurrent purchases cannot
        // allocate the same units; only a definitive carrier failure frees them.
        val shipmentId =
            try {
                query {
                    val finalAllocation = ShipmentAllocation.planTx(orderId, userId, request.items)
                    val order = OrderDAO.findById(orderId) ?: orderId.throwNotFound("Order")
                    val reservation =
                        ShipmentDAO.new {
                            this.orderId = order.id
                            this.carrier = this@ShipmentLabelService.carrier.provider
                            this.rateId = request.rateId
                            this.idempotencyKey = idempotencyKey
                            this.status = ShipmentStatus.PENDING
                            this.currency = order.currency
                        }
                    finalAllocation.forEach { line ->
                        ShipmentItemDAO.new {
                            this.shipmentId = reservation.id
                            this.orderItemId = line.orderItemId.entityID(OrderItemTable)
                            this.quantity = line.quantity
                        }
                    }
                    reservation.id.value
                }
            } catch (error: Exception) {
                if (error.isUniqueViolation() && idempotencyKey != null) {
                    val existing = findReplay(orderId, userId, idempotencyKey)
                    if (existing != null) {
                        return handleReplay(existing, orderId, userId, request.rateId, idempotencyKey)
                    }
                    throw ConflictException("Shipment with this idempotencyKey is already being created")
                }
                if (error.isUniqueViolation()) throw ConflictException("Shipment is already being created")
                throw error
            }
        return purchaseReservedShipment(shipmentId, orderId, userId, request.rateId)
    }

    private suspend fun handleReplay(
        existing: ReplayState,
        orderId: String,
        userId: String,
        requestedRateId: String,
        idempotencyKey: String,
    ): ShipmentResponse {
        existing.response?.let { return it }
        if (existing.status != ShipmentStatus.PENDING) {
            throw ConflictException("Shipment with this idempotencyKey is ${existing.status}")
        }
        if (existing.rateId != null && existing.rateId != requestedRateId) {
            throw ConflictException("idempotencyKey was already used with a different rateId")
        }
        // Never return a PENDING label as success: retry the carrier call with
        // the same stable provider idempotency key so a crash after carrier
        // creation reconciles the existing label instead of buying another.
        return purchaseReservedShipment(
            existing.shipmentId,
            orderId,
            userId,
            existing.rateId ?: requestedRateId,
            idempotencyKey,
        )
    }

    private suspend fun purchaseReservedShipment(
        shipmentId: String,
        orderId: String,
        userId: String,
        fallbackRateId: String,
        clientIdempotencyKey: String? = null,
    ): ShipmentResponse {
        val context =
            query {
                val shipment =
                    ShipmentDAO.find { ShipmentTable.id eq shipmentId.entityID(ShipmentTable) }
                        .forUpdate()
                        .firstOrNull() ?: shipmentId.throwNotFound("Shipment")
                when (shipment.status) {
                    ShipmentStatus.PENDING -> {
                        val order =
                            OrderDAO.findById(shipment.orderId.value)
                                ?: shipment.orderId.value.throwNotFound("Order")
                        requireShippingActor(order, userId)
                        if (order.status == OrderStatus.CANCELED) {
                            throw ValidationException("Order is canceled")
                        }
                        val storedKey = shipment.idempotencyKey
                        if (clientIdempotencyKey != null && storedKey != null && storedKey != clientIdempotencyKey) {
                            throw ConflictException("idempotencyKey does not match the shipment")
                        }
                        PurchaseContext(
                            shipmentId = shipment.id.value,
                            orderId = order.id.value,
                            rateId = shipment.rateId ?: fallbackRateId,
                            idempotencyKey = storedKey,
                        )
                    }
                    ShipmentStatus.LABEL_PURCHASED,
                    ShipmentStatus.IN_TRANSIT,
                    ShipmentStatus.DELIVERED,
                    ShipmentStatus.RETURNED,
                    -> null
                    else -> throw ConflictException("Shipment cannot be purchased in status ${shipment.status}")
                }
            }
        if (context == null) {
            return query {
                val shipment = ShipmentDAO.findById(shipmentId) ?: shipmentId.throwNotFound("Shipment")
                shipment.toShipmentResponse()
            }
        }

        // Stable provider idempotency key: the same shipment row always sends
        // the same key on retry, including after a crash/timeout.
        val label =
            carrier.purchaseLabel(
                CarrierLabelRequest(
                    rateId = context.rateId,
                    orderId = context.orderId,
                    idempotencyKey = context.shipmentId,
                ),
            )
        if (!label.success) {
            if (label.definitive) {
                query {
                    val shipment =
                        ShipmentDAO.find { ShipmentTable.id eq context.shipmentId.entityID(ShipmentTable) }
                            .forUpdate()
                            .firstOrNull()
                    if (shipment?.status == ShipmentStatus.PENDING) {
                        shipment.status = ShipmentStatus.FAILED
                    }
                }
                throw ValidationException(label.message ?: "Carrier label purchase failed")
            }
            // Ambiguous provider outcome (timeout/5xx/queued): a label may have
            // been created, so keep PENDING and let the caller retry the same key.
            throw ValidationException(
                label.message ?: "Carrier label purchase is pending; retry with the same idempotencyKey",
            )
        }

        return query {
            val shipment =
                ShipmentDAO.find { ShipmentTable.id eq context.shipmentId.entityID(ShipmentTable) }
                    .forUpdate()
                    .firstOrNull() ?: context.shipmentId.throwNotFound("Shipment")
            if (shipment.status != ShipmentStatus.PENDING) {
                if (shipment.status in SUCCESS_STATUSES) {
                    return@query shipment.toShipmentResponse()
                }
                throw ConflictException("Shipment cannot be finalized from status ${shipment.status}")
            }
            val order =
                OrderDAO.find { OrderTable.id eq orderId.entityID(OrderTable) }
                    .forUpdate()
                    .firstOrNull() ?: orderId.throwNotFound("Order")
            val now = currentUtc()
            shipment.carrier = label.carrier ?: carrier.provider
            shipment.service = label.service
            shipment.trackingNumber = label.trackingNumber
            shipment.labelUrl = label.labelUrl
            shipment.providerReference = label.providerReference
            shipment.rateAmount = label.amount
            shipment.currency = label.currency
            shipment.status = ShipmentStatus.LABEL_PURCHASED
            shipment.shippedAt = now
            if (ShipmentAllocation.allUnitsShipped(order)) {
                if (order.status == OrderStatus.PAID) {
                    val from = order.status
                    order.status = OrderStatus.SHIPPED
                    order.shippingDate = now
                    label.trackingNumber?.let { order.trackingNumber = it }
                    OrderEvents.statusChangedTx(order, from, OrderStatus.SHIPPED, order.trackingNumber)
                } else {
                    label.trackingNumber?.let { order.trackingNumber = it }
                }
            }
            shipment.toShipmentResponse()
        }
    }

    suspend fun createManualShipment(
        orderId: String,
        userId: String,
        request: ManualShipmentRequest,
    ): ShipmentResponse {
        val trackingNumber = request.trackingNumber.trim()
        if (trackingNumber.isBlank()) throw ValidationException("trackingNumber is required")
        if (trackingNumber.length > 100) throw ValidationException("trackingNumber cannot exceed 100 characters")
        val idempotencyKey = request.idempotencyKey?.takeIf { it.isNotBlank() }?.trim()
        if (idempotencyKey != null && idempotencyKey.length > 100) {
            throw ValidationException("idempotencyKey cannot exceed 100 characters")
        }
        if (idempotencyKey != null) {
            val replay =
                query {
                    val order = OrderDAO.findById(orderId) ?: orderId.throwNotFound("Order")
                    requireShippingActor(order, userId)
                    ShipmentDAO.find {
                        (ShipmentTable.orderId eq order.id) and (ShipmentTable.idempotencyKey eq idempotencyKey)
                    }.forUpdate().firstOrNull()?.let { shipment ->
                        when (shipment.status) {
                            ShipmentStatus.FAILED -> {
                                shipment.delete()
                                null
                            }
                            ShipmentStatus.CANCELED -> throw ConflictException(
                                "Shipment with this idempotencyKey was canceled",
                            )
                            ShipmentStatus.PENDING -> throw ConflictException(
                                "Shipment with this idempotencyKey is already being created",
                            )
                            else -> shipment.toShipmentResponse()
                        }
                    }
                }
            if (replay != null) return replay
        }

        return try {
            query {
                val allocation =
                    ShipmentAllocation.planTx(orderId, userId, request.items, allowOfflineShipment = true)
                val order =
                    OrderDAO.find { OrderTable.id eq orderId.entityID(OrderTable) }
                        .forUpdate()
                        .firstOrNull() ?: orderId.throwNotFound("Order")
                val now = currentUtc()
                val shipment =
                    ShipmentDAO.new {
                        this.orderId = order.id
                        carrier = request.carrier.trim().uppercase().ifBlank { "MANUAL" }.take(50)
                        service = request.service?.trim()?.takeIf { it.isNotEmpty() }?.take(100)
                        this.trackingNumber = trackingNumber
                        this.idempotencyKey = idempotencyKey
                        status = ShipmentStatus.IN_TRANSIT
                        currency = order.currency
                        shippedAt = now
                    }
                allocation.forEach { line ->
                    ShipmentItemDAO.new {
                        this.shipmentId = shipment.id
                        this.orderItemId = line.orderItemId.entityID(OrderItemTable)
                        this.quantity = line.quantity
                    }
                }
                val offlineEligible =
                    order.status == OrderStatus.CONFIRMED &&
                        order.paymentMethod in listOf(PaymentMethod.COD, PaymentMethod.BANK_TRANSFER)
                if (ShipmentAllocation.allUnitsShipped(order)) {
                    if (order.status == OrderStatus.PAID || offlineEligible) {
                        val from = order.status
                        order.status = OrderStatus.SHIPPED
                        order.shippingDate = now
                        order.trackingNumber = trackingNumber
                        OrderEvents.statusChangedTx(order, from, OrderStatus.SHIPPED, trackingNumber)
                    } else if (order.status == OrderStatus.SHIPPED) {
                        order.trackingNumber = trackingNumber
                    }
                } else if (order.status == OrderStatus.PAID || order.status == OrderStatus.SHIPPED) {
                    order.trackingNumber = trackingNumber
                }
                shipment.toShipmentResponse(allocation)
            }
        } catch (error: Exception) {
            if (error.isUniqueViolation() && idempotencyKey != null) {
                query {
                    val order = OrderDAO.findById(orderId) ?: orderId.throwNotFound("Order")
                    requireShippingActor(order, userId)
                    ShipmentDAO.find {
                        (ShipmentTable.orderId eq order.id) and (ShipmentTable.idempotencyKey eq idempotencyKey)
                    }.firstOrNull()?.toShipmentResponse()
                }?.let { return it }
                throw ConflictException("Shipment with this idempotencyKey is already being created")
            }
            if (error.isUniqueViolation()) throw ConflictException("Shipment is already being created")
            throw error
        }
    }

    suspend fun cancelShipment(
        shipmentId: String,
        userId: String,
    ): ShipmentResponse {
        val context =
            query {
                val shipment =
                    ShipmentDAO.find { ShipmentTable.id eq shipmentId.entityID(ShipmentTable) }
                        .forUpdate()
                        .firstOrNull() ?: shipmentId.throwNotFound("Shipment")
                val order =
                    OrderDAO.findById(shipment.orderId.value)
                        ?: shipment.orderId.value.throwNotFound("Order")
                requireShippingActor(order, userId)
                if (shipment.status == ShipmentStatus.CANCELED) {
                    return@query CancelContext(
                        shipment.id.value,
                        shipment.status,
                        shipment.providerReference,
                        shipment.trackingNumber,
                        shipment.carrier,
                    )
                }
                val isManualShipment = shipment.providerReference == null
                val allowed =
                    shipment.status in listOf(ShipmentStatus.PENDING, ShipmentStatus.LABEL_PURCHASED) ||
                        (isManualShipment && shipment.status == ShipmentStatus.IN_TRANSIT)
                if (!allowed) {
                    throw ValidationException("Shipment cannot be canceled in status ${shipment.status}")
                }
                CancelContext(
                    shipment.id.value,
                    shipment.status,
                    shipment.providerReference,
                    shipment.trackingNumber,
                    shipment.carrier,
                )
            }
        if (context.status == ShipmentStatus.CANCELED) {
            return query {
                val shipment = ShipmentDAO.findById(shipmentId) ?: shipmentId.throwNotFound("Shipment")
                shipment.toShipmentResponse()
            }
        }
        if (context.status == ShipmentStatus.LABEL_PURCHASED && context.providerReference != null) {
            val cancelResult =
                carrier.cancelLabel(
                    CarrierCancelRequest(
                        providerReference = context.providerReference,
                        trackingNumber = context.trackingNumber,
                        carrier = context.carrier,
                    ),
                )
            if (!cancelResult.success) {
                if (cancelResult.definitive) {
                    throw ValidationException(cancelResult.message ?: "Carrier label cancellation failed")
                }
                throw ConflictException(
                    cancelResult.message ?: "Carrier label cancellation is pending; retry",
                )
            }
        }
        return query {
            val shipment =
                ShipmentDAO.find { ShipmentTable.id eq shipmentId.entityID(ShipmentTable) }
                    .forUpdate()
                    .firstOrNull() ?: shipmentId.throwNotFound("Shipment")
            if (shipment.status == ShipmentStatus.CANCELED) return@query shipment.toShipmentResponse()
            if (shipment.status != context.status) {
                throw ConflictException("Shipment status changed concurrently; retry cancellation")
            }
            shipment.status = ShipmentStatus.CANCELED
            shipment.toShipmentResponse()
        }
    }

    companion object {
        private val SUCCESS_STATUSES =
            setOf(
                ShipmentStatus.LABEL_PURCHASED,
                ShipmentStatus.IN_TRANSIT,
                ShipmentStatus.DELIVERED,
                ShipmentStatus.RETURNED,
            )
    }
}
