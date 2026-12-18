package com.piashcse.feature.auth

import com.piashcse.utils.validator.ValidationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigInteger
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.time.Duration
import java.util.Base64

data class SocialIdentity(
    val email: String,
    val subject: String,
    val name: String? = null,
)

interface SocialHttpTransport {
    suspend fun get(
        url: String,
        headers: Map<String, String>,
    ): SocialHttpResponse
}

data class SocialHttpResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
)

class JdkSocialHttpTransport(
    private val timeout: Duration = Duration.ofSeconds(10),
) : SocialHttpTransport {
    private val client = HttpClient.newBuilder().connectTimeout(timeout).build()

    override suspend fun get(
        url: String,
        headers: Map<String, String>,
    ): SocialHttpResponse =
        withContext(Dispatchers.IO) {
            val request =
                HttpRequest.newBuilder(URI.create(url))
                    .timeout(timeout)
                    .apply { headers.forEach { (key, value) -> header(key, value) } }
                    .GET()
                    .build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            val responseHeaders =
                response.headers().map().entries.associate { (key, values) ->
                    key.lowercase() to values.joinToString(",")
                }
            SocialHttpResponse(response.statusCode(), response.body(), responseHeaders)
        }
}

/**
 * Verifies a Google ID token.
 *
 * JWT-shaped tokens are verified locally against Google's JWKS (cached for the
 * JWKS Cache-Control lifetime) with RS256 signature, issuer, audience and azp
 * checks. Opaque/test tokens fall back to Google's tokeninfo endpoint, which
 * gets the same claim validation.
 */
class GoogleTokenVerifier(
    private val clientId: String,
    private val transport: SocialHttpTransport = JdkSocialHttpTransport(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val jwksUrl = "https://www.googleapis.com/oauth2/v3/certs"

    private data class JwksCache(
        val keys: Map<String, RSAPublicKey>,
        val fetchedAtMillis: Long,
        val expiresAtMillis: Long,
    )

    @Volatile
    private var jwksCache: JwksCache? = null
    private val refreshLock = Mutex()

    suspend fun verify(idToken: String): SocialIdentity {
        if (clientId.isBlank()) throw ValidationException("Google login is not configured")
        if (idToken.isBlank()) throw ValidationException("idToken is required")
        val segments = idToken.split('.')
        return if (segments.size == 3) {
            verifyJwt(idToken, segments)
        } else {
            verifyViaTokenInfo(idToken)
        }
    }

    private suspend fun verifyViaTokenInfo(idToken: String): SocialIdentity {
        val encoded = URLEncoder.encode(idToken, StandardCharsets.UTF_8)
        val response =
            transport.get(
                "https://oauth2.googleapis.com/tokeninfo?id_token=$encoded",
                mapOf("Accept" to "application/json"),
            )
        if (response.status !in 200..299) throw ValidationException("Google token verification failed")
        val root =
            runCatching { json.parseToJsonElement(response.body).jsonObject }.getOrNull()
                ?: throw ValidationException("Invalid Google token response")
        return validateIdentity(root, enforceExpiry = true)
    }

    private suspend fun verifyJwt(
        idToken: String,
        segments: List<String>,
    ): SocialIdentity {
        val header =
            runCatching {
                json.parseToJsonElement(String(decode(segments[0]), StandardCharsets.UTF_8)).jsonObject
            }.getOrElse { throw ValidationException("Invalid Google token header") }
        if (header.string("alg") != "RS256") throw ValidationException("Unsupported Google token algorithm")
        val kid = header.string("kid")
        val key = resolveSigningKey(kid)
        val signatureValid =
            runCatching {
                val verifier = Signature.getInstance("SHA256withRSA")
                verifier.initVerify(key)
                verifier.update((segments[0] + "." + segments[1]).toByteArray(StandardCharsets.UTF_8))
                verifier.verify(decode(segments[2]))
            }.getOrDefault(false)
        if (!signatureValid) throw ValidationException("Google token signature verification failed")
        val payload =
            runCatching {
                json.parseToJsonElement(String(decode(segments[1]), StandardCharsets.UTF_8)).jsonObject
            }.getOrElse { throw ValidationException("Invalid Google token payload") }
        return validateIdentity(payload, enforceExpiry = true)
    }

    private suspend fun resolveSigningKey(kid: String?): RSAPublicKey {
        val now = clock()
        val cached = jwksCache
        if (cached != null && now < cached.expiresAtMillis) {
            val match = cached.keys[kid] ?: if (kid == null && cached.keys.size == 1) cached.keys.values.first() else null
            if (match != null) return match
        }
        // Cache miss/stale key: refresh once under a mutex so concurrent requests
        // do not stampede the JWKS endpoint.
        refreshLock.lock()
        val refreshed =
            try {
                val current = jwksCache
                if (current != null && now < current.expiresAtMillis && (kid == null || kid in current.keys)) {
                    current
                } else {
                    fetchJwks()
                }
            } finally {
                refreshLock.unlock()
            }
        return refreshed.keys[kid]
            ?: if (kid == null && refreshed.keys.size == 1) {
                refreshed.keys.values.first()
            } else {
                throw ValidationException("Unknown Google signing key")
            }
    }

    private suspend fun fetchJwks(): JwksCache {
        val response = transport.get(jwksUrl, mapOf("Accept" to "application/json"))
        if (response.status !in 200..299) throw ValidationException("Google signing keys unavailable")
        val root =
            runCatching { json.parseToJsonElement(response.body).jsonObject }.getOrNull()
                ?: throw ValidationException("Invalid Google JWKS response")
        val keysArray = root["keys"] as? JsonArray ?: throw ValidationException("Invalid Google JWKS response")
        val keys =
            keysArray.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                if (obj.string("kty") != "RSA") return@mapNotNull null
                val kid = obj.string("kid") ?: return@mapNotNull null
                val n = obj.string("n") ?: return@mapNotNull null
                val e = obj.string("e") ?: return@mapNotNull null
                runCatching {
                    val modulus = BigInteger(1, decode(n))
                    val exponent = BigInteger(1, decode(e))
                    val publicKey =
                        KeyFactory.getInstance("RSA")
                            .generatePublic(RSAPublicKeySpec(modulus, exponent)) as RSAPublicKey
                    kid to publicKey
                }.getOrNull()
            }.toMap()
        if (keys.isEmpty()) throw ValidationException("Google JWKS contained no usable keys")
        val now = clock()
        val maxAgeSeconds = response.headers["cache-control"]?.let { parseMaxAge(it) } ?: DEFAULT_JWKS_TTL_SECONDS
        val cache = JwksCache(keys, now, now + maxAgeSeconds.coerceAtLeast(60) * 1000)
        jwksCache = cache
        return cache
    }

    private fun parseMaxAge(cacheControl: String): Long? =
        cacheControl.split(',').firstNotNullOfOrNull { part ->
            val trimmed = part.trim()
            if (trimmed.startsWith("max-age=", ignoreCase = true)) {
                trimmed.substringAfter('=').trim().toLongOrNull()
            } else {
                null
            }
        }

    private fun validateIdentity(
        root: JsonObject,
        enforceExpiry: Boolean,
    ): SocialIdentity {
        val issuer = root.string("iss") ?: throw ValidationException("Google token has no issuer")
        if (issuer !in ALLOWED_ISSUERS) throw ValidationException("Google token issuer mismatch")
        val audiences =
            when (val aud = root["aud"]) {
                is JsonArray -> aud.mapNotNull { it.jsonPrimitive.contentOrNull }
                else -> listOfNotNull(root.string("aud"))
            }
        if (clientId !in audiences) throw ValidationException("Google token audience mismatch")
        val azp = root.string("azp")
        if (azp != null && azp != clientId) throw ValidationException("Google token azp mismatch")
        val verified =
            root["email_verified"]?.let { element ->
                val primitive = element as? JsonPrimitive
                primitive?.booleanOrNull ?: primitive?.contentOrNull?.toBooleanStrictOrNull()
            } ?: false
        if (!verified) throw ValidationException("Google account email is not verified")
        if (enforceExpiry) {
            val expires = root.string("exp")?.toLongOrNull() ?: 0
            if (expires <= clock() / 1000) throw ValidationException("Google token has expired")
        }
        val email =
            root.string("email")?.lowercase()
                ?: throw ValidationException("Google token has no email")
        val subject = root.string("sub") ?: throw ValidationException("Google token has no subject")
        return SocialIdentity(email = email, subject = subject, name = root.string("name"))
    }

    private fun decode(value: String): ByteArray {
        val normalized = value.replace('-', '+').replace('_', '/')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        return Base64.getDecoder().decode(padded)
    }

    private fun JsonObject.string(key: String): String? =
        this[key]?.let { element ->
            (element as? JsonPrimitive)?.contentOrNull
        }

    private companion object {
        const val DEFAULT_JWKS_TTL_SECONDS = 3600L
        val ALLOWED_ISSUERS = setOf("accounts.google.com", "https://accounts.google.com")
    }
}
