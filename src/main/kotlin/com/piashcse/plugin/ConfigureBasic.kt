package com.piashcse.plugin

import com.piashcse.config.DotEnvConfig
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.request.*
import io.ktor.util.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.contextual
import org.slf4j.event.Level
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

object LocalDateTimeSerializer : KSerializer<LocalDateTime> {
    private val outputFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("LocalDateTime", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: LocalDateTime,
    ) {
        // Timestamps are stored as UTC; always emit an explicit offset so clients
        // cannot misinterpret them as server-local time.
        encoder.encodeString(value.atOffset(java.time.ZoneOffset.UTC).format(outputFormatter))
    }

    override fun deserialize(decoder: Decoder): LocalDateTime {
        val text = decoder.decodeString()
        return runCatching {
            java.time.OffsetDateTime
                .parse(text)
                .atZoneSameInstant(java.time.ZoneOffset.UTC)
                .toLocalDateTime()
        }.getOrElse { LocalDateTime.parse(text) }
    }
}

object BigDecimalSerializer : KSerializer<BigDecimal> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("BigDecimal", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: BigDecimal,
    ) {
        encoder.encodeString(value.toPlainString())
    }

    override fun deserialize(decoder: Decoder): BigDecimal {
        // Accept both strings ("19.99") and JSON numbers (19.99). This keeps the
        // documented curl examples working while still serializing as a string.
        val jsonDecoder = decoder as? JsonDecoder
        if (jsonDecoder != null) {
            val element = jsonDecoder.decodeJsonElement()
            if (element is JsonPrimitive) return BigDecimal(element.content)
            throw SerializationException("Expected a numeric or string money value")
        }
        return BigDecimal(decoder.decodeString())
    }
}

/** Serializer for kotlinx.datetime.LocalDate used by profile birth dates. */
object LocalDateSerializer : KSerializer<kotlinx.datetime.LocalDate> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("LocalDate", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: kotlinx.datetime.LocalDate,
    ) = encoder.encodeString(value.toString())

    override fun deserialize(decoder: Decoder): kotlinx.datetime.LocalDate = kotlinx.datetime.LocalDate.parse(decoder.decodeString())
}

internal val appSerializersModule =
    SerializersModule {
        contextual(LocalDateTimeSerializer)
        contextual(BigDecimalSerializer)
        contextual(LocalDateSerializer)
    }

private val LOG_CONTROL_CHARS_REGEX = Regex("[\\r\\n\\t]")
private val DOWNLOAD_PATH_REGEX = Regex("^(/api/v1/.+)/(download)/[^/]+$")
private val BODY_LIMIT_EXEMPT_METHODS = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)

fun Application.configureBasic() {
    install(
        createApplicationPlugin(name = "SecurityHeaders") {
            onCall { call ->
                call.response.headers.append("X-Content-Type-Options", "nosniff", safeOnly = false)
                call.response.headers.append("X-Frame-Options", "DENY", safeOnly = false)
                call.response.headers.append("Referrer-Policy", "no-referrer", safeOnly = false)
                call.response.headers.append("Permissions-Policy", "camera=(), microphone=(), geolocation=()", safeOnly = false)
                // HSTS is meaningless (and can hurt local/dev clients) on plain HTTP.
                if (DotEnvConfig.forceHttps) {
                    call.response.headers.append("Strict-Transport-Security", "max-age=31536000; includeSubDomains", safeOnly = false)
                }
                val path = call.request.path()
                // Swagger UI ships an inline initializer script and inline styles.
                val csp =
                    if (path.startsWith("/swagger")) {
                        "default-src 'self'; script-src 'self' 'unsafe-inline' https://unpkg.com; " +
                            "style-src 'self' 'unsafe-inline' https://unpkg.com; " +
                            "img-src 'self' data: https://unpkg.com; frame-ancestors 'none'"
                    } else {
                        "default-src 'self'; frame-ancestors 'none'"
                    }
                call.response.headers.append("Content-Security-Policy", csp, safeOnly = false)
                // Public uploads are intentionally consumable by a separate
                // storefront origin; API/JSON responses stay same-origin.
                val crossOriginResource =
                    if (path.startsWith("/uploads/")) "cross-origin" else "same-origin"
                call.response.headers.append("Cross-Origin-Resource-Policy", crossOriginResource, safeOnly = false)
                call.response.headers.append("Cross-Origin-Opener-Policy", "same-origin", safeOnly = false)
            }
        },
    )
    configureCORS()
    configureBodyLimits()
    installLocalization()
    configureContentNegotiation()
    configureCallLogging()
}

/**
 * Caps request bodies before handlers buffer them. Content-Length is rejected
 * eagerly with 413; chunked/unknown-length bodies are wrapped in a limiting
 * channel. Multipart requests get a larger total cap so a valid 5 MB image plus
 * form overhead fits, while individual form fields stay small.
 */
@OptIn(InternalAPI::class)
private fun Application.configureBodyLimits() {
    install(
        createApplicationPlugin(name = "RequestBodyLimitPlugin") {
            onCall { call ->
                call.formFieldLimit = DotEnvConfig.maxFormFieldBytes
                val request = call.request
                if (request.httpMethod in BODY_LIMIT_EXEMPT_METHODS) {
                    return@onCall
                }
                val contentLength =
                    request.headers[HttpHeaders.ContentLength]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                        raw.toLongOrNull() ?: throw BadRequestException("Invalid Content-Length header")
                    }
                if (contentLength != null && contentLength < 0) {
                    throw BadRequestException("Invalid Content-Length header")
                }
                val contentType = runCatching { request.contentType() }.getOrDefault(ContentType.Any)
                val isMultipart = contentType.match(ContentType.MultiPart.FormData)
                val limit = if (isMultipart) DotEnvConfig.maxMultipartBodyBytes else DotEnvConfig.maxJsonBodyBytes
                if (contentLength != null && contentLength > limit) {
                    throw PayloadTooLargeException(limit)
                }
                if (contentLength != null) return@onCall
                val pipelineRequest = request as? PipelineRequest ?: return@onCall
                val original = pipelineRequest.receiveChannel()
                val limited = ByteChannel(autoFlush = true)
                CoroutineScope(call.coroutineContext + Dispatchers.IO).launch {
                    try {
                        val buffer = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val read = original.readAvailable(buffer, 0, buffer.size)
                            if (read < 0) break
                            total += read
                            if (total > limit) {
                                val error = PayloadTooLargeException(limit)
                                original.cancel(error)
                                limited.cancel(error)
                                return@launch
                            }
                            limited.writeFully(buffer, 0, read)
                            limited.flush()
                        }
                        limited.flushAndClose()
                    } catch (e: CancellationException) {
                        limited.cancel(e)
                        throw e
                    } catch (e: Throwable) {
                        limited.cancel(e)
                    }
                }
                pipelineRequest.setReceiveChannel(limited)
            }
        },
    )
}

private fun Application.configureCORS() {
    install(CORS) {
        val allowedOrigins = DotEnvConfig.allowedOrigins.split(",")
        val allowAllOrigins = allowedOrigins.any { it.trim() == "*" }

        if (allowAllOrigins) {
            anyHost()
        } else {
            allowedOrigins.forEach { origin ->
                val trimmed = origin.trim()
                val url = Url(trimmed)
                allowHost(
                    host = url.host,
                    schemes = listOf(url.protocol.name),
                )
            }
        }

        // Browsers reject credentialed wildcard CORS: only send credentials for explicit origins.
        allowCredentials = !allowAllOrigins
        allowNonSimpleContentTypes = true
        listOf(
            HttpMethod.Get,
            HttpMethod.Head,
            HttpMethod.Put,
            HttpMethod.Post,
            HttpMethod.Delete,
            HttpMethod.Patch,
            HttpMethod.Options,
        ).forEach { allowMethod(it) }
        exposeHeader(HttpHeaders.XRequestId)
        exposeHeader("Idempotency-Key")
        maxAgeInSeconds = 3600
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.XRequestId)
        allowHeader("Idempotency-Key")
        allowHeader("X-Requested-With")
    }
}

private fun Application.configureContentNegotiation() {
    install(ContentNegotiation) {
        json(
            Json {
                ignoreUnknownKeys = true
                // Do not silently coerce invalid enums/currencies to defaults.
                coerceInputValues = false
                // Pretty output is a debugging aid; keep production payloads small.
                prettyPrint = DotEnvConfig.jsonPrettyPrint
                serializersModule = appSerializersModule
            },
        )
    }
}

internal fun String.logSafe(): String = replace(LOG_CONTROL_CHARS_REGEX, " ").take(2_000)

private val SENSITIVE_LOG_KEYS =
    setOf(
        "password",
        "token",
        "access_token",
        "refresh_token",
        "id_token",
        "otp",
        "mfa_code",
        "verification_code",
        "secret",
        "authorization",
        "signature",
        "email",
        "phone",
        "mobile",
        "api_key",
        "apikey",
        "cookie",
    )

/**
 * Hides token-bearing path segments (digital library download tokens, signed
 * asset links) from request logs while keeping route shapes debuggable.
 */
internal fun redactRequestPath(raw: String): String {
    val path = raw.substringBefore('?')
    return when {
        path.startsWith("/api/v1/library/") -> "/api/v1/library/[REDACTED]"
        else -> {
            DOWNLOAD_PATH_REGEX.matchEntire(path)?.let { return "${it.groupValues[1]}/${it.groupValues[2]}/[REDACTED]" }
            path
        }
    }.logSafe()
}

private fun Application.configureCallLogging() {
    val httpStatusSuccess = 300
    val httpStatusRedirect = 400
    // ANSI escapes pollute container log collectors; only enable them outside production.
    val colorsEnabled = !DotEnvConfig.isProduction

    install(CallLogging) {
        level = Level.INFO
        filter { call ->
            val p = call.request.path()
            p.startsWith("/") && !p.startsWith("/health") && !p.startsWith("/swagger") && !p.startsWith("/metrics") && p != "/"
        }
        format { call ->
            val status = call.response.status()
            val httpMethod = call.request.httpMethod.value
            val userAgent = call.request.headers["User-Agent"]?.logSafe()
            val path = redactRequestPath(call.request.path())
            val queryParams =
                call.request.queryParameters
                    .entries()
                    .joinToString(", ") { (key, values) ->
                        if (key.lowercase() in SENSITIVE_LOG_KEYS) {
                            "$key=[REDACTED]"
                        } else {
                            "$key=${values.joinToString().logSafe()}"
                        }
                    }.logSafe()
            val duration = call.processingTimeMillis()
            val remoteHost =
                call.request.origin.remoteHost
                    .logSafe()
            val statusText =
                when {
                    status == null -> if (colorsEnabled) "\u001B[33mUNKNOWN\u001B[0m" else "UNKNOWN"
                    !colorsEnabled -> status.toString()
                    status.value < httpStatusSuccess -> "\u001B[32m$status\u001B[0m"
                    status.value < httpStatusRedirect -> "\u001B[33m$status\u001B[0m"
                    else -> "\u001B[31m$status\u001B[0m"
                }
            val methodText = if (colorsEnabled) "\u001B[36m$httpMethod\u001B[0m" else httpMethod
            """
            |
            |------------------------ Request Details ------------------------
            |Status: $statusText
            |Method: $methodText
            |Path: $path
            |Query Params: $queryParams
            |Remote Host: $remoteHost
            |User Agent: $userAgent
            |Duration: ${duration}ms
            |------------------------------------------------------------------
            |
            """.trimMargin()
        }
    }
}
