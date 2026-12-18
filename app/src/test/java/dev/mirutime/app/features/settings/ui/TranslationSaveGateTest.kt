package dev.mirutime.app.features.settings.ui

import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.settings.data.TranslationConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// The Save button in every translation editor is enabled by this gate:
// a disabled config must always be savable (the user can just store "off" or
// pick a provider), while an enabled one needs a target language. The source
// is detected automatically.
class TranslationSaveGateTest {

    @Test
    fun disabledConfigIsSavableWithoutPair() {
        val previousTarget = AppSettings.globalTarget
        AppSettings.globalTarget = ""
        try {
            assertTrue(isTranslationSaveEnabled(TranslationConfig()))
            assertTrue(
                isTranslationSaveEnabled(
                    TranslationConfig(enabled = false, provider = "GEMINI"),
                ),
            )
        } finally {
            AppSettings.globalTarget = previousTarget
        }
    }

    @Test
    fun enabledConfigRequiresTargetLanguage() {
        val previousTarget = AppSettings.globalTarget
        AppSettings.globalTarget = ""
        try {
            assertFalse(isTranslationSaveEnabled(TranslationConfig(enabled = true)))
            assertTrue(
                isTranslationSaveEnabled(
                    TranslationConfig(enabled = true, target = "ru"),
                ),
            )
            assertTrue(
                isTranslationSaveEnabled(
                    TranslationConfig(enabled = true, source = "ru", target = "ru"),
                ),
            )
        } finally {
            AppSettings.globalTarget = previousTarget
        }
    }

    @Test
    fun enabledConfigMayInheritGlobalTarget() {
        val previousTarget = AppSettings.globalTarget
        AppSettings.globalTarget = "ru"
        try {
            assertTrue(isTranslationSaveEnabled(TranslationConfig(enabled = true)))
        } finally {
            AppSettings.globalTarget = previousTarget
        }
    }
}
