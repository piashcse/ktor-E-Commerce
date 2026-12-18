package com.piashcse.plugin

import com.piashcse.config.AppConfig
import com.piashcse.config.DotEnv
import com.piashcse.config.DotEnvConfig
import com.piashcse.utils.resilience.CircuitBreaker
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.request.receive
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PlatformHardeningTest {
    @Test
    fun `oversized JSON request is rejected with 413 envelope`() =
        testApplication {
            application {
                configureBasic()
                configureStatusPage()
                routing {
                    post("/echo") {
                        val body = call.receive<ByteArray>()
                        call.respondText(body.size.toString())
                    }
                }
            }
            val tooLarge = ByteArray((DotEnvConfig.maxJsonBodyBytes + 1).toInt()) { 'a'.code.toByte() }
            val rejected =
                client.post("/echo") {
                    contentType(ContentType.Application.Json)
                    setBody(tooLarge)
                }
            assertEquals(HttpStatusCode.PayloadTooLarge, rejected.status)
            assertContains(rejected.bodyAsText(), "PAYLOAD_TOO_LARGE")

            val ok =
                client.post("/echo") {
                    contentType(ContentType.Application.Json)
                    setBody(ByteArray(16) { 'a'.code.toByte() })
                }
            assertEquals(HttpStatusCode.OK, ok.status)
            assertEquals("16", ok.bodyAsText())
        }

    @Test
    fun `circuit breaker does not count cancellation as a provider failure`() =
        runBlocking {
            var now = 1_000L
            val breaker = CircuitBreaker("cancel", failureThreshold = 1, cooldownMs = 1_000, clock = { now })
            assertFailsWith<CancellationException> {
                breaker.execute<Unit> { throw CancellationException("client disconnected") }
            }
            assertEquals(CircuitBreaker.State.CLOSED, breaker.state())
            assertEquals("ok", breaker.execute { "ok" })
        }

    @Test
    fun `status page rethrows wrapped cancellation`() {
        val wrapped = IllegalStateException("wrapped", CancellationException("cancelled"))
        assertFailsWith<CancellationException> { wrapped.rethrowIfCancellation() }
        val nonCancellation = IllegalStateException("boom")
        nonCancellation.rethrowIfCancellation()
    }

    @Test
    fun `token bearing paths and control characters are redacted from logs`() {
        assertEquals("/api/v1/library/[REDACTED]", redactRequestPath("/api/v1/library/signed-token/download"))
        assertEquals("/api/v1/orders/tok/download/[REDACTED]", redactRequestPath("/api/v1/orders/tok/download/secret"))
        assertEquals("/api/v1/products", redactRequestPath("/api/v1/products"))
        assertEquals("a b c", "a\nb\tc".logSafe())
    }

    @Test
    fun `app config validates current test environment and rejects invalid values`() {
        AppConfig.validate()
        AppConfig.validateHttpUrl("PUBLIC_BASE_URL", "https://example.com/base")
        assertFailsWith<IllegalArgumentException> { AppConfig.validateHttpUrl("X", "ftp://example.com") }
        assertFailsWith<IllegalArgumentException> { AppConfig.validateHttpUrl("X", "httpfoo") }
        assertFailsWith<IllegalArgumentException> { AppConfig.validateHttpUrl("X", "not a url") }

        AppConfig.validateOrigins("*")
        AppConfig.validateOrigins("https://shop.example.com,http://localhost:3000")
        assertFailsWith<IllegalArgumentException> { AppConfig.validateOrigins("https://ok.example.com,not-a-url") }
        assertFailsWith<IllegalArgumentException> { AppConfig.validateOrigins(" , ") }

        AppConfig.validateRedisUrl("redis://localhost:6379")
        AppConfig.validateRedisUrl("rediss://:secret@redis.example.com:6380/0")
        assertFailsWith<IllegalArgumentException> { AppConfig.validateRedisUrl("http://localhost:6379") }
        assertFailsWith<IllegalArgumentException> { AppConfig.validateRedisUrl("redis://") }

        AppConfig.requireAllowed("PAYMENT_PROVIDER", "stripe", setOf("manual", "stripe"))
        assertFailsWith<IllegalArgumentException> {
            AppConfig.requireAllowed("PAYMENT_PROVIDER", "paypal", setOf("manual", "stripe"))
        }

        assertEquals(DotEnv.RateLimitConfig(5, 10), DotEnv.parseRateLimit("K", "5:10", 1, 1))
        assertEquals(DotEnv.RateLimitConfig(1, 1), DotEnv.parseRateLimit("K", null, 1, 1))
        listOf("5", "5:0", "0:1", "a:b", "5:1:2").forEach { bad ->
            assertFailsWith<Throwable> { DotEnv.parseRateLimit("K", bad, 1, 1) }
        }
    }

    @Test
    fun `health route remains public and reports readiness checks`() =
        testApplication {
            application {
                configureBasic()
                configureStatusPage()
                routing {
                    healthRoutes()
                }
            }
            val response = client.get("/health/ready")
            assertTrue(
                response.status == HttpStatusCode.OK || response.status == HttpStatusCode.ServiceUnavailable,
                "unexpected readiness status ${response.status}",
            )
        }
}
