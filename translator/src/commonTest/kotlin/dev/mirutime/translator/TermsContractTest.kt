package dev.mirutime.translator

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val JsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

/**
 * LLM term extraction rides on the translation request: `terms` is optional,
 * malformed or missing `terms` never costs the chapter, and every group's terms
 * reach the caller.
 */
class TermsContractTest {

    @Test
    fun geminiReturnsTermsAlongsideTranslations() = networkTest {
        val manager = manager(ProviderId.GEMINI) { request ->
            val units = Json.parseToJsonElement(geminiInput(request)).jsonArray
            val inner = responseJson(units, terms = """[{"s":"Azure Dragon","t":"Лазурный Дракон","c":"char"}]""")
            geminiBody(inner)
        }

        val result = manager.translateBatch(request(ProviderId.GEMINI, "Azure Dragon rises.")).requireOk()

        assertEquals("T:Azure Dragon rises.", result.translations["1"])
        assertEquals(
            """[{"s":"Azure Dragon","t":"Лазурный Дракон","c":"char"}]""",
            result.termsJson,
        )
    }

    @Test
    fun openAiReturnsTermsAlongsideTranslations() = networkTest {
        val manager = manager(ProviderId.OPENAI) { request ->
            val units = Json.parseToJsonElement(openAiInput(request)).jsonArray
            """{"output_text":${JsonPrimitive(
                responseJson(units, terms = """[{"s":"Star Lotus","t":"Звёздный Лотос"}]"""),
            )}}"""
        }

        val result = manager.translateBatch(request(ProviderId.OPENAI, "Star Lotus blooms.")).requireOk()

        assertEquals("T:Star Lotus blooms.", result.translations["1"])
        assertTrue(result.termsJson!!.contains("Star Lotus"))
    }

    @Test
    fun malformedTermsKeepTranslationsAndYieldNoTerms() = networkTest {
        val manager = manager(ProviderId.OPENAI) { request ->
            val units = Json.parseToJsonElement(openAiInput(request)).jsonArray
            // `terms` is an object instead of an array: unusable, never fatal.
            val inner = buildJsonObject {
                put("translations", translations(units))
                put("terms", """{"s":"x","t":"y"}""")
            }.toString()
            """{"output_text":${JsonPrimitive(inner)}}"""
        }

        val result = manager.translateBatch(request(ProviderId.OPENAI, "Hello")).requireOk()

        assertEquals("T:Hello", result.translations["1"])
        assertNull(result.termsJson)
    }

    @Test
    fun anEmptyTermsArraySurvivesEveryLlmProvider() = networkTest {
        for (provider in listOf(
            ProviderId.GEMINI,
            ProviderId.OPENAI,
            ProviderId.OPENAI_COMPATIBLE,
            ProviderId.ANTHROPIC,
        )) {
            val manager = manager(provider) { request ->
                when (provider) {
                    ProviderId.GEMINI -> {
                        val units = Json.parseToJsonElement(geminiInput(request)).jsonArray
                        geminiBody(responseJson(units, "[]"))
                    }
                    ProviderId.OPENAI -> {
                        val units = Json.parseToJsonElement(openAiInput(request)).jsonArray
                        """{"output_text":${JsonPrimitive(responseJson(units, "[]"))}}"""
                    }
                    ProviderId.OPENAI_COMPATIBLE -> {
                        val units = Json.parseToJsonElement(
                            chatInput(request, systemFirst = true),
                        ).jsonArray
                        compatibleBody(responseJson(units, "[]"))
                    }
                    else -> {
                        val units = Json.parseToJsonElement(
                            chatInput(request, systemFirst = false),
                        ).jsonArray
                        anthropicBody(responseJson(units, "[]"))
                    }
                }
            }

            val result = manager.translateBatch(request(provider, "Hello")).requireOk()

            assertEquals("T:Hello", result.translations["1"], "translations lost for $provider")
            assertEquals(
                "[]",
                result.termsJson,
                "an empty terms array must stay distinguishable from missing terms ($provider)",
            )
        }
    }

    @Test
    fun legacyTopLevelArrayStillTranslatesWithoutTerms() = networkTest {
        val manager = manager(ProviderId.GEMINI) { request ->
            val units = Json.parseToJsonElement(geminiInput(request)).jsonArray
            geminiBody(translations(units).toString())
        }

        val result = manager.translateBatch(request(ProviderId.GEMINI, "Hello")).requireOk()

        assertEquals("T:Hello", result.translations["1"])
        assertNull(result.termsJson)
    }

    @Test
    fun termsFromEveryRequestGroupAreAggregated() = networkTest {
        val manager = manager(ProviderId.GEMINI, maxCharsPerRequest = 60) { request ->
            val units = Json.parseToJsonElement(geminiInput(request)).jsonArray
            val id = units.single().jsonObject.getValue("id").jsonPrimitive.content
            val terms = """[{"s":"term-$id","t":"перевод-$id","c":"item"}]"""
            geminiBody(responseJson(units, terms))
        }

        val result = manager.translateBatch(
            request(ProviderId.GEMINI, "Alpha walks.", "Beta runs.", "Gamma jumps."),
        ).requireOk()

        assertEquals(3, result.translations.size)
        val terms = Json.parseToJsonElement(result.termsJson!!).jsonArray
        assertEquals(3, terms.size)
        assertEquals(
            listOf("term-1", "term-2", "term-3"),
            terms.map {
                it.jsonObject.getValue("s").jsonPrimitive.content
            },
        )
    }

    /**
     * OpenAI rejects a strict schema that lists a property it does not require,
     * so the terms array must be optional only where the provider tolerates it
     * (Gemini). Its `c`/`g` fields travel as required-but-nullable.
     */
    @Test
    fun strictSchemasRequireEveryFieldWhenTermsAreAskedFor() = networkTest {
        val schemas = mutableMapOf<ProviderId, JsonObject>()
        for (provider in listOf(
            ProviderId.GEMINI,
            ProviderId.OPENAI,
            ProviderId.OPENAI_COMPATIBLE,
            ProviderId.ANTHROPIC,
        )) {
            val manager = manager(provider, useJsonSchema = true) { request ->
                val body = Json.parseToJsonElement(
                    request.body.toByteArray().decodeToString(),
                ).jsonObject
                schemas[provider] = when (provider) {
                    ProviderId.GEMINI -> body.getValue("generationConfig")
                        .jsonObject.getValue("responseSchema").jsonObject
                    ProviderId.OPENAI -> body.getValue("text").jsonObject
                        .getValue("format").jsonObject.getValue("schema").jsonObject
                    ProviderId.OPENAI_COMPATIBLE -> body.getValue("response_format").jsonObject
                        .getValue("json_schema").jsonObject.getValue("schema").jsonObject
                    else -> body.getValue("output_config").jsonObject
                        .getValue("format").jsonObject.getValue("schema").jsonObject
                }
                if (provider == ProviderId.GEMINI) {
                    geminiBody("""{"translations":[{"id":"1","text":"Hola"}]}""")
                } else if (provider == ProviderId.OPENAI_COMPATIBLE) {
                    """{"choices":[{"message":{"content":${JsonPrimitive(
                        """{"translations":[{"id":"1","text":"Hola"}]}""",
                    )}}}]}"""
                } else if (provider == ProviderId.ANTHROPIC) {
                    """{"content":[{"type":"text","text":${JsonPrimitive(
                        """{"translations":[{"id":"1","text":"Hola"}]}""",
                    )}}]}"""
                } else {
                    """{"output_text":${JsonPrimitive("""{"translations":[{"id":"1","text":"Hola"}]}""")}}"""
                }
            }
            manager.translateBatch(
                request(provider, "Hello").copy(
                    prompt = PromptSpec(text = "", extractTerms = true),
                ),
            ).requireOk()
        }

        assertEquals(4, schemas.size)
        for ((provider, schema) in schemas) {
            val terms = schema.getValue("properties").jsonObject["terms"]
            assertTrue(terms is JsonObject, "missing terms property for $provider")
            assertEquals(
                "array",
                terms.getValue("type").jsonPrimitive.content.lowercase(),
                "terms must be an array for $provider",
            )
            val required = schema.getValue("required").jsonArray.map { it.jsonPrimitive.content }
            val termsItems = terms.getValue("items").jsonObject
            val termProperties = termsItems.getValue("properties").jsonObject
            val itemRequired = termsItems.getValue("required").jsonArray.map { it.jsonPrimitive.content }
            assertEquals(
                setOf("s", "t", "c", "g", "v"),
                termProperties.keys,
                "term fields for $provider",
            )
            if (provider == ProviderId.GEMINI) {
                assertEquals(listOf("translations"), required, "terms stay optional for $provider")
                assertEquals(
                    listOf("s", "t", "c", "v"),
                    itemRequired,
                    "Gemini drops an optional field, so only `g` stays optional",
                )
            } else {
                assertEquals(
                    listOf("translations", "terms"),
                    required,
                    "a strict schema must require every property ($provider)",
                )
                assertEquals(
                    listOf("s", "t", "c", "g", "v"),
                    itemRequired,
                    "a strict schema must require every term field ($provider)",
                )
                for (nullable in listOf("c", "g")) {
                    assertEquals(
                        listOf("string", "null"),
                        termProperties.getValue(nullable).jsonObject
                            .getValue("type").jsonArray.map { it.jsonPrimitive.content },
                        "$nullable must be nullable for $provider",
                    )
                }
            }
            assertEquals(
                "array",
                termProperties.getValue("v").jsonObject.getValue("type").jsonPrimitive.content
                    .lowercase(),
                "observed surfaces travel as an array of strings ($provider)",
            )
            for ((name, property) in termProperties) {
                assertTrue(
                    property.jsonObject["description"]?.jsonPrimitive?.contentOrNull
                        ?.isNotBlank() == true,
                    "missing description for terms.$name of $provider",
                )
            }
        }
    }

    @Test
    fun theStrictSchemaDropsTermsWhenTheyAreNotAskedFor() = networkTest {
        var captured: JsonObject? = null
        val manager = manager(ProviderId.OPENAI) { request ->
            captured = Json.parseToJsonElement(request.body.toByteArray().decodeToString())
                .jsonObject.getValue("text").jsonObject
                .getValue("format").jsonObject.getValue("schema").jsonObject
            """{"output_text":${JsonPrimitive("""{"translations":[{"id":"1","text":"Hola"}]}""")}}"""
        }

        manager.translateBatch(request(ProviderId.OPENAI, "Hello")).requireOk()

        val schema = captured ?: error("no request captured")
        assertEquals(
            listOf("translations"),
            schema.getValue("required").jsonArray.map { it.jsonPrimitive.content },
        )
        assertNull(
            schema.getValue("properties").jsonObject["terms"],
            "a request without extraction must not offer the terms field",
        )
    }

    private fun networkTest(block: suspend CoroutineScope.() -> Unit) = runTest {
        withContext(Dispatchers.Default) { block() }
    }

    private fun manager(
        provider: ProviderId,
        maxCharsPerRequest: Int? = null,
        useJsonSchema: Boolean = false,
        body: suspend (io.ktor.client.request.HttpRequestData) -> String,
    ): TranslationManagerImpl = TranslationManagerImpl(
        client = HttpClient(
            MockEngine { request ->
                respond(content = body(request), status = HttpStatusCode.OK, headers = JsonHeaders)
            },
        ),
        configs = listOf(
            TranslationProviderConfig(
                provider = provider,
                apiKeys = listOf("test-key"),
                baseUrl = "https://test/$provider",
                maxAttempts = 1,
                maxCharsPerRequest = maxCharsPerRequest,
                useJsonSchema = useJsonSchema,
                model = if (provider == ProviderId.OPENAI_COMPATIBLE) "test-model" else null,
            ),
        ),
    )

    private fun request(provider: ProviderId, vararg texts: String): BatchTranslationRequest =
        BatchTranslationRequest(
            bookId = 1,
            chapterKey = "chapter-1",
            units = texts.mapIndexed { index, text -> TranslationUnit("${index + 1}", text) },
            source = LanguageCode.parse("en"),
            target = LanguageCode.parse("ru"),
            provider = provider,
        )

    private fun translations(units: JsonArray): JsonArray = buildJsonArrayOfObjects(units)

    private fun buildJsonArrayOfObjects(units: JsonArray): JsonArray {
        val items = units.map { unit ->
            val obj = unit.jsonObject
            buildJsonObject {
                put("id", obj.getValue("id").jsonPrimitive.content)
                put("text", "T:" + obj.getValue("text").jsonPrimitive.content)
            }
        }
        return JsonArray(items)
    }

    private fun responseJson(units: JsonArray, terms: String): String = buildJsonObject {
        put("translations", translations(units))
        put("terms", Json.parseToJsonElement(terms))
    }.toString()

    private fun geminiBody(inner: String): String =
        """{"candidates":[{"content":{"parts":[{"text":${JsonPrimitive(inner)}}]},"finishReason":"STOP"}]}"""

    private suspend fun geminiInput(request: io.ktor.client.request.HttpRequestData): String {
        val root = Json.parseToJsonElement(
            request.body.toByteArray().decodeToString(),
        ).jsonObject
        return root.getValue("contents").jsonArray.single()
            .jsonObject.getValue("parts").jsonArray.single()
            .jsonObject.getValue("text").jsonPrimitive.content
    }

    private suspend fun openAiInput(request: io.ktor.client.request.HttpRequestData): String {
        val root = Json.parseToJsonElement(
            request.body.toByteArray().decodeToString(),
        ).jsonObject
        return root.getValue("input").jsonPrimitive.content
    }

    /** User text of an OpenAI-compatible (system first) or Anthropic request. */
    private suspend fun chatInput(
        request: io.ktor.client.request.HttpRequestData,
        systemFirst: Boolean,
    ): String {
        val root = Json.parseToJsonElement(
            request.body.toByteArray().decodeToString(),
        ).jsonObject
        val messages = root.getValue("messages").jsonArray
        val index = if (systemFirst) 1 else 0
        return messages[index].jsonObject.getValue("content").jsonPrimitive.content
    }

    private fun compatibleBody(inner: String): String =
        """{"choices":[{"message":{"content":${JsonPrimitive(inner)}}}]}"""

    private fun anthropicBody(inner: String): String =
        """{"content":[{"type":"text","text":${JsonPrimitive(inner)}}]}"""

    private fun <T> dev.mirutime.core.api.Outcome<T>.requireOk(): T = when (this) {
        is dev.mirutime.core.api.Outcome.Ok -> value
        is dev.mirutime.core.api.Outcome.Err -> error("expected Ok, got $error")
    }
}
