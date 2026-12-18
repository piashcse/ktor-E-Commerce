package com.piashcse.feature.auth

import com.piashcse.config.DotEnvConfig
import com.piashcse.constants.AppConstants
import com.piashcse.constants.Message
import com.piashcse.constants.UserType
import com.piashcse.database.entities.LoginResponse
import com.piashcse.database.entities.PasskeyChallengeDAO
import com.piashcse.database.entities.PasskeyChallengeTable
import com.piashcse.database.entities.PasskeyCredentialDAO
import com.piashcse.database.entities.PasskeyCredentialTable
import com.piashcse.database.entities.UserDAO
import com.piashcse.database.entities.UserTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.mapper.toUserResponse
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.extension.entityID
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.validator.InvalidMfaCodeException
import com.piashcse.utils.validator.MfaRequiredException
import com.piashcse.utils.validator.ValidationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

@Serializable
data class CredentialDescriptor(
    val id: String,
    val type: String = "public-key",
    val transports: List<String> = emptyList(),
)

@Serializable
data class PasskeyRegisterOptionsResponse(
    val challenge: String,
    val rpId: String,
    val rpName: String,
    val userId: String,
    val userName: String,
    val userDisplayName: String,
    val timeout: Long = 60_000,
    val excludeCredentials: List<CredentialDescriptor> = emptyList(),
    val userVerification: String = "preferred",
)

@Serializable
data class PasskeyRegisterRequest(
    val credentialId: String,
    val clientDataJson: String,
    val publicKey: String = "",
    val name: String? = null,
    val transports: List<String> = emptyList(),
    /** Current password or MFA code is required for step-up before adding a passkey. */
    val password: String? = null,
    val mfaCode: String? = null,
    /** Base64url authenticatorData from the WebAuthn ceremony (required proof when no attestationObject). */
    val authenticatorData: String? = null,
    /** Base64url CBOR attestationObject; preferred because it binds authData + credential key. */
    val attestationObject: String? = null,
)

@Serializable
data class PasskeyDeleteRequest(
    val password: String? = null,
    val mfaCode: String? = null,
)

@Serializable
data class PasskeyLoginOptionsRequest(
    val email: String,
    val userType: String = "customer",
)

@Serializable
data class PasskeyLoginOptionsResponse(
    val challenge: String,
    val rpId: String,
    val timeout: Long = 60_000,
    val allowCredentials: List<CredentialDescriptor> = emptyList(),
    val userVerification: String = "preferred",
)

@Serializable
data class PasskeyLoginRequest(
    val email: String,
    val userType: String = "customer",
    val credentialId: String,
    val clientDataJson: String,
    val authenticatorData: String,
    val signature: String,
    val mfaCode: String? = null,
)

@Serializable
data class PasskeyCredentialResponse(
    val id: String,
    val credentialId: String,
    val name: String?,
    val transports: String?,
    val signCount: Long,
    val createdAt: String?,
    val lastUsedAt: String?,
)

/**
 * WebAuthn service. Ceremony challenges are persisted for five minutes so a login/registration
 * started on one node can be completed on another. Assertion verification uses the stored ES256
 * (P-256) SPKI public key. Registration parses and validates authenticatorData/attestationObject.
 */
class PasskeyService(
    private val authRepo: AuthRepository,
    private val rpId: String,
    private val rpName: String,
    private val origin: String,
    private val mfaService: MfaService,
    private val requireUserVerification: Boolean = DotEnvConfig.webauthnRequireUv,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    suspend fun registerOptions(userId: String): PasskeyRegisterOptionsResponse {
        val user = query { UserDAO.findById(userId) ?: userId.throwNotFound("User") }
        val challenge = createChallenge(user.id.value, "register")
        val existing =
            query {
                PasskeyCredentialDAO.find {
                    PasskeyCredentialTable.userId eq userId.entityID(UserTable)
                }.map { it.toDescriptor() }
            }
        return PasskeyRegisterOptionsResponse(
            challenge = challenge,
            rpId = rpId,
            rpName = rpName,
            userId = base64Url(userId.toByteArray()),
            userName = user.email,
            userDisplayName = user.email,
            excludeCredentials = existing,
            userVerification = if (requireUserVerification) "required" else "preferred",
        )
    }

    suspend fun register(
        userId: String,
        request: PasskeyRegisterRequest,
    ): PasskeyCredentialResponse {
        reauthenticate(userId, request.password, request.mfaCode)
        val clientDataBytes = decode(request.clientDataJson)
        verifyClientData(request.clientDataJson, "webauthn.create", userId, "register")
        val proof = validateRegistrationProof(request, clientDataBytes)
        val existing =
            query {
                PasskeyCredentialDAO.find { PasskeyCredentialTable.credentialId eq request.credentialId }
                    .firstOrNull()
            }
        if (existing != null) throw ValidationException("Passkey is already registered")
        val registered =
            query {
                PasskeyCredentialDAO.new {
                    this.userId = userId.entityID(UserTable)
                    this.credentialId = request.credentialId
                    this.publicKey = proof.publicKeyBase64
                    this.signCount = proof.signCount
                    this.transports = request.transports.joinToString(",").takeIf { it.isNotBlank() }
                    this.name = request.name
                }.toResponse()
            }
        auditAuth(userId, "PASSKEY_REGISTERED", "PASSKEY", registered.id)
        return registered
    }

    suspend fun loginOptions(request: PasskeyLoginOptionsRequest): PasskeyLoginOptionsResponse {
        val userType = UserType.fromString(request.userType) ?: throw ValidationException("Invalid user type")
        val user = authRepo.findUserByEmailAndType(request.email.lowercase(), userType)
        // Avoid account enumeration: unknown emails get a synthetic challenge and
        // the same empty allowCredentials shape; no credential is created.
        if (user == null) {
            val syntheticChallenge = base64Url(ByteArray(32).also { random.nextBytes(it) })
            return PasskeyLoginOptionsResponse(
                challenge = syntheticChallenge,
                rpId = rpId,
                allowCredentials = emptyList(),
                userVerification = if (requireUserVerification) "required" else "preferred",
            )
        }
        val challenge = createChallenge(user.id.value, "login")
        val credentials =
            query {
                PasskeyCredentialDAO.find {
                    PasskeyCredentialTable.userId eq user.id
                }.map { it.toDescriptor() }
            }
        return PasskeyLoginOptionsResponse(
            challenge = challenge,
            rpId = rpId,
            allowCredentials = credentials,
            userVerification = if (requireUserVerification) "required" else "preferred",
        )
    }

    suspend fun login(
        request: PasskeyLoginRequest,
        ipAddress: String? = null,
    ): LoginResponse {
        val userType = UserType.fromString(request.userType) ?: throw ValidationException("Invalid user type")
        checkLockout(request.email, userType, ipAddress)
        val user =
            authRepo.findUserByEmailAndType(request.email.lowercase(), userType)
                ?: throw ValidationException("Invalid passkey login")

        // Verify the WebAuthn assertion BEFORE consuming/recording the MFA step
        // and before revealing account-state details (avoids enumeration).
        try {
            verifyClientData(request.clientDataJson, "webauthn.get", user.id.value, "login")
            val authenticatorData = decode(request.authenticatorData)
            val rpIdHash = MessageDigest.getInstance("SHA-256").digest(rpId.toByteArray())
            if (authenticatorData.size < 37 || !authenticatorData.copyOfRange(0, 32).contentEquals(rpIdHash)) {
                throw ValidationException("Authenticator is not bound to this relying party")
            }
            val flags = authenticatorData[32].toInt() and 0xff
            if (flags and 0x01 == 0) throw ValidationException("User presence is required")
            if (requireUserVerification && flags and 0x04 == 0) {
                throw ValidationException("User verification is required")
            }
            val newSignCount = readSignCount(authenticatorData)
            query {
                val credential =
                    PasskeyCredentialDAO.find {
                        (PasskeyCredentialTable.credentialId eq request.credentialId) and
                            (PasskeyCredentialTable.userId eq user.id)
                    }.forUpdate().firstOrNull()
                        ?: throw ValidationException("Invalid passkey login")
                if (!verifySignature(credential, request.clientDataJson, request.authenticatorData, request.signature)) {
                    throw ValidationException("Invalid passkey signature")
                }
                if (credential.signCount > 0 && newSignCount <= credential.signCount) {
                    throw ValidationException("Passkey counter regression; credential may be cloned")
                }
                credential.signCount = maxOf(credential.signCount, newSignCount)
                credential.lastUsedAt = currentUtc()
            }
        } catch (e: ValidationException) {
            recordFailure(request.email, userType, ipAddress, user.id.value)
            throw e
        }
        if (!user.isActive) throw ValidationException("Account has been deactivated")
        if (!user.isVerified) throw ValidationException(Message.Auth.ACCOUNT_NOT_VERIFIED)

        if (user.mfaEnabled) {
            val secret = user.mfaSecret ?: throw ValidationException("MFA is not configured")
            if (request.mfaCode.isNullOrBlank()) throw MfaRequiredException()
            val mfaValid =
                mfaService.verifyAndConsumeLoginCode(
                    userId = user.id.value,
                    storedSecret = secret,
                    lastUsedStep = user.mfaLastUsedStep,
                    code = request.mfaCode,
                    authRepo = authRepo,
                )
            if (!mfaValid) {
                val attemptCount = recordFailure(request.email, userType, ipAddress, user.id.value)
                if (attemptCount >= AppConstants.Authentication.MAX_LOGIN_ATTEMPTS) {
                    throw ValidationException(Message.Auth.accountLocked(AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES))
                }
                throw InvalidMfaCodeException()
            }
        }
        resetLoginAttempts(request.email, userType, ipAddress)
        val tokens = authRepo.generateTokenPair(user.id.value, user.email, user.userType.name)
        authRepo.storeRefreshToken(user.id.value, tokens.refreshToken)
        auditAuth(
            actorUserId = user.id.value,
            action = "PASSKEY_LOGIN_SUCCESS",
            resourceType = "USER",
            resourceId = user.id.value,
            ipAddress = ipAddress,
        )
        return LoginResponse(user.toUserResponse(), tokens.accessToken, tokens.refreshToken, tokens.expiresIn)
    }

    suspend fun list(userId: String): List<PasskeyCredentialResponse> =
        query {
            PasskeyCredentialDAO.find { PasskeyCredentialTable.userId eq userId.entityID(UserTable) }
                .map { it.toResponse() }
        }

    suspend fun delete(
        userId: String,
        id: String,
        request: PasskeyDeleteRequest = PasskeyDeleteRequest(),
    ): Boolean {
        reauthenticate(userId, request.password, request.mfaCode)
        val deleted =
            query {
                val credential =
                    PasskeyCredentialDAO.find {
                        (PasskeyCredentialTable.id eq id.entityID(PasskeyCredentialTable)) and
                            (PasskeyCredentialTable.userId eq userId.entityID(UserTable))
                    }.firstOrNull() ?: return@query false
                credential.delete()
                true
            }
        if (deleted) auditAuth(userId, "PASSKEY_DELETED", "PASSKEY", id)
        return deleted
    }

    private suspend fun reauthenticate(
        userId: String,
        password: String?,
        mfaCode: String?,
    ) {
        val user = query { UserDAO.findById(userId) ?: userId.throwNotFound("User") }
        if (!password.isNullOrBlank() && !authRepo.verifyUserPassword(userId, password)) {
            throw ValidationException("Invalid password")
        }
        if (user.mfaEnabled) {
            val secret = user.mfaSecret ?: throw ValidationException("MFA is not configured")
            if (mfaCode.isNullOrBlank()) throw MfaRequiredException()
            val valid =
                mfaService.verifyAndConsumeLoginCode(
                    userId = userId,
                    storedSecret = secret,
                    lastUsedStep = user.mfaLastUsedStep,
                    code = mfaCode,
                    authRepo = authRepo,
                )
            if (!valid) throw InvalidMfaCodeException()
        }
        if (!user.mfaEnabled && password.isNullOrBlank()) {
            throw ValidationException("Password or MFA code is required to change passkeys")
        }
    }

    private suspend fun verifyClientData(
        encoded: String,
        expectedType: String,
        userId: String,
        expectedChallengeType: String,
    ) {
        val root =
            runCatching { json.parseToJsonElement(String(decode(encoded))).jsonObject }
                .getOrElse { throw ValidationException("Invalid clientDataJSON") }
        val type = root["type"]?.jsonPrimitive?.contentOrNull
        val challenge =
            root["challenge"]?.jsonPrimitive?.contentOrNull
                ?: throw ValidationException("Missing WebAuthn challenge")
        val actualOrigin = root["origin"]?.jsonPrimitive?.contentOrNull
        if (type != expectedType) throw ValidationException("Invalid WebAuthn ceremony type")
        if (actualOrigin != origin) throw ValidationException("Invalid WebAuthn origin")
        query {
            val stored =
                PasskeyChallengeDAO.find { PasskeyChallengeTable.challenge eq challenge }
                    .forUpdate()
                    .firstOrNull() ?: throw ValidationException("WebAuthn challenge expired")
            if (stored.consumedAt != null ||
                stored.userId.value != userId ||
                stored.type != expectedChallengeType ||
                !stored.expiresAt.isAfter(currentUtc())
            ) {
                throw ValidationException("Invalid WebAuthn challenge")
            }
            // Single-use: consume inside the same locked transaction.
            stored.consumedAt = currentUtc()
        }
    }

    private fun verifySignature(
        credential: PasskeyCredentialDAO,
        clientDataJson: String,
        authenticatorData: String,
        signature: String,
    ): Boolean =
        runCatching {
            val key =
                KeyFactory.getInstance("EC").generatePublic(
                    X509EncodedKeySpec(decode(credential.publicKey)),
                ) as ECPublicKey
            if (!isP256(key)) return false
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(key)
            verifier.update(decode(authenticatorData))
            verifier.update(MessageDigest.getInstance("SHA-256").digest(decode(clientDataJson)))
            verifier.verify(decode(signature))
        }.getOrDefault(false)

    private fun validateRegistrationProof(
        request: PasskeyRegisterRequest,
        clientDataBytes: ByteArray,
    ): RegistrationProof {
        val attestationObject = request.attestationObject?.takeIf { it.isNotBlank() }
        val authenticatorDataRaw = request.authenticatorData?.takeIf { it.isNotBlank() }
        val (authDataBytes, attestation) =
            if (attestationObject != null) {
                val map =
                    runCatching { CborDecoder(decode(attestationObject)).decode() as? Map<*, *> }.getOrNull()
                        ?: throw ValidationException("Invalid attestationObject")
                val fmt = map["fmt"] as? String ?: throw ValidationException("Missing attestation format")
                val authData = map["authData"] as? ByteArray ?: throw ValidationException("Missing attestation authData")
                val attStmt = map["attStmt"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
                authData to AttestationStatement(fmt, attStmt)
            } else if (authenticatorDataRaw != null) {
                decode(authenticatorDataRaw) to null
            } else {
                throw ValidationException("Passkey authenticator proof is required")
            }

        val parsed = parseAuthenticatorData(authDataBytes, requireAttestedCredential = true)
        val attestedCredentialId =
            parsed.credentialId ?: throw ValidationException("Missing attested credential id")
        if (!credentialIdMatches(request.credentialId, attestedCredentialId)) {
            throw ValidationException("Credential id does not match authenticator data")
        }
        val credentialKey =
            parsed.publicKey ?: throw ValidationException("Missing attested credential public key")
        val derivedSpki = Base64.getEncoder().encodeToString(credentialKey.encoded)
        validatePublicKey(derivedSpki)
        if (request.publicKey.isNotBlank()) {
            val supplied = decode(request.publicKey)
            if (!supplied.contentEquals(credentialKey.encoded)) {
                throw ValidationException("Passkey public key does not match authenticator data")
            }
        }
        attestation?.let {
            val clientDataHash = MessageDigest.getInstance("SHA-256").digest(clientDataBytes)
            verifyAttestationStatement(it.fmt, it.statement, authDataBytes, clientDataHash, credentialKey)
        }
        return RegistrationProof(derivedSpki, parsed.signCount)
    }

    private fun parseAuthenticatorData(
        data: ByteArray,
        requireAttestedCredential: Boolean,
    ): ParsedAuthenticatorData {
        if (data.size < 37 || !data.copyOfRange(0, 32).contentEquals(sha256(rpId))) {
            throw ValidationException("Authenticator is not bound to this relying party")
        }
        val flags = data[32].toInt() and 0xff
        if (flags and 0x01 == 0) throw ValidationException("User presence is required")
        if (requireUserVerification && flags and 0x04 == 0) {
            throw ValidationException("User verification is required")
        }
        val signCount = readSignCount(data)
        if (flags and 0x40 == 0) {
            if (requireAttestedCredential) throw ValidationException("Missing attested credential data")
            return ParsedAuthenticatorData(signCount, null, null)
        }
        if (data.size < 55) throw ValidationException("Truncated attested credential data")
        // bytes 37..52 are AAGUID; 53..54 are credential id length (big endian).
        val credentialIdLength = ((data[53].toInt() and 0xff) shl 8) or (data[54].toInt() and 0xff)
        if (credentialIdLength <= 0 || data.size < 55 + credentialIdLength) {
            throw ValidationException("Invalid attested credential id")
        }
        val credentialId = data.copyOfRange(55, 55 + credentialIdLength)
        val keyOffset = 55 + credentialIdLength
        val coseKey =
            runCatching {
                CborDecoder(data, keyOffset).decode() as? Map<*, *>
            }.getOrNull() ?: throw ValidationException("Invalid COSE credential public key")
        val publicKey = coseKeyToEcPublicKey(coseKey)
        return ParsedAuthenticatorData(signCount, credentialId, publicKey)
    }

    private fun coseKeyToEcPublicKey(coseKey: Map<*, *>): ECPublicKey {
        if (coseKey.intKey(1) != 2) throw ValidationException("Only EC2 passkey keys are supported")
        if (coseKey.intKey(-1) != 1) throw ValidationException("Only P-256 passkey keys are supported")
        val x = coseKey.coseValue(-2) as? ByteArray ?: throw ValidationException("COSE key missing x coordinate")
        val y = coseKey.coseValue(-3) as? ByteArray ?: throw ValidationException("COSE key missing y coordinate")
        if (x.size != 32 || y.size != 32) throw ValidationException("Invalid P-256 key coordinates")
        val xInt = BigInteger(1, x)
        val yInt = BigInteger(1, y)
        val params = p256Params()
        val p = (params.curve.field as java.security.spec.ECFieldFp).p
        if (xInt >= p || yInt >= p) throw ValidationException("Invalid P-256 key coordinates")
        val left = yInt.multiply(yInt).mod(p)
        val right = xInt.pow(3).add(params.curve.a.multiply(xInt)).add(params.curve.b).mod(p)
        if (left != right) throw ValidationException("Passkey public key is not on P-256 curve")
        return runCatching {
            KeyFactory.getInstance("EC").generatePublic(
                ECPublicKeySpec(ECPoint(xInt, yInt), params),
            ) as ECPublicKey
        }.getOrElse { throw ValidationException("Invalid passkey public key") }
    }

    private fun verifyAttestationStatement(
        fmt: String,
        attStmt: Map<*, *>,
        authData: ByteArray,
        clientDataHash: ByteArray,
        credentialKey: ECPublicKey,
    ) {
        when (fmt) {
            "none" -> {
                if (attStmt.isNotEmpty()) throw ValidationException("Invalid none attestation statement")
            }
            "packed" -> {
                val alg = attStmt["alg"].asInt() ?: throw ValidationException("Missing attestation algorithm")
                val sig = attStmt["sig"] as? ByteArray ?: throw ValidationException("Missing attestation signature")
                val x5c = attStmt["x5c"] as? List<*>
                val verificationKey =
                    if (!x5c.isNullOrEmpty()) {
                        val certBytes = x5c.first() as? ByteArray ?: throw ValidationException("Invalid attestation certificate")
                        val cert =
                            runCatching {
                                CertificateFactory.getInstance("X.509")
                                    .generateCertificate(ByteArrayInputStream(certBytes))
                            }.getOrNull() ?: throw ValidationException("Invalid attestation certificate")
                        cert.publicKey
                    } else {
                        credentialKey
                    }
                val signatureAlgorithm =
                    when (alg) {
                        -7 -> "SHA256withECDSA"
                        -257 -> "SHA256withRSA"
                        else -> throw ValidationException("Unsupported attestation algorithm")
                    }
                val signatureValid =
                    runCatching {
                        Signature.getInstance(signatureAlgorithm).run {
                            initVerify(verificationKey)
                            update(authData + clientDataHash)
                            verify(sig)
                        }
                    }.getOrDefault(false)
                if (!signatureValid) throw ValidationException("Invalid attestation signature")
            }
            else -> throw ValidationException("Unsupported attestation format: $fmt")
        }
    }

    private fun validatePublicKey(publicKey: String): ECPublicKey {
        val key =
            runCatching {
                KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decode(publicKey))) as? ECPublicKey
            }.getOrNull() ?: throw ValidationException("Invalid passkey public key")
        if (!isP256(key)) throw ValidationException("Only P-256 passkeys are supported")
        return key
    }

    private fun isP256(key: ECPublicKey): Boolean {
        val expected = p256Params()
        val actual = key.params
        return actual.order == expected.order &&
            actual.curve.field.fieldSize == expected.curve.field.fieldSize &&
            actual.curve.a == expected.curve.a &&
            actual.curve.b == expected.curve.b &&
            actual.generator == expected.generator
    }

    private fun p256Params(): ECParameterSpec =
        AlgorithmParameters.getInstance("EC").run {
            init(ECGenParameterSpec("secp256r1"))
            getParameterSpec(ECParameterSpec::class.java)
        }

    private fun readSignCount(authenticatorData: ByteArray): Long =
        ((authenticatorData[33].toLong() and 0xff) shl 24) or
            ((authenticatorData[34].toLong() and 0xff) shl 16) or
            ((authenticatorData[35].toLong() and 0xff) shl 8) or
            (authenticatorData[36].toLong() and 0xff)

    private fun credentialIdMatches(
        requestedId: String,
        attestedId: ByteArray,
    ): Boolean {
        if (requestedId == base64Url(attestedId)) return true
        if (requestedId.toByteArray().contentEquals(attestedId)) return true
        val decoded = runCatching { decode(requestedId) }.getOrNull()
        return decoded != null && decoded.contentEquals(attestedId)
    }

    private suspend fun checkLockout(
        email: String,
        userType: UserType,
        ipAddress: String?,
    ) {
        val attempt =
            if (ipAddress == null) {
                authRepo.getLoginAttempt(email, userType)
            } else {
                authRepo.getLoginAttempt(email, userType, ipAddress)
            }
        if (attempt?.isLocked == true) {
            throw ValidationException(Message.Auth.accountLocked(AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES))
        }
        if (attempt != null && attempt.attemptCount >= AppConstants.Authentication.MAX_LOGIN_ATTEMPTS) {
            resetLoginAttempts(email, userType, ipAddress)
        }
    }

    private suspend fun recordFailure(
        email: String,
        userType: UserType,
        ipAddress: String?,
        userId: String,
    ): Int {
        val count =
            if (ipAddress == null) {
                authRepo.recordFailedAttempt(email, userType, null)
            } else {
                authRepo.recordFailedAttempt(email, userType, ipAddress)
            }
        auditAuth(userId, "PASSKEY_LOGIN_FAILED", "USER", userId, outcome = "FAILURE", ipAddress = ipAddress)
        if (count >= AppConstants.Authentication.MAX_LOGIN_ATTEMPTS) {
            if (ipAddress == null) {
                authRepo.lockAccount(email, userType, AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES)
            } else {
                authRepo.lockAccount(email, userType, AppConstants.Authentication.ACCOUNT_LOCKOUT_MINUTES, ipAddress)
            }
        }
        return count
    }

    private suspend fun resetLoginAttempts(
        email: String,
        userType: UserType,
        ipAddress: String?,
    ) {
        if (ipAddress == null) {
            authRepo.resetLoginAttempts(email, userType)
        } else {
            authRepo.resetLoginAttempts(email, userType, ipAddress)
        }
    }

    private suspend fun createChallenge(
        userId: String,
        type: String,
    ): String =
        query {
            val now = currentUtc()
            PasskeyChallengeTable.deleteWhere { PasskeyChallengeTable.expiresAt less now }
            // WebAuthn challenges are byte arrays. Store/return the base64url
            // representation that browsers echo in clientDataJSON.
            val value = base64Url(ByteArray(32).also { random.nextBytes(it) })
            PasskeyChallengeDAO.new {
                challenge = value
                this.userId = userId.entityID(UserTable)
                this.type = type
                this.expiresAt = now.plusMinutes(5)
            }
            value
        }

    private fun sha256(value: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())

    private fun decode(value: String): ByteArray {
        val normalized = value.replace('-', '+').replace('_', '/')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        return Base64.getDecoder().decode(padded)
    }

    private fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun PasskeyCredentialDAO.toResponse() =
        PasskeyCredentialResponse(
            id = id.value,
            credentialId = credentialId,
            name = name,
            transports = transports,
            signCount = signCount,
            createdAt = createdAt.toUtcString(),
            lastUsedAt = lastUsedAt?.toUtcString(),
        )

    private fun PasskeyCredentialDAO.toDescriptor() =
        CredentialDescriptor(
            id = credentialId,
            transports = transports?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
        )

    private data class RegistrationProof(
        val publicKeyBase64: String,
        val signCount: Long,
    )

    private data class AttestationStatement(
        val fmt: String,
        val statement: Map<*, *>,
    )

    private data class ParsedAuthenticatorData(
        val signCount: Long,
        val credentialId: ByteArray?,
        val publicKey: ECPublicKey?,
    )
}

/** Minimal WebAuthn COSE/CBOR decoder used for attestation proof validation. */
internal class CborDecoder(
    private val bytes: ByteArray,
    private var position: Int = 0,
) {
    fun decode(): Any? {
        require(position < bytes.size) { "Truncated CBOR" }
        val initial = bytes[position++].toInt() and 0xff
        val major = initial ushr 5
        val additional = initial and 0x1f
        return when (major) {
            0 -> readLength(additional)
            1 -> -1L - readLength(additional)
            2 -> readBytes(readLength(additional).toInt())
            3 -> String(readBytes(readLength(additional).toInt()), Charsets.UTF_8)
            4 -> List(readLength(additional).toInt()) { decode() }
            5 -> {
                val size = readLength(additional).toInt()
                val map = LinkedHashMap<Any?, Any?>()
                repeat(size) {
                    val key = decode()
                    map[key] = decode()
                }
                map
            }
            6 -> {
                readLength(additional)
                decode()
            }
            7 ->
                when (additional) {
                    20 -> false
                    21 -> true
                    22, 23 -> null
                    24 -> {
                        position += 1
                        null
                    }
                    25 -> {
                        position += 2
                        null
                    }
                    26 -> {
                        position += 4
                        null
                    }
                    27 -> {
                        position += 8
                        null
                    }
                    else -> null
                }
            else -> throw IllegalArgumentException("Unsupported CBOR item")
        }
    }

    private fun readLength(additional: Int): Long =
        when {
            additional < 24 -> additional.toLong()
            additional == 24 -> readUnsignedByte().toLong()
            additional == 25 -> readUnsigned(2)
            additional == 26 -> readUnsigned(4)
            additional == 27 -> readUnsigned(8)
            else -> throw IllegalArgumentException("Indefinite CBOR length unsupported")
        }

    private fun readUnsigned(byteCount: Int): Long {
        require(position + byteCount <= bytes.size) { "Truncated CBOR integer" }
        var value = 0L
        repeat(byteCount) {
            value = (value shl 8) or (bytes[position++].toLong() and 0xff)
        }
        return value
    }

    private fun readUnsignedByte(): Int {
        require(position < bytes.size) { "Truncated CBOR" }
        return bytes[position++].toInt() and 0xff
    }

    private fun readBytes(length: Int): ByteArray {
        require(length >= 0 && position + length <= bytes.size) { "Truncated CBOR bytes" }
        val out = bytes.copyOfRange(position, position + length)
        position += length
        return out
    }
}

private fun Map<*, *>.coseValue(key: Int): Any? = this[key] ?: this[key.toLong()]

private fun Map<*, *>.intKey(key: Int): Int? =
    when (val value = coseValue(key)) {
        is Number -> value.toInt()
        else -> null
    }

private fun Any?.asInt(): Int? =
    when (this) {
        is Number -> toInt()
        else -> null
    }
