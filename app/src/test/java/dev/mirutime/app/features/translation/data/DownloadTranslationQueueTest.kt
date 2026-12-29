package dev.mirutime.app.features.translation.data

import dev.mirutime.core.api.Outcome
import dev.mirutime.core.api.PluginError
import dev.mirutime.app.features.translation.domain.ChapterTranslationResult
import dev.mirutime.data.library.ChapterBodyEntity
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.data.library.libraryBookKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadTranslationQueueTest {
    private val config = testChapterConfig()

    private fun queue(store: FakeTranslationQueueStore) = DownloadTranslationQueue(
        store = store,
        configFor = { config },
        now = { 10L },
    )

    @Test
    fun `enqueue writes PENDING rows and never marks them translated`() = runTest {
        val store = FakeTranslationQueueStore()
        val result = queue(store).enqueue(
            store.bookRow!!.url,
            store.chapterRows,
        )

        assertTrue(result.configured)
        assertEquals(3, result.queued)
        assertEquals(3, store.rows.size)
        assertTrue(store.rows.all { it.status == DownloadTranslationQueue.STATUS_PENDING })
        assertTrue(store.rows.none { it.status == DownloadTranslationQueue.STATUS_COMPLETE })
        assertEquals(
            ChapterTranslationPlanner.PENDING_SOURCE_HASH,
            store.rows.first().sourceHash,
        )
        assertEquals("GOOGLE_FREE", store.rows.first().provider)
        assertEquals("ru", store.rows.first().target)
    }

    @Test
    fun `duplicate enqueue is idempotent`() = runTest {
        val store = FakeTranslationQueueStore()
        val queue = queue(store)

        queue.enqueue(store.bookRow!!.url, store.chapterRows)
        val second = queue.enqueue(store.bookRow!!.url, store.chapterRows)

        assertEquals(0, second.queued)
        assertEquals(3, second.alreadyQueued)
        assertEquals(3, store.rows.size)
    }

    @Test
    fun `page chapters are skipped`() = runTest {
        val store = FakeTranslationQueueStore()
        store.pageChapterIds += 2L

        val result = queue(store).enqueue(store.bookRow!!.url, store.chapterRows)

        assertEquals(2, result.queued)
        assertEquals(1, result.skippedPages)
        assertEquals(listOf(1L, 3L), store.rows.map { it.chapterId }.sorted())
    }

    @Test
    fun `complete translations are not duplicated`() = runTest {
        val store = FakeTranslationQueueStore()
        store.addRow(
            chapterId = 1L,
            status = DownloadTranslationQueue.STATUS_COMPLETE,
            sourceHash = "real-hash",
        )

        val result = queue(store).enqueue(store.bookRow!!.url, listOf(store.chapterRows.first()))

        assertEquals(1, result.alreadyTranslated)
        assertEquals(1, store.rows.size)
        assertEquals(DownloadTranslationQueue.STATUS_COMPLETE, store.rows.single().status)
    }

    @Test
    fun `unconfigured translation writes no intent`() = runTest {
        val store = FakeTranslationQueueStore()
        val result = DownloadTranslationQueue(store, configFor = { null })
            .enqueue(store.bookRow!!.url, store.chapterRows)

        assertFalse(result.configured)
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun `switching config cancels the old pending intent`() = runTest {
        val store = FakeTranslationQueueStore()
        queue(store).enqueue(store.bookRow!!.url, listOf(store.chapterRows.first()))
        val pending = store.rows.single()

        val other = config.copy(mode = config.mode.copy(target = "de"))
        DownloadTranslationQueue(store, configFor = { other }).enqueue(
            store.bookRow!!.url,
            listOf(store.chapterRows.first()),
        )

        assertEquals(
            DownloadTranslationQueue.STATUS_CANCELLED,
            store.rows.first { it.target == "ru" }.status,
        )
        assertTrue(store.rows.any { it.target == "de" && it.status == DownloadTranslationQueue.STATUS_PENDING })
        assertTrue(pending.translationId != 0L)
    }
}

class DownloadTranslationRunnerTest {
    private val config = testChapterConfig()

    private fun setup(
        chapters: Int = 1,
    ): Triple<FakeTranslationQueueStore, FakeFileStore, FakeTranslationEngine> {
        val store = FakeTranslationQueueStore(
            chapters = (1..chapters).map { translationTestChapter(it.toLong(), it) },
        )
        val files = FakeFileStore()
        val engine = FakeTranslationEngine()
        return Triple(store, files, engine)
    }

    private fun runner(
        store: FakeTranslationQueueStore,
        files: FakeFileStore,
        engine: FakeTranslationEngine,
        delays: MutableList<Long> = mutableListOf(),
        attempt: Int = 1,
    ) = DownloadTranslationRunner(
        store = store,
        engine = engine,
        cache = FakeTranslationCache(store),
        files = files,
        configFor = { config },
        now = { 20L },
        chapterDelayMs = { 1_000L },
        sleep = { delays += it },
        chapterTimeout = kotlin.time.Duration.parse("5s"),
    ) to attempt

    private fun addDownloadedBody(
        store: FakeTranslationQueueStore,
        files: FakeFileStore,
        chapterId: Long,
        html: String = testDocumentHtml(),
    ): ChapterBodyEntity {
        val path = files.put(html)
        val body = ChapterBodyEntity(
            chapterId = chapterId,
            format = "html",
            path = path,
            bytes = html.length.toLong(),
            sha256 = "sha",
            fetchedAt = 1,
        )
        store.bodies[chapterId] = body
        captureActualHash(store, chapterId, html)
        return body
    }

    private fun captureActualHash(
        store: FakeTranslationQueueStore,
        chapterId: Long,
        html: String,
    ): String {
        val chapter = store.chapterRows.first { it.chapterId == chapterId }
        val request = ChapterTranslationPlanner.requestFromHtml(
            bookUrl = store.bookRow!!.url,
            chapterUrl = chapter.url,
            html = html,
            config = config,
        )!!
        return request.revision.sourceHash
    }

    @Test
    fun `downloaded body translates, saves blocks and completes the row`() = runTest {
        val (store, files, engine) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)

        val outcome = runner(store, files, engine).first.run(1, 1)

        assertEquals(1, outcome.translated)
        assertEquals(0, outcome.failed)
        assertEquals(1, engine.requests.size)
        assertEquals(3, engine.requests.single().units.size)
        val row = store.rows.single()
        assertEquals(DownloadTranslationQueue.STATUS_COMPLETE, row.status)
        assertTrue(store.blocks.getValue(row.translationId).isNotEmpty())
    }

    @Test
    fun `book deleted during translation is not saved`() = runTest {
        val (store, files, engine) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)
        engine.outcome = { request ->
            store.bookRow = null
            Outcome.Ok(
                ChapterTranslationResult(
                    translations = request.units.associate {
                        it.id.toInt() to "translated:${it.text}"
                    },
                    provider = request.provider,
                    model = "fake",
                ),
            )
        }

        val outcome = runner(store, files, engine).first.run(1, 1)

        assertEquals(0, outcome.translated)
        assertEquals(1, engine.requests.size)
        assertTrue(store.blocks.isEmpty())
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun `missing body waits without calling the provider`() = runTest {
        val (store, files, engine) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)

        val outcome = runner(store, files, engine).first.run(1, 1)

        assertEquals(1, outcome.waiting)
        assertEquals(0, engine.requests.size)
        assertEquals(DownloadTranslationQueue.STATUS_PENDING, store.rows.single().status)
    }

    @Test
    fun `paused download does not translate`() = runTest {
        val (store, files, engine) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)
        store.downloadStates[1L] = "PAUSED"

        val outcome = runner(store, files, engine).first.run(1, 1)

        assertEquals(1, outcome.waiting)
        assertEquals(0, engine.requests.size)
    }

    @Test
    fun `cached translation makes no provider call`() = runTest {
        val (store, files, engine) = setup()
        val html = testDocumentHtml()
        val hash = captureActualHash(store, 1L, html)
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        val cachedRow = store.addRow(1L, DownloadTranslationQueue.STATUS_COMPLETE, sourceHash = hash)
        store.blocks[cachedRow.translationId] = mutableListOf()
        addDownloadedBody(store, files, 1L, html)
        store.blocks[cachedRow.translationId] = mutableListOf(
            dev.mirutime.data.library.TranslationBlockEntity(
                translationId = cachedRow.translationId,
                blockIndex = 0,
                sourceTextHash = "h",
                translatedText = "t",
            ),
        )

        val outcome = runner(store, files, engine).first.run(1, 1)

        assertEquals(1, outcome.cached)
        assertEquals(0, engine.requests.size)
        assertEquals(0, store.rows.count { it.status == DownloadTranslationQueue.STATUS_PENDING })
    }

    @Test
    fun `terminal failure marks FAILED`() = runTest {
        val (store, files, engine) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)
        engine.outcome = { Outcome.Err(PluginError.ScriptError("bad response")) }

        val outcome = runner(store, files, engine).first.run(1, 1)

        assertEquals(1, outcome.failed)
        assertEquals(DownloadTranslationQueue.STATUS_FAILED, store.rows.single().status)
    }

    @Test
    fun `network failure retries then fails on the last attempt`() = runTest {
        val (store, files, engine) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)
        engine.outcome = { Outcome.Err(PluginError.Network("offline")) }
        val runner = runner(store, files, engine).first

        val first = runner.run(1, 1)
        assertEquals(1, first.retryable)
        assertEquals(DownloadTranslationQueue.STATUS_PENDING, store.rows.single().status)

        val last = runner.run(1, DownloadTranslationRunner.MAX_ATTEMPTS)
        assertEquals(1, last.failed)
        assertEquals(DownloadTranslationQueue.STATUS_FAILED, store.rows.single().status)
    }

    @Test
    fun `second run after process death does not duplicate completed work`() = runTest {
        val (store, files, engine) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)
        val runner = runner(store, files, engine).first

        runner.run(1, 1)
        val second = runner.run(1, 2)

        assertEquals(0, second.translated)
        assertEquals(1, engine.requests.size)
        assertEquals(1, store.rows.count { it.status == DownloadTranslationQueue.STATUS_COMPLETE })
    }

    @Test
    fun `per chapter delay runs between chapters only`() = runTest {
        val (store, files, engine) = setup(chapters = 2)
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        store.addRow(2L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)
        addDownloadedBody(store, files, 2L)
        val delays = mutableListOf<Long>()

        runner(store, files, engine, delays = delays).first.run(1, 1)

        assertEquals(listOf(1_000L), delays)
        assertEquals(2, engine.requests.size)
    }

    @Test
    fun `runner translates in ascending chapter order marks RUNNING and picks up mid-run downloads`() = runTest {
        val (store, files, engine) = setup(chapters = 3)
        // Insert newest-last (descending queueRows order mimics Room ORDER BY updatedAt DESC).
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        store.addRow(2L, DownloadTranslationQueue.STATUS_PENDING)
        store.addRow(3L, DownloadTranslationQueue.STATUS_RUNNING) // stale RUNNING recovered on start
        addDownloadedBody(store, files, 1L)
        addDownloadedBody(store, files, 3L)
        val seenStatuses = mutableListOf<String>()
        engine.outcome = { request ->
            val currentRow = store.rows.first { it.chapterId == request.chapterUrl.substringAfterLast('/').toLong() }
            seenStatuses += currentRow.status
            // Chapter 2 finishes downloading while chapter 1 is translating.
            if (currentRow.chapterId == 1L) {
                addDownloadedBody(store, files, 2L)
            }
            Outcome.Ok(
                ChapterTranslationResult(
                    translations = request.units.associate { it.id.toInt() to "tr:${it.text}" },
                    provider = request.provider,
                    model = "fake",
                ),
            )
        }

        val outcome = runner(store, files, engine).first.run(1, 1)

        assertEquals(3, outcome.translated)
        assertEquals(
            listOf(1L, 2L, 3L),
            engine.requests.map { it.chapterUrl.substringAfterLast('/').toLong() },
        )
        assertEquals(
            listOf(
                DownloadTranslationQueue.STATUS_RUNNING,
                DownloadTranslationQueue.STATUS_RUNNING,
                DownloadTranslationQueue.STATUS_RUNNING,
            ),
            seenStatuses,
        )
        assertTrue(store.rows.all { it.status == DownloadTranslationQueue.STATUS_COMPLETE })
    }

    @Test
    fun `the runner identifies the book by its route key and saves the translation`() = runTest {
        // Two installs share one URL: only the route key names the book.
        val store = FakeTranslationQueueStore(
            bookRow = translationTestBook(bookId = 1, url = SHARED_URL).copy(installId = INSTALL_A),
            chapters = listOf(translationTestChapter(1L, 1, bookId = 1)),
        )
        val dao = FakeLibraryDao(
            books = listOf(
                translationTestBook(bookId = 1, url = SHARED_URL).copy(installId = INSTALL_A),
                translationTestBook(bookId = 2, url = SHARED_URL).copy(installId = INSTALL_B),
            ),
            chapters = listOf(translationTestChapter(1L, 1, bookId = 1)),
            rows = store.rows,
            blocks = store.blocks,
        )
        val files = FakeFileStore()
        val engine = FakeTranslationEngine()
        val runner = DownloadTranslationRunner(
            store = store,
            engine = engine,
            cache = RoomTranslationCache(LibraryRepository(dao.proxy)),
            files = files,
            configFor = { config },
            now = { 20L },
            chapterDelayMs = { 1_000L },
            sleep = { },
            chapterTimeout = kotlin.time.Duration.parse("5s"),
        )
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)

        val outcome = runner.run(1, 1)

        assertEquals(1, outcome.translated)
        assertEquals(libraryBookKey(INSTALL_A, SHARED_URL), engine.requests.single().bookUrl)
        assertEquals(1, store.rows.count { it.status == DownloadTranslationQueue.STATUS_COMPLETE })

        // The saved row is found by the next pass: no second provider call.
        val second = runner.run(1, 2)
        assertEquals(0, second.translated)
        assertEquals(1, engine.requests.size)
    }

    @Test
    fun `unconfigured translation reports configured false`() = runTest {
        val (store, files, engine) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)
        val unconfiguredRunner = DownloadTranslationRunner(
            store = store,
            engine = engine,
            cache = FakeTranslationCache(store),
            files = files,
            configFor = { null },
            now = { 20L },
            chapterDelayMs = { 0L },
            sleep = { },
            chapterTimeout = kotlin.time.Duration.parse("5s"),
        )

        val outcome = unconfiguredRunner.run(1, 1)

        assertEquals(false, outcome.configured)
        assertEquals(0, engine.requests.size)
    }

    @Test
    fun `chapterTimeoutProvider is evaluated dynamically in download runner`() = runTest {
        var currentTimeout = kotlin.time.Duration.parse("50ms")
        val (store, files, _) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)
        val slowEngine = object : dev.mirutime.app.features.translation.domain.TranslationEngine {
            override suspend fun translateChapter(
                request: dev.mirutime.app.features.translation.domain.TranslationRequest,
            ): dev.mirutime.core.api.Outcome<dev.mirutime.app.features.translation.domain.ChapterTranslationResult> {
                kotlinx.coroutines.delay(150L)
                return dev.mirutime.core.api.Outcome.Ok(
                    dev.mirutime.app.features.translation.domain.ChapterTranslationResult(
                        translations = request.units.associate { it.id.toInt() to "ok:${it.text}" },
                        provider = request.provider,
                        model = "fake",
                    ),
                )
            }

            override suspend fun translateMetadata(
                request: dev.mirutime.app.features.translation.domain.MetadataRequest,
            ) = error("unused")
        }
        val dynamicRunner = DownloadTranslationRunner(
            store = store,
            engine = slowEngine,
            cache = FakeTranslationCache(store),
            files = files,
            configFor = { config },
            now = { 20L },
            chapterDelayMs = { 0L },
            sleep = { },
            chapterTimeout = kotlin.time.Duration.parse("50ms"),
            chapterTimeoutProvider = { currentTimeout },
        )

        val timedOut = dynamicRunner.run(1, 1)
        assertEquals(0, timedOut.translated)

        // Reset the row to PENDING and raise the dynamic timeout; the runner must honor it.
        val row = store.rows.single()
        store.rows[0] = row.copy(status = DownloadTranslationQueue.STATUS_PENDING)
        currentTimeout = kotlin.time.Duration.parse("500ms")

        val succeeded = dynamicRunner.run(1, 2)
        assertEquals(1, succeeded.translated)
    }

    @Test
    fun `cancellation after row deletion does not resurrect row`() = runTest {
        val (store, files, engine) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)
        engine.outcome = {
            store.rows.clear()
            throw kotlinx.coroutines.CancellationException("cleared")
        }

        var cancelled = false
        try {
            runner(store, files, engine).first.run(1, 1)
        } catch (_: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }

        assertEquals(true, cancelled)
        assertEquals(0, store.rows.size)
    }

    @Test
    fun `download runner passes resolved log titles to the request`() = runTest {
        val (store, files, engine) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)
        var askedBookUrl: String? = null
        var askedChapterIndex: Int? = null
        val runner = DownloadTranslationRunner(
            store = store,
            engine = engine,
            cache = FakeTranslationCache(store),
            files = files,
            configFor = { config },
            now = { 20L },
            chapterDelayMs = { 0L },
            sleep = { },
            chapterTimeout = kotlin.time.Duration.parse("5s"),
            logTitlesFor = { bookUrl, chapterIndex ->
                askedBookUrl = bookUrl
                askedChapterIndex = chapterIndex
                LogTitles(bookTitle = "Translated Book", chapterTitle = "Translated Chapter")
            },
        )

        val outcome = runner.run(1, 1)

        assertEquals(1, outcome.translated)
        val request = engine.requests.single()
        assertEquals(libraryBookKey(store.bookRow!!.installId, store.bookRow!!.url), askedBookUrl)
        assertEquals(1, askedChapterIndex)
        assertEquals("Translated Book", request.bookTitle)
        assertEquals("Translated Chapter", request.chapterTitle)
        assertEquals(1, request.chapterIndex)
    }

    @Test
    fun `download runner falls back to stored raw titles when log title lookup fails`() = runTest {
        val (store, files, engine) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)
        val runner = DownloadTranslationRunner(
            store = store,
            engine = engine,
            cache = FakeTranslationCache(store),
            files = files,
            configFor = { config },
            now = { 20L },
            chapterDelayMs = { 0L },
            sleep = { },
            chapterTimeout = kotlin.time.Duration.parse("5s"),
            logTitlesFor = { _, _ -> error("resolver failed") },
        )

        val outcome = runner.run(1, 1)

        assertEquals(1, outcome.translated)
        val request = engine.requests.single()
        assertEquals("Test book", request.bookTitle)
        assertEquals("Chapter 1", request.chapterTitle)
    }

    @Test
    fun `download runner rethrows cancellation from log title lookup`() = runTest {
        val (store, files, engine) = setup()
        store.addRow(1L, DownloadTranslationQueue.STATUS_PENDING)
        addDownloadedBody(store, files, 1L)
        val started = CompletableDeferred<Unit>()
        val runner = DownloadTranslationRunner(
            store = store,
            engine = engine,
            cache = FakeTranslationCache(store),
            files = files,
            configFor = { config },
            now = { 20L },
            chapterDelayMs = { 0L },
            sleep = { },
            chapterTimeout = kotlin.time.Duration.parse("5s"),
            logTitlesFor = { _, _ ->
                started.complete(Unit)
                CompletableDeferred<Unit>().await()
                LogTitles()
            },
        )

        val job = async { runner.run(1, 1) }
        started.await()
        job.cancel()
        var cancelled = false
        try {
            job.await()
        } catch (_: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
        assertTrue(engine.requests.isEmpty())
    }

    private companion object {
        const val SHARED_URL = "https://example.test/book/shared"
        const val INSTALL_A = "install-a"
        const val INSTALL_B = "install-b"
    }
}
