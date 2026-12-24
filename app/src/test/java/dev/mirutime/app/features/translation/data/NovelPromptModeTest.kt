package dev.mirutime.app.features.translation.data

import dev.mirutime.translator.NOVEL_CONTRACT_SUFFIX
import dev.mirutime.translator.PromptSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NovelPromptModeTest {
    @Test
    fun `applyNovelPromptMode appends contract unless rawMode is enabled`() {
        assertNull(applyNovelPromptMode(null, rawMode = false))
        assertNull(applyNovelPromptMode(PromptSpec("   "), rawMode = false))

        val withContract = applyNovelPromptMode(PromptSpec("Use literary style."), rawMode = false)!!
        assertTrue(withContract.text.startsWith("Use literary style.\n\n"))
        assertTrue(withContract.text.endsWith(NOVEL_CONTRACT_SUFFIX))
        assertEquals("novel-contract-1", withContract.version)

        val raw = applyNovelPromptMode(PromptSpec("Custom full prompt."), rawMode = true)!!
        assertEquals("Custom full prompt.", raw.text)
        assertEquals("novel-raw-1", raw.version)
    }
}
