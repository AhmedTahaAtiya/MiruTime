package dev.mirutime.translator

import dev.mirutime.core.api.Outcome
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ReasoningEffortTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun openAiSendsReasoningEffortBumpsDefaultMaxOutputAndHandlesNullIncompleteDetails() = networkTest {
        val capturedBodies = mutableListOf<JsonObject>()
        val engine = MockEngine { request ->
            capturedBodies += jsonBody(request)
            respond(
                content = """
                    {
                      "incomplete_details": null,
                      "output": [
                        {"type": "reasoning", "summary": [{"type": "summary_text", "text": "thinking"}]},
                        {"type": "message", "content": [{"type": "output_text", "text": "{\"translations\":[{\"id\":\"1\",\"text\":\"Hola\"}]}"}]}
                      ]
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = jsonHeaders,
            )
        }

        manager(engine, config(ProviderId.OPENAI, baseUrl = "https://openai.test"))
            .translateBatch(request(ProviderId.OPENAI, "Hello")).requireOk()
        assertFalse(capturedBodies.last().containsKey("reasoning"))
        assertEquals("16384", capturedBodies.last().getValue("max_output_tokens").jsonPrimitive.content)

        val highResult = manager(
            engine,
            config(ProviderId.OPENAI, baseUrl = "https://openai.test", reasoningEffort = " HIGH "),
        ).translateBatch(request(ProviderId.OPENAI, "Hello")).requireOk()
        assertEquals("high", capturedBodies.last().getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
        assertEquals("32768", capturedBodies.last().getValue("max_output_tokens").jsonPrimitive.content)
        assertEquals("Hola", highResult.translations["1"])

        manager(
            engine,
            config(ProviderId.OPENAI, baseUrl = "https://openai.test", reasoningEffort = "xhigh"),
        ).translateBatch(request(ProviderId.OPENAI, "Hello")).requireOk()
        assertEquals("32768", capturedBodies.last().getValue("max_output_tokens").jsonPrimitive.content)

        manager(
            engine,
            config(ProviderId.OPENAI, baseUrl = "https://openai.test", reasoningEffort = "medium"),
        ).translateBatch(request(ProviderId.OPENAI, "Hello")).requireOk()
        assertEquals("16384", capturedBodies.last().getValue("max_output_tokens").jsonPrimitive.content)
    }

    @Test
    fun openAiCompatibleReasoningBumpsDefaultMaxTokensAndStripsLeadingThinkBlocks() = networkTest {
        val capturedBodies = mutableListOf<JsonObject>()
        var payload = "<think>first</think>\n<THINK attr=\"1\">second\nline</THINK>\n" +
            """{"translations":[{"id":"1","text":"Say <think>loud</think>"}]}"""
        val engine = MockEngine { request ->
            capturedBodies += jsonBody(request)
            respond(
                content = chatResponse(payload),
                status = HttpStatusCode.OK,
                headers = jsonHeaders,
            )
        }

        manager(engine, config(ProviderId.OPENAI_COMPATIBLE, baseUrl = "https://llm.test", model = "local-model"))
            .translateBatch(request(ProviderId.OPENAI_COMPATIBLE, "Hello")).requireOk()
        assertFalse(capturedBodies.last().containsKey("reasoning_effort"))
        assertEquals("4096", capturedBodies.last().getValue("max_tokens").jsonPrimitive.content)

        manager(
            engine,
            config(ProviderId.OPENAI_COMPATIBLE, baseUrl = "https://llm.test", model = "local-model", reasoningEffort = "off"),
        ).translateBatch(request(ProviderId.OPENAI_COMPATIBLE, "Hello")).requireOk()
        assertEquals("off", capturedBodies.last().getValue("reasoning_effort").jsonPrimitive.content)
        assertEquals("4096", capturedBodies.last().getValue("max_tokens").jsonPrimitive.content)

        val result = manager(
            engine,
            config(ProviderId.OPENAI_COMPATIBLE, baseUrl = "https://llm.test", model = "local-model", reasoningEffort = " medium "),
        ).translateBatch(request(ProviderId.OPENAI_COMPATIBLE, "Hello")).requireOk()
        assertEquals("medium", capturedBodies.last().getValue("reasoning_effort").jsonPrimitive.content)
        assertEquals("16384", capturedBodies.last().getValue("max_tokens").jsonPrimitive.content)
        assertEquals("Say <think>loud</think>", result.translations["1"])

        // Think-only output must fail as InvalidResponse rather than returning empty text.
        payload = "<think>only thought</think>"
        val emptyErr = manager(
            engine,
            config(ProviderId.OPENAI_COMPATIBLE, baseUrl = "https://llm.test", model = "local-model", reasoningEffort = "low"),
        ).translateBatch(request(ProviderId.OPENAI_COMPATIBLE, "Hello")).requireErr()
        assertIs<TranslationError.InvalidResponse>(emptyErr)
    }

    @Test
    fun geminiRoutesThinkingByModelFamilyFiltersThoughtPartsAndGuardsNumericBounds() = networkTest {
        val captured = mutableListOf<JsonObject>()
        val engine = MockEngine { request ->
            captured += jsonBody(request)
            respond(
                content = """
                    {
                      "promptFeedback": null,
                      "candidates": [{
                        "content": {
                          "parts": [
                            {"text": "hidden thought", "thought": true},
                            {"text": "{\"translations\":[{\"id\":\"1\",\"text\":\"Hola\"}]}"}
                          ]
                        }
                      }]
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = jsonHeaders,
            )
        }

        // Unset omits thinkingConfig and still filters thought parts.
        val unsetRes = manager(
            engine,
            config(ProviderId.GEMINI, baseUrl = "https://gemini.test", model = "gemini-3.5-flash-lite"),
        ).translateBatch(request(ProviderId.GEMINI, "Hello")).requireOk()
        assertEquals("Hola", unsetRes.translations["1"])
        assertFalse(captured.last().getValue("generationConfig").jsonObject.containsKey("thinkingConfig"))
        assertTrue(captured.last().getValue("generationConfig").jsonObject.containsKey("temperature"))

        // Gemini 3+ (with models/ prefix) uses thinkingLevel and omits temperature/topP.
        manager(
            engine,
            config(ProviderId.GEMINI, baseUrl = "https://gemini.test", model = "models/gemini-3.5-flash-lite", reasoningEffort = "off"),
        ).translateBatch(request(ProviderId.GEMINI, "Hello")).requireOk()
        val g3Config = captured.last().getValue("generationConfig").jsonObject
        assertEquals("MINIMAL", g3Config.getValue("thinkingConfig").jsonObject.getValue("thinkingLevel").jsonPrimitive.content)
        assertFalse(g3Config.containsKey("temperature"))
        assertFalse(g3Config.containsKey("topP"))

        // Negative numeric string on Gemini 3+ must NOT silently map to MINIMAL.
        manager(
            engine,
            config(ProviderId.GEMINI, baseUrl = "https://gemini.test", model = "gemini-3.5-flash-lite", reasoningEffort = "-5"),
        ).translateBatch(request(ProviderId.GEMINI, "Hello")).requireOk()
        assertFalse(captured.last().getValue("generationConfig").jsonObject.containsKey("thinkingConfig"))

        // Single-digit Gemini 4 and two-digit Gemini 10 both route to thinkingLevel.
        for (model in listOf("gemini-4-flash", "gemini-10-flash")) {
            manager(
                engine,
                config(ProviderId.GEMINI, baseUrl = "https://gemini.test", model = model, reasoningEffort = "low"),
            ).translateBatch(request(ProviderId.GEMINI, "Hello")).requireOk()
            assertEquals(
                "LOW",
                captured.last().getValue("generationConfig").jsonObject
                    .getValue("thinkingConfig").jsonObject.getValue("thinkingLevel").jsonPrimitive.content,
            )
        }

        // Gemini 2.5 Flash-Lite uses thinkingBudget (minimal -> 512, off -> 0, high capped < maxOutputTokens).
        manager(
            engine,
            config(ProviderId.GEMINI, baseUrl = "https://gemini.test", model = "gemini-2.5-flash-lite", reasoningEffort = "minimal"),
        ).translateBatch(request(ProviderId.GEMINI, "Hello")).requireOk()
        val g25Min = captured.last().getValue("generationConfig").jsonObject
        assertEquals("512", g25Min.getValue("thinkingConfig").jsonObject.getValue("thinkingBudget").jsonPrimitive.content)
        assertTrue(g25Min.containsKey("temperature"))

        manager(
            engine,
            config(ProviderId.GEMINI, baseUrl = "https://gemini.test", model = "gemini-2.5-flash-lite", reasoningEffort = "off"),
        ).translateBatch(request(ProviderId.GEMINI, "Hello")).requireOk()
        assertEquals(
            "0",
            captured.last().getValue("generationConfig").jsonObject
                .getValue("thinkingConfig").jsonObject.getValue("thinkingBudget").jsonPrimitive.content,
        )

        manager(
            engine,
            config(
                ProviderId.GEMINI,
                baseUrl = "https://gemini.test",
                model = "gemini-2.5-flash-lite",
                maxOutputTokens = 2_000,
                reasoningEffort = "high",
            ),
        ).translateBatch(request(ProviderId.GEMINI, "Hello")).requireOk()
        assertEquals(
            "1488",
            captured.last().getValue("generationConfig").jsonObject
                .getValue("thinkingConfig").jsonObject.getValue("thinkingBudget").jsonPrimitive.content,
        )

        // When maxOutputTokens <= 512, positive Gemini 2.5 budget is omitted safely.
        manager(
            engine,
            config(
                ProviderId.GEMINI,
                baseUrl = "https://gemini.test",
                model = "gemini-2.5-flash-lite",
                maxOutputTokens = 512,
                reasoningEffort = "low",
            ),
        ).translateBatch(request(ProviderId.GEMINI, "Hello")).requireOk()
        assertFalse(captured.last().getValue("generationConfig").jsonObject.containsKey("thinkingConfig"))

        // Non-thinking families omit thinkingConfig.
        for (nonThinking in listOf("gemma-4-31b-it", "gemini-2.0-flash")) {
            manager(
                engine,
                config(ProviderId.GEMINI, baseUrl = "https://gemini.test", model = nonThinking, reasoningEffort = "low"),
            ).translateBatch(request(ProviderId.GEMINI, "Hello")).requireOk()
            assertFalse(captured.last().getValue("generationConfig").jsonObject.containsKey("thinkingConfig"))
        }
    }

    @Test
    fun anthropicSupportsOffAdaptiveAndLegacyBudgetAndMapsSchemaFailure() = networkTest {
        val captured = mutableListOf<JsonObject>()
        val engine = MockEngine { request ->
            captured += jsonBody(request)
            respond(
                content = """
                    {
                      "content": [
                        {"type": "thinking", "thinking": "internal"},
                        {"type": "text", "text": "{\"translations\":[{\"id\":\"1\",\"text\":\"Hola\"}]}"}
                      ],
                      "stop_reason": "end_turn"
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = jsonHeaders,
            )
        }

        // Default omits thinking and output_config.effort.
        manager(engine, config(ProviderId.ANTHROPIC, baseUrl = "https://anthropic.test"))
            .translateBatch(request(ProviderId.ANTHROPIC, "Hello")).requireOk()
        assertFalse(captured.last().containsKey("thinking"))
        assertFalse(captured.last().getValue("output_config").jsonObject.containsKey("effort"))

        // Off disables thinking without setting effort.
        manager(engine, config(ProviderId.ANTHROPIC, baseUrl = "https://anthropic.test", reasoningEffort = "off"))
            .translateBatch(request(ProviderId.ANTHROPIC, "Hello")).requireOk()
        assertEquals("disabled", captured.last().getValue("thinking").jsonObject.getValue("type").jsonPrimitive.content)
        assertFalse(captured.last().getValue("output_config").jsonObject.containsKey("effort"))

        // Modern Claude (4.6+, 4.10, 5.x) uses adaptive thinking + output_config.effort preserving format.
        for (modernModel in listOf("claude-sonnet-5-5", "claude-sonnet-4-6", "claude-sonnet-4-10")) {
            val res = manager(
                engine,
                config(ProviderId.ANTHROPIC, baseUrl = "https://anthropic.test", model = modernModel, reasoningEffort = "medium"),
            ).translateBatch(request(ProviderId.ANTHROPIC, "Hello")).requireOk()
            assertEquals("Hola", res.translations["1"])
            assertEquals("adaptive", captured.last().getValue("thinking").jsonObject.getValue("type").jsonPrimitive.content)
            val outputConfig = captured.last().getValue("output_config").jsonObject
            assertEquals("medium", outputConfig.getValue("effort").jsonPrimitive.content)
            assertEquals("json_schema", outputConfig.getValue("format").jsonObject.getValue("type").jsonPrimitive.content)
        }

        // Legacy Claude (3.7, 4.5, 4.0 dated) uses enabled + clamped budget_tokens without effort.
        for (legacyModel in listOf("claude-sonnet-4-5", "claude-3-7-sonnet-20250219")) {
            manager(
                engine,
                config(
                    ProviderId.ANTHROPIC,
                    baseUrl = "https://anthropic.test",
                    model = legacyModel,
                    maxOutputTokens = 2_000,
                    reasoningEffort = "medium",
                ),
            ).translateBatch(request(ProviderId.ANTHROPIC, "Hello")).requireOk()
            val legacyThinking = captured.last().getValue("thinking").jsonObject
            assertEquals("enabled", legacyThinking.getValue("type").jsonPrimitive.content)
            assertEquals("1024", legacyThinking.getValue("budget_tokens").jsonPrimitive.content)
            assertFalse(captured.last().getValue("output_config").jsonObject.containsKey("effort"))
        }

        // maxTokens <= 1024 on legacy Claude omits thinking safely.
        manager(
            engine,
            config(
                ProviderId.ANTHROPIC,
                baseUrl = "https://anthropic.test",
                model = "claude-sonnet-4-20250514",
                maxOutputTokens = 1_024,
                reasoningEffort = "low",
            ),
        ).translateBatch(request(ProviderId.ANTHROPIC, "Hello")).requireOk()
        assertFalse(captured.last().containsKey("thinking"))

        // schema_enforcement_failed maps to InvalidResponse.
        val schemaFailedError = manager(
            MockEngine {
                respond(
                    content = """{"content":[],"stop_reason":"schema_enforcement_failed"}""",
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders,
                )
            },
            config(ProviderId.ANTHROPIC, baseUrl = "https://anthropic.test"),
        ).translateBatch(request(ProviderId.ANTHROPIC, "Hello")).requireErr()
        assertIs<TranslationError.InvalidResponse>(schemaFailedError)
    }

    private fun networkTest(block: suspend CoroutineScope.() -> Unit) = runTest {
        withContext(Dispatchers.Default) { block() }
    }

    private fun manager(engine: MockEngine, cfg: TranslationProviderConfig): TranslationManager =
        TranslationManagerImpl(client = HttpClient(engine), configs = listOf(cfg))

    private fun config(
        provider: ProviderId,
        baseUrl: String? = null,
        model: String? = null,
        maxOutputTokens: Int? = null,
        reasoningEffort: String? = null,
    ): TranslationProviderConfig = TranslationProviderConfig(
        provider = provider,
        apiKeys = listOf("test-key"),
        model = model,
        baseUrl = baseUrl,
        maxOutputTokens = maxOutputTokens,
        maxAttempts = 1,
        reasoningEffort = reasoningEffort,
        chunkConcurrency = 1,
    )

    private fun request(provider: ProviderId, text: String): BatchTranslationRequest =
        BatchTranslationRequest(
            bookId = 1L,
            chapterKey = "ch1",
            units = listOf(TranslationUnit("1", text)),
            source = LanguageCode.parse("en"),
            target = LanguageCode.parse("es"),
            provider = provider,
        )

    private fun chatResponse(content: String): String = buildJsonObject {
        put(
            "choices",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("message", buildJsonObject { put("content", content) })
                        put("finish_reason", "stop")
                    },
                )
            },
        )
    }.toString()

    private suspend fun jsonBody(request: HttpRequestData): JsonObject =
        Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject

    private fun <T> Outcome<T>.requireOk(): T = when (this) {
        is Outcome.Ok -> value
        is Outcome.Err -> error("expected Ok, got $error")
    }

    private fun <T> Outcome<T>.requireErr(): TranslationError = when (this) {
        is Outcome.Ok -> error("expected Err, got $value")
        is Outcome.Err -> error as TranslationError
    }
}
