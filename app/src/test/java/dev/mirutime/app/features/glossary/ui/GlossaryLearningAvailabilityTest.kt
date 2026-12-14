package dev.mirutime.app.features.glossary.ui

import dev.mirutime.app.features.settings.data.TranslationConfig
import dev.mirutime.translator.ProviderId
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The hub's learning switch stays live only while some service can learn. */
class GlossaryLearningAvailabilityTest {

    private val keyed = setOf(ProviderId.GEMINI, ProviderId.OPENAI, ProviderId.ANTHROPIC)
    private val hasKey: (ProviderId) -> Boolean = { it in keyed }

    @Test
    fun `a global LLM with a key can learn`() {
        assertTrue(llmLearningAvailable("GEMINI", emptyList(), hasKey))
    }

    @Test
    fun `a global LLM without a key cannot`() {
        assertFalse(llmLearningAvailable("GEMINI", emptyList()) { false })
    }

    @Test
    fun `a non-LLM global service cannot learn even with a key`() {
        assertFalse(llmLearningAvailable("GOOGLE_FREE", emptyList()) { true })
    }

    @Test
    fun `nothing selected cannot learn`() {
        assertFalse(llmLearningAvailable("", emptyList()) { true })
    }

    @Test
    fun `an enabled per-book LLM override can learn`() {
        val overrides = listOf(TranslationConfig(enabled = true, provider = "ANTHROPIC"))
        assertTrue(llmLearningAvailable("GOOGLE_PA", overrides, hasKey))
    }

    @Test
    fun `a disabled override falls back to the global service`() {
        val overrides = listOf(TranslationConfig(enabled = false, provider = "GEMINI"))
        assertFalse(llmLearningAvailable("GOOGLE_PA", overrides, hasKey))
    }

    @Test
    fun `a blank override provider falls back to the global service`() {
        val overrides = listOf(TranslationConfig(enabled = true, provider = " "))
        assertFalse(llmLearningAvailable("GOOGLE_PA", overrides, hasKey))
    }
}
