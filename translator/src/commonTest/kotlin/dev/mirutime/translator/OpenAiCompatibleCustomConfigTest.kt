package dev.mirutime.translator

import dev.mirutime.core.api.Outcome
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenAiCompatibleCustomConfigTest {
    @Test
    fun `validateExtraBodyJson rejects protected keys and non-objects`() {
        assertTrue(validateExtraBodyJson("").isSuccess)
        assertTrue(validateExtraBodyJson("""{"safety_identifier":"u1"}""").isSuccess)
        assertTrue(validateExtraBodyJson("[]").isFailure)
        assertTrue(validateExtraBodyJson("""{"model":"x"}""").isFailure)
        assertTrue(validateExtraBodyJson("""{"Messages":[]}""").isFailure)
        assertTrue(validateExtraBodyJson("""{"stream":true}""").isFailure)
        assertTrue(validateExtraBodyJson("{bad").isFailure)
    }

    @Test
    fun `validateCustomHeaders rejects forbidden headers duplicates and non-ascii`() {
        assertTrue(validateCustomHeaders("HTTP-Referer: https://example.com\nX-Title: Miru").isSuccess)
        assertTrue(validateCustomHeaders("Content-Length: 10").isFailure)
        assertTrue(validateCustomHeaders("Content-Type: text/plain").isFailure)
        assertTrue(validateCustomHeaders("Accept-Encoding: gzip").isFailure)
        assertTrue(validateCustomHeaders("Connection: close").isFailure)
        assertTrue(validateCustomHeaders("Authorization: a\nauthorization: b").isFailure)
        assertTrue(validateCustomHeaders("X-Test: привет").isFailure)
    }

    @Test
    fun `keyless openAiCompatible omits Authorization and fails fast on 401`() = runBlocking {
        var calls = 0
        var seenAuth: String? = "unset"
        val engine = MockEngine { request ->
            calls++
            seenAuth = request.headers[HttpHeaders.Authorization]
            respond(
                content = """{"error":{"message":"Unauthorized"}}""",
                status = HttpStatusCode.Unauthorized,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val manager = TranslationManagerImpl(
            client = HttpClient(engine),
            configs = listOf(
                TranslationProviderConfig(
                    provider = ProviderId.OPENAI_COMPATIBLE,
                    apiKeys = emptyList(),
                    model = "local-model",
                    baseUrl = "http://127.0.0.1:11434/v1",
                    maxAttempts = 6,
                ),
            ),
        )
        val outcome = manager.translateBatch(
            BatchTranslationRequest(
                bookId = 1,
                chapterKey = "ch",
                units = listOf(TranslationUnit("1", "Hello")),
                source = LanguageCode.parse("en"),
                target = LanguageCode.parse("ru"),
                provider = ProviderId.OPENAI_COMPATIBLE,
            ),
        )
        assertEquals(1, calls)
        assertNull(seenAuth)
        val err = assertIs<Outcome.Err>(outcome).error
        val auth = assertIs<TranslationError.Auth>(err)
        assertEquals(401, auth.httpStatus)
    }

    @Test
    fun `extraBody merges safety_identifier max_completion_tokens omits max_tokens and format off`() = runBlocking {
        var sentBody = ""
        var sentAuth: String? = null
        val engine = MockEngine { request ->
            sentAuth = request.headers[HttpHeaders.Authorization]
            sentBody = request.body.toByteArray().decodeToString()
            respond(
                content = """{"choices":[{"message":{"content":"{\"translations\":[{\"id\":\"1\",\"text\":\"Привет\"}]}"}}]}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val manager = TranslationManagerImpl(
            client = HttpClient(engine),
            configs = listOf(
                TranslationProviderConfig(
                    provider = ProviderId.OPENAI_COMPATIBLE,
                    apiKeys = listOf("default-key"),
                    model = "custom",
                    baseUrl = "https://api.example.com/v1",
                    responseFormat = OpenAiResponseFormat.OFF,
                    extraBodyJson = """{"safety_identifier":"u1","max_completion_tokens":2048}""",
                    customHeadersRaw = "authorization: CustomToken abc\nX-App: Miru",
                ),
            ),
        )
        val outcome = manager.translateBatch(
            BatchTranslationRequest(
                bookId = 1,
                chapterKey = "ch",
                units = listOf(TranslationUnit("1", "Hello")),
                source = LanguageCode.parse("en"),
                target = LanguageCode.parse("ru"),
                provider = ProviderId.OPENAI_COMPATIBLE,
            ),
        )
        assertIs<Outcome.Ok<*>>(outcome)
        assertEquals("CustomToken abc", sentAuth)
        val json = Json.parseToJsonElement(sentBody).jsonObject
        assertEquals("u1", json["safety_identifier"]?.jsonPrimitive?.content)
        assertEquals("2048", json["max_completion_tokens"]?.jsonPrimitive?.content)
        assertFalse(json.containsKey("max_tokens"))
        assertFalse(json.containsKey("response_format"))
    }

    @Test
    fun `toString hides extraBodyJson and customHeadersRaw contents`() {
        val cfg = TranslationProviderConfig(
            provider = ProviderId.OPENAI_COMPATIBLE,
            apiKeys = listOf("sk-super-secret-key"),
            extraBodyJson = """{"secret_field":"MY_BODY_SECRET"}""",
            customHeadersRaw = "X-Key: MY_HEADER_SECRET",
        )
        val text = cfg.toString()
        assertFalse(text.contains("sk-super-secret-key"))
        assertFalse(text.contains("MY_BODY_SECRET"))
        assertFalse(text.contains("MY_HEADER_SECRET"))
        assertTrue(text.contains("***"))
    }

    @Test
    fun `responsePath dollar routes to root extractor instead of choices parser`() = runBlocking {
        val engine = MockEngine {
            respond(
                content = """{"translations":[{"id":"1","text":"Корень"}]}""",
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
                    model = "local",
                    baseUrl = "http://127.0.0.1:8080/v1",
                    responsePath = "$",
                ),
            ),
        )
        val outcome = manager.translateBatch(
            BatchTranslationRequest(
                bookId = 1,
                chapterKey = "ch",
                units = listOf(TranslationUnit("1", "Root")),
                source = LanguageCode.parse("en"),
                target = LanguageCode.parse("ru"),
                provider = ProviderId.OPENAI_COMPATIBLE,
            ),
        )
        val ok = assertIs<Outcome.Ok<BatchTranslationResult>>(outcome)
        assertEquals("Корень", ok.value.translations["1"])
    }

    @Test
    fun `validation returns typed OpenAiCompatibleValidationException codes`() {
        val badBody = validateExtraBodyJson("{bad").exceptionOrNull()
        assertIs<OpenAiCompatibleValidationException>(badBody)
        assertEquals(OpenAiCompatibleValidationError.EXTRA_BODY_INVALID_JSON, badBody.code)

        val protectedBody = validateExtraBodyJson("""{"model":"x"}""").exceptionOrNull()
        assertIs<OpenAiCompatibleValidationException>(protectedBody)
        assertEquals(OpenAiCompatibleValidationError.EXTRA_BODY_PROTECTED_FIELD, protectedBody.code)
        assertEquals("model", protectedBody.arg)

        val badHeader = validateCustomHeaders("Content-Type: text/plain").exceptionOrNull()
        assertIs<OpenAiCompatibleValidationException>(badHeader)
        assertEquals(OpenAiCompatibleValidationError.HEADER_FORBIDDEN, badHeader.code)

        val badPath = validateResponsePath("items[abc]").exceptionOrNull()
        assertIs<OpenAiCompatibleValidationException>(badPath)
        assertEquals(OpenAiCompatibleValidationError.PATH_INVALID_INDEX, badPath.code)
        assertEquals("abc", badPath.arg)
    }
}
