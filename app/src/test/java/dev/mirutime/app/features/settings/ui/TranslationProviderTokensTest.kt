package dev.mirutime.app.features.settings.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class TranslationProviderTokensTest {

    @Test
    fun `maxOutputTokensToStopIndex maps exact and legacy values to nearest stop`() {
        assertEquals(0, maxOutputTokensToStopIndex(0))
        assertEquals(0, maxOutputTokensToStopIndex(-100))
        // Midpoint between 0 and 2000 deterministically snaps to Auto (first minimum).
        assertEquals(0, maxOutputTokensToStopIndex(1_000))
        assertEquals(2, maxOutputTokensToStopIndex(4_096))
        assertEquals(2, maxOutputTokensToStopIndex(5_000))
        assertEquals(5, maxOutputTokensToStopIndex(16_000))
        assertEquals(9, maxOutputTokensToStopIndex(64_000))
        assertEquals(9, maxOutputTokensToStopIndex(100_000))
    }

    @Test
    fun `stopIndexToMaxOutputTokens rounds floats instead of truncating`() {
        assertEquals(0, stopIndexToMaxOutputTokens(-0.4f))
        assertEquals(8_000, stopIndexToMaxOutputTokens(2.9999f))
        assertEquals(16_000, stopIndexToMaxOutputTokens(5.0f))
        assertEquals(64_000, stopIndexToMaxOutputTokens(12.0f))
    }

    @Test
    fun `geminiThinkingFamily matches provider routing across model families`() {
        assertEquals(GeminiThinkingFamily.Budget25, geminiThinkingFamily("gemini-2.5-flash-lite"))
        assertEquals(GeminiThinkingFamily.Budget25, geminiThinkingFamily("models/Gemini-2.5-Pro"))
        assertEquals(GeminiThinkingFamily.Level3Plus, geminiThinkingFamily("gemini-3.5-flash-lite"))
        assertEquals(GeminiThinkingFamily.Level3Plus, geminiThinkingFamily("gemini-4-flash"))
        assertEquals(GeminiThinkingFamily.Level3Plus, geminiThinkingFamily("gemini-10-flash"))
        assertEquals(GeminiThinkingFamily.Unsupported, geminiThinkingFamily("gemma-4-31b-it"))
        assertEquals(GeminiThinkingFamily.Unsupported, geminiThinkingFamily("gemini-2.0-flash"))
    }

    @Test
    fun `effective effort helpers map none and off aliases consistently`() {
        assertEquals("minimal", effectiveGeminiEffortForUi("off", GeminiThinkingFamily.Level3Plus))
        assertEquals("minimal", effectiveGeminiEffortForUi("none", GeminiThinkingFamily.Level3Plus))
        assertEquals("off", effectiveGeminiEffortForUi("none", GeminiThinkingFamily.Budget25))
        assertEquals("low", effectiveGeminiEffortForUi(" LOW ", GeminiThinkingFamily.Budget25))
        assertEquals("off", effectiveAnthropicEffortForUi("none"))
        assertEquals("medium", effectiveAnthropicEffortForUi(" Medium "))
    }

    @Test
    fun `resolveTestTargetLanguage normalizes legacy Indonesian and avoids en pairs`() {
        assertEquals("id", resolveTestTargetLanguage(globalTarget = "", appLanguage = "in", deviceLanguage = "en"))
        assertEquals("ru", resolveTestTargetLanguage(globalTarget = "en-US", appLanguage = "en", deviceLanguage = "en"))
        assertEquals("de", resolveTestTargetLanguage(globalTarget = "de", appLanguage = "ru", deviceLanguage = "en"))
    }
}
