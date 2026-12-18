@file:Suppress("LongMethod")

package com.piashcse.database

import at.favre.lib.crypto.bcrypt.BCrypt
import com.piashcse.config.DotEnvConfig
import com.piashcse.constants.AppConstants
import com.piashcse.constants.PolicyType
import com.piashcse.constants.TicketCategory
import com.piashcse.constants.TicketPriority
import com.piashcse.constants.TicketStatus
import com.piashcse.constants.UserType
import com.piashcse.constants.WalletEntryType
import com.piashcse.database.entities.AuditLogDAO
import com.piashcse.database.entities.AuditLogTable
import com.piashcse.database.entities.PolicyConsentDAO
import com.piashcse.database.entities.PolicyDocumentDAO
import com.piashcse.database.entities.SellerDAO
import com.piashcse.database.entities.SupportAttachmentDAO
import com.piashcse.database.entities.SupportAttachmentTable
import com.piashcse.database.entities.SupportTicketDAO
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.WalletAccountDAO
import com.piashcse.database.entities.WalletAccountTable
import com.piashcse.database.entities.WalletLedgerDAO
import com.piashcse.database.entities.WalletLedgerTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.feature.privacy.PrivacyService
import com.piashcse.utils.extension.entityID
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** GDPR erasure retains financial/consent evidence, removes files and audits the DSAR. */
class PrivacyErasureIntegrationTest {
    @Test
    fun `erasure pseudonymizes account and retains evidence`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            runErasure(jdbcUrl, user, password)
        }
    }

    private fun runErasure(
        jdbcUrl: String,
        user: String,
        dbPassword: String,
    ) {
        Flyway
            .configure()
            .dataSource(jdbcUrl, user, dbPassword)
            .locations("classpath:db/migration")
            .load()
            .migrate()
        Database.connect(jdbcUrl, user = user, password = dbPassword)
        transaction {
            exec("ALTER TABLE notification ADD COLUMN IF NOT EXISTS event_key VARCHAR(200)")
            exec("CREATE UNIQUE INDEX IF NOT EXISTS notification_event_key_unique ON notification(event_key) WHERE event_key IS NOT NULL")
            exec("ALTER TABLE support_ticket ADD COLUMN IF NOT EXISTS response_due_at TIMESTAMP")
            exec("ALTER TABLE support_ticket ADD COLUMN IF NOT EXISTS resolution_due_at TIMESTAMP")
        }

        val suffix = UUID.randomUUID().toString().take(8)
        lateinit var userId: String
        lateinit var ticketId: String
        lateinit var consentId: String
        val storageName = "erasure-$suffix.png"
        val supportDir = File(DotEnvConfig.uploadDir, "support-attachments")
        supportDir.mkdirs()
        val attachmentFile = File(supportDir, storageName)
        attachmentFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        val kycFile = File(DotEnvConfig.uploadDir, "kyc/kyc-$suffix.pdf")
        kycFile.parentFile.mkdirs()
        kycFile.writeText("kyc")

        transaction {
            val account =
                UserDAO.new {
                    email = "erase-$suffix@example.com"
                    userType = UserType.CUSTOMER
                    password = BCrypt.withDefaults().hashToString(AppConstants.BCRYPT_COST, "secret123".toCharArray())
                    isVerified = true
                }
            userId = account.id.value
            val policy =
                PolicyDocumentDAO.new {
                    title = "EULA $suffix"
                    type = PolicyType.EULA
                    content = "privacy body"
                    version = "1.0"
                    effectiveDate = currentUtc().minusDays(1)
                    isActive = true
                }
            consentId =
                PolicyConsentDAO
                    .new {
                        this.userId = account.id
                        policyId = policy
                        consentDate = currentUtc()
                        ipAddress = "hashed-ip"
                        userAgent = "browser"
                        policyVersion = policy.version
                        policyContentHash = "hash"
                    }.id.value
            val ticket =
                SupportTicketDAO.new {
                    this.userId = account.id
                    subject = "Help"
                    category = TicketCategory.OTHER
                    priority = TicketPriority.NORMAL
                    status = TicketStatus.OPEN
                    lastMessageAt = currentUtc()
                }
            ticketId = ticket.id.value
            SupportAttachmentDAO.new {
                this.ticketId = ticket.id
                uploadedBy = account.id
                fileName = "proof.png"
                contentType = "image/png"
                this.storageName = storageName
                sizeBytes = 4
            }
            WalletAccountDAO.new {
                this.userId = account.id
                creditBalance = BigDecimal("12.00")
                referralCode = "ref-$suffix"
            }
            WalletLedgerDAO.new {
                this.userId = account.id
                type = WalletEntryType.ADMIN_ADJUSTMENT
                creditDelta = BigDecimal("12.00")
                note = "Goodwill"
            }
            // KYC file path stored on the erased account's seller row.
            SellerDAO.new {
                this.userId = account.id
                businessName = "KYC Co"
                kycDocumentUrl = "/uploads/kyc/${kycFile.name}"
            }
        }

        val erased = kotlinx.coroutines.runBlocking { PrivacyService().erase(userId, "secret123") }
        assertTrue(erased)
        assertFalse(attachmentFile.exists(), "support attachment file must be deleted")
        assertFalse(kycFile.exists(), "kyc document file must be deleted")
        transaction {
            val consent = PolicyConsentDAO.findById(consentId)
            assertNotNull(consent, "consent evidence must be retained")
            assertNull(consent.ipAddress)
            assertNull(consent.userAgent)
            assertNull(SupportTicketDAO.findById(ticketId))
            assertTrue(
                SupportAttachmentDAO.find { SupportAttachmentTable.storageName eq storageName }.count() == 0L,
            )
            val wallet =
                WalletAccountDAO.find { WalletAccountTable.userId eq userId.entityID(UserTable) }.firstOrNull()
            assertNotNull(wallet, "wallet account retained")
            assertTrue(wallet.referralCode.startsWith("del-"))
            assertTrue(
                WalletLedgerDAO
                    .find {
                        WalletLedgerTable.userId eq userId.entityID(UserTable)
                    }.count() == 1L,
            )
            val audit =
                AuditLogDAO
                    .find {
                        (AuditLogTable.action eq "DSAR_ERASURE") and
                            (AuditLogTable.resourceId eq userId)
                    }.firstOrNull()
            assertNotNull(audit)
            val userRow = UserDAO.findById(userId)
            assertNotNull(userRow)
            assertTrue(userRow.email.startsWith("deleted+"))
        }
    }
}
