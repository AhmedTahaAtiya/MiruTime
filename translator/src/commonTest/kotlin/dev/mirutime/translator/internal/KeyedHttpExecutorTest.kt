package dev.mirutime.translator.internal

import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationError
import dev.mirutime.translator.TranslationFailure
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class KeyedHttpExecutorTest {

    @Test
    fun `transport preflight failure is not retried as a network error`() = runTest {
        var calls = 0
        val executor = KeyedHttpExecutor(
            keys = KeyRotator(listOf("key")),
            provider = ProviderId.OPENAI_COMPATIBLE,
            maxAttempts = 3,
        )

        val failure = assertFailsWith<TranslationFailure> {
            executor.execute<HttpResponse>(
                request = {
                    calls++
                    throw TranslationFailure(
                        TranslationError.LocalNetworkRequired(ProviderId.OPENAI_COMPATIBLE),
                        preflight = true,
                    )
                },
                parse = { error("unreachable") },
            )
        }

        assertEquals(1, calls)
        assertIs<TranslationError.LocalNetworkRequired>(failure.error)
    }

    @Test
    fun `provider timeout still follows the retry ladder`() = runTest {
        var calls = 0
        val executor = KeyedHttpExecutor(
            keys = KeyRotator(listOf("key")),
            provider = ProviderId.OPENAI,
            maxAttempts = 3,
        )

        val failure = assertFailsWith<TranslationFailure> {
            executor.execute<HttpResponse>(
                request = {
                    calls++
                    throw TranslationFailure(TranslationError.Network(ProviderId.OPENAI, "timed out"))
                },
                parse = { error("unreachable") },
            )
        }

        assertEquals(3, calls)
        assertIs<TranslationError.Network>(failure.error)
    }

    @Test
    fun `503 retries with exponential backoff and succeeds`() = runTest {
        val sentAt = mutableListOf<Long>()
        var calls = 0
        val client = HttpClient(MockEngine {
            sentAt += testScheduler.currentTime
            calls++
            if (calls == 1) {
                respond("high demand", HttpStatusCode.ServiceUnavailable)
            } else {
                respond("ok", HttpStatusCode.OK)
            }
        })
        val executor = KeyedHttpExecutor(
            keys = KeyRotator(listOf("key")),
            provider = ProviderId.GEMINI,
            maxAttempts = 3,
        )

        val result = executor.execute(
            request = { client.get("https://test/") },
            parse = { it.bodyAsText() },
        )

        assertEquals("ok", result)
        assertEquals(listOf(0L, 500L), sentAt)
    }

    @Test
    fun `503 Retry-After header sets the retry wait`() = runTest {
        val sentAt = mutableListOf<Long>()
        var calls = 0
        val client = HttpClient(MockEngine {
            sentAt += testScheduler.currentTime
            calls++
            if (calls == 1) {
                respond(
                    "high demand",
                    HttpStatusCode.ServiceUnavailable,
                    headersOf(HttpHeaders.RetryAfter, "3"),
                )
            } else {
                respond("ok", HttpStatusCode.OK)
            }
        })
        val executor = KeyedHttpExecutor(
            keys = KeyRotator(listOf("key")),
            provider = ProviderId.GEMINI,
            maxAttempts = 3,
        )

        val result = executor.execute(
            request = { client.get("https://test/") },
            parse = { it.bodyAsText() },
        )

        assertEquals("ok", result)
        assertEquals(listOf(0L, 3_000L), sentAt)
    }

    @Test
    fun `503 Gemini retryDelay sets the retry wait and is capped`() = runTest {
        val sentAt = mutableListOf<Long>()
        var calls = 0
        val body = """{"error":{"code":503,"message":"high demand","status":"UNAVAILABLE","details":[{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"120s"}]}}"""
        val client = HttpClient(MockEngine {
            sentAt += testScheduler.currentTime
            calls++
            if (calls == 1) {
                respond(body, HttpStatusCode.ServiceUnavailable)
            } else {
                respond("ok", HttpStatusCode.OK)
            }
        })
        val executor = KeyedHttpExecutor(
            keys = KeyRotator(listOf("key")),
            provider = ProviderId.GEMINI,
            maxAttempts = 3,
        )

        val result = executor.execute(
            request = { client.get("https://test/") },
            parse = { it.bodyAsText() },
        )

        assertEquals("ok", result)
        assertEquals(listOf(0L, 30_000L), sentAt)
    }

    @Test
    fun `503 Gemini retryDelay below backoff still waits at least the backoff`() = runTest {
        val sentAt = mutableListOf<Long>()
        var calls = 0
        val body = """{"error":{"code":503,"details":[{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"1s"}]}}"""
        val client = HttpClient(MockEngine {
            sentAt += testScheduler.currentTime
            calls++
            if (calls == 1) {
                respond(body, HttpStatusCode.ServiceUnavailable)
            } else {
                respond("ok", HttpStatusCode.OK)
            }
        })
        val executor = KeyedHttpExecutor(
            keys = KeyRotator(listOf("key")),
            provider = ProviderId.GEMINI,
            maxAttempts = 3,
        )

        val result = executor.execute(
            request = { client.get("https://test/") },
            parse = { it.bodyAsText() },
        )

        assertEquals("ok", result)
        assertEquals(listOf(0L, 1_000L), sentAt)
    }

    @Test
    fun `persistent 503 stops at maxAttempts with a server error`() = runTest {
        var calls = 0
        val client = HttpClient(MockEngine {
            calls++
            respond("high demand", HttpStatusCode.ServiceUnavailable)
        })
        val executor = KeyedHttpExecutor(
            keys = KeyRotator(listOf("key")),
            provider = ProviderId.GEMINI,
            maxAttempts = 3,
        )

        val failure = assertFailsWith<TranslationFailure> {
            executor.execute<Unit>(
                request = { client.get("https://test/") },
                parse = { error("unreachable") },
            )
        }

        assertEquals(3, calls)
        val error = assertIs<TranslationError.Server>(failure.error)
        assertEquals(503, error.status)
    }

    @Test
    fun `bad request is not retried`() = runTest {
        var calls = 0
        val client = HttpClient(MockEngine {
            calls++
            respond("""{"error":{"message":"bad payload"}}""", HttpStatusCode.BadRequest)
        })
        val executor = KeyedHttpExecutor(
            keys = KeyRotator(listOf("key")),
            provider = ProviderId.GEMINI,
            maxAttempts = 3,
        )

        val failure = assertFailsWith<TranslationFailure> {
            executor.execute<Unit>(
                request = { client.get("https://test/") },
                parse = { error("unreachable") },
            )
        }

        assertEquals(1, calls)
        assertIs<TranslationError.InvalidRequest>(failure.error)
    }

    @Test
    fun `forbidden with a single key is not retried`() = runTest {
        var calls = 0
        val client = HttpClient(MockEngine {
            calls++
            respond("""{"error":{"message":"forbidden"}}""", HttpStatusCode.Forbidden)
        })
        val executor = KeyedHttpExecutor(
            keys = KeyRotator(listOf("key")),
            provider = ProviderId.GEMINI,
            maxAttempts = 3,
        )

        val failure = assertFailsWith<TranslationFailure> {
            executor.execute<Unit>(
                request = { client.get("https://test/") },
                parse = { error("unreachable") },
            )
        }

        assertEquals(1, calls)
        assertIs<TranslationError.Auth>(failure.error)
    }

    @Test
    fun `truncated parse is not retried when the caller bisects`() = runTest {
        var calls = 0
        val client = HttpClient(MockEngine { respond("ok") })
        val executor = KeyedHttpExecutor(
            keys = KeyRotator(listOf("key")),
            provider = ProviderId.GOOGLE_PA,
            maxAttempts = 3,
        )

        val failure = assertFailsWith<TranslationFailure> {
            executor.execute<Unit>(
                request = {
                    calls++
                    client.get("https://test/")
                },
                parse = {
                    throw TranslationFailure(TranslationError.Truncated(ProviderId.GOOGLE_PA, 2, 1))
                },
                retryTruncated = false,
            )
        }

        assertEquals(1, calls)
        assertIs<TranslationError.Truncated>(failure.error)
    }

    @Test
    fun `truncated parse keeps the retry ladder by default`() = runTest {
        var calls = 0
        val client = HttpClient(MockEngine { respond("ok") })
        val executor = KeyedHttpExecutor(
            keys = KeyRotator(listOf("key")),
            provider = ProviderId.OPENAI,
            maxAttempts = 3,
        )

        val failure = assertFailsWith<TranslationFailure> {
            executor.execute<Unit>(
                request = {
                    calls++
                    client.get("https://test/")
                },
                parse = {
                    throw TranslationFailure(TranslationError.Truncated(ProviderId.OPENAI, 2, 1))
                },
            )
        }

        assertEquals(3, calls)
        assertIs<TranslationError.Truncated>(failure.error)
    }
}
