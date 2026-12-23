package dev.mirutime.app.features.translation.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.mirutime.app.features.translation.domain.ChapterTranslationResult
import dev.mirutime.app.features.translation.domain.MetadataRequest
import dev.mirutime.app.features.translation.domain.MetadataTranslationResult
import dev.mirutime.app.features.translation.domain.TranslationEngine
import dev.mirutime.app.features.translation.domain.TranslationRequest
import dev.mirutime.core.api.Outcome
import dev.mirutime.data.library.BookEntity
import dev.mirutime.data.library.BookWriteLocks
import dev.mirutime.data.library.ChapterSeed
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.data.library.LibraryDatabase
import dev.mirutime.data.library.LibraryDatabaseConstructor
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.data.library.libraryBookKey
import dev.mirutime.glossary.TermCategory
import dev.mirutime.glossary.TranslatedTermSpan
import dev.mirutime.glossary.TranslationOrigin
import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationError
import dev.mirutime.translator.TranslationRevision
import dev.mirutime.translator.TranslationUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GlossaryTranslationCoordinatorTest {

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

    private suspend fun seedBookWithChapter(
        url: String = "https://ex.test/novel",
        chapterUrl: String = "https://ex.test/novel/ch1",
    ): Triple<Long, Long, String> {
        val bookId = library.saveBook(
            BookEntity(
                installId = "src",
                url = url,
                title = "Test Novel",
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
            ),
        )
        val chId = library.replaceChapters(
            bookId,
            listOf(ChapterSeed(1, chapterUrl, "Chapter 1")),
            1L,
        ).single().chapterId
        return Triple(bookId, chId, libraryBookKey("src", url))
    }

    private suspend fun seedTerm(
        bookId: Long,
        original: String,
        translation: String,
        caseSensitive: Boolean = false,
        category: TermCategory? = null,
        gender: String? = null,
    ): String {
        val glossaryRow = glossary.ensureBookGlossary(bookId, "en")
        val uid = glossary.upsertTerm(
            glossaryId = glossaryRow.glossaryId,
            source = original,
            category = category,
            gender = gender,
            caseSensitive = caseSensitive,
            origin = TranslationOrigin.USER,
        )
        glossary.setPreferred(uid, "ru", translation, TranslationOrigin.USER)
        return uid
    }

    private fun baseRequest(
        bookKey: String,
        bookId: Long,
        chapterUrl: String = "https://ex.test/novel/ch1",
        provider: ProviderId = ProviderId.GEMINI,
        prompt: PromptSpec? = null,
        units: List<TranslationUnit>,
        hash: String = "sha-ch1",
    ) = TranslationRequest(
        bookId = bookKey.hashCode().toLong(),
        bookUrl = bookKey,
        chapterUrl = chapterUrl,
        units = units,
        source = LanguageCode.parse("en"),
        target = LanguageCode.parse("ru"),
        provider = provider,
        prompt = prompt,
        revision = TranslationRevision(sourceHash = hash, pipelineVersion = "reader-1"),
        canonicalBookId = bookId,
    )

    private class RecordingEngine(
        private val onChapter: suspend (TranslationRequest) -> Outcome<ChapterTranslationResult>,
    ) : TranslationEngine {
        val requests = mutableListOf<TranslationRequest>()

        override suspend fun translateChapter(
            request: TranslationRequest,
        ): Outcome<ChapterTranslationResult> {
            requests += request
            return onChapter(request)
        }

        override suspend fun translateMetadata(
            request: MetadataRequest,
        ): Outcome<MetadataTranslationResult> =
            Outcome.Err(TranslationError.InvalidRequest(null, "unused"))
    }

    @Test
    fun `disabled flag acts as pure passthrough without glossary or appendix`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        seedTerm(bookId, "Lin Dong", "Линь Дун")

        val engine = RecordingEngine { req ->
            Outcome.Ok(
                ChapterTranslationResult(
                    translations = req.units.associate { it.id.toInt() to "out:${it.text}" },
                    provider = req.provider,
                    model = "gemini-test",
                ),
            )
        }
        val coordinator = GlossaryTranslationCoordinator(
            delegate = engine,
            library = library,
            glossaryRepository = glossary,
            isEnabled = { false },
        )

        val request = baseRequest(
            bookKey = bookKey,
            bookId = bookId,
            units = listOf(TranslationUnit("1", "Lin Dong walked forward.")),
        )
        val result = coordinator.translateChapter(request) as Outcome.Ok
        val sent = engine.requests.single()
        assertFalse(sent.units.single().text.contains("⟦"))
        assertNull(sent.prompt?.ephemeralAppendix)
        assertTrue(result.value.termSpans.isEmpty())
    }

    @Test
    fun `enabled LLM translation adds the soft glossary without mutating caller promptHash`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        seedTerm(bookId, "Azure Dragon", "Лазурный Дракон")
        seedTerm(bookId, "Star Lotus", "Звёздный Лотос")

        val engine = RecordingEngine { req ->
            Outcome.Ok(
                ChapterTranslationResult(
                    translations = req.units.associate { unit ->
                        val text = unit.text
                            .replace("Azure Dragon", "Лазурный Дракон")
                            .replace("Star Lotus", "Звёздный Лотос")
                        unit.id.toInt() to text
                    },
                    provider = req.provider,
                    model = "gemini-3.5-flash-lite",
                ),
            )
        }
        val coordinator = GlossaryTranslationCoordinator(
            delegate = engine,
            library = library,
            glossaryRepository = glossary,
            isEnabled = { true },
            isLearningEnabled = { false },
            modelForProvider = { "gemini-3.5-flash-lite" },
        )

        val callerPrompt = PromptSpec(text = "Custom {source_language} to {target_language}", version = "v1")
        val beforeHash = ChapterTranslationPlanner.promptHash(callerPrompt)
        val request = baseRequest(
            bookKey = bookKey,
            bookId = bookId,
            prompt = callerPrompt,
            units = listOf(TranslationUnit("1", "Azure Dragon holds Star Lotus")),
        )

        val result = (coordinator.translateChapter(request) as Outcome.Ok).value
        assertEquals(beforeHash, ChapterTranslationPlanner.promptHash(request.prompt))
        assertNull(request.prompt?.ephemeralAppendix)

        val sent = engine.requests.single()
        assertEquals("Azure Dragon holds Star Lotus", sent.units.single().text)
        val appendix = sent.prompt?.ephemeralAppendix
        assertNotNull(appendix)
        assertTrue(
            appendix!!.startsWith("The glossary below lists preferred target-language renderings"),
        )
        assertTrue(appendix.contains("Glossary: Azure Dragon=Лазурный Дракон; Star Lotus=Звёздный Лотос"))
        assertFalse(appendix.contains('⟦') || appendix.contains('⟧'))
        assertFalse(sent.prompt.extractTerms)

        assertEquals("Лазурный Дракон holds Звёздный Лотос", result.translations[1])
        assertTrue(result.termSpans.isEmpty())
        assertTrue(result.extraction == null)
    }

    @Test
    fun `soft glossary hints only terms that occur and adds gender badges`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        seedTerm(bookId, "Azure Dragon", "Лазурный Дракон", gender = " F ")
        seedTerm(bookId, "Star Lotus", "Звёздный Лотос")
        seedTerm(bookId, "Unused Blade", "Неиспользованный Клинок")

        val engine = RecordingEngine { req ->
            Outcome.Ok(
                ChapterTranslationResult(
                    translations = req.units.associate { it.id.toInt() to "out:${it.text}" },
                    provider = req.provider,
                    model = "gemini-test",
                ),
            )
        }
        val coordinator = GlossaryTranslationCoordinator(
            delegate = engine,
            library = library,
            glossaryRepository = glossary,
            isEnabled = { true },
            isLearningEnabled = { false },
        )
        coordinator.translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                units = listOf(
                    TranslationUnit("1", "Star Lotus bloomed."),
                    TranslationUnit("2", "Azure Dragon arrived. Star Lotus left."),
                ),
            ),
        )

        val sent = engine.requests.single()
        assertEquals("Star Lotus bloomed.", sent.units[0].text)
        assertEquals("Azure Dragon arrived. Star Lotus left.", sent.units[1].text)
        val appendix = sent.prompt?.ephemeralAppendix
        assertNotNull(appendix)
        assertTrue(appendix!!.contains("Glossary: Star Lotus=Звёздный Лотос; Azure Dragon=Лазурный Дракон (f)"))
        assertFalse(appendix.contains("Unused Blade"))
        assertFalse(appendix.contains('⟦') || appendix.contains('⟧'))
        assertFalse(sent.units.any { '⟦' in it.text || '⟧' in it.text })
        assertFalse(sent.prompt.extractTerms)
    }

    @Test
    fun `soft glossary caps hints at 32 terms`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        repeat(33) { i -> seedTerm(bookId, "Term $i", "Термин $i") }
        val engine = RecordingEngine { req ->
            Outcome.Ok(
                ChapterTranslationResult(
                    translations = req.units.associate { it.id.toInt() to "out:${it.text}" },
                    provider = req.provider,
                    model = "gemini-test",
                ),
            )
        }
        val coordinator = GlossaryTranslationCoordinator(
            delegate = engine,
            library = library,
            glossaryRepository = glossary,
            isEnabled = { true },
            isLearningEnabled = { false },
        )
        coordinator.translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                units = listOf(
                    TranslationUnit("1", (0 until 33).joinToString(" ") { "Term $it" }),
                ),
            ),
        )

        val appendix = engine.requests.single().prompt?.ephemeralAppendix
        assertNotNull(appendix)
        val listed = appendix!!.substringAfter("Glossary: ").split("; ")
        assertEquals(32, listed.size)
        assertTrue(listed.first() == "Term 0=Термин 0")
        assertTrue(listed.last() == "Term 31=Термин 31")
        assertFalse("Term 32=Термин 32" in appendix)
    }

    @Test
    fun `non-LLM provider passes the request through untouched`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        seedTerm(bookId, "Jade Palace", "Нефритовый Дворец")

        val engine = RecordingEngine { req ->
            Outcome.Ok(
                ChapterTranslationResult(
                    translations = mapOf(
                        1 to req.units.single().text.replace("Jade Palace", "Нефритовый Дворец"),
                    ),
                    provider = req.provider,
                    model = null,
                ),
            )
        }
        val coordinator = GlossaryTranslationCoordinator(
            delegate = engine,
            library = library,
            glossaryRepository = glossary,
            isEnabled = { true },
        )

        val result = (
            coordinator.translateChapter(
                baseRequest(
                    bookKey = bookKey,
                    bookId = bookId,
                    provider = ProviderId.GOOGLE_PA,
                    units = listOf(TranslationUnit("1", "Enter Jade Palace")),
                ),
            ) as Outcome.Ok
        ).value

        val sent = engine.requests.single()
        assertNull(sent.prompt)
        assertEquals("Enter Jade Palace", sent.units.single().text)
        assertEquals("Enter Нефритовый Дворец", result.translations[1])
        assertTrue(result.termSpans.isEmpty())
        assertNull(result.extraction)
    }

    @Test
    fun `literal double-square bracket source text is preserved verbatim`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        seedTerm(bookId, "Status", "Статус")

        val engine = RecordingEngine { req ->
            Outcome.Ok(
                ChapterTranslationResult(
                    translations = mapOf(
                        1 to req.units.single().text.replace("Status", "Статус"),
                    ),
                    provider = req.provider,
                    model = "gemini-test",
                ),
            )
        }
        val coordinator = GlossaryTranslationCoordinator(
            delegate = engine,
            library = library,
            glossaryRepository = glossary,
            isEnabled = { true },
            isLearningEnabled = { false },
        )

        val result = (
            coordinator.translateChapter(
                baseRequest(
                    bookKey = bookKey,
                    bookId = bookId,
                    provider = ProviderId.GEMINI,
                    units = listOf(TranslationUnit("1", "⟦Status⟧: Level 5")),
                ),
            ) as Outcome.Ok
        ).value

        val sent = engine.requests.single()
        // LLM path: literal author brackets in the unit survive untouched.
        assertEquals("⟦Status⟧: Level 5", sent.units.single().text)
        assertEquals("⟦Статус⟧: Level 5", result.translations[1])
        val appendix = sent.prompt?.ephemeralAppendix
        assertNotNull(appendix)
        assertTrue(appendix!!.contains("Glossary: Status=Статус"))
        assertFalse(appendix.contains('⟦') || appendix.contains('⟧'))
        assertFalse(appendix.contains("anchor"))
        assertTrue(result.termSpans.isEmpty())
    }

    @Test
    fun `RoomTranslationCache persists blocks without term spans while L1 keeps the in-memory span`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        val termUid = seedTerm(bookId, "Spirit Stone", "Камень Духа")

        val cache = RoomTranslationCache(library)
        val span = TranslatedTermSpan(
            start = 6,
            end = 17,
            termUid = termUid,
            surfaceAtTranslation = "Камень Духа",
        )
        val req = baseRequest(
            bookKey = bookKey,
            bookId = bookId,
            provider = ProviderId.OPENAI,
            units = listOf(TranslationUnit("1", "Hold Spirit Stone")),
        )
        val controller = TranslationController(
            engine = RecordingEngine {
                Outcome.Ok(
                    ChapterTranslationResult(
                        translations = mapOf(1 to "Держи Камень Духа"),
                        provider = ProviderId.OPENAI,
                        model = "gpt-4o",
                        termSpans = mapOf(1 to listOf(span)),
                    ),
                )
            },
            scope = this,
            cache = cache,
        )

        assertTrue(controller.submit(req))
        val live = withContext(Dispatchers.Default) {
            withTimeout(5_000) {
                controller.state.first { it[req.chapterUrl]?.status == ChapterTranslationStatus.Ready }
            }
        }[req.chapterUrl]
        assertEquals(ChapterTranslationStatus.Ready, live?.status)
        assertEquals(listOf(span), live?.termSpans?.get(1))

        val loadedFromDisk = withContext(Dispatchers.Default) {
            var loaded: CachedChapterTranslation? = cache.loadWithSpans(req)
            var attempts = 0
            while (loaded == null && attempts < 50) {
                kotlinx.coroutines.delay(20)
                loaded = cache.loadWithSpans(req)
                attempts++
            }
            loaded
        }
        assertNotNull(loadedFromDisk)
        assertEquals("Держи Камень Духа", loadedFromDisk?.translations?.get(1))
        // Spans are display-time hints; the resolver re-matches the stored text.
        assertTrue(loadedFromDisk?.termSpans.orEmpty().isEmpty())

        val blocks = library.translationBlocks(
            library.latestCompleteChapterTranslation(
                chapterId = library.chapterByUrl(bookId, req.chapterUrl)!!.chapterId,
                source = "en",
                target = "ru",
                provider = ProviderId.OPENAI.name,
            )!!.translationId,
        )
    }

    @Test
    fun `TranslationController forget during in-flight translation persists nothing`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        seedTerm(bookId, "Dao", "Дао")

        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val cache = RoomTranslationCache(library)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = TranslationController(
            engine = RecordingEngine {
                started.complete(Unit)
                gate.await()
                Outcome.Ok(
                    ChapterTranslationResult(
                        translations = mapOf(1 to "Истинное Дао"),
                        provider = ProviderId.GEMINI,
                        model = "gemini",
                    ),
                )
            },
            scope = CoroutineScope(dispatcher),
            cache = cache,
        )

        val req = baseRequest(
            bookKey = bookKey,
            bookId = bookId,
            units = listOf(TranslationUnit("1", "True Dao")),
        )
        controller.submit(req)
        runCurrent()
        started.await()

        controller.forget(listOf(req.chapterUrl))
        gate.complete(Unit)
        advanceUntilIdle()

        assertNull(cache.loadWithSpans(req))
    }

    @Test
    fun `translation never spends a hidden provider call on untranslated candidates`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        seedTerm(bookId, "Cao Xing", "Цао Син")

        val engine = RecordingEngine { req ->
            Outcome.Ok(
                ChapterTranslationResult(
                    translations = req.units.associate { it.id.toInt() to "out:${it.text}" },
                    provider = req.provider,
                    model = null,
                ),
            )
        }
        val coordinator = GlossaryTranslationCoordinator(
            delegate = engine,
            library = library,
            glossaryRepository = glossary,
            isEnabled = { true },
        )
        coordinator.translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                provider = ProviderId.GOOGLE_FREE,
                units = listOf(TranslationUnit("1", "Cao Xing walked forward.")),
            ),
        )
        assertEquals(1, engine.requests.size)
        assertFalse(engine.requests.single().chapterUrl.startsWith("glossary-bootstrap:"))
    }

    // --- LLM term extraction ---------------------------------------------------

    private fun termsEngine(
        translated: Map<String, String> = mapOf("1" to "Сяо Янь вошёл в зал."),
        termsJson: String?,
        model: String? = "gemini-test",
    ) = RecordingEngine { req ->
        val values = req.units.map { it.id }.toList()
        Outcome.Ok(
            ChapterTranslationResult(
                translations = values.associate { id ->
                    id.toInt() to (translated[id] ?: "out:$id")
                },
                provider = req.provider,
                model = model,
                termsJson = termsJson,
            ),
        )
    }

    private fun llmCoordinator(
        engine: TranslationEngine,
        learning: Boolean = true,
        modelForProvider: (ProviderId) -> String? = ::defaultModelNameForProvider,
    ) = GlossaryTranslationCoordinator(
        delegate = engine,
        library = library,
        glossaryRepository = glossary,
        isEnabled = { true },
        isLearningEnabled = { learning },
        modelForProvider = modelForProvider,
    )

    @Test
    fun `LLM extraction works on chapter one with an empty glossary`() = runTest {
        val (bookId, chapterId, bookKey) = seedBookWithChapter()
        val engine = termsEngine(
            termsJson = """[{"s":"Xiao Yan","t":"Сяо Янь","c":"char"}]""",
        )

        val result = (
            llmCoordinator(engine).translateChapter(
                baseRequest(
                    bookKey = bookKey,
                    bookId = bookId,
                    units = listOf(TranslationUnit("1", "Xiao Yan entered the hall.")),
                ),
            ) as Outcome.Ok
        ).value

        val sent = engine.requests.single()
        assertFalse(sent.units.single().text.contains("⟦"))
        val appendix = sent.prompt?.ephemeralAppendix
        assertNotNull(appendix)
        assertTrue(appendix!!.contains("terms"))
        assertEquals("Сяо Янь вошёл в зал.", result.translations[1])

        val snapshot = glossary.buildEffectiveSnapshot(bookId, "ru")
        assertEquals(listOf("Xiao Yan"), snapshot.entries.map { it.canonicalOriginal })
        assertEquals("Сяо Янь", snapshot.entries.single().translation)
        assertTrue(
            glossary.isExtracted(chapterId, "sha-ch1", ProviderId.GEMINI.name, "gemini-test", "ru"),
        )
    }

    @Test
    fun `non-LLM provider never extracts terms`() = runTest {
        val (bookId, chapterId, bookKey) = seedBookWithChapter()
        val engine = termsEngine(termsJson = """[{"s":"Xiao Yan","t":"Сяо Янь"}]""")

        llmCoordinator(engine).translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                provider = ProviderId.GOOGLE_PA,
                units = listOf(TranslationUnit("1", "Xiao Yan entered the hall.")),
            ),
        )

        assertNull(engine.requests.single().prompt)
        assertEquals(0, glossary.activeTermCountForBook(bookId))
        assertFalse(glossary.isExtracted(chapterId, "sha-ch1", ProviderId.GOOGLE_PA.name, "gemini-test", "ru"))
    }

    @Test
    fun `llmGlossaryLearning off keeps the request and the glossary untouched`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        val engine = termsEngine(termsJson = """[{"s":"Xiao Yan","t":"Сяо Янь"}]""")

        llmCoordinator(engine, learning = false).translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                units = listOf(TranslationUnit("1", "Xiao Yan entered the hall.")),
            ),
        )

        assertNull(engine.requests.single().prompt)
        assertEquals(0, glossary.activeTermCountForBook(bookId))
    }

    @Test
    fun `terms that do not occur in the chapter are rejected`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        val engine = termsEngine(
            translated = mapOf("1" to "Сяо Янь вошёл в зал."),
            termsJson = """[
                {"s":"Ghost Name","t":"Сяо Янь"},
                {"s":"Xiao Yan","t":"Призрак"},
                {"s":"Xiao Yan","t":"Сяо Янь","c":"char"},
                {"s":"Xiao Yan","t":"Сяо Янь","c":"nonsense"}
            ]""",
        )

        llmCoordinator(engine).translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                units = listOf(TranslationUnit("1", "Xiao Yan entered the hall.")),
            ),
        )

        val entries = glossary.buildEffectiveSnapshot(bookId, "ru").entries
        assertEquals(1, entries.size)
        assertEquals("Сяо Янь", entries.single().translation)
        assertEquals(TermCategory.CHARACTER, entries.single().category)
    }

    @Test
    fun `underscore-joined names are normalized and accepted`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        val engine = termsEngine(
            translated = mapOf("1" to "Готей 13 охраняет Сообщество душ."),
            termsJson = """[{"s":"Gotei_13","t":"Готей_13","c":"org"}]""",
        )

        llmCoordinator(engine).translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                units = listOf(TranslationUnit("1", "Gotei 13 guards the Soul Society.")),
            ),
        )

        val entry = glossary.buildEffectiveSnapshot(bookId, "ru").entries.single()
        assertEquals("Gotei 13", entry.canonicalOriginal)
        assertEquals("Готей 13", entry.translation)
    }

    @Test
    fun `a name left untranslated in the chapter supplies the translation`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        val engine = termsEngine(
            translated = mapOf("1" to "Отряд Gotei 13 вышел в патруль."),
            termsJson = """[{"s":"Gotei 13","t":"Готей 13","c":"org"}]""",
        )

        llmCoordinator(engine).translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                units = listOf(TranslationUnit("1", "Gotei 13 patrols tonight.")),
            ),
        )

        val entry = glossary.buildEffectiveSnapshot(bookId, "ru").entries.single()
        assertEquals("Gotei 13", entry.canonicalOriginal)
        assertEquals("Готей 13", entry.translation)
    }

    @Test
    fun `a rejected untranslated duplicate is not counted as left untranslated`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        val engine = termsEngine(
            translated = mapOf("1" to "Отряд Gotei 13 вышел в патруль."),
            termsJson = """[
                {"s":"Gotei 13","t":"Готей 13","c":"org"},
                {"s":"Gotei 13","t":"Готей 14","c":"org"}
            ]""",
        )

        val result = (
            llmCoordinator(engine).translateChapter(
                baseRequest(
                    bookKey = bookKey,
                    bookId = bookId,
                    units = listOf(TranslationUnit("1", "Gotei 13 patrols tonight.")),
                ),
            ) as Outcome.Ok
        ).value

        assertEquals(1, result.extraction?.accepted)
        assertEquals(1, result.extraction?.leftUntranslated)
        val entry = glossary.buildEffectiveSnapshot(bookId, "ru").entries.single()
        assertEquals("Готей 13", entry.translation)
    }

    @Test
    fun `a term neither translated nor left untranslated is still rejected`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        val engine = termsEngine(
            translated = mapOf("1" to "Сяо Янь вошёл в зал."),
            termsJson = """[{"s":"Gotei 13","t":"Готей 13","c":"org"}]""",
        )

        llmCoordinator(engine).translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                units = listOf(TranslationUnit("1", "Gotei 13 patrols tonight.")),
            ),
        )

        assertEquals(0, glossary.activeTermCountForBook(bookId))
    }

    @Test
    fun `an extracted term never overwrites a user preferred translation`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        seedTerm(bookId, "Xiao Yan", "Сяо Янь", caseSensitive = true)
        val engine = termsEngine(
            translated = mapOf("1" to "Сяо Яня увидели в зале."),
            termsJson = """[{"s":"Xiao Yan","t":"Сяо Яня","c":"char"}]""",
        )

        llmCoordinator(engine).translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                units = listOf(TranslationUnit("1", "Xiao Yan entered the hall.")),
            ),
        )

        val entry = glossary.buildEffectiveSnapshot(bookId, "ru").entries
            .single { it.canonicalOriginal == "Xiao Yan" }
        assertEquals("Сяо Янь", entry.translation)
        assertTrue("Сяо Яня" in entry.observedVariants)
    }

    @Test
    fun `duplicate extracted sources collapse into one term`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        val engine = termsEngine(
            translated = mapOf("1" to "Сяо Янь и Сяо Яня."),
            termsJson = """[
                {"s":"Xiao Yan","t":"Сяо Янь"},
                {"s":"xiao yan","t":"Сяо Яня"}
            ]""",
        )

        llmCoordinator(engine).translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                units = listOf(TranslationUnit("1", "Xiao Yan and Xiao Yan.")),
            ),
        )

        assertEquals(1, glossary.activeTermCountForBook(bookId))
    }

    @Test
    fun `garbled or missing terms never fail the chapter`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        for (terms in listOf(null, "not-json", """{"s":"Xiao Yan","t":"Сяо Янь"}""", "[]")) {
            val engine = termsEngine(termsJson = terms)

            val result = llmCoordinator(engine).translateChapter(
                baseRequest(
                    bookKey = bookKey,
                    bookId = bookId,
                    units = listOf(TranslationUnit("1", "Xiao Yan entered the hall.")),
                ),
            )

            assertTrue(result is Outcome.Ok)
            assertEquals("Сяо Янь вошёл в зал.", (result as Outcome.Ok).value.translations[1])
            assertEquals(0, glossary.activeTermCountForBook(bookId))
        }
    }

    @Test
    fun `extraction appendix alone carries the field contract and the few-shot examples`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        val engine = termsEngine(termsJson = "[]")

        llmCoordinator(engine).translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                units = listOf(TranslationUnit("1", "Aizen drew his blade.")),
            ),
        )

        val appendix = engine.requests.single().prompt?.ephemeralAppendix
        // No glossary terms and no anchors: the appendix is exactly the extraction block.
        assertEquals(EXTRACTION_APPENDIX, appendix)
        assertTrue(appendix!!.contains("\"g\""))
        assertTrue(appendix.contains("char|place|org|rank|item|skill|concept|other"))
        assertTrue(appendix.contains("Good: "))
        assertTrue(appendix.contains("Bad: "))
        // `t` is a dictionary form: an inflected or plural surface seen in one
        // sentence must not become the term's stored translation.
        assertTrue(appendix.contains("dictionary form"))
        assertTrue(appendix.contains("\"v\""))
        // No book-specific examples: placeholders only, so nothing leaks and no
        // target language is implied by the sample values.
        assertTrue(appendix.contains("<source term>"))
        assertFalse(appendix.contains("Айзен"))
        assertTrue(appendix.contains("CJK"))
        assertTrue(appendix.contains("never invent a gender"))
        assertFalse(appendix.contains("mandatory"))
    }

    @Test
    fun `custom prompt keeps its hash while the appendix follows the glossary hints`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        seedTerm(bookId, "Aizen", "Айзен")
        val engine = termsEngine(
            translated = mapOf("1" to "Айзен обнажил клинок."),
            termsJson = null,
        )
        val callerPrompt = PromptSpec(text = "Custom {source_language} to {target_language}", version = "v1")
        val beforeHash = ChapterTranslationPlanner.promptHash(callerPrompt)

        llmCoordinator(engine).translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                prompt = callerPrompt,
                units = listOf(TranslationUnit("1", "Aizen drew his blade.")),
            ),
        )

        val sent = engine.requests.single()
        assertNotNull(sent.prompt)
        assertEquals(callerPrompt.text, sent.prompt?.text)
        assertEquals(beforeHash, ChapterTranslationPlanner.promptHash(sent.prompt))
        assertNull(callerPrompt.ephemeralAppendix)
        val appendix = sent.prompt?.ephemeralAppendix!!
        assertTrue(appendix.startsWith("The glossary below lists preferred target-language renderings"))
        assertTrue(appendix.contains("Glossary: Aizen=Айзен"))
        assertTrue(appendix.contains("\n\n$EXTRACTION_APPENDIX"))
        assertTrue(appendix.endsWith(EXTRACTION_APPENDIX))
        assertFalse(appendix.contains('⟦') || appendix.contains('⟧'))
    }

    @Test
    fun `model gender is stored for a character, dropped for a place, and optional`() = runTest {
        val (bookId, _, bookKey) = seedBookWithChapter()
        val engine = termsEngine(
            translated = mapOf("1" to "Айзен и Рукия встретили Зангецу в Каракуре."),
            termsJson = """[
                {"s":"Aizen","t":"Айзен","c":"char","g":"m"},
                {"s":"Rukia","t":"Рукия","c":"char","g":"F"},
                {"s":"Zangetsu","t":"Зангецу","c":"item"},
                {"s":"Karakura","t":"Каракуре","c":"place","g":"f"}
            ]""",
        )

        llmCoordinator(engine).translateChapter(
            baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                units = listOf(
                    TranslationUnit("1", "Aizen and Rukia met Zangetsu in Karakura."),
                ),
            ),
        )

        val entries = glossary.buildEffectiveSnapshot(bookId, "ru").entries.associateBy {
            it.canonicalOriginal
        }
        assertEquals(4, entries.size)
        assertEquals("m", entries.getValue("Aizen").gender)
        assertEquals("f", entries.getValue("Rukia").gender)
        assertNull(entries.getValue("Zangetsu").gender)
        // A gender tagged on a non-character is never stored.
        assertEquals(TermCategory.PLACE, entries.getValue("Karakura").category)
        assertNull(entries.getValue("Karakura").gender)
    }

    @Test
    fun `empty terms stamp a successful extraction and skip the next request`() = runTest {
        val (bookId, chapterId, bookKey) = seedBookWithChapter()
        val engine = termsEngine(termsJson = "[]")
        val coordinator = llmCoordinator(engine, modelForProvider = { "gemini-test" })
        val request = baseRequest(
            bookKey = bookKey,
            bookId = bookId,
            units = listOf(TranslationUnit("1", "The hall was empty.")),
        )

        val first = (coordinator.translateChapter(request) as Outcome.Ok).value
        assertEquals(0, first.extraction?.accepted)
        assertEquals(EXTRACTION_APPENDIX, engine.requests.single().prompt?.ephemeralAppendix)
        assertTrue(
            glossary.isExtracted(chapterId, "sha-ch1", ProviderId.GEMINI.name, "gemini-test", "ru"),
        )

        val second = (coordinator.translateChapter(request) as Outcome.Ok).value
        assertNull(second.extraction)
        assertEquals(2, engine.requests.size)
        // No glossary terms and no extraction left: a plain passthrough.
        assertNull(engine.requests[1].prompt)
    }

    @Test
    fun `missing or malformed terms do not stamp so extraction repeats`() = runTest {
        val badAnswers = listOf(
            null,
            "not-json",
            """{"s":"Xiao Yan","t":"Сяо Янь"}""",
            """[{"x":1}]""",
        )
        for ((index, terms) in badAnswers.withIndex()) {
            val (bookId, chapterId, bookKey) = seedBookWithChapter(
                url = "https://ex.test/missing-$index",
            )
            val engine = termsEngine(termsJson = terms)
            val coordinator = llmCoordinator(engine, modelForProvider = { "gemini-test" })
            val request = baseRequest(
                bookKey = bookKey,
                bookId = bookId,
                units = listOf(TranslationUnit("1", "The hall was empty.")),
            )

            val first = (coordinator.translateChapter(request) as Outcome.Ok).value
            assertNull("terms=$terms", first.extraction)
            assertFalse(
                "terms=$terms must not stamp",
                glossary.isExtracted(chapterId, "sha-ch1", ProviderId.GEMINI.name, "gemini-test", "ru"),
            )

            coordinator.translateChapter(request)
            assertEquals(
                "terms=$terms must be asked again",
                EXTRACTION_APPENDIX,
                engine.requests[1].prompt?.ephemeralAppendix,
            )
            assertEquals("terms=$terms", true, engine.requests[1].prompt?.extractTerms)
        }
    }

    @Test
    fun `validator dropping every term does not stamp the chapter`() = runTest {
        val (bookId, chapterId, bookKey) = seedBookWithChapter()
        val engine = termsEngine(
            translated = mapOf("1" to "Сяо Янь вошёл в зал."),
            termsJson = """[{"s":"Ghost Name","t":"Призрак","c":"char"}]""",
        )
        val coordinator = llmCoordinator(engine, modelForProvider = { "gemini-test" })
        val request = baseRequest(
            bookKey = bookKey,
            bookId = bookId,
            units = listOf(TranslationUnit("1", "Xiao Yan entered the hall.")),
        )

        val first = (coordinator.translateChapter(request) as Outcome.Ok).value
        assertEquals(0, first.extraction?.accepted)
        assertFalse(
            glossary.isExtracted(chapterId, "sha-ch1", ProviderId.GEMINI.name, "gemini-test", "ru"),
        )

        coordinator.translateChapter(request)
        assertEquals(EXTRACTION_APPENDIX, engine.requests[1].prompt?.ephemeralAppendix)
        assertEquals(true, engine.requests[1].prompt?.extractTerms)
    }

    @Test
    fun `an accepted extraction that changes nothing still stamps the chapter`() = runTest {
        val (bookId, chapterId, bookKey) = seedBookWithChapter()
        seedTerm(
            bookId,
            "Xiao Yan",
            "Сяо Янь",
            caseSensitive = true,
            category = TermCategory.CHARACTER,
        )
        val engine = termsEngine(
            translated = mapOf("1" to "Сяо Янь вошёл в зал."),
            termsJson = """[{"s":"Xiao Yan","t":"Сяо Янь","c":"char"}]""",
        )
        val coordinator = llmCoordinator(engine, modelForProvider = { "gemini-test" })
        val request = baseRequest(
            bookKey = bookKey,
            bookId = bookId,
            units = listOf(TranslationUnit("1", "Xiao Yan entered the hall.")),
        )

        val first = (coordinator.translateChapter(request) as Outcome.Ok).value
        assertEquals(1, first.extraction?.accepted)
        assertEquals(0, first.extraction?.newTerms)
        assertEquals(0, first.extraction?.updatedTerms)
        assertTrue(
            glossary.isExtracted(chapterId, "sha-ch1", ProviderId.GEMINI.name, "gemini-test", "ru"),
        )

        val second = (coordinator.translateChapter(request) as Outcome.Ok).value
        assertNull(second.extraction)
        assertEquals(2, engine.requests.size)
        val secondPrompt = engine.requests[1].prompt
        assertNotNull(secondPrompt)
        assertTrue(secondPrompt!!.ephemeralAppendix.orEmpty().contains("Xiao Yan=Сяо Янь"))
        assertFalse(secondPrompt.ephemeralAppendix.orEmpty().contains(EXTRACTION_APPENDIX))
        assertFalse(secondPrompt.extractTerms)
    }

    @Test
    fun `pre-check keeps the soft glossary but drops extraction from a stamped chapter`() = runTest {
        val (bookId, chapterId, bookKey) = seedBookWithChapter()
        seedTerm(bookId, "Aizen", "Айзен")
        val engine = termsEngine(
            translated = mapOf("1" to "Айзен обнажил клинок."),
            termsJson = """[{"s":"Aizen","t":"Айзен","c":"char"}]""",
        )
        val coordinator = llmCoordinator(engine, modelForProvider = { "gemini-test" })
        val request = baseRequest(
            bookKey = bookKey,
            bookId = bookId,
            units = listOf(TranslationUnit("1", "Aizen drew his blade.")),
        )

        val first = (coordinator.translateChapter(request) as Outcome.Ok).value
        assertEquals(1, first.extraction?.accepted)
        assertTrue(
            glossary.isExtracted(chapterId, "sha-ch1", ProviderId.GEMINI.name, "gemini-test", "ru"),
        )
        val firstPrompt = engine.requests.single().prompt!!
        assertTrue(firstPrompt.ephemeralAppendix.orEmpty().contains("Aizen=Айзен"))
        assertTrue(firstPrompt.ephemeralAppendix.orEmpty().contains(EXTRACTION_APPENDIX))
        assertTrue(firstPrompt.extractTerms)

        val second = (coordinator.translateChapter(request) as Outcome.Ok).value
        assertNull(second.extraction)
        val secondPrompt = engine.requests[1].prompt!!
        assertTrue(secondPrompt.ephemeralAppendix.orEmpty().contains("Aizen=Айзен"))
        assertFalse(secondPrompt.ephemeralAppendix.orEmpty().contains(EXTRACTION_APPENDIX))
        assertFalse(secondPrompt.extractTerms)
        assertEquals("Aizen drew his blade.", engine.requests[1].units.single().text)
        assertTrue(second.termSpans.isEmpty())
    }

    @Test
    fun `unknown configured model runs extraction and stamps the reported model`() = runTest {
        val (bookId, chapterId, bookKey) = seedBookWithChapter()
        val engine = termsEngine(
            termsJson = """[{"s":"Xiao Yan","t":"Сяо Янь","c":"char"}]""",
        )
        val coordinator = llmCoordinator(engine, modelForProvider = { null })
        val request = baseRequest(
            bookKey = bookKey,
            bookId = bookId,
            units = listOf(TranslationUnit("1", "Xiao Yan entered the hall.")),
        )

        (coordinator.translateChapter(request) as Outcome.Ok)

        assertEquals(EXTRACTION_APPENDIX, engine.requests.single().prompt?.ephemeralAppendix)
        assertTrue(
            glossary.isExtracted(chapterId, "sha-ch1", ProviderId.GEMINI.name, "gemini-test", "ru"),
        )
    }

    @Test
    fun `a mismatched configured model still checks the reported model before a repeat write`() = runTest {
        val (bookId, chapterId, bookKey) = seedBookWithChapter()
        val engine = termsEngine(
            termsJson = """[{"s":"Xiao Yan","t":"Сяо Янь","c":"char"}]""",
        )
        val coordinator = llmCoordinator(engine, modelForProvider = { "configured-model" })
        val request = baseRequest(
            bookKey = bookKey,
            bookId = bookId,
            units = listOf(TranslationUnit("1", "Xiao Yan entered the hall.")),
        )

        (coordinator.translateChapter(request) as Outcome.Ok)
        assertTrue(
            glossary.isExtracted(chapterId, "sha-ch1", ProviderId.GEMINI.name, "gemini-test", "ru"),
        )

        val second = (coordinator.translateChapter(request) as Outcome.Ok).value
        // The pre-check trusted the configured name, so extraction instructions
        // go out once more; the post-check on the reported model prevents a
        // second write or stamp.
        val secondAppendix = engine.requests[1].prompt?.ephemeralAppendix
        assertTrue(secondAppendix.orEmpty().contains(EXTRACTION_APPENDIX))
        assertNull(second.extraction)
    }
}
