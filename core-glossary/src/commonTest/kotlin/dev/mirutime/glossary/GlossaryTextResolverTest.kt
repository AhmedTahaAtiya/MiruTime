package dev.mirutime.glossary

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class GlossaryTextResolverTest {
    private fun entry(
        uid: String,
        orig: String,
        tr: String,
        targetVariants: List<String> = emptyList(),
        origin: TranslationOrigin = TranslationOrigin.USER,
    ) = EffectiveGlossaryEntry(
        termUid = uid,
        glossaryUid = "g1",
        scope = GlossaryScope.BOOK,
        layerPriority = 0,
        canonicalOriginal = orig,
        variants = emptyList(),
        caseSensitive = false,
        category = null,
        translation = tr,
        origin = origin,
        targetVariants = targetVariants,
    )

    @Test
    fun preservesInflectedSurfaceAndAppliesLiveEditImmediately() {
        val raw = "Он извлёк энергию из Ядра Духа."
        val start = raw.indexOf("Ядра Духа")
        val span = TranslatedTermSpan(
            start = start,
            end = start + "Ядра Духа".length,
            termUid = "u1",
            surfaceAtTranslation = "Ядра Духа",
        )

        val unchangedSnap = EffectiveGlossarySnapshot(1L, "en", "ru", 1L, listOf(entry("u1", "Spirit Core", "Ядро Духа")))
        val unchanged = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to listOf(span))),
            snapshot = unchangedSnap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )[0]!!
        // A natural case form of the preferred translation is kept.
        assertEquals("Он извлёк энергию из Ядра Духа.", unchanged.plainText)

        // User edits the term live -> the reader substitutes immediately.
        val editedSnap = EffectiveGlossarySnapshot(1L, "en", "ru", 2L, listOf(entry("u1", "Spirit Core", "Духовное Сердце")))
        val edited = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to listOf(span))),
            snapshot = editedSnap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )[0]!!
        assertEquals("Он извлёк энергию из Духовное Сердце.", edited.plainText)
    }

    @Test
    fun substitutesWhenATranslationExistsAndLeavesMissingTranslationsAlone() {
        val translated = EffectiveGlossaryEntry(
            termUid = "u1",
            glossaryUid = "g1",
            scope = GlossaryScope.BOOK,
            layerPriority = 0,
            canonicalOriginal = "Spirit Core",
            variants = emptyList(),
            caseSensitive = false,
            category = null,
            translation = "Ядро Духа",
            origin = TranslationOrigin.IMPORT,
        )
        val missing = translated.copy(termUid = "u2", canonicalOriginal = "Jade Seal", translation = null)
        val snap = EffectiveGlossarySnapshot(1L, "en", "ru", 1L, listOf(translated, missing))

        val raw = "Он увидел Спиритический Сердечник и Нефритовую Печать."
        val s1 = raw.indexOf("Спиритический Сердечник")
        val s2 = raw.indexOf("Нефритовую Печать")
        val spans = listOf(
            TranslatedTermSpan(s1, s1 + "Спиритический Сердечник".length, "u1", "Спиритический Сердечник"),
            TranslatedTermSpan(s2, s2 + "Нефритовую Печать".length, "u2", "Нефритовую Печать"),
        )
        val resolved = GlossaryTextResolver.resolveBlock(
            rawTranslatedText = raw,
            spans = spans,
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )
        assertEquals("Он увидел Ядро Духа и Нефритовую Печать.", resolved.plainText)
        // Only the translated term is clickable.
        assertEquals(listOf("u1"), resolved.clickableSpans.map { it.termUid })
    }

    @Test
    fun ignoredTermIsAbsentFromTheSnapshotAndIsNotSubstitutedOrUnderlined() {
        // Ignored entries are never put into the snapshot by the repository.
        val snap = EffectiveGlossarySnapshot(1L, "en", "ru", 1L, emptyList())
        val raw = "Он увидел Спиритический Сердечник."
        val s1 = raw.indexOf("Спиритический Сердечник")
        val resolved = GlossaryTextResolver.resolveBlock(
            rawTranslatedText = raw,
            spans = listOf(
                TranslatedTermSpan(s1, s1 + "Спиритический Сердечник".length, "u1", "Спиритический Сердечник"),
            ),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )
        assertEquals(raw, resolved.plainText)
        assertTrue(resolved.clickableSpans.isEmpty())
        assertTrue(snap.anchorableEntries().isEmpty())
    }

    @Test
    fun anchorableEntriesRequireATranslation() {
        val translated = entry("u1", "Spirit Core", "Ядро Духа")
        val missing = entry("u2", "Jade Seal", "").copy(translation = null)
        val snapshot = EffectiveGlossarySnapshot(1L, "en", "ru", 1L, listOf(translated, missing))
        assertEquals(listOf("u1"), snapshot.anchorableEntries().map { it.termUid })
    }

    @Test
    fun effectiveRankOrdersBookThenGlobalAndUserFirst() {
        val base = entry("u1", "Spirit Core", "Ядро Духа")
        assertEquals(0, base.effectiveRank)
        assertEquals(10, base.copy(origin = TranslationOrigin.IMPORT).effectiveRank)
        assertEquals(
            20,
            base.copy(scope = GlossaryScope.GLOBAL, layerPriority = 3).effectiveRank,
        )
        assertEquals(
            103,
            base.copy(scope = GlossaryScope.GLOBAL, origin = TranslationOrigin.IMPORT, layerPriority = 3).effectiveRank,
        )
    }

    @Test
    fun substituteCanonicalOffKeepsTheTranslatedTextAndStillUnderlines() {
        val raw = "Он извлёк энергию из Ядра Духа."
        val start = raw.indexOf("Ядра Духа")
        val span = TranslatedTermSpan(
            start = start,
            end = start + "Ядра Духа".length,
            termUid = "u1",
            surfaceAtTranslation = "Ядра Духа",
        )
        val snap = EffectiveGlossarySnapshot(1L, "en", "ru", 1L, listOf(entry("u1", "Spirit Core", "Духовное Сердце")))

        val kept = GlossaryTextResolver.resolveBlock(
            rawTranslatedText = raw,
            spans = listOf(span),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
            substituteCanonical = false,
        )
        assertEquals(raw, kept.plainText)
        assertEquals(1, kept.clickableSpans.size)

        val substituted = GlossaryTextResolver.resolveBlock(
            rawTranslatedText = raw,
            spans = listOf(span),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
            substituteCanonical = true,
        )
        assertEquals("Он извлёк энергию из Духовное Сердце.", substituted.plainText)
    }

    @Test
    fun showOriginalModesAndOffsetMapKeepTtsHighlightsAligned() {
        val snap = EffectiveGlossarySnapshot(1L, "en", "ru", 1L, listOf(entry("u1", "Spirit Core", "Ядро Духа")))
        val b0 = "Первое Ядро Духа и второе Ядро Духа."
        val p1 = b0.indexOf("Ядро Духа")
        val p2 = b0.lastIndexOf("Ядро Духа")
        val spans = listOf(
            TranslatedTermSpan(p1, p1 + 9, "u1", "Ядро Духа"),
            TranslatedTermSpan(p2, p2 + 9, "u1", "Ядро Духа"),
        )
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (b0 to spans)),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.FIRST_IN_CHAPTER,
            targetLang = "ru",
        )[0]!!

        assertEquals(b0, resolved.plainText)
        assertEquals("Первое Ядро Духа (Spirit Core) и второе Ядро Духа.", resolved.renderedText)

        // Offset of "второе" in plainText must map past " (Spirit Core)" in renderedText.
        val plainWordStart = resolved.plainText.indexOf("второе")
        val renderedWordStart = resolved.renderedText.indexOf("второе")
        assertEquals(renderedWordStart, resolved.offsetMap.plainToRendered(plainWordStart))
    }

    @Test
    fun morphologyClusterMinimumStemPreventsFalseMerges() {
        assertNotEquals(
            MorphologyCluster.voteGroupKey("Дух", "ru"),
            MorphologyCluster.voteGroupKey("Духовный", "ru"),
        )
        assertNotEquals(
            MorphologyCluster.voteGroupKey("King", "en"),
            MorphologyCluster.voteGroupKey("Kingdom", "en"),
        )
        assertEquals(
            MorphologyCluster.voteGroupKey("Ядро Духа", "ru"),
            MorphologyCluster.voteGroupKey("Ядра Духа", "ru"),
        )
        assertEquals(
            MorphologyCluster.voteGroupKey("Ruh Çekirdeği'ni", "tr"),
            MorphologyCluster.voteGroupKey("Ruh Çekirdeği'nden", "tr"),
        )
    }

    @Test
    fun remapSpansAfterRegexEditsKeepsAlignment() {
        val spans = listOf(RenderedTermRange(start = 10, end = 19, termUid = "u1"))
        val remapped = GlossaryTextResolver.remapSpansAfterEdits(
            spans = spans,
            edits = listOf(TextEditSegment(start = 0, end = 4, replacementLength = 1)),
            newTextLength = 30,
        )
        assertEquals(listOf(RenderedTermRange(start = 7, end = 16, termUid = "u1")), remapped)
    }

    @Test
    fun remapOffsetMapAfterSequentialLengthChangingEditsPreservesTtsMapping() {
        val snap = EffectiveGlossarySnapshot(1L, "en", "ru", 1L, listOf(entry("u1", "Spirit Core", "Ядро Духа")))
        val raw = "Начало Ядро Духа середина текст."
        val start = raw.indexOf("Ядро Духа")
        val resolved = GlossaryTextResolver.resolveBlock(
            rawTranslatedText = raw,
            spans = listOf(TranslatedTermSpan(start, start + 9, "u1", "Ядро Духа")),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.EVERY_OCCURRENCE,
            targetLang = "ru",
        )
        // Simulate two rules removing "Начало " -> "" (7->0) and replacing "текст" -> "слово!" (5->6).
        val newPlain = resolved.plainText.removePrefix("Начало ").replace("текст", "слово!")
        val newRendered = resolved.renderedText.removePrefix("Начало ").replace("текст", "слово!")

        val remapped = GlossaryTextResolver.remapOffsetMapAfterEdits(
            base = resolved.offsetMap,
            plainSteps = listOf(
                listOf(TextEditSegment(0, 7, 0)) to (resolved.plainText.length - 7),
                listOf(
                    TextEditSegment(
                        newPlain.indexOf("слово!"),
                        newPlain.indexOf("слово!") + 5,
                        6,
                    ),
                ) to newPlain.length,
            ),
            renderedSteps = listOf(
                listOf(TextEditSegment(0, 7, 0)) to (resolved.renderedText.length - 7),
                listOf(
                    TextEditSegment(
                        resolved.renderedText.removePrefix("Начало ").indexOf("текст"),
                        resolved.renderedText.removePrefix("Начало ").indexOf("текст") + 5,
                        6,
                    ),
                ) to newRendered.length,
            ),
            newPlainLength = newPlain.length,
            newRenderedLength = newRendered.length,
        )

        val midPlain = newPlain.indexOf("середина")
        val midRendered = newRendered.indexOf("середина")
        assertEquals(midRendered, remapped.plainToRendered(midPlain))

        val endWordPlain = newPlain.indexOf("слово!")
        val endWordRendered = newRendered.indexOf("слово!")
        assertEquals(endWordRendered, remapped.plainToRendered(endWordPlain))
        assertEquals(newRendered.length, remapped.plainToRendered(newPlain.length))
    }

    @Test
    fun matchKnownTranslationsProducesSpansForPreGlossaryTranslatedText() {
        val snap = EffectiveGlossarySnapshot(
            1L,
            "en",
            "ru",
            1L,
            listOf(entry("u1", "Cao Xing", "Цао Син")),
        )
        val spans = GlossaryTextResolver.matchKnownTranslations("Вовремя подошёл Цао Син и осмотрелся.", snap)
        assertEquals(1, spans.size)
        assertEquals("u1", spans.single().termUid)
        assertEquals("Цао Син", spans.single().surfaceAtTranslation)

        val resolved = GlossaryTextResolver.resolveBlock(
            rawTranslatedText = "Вовремя подошёл Цао Син и осмотрелся.",
            spans = spans,
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.FIRST_IN_CHAPTER,
            targetLang = "ru",
        )
        assertEquals("Вовремя подошёл Цао Син (Cao Xing) и осмотрелся.", resolved.renderedText)
        assertEquals(1, resolved.clickableSpans.count { !it.isOriginalSuffix })
    }

    @Test
    fun preservesProviderTargetVariantAndRussianCaseInsteadOfForcingCanonical() {
        val nameEntry = entry(
            uid = "u1",
            orig = "云韵",
            tr = "Юньюнь",
            targetVariants = listOf("Юнь Юнь"),
            origin = TranslationOrigin.LLM,
        )
        val snap = EffectiveGlossarySnapshot(1L, "zh", "ru", 1L, listOf(nameEntry))

        val raw = "Он спас Юнь Юня, а Юнь Юнь улыбнулась."
        val s1 = raw.indexOf("Юнь Юня")
        val s2 = raw.indexOf("Юнь Юнь", s1 + 1)
        val spans = listOf(
            TranslatedTermSpan(s1, s1 + "Юнь Юня".length, "u1", "Юнь Юня"),
            TranslatedTermSpan(s2, s2 + "Юнь Юнь".length, "u1", "Юнь Юнь"),
        )

        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to spans)),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )[0]!!

        // Both are provider-observed forms; neither may be replaced by the nominative canonical.
        assertEquals(raw, resolved.plainText)
    }

    @Test
    fun underlinesEveryLiteralOccurrenceEvenWithoutStoredSpans() {
        val snap = EffectiveGlossarySnapshot(1L, "zh", "ru", 1L, listOf(entry("u1", "陈墨", "Чэнь Мо")))
        val raw = "Чэнь Мо пришёл. Потом Чэнь Мо ушёл."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )[0]!!
        assertEquals(raw, resolved.plainText)
        assertEquals(2, resolved.clickableSpans.size)
    }

    @Test
    fun underlinesAnInflectedCaseFormOfAKnownTerm() {
        val snap = EffectiveGlossarySnapshot(1L, "zh", "ru", 1L, listOf(entry("u1", "美杜莎", "Медуза")))
        val raw = "Медузы атаковали город."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )[0]!!
        assertEquals(1, resolved.clickableSpans.size)
        assertEquals("Медузы", raw.substring(resolved.clickableSpans.single().start, resolved.clickableSpans.single().end))
    }

    @Test
    fun underlinesThePluralOfALatinScriptTerm() {
        val snap = EffectiveGlossarySnapshot(1L, "ja", "es", 1L, listOf(entry("u1", "剣", "Espada")))
        val raw = "Las Espadas atacaron la aldea."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "es",
        )[0]!!
        assertEquals(1, resolved.clickableSpans.size)
        assertEquals(
            "Espadas",
            raw.substring(
                resolved.clickableSpans.single().start,
                resolved.clickableSpans.single().end,
            ),
        )
    }

    /**
     * An LLM-observed surface is correct by construction: `kot` -> `kota` scores
     * 0.75 on similarity and would be dropped as a curated variant, so the two
     * lists must not share one gate.
     */
    @Test
    fun underlinesAnObservedSurfaceWithoutTheSimilarityGate() {
        val snap = EffectiveGlossarySnapshot(
            1L,
            "en",
            "pl",
            1L,
            listOf(entry("u1", "Cat", "kot").copy(observedVariants = listOf("kota"))),
        )
        val raw = "Kota widziano w ogrodzie."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "pl",
        )[0]!!
        assertEquals(1, resolved.clickableSpans.size)
        assertEquals(raw, resolved.plainText)
        assertEquals(
            "Kota",
            raw.substring(
                resolved.clickableSpans.single().start,
                resolved.clickableSpans.single().end,
            ),
        )
    }

    /** The curated list keeps its gate: a short alignment guess still needs it. */
    @Test
    fun aCuratedVariantStillNeedsTheSimilarityGate() {
        val snap = EffectiveGlossarySnapshot(
            1L,
            "en",
            "pl",
            1L,
            listOf(entry("u1", "Cat", "kot").copy(targetVariants = listOf("kota"))),
        )
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to ("Kota widziano." to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "pl",
        )[0]!!
        assertTrue(resolved.clickableSpans.isEmpty())
    }

    @Test
    fun underlinesObservedSpellingVariantOfTheSameTerm() {
        val withVariant = entry("u1", "陈墨", "Чэнь Мо", targetVariants = listOf("Чен Мо"))
        val snap = EffectiveGlossarySnapshot(1L, "zh", "ru", 1L, listOf(withVariant))
        val raw = "Чен Мо выругался."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )[0]!!
        assertEquals(1, resolved.clickableSpans.size)
    }

    @Test
    fun replacesAnUntranslatedSourceNameLeftInTheText() {
        val snap = EffectiveGlossarySnapshot(
            1L,
            "en",
            "ru",
            1L,
            listOf(entry("u1", "Gotei 13", "Готей 13")),
        )
        val raw = "Отряд Gotei 13 прибыл в город."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )[0]!!

        assertEquals("Отряд Готей 13 прибыл в город.", resolved.plainText)
        assertEquals(resolved.plainText, resolved.renderedText)
        val span = resolved.clickableSpans.single()
        assertEquals("u1", span.termUid)
        assertEquals("Готей 13", resolved.plainText.substring(span.start, span.end))
    }

    @Test
    fun sourceReplacementKeepsOffsetMapAlignedForTts() {
        val snap = EffectiveGlossarySnapshot(
            1L,
            "en",
            "ru",
            1L,
            listOf(entry("u1", "Gotei 13", "Готей 13")),
        )
        val raw = "Отряд Gotei 13 прибыл."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.FIRST_IN_CHAPTER,
            targetLang = "ru",
        )[0]!!

        assertEquals("Отряд Готей 13 (Gotei 13) прибыл.", resolved.renderedText)
        val plainWord = resolved.plainText.indexOf("прибыл")
        val renderedWord = resolved.renderedText.indexOf("прибыл")
        assertEquals(renderedWord, resolved.offsetMap.plainToRendered(plainWord))
    }

    @Test
    fun sourceReplacementRespectsWordBoundaries() {
        val snap = EffectiveGlossarySnapshot(
            1L,
            "en",
            "ru",
            1L,
            listOf(entry("u1", "Gotei 13", "Готей 13")),
        )
        for (raw in listOf("Отряд Gotei 13th прибыл.", "Отряд AGotei 13 прибыл.")) {
            val resolved = GlossaryTextResolver.resolveChapter(
                blocks = mapOf(0 to (raw to emptyList())),
                snapshot = snap,
                showOriginalMode = ShowOriginalMode.OFF,
                targetLang = "ru",
            )[0]!!
            assertEquals(raw, resolved.plainText)
            assertTrue(resolved.clickableSpans.isEmpty())
        }
    }

    /**
     * A short name must not be widened by the stem matcher: `Юн` would otherwise
     * underline `Юный` in any sentence about a young soldier.
     */
    @Test
    fun aShortNameDoesNotUnderlineALongerWord() {
        val snap = EffectiveGlossarySnapshot(
            1L,
            "zh",
            "ru",
            1L,
            listOf(entry("u1", "云", "Юнь"), entry("u2", "云", "Юн")),
        )
        val raw = "Юный воин шёл рядом."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )[0]!!
        assertEquals(raw, resolved.plainText)
        assertTrue(resolved.clickableSpans.isEmpty(), resolved.clickableSpans.toString())
    }

    @Test
    fun sourceNameWithoutATranslationIsLeftAlone() {
        val snap = EffectiveGlossarySnapshot(
            1L,
            "en",
            "ru",
            1L,
            listOf(entry("u1", "Gotei 13", "Готей 13").copy(translation = null)),
        )
        val raw = "Отряд Gotei 13 прибыл."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )[0]!!
        assertEquals(raw, resolved.plainText)
        assertTrue(resolved.clickableSpans.isEmpty())
    }

    @Test
    fun substituteCanonicalOffLeavesTheSourceLeftoverUntouched() {
        val snap = EffectiveGlossarySnapshot(
            1L,
            "en",
            "ru",
            1L,
            listOf(entry("u1", "Gotei 13", "Готей 13")),
        )
        val raw = "Отряд Gotei 13 прибыл."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
            substituteCanonical = false,
        )[0]!!
        assertEquals(raw, resolved.plainText)
        assertEquals(raw, resolved.renderedText)
        assertTrue(resolved.clickableSpans.isEmpty())
    }

    @Test
    fun alreadyTranslatedTermIsNotReplacedTwice() {
        val snap = EffectiveGlossarySnapshot(
            1L,
            "en",
            "ru",
            1L,
            listOf(entry("u1", "Gotei 13", "Готей 13")),
        )
        val raw = "Отряд Готей 13 прибыл, а Gotei 13 остался."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )[0]!!
        assertEquals("Отряд Готей 13 прибыл, а Готей 13 остался.", resolved.plainText)
        val surfaces = resolved.clickableSpans.map {
            resolved.plainText.substring(it.start, it.end)
        }
        assertEquals(listOf("Готей 13", "Готей 13"), surfaces)
    }

    @Test
    fun lowercaseOrdinaryWordIsNotTreatedAsTheName() {
        val snap = EffectiveGlossarySnapshot(
            1L,
            "en",
            "ru",
            1L,
            listOf(
                entry("u1", "Sun", "Солнце"),
                entry("u2", "Gotei 13", "Готей 13"),
            ),
        )
        val raw = "Утром sun поднялся, а отряд Gotei 13 прибыл."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )[0]!!

        assertEquals("Утром sun поднялся, а отряд Готей 13 прибыл.", resolved.plainText)
        val span = resolved.clickableSpans.single()
        assertEquals("u2", span.termUid)
        assertEquals("Готей 13", resolved.plainText.substring(span.start, span.end))
    }

    @Test
    fun twoLetterSourceTermIsIgnored() {
        val snap = EffectiveGlossarySnapshot(
            1L,
            "en",
            "ru",
            1L,
            listOf(entry("u1", "Ak", "Ак")),
        )
        val raw = "Он увидел Ak и ушёл."
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = mapOf(0 to (raw to emptyList())),
            snapshot = snap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
        )[0]!!
        assertEquals(raw, resolved.plainText)
        assertTrue(resolved.clickableSpans.isEmpty())
    }
}
