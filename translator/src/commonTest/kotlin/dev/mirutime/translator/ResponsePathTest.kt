package dev.mirutime.translator

import dev.mirutime.translator.internal.extractResponsePath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class ResponsePathTest {
    private val oneUnit = listOf(TranslationUnit("1", "Hello"))
    private val twoUnits = listOf(TranslationUnit("1", "Hello"), TranslationUnit("2", "World"))

    @Test
    fun `extracts standard path and wildcard single-unit json payload`() {
        val tokens = validateResponsePath("$.choices[*].message.content").getOrThrow()
        val body = """{"choices":[{"message":{"content":"<think>hmm</think>{\"translations\":[{\"id\":\"1\",\"text\":\"Привет\"}],\"terms\":[{\"s\":\"A\",\"t\":\"А\"}]}"}}]}"""
        val parsed = extractResponsePath(body, tokens, oneUnit, ProviderId.OPENAI_COMPATIBLE) {
            it.replace(Regex("<think>.*?</think>", RegexOption.DOT_MATCHES_ALL), "")
        }
        assertEquals(mapOf("1" to "Привет"), parsed.translations)
        assertEquals("""[{"s":"A","t":"А"}]""", parsed.termsJson)
    }

    @Test
    fun `maps positional array and rejects length mismatch`() {
        val tokens = validateResponsePath("data[*].translation").getOrThrow()
        val body = """{"data":[{"translation":"Привет"},{"translation":"Мир"}]}"""
        val parsed = extractResponsePath(body, tokens, twoUnits, ProviderId.OPENAI_COMPATIBLE) { it }
        assertEquals(mapOf("1" to "Привет", "2" to "Мир"), parsed.translations)

        val mismatch = """{"data":[{"translation":"Привет"}]}"""
        val ex = assertFailsWith<TranslationFailure> {
            extractResponsePath(mismatch, tokens, twoUnits, ProviderId.OPENAI_COMPATIBLE) { it }
        }
        assertIs<TranslationError.Truncated>(ex.error)
    }

    @Test
    fun `never falls back to plain text on broken json or truncated response`() {
        val tokens = validateResponsePath("choices[0].message.content").getOrThrow()
        val broken = """{"choices":[{"message":{"content":"{\"translations\":[{\"id\":\"1\",\"text\":\"oops"}}]}"""
        assertFailsWith<TranslationFailure> {
            extractResponsePath(broken, tokens, oneUnit, ProviderId.OPENAI_COMPATIBLE) { it }
        }

        val badId = """{"choices":[{"message":{"content":"{\"translations\":[{\"id\":\"wrong\",\"text\":\"x\"}]}"}}]}"""
        val ex = assertFailsWith<TranslationFailure> {
            extractResponsePath(badId, tokens, oneUnit, ProviderId.OPENAI_COMPATIBLE) { it }
        }
        assertIs<TranslationError.Truncated>(ex.error)

        val brokenFenced = """{"choices":[{"message":{"content":"Here:\n```json\n{\"translations\":[{\"id\":\"1\",\"text\":\"oops"}}]}"""
        assertFailsWith<TranslationFailure> {
            extractResponsePath(brokenFenced, tokens, oneUnit, ProviderId.OPENAI_COMPATIBLE) { it }
        }
    }

    @Test
    fun `allows plain text for single unit non-json custom endpoint`() {
        val tokens = validateResponsePath("result.text").getOrThrow()
        val body = """{"result":{"text":"Привет, мир!"}}"""
        val parsed = extractResponsePath(body, tokens, oneUnit, ProviderId.OPENAI_COMPATIBLE) { it }
        assertEquals(mapOf("1" to "Привет, мир!"), parsed.translations)
    }

    @Test
    fun `rejects json objects in multi-item positional mapping instead of storing raw json`() {
        val tokens = validateResponsePath("translations").getOrThrow()
        val badShape = """{"translations":[{"foo":"bar"},{"foo":"baz"}]}"""
        val ex = assertFailsWith<TranslationFailure> {
            extractResponsePath(badShape, tokens, twoUnits, ProviderId.OPENAI_COMPATIBLE) { it }
        }
        assertIs<TranslationError.InvalidResponse>(ex.error)
    }

    @Test
    fun `keeps id-text array intact for parseResponse`() {
        val tokens = validateResponsePath("translations").getOrThrow()
        val body = """{"translations":[{"id":"1","text":"Привет"},{"id":"2","text":"Мир"}]}"""
        val parsed = extractResponsePath(body, tokens, twoUnits, ProviderId.OPENAI_COMPATIBLE) { it }
        assertEquals(mapOf("1" to "Привет", "2" to "Мир"), parsed.translations)
    }

    @Test
    fun `extracts text parts from mixed reasoning and text content array`() {
        val tokens = validateResponsePath("choices[0].message.content").getOrThrow()
        val body = """
            {"choices":[{"message":{"content":[
                {"type":"reasoning","reasoning":"thinking..."},
                {"type":"text","text":"{\"translations\":[{\"id\":\"1\",\"text\":\"Готово\"}]}"}
            ]}}]}
        """.trimIndent()
        val parsed = extractResponsePath(body, tokens, oneUnit, ProviderId.OPENAI_COMPATIBLE) { it }
        assertEquals(mapOf("1" to "Готово"), parsed.translations)
    }

    @Test
    fun `supports root dollar response path`() {
        val tokens = validateResponsePath("$").getOrThrow()
        val body = """{"translations":[{"id":"1","text":"Корень"}]}"""
        val parsed = extractResponsePath(body, tokens, oneUnit, ProviderId.OPENAI_COMPATIBLE) { it }
        assertEquals(mapOf("1" to "Корень"), parsed.translations)
    }
}
