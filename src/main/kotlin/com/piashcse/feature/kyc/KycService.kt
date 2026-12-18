package com.piashcse.feature.kyc

import com.piashcse.config.DotEnvConfig
import com.piashcse.constants.KycStatus
import com.piashcse.database.entities.KycStatusHistoryDAO
import com.piashcse.database.entities.KycStatusHistoryTable
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SellerTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.event.AdminAudit
import com.piashcse.event.KycStatusChangedEvent
import com.piashcse.event.OutboxAggregate
import com.piashcse.event.OutboxPublisher
import com.piashcse.model.request.BulkResultResponse
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.paginateWithPreload
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.requireSellerByUserId
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.validator.ConflictException
import com.piashcse.utils.validator.ValidationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI
import java.util.UUID

@Serializable
data class SellerKycSubmitRequest(
    val businessName: String? = null,
    val businessRegistrationNumber: String? = null,
    val taxId: String? = null,
    val bankAccountNumber: String? = null,
    val bankName: String? = null,
    val bankRoutingNumber: String? = null,
    val documentUrl: String? = null,
)

@Serializable
data class SellerKycResponse(
    val sellerId: String,
    val userId: String,
    val email: String?,
    val businessName: String?,
    val businessRegistrationNumber: String?,
    val taxId: String?,
    val bankName: String?,
    val kycStatus: KycStatus,
    val documentUrl: String?,
    val submittedAt: String?,
    val verifiedAt: String?,
    val rejectionReason: String?,
    val shopStatus: String?,
)

@Serializable
data class KycHistoryResponse(
    val id: String,
    val status: KycStatus,
    val reason: String?,
    val actorId: String?,
    val createdAt: String,
)

@Serializable
data class KycDocumentUploadResponse(val url: String)

internal object KycDocumentStorage {
    private const val MAX_BYTES = 5L * 1024 * 1024
    private val allowedTypes =
        mapOf(
            "application/pdf" to "pdf",
            "image/jpeg" to "jpg",
            "image/jpg" to "jpg",
            "image/png" to "png",
            "image/webp" to "webp",
        )
    private val allowedExtensions = setOf("pdf", "jpg", "jpeg", "png", "webp")

    fun isValidDocumentUrl(value: String): Boolean {
        val url = value.trim()
        if (url.isEmpty() || url.length > 500) return false
        if (url.contains("..") || url.contains('\\') || url.any { it.isISOControl() }) return false
        if (url.startsWith("/")) {
            if (!url.startsWith("/uploads/kyc/") && !url.startsWith("/uploads/kyc-documents/")) return false
            return extension(url) in allowedExtensions
        }
        if (!url.startsWith("https://")) return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.userInfo != null || uri.host.isNullOrBlank()) return false
        return extension(uri.path.orEmpty()) in allowedExtensions
    }

    fun validateDocumentUrl(value: String): String {
        val trimmed = value.trim()
        if (!isValidDocumentUrl(trimmed)) {
            throw ValidationException(
                "KYC document URL must be an uploaded /uploads/kyc/... document or HTTPS PDF/image URL",
            )
        }
        return trimmed
    }

    private fun extension(path: String): String = path.substringAfterLast('.', "").substringBefore('?').lowercase()

    fun store(
        fileName: String?,
        contentType: String?,
        bytes: ByteArray,
    ): String {
        if (bytes.isEmpty()) throw ValidationException("KYC document is empty")
        if (bytes.size > MAX_BYTES) throw ValidationException("KYC document exceeds the 5 MB limit")
        val extension =
            fileName?.substringAfterLast('.', "")?.lowercase()?.takeIf { it in allowedExtensions }
                ?: contentType?.lowercase()?.let { allowedTypes[it] }
                ?: throw ValidationException("Unsupported KYC document type")
        val normalizedContentType = contentType?.substringBefore(';')?.trim()?.lowercase()
        if (normalizedContentType != null && normalizedContentType.isNotBlank()) {
            val mimeExtension =
                allowedTypes[normalizedContentType]
                    ?: throw ValidationException("Unsupported KYC document MIME type")
            if (mimeExtension != extension && !(mimeExtension == "jpg" && extension == "jpeg")) {
                throw ValidationException("KYC document extension does not match its content type")
            }
        }
        if (!hasValidMagic(bytes, extension)) {
            throw ValidationException("KYC document content does not match its file type")
        }
        val directory = File(DotEnvConfig.uploadDir, "kyc-documents").canonicalFile
        if (!directory.exists()) directory.mkdirs()
        val safeName = "${UUID.randomUUID()}.$extension"
        val target = File(directory, safeName).canonicalFile
        if (!target.toPath().startsWith(directory.toPath())) {
            throw ValidationException("Invalid KYC document path")
        }
        target.writeBytes(bytes)
        return "/uploads/kyc-documents/$safeName"
    }

    private fun hasValidMagic(
        bytes: ByteArray,
        extension: String,
    ): Boolean =
        when (extension) {
            "pdf" -> bytes.size >= 4 && bytes.decodeToString(0, 4) == "%PDF"
            "jpg", "jpeg" ->
                bytes.size >= 3 &&
                    bytes[0] == 0xFF.toByte() &&
                    bytes[1] == 0xD8.toByte() &&
                    bytes[2] == 0xFF.toByte()
            "png" ->
                bytes.size >= 4 &&
                    bytes[0] == 0x89.toByte() &&
                    bytes[1] == 0x50.toByte() &&
                    bytes[2] == 0x4E.toByte() &&
                    bytes[3] == 0x47.toByte()
            "webp" ->
                bytes.size >= 12 &&
                    bytes.decodeToString(0, 4) == "RIFF" &&
                    bytes.decodeToString(8, 12) == "WEBP"
            else -> false
        }
}

class KycService {
    private val log = LoggerFactory.getLogger(KycService::class.java)

    suspend fun get(sellerUserId: String): SellerKycResponse =
        query {
            requireSellerByUserId(sellerUserId).toResponse()
        }

    suspend fun submit(
        sellerUserId: String,
        request: SellerKycSubmitRequest,
    ): SellerKycResponse {
        val response =
            query {
                val resolved = requireSellerByUserId(sellerUserId)
                val seller =
                    SellerDAO.find { SellerTable.id eq resolved.id }
                        .forUpdate()
                        .firstOrNull() ?: resolved
                when (seller.kycStatus) {
                    KycStatus.VERIFIED -> throw ConflictException("KYC is already verified")
                    KycStatus.PENDING -> throw ConflictException("KYC submission is already pending review")
                    else -> Unit
                }
                if (request.businessName.isNullOrBlank() && request.documentUrl.isNullOrBlank() &&
                    seller.businessName.isNullOrBlank() && seller.kycDocumentUrl.isNullOrBlank()
                ) {
                    throw ValidationException("Provide business details and a KYC document")
                }
                val businessName = request.businessName?.trim()?.takeIf { it.isNotBlank() } ?: seller.businessName
                if (businessName.isNullOrBlank()) throw ValidationException("Business name is required")
                requireMaxLength("businessName", businessName, 255)
                val registration =
                    request.businessRegistrationNumber?.trim()?.takeIf { it.isNotBlank() }
                        ?: seller.businessRegistrationNumber
                registration?.let { requireMaxLength("businessRegistrationNumber", it, 100) }
                val taxId = request.taxId?.trim()?.takeIf { it.isNotBlank() } ?: seller.taxId
                taxId?.let { requireMaxLength("taxId", it, 100) }
                val bankAccount =
                    request.bankAccountNumber?.trim()?.takeIf { it.isNotBlank() }
                        ?: seller.bankAccountNumber
                val bankName = request.bankName?.trim()?.takeIf { it.isNotBlank() } ?: seller.bankName
                val bankRouting =
                    request.bankRoutingNumber?.trim()?.takeIf { it.isNotBlank() }
                        ?: seller.bankRoutingNumber
                if (bankAccount.isNullOrBlank() || bankName.isNullOrBlank()) {
                    throw ValidationException("Bank account details are required before review")
                }
                requireMaxLength("bankAccountNumber", bankAccount, 50)
                requireMaxLength("bankName", bankName, 100)
                bankRouting?.let { requireMaxLength("bankRoutingNumber", it, 50) }
                val documentUrl =
                    (request.documentUrl?.takeIf { it.isNotBlank() } ?: seller.kycDocumentUrl)
                        ?.let { KycDocumentStorage.validateDocumentUrl(it) }
                        ?: throw ValidationException("A KYC document is required before review")

                seller.businessName = businessName
                seller.businessRegistrationNumber = registration
                seller.taxId = taxId
                seller.bankAccountNumber = bankAccount
                seller.bankName = bankName
                seller.bankRoutingNumber = bankRouting
                seller.kycDocumentUrl = documentUrl
                seller.kycStatus = KycStatus.PENDING
                seller.kycSubmittedAt = currentUtc()
                seller.kycVerifiedAt = null
                seller.kycRejectionReason = null
                recordHistory(seller, KycStatus.PENDING, reason = null, actorId = sellerUserId)
                publishAdminKycAudit(sellerUserId, "KYC_PENDING", seller.id.value, null)
                seller.toResponse()
            }
        publishKycEvent(response)
        return response
    }

    suspend fun uploadDocument(
        sellerUserId: String,
        fileName: String?,
        contentType: String?,
        bytes: ByteArray,
    ): KycDocumentUploadResponse {
        query { requireSellerByUserId(sellerUserId) }
        val url = withContext(Dispatchers.IO) { KycDocumentStorage.store(fileName, contentType, bytes) }
        return KycDocumentUploadResponse(url)
    }

    suspend fun list(
        status: KycStatus?,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<SellerKycResponse> =
        query {
            val query = SellerTable.selectAll()
            status?.let { query.andWhere { SellerTable.kycStatus eq it } }
            query.orderBy(SellerTable.createdAt to SortOrder.DESC)
                .paginateWithPreload(limit, offset, rowMapper = { SellerDAO.wrapRow(it) }) { sellers ->
                    val emails =
                        UserDAO.find { UserTable.id inList sellers.map { it.userId } }
                            .associate { it.id.value to it.email }
                    sellers.map { it.toResponse(emails[it.userId.value]) }
                }
        }

    suspend fun verify(
        sellerId: String,
        actorId: String? = null,
    ): SellerKycResponse {
        val response =
            query {
                val seller =
                    SellerDAO.find { SellerTable.id eq sellerId.entityID(SellerTable) }
                        .forUpdate()
                        .firstOrNull() ?: sellerId.throwNotFound("Seller")
                if (seller.kycStatus != KycStatus.PENDING) {
                    throw ConflictException("Only PENDING KYC submissions can be verified")
                }
                if (seller.kycDocumentUrl.isNullOrBlank() ||
                    !KycDocumentStorage.isValidDocumentUrl(seller.kycDocumentUrl.orEmpty())
                ) {
                    throw ValidationException("A valid KYC document is required before verification")
                }
                if (seller.bankAccountNumber.isNullOrBlank() || seller.bankName.isNullOrBlank()) {
                    throw ValidationException("Bank account details are required before verification")
                }
                if (seller.businessName.isNullOrBlank()) {
                    throw ValidationException("Business name is required before verification")
                }
                seller.kycStatus = KycStatus.VERIFIED
                seller.kycVerifiedAt = currentUtc()
                seller.kycRejectionReason = null
                recordHistory(seller, KycStatus.VERIFIED, actorId = actorId)
                publishAdminKycAudit(actorId, "KYC_VERIFIED", seller.id.value, null)
                seller.toResponse()
            }
        publishKycEvent(response)
        return response
    }

    suspend fun reject(
        sellerId: String,
        reason: String,
        actorId: String? = null,
    ): SellerKycResponse {
        val response =
            query {
                if (reason.isBlank()) throw ValidationException("Rejection reason is required")
                val seller =
                    SellerDAO.find { SellerTable.id eq sellerId.entityID(SellerTable) }
                        .forUpdate()
                        .firstOrNull() ?: sellerId.throwNotFound("Seller")
                if (seller.kycStatus != KycStatus.PENDING) {
                    throw ConflictException("Only PENDING KYC submissions can be rejected")
                }
                val trimmedReason = reason.trim().take(2000)
                seller.kycStatus = KycStatus.REJECTED
                seller.kycRejectionReason = trimmedReason
                seller.kycVerifiedAt = null
                recordHistory(seller, KycStatus.REJECTED, trimmedReason, actorId)
                publishAdminKycAudit(actorId, "KYC_REJECTED", seller.id.value, trimmedReason)
                seller.toResponse()
            }
        publishKycEvent(response, response.rejectionReason)
        return response
    }

    /** Revokes an already-verified seller's KYC; the seller must resubmit for review. */
    suspend fun revoke(
        sellerId: String,
        reason: String?,
        actorId: String? = null,
    ): SellerKycResponse {
        val response =
            query {
                val seller =
                    SellerDAO.find { SellerTable.id eq sellerId.entityID(SellerTable) }
                        .forUpdate()
                        .firstOrNull() ?: sellerId.throwNotFound("Seller")
                if (seller.kycStatus != KycStatus.VERIFIED) {
                    throw ConflictException("Only VERIFIED KYC can be revoked")
                }
                val trimmedReason = reason?.trim()?.takeIf { it.isNotBlank() } ?: "KYC verification revoked"
                seller.kycStatus = KycStatus.REJECTED
                seller.kycRejectionReason = trimmedReason.take(2000)
                seller.kycVerifiedAt = null
                recordHistory(seller, KycStatus.REJECTED, trimmedReason.take(2000), actorId)
                publishAdminKycAudit(actorId, "KYC_REVOKED", seller.id.value, trimmedReason.take(2000))
                seller.toResponse()
            }
        publishKycEvent(response, response.rejectionReason)
        return response
    }

    /** Reopens a rejected/not-submitted seller submission for another admin review. */
    suspend fun reverify(
        sellerId: String,
        actorId: String? = null,
    ): SellerKycResponse {
        val response =
            query {
                val seller =
                    SellerDAO.find { SellerTable.id eq sellerId.entityID(SellerTable) }
                        .forUpdate()
                        .firstOrNull() ?: sellerId.throwNotFound("Seller")
                if (seller.kycStatus !in listOf(KycStatus.REJECTED, KycStatus.NOT_SUBMITTED)) {
                    throw ConflictException("Only REJECTED or NOT_SUBMITTED KYC can be re-opened")
                }
                if (seller.kycDocumentUrl.isNullOrBlank() ||
                    !KycDocumentStorage.isValidDocumentUrl(seller.kycDocumentUrl.orEmpty())
                ) {
                    throw ValidationException("A valid KYC document is required before re-verification")
                }
                if (seller.bankAccountNumber.isNullOrBlank() || seller.bankName.isNullOrBlank()) {
                    throw ValidationException("Bank account details are required before re-verification")
                }
                seller.kycStatus = KycStatus.PENDING
                seller.kycSubmittedAt = currentUtc()
                seller.kycVerifiedAt = null
                seller.kycRejectionReason = null
                recordHistory(seller, KycStatus.PENDING, reason = "Re-verification requested", actorId = actorId)
                publishAdminKycAudit(actorId, "KYC_REVERIFY_REQUESTED", seller.id.value, null)
                seller.toResponse()
            }
        publishKycEvent(response)
        return response
    }

    suspend fun bulkVerify(
        sellerIds: List<String>,
        actorId: String? = null,
    ): BulkResultResponse {
        val failed = sellerIds.filter { runCatching { verify(it, actorId) }.isFailure }
        return BulkResultResponse.of(sellerIds.size, failed)
    }

    suspend fun bulkReject(
        sellerIds: List<String>,
        reason: String,
        actorId: String? = null,
    ): BulkResultResponse {
        val failed = sellerIds.filter { runCatching { reject(it, reason, actorId) }.isFailure }
        return BulkResultResponse.of(sellerIds.size, failed)
    }

    private fun recordHistory(
        seller: SellerDAO,
        status: KycStatus,
        reason: String? = null,
        actorId: String? = null,
    ) {
        KycStatusHistoryDAO.new {
            this.sellerId = seller.id
            this.status = status
            this.reason = reason
            this.actorId = actorId?.entityID(UserTable)
        }
    }

    suspend fun history(sellerUserId: String): List<KycHistoryResponse> =
        query {
            val seller = requireSellerByUserId(sellerUserId)
            KycStatusHistoryDAO.find { KycStatusHistoryTable.sellerId eq seller.id }
                .orderBy(KycStatusHistoryTable.createdAt to SortOrder.DESC)
                .map { it.toHistoryResponse() }
        }

    suspend fun adminHistory(sellerId: String): List<KycHistoryResponse> =
        query {
            SellerDAO.findById(sellerId) ?: sellerId.throwNotFound("Seller")
            KycStatusHistoryDAO.find {
                KycStatusHistoryTable.sellerId eq sellerId.entityID(SellerTable)
            }.orderBy(KycStatusHistoryTable.createdAt to SortOrder.DESC)
                .map { it.toHistoryResponse() }
        }

    private suspend fun publishKycEvent(
        response: SellerKycResponse,
        reason: String? = null,
    ) {
        OutboxPublisher.enqueue(
            OutboxAggregate.KYC,
            response.sellerId,
            KycStatusChangedEvent(response.sellerId, response.userId, response.kycStatus.name, reason),
        )
    }

    private fun publishAdminKycAudit(
        actorId: String?,
        action: String,
        sellerId: String,
        reason: String?,
    ) {
        if (actorId.isNullOrBlank()) return
        AdminAudit.publish(
            actorUserId = actorId,
            action = action,
            resourceType = "KYC",
            resourceId = sellerId,
            details = reason,
        )
    }

    private fun requireMaxLength(
        field: String,
        value: String,
        max: Int,
    ) {
        if (value.length > max) throw ValidationException("$field must be at most $max characters")
    }

    private fun KycStatusHistoryDAO.toHistoryResponse() =
        KycHistoryResponse(
            id = id.value,
            status = status,
            reason = reason,
            actorId = actorId?.value,
            createdAt = createdAt.toUtcString(),
        )

    private fun SellerDAO.toResponse(email: String? = UserDAO.findById(userId.value)?.email) =
        SellerKycResponse(
            sellerId = id.value,
            userId = userId.value,
            email = email,
            businessName = businessName,
            businessRegistrationNumber = maskSensitive(businessRegistrationNumber),
            taxId = maskSensitive(taxId),
            bankName = bankName,
            kycStatus = kycStatus,
            documentUrl = kycDocumentUrl,
            submittedAt = kycSubmittedAt?.toUtcString(),
            verifiedAt = kycVerifiedAt?.toUtcString(),
            rejectionReason = kycRejectionReason,
            shopStatus = status.name,
        )

    private fun maskSensitive(value: String?): String? {
        if (value.isNullOrBlank()) return value
        val trimmed = value.trim()
        if (trimmed.length <= 4) return "****"
        return "****" + trimmed.takeLast(4)
    }
}
