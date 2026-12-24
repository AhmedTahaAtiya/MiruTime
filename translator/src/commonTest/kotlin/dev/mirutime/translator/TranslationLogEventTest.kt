package dev.mirutime.translator

import dev.mirutime.core.api.Outcome
import dev.mirutime.translator.internal.KtorTranslationHttpClient
import dev.mirutime.translator.internal.nextLogRequestId
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TranslationLogEventTest {
    @Test
    fun `emits running retry and terminal success with masked key and host only`() = runBlocking {
        val events = mutableListOf<TranslationLogEvent>()
        var attempts = 0
        val engine = MockEngine {
            attempts++
            if (attempts == 1) {
                respond(
                    content = """{"error":{"message":"boom"}}""",
                    status = HttpStatusCode.ServiceUnavailable,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            } else {
                respond(
                    content = """{"choices":[{"message":{"content":"{\"translations\":[{\"id\":\"1\",\"text\":\"Привет\"}]}"}}]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        }
        val manager = TranslationManagerImpl(
            client = HttpClient(engine),
            configs = listOf(
                TranslationProviderConfig(
                    provider = ProviderId.OPENAI_COMPATIBLE,
                    apiKeys = listOf("sk-1234567890wxyz"),
                    model = "demo-model",
                    baseUrl = "https://api.example.com/v1/chat/completions",
                    maxAttempts = 2,
                ),
            ),
            eventListener = { events += it },
        )
        val outcome = manager.translateBatch(
            BatchTranslationRequest(
                bookId = 1,
                chapterKey = "c1",
                units = listOf(TranslationUnit("1", "Hello")),
                source = LanguageCode.parse("en"),
                target = LanguageCode.parse("ru"),
                provider = ProviderId.OPENAI_COMPATIBLE,
                meta = TranslationRequestMeta("sess-1", TranslationOperationKind.TEST),
            ),
        )
        assertIs<Outcome.Ok<*>>(outcome)
        assertTrue(events.any { it.outcome == TranslationLogOutcome.RUNNING && !it.isFinal })
        assertTrue(events.any { it.outcome == TranslationLogOutcome.FAILED && it.httpStatus == 503 && !it.isFinal })
        val last = events.last()
        assertEquals(TranslationLogOutcome.SUCCESS, last.outcome)
        assertTrue(last.isFinal)
        assertEquals("sess-1", last.sessionId)
        assertEquals(TranslationOperationKind.TEST, last.kind)
        assertEquals("api.example.com", last.host)
        assertEquals("#1 sk-1…wxyz", last.keyLabel)
    }

    @Test
    fun `emits terminal CANCELLED on CancellationException`() = runBlocking {
        val events = mutableListOf<TranslationLogEvent>()
        val engine = MockEngine {
            throw CancellationException("user cancelled")
        }
        val manager = TranslationManagerImpl(
            client = HttpClient(engine),
            configs = listOf(
                TranslationProviderConfig(
                    provider = ProviderId.GOOGLE_FREE,
                    maxAttempts = 2,
                ),
            ),
            eventListener = { events += it },
        )
        var cancelled = false
        try {
            manager.translateBatch(
                BatchTranslationRequest(
                    bookId = 1,
                    chapterKey = "c1",
                    units = listOf(TranslationUnit("1", "Hello")),
                    source = LanguageCode.parse("en"),
                    target = LanguageCode.parse("ru"),
                    provider = ProviderId.GOOGLE_FREE,
                ),
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        val last = events.last()
        assertEquals(TranslationLogOutcome.CANCELLED, last.outcome)
        assertTrue(last.isFinal)
        assertNull(last.keyLabel)
    }

    @Test
    fun `parse exception never leaks chapter text into error or log`() = runBlocking {
        val events = mutableListOf<TranslationLogEvent>()
        val engine = MockEngine {
            respond(
                content = """{"choices":[{"message":{"content":"SECRET_CHAPTER_TEXT_DO_NOT_LEAK"}}]}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val manager = TranslationManagerImpl(
            client = HttpClient(engine),
            configs = listOf(
                TranslationProviderConfig(
                    provider = ProviderId.OPENAI_COMPATIBLE,
                    apiKeys = emptyList(),
                    model = "m",
                    baseUrl = "https://api.example.com/v1",
                    maxAttempts = 1,
                ),
            ),
            eventListener = { events += it },
        )
        val outcome = manager.translateBatch(
            BatchTranslationRequest(
                bookId = 1,
                chapterKey = "c1",
                units = listOf(TranslationUnit("1", "Hello"), TranslationUnit("2", "World")),
                source = LanguageCode.parse("en"),
                target = LanguageCode.parse("ru"),
                provider = ProviderId.OPENAI_COMPATIBLE,
            ),
        )
        val err = assertIs<Outcome.Err>(outcome).error as TranslationError
        assertFalse(err.redactedMessage.orEmpty().contains("SECRET_CHAPTER_TEXT_DO_NOT_LEAK"))
        assertTrue(events.none { it.error.orEmpty().contains("SECRET_CHAPTER_TEXT_DO_NOT_LEAK") })
    }

    @Test
    fun `nextLogRequestId uses unique process prefix to avoid cross-restart collisions`() = runBlocking {
        val first = nextLogRequestId()
        val second = nextLogRequestId()
        val pattern = Regex("^req-[0-9a-z]+-[0-9a-f]{4}-\\d+$")
        assertTrue(pattern.matches(first), "Unexpected requestId format: $first")
        assertTrue(pattern.matches(second), "Unexpected requestId format: $second")
        assertTrue(first != second, "Expected distinct IDs, got $first and $second")
    }

    @Test
    fun `cancelling during retry delay emits terminal CANCELLED event`() = runBlocking {
        val events = mutableListOf<TranslationLogEvent>()
        var attempts = 0
        val engine = MockEngine {
            attempts++
            respond(
                content = """{"error":{"message":"temporary"}}""",
                status = HttpStatusCode.ServiceUnavailable,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val manager = TranslationManagerImpl(
            client = HttpClient(engine),
            configs = listOf(
                TranslationProviderConfig(
                    provider = ProviderId.OPENAI_COMPATIBLE,
                    apiKeys = listOf("sk-1234567890wxyz"),
                    model = "m",
                    baseUrl = "https://api.example.com/v1",
                    maxAttempts = 4,
                ),
            ),
            eventListener = { events += it },
        )
        val job = launch {
            manager.translateBatch(
                BatchTranslationRequest(
                    bookId = 1,
                    chapterKey = "c1",
                    units = listOf(TranslationUnit("1", "Hello")),
                    source = LanguageCode.parse("en"),
                    target = LanguageCode.parse("ru"),
                    provider = ProviderId.OPENAI_COMPATIBLE,
                ),
            )
        }
        delay(120)
        job.cancel()
        job.join()
        assertTrue(attempts >= 1)
        val last = events.last()
        assertEquals(TranslationLogOutcome.CANCELLED, last.outcome)
        assertTrue(last.isFinal)
    }

    @Test
    fun `KtorTranslationHttpClient preserves outer TimeoutCancellationException`() = runBlocking {
        val engine = MockEngine {
            delay(5_000)
            respond(content = "ok", status = HttpStatusCode.OK)
        }
        val client = KtorTranslationHttpClient(HttpClient(engine))
        var outerTimeout = false
        try {
            withTimeout(50) {
                client.get("https://api.example.com/slow", timeoutMs = 10_000)
            }
        } catch (_: TimeoutCancellationException) {
            outerTimeout = true
        }
        assertTrue(outerTimeout)
    }

    @Test
    fun `GoogleFree detect emits DETECT terminal event`() = runBlocking {
        val events = mutableListOf<TranslationLogEvent>()
        val engine = MockEngine {
            respond(
                content = """[[["Hello","Привет",null,null,1]],null,"ru"]""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val manager = TranslationManagerImpl(
            client = HttpClient(engine),
            configs = listOf(TranslationProviderConfig(provider = ProviderId.GOOGLE_FREE)),
            eventListener = { events += it },
        )
        val outcome = manager.detectLanguage("Привет мир")
        assertIs<Outcome.Ok<LanguageCode>>(outcome)
        assertEquals("ru", outcome.value.value)
        assertTrue(events.any { it.kind == TranslationOperationKind.DETECT && it.outcome == TranslationLogOutcome.RUNNING && !it.isFinal })
        val last = events.last()
        assertEquals(TranslationOperationKind.DETECT, last.kind)
        assertEquals(TranslationLogOutcome.SUCCESS, last.outcome)
        assertTrue(last.isFinal)
    }
}
