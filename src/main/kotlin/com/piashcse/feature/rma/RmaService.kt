package com.piashcse.feature.rma

import com.piashcse.constants.Message
import com.piashcse.constants.OrderStatus
import com.piashcse.constants.PaymentStatus
import com.piashcse.constants.RefundStatus
import com.piashcse.constants.RmaResolution
import com.piashcse.constants.RmaStatus
import com.piashcse.constants.UserType
import com.piashcse.database.entities.*
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.feature.seller.SellerLedger
import com.piashcse.service.CatalogCache
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.*
import com.piashcse.utils.validator.ConflictException
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.neq

class RmaService {
    private fun lockRmaOrderItem(rma: RmaDAO): OrderItemDAO =
        OrderItemDAO
            .find { OrderItemTable.id eq rma.orderItemId }
            .forUpdate()
            .firstOrNull() ?: throw ValidationException(Message.Refunds.ITEM_NOT_FOUND)

    private fun lockRmaOrder(rma: RmaDAO): OrderDAO =
        OrderDAO
            .find { OrderTable.id eq rma.orderId }
            .forUpdate()
            .firstOrNull() ?: throw ValidationException(Message.Orders.NOT_FOUND)

    suspend fun create(
        userId: String,
        request: RmaCreateRequest,
    ): RmaResponse =
        query {
            val order =
                OrderDAO
                    .find { OrderTable.id eq request.orderId.entityID(OrderTable) }
                    .forUpdate()
                    .firstOrNull() ?: throw ValidationException(Message.Orders.NOT_FOUND)
            if (order.userId.value != userId) throw ForbiddenException(Message.Orders.UNAUTHORIZED)
            if (order.status !in listOf(OrderStatus.DELIVERED, OrderStatus.RECEIVED)) {
                throw ValidationException("Returns/exchanges can only be requested after delivery")
            }
            if (order.paymentStatus != PaymentStatus.COMPLETED) {
                throw ValidationException("Returns/exchanges require a paid order")
            }
            val item =
                OrderItemDAO
                    .find {
                        (OrderItemTable.id eq request.orderItemId.entityID(OrderItemTable)) and
                            (OrderItemTable.orderId eq order.id)
                    }.forUpdate()
                    .firstOrNull() ?: throw ValidationException(Message.Refunds.ITEM_NOT_FOUND)
            if (request.quantity > item.quantity) {
                throw ValidationException("RMA quantity cannot exceed the ordered quantity (${item.quantity})")
            }
            // Partial returns are allowed: sum every live/completed RMA plus
            // standalone refunds not linked to an RMA against the ordered qty.
            val activeRmaQuantity =
                RmaDAO
                    .find {
                        (RmaTable.orderItemId eq item.id) and (RmaTable.status inList ACTIVE_RMA_STATUSES)
                    }.sumOf { it.quantity }
            val linkedRefundIds =
                RmaDAO
                    .find {
                        (RmaTable.orderItemId eq item.id) and RmaTable.refundRequestId.isNotNull()
                    }.mapNotNull { it.refundRequestId?.value }
                    .toSet()
            val standaloneRefundQuantity =
                RefundRequestDAO
                    .find {
                        (RefundRequestTable.orderItemId eq item.id) and
                            (RefundRequestTable.status inList REFUNDED_OR_LIVE_REFUND_STATUSES)
                    }.filter { it.id.value !in linkedRefundIds }
                    .sumOf { it.quantity }
            val remainingReturnable =
                (item.quantity - activeRmaQuantity - standaloneRefundQuantity).coerceAtLeast(0)
            if (request.quantity > remainingReturnable) {
                throw ValidationException(
                    "RMA quantity exceeds the remaining returnable quantity ($remainingReturnable)",
                )
            }

            val rma =
                RmaDAO.new {
                    this.orderId = order.id
                    this.orderItemId = item.id
                    this.userId = order.userId
                    this.shopId = order.shopId
                    this.quantity = request.quantity
                    this.type = request.type
                    this.status = RmaStatus.REQUESTED
                    this.reason = request.reason
                }
            RmaEvents.enqueueStatusChange(rma, null, RmaStatus.REQUESTED)
            rma.toRmaResponse()
        }

    suspend fun getUserRmas(
        userId: String,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<RmaResponse> = RmaQueries.getUserRmas(userId, limit, offset)

    suspend fun getSellerRmas(
        sellerUserId: String,
        status: RmaStatus?,
        search: String?,
        from: java.time.Instant?,
        to: java.time.Instant?,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<RmaResponse> = RmaQueries.getSellerRmas(sellerUserId, status, search, from, to, limit, offset)

    suspend fun getAdminRmas(
        limit: Int,
        offset: Int,
        status: RmaStatus?,
        search: String?,
        from: java.time.Instant?,
        to: java.time.Instant?,
    ): PaginatedResponse<RmaResponse> = RmaQueries.getAdminRmas(limit, offset, status, search, from, to)

    suspend fun ship(
        rmaId: String,
        userId: String,
        trackingNumber: String,
    ): RmaResponse = RmaLifecycleService.ship(rmaId, userId, trackingNumber)

    suspend fun cancel(
        rmaId: String,
        userId: String,
    ): RmaResponse = RmaLifecycleService.cancel(rmaId, userId)

    suspend fun updateStatus(
        rmaId: String,
        request: RmaStatusUpdateRequest,
        actorUserId: String,
        actorType: UserType,
    ): RmaResponse {
        val result =
            query {
                val rma =
                    RmaDAO
                        .find { RmaTable.id eq rmaId.entityID(RmaTable) }
                        .forUpdate()
                        .firstOrNull()
                        ?: rmaId.throwNotFound("RMA")
                val isAdmin = actorType in listOf(UserType.ADMIN, UserType.SUPER_ADMIN)
                if (!isAdmin) {
                    val seller = requireSellerByUserId(actorUserId)
                    val shopId = rma.shopId?.value ?: throw ForbiddenException(Message.Errors.FORBIDDEN)
                    if (!sellerOwnsShop(seller, shopId)) throw ForbiddenException(Message.Errors.FORBIDDEN)
                }
                if (request.status == RmaStatus.IN_TRANSIT || request.status == RmaStatus.CANCELLED) {
                    throw ValidationException("Use the dedicated ship/cancel endpoints for this transition")
                }
                if (!RmaStatus.canTransitionTo(rma.status, request.status)) {
                    throw ConflictException("Cannot change RMA status from ${rma.status} to ${request.status}")
                }
                request.note?.takeIf { it.isNotBlank() }?.let { rma.resolutionNote = it }
                val fromStatus = rma.status

                when (request.status) {
                    RmaStatus.APPROVED, RmaStatus.REJECTED -> {
                        rma.status = request.status
                        if (request.status == RmaStatus.REJECTED) rma.resolvedAt = currentUtc()
                    }
                    RmaStatus.RECEIVED -> {
                        rma.status = RmaStatus.RECEIVED
                    }
                    RmaStatus.COMPLETED -> {
                        val resolution =
                            request.resolution
                                ?: throw ValidationException("Resolution is required when completing an RMA")
                        rma.resolution = resolution
                        if (resolution == RmaResolution.REFUND) {
                            completeWithRefund(rma, fromStatus)?.let { return@query it }
                        } else {
                            completeWithReplacement(rma, request)
                        }
                        rma.status = RmaStatus.COMPLETED
                        rma.resolvedAt = currentUtc()
                    }
                    else -> throw ValidationException("Unsupported RMA transition")
                }
                RmaEvents.enqueueStatusChange(rma, fromStatus, rma.status)
                rma.toRmaResponse()
            }
        if (request.status == RmaStatus.COMPLETED) CatalogCache.invalidate()
        return result
    }

    /**
     * Creates and links an open refund for the RMA (first completion step), or
     * verifies the already-linked refund settled to REFUNDED (second step).
     * Only the refund explicitly linked to this RMA can be reused; another
     * live refund for the same item is rejected rather than hijacked.
     */
    private fun completeWithRefund(
        rma: RmaDAO,
        fromStatus: RmaStatus,
    ): RmaResponse? {
        val item = lockRmaOrderItem(rma)
        val order = lockRmaOrder(rma)
        val linkedId = rma.refundRequestId?.value
        if (linkedId != null) {
            val linkedRefund =
                RefundRequestDAO
                    .find { RefundRequestTable.id eq linkedId.entityID(RefundRequestTable) }
                    .forUpdate()
                    .firstOrNull() ?: throw ValidationException("Linked refund request was not found")
            if (linkedRefund.orderItemId.value != item.id.value || linkedRefund.orderId.value != rma.orderId.value) {
                throw ValidationException("Linked refund request does not match this RMA")
            }
            val linkedElsewhere =
                RmaDAO
                    .find {
                        (RmaTable.refundRequestId eq linkedRefund.id) and (RmaTable.id neq rma.id)
                    }.any()
            if (linkedElsewhere) throw ValidationException("Refund request is linked to another RMA")
            if (linkedRefund.status != RefundStatus.REFUNDED) {
                throw ValidationException(
                    "Refund ${linkedRefund.id.value} is still ${linkedRefund.status}; settle it before completing the RMA",
                )
            }
            if (linkedRefund.quantity < rma.quantity) {
                throw ValidationException(
                    "Refund ${linkedRefund.id.value} covers fewer units than this RMA",
                )
            }
            return null
        }

        val liveRefund =
            RefundRequestDAO
                .find {
                    (RefundRequestTable.orderItemId eq item.id) and
                        (RefundRequestTable.status inList LIVE_REFUND_STATUSES)
                }.forUpdate()
                .firstOrNull()
        if (liveRefund != null) {
            throw ValidationException(
                "Refund ${liveRefund.id.value} is already in progress for this item; settle or reject it first",
            )
        }
        val alreadyRefundedQuantity =
            RefundRequestDAO
                .find {
                    (RefundRequestTable.orderItemId eq item.id) and
                        (RefundRequestTable.status eq RefundStatus.REFUNDED)
                }.sumOf { it.quantity }
        if (alreadyRefundedQuantity + rma.quantity > item.quantity) {
            throw ValidationException(
                "RMA quantity exceeds the remaining ordered quantity " +
                    "(${item.quantity - alreadyRefundedQuantity})",
            )
        }
        val refund =
            RefundRequestDAO.new {
                this.orderItemId = item.id
                this.userId = rma.userId
                this.orderId = rma.orderId
                this.reason = rma.reason
                this.currency = order.currency
                this.quantity = rma.quantity
                this.status = RefundStatus.PENDING
            }
        rma.refundRequestId = refund.id
        rma.status = RmaStatus.RECEIVED
        rma.resolvedAt = null
        RmaEvents.enqueueStatusChange(rma, fromStatus, rma.status)
        return rma.toRmaResponse()
    }

    /**
     * Validates and links a replacement order, restores the original units to
     * the exact warehouses that shipped them (updating reservation
     * restoredQuantity), and reverses the seller's share of the returned units.
     */
    private fun completeWithReplacement(
        rma: RmaDAO,
        request: RmaStatusUpdateRequest,
    ) {
        val replacementId =
            request.replacementOrderId
                ?: throw ValidationException("replacementOrderId is required for a replacement")
        val item = lockRmaOrderItem(rma)
        val originalOrder = lockRmaOrder(rma)
        val replacement =
            OrderDAO
                .find { OrderTable.id eq replacementId.entityID(OrderTable) }
                .forUpdate()
                .firstOrNull() ?: throw ValidationException("Replacement order not found")
        if (replacement.id == rma.orderId) {
            throw ValidationException("Replacement order must be different from the original order")
        }
        if (replacement.userId.value != rma.userId.value) {
            throw ValidationException("Replacement order must belong to the same customer")
        }
        val expectedShopId = rma.shopId?.value ?: originalOrder.shopId?.value
        if (expectedShopId == null || replacement.shopId?.value != expectedShopId) {
            throw ValidationException("Replacement order must belong to the same shop")
        }
        if (replacement.status == OrderStatus.CANCELED) {
            throw ValidationException("Replacement order is canceled")
        }
        val alreadyLinked =
            RmaDAO
                .find {
                    (RmaTable.replacementOrderId eq replacement.id) and (RmaTable.id neq rma.id)
                }.any()
        if (alreadyLinked) {
            throw ValidationException("Replacement order is already linked to another RMA")
        }
        val replacementQuantity =
            OrderItemDAO
                .itemsForOrder(replacement.id)
                .filter {
                    it.productId.value == item.productId.value && it.variantId?.value == item.variantId?.value
                }.sumOf { it.quantity }
        if (replacementQuantity < rma.quantity) {
            throw ValidationException(
                "Replacement order must contain at least ${rma.quantity} unit(s) of the returned item",
            )
        }

        ProductDAO
            .find { ProductTable.id eq item.productId }
            .forUpdate()
            .firstOrNull()
            ?.let { product ->
                if (!product.isDigital) {
                    restoreReplacementStock(product, originalOrder, item, rma)
                }
                product.removeSales(rma.quantity)
            }
        reverseSellerForReplacement(originalOrder, item, rma.quantity)
        rma.replacementOrderId = replacement.id
    }

    private fun restoreReplacementStock(
        product: ProductDAO,
        order: OrderDAO,
        item: OrderItemDAO,
        rma: RmaDAO,
    ) {
        val reservations =
            StockReservationDAO
                .find { StockReservationTable.orderItemId eq item.id }
                .forUpdate()
                .orderBy(StockReservationTable.createdAt to SortOrder.ASC)
                .toList()
        var remaining = rma.quantity
        reservations.forEach { reservation ->
            if (remaining <= 0) return@forEach
            val available = (reservation.quantity - reservation.restoredQuantity).coerceAtLeast(0)
            val take = minOf(available, remaining)
            if (take > 0) {
                product.restoreStockFor(
                    item.variantId?.value,
                    take,
                    reservation.warehouseId?.value,
                    reason = "RMA_REPLACEMENT",
                    referenceType = "RMA",
                    referenceId = rma.id.value,
                )
                reservation.restoredQuantity += take
                remaining -= take
            }
        }
        if (remaining > 0) {
            product.restoreStockFor(
                item.variantId?.value,
                remaining,
                order.pickupWarehouseId?.value,
                reason = "RMA_REPLACEMENT",
                referenceType = "RMA",
                referenceId = rma.id.value,
            )
        }
    }

    private fun reverseSellerForReplacement(
        order: OrderDAO,
        item: OrderItemDAO,
        quantity: Int,
    ) {
        val result = SellerLedger.applyRefund(order, item, quantity) ?: return
        val seller = SellerDAO.find { SellerTable.shopId eq order.shopId }.firstOrNull() ?: return
        SellerLedger.reversePartial(seller, result.sellerRefundAmount, result.commissionReversed)
    }

    companion object {
        private val ACTIVE_RMA_STATUSES =
            listOf(RmaStatus.REQUESTED, RmaStatus.APPROVED, RmaStatus.IN_TRANSIT, RmaStatus.RECEIVED, RmaStatus.COMPLETED)
        private val LIVE_REFUND_STATUSES = listOf(RefundStatus.PENDING, RefundStatus.APPROVED, RefundStatus.SHIPPED)
        private val REFUNDED_OR_LIVE_REFUND_STATUSES = LIVE_REFUND_STATUSES + RefundStatus.REFUNDED
    }
}
