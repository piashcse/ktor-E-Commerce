package com.piashcse.feature.auth

import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.UserTable
import com.piashcse.utils.common.AppClock
import com.piashcse.utils.common.constantTimeEquals
import com.piashcse.utils.common.sha256Hex
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.validator.ValidationException
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.eq
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.experimental.and

@Serializable
data class MfaSetupResponse(
    val secret: String,
    val otpauthUrl: String,
)

@Serializable
data class MfaCodeRequest(
    val code: String,
    /** Required for enable/disable (password step-up). */
    val password: String? = null,
)

@Serializable
data class MfaSetupRequest(
    /** Password re-authentication is required before minting a new TOTP secret. */
    val password: String,
)

@Serializable
data class MfaEnableResponse(
    val message: String = "MFA enabled",
    val recoveryCodes: List<String>,
)

@Serializable
data class MfaRecoveryCodesResponse(
    val recoveryCodes: List<String>,
)

/**
 * RFC 6238 TOTP (SHA-1, 6 digits, 30-second period, ±1 step window).
 * Secrets are stored per user and MFA is enabled only after a valid code.
 * Recovery codes are single-use, hashed at rest and consumed atomically.
 */
class MfaService(
    private val cipher: MfaSecretCipher = MfaSecretCipher.fromConfig(),
) {
    private val random = SecureRandom()

    suspend fun setup(userId: String): MfaSetupResponse {
        val response =
            query {
                val user = UserDAO.findById(userId) ?: userId.throwNotFound("User")
                if (user.mfaEnabled) throw ValidationException("MFA is already enabled")
                val secret = Base32.encode(ByteArray(20).also { random.nextBytes(it) })
                user.mfaSecret = cipher.encrypt(secret)
                user.mfaEnabled = false
                user.mfaLastUsedStep = null
                user.mfaRecoveryCodes = null
                MfaSetupResponse(secret, otpauthUrl(user.email, secret))
            }
        auditAuth(userId, "MFA_SETUP_STARTED", "USER", userId)
        return response
    }

    suspend fun enable(
        userId: String,
        code: String,
    ): Boolean {
        var enabledNow = false
        val result =
            query {
                val user =
                    UserDAO.find { UserTable.id eq userId.entityID(UserTable) }.forUpdate().singleOrNull()
                        ?: userId.throwNotFound("User")
                if (user.mfaEnabled) return@query true
                val secret = user.mfaSecret ?: throw ValidationException("Start MFA setup first")
                if (!verify(cipher.decrypt(secret), code)) throw ValidationException("Invalid MFA code")
                user.mfaEnabled = true
                enabledNow = true
                true
            }
        if (enabledNow) auditAuth(userId, "MFA_ENABLED", "USER", userId)
        return result
    }

    suspend fun disable(
        userId: String,
        code: String,
    ): Boolean {
        var disabledNow = false
        val result =
            query {
                val user =
                    UserDAO.find { UserTable.id eq userId.entityID(UserTable) }.forUpdate().singleOrNull()
                        ?: userId.throwNotFound("User")
                if (!user.mfaEnabled) return@query true
                val secret = user.mfaSecret ?: throw ValidationException("MFA is not configured")
                if (!verify(cipher.decrypt(secret), code)) throw ValidationException("Invalid MFA code")
                user.mfaEnabled = false
                user.mfaSecret = null
                user.mfaLastUsedStep = null
                user.mfaRecoveryCodes = null
                disabledNow = true
                true
            }
        if (disabledNow) auditAuth(userId, "MFA_DISABLED", "USER", userId)
        return result
    }

    /** Generates and stores hashed single-use recovery codes; plaintext is returned once. */
    suspend fun issueRecoveryCodes(userId: String): List<String> {
        val codes =
            List(RECOVERY_CODE_COUNT) {
                generateRecoveryCode()
            }
        query {
            val user =
                UserDAO.find { UserTable.id eq userId.entityID(UserTable) }.forUpdate().singleOrNull()
                    ?: userId.throwNotFound("User")
            if (!user.mfaEnabled) throw ValidationException("MFA must be enabled before issuing recovery codes")
            user.mfaRecoveryCodes = codes.joinToString(",") { sha256Hex(normalizeRecoveryCode(it)) }
        }
        auditAuth(userId, "MFA_RECOVERY_CODES_ISSUED", "USER", userId)
        return codes
    }

    /** Atomically consumes a single-use recovery code. */
    suspend fun consumeRecoveryCode(
        userId: String,
        code: String,
    ): Boolean {
        if (!looksLikeRecoveryCode(code)) return false
        val hash = sha256Hex(normalizeRecoveryCode(code))
        val consumed =
            query {
                val user =
                    UserDAO.find { UserTable.id eq userId.entityID(UserTable) }.forUpdate().singleOrNull()
                        ?: return@query false
                if (!user.mfaEnabled) return@query false
                val stored = user.mfaRecoveryCodes?.split(',')?.filter { it.isNotBlank() } ?: return@query false
                val matchedIndex = stored.indexOfFirst { candidate -> constantTimeEquals(candidate, hash) }
                if (matchedIndex < 0) return@query false
                val remaining = stored.filterIndexed { index, _ -> index != matchedIndex }.joinToString(",")
                user.mfaRecoveryCodes = remaining.takeIf { it.isNotBlank() }
                true
            }
        if (consumed) auditAuth(userId, "MFA_RECOVERY_USED", "USER", userId)
        return consumed
    }

    /**
     * Shared verification for password/social/passkey login: validates a TOTP
     * code atomically against the last used step, or falls back to a recovery code.
     */
    suspend fun verifyAndConsumeLoginCode(
        userId: String,
        storedSecret: String,
        lastUsedStep: Long?,
        code: String?,
        authRepo: AuthRepository,
    ): Boolean {
        if (code.isNullOrBlank()) return false
        val matchedStep = verifyStoredStep(storedSecret, code)
        if (matchedStep != null) {
            if (lastUsedStep != null && matchedStep <= lastUsedStep) return false
            return authRepo.consumeMfaStep(userId, matchedStep)
        }
        if (!looksLikeRecoveryCode(code)) return false
        return consumeRecoveryCode(userId, code)
    }

    /** Returns true when MFA is disabled or the supplied code is valid. */
    suspend fun verifyLogin(
        userId: String,
        code: String?,
    ): Boolean =
        query {
            val user =
                UserDAO.find { UserTable.id eq userId.entityID(UserTable) }.forUpdate().singleOrNull()
                    ?: userId.throwNotFound("User")
            if (!user.mfaEnabled) return@query true
            val secret = user.mfaSecret ?: return@query false
            val decrypted = cipher.decrypt(secret)
            val matchedStep = code?.let { verifyStep(decrypted, it) } ?: return@query false
            val last = user.mfaLastUsedStep
            if (last != null && matchedStep <= last) return@query false
            user.mfaLastUsedStep = matchedStep
            true
        }

    fun verifyStoredSecret(
        storedSecret: String,
        code: String,
        nowMillis: Long = AppClock.now().toEpochMilli(),
    ): Boolean = verifyStoredStep(storedSecret, code, nowMillis) != null

    fun verifyStoredStep(
        storedSecret: String,
        code: String,
        nowMillis: Long = AppClock.now().toEpochMilli(),
    ): Long? = verifyStep(cipher.decrypt(storedSecret), code, nowMillis)

    fun verify(
        secret: String,
        code: String,
        nowMillis: Long = AppClock.now().toEpochMilli(),
    ): Boolean = verifyStep(secret, code, nowMillis) != null

    /** Returns the matched TOTP step so callers can reject replay of the same step. */
    fun verifyStep(
        secret: String,
        code: String,
        nowMillis: Long = AppClock.now().toEpochMilli(),
    ): Long? {
        if (!code.matches(Regex("\\d{6}"))) return null
        val current = nowMillis / 1000 / 30
        return (-1L..1L).firstOrNull { offset ->
            generateCode(secret, current + offset) == code
        }?.let { current + it }
    }

    fun generateCode(
        secret: String,
        timeStep: Long,
    ): String {
        val key = Base32.decode(secret)
        val data = ByteBuffer.allocate(8).putLong(timeStep).array()
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        val hash = mac.doFinal(data)
        val offset = (hash[hash.size - 1] and 0x0f).toInt()
        val binary =
            ((hash[offset].toInt() and 0x7f) shl 24) or
                ((hash[offset + 1].toInt() and 0xff) shl 16) or
                ((hash[offset + 2].toInt() and 0xff) shl 8) or
                (hash[offset + 3].toInt() and 0xff)
        return (binary % 1_000_000).toString().padStart(6, '0')
    }

    private fun generateRecoveryCode(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val body =
            buildString(RECOVERY_CODE_LENGTH) {
                repeat(RECOVERY_CODE_LENGTH) { append(chars[random.nextInt(chars.length)]) }
            }
        return body.substring(0, 4) + "-" + body.substring(4)
    }

    private fun normalizeRecoveryCode(code: String): String = code.trim().uppercase().replace("-", "")

    private fun looksLikeRecoveryCode(code: String): Boolean = code.trim().matches(Regex("^[A-Za-z0-9]{4}-[A-Za-z0-9]{4}$"))

    private fun otpauthUrl(
        account: String,
        secret: String,
        issuer: String = "Ktor E-Commerce",
    ): String {
        val label = "$issuer:$account"
        return "otpauth://totp/${label.replace(" ", "%20")}?secret=$secret&issuer=${issuer.replace(" ", "%20")}&digits=6&period=30"
    }

    private companion object {
        const val RECOVERY_CODE_COUNT = 8
        const val RECOVERY_CODE_LENGTH = 8
    }
}

/** Minimal RFC 4648 Base32 (no padding) for authenticator-app secrets. */
object Base32 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                out.append(ALPHABET[(buffer shr (bits - 5)) and 0x1f])
                bits -= 5
            }
        }
        if (bits > 0) out.append(ALPHABET[(buffer shl (5 - bits)) and 0x1f])
        return out.toString()
    }

    fun decode(value: String): ByteArray {
        val clean = value.uppercase().replace("=", "")
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (char in clean) {
            val index = ALPHABET.indexOf(char)
            require(index >= 0) { "Invalid Base32 character: $char" }
            buffer = (buffer shl 5) or index
            bits += 5
            if (bits >= 8) {
                out.write((buffer shr (bits - 8)) and 0xff)
                bits -= 8
            }
        }
        return out.toByteArray()
    }
}
