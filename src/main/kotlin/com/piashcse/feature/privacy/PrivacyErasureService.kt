package com.piashcse.feature.privacy

import at.favre.lib.crypto.bcrypt.BCrypt
import com.piashcse.config.DotEnvConfig
import com.piashcse.constants.AppConstants
import com.piashcse.constants.Message
import com.piashcse.database.entities.*
import com.piashcse.service.UploadPurpose
import com.piashcse.service.UploadService
import com.piashcse.utils.common.AppClock
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.validator.UnauthorizedException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI
import java.util.UUID

/** Account erasure: anonymize identity, delete self-service data, scrub retained records. */
class PrivacyErasureService {
    private val log = LoggerFactory.getLogger(PrivacyErasureService::class.java)

    private data class FileCleanup(
        val supportStorageNames: MutableList<String> = mutableListOf(),
        val localFiles: MutableList<File> = mutableListOf(),
    )

    suspend fun erase(
        userId: String,
        password: String,
    ): Boolean {
        val cleanup =
            query {
                val user = UserDAO.findById(userId) ?: userId.throwNotFound("User")
                if (!BCrypt.verifyer().verify(password.toCharArray(), user.password).verified) {
                    throw UnauthorizedException(Message.Auth.INVALID_CREDENTIALS)
                }
                val previousEmail = user.email
                val plan = FileCleanup()
                anonymizeAccount(user, plan)
                deleteSelfServiceData(user, previousEmail, plan)
                scrubRetainedRecords(user)
                recordDsarAudit(user)
                plan
            }
        cleanup.supportStorageNames.distinct().forEach { storageName ->
            UploadService.delete(UploadPurpose.SUPPORT, storageName)
        }
        cleanup.localFiles.distinctBy { it.absolutePath }.forEach { file ->
            runCatching {
                if (file.isFile && isInsideUploadRoot(file)) {
                    file.delete()
                }
            }.onFailure { log.warn("Failed to delete erased-account file ${file.name}: ${it.message}") }
        }
        return true
    }

    /** Anonymizes credentials/identity fields and revokes every session. */
    private fun anonymizeAccount(
        user: UserDAO,
        cleanup: FileCleanup,
    ) {
        user.email = "deleted+${user.id.value}@invalid.local"
        user.password =
            BCrypt.withDefaults().hashToString(
                AppConstants.BCRYPT_COST,
                UUID.randomUUID().toString().toCharArray(),
            )
        user.isActive = false
        user.isVerified = false
        user.otpCode = null
        user.otpExpiry = null
        user.resetOtpCode = null
        user.resetOtpExpiry = null
        user.socialProvider = null
        user.socialSubject = null
        user.mfaSecret = null
        user.mfaEnabled = false
        user.mfaLastUsedStep = null
        RefreshTokenDAO.find { RefreshTokenTable.userId eq user.id }.forEach { it.revokedAt = AppClock.now() }

        UserProfileDAO.find { UserProfileTable.userId eq user.id }.forEach { profile ->
            localUploadFile(profile.image)?.let { cleanup.localFiles += it }
            profile.image = null
            profile.firstName = null
            profile.lastName = null
            profile.mobile = null
            profile.faxNumber = null
            profile.streetAddress = null
            profile.city = null
            profile.state = null
            profile.country = null
            profile.identificationType = null
            profile.identificationNo = null
            profile.occupation = null
            profile.postCode = null
            profile.gender = null
            profile.dateOfBirth = null
            profile.bio = null
            profile.isActive = false
            profile.verified = false
        }
    }

    /** Removes self-service data; financial and consent evidence is retained pseudonymously. */
    @Suppress("CyclomaticComplexMethod")
    private fun deleteSelfServiceData(
        user: UserDAO,
        previousEmail: String,
        cleanup: FileCleanup,
    ) {
        CartItemDAO.find { CartItemTable.userId eq user.id }.forEach { it.delete() }
        WishlistDAO.find { WishlistTable.userId eq user.id }.forEach { it.delete() }
        ShippingAddressDAO.find { ShippingAddressTable.userId eq user.id }.forEach { it.delete() }
        // Consent evidence is a legal record: keep the consent rows/version/hash
        // linked to the pseudonymized account but strip request identifiers.
        PolicyConsentDAO.find { PolicyConsentTable.userId eq user.id }.forEach {
            it.ipAddress = null
            it.userAgent = null
        }
        ReviewHelpfulVoteDAO.find { ReviewHelpfulVoteTable.userId eq user.id }.forEach { it.delete() }
        ReviewRatingDAO.find { ReviewRatingTable.userId eq user.id }.forEach { it.delete() }
        NotificationDAO.find { NotificationTable.userId eq user.id }.forEach { it.delete() }
        NotificationPreferenceDAO.find { NotificationPreferenceTable.userId eq user.id }.forEach { it.delete() }
        StockAlertDAO.find { StockAlertTable.userId eq user.id }.forEach { it.delete() }
        ApiKeyDAO.find { ApiKeyTable.userId eq user.id }.forEach { it.delete() }
        CouponUsageDAO.find { CouponUsageTable.userId eq user.id }.forEach { it.delete() }
        TaxExemptionDAO.find { TaxExemptionTable.userId eq user.id }.forEach { it.delete() }
        OtpAttemptDAO.find { OtpAttemptTable.userId eq user.id }.forEach { it.delete() }
        PasskeyChallengeDAO.find { PasskeyChallengeTable.userId eq user.id }.forEach { it.delete() }
        LoginAttemptDAO.find { LoginAttemptTable.email eq previousEmail }.forEach { it.delete() }
        PasskeyCredentialDAO.find { PasskeyCredentialTable.userId eq user.id }.forEach { it.delete() }

        val tickets = SupportTicketDAO.find { SupportTicketTable.userId eq user.id }.toList()
        val ticketIds = tickets.map { it.id }
        val attachments =
            buildList {
                addAll(SupportAttachmentDAO.find { SupportAttachmentTable.uploadedBy eq user.id }.toList())
                if (ticketIds.isNotEmpty()) {
                    addAll(
                        SupportAttachmentDAO.find { SupportAttachmentTable.ticketId inList ticketIds }.toList(),
                    )
                }
            }.distinctBy { it.id.value }
        attachments.forEach { attachment ->
            cleanup.supportStorageNames += attachment.storageName
            attachment.delete()
        }
        SupportMessageDAO.find { SupportMessageTable.senderId eq user.id }.forEach { it.body = "[deleted]" }
        tickets.forEach { it.delete() }

        DigitalEntitlementDAO.find { DigitalEntitlementTable.userId eq user.id }.forEach { it.delete() }
        AnalyticsEventDAO.find { AnalyticsEventTable.userId eq user.id }.forEach { it.delete() }
        // Seller KYC/bank/tax identifiers are the highest-risk PII in the
        // system and must not survive an erasure request. Remove local KYC
        // document files as well as clearing the stored paths.
        SellerDAO.find { SellerTable.userId eq user.id }.forEach { seller ->
            localUploadFile(seller.kycDocumentUrl)?.let { cleanup.localFiles += it }
            seller.businessName = null
            seller.businessRegistrationNumber = null
            seller.taxId = null
            seller.bankAccountNumber = null
            seller.bankName = null
            seller.bankRoutingNumber = null
            seller.kycDocumentUrl = null
            seller.kycStatus = com.piashcse.constants.KycStatus.NOT_SUBMITTED
            seller.kycSubmittedAt = null
            seller.kycVerifiedAt = null
            seller.kycRejectionReason = null
            KycStatusHistoryDAO.find { KycStatusHistoryTable.sellerId eq seller.id }.forEach { it.delete() }
        }
        // Wallet ledger/account are financial records: retain them linked to
        // the pseudonymous user id, but rotate the referral code so it no
        // longer points at a real person.
        WalletAccountDAO.find { WalletAccountTable.userId eq user.id }.forEach { account ->
            account.referralCode = "del-${user.id.value.take(12)}"
        }
        SellerReviewDAO.find { SellerReviewTable.userId eq user.id }.forEach { it.delete() }
        SellerDisputeDAO.find { SellerDisputeTable.userId eq user.id }.forEach { it.delete() }
        SubscriptionDAO.find { SubscriptionTable.userId eq user.id }.forEach {
            it.status = com.piashcse.constants.SubscriptionStatus.CANCELED
            it.cancelAtPeriodEnd = false
            it.paymentMethodReference = null
            it.providerCustomerReference = null
        }
        B2bAccountDAO.find { B2bAccountTable.userId eq user.id }.forEach {
            it.companyName = "Deleted account"
            it.taxId = null
            it.contactName = null
            it.phone = null
            it.status = com.piashcse.constants.B2bAccountStatus.SUSPENDED
        }
        B2bQuoteDAO.find { B2bQuoteTable.buyerUserId eq user.id }.forEach { it.notes = null }
    }

    /** Retains financial records while stripping delivery snapshots and contact PII. */
    private fun scrubRetainedRecords(user: UserDAO) {
        OrderDAO.find { OrderTable.userId eq user.id }.forEach { order ->
            order.shippingAddress = null
            order.billingAddress = null
            order.contactEmail = null
            order.notes = null
            order.attributionReferrer = null
            order.pickupCode = null
            order.businessTaxId = null
        }
    }

    private fun recordDsarAudit(user: UserDAO) {
        AuditLogDAO.new {
            actorId = user.id
            actorEmail = user.email
            actorRole = user.userType.name
            action = "DSAR_ERASURE"
            resourceType = "USER"
            resourceId = user.id.value
            details =
                "Self-service erasure completed; account pseudonymized, financial and consent evidence " +
                "retained per retention policy, support/profile/KYC files queued for deletion"
            outcome = "SUCCESS"
        }
    }

    private fun localUploadFile(url: String?): File? {
        if (url.isNullOrBlank()) return null
        val path =
            runCatching { URI(url.trim()).path }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: url.trim().substringBefore('?')
        val marker = "/uploads/"
        val index = path.indexOf(marker)
        val relative =
            when {
                index >= 0 -> path.substring(index + marker.length)
                !url.startsWith("http", ignoreCase = true) && path.startsWith("/uploads/") ->
                    path.removePrefix("/uploads/")
                !url.startsWith("http", ignoreCase = true) && path.startsWith("uploads/") ->
                    path.removePrefix("uploads/")
                else -> return null
            }
        if (relative.isBlank() || relative.contains("..") || relative.startsWith("/")) return null
        val root = File(DotEnvConfig.uploadDir).canonicalFile
        val file = File(root, relative).canonicalFile
        return file.takeIf { isInsideRoot(it, root) }
    }

    private fun isInsideUploadRoot(file: File): Boolean = isInsideRoot(file, File(DotEnvConfig.uploadDir).canonicalFile)

    private fun isInsideRoot(
        file: File,
        root: File,
    ): Boolean = file.canonicalPath.startsWith(root.canonicalPath + File.separator)
}
