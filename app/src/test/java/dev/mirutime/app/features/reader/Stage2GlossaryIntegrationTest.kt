package dev.mirutime.app.features.reader

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.mirutime.app.features.book.data.resolveEpubChapterTranslations
import dev.mirutime.app.features.book.data.translatedChapterHtml
import dev.mirutime.app.features.reader.data.AppReaderGlossaryPort
import dev.mirutime.app.features.reader.data.EditTermSheetRequest
import dev.mirutime.app.features.reader.data.TranslationOnlyDocuments
import dev.mirutime.app.features.reader.data.resolveAndCleanChapterBlocks
import dev.mirutime.app.features.glossary.ui.TermEditorState
import dev.mirutime.app.features.glossary.ui.extractBlockCandidatePhrases
import dev.mirutime.app.features.translation.data.CachedChapterTranslation
import dev.mirutime.app.features.translation.data.ChapterTranslation
import dev.mirutime.app.features.translation.data.ChapterTranslationStatus
import dev.mirutime.app.features.translation.data.TranslationMode
import dev.mirutime.core.text.RegexRule
import dev.mirutime.core.text.RegexRuleScope
import dev.mirutime.data.library.BookEntity
import dev.mirutime.data.library.BookWriteLocks
import dev.mirutime.data.library.ChapterSeed
import dev.mirutime.data.library.ChapterTranslationEntity
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.data.library.LibraryDatabase
import dev.mirutime.data.library.LibraryDatabaseConstructor
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.data.library.TranslationBlockEntity
import dev.mirutime.data.library.libraryBookKey
import dev.mirutime.glossary.EffectiveGlossaryEntry
import dev.mirutime.glossary.EffectiveGlossarySnapshot
import dev.mirutime.glossary.GlossaryScope
import dev.mirutime.glossary.ShowOriginalMode
import dev.mirutime.glossary.TermCategory
import dev.mirutime.glossary.TranslatedTermSpan
import dev.mirutime.glossary.TranslationOrigin
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Stage2GlossaryIntegrationTest {

    private val db: LibraryDatabase = Room.inMemoryDatabaseBuilder<LibraryDatabase>(
        factory = LibraryDatabaseConstructor::initialize,
    )
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()

    private val bookLocks = BookWriteLocks()
    private val library = LibraryRepository(
        dao = db.libraryDao(),
        bookLocks = bookLocks,
    )
    private val glossary = GlossaryRepository(
        db = db,
        libraryDao = db.libraryDao(),
        glossaryDao = db.glossaryDao(),
        bookLocks = bookLocks,
    )

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun seedBook(bookUrl: String = "https://example.com/book-stage2"): Pair<Long, String> {
        val id = library.saveBook(
            BookEntity(
                installId = "src",
                url = bookUrl,
                title = "Novel",
                author = "Author",
                coverUrl = null,
                contentType = "Novel",
                rating = 4.5,
                shelfId = "reading",
                totalChapters = 10,
                inLibrary = true,
                addedAt = 1L,
                updatedAt = 1L,
                lastReadAt = null,
                lastChapterId = null,
                lastChapterIndex = null,
                chapterListHash = null,
                lastUpdateAt = null,
                genresJson = "[]",
                originLanguage = "en",
            ),
        )
        library.replaceChapters(
            id,
            listOf(
                ChapterSeed(index = 1, url = "$bookUrl#ch1", title = "Ch 1"),
                ChapterSeed(index = 2, url = "$bookUrl#ch2", title = "Ch 2"),
            ),
            1L,
        )
        return id to libraryBookKey("src", bookUrl)
    }

    private suspend fun addTerm(
        bookId: Long,
        source: String,
        translation: String,
        category: TermCategory? = null,
    ): String {
        val book = glossary.ensureBookGlossary(bookId, "en")
        val termUid = glossary.upsertTerm(
            glossaryId = book.glossaryId,
            source = source,
            category = category,
            origin = TranslationOrigin.USER,
        )
        glossary.setPreferred(termUid, "ru", translation, TranslationOrigin.USER)
        return termUid
    }

    @Test
    fun `resolveAndCleanChapterBlocks remaps clickable spans and TTS offsets across sequential regex edits`() {
        val snapshot = EffectiveGlossarySnapshot(
            bookId = 1L,
            sourceLanguage = "en",
            targetLanguage = "ru",
            revision = 3L,
            entries = listOf(
                EffectiveGlossaryEntry(
                    termUid = "u1",
                    glossaryUid = "g1",
                    scope = GlossaryScope.BOOK,
                    layerPriority = 0,
                    canonicalOriginal = "Crimson Sect",
                    variants = emptyList(),
                    caseSensitive = false,
                    category = null,
                    translation = "Алая Секта",
                    origin = TranslationOrigin.USER,
                ),
            ),
        )
        val rules = listOf(
            RegexRule(
                id = 1L,
                pattern = "Старая вставка\\s*",
                replacement = "Новая длинная вставка ",
                description = "expand prefix",
                enabled = true,
                wholeWords = false,
                scope = RegexRuleScope.Translation,
            ),
        )
        val rawText = "Старая вставка Алая Секта открывает врата."
        val rawSpanStart = rawText.indexOf("Алая Секта")
        val rendered = resolveAndCleanChapterBlocks(
            bookUrl = "https://example.com/book",
            translations = mapOf(0 to rawText),
            termSpans = mapOf(
                0 to listOf(
                    TranslatedTermSpan(
                        start = rawSpanStart,
                        end = rawSpanStart + "Алая Секта".length,
                        termUid = "u1",
                        surfaceAtTranslation = "Алая Секта",
                    ),
                ),
            ),
            snapshot = snapshot,
            showOriginalMode = ShowOriginalMode.FIRST_IN_CHAPTER,
            targetLang = "ru",
            rules = rules,
        )

        val block = rendered.renderedBlocks[0]!!
        assertEquals("Новая длинная вставка Алая Секта открывает врата.", rendered.plainTranslations[0])
        assertEquals(
            "Новая длинная вставка Алая Секта (Crimson Sect) открывает врата.",
            block.renderedText,
        )
        val baseSpan = block.clickableSpans.first { !it.isOriginalSuffix }
        assertEquals("Алая Секта", block.renderedText.substring(baseSpan.start, baseSpan.end))

        val plainGateIndex = block.plainText.indexOf("врата")
        val renderedGateIndex = block.renderedText.indexOf("врата")
        assertEquals(renderedGateIndex, block.offsetMap.plainToRendered(plainGateIndex))
    }

    @Test
    fun `soft termSpans empty still underlines translation and keeps TTS plain text marker-free`() {
        val snapshot = EffectiveGlossarySnapshot(
            bookId = 1L,
            sourceLanguage = "en",
            targetLanguage = "ru",
            revision = 1L,
            entries = listOf(
                EffectiveGlossaryEntry(
                    termUid = "u1",
                    glossaryUid = "g1",
                    scope = GlossaryScope.BOOK,
                    layerPriority = 0,
                    canonicalOriginal = "Jade Palace",
                    variants = emptyList(),
                    caseSensitive = false,
                    category = null,
                    translation = "Нефритовый Дворец",
                    origin = TranslationOrigin.USER,
                ),
            ),
        )
        val raw = "Воин вошёл в Нефритовый Дворец вечером."
        val rendered = resolveAndCleanChapterBlocks(
            bookUrl = "https://example.com/soft-book",
            translations = mapOf(0 to raw),
            termSpans = emptyMap(),
            snapshot = snapshot,
            showOriginalMode = ShowOriginalMode.FIRST_IN_CHAPTER,
            targetLang = "ru",
            rules = emptyList(),
        )

        val block = rendered.renderedBlocks[0]!!
        // TTS reads plainText: no ShowOriginal suffix and no protocol markers.
        assertEquals(raw, rendered.plainTranslations[0])
        assertEquals(raw, block.plainText)
        assertFalse(block.plainText.contains('⟦') || block.plainText.contains('⟧'))
        // The resolver still underlines the term from the translated text.
        assertEquals(
            listOf("u1"),
            block.clickableSpans.filterNot { it.isOriginalSuffix }.map { it.termUid },
        )
        assertTrue(block.renderedText.contains("Нефритовый Дворец (Jade Palace)"))
    }

    @Test
    fun `resolveAndCleanChapterBlocks underlines stored text even without persisted spans`() {
        val bookSnap = EffectiveGlossarySnapshot(
            bookId = 1L,
            sourceLanguage = "en",
            targetLanguage = "ru",
            revision = 1L,
            entries = listOf(
                EffectiveGlossaryEntry(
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
                ),
            ),
        )
        val rendered = resolveAndCleanChapterBlocks(
            bookUrl = "https://example.com/book",
            translations = mapOf(0 to "Он сжал Ядро Духа и ушёл."),
            termSpans = emptyMap(),
            snapshot = bookSnap,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
            rules = emptyList(),
        )

        val block = rendered.renderedBlocks[0]!!
        assertEquals("Он сжал Ядро Духа и ушёл.", rendered.plainTranslations[0])
        assertEquals(listOf("u1"), block.clickableSpans.map { it.termUid })
    }

    @Test
    fun `TranslationOnlyDocuments resolves plainText without ShowOriginal suffix`() = runBlocking {
        val rawUrl = "https://example.com/tr-only"
        val (bookId, bookKey) = seedBook(rawUrl)
        val ch1 = library.chapterByIndex(bookId, 1)!!
        addTerm(bookId, "Jade Palace", "Нефритовый Дворец")
        // The reader must show the same plain text TTS reads: no `(Jade Palace)`.
        glossary.setShowOriginalMode(bookId, ShowOriginalMode.EVERY_OCCURRENCE)
        val rawTr = "Воин вошёл в Нефритовый Дворец вечером."

        library.saveChapterTranslationWithBlocks(
            translation = ChapterTranslationEntity(
                chapterId = ch1.chapterId,
                source = "en",
                target = "ru",
                provider = "GOOGLE_PA",
                model = null,
                promptHash = "p",
                sourceHash = "s",
                pipelineVersion = "reader-1",
                status = "COMPLETE",
                updatedAt = 1L,
            ),
            blocks = listOf(
                TranslationBlockEntity(
                    translationId = 0L,
                    blockIndex = 0,
                    sourceTextHash = "h0",
                    translatedText = rawTr,
                ),
            ),
        )

        val loader = TranslationOnlyDocuments(
            library = library,
            glossaryRepository = glossary,
            isGlossaryEnabled = { true },
        )
        val doc = loader.load(bookKey, 1, "en", "ru", "GOOGLE_PA")
        assertNotNull(doc)
        assertEquals(rawTr, doc!!.blocks.single().original)
        assertFalse(doc.blocks.single().original.contains("(Jade Palace)"))

        // A book switch turns resolution off; the stored text is shown as-is.
        glossary.setEnabledOverride(bookId, false)
        val disabled = loader.load(bookKey, 1, "en", "ru", "GOOGLE_PA")
        assertEquals(rawTr, disabled!!.blocks.single().original)
    }

    @Test
    fun `AppReaderGlossaryPort opens the term sheet from a tap and dismisses it`() = runBlocking {
        val rawUrl = "https://example.com/port-book"
        val (bookId, bookUrl) = seedBook(rawUrl)
        val termUid = addTerm(bookId, "Qi Condensation", "Конденсация Ци", TermCategory.RANK)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            var enabled = true
            val revisionFlag = MutableStateFlow(0L)
            val port = AppReaderGlossaryPort(
                glossaryRepository = glossary,
                libraryRepository = library,
                scope = scope,
                isGlossaryEnabled = { enabled },
                glossaryRevision = revisionFlag,
            )

            port.onTermTap(bookUrl, "$rawUrl#ch1", termUid, "Конденсация Ци")
            val tapReq = port.activeSheet.value as? EditTermSheetRequest.FromTap
            assertNotNull(tapReq)
            assertEquals(termUid, tapReq!!.termUid)

            port.dismissSheet()
            assertNull(port.activeSheet.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `AppReaderGlossaryPort opens the term sheet from a selection and respects the toggle`() = runBlocking {
        val rawUrl = "https://example.com/selection-book"
        val (_, bookUrl) = seedBook(rawUrl)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            var enabled = true
            val port = AppReaderGlossaryPort(
                glossaryRepository = glossary,
                libraryRepository = library,
                scope = scope,
                isGlossaryEnabled = { enabled },
                glossaryRevision = MutableStateFlow(0L),
            )

            port.onAddSelectionToGlossary(
                bookUrl = bookUrl,
                originalBlockText = "Young master Lin Feng entered Azure Cloud Sect.",
                isTranslated = true,
                selectedText = "Линь Фэн",
            )
            val selection = port.activeSheet.value as? EditTermSheetRequest.FromSelection
            assertNotNull(selection)
            assertEquals(bookUrl, selection!!.bookUrl)
            assertEquals("Линь Фэн", selection.selectedText)
            assertTrue(selection.isTranslated)
            assertEquals("Young master Lin Feng entered Azure Cloud Sect.", selection.originalBlockText)

            port.dismissSheet()
            assertNull(port.activeSheet.value)

            enabled = false
            port.onAddSelectionToGlossary(
                bookUrl = bookUrl,
                originalBlockText = null,
                isTranslated = false,
                selectedText = "Lin Feng",
            )
            assertNull(port.activeSheet.value)

            val candidates = extractBlockCandidatePhrases(
                "Young master Lin Feng entered Azure Cloud Sect.",
                "en",
            )
            assertTrue(candidates.contains("Lin Feng"))
            assertTrue(candidates.contains("Azure Cloud Sect"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `selection editor creates the book glossary only on save`() = runBlocking {
        val (bookId, _) = seedBook("https://example.com/selection-editor")
        assertNull(glossary.glossaryForBook(bookId))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            suspend fun save(translation: String) {
                val closed = CompletableDeferred<Unit>()
                val state = TermEditorState(
                    repo = glossary,
                    scope = scope,
                    bookId = bookId,
                    targetLang = "ru",
                    termUid = null,
                    createGlossaryId = null,
                    initial = null,
                    initialSource = "Lin Feng",
                    initialTranslation = translation,
                    createSourceLanguage = "en",
                    onClose = { closed.complete(Unit) },
                )
                assertTrue("editor should be savable", state.canSave)
                state.save()
                withTimeout(5_000) {
                    while (state.busy) delay(10)
                }
                assertFalse("save failed for $translation", state.failed)
                assertTrue("editor should close after save", closed.isCompleted)
            }

            save("Линь Фэн")
            val bookGlossary = glossary.glossaryForBook(bookId)
            assertNotNull(bookGlossary)
            assertEquals("en", bookGlossary!!.sourceLanguage)
            val terms = glossary.termsForGlossary(bookGlossary.glossaryId, "ru")
            assertEquals(1, terms.size)
            assertEquals("Lin Feng", terms.single().term.canonicalOriginal)
            assertEquals("Линь Фэн", terms.single().preferred)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `ignored book term leaves the snapshot so the renderer neither substitutes nor underlines it`() = runBlocking {
        val rawUrl = "https://example.com/ignored-term"
        val (bookId, _) = seedBook(rawUrl)
        val termUid = addTerm(bookId, "Iron Sword", "Железный Меч")

        assertTrue(glossary.buildEffectiveSnapshot(bookId, "ru").byUid.containsKey(termUid))
        glossary.setIgnored(termUid, true)
        val snapshot = glossary.buildEffectiveSnapshot(bookId, "ru")
        assertFalse(snapshot.byUid.containsKey(termUid))

        val raw = "Он достал Железный Меч."
        val rendered = resolveAndCleanChapterBlocks(
            bookUrl = rawUrl,
            translations = mapOf(0 to raw),
            termSpans = mapOf(
                0 to listOf(
                    TranslatedTermSpan(
                        start = raw.indexOf("Железный Меч"),
                        end = raw.indexOf("Железный Меч") + "Железный Меч".length,
                        termUid = termUid,
                        surfaceAtTranslation = "Железный Меч",
                    ),
                ),
            ),
            snapshot = snapshot,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = "ru",
            rules = emptyList(),
        )
        assertEquals(raw, rendered.plainTranslations[0])
        assertTrue(rendered.renderedBlocks.isEmpty())
    }

    @Test
    fun `resolveEpubChapterTranslations falls back on stale L1 configKey and applies regex once without ShowOriginal`() = runBlocking {
        val rawUrl = "https://example.com/epub-book"
        val chapterUrl = "$rawUrl#ch1"
        val (bookId, bookUrl) = seedBook(rawUrl)
        val html = "<p>First line.</p>"
        addTerm(bookId, "Azure Dragon", "Лазурный Дракон")
        // ShowOriginal is a reader preference; EPUB keeps the plain text.
        glossary.setShowOriginalMode(bookId, ShowOriginalMode.EVERY_OCCURRENCE)

        val l2Raw = "Лазурный Дракон нанёс удар [TAG]."
        val resolved = resolveEpubChapterTranslations(
            bookUrl = bookUrl,
            chapterUrl = chapterUrl,
            html = html,
            mode = TranslationMode(source = "en", target = "ru", provider = ProviderId.GOOGLE_PA.name),
            prompt = PromptSpec("custom prompt"),
            liveEntry = ChapterTranslation(
                status = ChapterTranslationStatus.Ready,
                translations = mapOf(0 to "Старый неверный перевод"),
                configKey = "stale-config-key",
                bookUrl = bookUrl,
            ),
            loadCachedWithSpans = { _ ->
                CachedChapterTranslation(translations = mapOf(0 to l2Raw))
            },
            libraryRepository = library,
            glossaryRepository = glossary,
            isGlossaryEnabled = true,
        )

        assertNotNull(resolved)
        // Regex rules are NOT executed inside resolveEpubChapterTranslations:
        assertEquals(l2Raw, resolved!![0])

        val nonIdempotentRules = listOf(
            RegexRule(
                id = 10L,
                pattern = "\\[TAG\\]",
                replacement = "[TAG-1]",
                description = "non-idempotent test rule",
                enabled = true,
                wholeWords = false,
                scope = RegexRuleScope.Translation,
            ),
        )
        val outHtml = translatedChapterHtml(
            html = html,
            chapterUrl = chapterUrl,
            translations = resolved,
            rules = nonIdempotentRules,
        )
        assertTrue(outHtml.contains("Лазурный Дракон нанёс удар [TAG-1]."))
        assertFalse(outHtml.contains("[TAG-1]-1"))
        assertFalse(outHtml.contains("(Azure Dragon)"))
        assertFalse(outHtml.contains("⟪"))

        // Reader plain text and EPUB export agree: the suffix is render-only.
        val readerPlain = resolveAndCleanChapterBlocks(
            bookUrl = bookUrl,
            translations = mapOf(0 to l2Raw),
            termSpans = emptyMap(),
            snapshot = glossary.buildEffectiveSnapshot(bookId, "ru"),
            showOriginalMode = ShowOriginalMode.EVERY_OCCURRENCE,
            targetLang = "ru",
            rules = nonIdempotentRules,
        ).plainTranslations[0]
        assertEquals("Лазурный Дракон нанёс удар [TAG-1].", readerPlain)
    }

    @Test
    fun `a book-level override disables EPUB replacement`() = runBlocking {
        val rawUrl = "https://example.com/epub-disable"
        val chapterUrl = "$rawUrl#ch1"
        val (bookId, bookUrl) = seedBook(rawUrl)
        val html = "<p>Welcome to Sky Sect.</p>"
        addTerm(bookId, "Sky Sect", "Небесная Секта")

        val mode = TranslationMode(source = "en", target = "ru", provider = "GOOGLE_PA")
        val l2 = mapOf(0 to "Добро пожаловать в Небесную Секту.")

        assertTrue(glossary.isGlossaryEnabledForBook(bookId))
        glossary.setEnabledOverride(bookId, false)
        assertFalse(glossary.isGlossaryEnabledForBook(bookId))

        val resolved = resolveEpubChapterTranslations(
            bookUrl = bookUrl,
            chapterUrl = chapterUrl,
            html = html,
            mode = mode,
            prompt = null,
            liveEntry = null,
            loadCachedWithSpans = { CachedChapterTranslation(translations = l2) },
            libraryRepository = library,
            glossaryRepository = glossary,
            isGlossaryEnabled = true,
        )
        assertEquals(l2, resolved)
    }
}
