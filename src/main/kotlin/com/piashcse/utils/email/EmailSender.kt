package com.piashcse.utils.email

import com.piashcse.config.DotEnvConfig
import com.piashcse.service.CacheService
import com.piashcse.utils.common.sha256Hex
import com.piashcse.utils.resilience.CircuitBreaker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.mail.DefaultAuthenticator
import org.apache.commons.mail.EmailException
import org.apache.commons.mail.SimpleEmail
import org.slf4j.LoggerFactory
import java.util.UUID

object EmailSender {
    private val log = LoggerFactory.getLogger(EmailSender::class.java)

    /** Keep recipient addresses out of logs (PII); show only the domain. */
    private fun maskEmail(value: String): String {
        val at = value.indexOf('@')
        return if (at <= 0) "***" else "${value.first()}***${value.substring(at)}"
    }

    private val smtpHost = DotEnvConfig.emailHost
    private val emailPort = DotEnvConfig.emailPort
    private val smtpUser = DotEnvConfig.emailUsername
    private val smtpPassword = DotEnvConfig.emailPassword
    private val fromEmail = DotEnvConfig.emailUsername

    private const val MAX_EMAILS_PER_WINDOW = 10
    private const val GLOBAL_MAX_EMAILS_PER_WINDOW = 200
    private const val EMAIL_WINDOW_SECONDS = 15 * 60L
    private val smtpBreaker = CircuitBreaker("smtp", failureThreshold = 3, cooldownMs = 60_000)
    private val recipientPattern = Regex("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+$")
    private val headerControlChars = Regex("[\\r\\n\\u0000]")

    suspend fun send(
        toEmail: String,
        subject: String,
        body: String,
    ): Boolean {
        val recipient = toEmail.trim()
        if (!isValidRecipient(recipient)) {
            log.warn("Rejected email with invalid recipient format")
            return false
        }
        val safeSubject = sanitizeHeader(subject).take(200)
        if (safeSubject.isBlank()) {
            log.warn("Rejected email with blank subject")
            return false
        }
        val recipientKey = "email_rate_limit:${sha256Hex(recipient.lowercase()).take(24)}"
        val globalKey = "email_rate_limit:global"
        val recentSends = cacheInt(recipientKey)
        val globalSends = cacheInt(globalKey)
        if (recentSends >= MAX_EMAILS_PER_WINDOW || globalSends >= GLOBAL_MAX_EMAILS_PER_WINDOW) {
            log.warn("Rate limit exceeded for ${maskEmail(recipient)} (subject: $safeSubject)")
            return false
        }
        // Reserve the slot before dialing SMTP so failed/abusive bursts remain bounded.
        setCacheInt(recipientKey, recentSends + 1)
        setCacheInt(globalKey, globalSends + 1)

        withContext(Dispatchers.IO) {
            try {
                val messageId = "${UUID.randomUUID()}@${fromEmail.substringAfter('@', "localhost")}"
                val email =
                    SimpleEmail().apply {
                        hostName = smtpHost
                        setSmtpPort(emailPort)
                        setAuthenticator(DefaultAuthenticator(smtpUser, smtpPassword))
                        isSSLOnConnect = DotEnvConfig.emailSslEnabled
                        isStartTLSEnabled = !DotEnvConfig.emailSslEnabled
                        isStartTLSRequired = !DotEnvConfig.emailSslEnabled
                        // A hung SMTP server must not block the single EventBus
                        // collector forever; fail and let retry/dead-letter handle it.
                        setSocketTimeout(10_000)
                        setSocketConnectionTimeout(10_000)
                        setFrom(fromEmail)
                        this.subject = safeSubject
                        setContent(body, "text/plain; charset=UTF-8")
                        addTo(recipient)
                        addHeader("List-Unsubscribe", "<mailto:$fromEmail?subject=unsubscribe>")
                        addHeader("List-Unsubscribe-Post", "List-Unsubscribe=One-Click")
                        addHeader("Auto-Submitted", "auto-generated")
                        addHeader("X-Auto-Response-Suppress", "OOF, AutoReply")
                        addHeader("Message-ID", "<$messageId>")
                    }
                smtpBreaker.execute {
                    email.send()
                }
                log.info("Email sent successfully to ${maskEmail(recipient)} (subject: $safeSubject)")
            } catch (e: EmailException) {
                // Propagate so the EventBus retries/dead-letters instead of silently dropping.
                log.error("Failed to send email to ${maskEmail(recipient)}: ${e.message}", e)
                throw e
            }
        }
        return true
    }

    private fun isValidRecipient(value: String): Boolean =
        value.length in 3..254 &&
            !value.any { it.isWhitespace() || it == ',' || it == ';' || it.code < 0x20 } &&
            recipientPattern.matches(value)

    private fun sanitizeHeader(value: String): String = value.replace(headerControlChars, " ").trim()

    private suspend fun cacheInt(key: String): Int = runCatching { CacheService.cache.get<Int>(key) }.getOrNull() ?: 0

    private suspend fun setCacheInt(
        key: String,
        value: Int,
    ) {
        runCatching { CacheService.cache.set(key, value, EMAIL_WINDOW_SECONDS) }
    }
}
