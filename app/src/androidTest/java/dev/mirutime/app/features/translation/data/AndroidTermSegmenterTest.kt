package dev.mirutime.app.features.translation.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mirutime.glossary.CjkTermExtractor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ICU word segmentation for Chinese and Japanese, which is what the CJK
 * term extractor builds its candidates from: a name only becomes a term if the
 * dictionary splits it out of the surrounding sentence.
 *
 * The ICU dictionary is weaker than a curated one (it splits `陈墨` into two
 * characters and `ネットスーパー` into `ネット`/`スーパー`), so extraction joins
 * adjacent tokens; the sample therefore repeats, because a phrase only becomes a
 * term when the chapter keeps using it.
 */
@RunWith(AndroidJUnit4::class)
class AndroidTermSegmenterTest {
    private fun terms(text: String, language: String): Set<String> =
        CjkTermExtractor(AndroidTermSegmenter())
            .extractFromBlocks(List(3) { text }, language)
            .map { it.canonicalOriginal }
            .toSet()

    @Test
    fun chineseDictionarySplitsNamesAndTerms() {
        val text = "陈墨在云岚宗修炼斗气，纳兰嫣然拿出了神象镇狱劲、治疗符和海之心甲。"
        val terms = terms(text, "zh")
        assertTrue(terms.toString(), "陈墨" in terms)
        assertTrue(terms.toString(), "云岚宗" in terms)
        assertTrue(terms.toString(), "纳兰嫣然" in terms)
        assertTrue(terms.toString(), "神象镇狱劲" in terms)
        assertTrue(terms.toString(), "治疗符" in terms)
        assertTrue(terms.toString(), "海之心甲" in terms)
    }

    @Test
    fun japaneseDictionarySplitsCompounds() {
        val text = "レイセヘル王国の冒険者ギルドでネットスーパーとアイテムボックスを買った。" +
            "向田剛志とフェルは美味を食べた。"
        val terms = terms(text, "ja")
        assertTrue(terms.toString(), "レイセヘル王国" in terms)
        assertTrue(terms.toString(), "冒険者ギルド" in terms)
        assertTrue(terms.toString(), "ネットスーパー" in terms)
        assertTrue(terms.toString(), "アイテムボックス" in terms)
        assertTrue(terms.toString(), "向田剛志" in terms)
        assertTrue(terms.toString(), "フェル" in terms)
        assertFalse(terms.toString(), "美味を" in terms)
    }
}
