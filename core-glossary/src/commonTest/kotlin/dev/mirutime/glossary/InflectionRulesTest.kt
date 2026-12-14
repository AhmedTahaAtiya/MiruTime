package dev.mirutime.glossary

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InflectionRulesTest {

    @Test
    fun `latin targets accept their regular number and possessive suffixes`() {
        // Spanish/Portuguese plural, English and German plural + possessive.
        assertTrue(InflectionRules.isValidInflectedSurface("Espada", "Espadas", "es"))
        assertTrue(InflectionRules.isValidInflectedSurface("Espada", "Espadas", "pt"))
        assertTrue(InflectionRules.isValidInflectedSurface("Hollow", "Hollows", "en"))
        assertTrue(InflectionRules.isValidGuessedSurface("Hollow", "Hollow's", "en"))
        assertTrue(InflectionRules.isValidInflectedSurface("Hollow", "Hollows", "de"))
        assertTrue(InflectionRules.isValidInflectedSurface("Hollow", "Hollowen", "nl"))
        // French `-s`/`-x`; the internal change `cheval -> chevaux` stays uncovered.
        assertTrue(InflectionRules.isValidInflectedSurface("Château", "Châteaux", "fr"))
        assertFalse(InflectionRules.isValidInflectedSurface("Cheval", "Chevaux", "fr"))
        // Italian plurals swap the final vowel and keep a hard `h`.
        assertTrue(InflectionRules.isValidInflectedSurface("spada", "spade", "it"))
        assertTrue(InflectionRules.isValidInflectedSurface("amica", "amiche", "it"))
        assertFalse(InflectionRules.isValidInflectedSurface("spada", "spadone", "it"))
        // Every token of a multi-word term may inflect.
        assertTrue(InflectionRules.isValidInflectedSurface("Espada Roja", "Espadas Rojas", "es"))
        // A different word is never accepted.
        assertFalse(InflectionRules.isValidInflectedSurface("Espada", "Espadera", "es"))
        assertFalse(InflectionRules.isValidInflectedSurface("Hollow", "Hollowed", "en"))
    }

    @Test
    fun `a turkish surface is also accepted as a guess`() {
        // Before the Latin targets landed, the guess path rejected every Turkish
        // surface, so the compiled matcher never produced a span.
        assertTrue(InflectionRules.isValidGuessedSurface("Usta Lin Feng", "Usta Lin Feng'e", "tr"))
        // Plural -ler is a real Turkish suffix; wrong voicing is not.
        assertFalse(InflectionRules.isValidGuessedSurface("Usta Lin Feng", "Usta Lin Feng'da", "tr"))
    }

    @Test
    fun `stems strip the italian final vowel and leave other latin bases intact`() {
        assertEquals("spad", InflectionRules.stemFor("spada", "it"))
        assertEquals("espada", InflectionRules.stemFor("Espada", "es"))
        assertEquals("hollow", InflectionRules.stemFor("Hollow", "en"))
    }

    @Test
    fun `formatTurkishApostropheSuffix respects vowel harmony, buffers, and consonant assimilation`() {
        assertEquals("Lin Feng'i", InflectionRules.formatTurkishApostropheSuffix("Lin Feng", TurkishCaseSuffix.ACCUSATIVE))
        assertEquals("Lin Feng'e", InflectionRules.formatTurkishApostropheSuffix("Lin Feng", TurkishCaseSuffix.DATIVE))
        assertEquals("Lin Feng'de", InflectionRules.formatTurkishApostropheSuffix("Lin Feng", TurkishCaseSuffix.LOCATIVE))
        assertEquals("Tarık'tan", InflectionRules.formatTurkishApostropheSuffix("Tarık", TurkishCaseSuffix.ABLATIVE))
        assertEquals("Gök'te", InflectionRules.formatTurkishApostropheSuffix("Gök", TurkishCaseSuffix.LOCATIVE))
        assertEquals("Batu'yu", InflectionRules.formatTurkishApostropheSuffix("Batu", TurkishCaseSuffix.ACCUSATIVE))
        assertEquals("Batu'nun", InflectionRules.formatTurkishApostropheSuffix("Batu", TurkishCaseSuffix.GENITIVE))
        assertEquals("Kuro'yla", InflectionRules.formatTurkishApostropheSuffix("Kuro", TurkishCaseSuffix.INSTRUMENTAL))
    }

    @Test
    fun `isValidInflectedSurface validates Turkish harmony and softening while rejecting other languages`() {
        assertTrue(InflectionRules.isValidInflectedSurface("Lin Feng", "Lin Feng'e", "tr"))
        assertTrue(InflectionRules.isValidInflectedSurface("Lin Feng", "Lin Feng’in", "tr-TR"))
        assertTrue(InflectionRules.isValidInflectedSurface("Gök", "Gök'ten", "tr"))
        assertTrue(InflectionRules.isValidInflectedSurface("Kılıç", "Kılıcı", "tr"))
        assertTrue(InflectionRules.isValidInflectedSurface("Mızrak", "Mızrağı", "tr"))

        // Bad harmony / wrong voicing / illegal buffer-hiatus must be rejected.
        assertFalse(InflectionRules.isValidInflectedSurface("Lin Feng", "Lin Feng'a", "tr"))
        assertFalse(InflectionRules.isValidInflectedSurface("Tarık", "Tarık'dan", "tr"))
        assertFalse(InflectionRules.isValidInflectedSurface("Lin Feng", "Lin Feng'sı", "tr"))
        assertFalse(InflectionRules.isValidInflectedSurface("Lin Feng", "Lin Feng'ya", "tr"))
        assertFalse(InflectionRules.isValidInflectedSurface("Lin Feng", "Lin Feng'nı", "tr"))
        assertFalse(InflectionRules.isValidInflectedSurface("Batu", "Batu'u", "tr"))
        assertFalse(InflectionRules.isValidInflectedSurface("Batu", "Batu'a", "tr"))
        assertFalse(InflectionRules.isValidInflectedSurface("Batu", "Batu'nu", "tr"))
        assertTrue(InflectionRules.isValidInflectedSurface("Batu", "Batu'yu", "tr"))
        assertTrue(InflectionRules.isValidInflectedSurface("Batu", "Batu'nun", "tr"))
        assertFalse(InflectionRules.isValidInflectedSurface("Kılıç", "Kılıç'ı", "ru"))
        // English possessives are a validated suffix now; a derived word is not.
        assertTrue(InflectionRules.isValidInflectedSurface("Arthur", "Arthur's", "en"))
        assertFalse(InflectionRules.isValidInflectedSurface("Arthur", "Arthured", "en"))
    }

    @Test
    fun `GlossaryTextResolver preserves valid inflected Turkish surface for APPROVED terms`() {
        val snapshot = EffectiveGlossarySnapshot(
            bookId = 1L,
            sourceLanguage = "en",
            targetLanguage = "tr",
            revision = 1L,
            entries = listOf(
                EffectiveGlossaryEntry(
                    termUid = "t1",
                    glossaryUid = "g1",
                    scope = GlossaryScope.BOOK,
                    layerPriority = 0,
                    canonicalOriginal = "Lin Feng",
                    variants = emptyList(),
                    caseSensitive = false,
                    category = TermCategory.CHARACTER,
                    translation = "Lin Feng",
                    origin = TranslationOrigin.USER,
                ),
            ),
        )
        val raw = "Usta Lin Feng'e baktı."
        val resolved = GlossaryTextResolver.resolveBlock(
            rawTranslatedText = raw,
            spans = listOf(
                TranslatedTermSpan(
                    start = 5,
                    end = 15,
                    termUid = "t1",
                    surfaceAtTranslation = "Lin Feng'e",
                ),
            ),
            snapshot = snapshot,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "tr",
        )
        assertEquals("Usta Lin Feng'e baktı.", resolved.plainText)
    }

    @Test
    fun `guessed Russian surface rejects a plural or surname tail`() {
        assertFalse(InflectionRules.isValidGuessedSurface("Иван", "Иванов", "ru"))
        assertFalse(InflectionRules.isValidGuessedSurface("Иван", "Иванович", "ru"))
    }

    @Test
    fun `guessed Russian surface accepts singular cases only`() {
        assertTrue(InflectionRules.isValidGuessedSurface("Иван", "Ивана", "ru"))
        assertTrue(InflectionRules.isValidGuessedSurface("Иван", "Ивану", "ru"))
        assertTrue(InflectionRules.isValidGuessedSurface("Гильдия", "Гильдию", "ru"))
        assertTrue(InflectionRules.isValidGuessedSurface("Гильдия", "Гильдии", "ru"))
        assertTrue(InflectionRules.isValidGuessedSurface("Медуза", "Медузы", "ru"))
        assertTrue(InflectionRules.isValidGuessedSurface("Сяо Янь", "Сяо Яня", "ru"))
    }

    @Test
    fun `guessed surface stays off for languages without a suffix table`() {
        // Polish inflects, but no suffix table covers it: never guess.
        assertFalse(InflectionRules.isValidGuessedSurface("Guild", "Guilds", "pl"))
        assertFalse(InflectionRules.isValidGuessedSurface("Guild", "Guilds", "ar"))
    }
}
