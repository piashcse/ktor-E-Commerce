package com.piashcse.feature.seller

import com.piashcse.constants.DisputeStatus
import com.piashcse.constants.UserType
import com.piashcse.database.entities.DisputeMessageAttachmentDAO
import com.piashcse.database.entities.DisputeMessageAttachmentTable
import com.piashcse.database.entities.DisputeMessageDAO
import com.piashcse.database.entities.DisputeMessageTable
import com.piashcse.database.entities.OrderDAO
import com.piashcse.database.entities.OrderTable
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SellerDisputeDAO
import com.piashcse.database.entities.SellerDisputeTable
import com.piashcse.database.entities.SellerTable
import com.piashcse.database.entities.ShopTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.AdminAudit
import com.piashcse.event.DisputeCreatedEvent
import com.piashcse.event.OutboxAggregate
import com.piashcse.event.OutboxPublisher
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.requireSellerByUserId
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.ConflictException
import com.piashcse.utils.validator.ForbiddenException
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.util.concurrent.ConcurrentHashMap

/** Seller dispute creation, messaging and moderation. */
class SellerDisputeService {
    private val attachmentFallback = ConcurrentHashMap<String, List<String>>()

    suspend fun createDispute(
        userId: String,
        request: DisputeRequest,
    ): DisputeResponse {
        val response =
            query {
                val user = UserDAO.findById(userId) ?: userId.throwNotFound("User")
                var sellerId: String? = request.sellerId?.takeIf { it.isNotBlank() }
                if (request.orderId != null) {
                    val order = OrderDAO.findById(request.orderId) ?: request.orderId.throwNotFound("Order")
                    val seller =
                        order.shopId?.value?.let { shopId ->
                            SellerDAO.find { SellerTable.shopId eq shopId.entityID(ShopTable) }.firstOrNull()
                        }
                    val isOwner = order.userId.value == userId
                    val callerSellerIds = SellerScope.sellerIdsForUserId(userId).map { it.value }
                    val isSeller = seller?.id?.value?.let { it in callerSellerIds } == true
                    if (!isOwner && !isSeller && user.userType !in listOf(UserType.ADMIN, UserType.SUPER_ADMIN)) {
                        throw ForbiddenException("You do not have access to this order")
                    }
                    if (request.sellerId != null &&
                        request.sellerId.isNotBlank() &&
                        seller != null &&
                        request.sellerId != seller.id.value
                    ) {
                        throw ValidationException("sellerId does not match the order's seller")
                    }
                    sellerId = seller?.id?.value
                } else {
                    sellerId?.let {
                        if (SellerDAO.findById(it) == null) throw ValidationException("Seller not found")
                    }
                    if (sellerId == null) {
                        sellerId = runCatching { requireSellerByUserId(userId).id.value }.getOrNull()
                    }
                }
                sellerId?.let {
                    if (SellerDAO.findById(it) == null) throw ValidationException("Seller not found")
                }
                SellerDisputeDAO.new {
                    this.orderId = request.orderId?.entityID(OrderTable)
                    this.sellerId = sellerId?.entityID(SellerTable)
                    this.userId = userId.entityID(UserTable)
                    this.type = request.type
                    this.subject = request.subject.trim()
                    this.description = request.description.trim()
                    this.status = DisputeStatus.OPEN
                }.toResponse()
            }
        OutboxPublisher.enqueue(
            OutboxAggregate.SUPPORT,
            response.id,
            DisputeCreatedEvent(response.id, response.sellerId, userId, response.subject),
        )
        return response
    }

    suspend fun myDisputes(
        userId: String,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<DisputeResponse> =
        query {
            val sellerIds = SellerScope.sellerIdsForUserId(userId)
            val condition =
                if (sellerIds.isEmpty()) {
                    SellerDisputeTable.userId eq userId.entityID(UserTable)
                } else {
                    (SellerDisputeTable.userId eq userId.entityID(UserTable)) or
                        (SellerDisputeTable.sellerId inList sellerIds)
                }
            SellerDisputeTable.selectAll()
                .where { condition }
                .orderBy(SellerDisputeTable.createdAt to SortOrder.DESC)
                .toPaginatedResponse(limit, offset) { SellerDisputeDAO.wrapRow(it).toResponse() }
        }

    suspend fun adminDisputes(
        status: DisputeStatus?,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<DisputeResponse> =
        query {
            SellerDisputeTable.selectAll()
                .also { query ->
                    status?.let { query.andWhere { SellerDisputeTable.status eq it } }
                    query.orderBy(SellerDisputeTable.createdAt to SortOrder.DESC)
                }.toPaginatedResponse(limit, offset) { SellerDisputeDAO.wrapRow(it).toResponse() }
        }

    suspend fun updateDispute(
        disputeId: String,
        actorUserId: String,
        request: DisputeUpdateRequest,
    ): DisputeResponse =
        query {
            val dispute = SellerDisputeDAO.findById(disputeId) ?: disputeId.throwNotFound("Dispute")
            if (!canTransition(dispute.status, request.status)) {
                throw ValidationException("Invalid dispute transition: ${dispute.status} -> ${request.status}")
            }
            dispute.status = request.status
            request.resolution?.trim()?.takeIf { it.isNotBlank() }?.let { dispute.resolution = it }
            if (request.status in listOf(DisputeStatus.RESOLVED, DisputeStatus.REJECTED)) {
                dispute.resolvedBy = actorUserId.entityID(UserTable)
                dispute.resolvedAt = currentUtc()
            }
            AdminAudit.publish(
                actorUserId = actorUserId,
                action = "DISPUTE_${request.status.name}",
                resourceType = "DISPUTE",
                resourceId = disputeId,
                details = request.resolution?.trim()?.takeIf { it.isNotBlank() }?.take(500),
            )
            dispute.toResponse()
        }

    private fun canTransition(
        from: DisputeStatus,
        to: DisputeStatus,
    ): Boolean =
        when (from) {
            DisputeStatus.OPEN -> to in listOf(DisputeStatus.UNDER_REVIEW, DisputeStatus.RESOLVED, DisputeStatus.REJECTED)
            DisputeStatus.UNDER_REVIEW -> to in listOf(DisputeStatus.RESOLVED, DisputeStatus.REJECTED)
            DisputeStatus.RESOLVED, DisputeStatus.REJECTED -> false
        }

    private fun SellerDisputeDAO.toResponse() =
        DisputeResponse(
            id = id.value,
            orderId = orderId?.value,
            sellerId = sellerId?.value,
            userId = userId.value,
            type = type,
            subject = subject,
            description = description,
            status = status,
            resolution = resolution,
            resolvedBy = resolvedBy?.value,
            resolvedAt = resolvedAt?.toUtcString(),
            createdAt = createdAt.toUtcString(),
        )

    private fun DisputeMessageDAO.toResponse(attachments: List<String>) =
        DisputeMessageResponse(
            id = id.value,
            authorId = authorId.value,
            body = body,
            isInternal = isInternal,
            createdAt = createdAt.toUtcString(),
            attachments = attachments,
        )

    suspend fun disputeDetail(
        userId: String,
        userType: UserType,
        disputeId: String,
    ): DisputeDetailResponse =
        query {
            val dispute = loadDisputeForActor(userId, userType, disputeId)
            val isAdmin = userType in listOf(UserType.ADMIN, UserType.SUPER_ADMIN)
            val messages =
                DisputeMessageDAO.find { DisputeMessageTable.disputeId eq dispute.id }
                    .filter { isAdmin || !it.isInternal }
                    .sortedBy { it.createdAt }
            val attachments = attachmentsByMessageTx(messages.map { it.id.value })
            DisputeDetailResponse(
                dispute.toResponse(),
                messages.map { it.toResponse(attachments[it.id.value].orEmpty()) },
            )
        }

    suspend fun addDisputeMessage(
        userId: String,
        userType: UserType,
        disputeId: String,
        request: DisputeMessageRequest,
    ): DisputeDetailResponse =
        query {
            val dispute = loadDisputeForActor(userId, userType, disputeId)
            if (dispute.status in listOf(DisputeStatus.RESOLVED, DisputeStatus.REJECTED)) {
                throw ConflictException("Dispute is resolved and no longer accepts messages")
            }
            val isAdmin = userType in listOf(UserType.ADMIN, UserType.SUPER_ADMIN)
            if (request.isInternal && !isAdmin) throw ForbiddenException("Only admins can add internal notes")
            if (request.body.isBlank()) throw ValidationException("Message body is required")
            if (request.body.length > 10_000) throw ValidationException("Message body is too long")
            val attachments = validateAttachments(request.attachments)
            val message =
                DisputeMessageDAO.new {
                    this.disputeId = dispute.id
                    authorId = userId.entityID(UserTable)
                    body = request.body.trim()
                    isInternal = request.isInternal
                }
            saveAttachmentsTx(message.id.value, attachments)
            AdminAudit.publish(
                actorUserId = userId,
                action = "DISPUTE_MESSAGE_ADDED",
                resourceType = "DISPUTE",
                resourceId = disputeId,
                details = if (request.isInternal) "internal-note" else request.body.trim().take(200),
            )
            val messages =
                DisputeMessageDAO.find { DisputeMessageTable.disputeId eq dispute.id }
                    .filter { isAdmin || !it.isInternal }
                    .sortedBy { it.createdAt }
            val attachmentsByMessage = attachmentsByMessageTx(messages.map { it.id.value })
            DisputeDetailResponse(
                dispute.toResponse(),
                messages.map { it.toResponse(attachmentsByMessage[it.id.value].orEmpty()) },
            )
        }

    private fun validateAttachments(raw: List<String>): List<String> {
        if (raw.size > 10) throw ValidationException("At most 10 attachments are allowed")
        return raw.map { value ->
            val trimmed = value.trim()
            if (trimmed.isEmpty() || trimmed.length > 1000) {
                throw ValidationException("Invalid attachment URL")
            }
            if (trimmed.contains("..") || trimmed.contains('\\') || trimmed.any { it.isISOControl() }) {
                throw ValidationException("Invalid attachment URL")
            }
            if (!trimmed.startsWith("/uploads/refund-images/") &&
                !trimmed.startsWith("/uploads/support-attachments/") &&
                !trimmed.startsWith("/uploads/kyc-documents/") &&
                !trimmed.startsWith("https://")
            ) {
                throw ValidationException("Attachment URL must point to an uploaded file or HTTPS URL")
            }
            trimmed
        }
    }

    private fun saveAttachmentsTx(
        messageId: String,
        attachments: List<String>,
    ) {
        if (attachments.isEmpty()) return
        attachmentFallback[messageId] = attachments
        if (!SellerSchemaSupport.tableExists("dispute_message_attachment")) return
        attachments.forEachIndexed { index, url ->
            DisputeMessageAttachmentDAO.new {
                this.messageId = messageId.entityID(DisputeMessageTable)
                this.url = url
                sortOrder = index
            }
        }
    }

    private fun attachmentsByMessageTx(messageIds: List<String>): Map<String, List<String>> {
        if (messageIds.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, List<String>>()
        messageIds.forEach { id ->
            attachmentFallback[id]?.let { result[id] = it }
        }
        if (!SellerSchemaSupport.tableExists("dispute_message_attachment")) return result
        DisputeMessageAttachmentDAO.find {
            DisputeMessageAttachmentTable.messageId inList messageIds.map { it.entityID(DisputeMessageTable) }
        }.groupBy { it.messageId.value }
            .mapValues { (_, rows) -> rows.sortedBy { it.sortOrder }.map { it.url } }
            .forEach { (messageId, urls) ->
                result[messageId] = urls
                attachmentFallback[messageId] = urls
            }
        return result
    }

    private fun loadDisputeForActor(
        userId: String,
        userType: UserType,
        disputeId: String,
    ): SellerDisputeDAO {
        val dispute = SellerDisputeDAO.findById(disputeId) ?: disputeId.throwNotFound("Dispute")
        val isAdmin = userType in listOf(UserType.ADMIN, UserType.SUPER_ADMIN)
        val sellerIds = SellerScope.sellerIdsForUserId(userId).map { it.value }
        val isParticipant =
            dispute.userId.value == userId ||
                (dispute.sellerId != null && dispute.sellerId?.value in sellerIds)
        if (!isAdmin && !isParticipant) throw ForbiddenException("You do not have access to this dispute")
        return dispute
    }
}
