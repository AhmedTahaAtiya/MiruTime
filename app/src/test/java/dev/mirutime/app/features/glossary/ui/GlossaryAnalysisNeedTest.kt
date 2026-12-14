package dev.mirutime.app.features.glossary.ui

import dev.mirutime.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The requirement line under the Analyze sheet's reason: the pair, or the service. */
class GlossaryAnalysisNeedTest {

    @Test
    fun `the pair blocker asks for a pair`() {
        assertEquals(
            R.string.gl_analyze_need_pair,
            analysisNeedLabel(R.string.gl_analyze_off_pair),
        )
    }

    @Test
    fun `learning, the LLM switch and the key ask for a service`() {
        listOf(
            R.string.gl_analyze_off_learning,
            R.string.gl_analyze_off_llm,
            R.string.gl_analyze_off_key,
        ).forEach { blocker ->
            assertEquals(R.string.gl_analyze_need_llm, analysisNeedLabel(blocker))
        }
    }

    @Test
    fun `an open gate or a disabled glossary adds no line`() {
        assertNull(analysisNeedLabel(null))
        assertNull(analysisNeedLabel(R.string.gl_analyze_off_glossary))
    }
}
