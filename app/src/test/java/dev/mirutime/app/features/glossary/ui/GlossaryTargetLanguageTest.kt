package dev.mirutime.app.features.glossary.ui

import dev.mirutime.app.features.reader.data.glossaryTargetLanguage
import org.junit.Assert.assertEquals
import org.junit.Test

class GlossaryTargetLanguageTest {

    @Test
    fun `glossary target cascades from active mode to book and global target`() {
        assertEquals(
            "ru",
            glossaryTargetLanguage(
                activeTarget = "ru",
                bookTarget = "de",
                globalTarget = "en",
            ),
        )
        assertEquals(
            "de",
            glossaryTargetLanguage(
                activeTarget = " ",
                bookTarget = "de",
                globalTarget = "en",
            ),
        )
        assertEquals(
            "en",
            glossaryTargetLanguage(
                activeTarget = null,
                bookTarget = "",
                globalTarget = "en",
            ),
        )
        assertEquals(
            "",
            glossaryTargetLanguage(
                activeTarget = null,
                bookTarget = null,
                globalTarget = "",
            ),
        )
    }
}
