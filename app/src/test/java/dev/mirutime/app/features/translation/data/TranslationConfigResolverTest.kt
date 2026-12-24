package dev.mirutime.app.features.translation.data

import dev.mirutime.app.features.settings.data.TranslationConfig
import dev.mirutime.app.features.settings.data.TranslationPair
import dev.mirutime.translator.ProviderId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class TranslationConfigResolverTest {

    private fun configs(snapshot: TranslationSettingsSnapshot = TranslationSettingsSnapshot()) =
        resolveProviderConfigs(snapshot)

    private fun config(
        provider: ProviderId,
        snapshot: TranslationSettingsSnapshot = TranslationSettingsSnapshot(),
    ) = configs(snapshot).single { it.provider == provider }

    @Test
    fun `all ten providers are mapped exactly once`() {
        assertEquals(ProviderId.entries.toList(), configs().map { it.provider })
    }

    @Test
    fun `api keys are trimmed deduplicated and blank lines dropped`() {
        val google = config(
            ProviderId.GOOGLE_PA,
            TranslationSettingsSnapshot(googlePaKeys = " key-a \n\nkey-b\n key-a \n"),
        )

        assertEquals(listOf("key-a", "key-b"), google.apiKeys)
        assertTrue(config(ProviderId.GOOGLE_FREE).apiKeys.isEmpty())
        assertTrue(config(ProviderId.YANDEX_FREE).apiKeys.isEmpty())
    }

    @Test
    fun `models and base urls follow settings`() {
        val snapshot = TranslationSettingsSnapshot(
            geminiModel = " gemini-test ",
            openAiKeys = "sk-openai",
            openAiModel = " gpt-test ",
            openAiBaseUrl = "",
            openAiCompatibleKeys = "sk-compat",
            openAiCompatibleModel = " ",
            openAiCompatibleBaseUrl = " https://llm.example/v1 ",
            anthropicModel = "claude-test",
            yandexCloudFolderId = " folder-1 ",
        )

        assertEquals("gemini-test", config(ProviderId.GEMINI, snapshot).model)
        assertEquals("gpt-test", config(ProviderId.OPENAI, snapshot).model)
        assertEquals("https://api.openai.com", config(ProviderId.OPENAI, snapshot).baseUrl)
        assertNull(config(ProviderId.OPENAI_COMPATIBLE, snapshot).model)
        assertEquals("https://llm.example/v1", config(ProviderId.OPENAI_COMPATIBLE, snapshot).baseUrl)
        assertEquals("claude-test", config(ProviderId.ANTHROPIC, snapshot).model)
        assertEquals("folder-1", config(ProviderId.YANDEX_CLOUD, snapshot).folderId)
    }

    @Test
    fun `zero limits map to contract defaults`() {
        val defaults = configs(TranslationSettingsSnapshot(maxOutputTokens = 0, maxCharsPerRequest = 0))
        assertTrue(defaults.all { it.maxOutputTokens == null })
        assertTrue(defaults.all { it.maxCharsPerRequest == null })

        val explicit = configs(TranslationSettingsSnapshot(maxOutputTokens = 1024, maxCharsPerRequest = 500))
        assertTrue(explicit.all { it.maxOutputTokens == 1024 })
        assertTrue(explicit.all { it.maxCharsPerRequest == 500 })
    }

    @Test
    fun `timeout and attempt count map to provider config`() {
        val gemini = config(
            ProviderId.GEMINI,
            TranslationSettingsSnapshot(timeoutSeconds = 45, maxAttempts = 3),
        )

        assertEquals(45.seconds, gemini.timeout)
        assertEquals(3, gemini.maxAttempts)
    }

    @Test
    fun `concurrency is clamped to provider limits`() {
        assertEquals(32, config(ProviderId.GOOGLE_PA, TranslationSettingsSnapshot(chunkConcurrency = 99)).chunkConcurrency)
        assertEquals(1, config(ProviderId.GOOGLE_FREE, TranslationSettingsSnapshot(chunkConcurrency = 0)).chunkConcurrency)
        assertEquals(16, config(ProviderId.YANDEX_PA, TranslationSettingsSnapshot(chunkConcurrency = 32)).chunkConcurrency)
        assertEquals(1, config(ProviderId.YANDEX_PA, TranslationSettingsSnapshot(chunkConcurrency = 0)).chunkConcurrency)
    }

    @Test
    fun `json schema stays off`() {
        assertTrue(configs().none { it.useJsonSchema })
    }

    @Test
    fun `openAiCompatible custom api fields map cleanly`() {
        assertNull(
            config(
                ProviderId.OPENAI_COMPATIBLE,
                TranslationSettingsSnapshot(openAiCompatibleResponseFormat = ""),
            ).responseFormat,
        )
        val snapshot = TranslationSettingsSnapshot(
            openAiCompatibleResponseFormat = "off",
            openAiCompatibleExtraBody = """  {"safety_identifier":"u1"}  """,
            openAiCompatibleHeaders = "X-App: Miru",
            openAiCompatibleResponsePath = " choices[0].message.content ",
        )
        val cfg = config(ProviderId.OPENAI_COMPATIBLE, snapshot)
        assertEquals(dev.mirutime.translator.OpenAiResponseFormat.OFF, cfg.responseFormat)
        assertEquals("""{"safety_identifier":"u1"}""", cfg.extraBodyJson)
        assertEquals("X-App: Miru", cfg.customHeadersRaw)
        assertEquals("choices[0].message.content", cfg.responsePath)

        assertEquals(
            dev.mirutime.translator.OpenAiResponseFormat.JSON_OBJECT,
            config(
                ProviderId.OPENAI_COMPATIBLE,
                TranslationSettingsSnapshot(openAiCompatibleResponseFormat = "json_object"),
            ).responseFormat,
        )
        assertEquals(
            dev.mirutime.translator.OpenAiResponseFormat.JSON_SCHEMA,
            config(
                ProviderId.OPENAI_COMPATIBLE,
                TranslationSettingsSnapshot(openAiCompatibleResponseFormat = "json_schema"),
            ).responseFormat,
        )
    }

    @Test
    fun `reasoning effort maps per llm provider and normalizes case`() {
        val snapshot = TranslationSettingsSnapshot(
            geminiReasoningEffort = " LOW ",
            openAiReasoningEffort = "High",
            openAiCompatibleReasoningEffort = "  Medium\n",
            anthropicReasoningEffort = "Off",
        )

        assertEquals("low", config(ProviderId.GEMINI, snapshot).reasoningEffort)
        assertEquals("high", config(ProviderId.OPENAI, snapshot).reasoningEffort)
        assertEquals("medium", config(ProviderId.OPENAI_COMPATIBLE, snapshot).reasoningEffort)
        assertEquals("off", config(ProviderId.ANTHROPIC, snapshot).reasoningEffort)
        assertNull(
            config(
                ProviderId.OPENAI,
                TranslationSettingsSnapshot(openAiReasoningEffort = "   "),
            ).reasoningEffort,
        )
        assertNull(config(ProviderId.GOOGLE_PA, snapshot).reasoningEffort)
        assertNull(config(ProviderId.GOOGLE_FREE, snapshot).reasoningEffort)
        assertNull(config(ProviderId.DEEPL, snapshot).reasoningEffort)
        assertNull(config(ProviderId.YANDEX_CLOUD, snapshot).reasoningEffort)
        assertNull(config(ProviderId.YANDEX_FREE, snapshot).reasoningEffort)
        assertNull(config(ProviderId.YANDEX_PA, snapshot).reasoningEffort)
    }

    @Test
    fun `enabled is an OR of novel plugin and global levels`() {
        assertFalse(resolveTranslationEnabled(null, null, globalEnabled = false))
        assertTrue(resolveTranslationEnabled(TranslationConfig(enabled = true), null, globalEnabled = false))
        assertTrue(resolveTranslationEnabled(null, TranslationConfig(enabled = true), globalEnabled = false))
        assertTrue(resolveTranslationEnabled(null, null, globalEnabled = true))
        assertFalse(
            resolveTranslationEnabled(
                TranslationConfig(enabled = false),
                TranslationConfig(enabled = false),
                globalEnabled = false,
            ),
        )
    }

    @Test
    fun `enabled novel pair wins over plugin and global`() {
        val pair = resolveTranslationPair(
            novel = TranslationConfig(enabled = true, source = "fr", target = "de"),
            plugin = TranslationConfig(enabled = true, source = "ja", target = "ko"),
            globalEnabled = true,
            globalSource = "en",
            globalTarget = "ru",
        )

        assertEquals(TranslationPair("fr", "de"), pair)
    }

    @Test
    fun `disabled novel does not leak its pair`() {
        val pair = resolveTranslationPair(
            novel = TranslationConfig(enabled = false, source = "fr", target = "de"),
            plugin = TranslationConfig(enabled = true, source = "ja", target = "ko"),
            globalEnabled = true,
            globalSource = "en",
            globalTarget = "ru",
        )

        assertEquals(TranslationPair("ja", "ko"), pair)
    }

    @Test
    fun `enabled plugin wins over global`() {
        val pair = resolveTranslationPair(
            novel = null,
            plugin = TranslationConfig(enabled = true, source = "ja", target = "ko"),
            globalEnabled = true,
            globalSource = "en",
            globalTarget = "ru",
        )

        assertEquals(TranslationPair("ja", "ko"), pair)
    }

    @Test
    fun `disabled plugin does not leak and global pair applies`() {
        val pair = resolveTranslationPair(
            novel = null,
            plugin = TranslationConfig(enabled = false, source = "ja", target = "ko"),
            globalEnabled = true,
            globalSource = "en",
            globalTarget = "ru",
        )

        assertEquals(TranslationPair("en", "ru"), pair)
    }

    @Test
    fun `global pair applies only when global translation is enabled`() {
        assertEquals(
            TranslationPair("en", "ru"),
            resolveTranslationPair(null, null, true, "en", "ru"),
        )
        assertEquals(
            TranslationPair("", ""),
            resolveTranslationPair(null, null, false, "en", "ru"),
        )
    }

    @Test
    fun `enabled novel without a pair uses the global languages when global mode is off`() {
        val pair = resolveTranslationPair(
            novel = TranslationConfig(enabled = true),
            plugin = null,
            globalEnabled = false,
            globalSource = "en",
            globalTarget = "ru",
        )

        assertEquals(TranslationPair("en", "ru"), pair)
    }

    @Test
    fun `enabled plugin without a pair uses the global languages when global mode is off`() {
        val pair = resolveTranslationPair(
            novel = null,
            plugin = TranslationConfig(enabled = true),
            globalEnabled = false,
            globalSource = "ja",
            globalTarget = "ru",
        )

        assertEquals(TranslationPair("ja", "ru"), pair)
    }

    @Test
    fun `enabled novel without its own pair inherits from global`() {
        val pair = resolveTranslationPair(
            novel = TranslationConfig(enabled = true),
            plugin = null,
            globalEnabled = true,
            globalSource = "en",
            globalTarget = "ru",
        )

        assertEquals(TranslationPair("en", "ru"), pair)
    }

    @Test
    fun `enabled novel partial pair inherits the missing side from global`() {
        val pair = resolveTranslationPair(
            novel = TranslationConfig(enabled = true, target = "ru"),
            plugin = null,
            globalEnabled = true,
            globalSource = "en",
            globalTarget = "ru",
        )

        assertEquals(TranslationPair("en", "ru"), pair)
    }

    @Test
    fun `partial pair inherits global languages even when global mode is off`() {
        val pair = resolveTranslationPair(
            novel = TranslationConfig(enabled = true, target = "ru"),
            plugin = null,
            globalEnabled = false,
            globalSource = "en",
            globalTarget = "",
        )

        assertEquals(TranslationPair("en", "ru"), pair)
    }

    @Test
    fun `enabled plugin partial pair inherits the missing side from global`() {
        val pair = resolveTranslationPair(
            novel = null,
            plugin = TranslationConfig(enabled = true, source = "ja"),
            globalEnabled = true,
            globalSource = "en",
            globalTarget = "ru",
        )

        assertEquals(TranslationPair("ja", "ru"), pair)
    }

    @Test
    fun `enabled novel provider wins over plugin and global`() {
        val provider = resolveTranslationProvider(
            novel = TranslationConfig(enabled = true, provider = "GEMINI"),
            plugin = TranslationConfig(enabled = true, provider = "DEEPL"),
            globalProvider = "GOOGLE_PA",
        )

        assertEquals("GEMINI", provider)
    }

    @Test
    fun `disabled novel provider is ignored`() {
        val provider = resolveTranslationProvider(
            novel = TranslationConfig(enabled = false, provider = "GEMINI"),
            plugin = TranslationConfig(enabled = true, provider = "DEEPL"),
            globalProvider = "GOOGLE_PA",
        )

        assertEquals("DEEPL", provider)
    }

    @Test
    fun `enabled novel with a blank provider uses the global provider`() {
        // The UI's "Global — <service>" option stores a blank provider; it
        // must not be captured by the plugin's fallback.
        val provider = resolveTranslationProvider(
            novel = TranslationConfig(enabled = true, provider = "   "),
            plugin = TranslationConfig(enabled = true, provider = " DEEPL "),
            globalProvider = "GEMINI",
        )

        assertEquals("GEMINI", provider)
    }

    @Test
    fun `plugin provider applies when the novel has no config`() {
        val provider = resolveTranslationProvider(
            novel = null,
            plugin = TranslationConfig(enabled = true, provider = " DEEPL "),
            globalProvider = "GEMINI",
        )

        assertEquals("DEEPL", provider)
    }

    @Test
    fun `disabled plugin provider is ignored`() {
        val provider = resolveTranslationProvider(
            novel = null,
            plugin = TranslationConfig(enabled = false, provider = "DEEPL"),
            globalProvider = "GOOGLE_PA",
        )

        assertEquals("GOOGLE_PA", provider)
    }

    @Test
    fun `provider falls back to global`() {
        val provider = resolveTranslationProvider(
            novel = TranslationConfig(enabled = true),
            plugin = TranslationConfig(enabled = true),
            globalProvider = "GOOGLE_PA",
        )

        assertEquals("GOOGLE_PA", provider)
    }

    @Test
    fun `translationEndpointError validates compatible url directly without openAi prefix shadowing`() {
        val withQuery = translationEndpointError(
            provider = ProviderId.OPENAI_COMPATIBLE,
            baseUrl = "https://api.openai.com/v1?key=x",
            sdkInt = 35,
            granted = true,
        )
        assertTrue(withQuery is dev.mirutime.translator.TranslationError.InvalidRequest)

        val withFragment = translationEndpointError(
            provider = ProviderId.OPENAI_COMPATIBLE,
            baseUrl = "https://api.openai.com/v1#frag",
            sdkInt = 35,
            granted = true,
        )
        assertTrue(withFragment is dev.mirutime.translator.TranslationError.InvalidRequest)

        val valid = translationEndpointError(
            provider = ProviderId.OPENAI_COMPATIBLE,
            baseUrl = "https://api.openai.com/v1",
            sdkInt = 35,
            granted = true,
        )
        assertNull(valid)
    }
}
