package dev.mirutime.translator

import dev.mirutime.translator.internal.sanitizeErrorDetail
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RedactionTest {
    @Test
    fun `sanitizeErrorDetail strips urls queries headers and known key shapes`() {
        val raw = """
            Failed at https://translate.googleapis.com/single?q=SECRET_CHAPTER_TEXT&key=AIzaSy1234567890abcd
            Authorization: Bearer my-secret-bearer-token
            Cookie: sid=abc123; cf=xyz
            X-Goog-Api-Key: AIzaSyABCDEFGHIJ1234
            DeepL-Auth-Key deepl-secret-key-1234:fx
            Api-Key yandex-secret-token
            Incorrect key sk-proj-1234567890abcdef and AQVN1234567890abcd
        """.trimIndent()
        val sanitized = sanitizeErrorDetail(raw)
        assertFalse(sanitized.contains("SECRET_CHAPTER_TEXT"), sanitized)
        assertFalse(sanitized.contains("my-secret-bearer-token"), sanitized)
        assertFalse(sanitized.contains("sid=abc123"), sanitized)
        assertFalse(sanitized.contains("AIzaSy"), sanitized)
        assertFalse(sanitized.contains("deepl-secret-key"), sanitized)
        assertFalse(sanitized.contains("yandex-secret-token"), sanitized)
        assertFalse(sanitized.contains("sk-proj-"), sanitized)
        assertFalse(sanitized.contains("AQVN1234567890abcd"), sanitized)
        assertTrue(sanitized.contains("[url]"), sanitized)
        assertTrue(sanitized.contains("[redacted]"), sanitized)
    }

    @Test
    fun `sanitizeErrorDetail redacts custom secret header tails without over-redacting Accept`() {
        val headers = listOf(
            "Authorization" to "Bearer super-secret-xyz",
            "Accept" to "application/json",
            "X-Flag" to "true",
        )
        val secrets = secretHeaderValues(headers)
        val sanitized = sanitizeErrorDetail(
            "Invalid token super-secret-xyz for application/json (flag true)",
            secrets = secrets,
        )
        assertFalse(sanitized.contains("super-secret-xyz"), sanitized)
        assertTrue(sanitized.contains("application/json"), sanitized)
        assertTrue(sanitized.contains("true"), sanitized)
    }

    @Test
    fun `sanitizeErrorDetail extracts cloudflare plural errors array and redacts secrets`() {
        val raw = """
            {"errors":[{"message":"AiError: No such model: bad-model at https://api.cloudflare.com/x?token=abc with cfut_secret_token","code":5007}],"success":false,"result":{},"messages":[]}
        """.trimIndent()
        val sanitized = sanitizeErrorDetail(raw, secrets = listOf("cfut_secret_token"))
        assertTrue(sanitized.startsWith("AiError: No such model: bad-model"), sanitized)
        assertFalse(sanitized.contains("token=abc"), sanitized)
        assertFalse(sanitized.contains("cfut_secret_token"), sanitized)
        assertTrue(sanitized.contains("[url]"), sanitized)
        assertTrue(sanitized.contains("[redacted]"), sanitized)
    }

    @Test
    fun `maskApiKey shows partial prefix and suffix according to key length`() {
        assertNull(maskApiKey(0, null))
        assertNull(maskApiKey(0, "   "))
        assertEquals("#1 sk-a…wxyz", maskApiKey(0, "sk-abcdef123456wxyz"))
        assertEquals("#2 ab…89", maskApiKey(1, "ab12345689"))
        assertEquals("#3 ••••", maskApiKey(2, "short"))
    }
}
