package dev.mirutime.app.features.translation.data

import android.icu.text.BreakIterator
import dev.mirutime.glossary.TermSegmenter
import dev.mirutime.glossary.TermToken
import java.util.Locale

/**
 * ICU word-boundary segmenter bundled with Android (API 24+).
 *
 * For Chinese/Japanese ICU uses its dictionary; for Korean it returns
 * whitespace-delimited eojeol, which is enough for our conservative
 * noun-run/pattern extractor.
 */
class AndroidTermSegmenter : TermSegmenter {
    override fun tokenize(text: String, language: String): List<TermToken> {
        val locale = when (language.substringBefore('-').lowercase()) {
            "zh" -> Locale.CHINESE
            "ja" -> Locale.JAPANESE
            "ko" -> Locale.KOREAN
            else -> Locale.ROOT
        }
        val iterator = BreakIterator.getWordInstance(locale)
        iterator.setText(text)
        val result = ArrayList<TermToken>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val token = text.substring(start, end)
            if (token.any { it.isLetterOrDigit() }) {
                result += TermToken(token, start, end)
            }
            start = end
            end = iterator.next()
        }
        return result
    }
}
