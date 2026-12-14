package dev.mirutime.glossary

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CjkTermFilterTest {
    @Test
    fun `generic nouns are rejected before ranking`() {
        assertFalse(CjkTermFilter.isViable("女王", "zh"))
        assertFalse(CjkTermFilter.isViable("样子", "zh"))
        assertFalse(CjkTermFilter.isViable("ポイント", "ja"))
        assertFalse(CjkTermFilter.isViable("목소리", "ko"))
    }

    @Test
    fun `genre terms survive the generic list`() {
        assertTrue(CjkTermFilter.isViable("斗气", "zh"))
        assertTrue(CjkTermFilter.isViable("云岚宗", "zh"))
        assertTrue(CjkTermFilter.isViable("ランベルト", "ja"))
        assertTrue(CjkTermFilter.isViable("사오리", "ko"))
    }
}
