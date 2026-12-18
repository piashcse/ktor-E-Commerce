package com.piashcse.database

import at.favre.lib.crypto.bcrypt.BCrypt
import com.piashcse.constants.UserType
import com.piashcse.database.entities.UserDAO
import com.piashcse.feature.auth.AuthRepositoryImpl
import com.piashcse.feature.auth.MfaService
import com.piashcse.feature.auth.PasskeyDeleteRequest
import com.piashcse.feature.auth.PasskeyLoginOptionsRequest
import com.piashcse.feature.auth.PasskeyLoginRequest
import com.piashcse.feature.auth.PasskeyRegisterRequest
import com.piashcse.feature.auth.PasskeyService
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.ByteArrayOutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** WebAuthn passkey registration and assertion against PostgreSQL. */
class PasskeyIntegrationTest {
    @Test
    fun `passkey registration and login`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            runPasskeyFlow(jdbcUrl, user, password)
        }
    }

    private fun runPasskeyFlow(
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

        val suffix = UUID.randomUUID().toString().take(8)
        lateinit var userId: String
        lateinit var email: String
        transaction {
            val customer =
                UserDAO.new {
                    this.email = "passkey-$suffix@example.com"
                    userType = UserType.CUSTOMER
                    password = BCrypt.withDefaults().hashToString(10, "password123".toCharArray())
                    isVerified = true
                    isActive = true
                }
            userId = customer.id.value
            email = customer.email
        }

        val service = PasskeyService(AuthRepositoryImpl(), "localhost", "Ktor E-Commerce", "http://localhost:3000", MfaService())
        // A second instance simulates another node: the DB challenge store must be shared.
        val otherNode = PasskeyService(AuthRepositoryImpl(), "localhost", "Ktor E-Commerce", "http://localhost:3000", MfaService())
        val keyPair = generateKeyPair()
        val credentialId = "cred-$suffix"

        val options = kotlinx.coroutines.runBlocking { service.registerOptions(userId) }
        val registerClientData =
            clientData(
                type = "webauthn.create",
                challenge = options.challenge,
            )
        val registered =
            kotlinx.coroutines.runBlocking {
                otherNode.register(
                    userId,
                    PasskeyRegisterRequest(
                        credentialId = credentialId,
                        clientDataJson = base64Url(registerClientData.toByteArray()),
                        publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
                        name = "Test key",
                        password = "password123",
                        authenticatorData = base64Url(registrationAuthenticatorData(credentialId, keyPair)),
                    ),
                )
            }
        assertEquals(credentialId, registered.credentialId)
        assertEquals(1, kotlinx.coroutines.runBlocking { service.list(userId) }.size)

        val loginOptions =
            kotlinx.coroutines.runBlocking {
                service.loginOptions(PasskeyLoginOptionsRequest(email, "customer"))
            }
        assertTrue(loginOptions.allowCredentials.any { it.id == credentialId })
        val loginClientData =
            clientData(
                type = "webauthn.get",
                challenge = loginOptions.challenge,
            )
        val authData =
            ByteArray(37).also {
                MessageDigest.getInstance("SHA-256").digest("localhost".toByteArray()).copyInto(it)
                it[32] = 0x01
                it[36] = 1
            }
        val signature =
            sign(
                keyPair,
                authData + MessageDigest.getInstance("SHA-256").digest(loginClientData.toByteArray()),
            )
        val login =
            kotlinx.coroutines.runBlocking {
                otherNode.login(
                    PasskeyLoginRequest(
                        email = email,
                        userType = "customer",
                        credentialId = credentialId,
                        clientDataJson = base64Url(loginClientData.toByteArray()),
                        authenticatorData = base64Url(authData),
                        signature = base64Url(signature),
                    ),
                )
            }
        assertTrue(login.accessToken.isNotBlank())
        assertTrue(login.refreshToken.isNotBlank())
        assertEquals(
            credentialId,
            kotlinx.coroutines
                .runBlocking { service.list(userId) }
                .single()
                .credentialId,
        )

        // Replaying the same authenticator counter must be rejected as a possible clone.
        val replayOptions =
            kotlinx.coroutines.runBlocking { service.loginOptions(PasskeyLoginOptionsRequest(email, "customer")) }
        val replayClientData = clientData("webauthn.get", replayOptions.challenge)
        val replaySignature =
            sign(keyPair, authData + MessageDigest.getInstance("SHA-256").digest(replayClientData.toByteArray()))
        assertFailsWith<com.piashcse.utils.validator.ValidationException> {
            kotlinx.coroutines.runBlocking {
                service.login(
                    PasskeyLoginRequest(
                        email = email,
                        userType = "customer",
                        credentialId = credentialId,
                        clientDataJson = base64Url(replayClientData.toByteArray()),
                        authenticatorData = base64Url(authData),
                        signature = base64Url(replaySignature),
                    ),
                )
            }
        }

        assertTrue(
            kotlinx.coroutines.runBlocking {
                service.delete(userId, registered.id, PasskeyDeleteRequest(password = "password123"))
            },
        )
        assertTrue(kotlinx.coroutines.runBlocking { service.list(userId) }.isEmpty())
    }

    private fun clientData(
        type: String,
        challenge: String,
    ): String = """{"type":"$type","challenge":"$challenge","origin":"http://localhost:3000"}"""

    private fun generateKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

    private fun registrationAuthenticatorData(
        credentialId: String,
        keyPair: KeyPair,
    ): ByteArray {
        val credentialKey = keyPair.public as ECPublicKey
        val x = credentialKey.w.affineX.toByteArray()
        val y = credentialKey.w.affineY.toByteArray()

        fun fixed32(value: ByteArray): ByteArray {
            val out = ByteArray(32)
            val source = if (value.size > 32) value.copyOfRange(value.size - 32, value.size) else value
            source.copyInto(out, 32 - source.size)
            return out
        }
        val credentialIdBytes = credentialId.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(MessageDigest.getInstance("SHA-256").digest("localhost".toByteArray()))
        out.write(0x41) // UP + AT
        out.write(byteArrayOf(0, 0, 0, 0))
        out.write(ByteArray(16)) // AAGUID
        out.write((credentialIdBytes.size ushr 8) and 0xff)
        out.write(credentialIdBytes.size and 0xff)
        out.write(credentialIdBytes)
        // COSE EC2 P-256 key: {1: 2, 3: -7, -1: 1, -2: x, -3: y}
        out.write(0xA5)
        out.write(0x01)
        out.write(0x02)
        out.write(0x03)
        out.write(0x26)
        out.write(0x20)
        out.write(0x01)
        out.write(0x21)
        out.write(0x58)
        out.write(0x20)
        out.write(fixed32(x))
        out.write(0x22)
        out.write(0x58)
        out.write(0x20)
        out.write(fixed32(y))
        return out.toByteArray()
    }

    private fun sign(
        keyPair: KeyPair,
        data: ByteArray,
    ): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(keyPair.private)
            update(data)
            sign()
        }

    private fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
