package com.piashcse.feature.auth

import com.piashcse.config.DotEnv
import com.piashcse.config.DotEnvConfig
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-GCM encryption for TOTP secrets at rest with key-id versioning.
 *
 * Ciphertext format: `enc:v1:<keyId>:<base64(iv || ciphertext || tag)>`.
 * Legacy `enc:v1:<base64>` rows decrypt with the primary key so key rotation
 * never breaks existing enrollments.
 */
class MfaSecretCipher(
    keyMaterial: String,
    private val keyId: String = "k1",
    previousKeys: Map<String, String> = emptyMap(),
) {
    private val keys: Map<String, SecretKeySpec> =
        (previousKeys + (keyId to keyMaterial))
            .mapValues { (_, material) -> deriveKey(material) }
    private val primaryKey: SecretKeySpec = keys.getValue(keyId)
    private val random = SecureRandom()

    fun encrypt(secret: String): String {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, primaryKey, GCMParameterSpec(128, iv))
        val encrypted = cipher.doFinal(secret.toByteArray())
        return "$PREFIX$keyId:${Base64.getEncoder().encodeToString(iv + encrypted)}"
    }

    fun decrypt(value: String): String {
        if (!value.startsWith(PREFIX)) return value // legacy plaintext rows
        val body = value.removePrefix(PREFIX)
        val separator = body.indexOf(':')
        // Old v1 payloads had no key id / second separator; base64 never contains ':'.
        val (rowKeyId, data) =
            if (separator > 0) {
                body.substring(0, separator) to body.substring(separator + 1)
            } else {
                LEGACY_KEY_ID to body
            }
        val key =
            keys[rowKeyId]
                ?: if (rowKeyId == LEGACY_KEY_ID) {
                    primaryKey
                } else {
                    error(
                        "MFA secret was encrypted with unknown key id '$rowKeyId'; configure MFA_ENCRYPTION_PREVIOUS_KEYS",
                    )
                }
        val bytes = Base64.getDecoder().decode(data)
        val iv = bytes.copyOfRange(0, 12)
        val encrypted = bytes.copyOfRange(12, bytes.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return String(cipher.doFinal(encrypted))
    }

    companion object {
        private const val PREFIX = "enc:v1:"
        private const val LEGACY_KEY_ID = "legacy"
        private val log = LoggerFactory.getLogger(MfaSecretCipher::class.java)

        private fun deriveKey(material: String): SecretKeySpec =
            SecretKeySpec(
                MessageDigest.getInstance("SHA-256").digest(material.toByteArray()),
                "AES",
            )

        fun fromConfig(): MfaSecretCipher {
            val configured = DotEnvConfig.mfaEncryptionKey
            val id = DotEnv.get("MFA_ENCRYPTION_KEY_ID", if (configured.isNotBlank()) "primary" else "derived")
            val material =
                configured.ifBlank {
                    // Never silently hide this: rotating JWT_SECRET would make all
                    // existing TOTP secrets undecryptable unless MFA_ENCRYPTION_KEY is pinned.
                    log.warn(
                        "MFA_ENCRYPTION_KEY is not configured; deriving a fallback key from JWT_SECRET. " +
                            "Configure a stable MFA_ENCRYPTION_KEY (and MFA_ENCRYPTION_KEY_ID) before rotating JWT_SECRET.",
                    )
                    com.piashcse.utils.common
                        .hmacSha256Hex(DotEnvConfig.jwtSecret, "ktor-ecom:mfa-secret-encryption")
                }
            val previous =
                (DotEnv.get("MFA_ENCRYPTION_PREVIOUS_KEYS", "") + "," + DotEnv.get("MFA_ENCRYPTION_KEYS", ""))
                    .split(',')
                    .mapNotNull { entry ->
                        val idx = entry.indexOf(':')
                        if (idx <= 0 || idx == entry.lastIndex) {
                            null
                        } else {
                            entry.substring(0, idx).trim() to entry.substring(idx + 1).trim()
                        }
                    }.filter { it.first.isNotBlank() && it.second.isNotBlank() }
                    .toMap()
            return MfaSecretCipher(material, id, previous)
        }
    }
}
