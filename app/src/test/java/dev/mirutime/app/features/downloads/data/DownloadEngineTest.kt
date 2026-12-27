package dev.mirutime.app.features.downloads.data

import dev.mirutime.app.features.book.data.ChapterDownloadException
import dev.mirutime.app.features.book.data.ChapterFailureKind
import dev.mirutime.data.library.libraryBookKey
import dev.mirutime.core.api.PluginError
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DownloadEngineTest {
    private lateinit var root: File
    private lateinit var store: FakeDownloadStore
    private lateinit var provider: FakeProvider
    private lateinit var scheduler: FakeScheduler
    private lateinit var files: LocalDownloadFileStore
    private val logs = mutableListOf<String>()

    private val bookUrl = "https://example.test/book/1"

    @Before
    fun setUp() {
        root = Files.createTempDirectory("miru-downloads").toFile()
        store = FakeDownloadStore()
        provider = FakeProvider()
        scheduler = FakeScheduler()
        files = LocalDownloadFileStore(root)
        logs.clear()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun engine(
        pageFetcher: suspend (String, String) -> ByteArray? = { _, _ -> null },
        chapterDelayMs: (String) -> Long = { 0L },
        pageDelayMs: () -> Long = { 0L },
        sleep: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        fileStore: DownloadFileStore = files,
        mangaTranslate: ((String, Int, String) -> Unit)? = null,
        onTextChapterDownloaded: ((Long) -> Unit)? = null,
    ) = DownloadEngine(
        store = store,
        provider = provider,
        files = fileStore,
        scheduler = scheduler,
        fetchPage = pageFetcher,
        clock = { 100L },
        log = { logs += it },
        chapterDelayMs = chapterDelayMs,
        pageDelayMs = pageDelayMs,
        sleep = sleep,
        onTextChapterDownloaded = onTextChapterDownloaded,
        mangaTranslate = mangaTranslate,
    )

    @Test
    fun `an audio book enqueue creates no download tasks`() = runTest {
        store.bookRow = testBook(contentType = "Audio")
        val engine = engine()

        val selected = engine.enqueueNow(bookUrl, listOf(1, 2, 3))
        val next = engine.enqueueNextNow(bookUrl, 100)
        val next100 = engine.enqueueNext100Now(bookUrl)

        assertEquals(EnqueueFailure.UNSUPPORTED_CONTENT, selected.reason)
        assertEquals(EnqueueFailure.UNSUPPORTED_CONTENT, next.reason)
        assertEquals(EnqueueFailure.UNSUPPORTED_CONTENT, next100.reason)
        assertTrue(store.tasksById.isEmpty())
        assertTrue(store.bodies.isEmpty())
    }

    @Test
    fun `rearmPending enqueues only when runnable rows remain`() = runTest {
        val engine = engine()
        engine.rearmPending(1)
        assertTrue(scheduler.enqueued.isEmpty())

        store.addTask(chapterId = 1, state = DownloadState.QUEUED)
        engine.rearmPending(1)

        assertEquals(listOf(1L), scheduler.enqueued)
    }

    @Test
    fun `a book deleted during fetch is not committed`() = runTest {
        provider.contents[1] = FakeProvider.Update("<p>Hello</p>")
        provider.onContent = { store.bookRow = null }
        val engine = engine()

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertEquals(0, outcome.completed)
        assertTrue(store.bodies.isEmpty())
        assertTrue(store.downloaded.isEmpty())
    }

    @Test
    fun `plain download forwards the persisted install id`() = runTest {
        store.bookRow = testBook().copy(installId = "persisted-a")
        provider.contents[1] = FakeProvider.Update("<p>Hello</p>")
        val engine = engine()

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertEquals(1, outcome.completed)
        assertEquals(listOf("persisted-a"), provider.downloadSources)
    }

    @Test
    fun `manga download forwards the persisted install id`() = runTest {
        store.bookRow = testBook(contentType = "Manga").copy(installId = "persisted-manga")
        provider.pageUrls[1] = listOf("https://img.test/1.jpg")
        val engine = engine(pageFetcher = { _, _ -> byteArrayOf(1, 2, 3) })

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertEquals(1, outcome.completed)
        assertEquals(listOf("persisted-manga"), provider.downloadPageSources)
    }

    @Test
    fun `a manga page is retried twice before success`() = runTest {
        store.bookRow = testBook(contentType = "Manga")
        provider.pageUrls[1] = listOf("https://img.test/1.jpg")
        var attempts = 0
        val delays = mutableListOf<Long>()
        val engine = engine(
            pageFetcher = { _, _ ->
                attempts++
                if (attempts < 3) {
                    throw ChapterDownloadException(ChapterFailureKind.NETWORK, true, "retry")
                }
                byteArrayOf(1, 2, 3)
            },
            sleep = { delays += it },
        )

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertEquals(1, outcome.completed)
        assertEquals(3, attempts)
        assertEquals(listOf(5_000L, 15_000L), delays)
    }

    @Test
    fun `a forbidden manga page pauses the source without retrying`() = runTest {
        store.bookRow = testBook(contentType = "Manga")
        provider.pageUrls[1] = listOf("https://img.test/1.jpg")
        var attempts = 0
        val engine = engine(pageFetcher = { _, _ ->
            attempts++
            throw ChapterDownloadException(ChapterFailureKind.AUTH_REQUIRED, false, "403")
        })

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertTrue(outcome.needsSourceAction)
        assertEquals(1, attempts)
    }

    @Test
    fun `a network return re-queues only waiting rows`() = runTest {
        store.bookRow = testBook()
        val waiting = store.addTask(chapterId = 1, state = DownloadState.WAITING_NETWORK)
        val failed = store.addTask(chapterId = 2, state = DownloadState.FAILED)
        val blocked = store.addTask(chapterId = 3, state = DownloadState.NEEDS_SOURCE_ACTION)
        val engine = engine()

        engine.retryWaitingNetwork()

        assertEquals(DownloadState.QUEUED.wire, store.tasksById.getValue(waiting.id).state)
        assertEquals(DownloadState.FAILED.wire, store.tasksById.getValue(failed.id).state)
        assertEquals(
            DownloadState.NEEDS_SOURCE_ACTION.wire,
            store.tasksById.getValue(blocked.id).state,
        )
        assertTrue(scheduler.enqueued.contains(1L))
    }

    @Test
    fun `enqueueNextNow starts at the given chapter index`() = runTest {
        store = FakeDownloadStore(chapters = (1..6).map { testChapter(it.toLong(), idx = it) })
        val engine = engine()

        val result = engine.enqueueNextNow(bookUrl, count = 2, fromIndex = 4)

        assertEquals(2, result.queued)
        assertEquals(setOf(4L, 5L), store.tasksById.values.map { it.chapterId }.toSet())
    }

    @Test
    fun `a stored downloaded chapter is adopted and reported`() = runTest {
        provider.contents[1] = FakeProvider.Update("<p>Hello</p>")
        val engine = engine()
        engine.enqueueNow(bookUrl, listOf(1))
        engine.run(1)
        store.tasksById.clear()
        store.downloaded += 1L
        store.chapterRows.clear()
        store.chapterRows += testChapter(1, idx = 1).copy(downloaded = true)

        val result = engine.enqueueNextNow(bookUrl, 100)

        assertEquals(1, result.adopted)
        assertEquals(0, result.queued)
        assertEquals(
            DownloadState.COMPLETED.wire,
            store.tasksById.values.single().state,
        )

        val again = engine.enqueueNextNow(bookUrl, 100)
        assertEquals(0, again.adopted)
        assertEquals(1, store.tasksById.size)
    }

    @Test
    fun `a stale queued row is completed in place instead of duplicated`() = runTest {
        provider.contents[1] = FakeProvider.Update("<p>Hello</p>")
        val engine = engine()
        engine.enqueueNow(bookUrl, listOf(1))
        engine.run(1)
        store.tasksById.clear()
        store.downloaded += 1L
        store.chapterRows[0] = store.chapterRows[0].copy(downloaded = true)
        val stale = store.addTask(chapterId = 1, state = DownloadState.QUEUED)

        val result = engine.enqueueNow(bookUrl, listOf(1))

        assertEquals(1, result.adopted)
        assertEquals(1, store.tasksById.size)
        assertEquals(DownloadState.COMPLETED.wire, store.tasksById.getValue(stale.id).state)
    }

    @Test
    fun `a cache-on-read chapter is not written to download_tasks`() = runTest {
        provider.contents[1] = FakeProvider.Update("<p>Hello</p>")
        val engine = engine()
        engine.enqueueNow(bookUrl, listOf(1))
        engine.run(1)
        store.tasksById.clear()
        store.downloaded.clear()
        store.chapterRows[0] = store.chapterRows[0].copy(downloaded = false)

        val result = engine.enqueueNow(bookUrl, listOf(1))

        assertEquals(1, result.cached)
        assertTrue(store.tasksById.isEmpty())
    }

    @Test
    fun `text download writes a body and never fakes completion`() = runTest {
        provider.contents[1] = FakeProvider.Update("<p>Hello</p>")
        val engine = engine()

        val queued = engine.enqueueNow(bookUrl, listOf(1, 1, 9))
        assertEquals(1, queued.queued)
        assertEquals(1, queued.unknown)
        assertEquals(listOf(1L), scheduler.enqueued)

        val outcome = engine.run(1)
        assertEquals(1, outcome.completed)
        assertEquals(0, outcome.failed)

        val task = store.tasksById.values.single()
        assertEquals(DownloadState.COMPLETED.wire, task.state)
        val body = store.bodies.values.single()
        assertTrue(body.bytes > 0)
        assertTrue(File(body.path).isFile)
        assertTrue(store.downloaded.contains(1L))
    }

    @Test
    fun `missing content fails the task and leaves no body row`() = runTest {
        val engine = engine()

        engine.enqueueNow(bookUrl, listOf(2))
        val outcome = engine.run(1)

        assertEquals(1, outcome.failed)
        val task = store.tasksById.values.single()
        assertEquals(DownloadState.FAILED.wire, task.state)
        assertNotNull(task.error)
        assertTrue(store.bodies.isEmpty())
        assertTrue(store.downloaded.isEmpty())
        assertFalse(outcome.shouldRetry)
    }

    @Test
    fun `already completed work is deduped on a second enqueue`() = runTest {
        provider.contents[1] = FakeProvider.Update("<p>One</p>")
        val engine = engine()
        engine.enqueueNow(bookUrl, listOf(1))
        engine.run(1)

        val again = engine.enqueueNow(bookUrl, listOf(1, 2))

        assertEquals(1, again.queued)
        assertEquals(1, again.skipped)
        assertEquals(2, store.tasksById.size)
    }

    @Test
    fun `manga download stores every page with progress`() = runTest {
        store.bookRow = testBook(contentType = "Manga")
        provider.pageUrls[1] = listOf("https://cdn.test/1.jpg", "https://cdn.test/2.png")
        val engine = engine(pageFetcher = { _, url -> url.toByteArray() })

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertEquals(1, outcome.completed)
        val page = store.pages.values.single()
        val paths = files.pagePaths(page.pagePathsJson)
        assertEquals(2, paths.size)
        assertTrue(paths.all { File(it).isFile })
        assertEquals(DownloadState.COMPLETED.wire, store.tasksById.values.single().state)
    }

    @Test
    fun `failed manga page leaves no chapter page row`() = runTest {
        store.bookRow = testBook(contentType = "Manga")
        provider.pageUrls[1] = listOf("https://cdn.test/1.jpg")
        var attempts = 0
        val engine = engine(pageFetcher = { _, _ -> attempts++; null })

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertTrue(outcome.waitingNetwork)
        assertEquals(3, attempts)
        assertTrue(store.pages.isEmpty())
        assertTrue(store.downloaded.isEmpty())
    }

    @Test
    fun `manga download notifies the translator hook once`() = runTest {
        store.bookRow = testBook(contentType = "Manga")
        provider.pageUrls[1] = listOf("https://cdn.test/1.jpg")
        val calls = mutableListOf<Triple<String, Int, String>>()
        val engine = engine(
            pageFetcher = { _, url -> url.toByteArray() },
            mangaTranslate = { bookUrl, index, chapterUrl -> calls += Triple(bookUrl, index, chapterUrl) },
        )

        engine.enqueueNow(bookUrl, listOf(1), translateAfter = false)
        engine.run(1)

        assertEquals(1, calls.size)
        // The hook gets the encoded library key the settings map is keyed by.
        assertEquals(libraryBookKey("test", bookUrl), calls.single().first)
        assertEquals(1, calls.single().second)
    }

    @Test
    fun `a second translate download of the same chapter does not refetch`() = runTest {
        store.bookRow = testBook(contentType = "Manga")
        provider.pageUrls[1] = listOf("https://cdn.test/1.jpg", "https://cdn.test/2.png")
        val fetches = java.util.concurrent.atomic.AtomicInteger()
        val engine = engine(pageFetcher = { _, url -> fetches.incrementAndGet(); url.toByteArray() })

        val results = listOf(
            async { engine.downloadChapterNow(bookUrl, 1) },
            async { engine.downloadChapterNow(bookUrl, 1) },
        ).awaitAll()

        assertTrue(results.all { it })
        assertEquals(2, fetches.get())
    }

    @Test
    fun `text download does not call the manga translator hook`() = runTest {
        store.bookRow = testBook(contentType = "Novel")
        provider.contents[1] = FakeProvider.Update(text = "<p>body</p>")
        var calls = 0
        val engine = engine(mangaTranslate = { _, _, _ -> calls++ })

        engine.enqueueNow(bookUrl, listOf(1), translateAfter = false)
        engine.run(1)

        assertEquals(0, calls)
        assertEquals(1, store.bodies.size)
    }

    @Test
    fun `a pause during page backoff stops the chapter without cancelling the run`() = runTest {
        store.bookRow = testBook(contentType = "Manga")
        provider.pageUrls[1] = listOf("https://cdn.test/1.jpg")
        var attempts = 0
        var engine: DownloadEngine? = null
        engine = engine(
            pageFetcher = { _, _ ->
                attempts++
                throw ChapterDownloadException(ChapterFailureKind.NETWORK, true, "retry")
            },
            sleep = { engine!!.pauseNow(1) },
        )

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertEquals(1, attempts)
        assertTrue(store.pages.isEmpty())
        assertTrue(store.downloaded.isEmpty())
        assertFalse(outcome.waitingNetwork)
    }

    @Test
    fun `pause stops work and resume re-queues the same rows`() = runTest {
        provider.contents[1] = FakeProvider.Update("<p>One</p>")
        val engine = engine()
        engine.enqueueNow(bookUrl, listOf(1, 2))

        engine.pauseNow(1)
        assertTrue(store.tasksById.values.all { it.state == DownloadState.PAUSED.wire })
        assertEquals(listOf(1L), scheduler.cancelled)
        assertEquals(0, engine.run(1).completed)

        engine.resumeNow(1)
        assertTrue(store.tasksById.values.all { it.state == DownloadState.QUEUED.wire })
        assertEquals(1, engine.run(1).completed)
    }

    @Test
    fun `delete chapters removes cache-on-read output without a task row`() = runTest {
        val engine = engine()
        val chapter = store.chapterRows.first { it.idx == 1 }
        val stored = files.writeText(1, chapter.chapterId, "<p>cached</p>")
        store.bodies[chapter.chapterId] = dev.mirutime.data.library.ChapterBodyEntity(
            chapterId = chapter.chapterId,
            format = "html",
            path = stored.path,
            bytes = stored.bytes,
            sha256 = stored.sha256,
            fetchedAt = 1,
        )
        store.pages[chapter.chapterId] = dev.mirutime.data.library.ChapterPageEntity(
            chapterId = chapter.chapterId,
            format = "images",
            pagePathsJson = "[]",
        )
        store.downloaded += chapter.chapterId

        val result = engine.deleteChaptersNow(bookUrl, setOf(1))

        assertEquals(1, result.deleted)
        assertEquals(0, result.failed)
        assertTrue(store.bodies.isEmpty())
        assertTrue(store.pages.isEmpty())
        assertTrue(store.downloaded.isEmpty())
        assertFalse(File(stored.path).exists())
        assertTrue(store.statusSnapshot(1)!!.downloadedIndexes.isEmpty())
        assertEquals(0, engine.deleteChaptersNow(bookUrl, setOf(1)).deleted)
    }

    @Test
    fun `delete chapters removes task rows and counts a chapter once`() = runTest {
        val engine = engine()
        val chapter = store.chapterRows.first { it.idx == 1 }
        val stored = files.writeText(1, chapter.chapterId, "<p>cached</p>")
        store.bodies[chapter.chapterId] = dev.mirutime.data.library.ChapterBodyEntity(
            chapterId = chapter.chapterId,
            format = "html",
            path = stored.path,
            bytes = stored.bytes,
            sha256 = stored.sha256,
            fetchedAt = 1,
        )
        store.downloaded += chapter.chapterId
        store.addTask(chapter.chapterId, DownloadState.COMPLETED)

        val result = engine.deleteChaptersNow(bookUrl, setOf(1))

        assertEquals(1, result.deleted)
        assertTrue(store.bodies.isEmpty())
        assertTrue(store.tasksById.isEmpty())
        assertFalse(File(stored.path).exists())
        assertEquals(0, engine.deleteChaptersNow(bookUrl, setOf(1)).deleted)
    }

    @Test
    fun `delete chapters ignores the un-downloaded majority of a large selection`() = runTest {
        val chapters = (1..1000).map { testChapter(it.toLong(), idx = it) }
        store = FakeDownloadStore(bookRow = testBook(totalChapters = 1000), chapters = chapters)
        val engine = engine()
        val target = chapters.first { it.idx == 700 }
        val stored = files.writeText(1, target.chapterId, "<p>cached</p>")
        store.bodies[target.chapterId] = dev.mirutime.data.library.ChapterBodyEntity(
            chapterId = target.chapterId,
            format = "html",
            path = stored.path,
            bytes = stored.bytes,
            sha256 = stored.sha256,
            fetchedAt = 1,
        )
        store.pages[target.chapterId] = dev.mirutime.data.library.ChapterPageEntity(
            chapterId = target.chapterId,
            format = "images",
            pagePathsJson = "[]",
        )

        val result = engine.deleteChaptersNow(bookUrl, (1..1000).toSet())

        assertEquals(1, result.deleted)
        // Only the cached chapter's rows were touched, not the whole selection.
        assertEquals(1, store.deleteThreads.size)
        assertTrue(store.bodies.isEmpty())
        assertTrue(store.pages.isEmpty())
        assertFalse(File(stored.path).exists())
        assertEquals(700..700, provider.chapterDownloadedCalls.single().second)
        assertEquals(0, engine.deleteChaptersNow(bookUrl, (1..1000).toSet()).deleted)
        assertEquals(1, provider.chapterDownloadedCalls.size)
    }

    @Test
    fun `delete chapters runs row and file deletion off the caller thread`() = runTest {
        val engine = engine()
        val chapter = store.chapterRows.first { it.idx == 1 }
        val stored = files.writeText(1, chapter.chapterId, "<p>cached</p>")
        store.bodies[chapter.chapterId] = dev.mirutime.data.library.ChapterBodyEntity(
            chapterId = chapter.chapterId,
            format = "html",
            path = stored.path,
            bytes = stored.bytes,
            sha256 = stored.sha256,
            fetchedAt = 1,
        )
        val callerThread = Thread.currentThread().name

        engine.deleteChaptersNow(bookUrl, setOf(1))

        assertTrue(store.deleteThreads.isNotEmpty())
        assertFalse(store.deleteThreads.any { it == callerThread })
        assertFalse(File(stored.path).exists())
    }

    @Test
    fun `partial delete failure still invalidates provider status`() = runTest {
        val engine = engine()
        val first = store.chapterRows.first { it.idx == 1 }
        val second = store.chapterRows.first { it.idx == 2 }
        listOf(first, second).forEach { chapter ->
            val stored = files.writeText(1, chapter.chapterId, "<p>cached</p>")
            store.bodies[chapter.chapterId] = dev.mirutime.data.library.ChapterBodyEntity(
                chapterId = chapter.chapterId,
                format = "html",
                path = stored.path,
                bytes = stored.bytes,
                sha256 = stored.sha256,
                fetchedAt = 1,
            )
        }
        store.failDeleteBodyChapterId = first.chapterId

        val result = engine.deleteChaptersNow(bookUrl, setOf(1, 2, 99))

        assertEquals(1, result.deleted)
        assertEquals(1, result.failed)
        assertTrue(store.bodies.containsKey(first.chapterId))
        assertFalse(store.bodies.containsKey(second.chapterId))
        assertEquals(1, provider.chapterDownloadedCalls.size)
        assertFalse(provider.chapterDownloadedCalls.single().third)
        assertTrue(logs.any { it.contains("delete-chapters-failed") })

        // Retry the same selection: already-deleted chapters are not counted
        // again, only the failed one is removed.
        store.failDeleteBodyChapterId = null
        val retry = engine.deleteChaptersNow(bookUrl, setOf(1, 2, 99))
        assertEquals(1, retry.deleted)
        assertEquals(0, retry.failed)
        assertTrue(store.bodies.isEmpty())
    }

    @Test
    fun `concurrent deletes count a chapter once and stay idempotent`() = runTest {
        val chapter = store.chapterRows.first { it.idx == 1 }
        val stored = files.writeText(1, chapter.chapterId, "<p>cached</p>")
        store.bodies[chapter.chapterId] = dev.mirutime.data.library.ChapterBodyEntity(
            chapterId = chapter.chapterId,
            format = "html",
            path = stored.path,
            bytes = stored.bytes,
            sha256 = stored.sha256,
            fetchedAt = 1,
        )
        store.downloaded += chapter.chapterId
        store.addTask(chapter.chapterId, DownloadState.COMPLETED)
        // Both calls read the pre-delete snapshot before either one deletes.
        val barrier = CyclicBarrier(2)
        store.chaptersGate = { barrier.await(5, TimeUnit.SECONDS) }
        val engine = engine()

        val results = listOf(
            async(Dispatchers.IO) { engine.deleteChaptersNow(bookUrl, setOf(1)) },
            async(Dispatchers.IO) { engine.deleteChaptersNow(bookUrl, setOf(1)) },
        ).awaitAll()

        assertEquals(1, results.sumOf { it.deleted })
        assertTrue(results.all { it.failed == 0 })
        assertTrue(store.bodies.isEmpty())
        assertTrue(store.pages.isEmpty())
        assertTrue(store.tasksById.isEmpty())
        assertFalse(File(stored.path).exists())
        assertEquals(0, engine.deleteChaptersNow(bookUrl, setOf(1)).deleted)
    }

    @Test
    fun `failed row delete keeps its file until the retry succeeds`() = runTest {
        val chapter = store.chapterRows.first { it.idx == 1 }
        val stored = files.writeText(1, chapter.chapterId, "<p>cached</p>")
        store.bodies[chapter.chapterId] = dev.mirutime.data.library.ChapterBodyEntity(
            chapterId = chapter.chapterId,
            format = "html",
            path = stored.path,
            bytes = stored.bytes,
            sha256 = stored.sha256,
            fetchedAt = 1,
        )
        store.failDeleteBodyChapterId = chapter.chapterId
        val engine = engine()

        val failed = engine.deleteChaptersNow(bookUrl, setOf(1))
        assertEquals(0, failed.deleted)
        assertEquals(1, failed.failed)
        // The row still references the file, so the file must survive.
        assertTrue(store.bodies.containsKey(chapter.chapterId))
        assertTrue(File(stored.path).isFile)

        store.failDeleteBodyChapterId = null
        val retried = engine.deleteChaptersNow(bookUrl, setOf(1))
        assertEquals(1, retried.deleted)
        assertEquals(0, retried.failed)
        assertTrue(store.bodies.isEmpty())
        assertFalse(File(stored.path).exists())
    }

    @Test
    fun `a fresh download cannot commit a row whose file a stale delete removes`() = runTest {
        val chapter = store.chapterRows.first { it.idx == 1 }
        val old = files.writeText(1, chapter.chapterId, "<p>old</p>")
        store.bodies[chapter.chapterId] = dev.mirutime.data.library.ChapterBodyEntity(
            chapterId = chapter.chapterId,
            format = "html",
            path = old.path,
            bytes = old.bytes,
            sha256 = old.sha256,
            fetchedAt = 1,
        )
        store.downloaded += chapter.chapterId
        provider.contents[1] = FakeProvider.Update("<p>new</p>")

        val deleteStarted = CountDownLatch(1)
        val allowDelete = CountDownLatch(1)
        val writeDone = CountDownLatch(1)
        val gated = GatedFileStore(files, chapter.chapterId, deleteStarted, allowDelete, writeDone)
        val engine = engine(fileStore = gated)

        val deleteJob = async(Dispatchers.IO) { engine.deleteChaptersNow(bookUrl, setOf(1)) }
        assertTrue(deleteStarted.await(5, TimeUnit.SECONDS))

        val downloadJob = async(Dispatchers.IO) {
            engine.enqueueNow(bookUrl, listOf(1))
            engine.run(1)
        }
        // A download that can write while delete is between rows and files is
        // exactly the old inconsistency window; give it time to hit it.
        writeDone.await(500, TimeUnit.MILLISECONDS)
        allowDelete.countDown()
        deleteJob.await()
        downloadJob.await()

        val body = store.bodies[chapter.chapterId]
        assertNotNull(body)
        assertTrue(File(body!!.path).isFile)
    }

    @Test
    fun `cancel removes partial output and marks the task cancelled`() = runTest {
        val engine = engine()
        engine.enqueueNow(bookUrl, listOf(1))
        val chapter = store.chapterRows.first { it.idx == 1 }
        val stored = files.writeText(1, chapter.chapterId, "<p>partial</p>")
        store.bodies[chapter.chapterId] = dev.mirutime.data.library.ChapterBodyEntity(
            chapterId = chapter.chapterId,
            format = "html",
            path = stored.path,
            bytes = stored.bytes,
            sha256 = stored.sha256,
            fetchedAt = 1,
        )
        store.downloaded += chapter.chapterId

        engine.cancelNow(1)

        assertEquals(DownloadState.CANCELLED.wire, store.tasksById.values.single().state)
        assertTrue(store.bodies.isEmpty())
        assertFalse(File(stored.path).exists())
        assertTrue(store.downloaded.isEmpty())
        assertTrue(scheduler.cancelled.contains(1L))
    }

    @Test
    fun `a fresh engine resumes tasks persisted by the previous process`() = runTest {
        provider.contents[1] = FakeProvider.Update("<p>One</p>")
        engine().enqueueNow(bookUrl, listOf(1))
        assertEquals(1, store.tasksById.size)

        // Process death: new engine instance, same Room rows and files.
        val restarted = engine()
        val outcome = restarted.run(1)

        assertEquals(1, outcome.completed)
        assertEquals(DownloadState.COMPLETED.wire, store.tasksById.values.single().state)
    }

    @Test
    fun `failed task can be retried after the source recovers`() = runTest {
        val engine = engine()
        engine.enqueueNow(bookUrl, listOf(1))
        engine.run(1)
        assertEquals(DownloadState.FAILED.wire, store.tasksById.values.single().state)

        provider.contents[1] = FakeProvider.Update("<p>Recovered</p>")
        engine.retryNow(1)
        assertEquals(DownloadState.QUEUED.wire, store.tasksById.values.single().state)
        engine.run(1)
        assertEquals(DownloadState.COMPLETED.wire, store.tasksById.values.single().state)
    }

    @Test
    fun `local books are never download targets`() = runTest {
        store.bookRow = testBook(url = "local://book/1")

        val result = engine().enqueueNow("local://book/1", listOf(1))

        assertEquals(EnqueueFailure.LOCAL_BOOK, result.reason)
        assertTrue(store.tasksById.isEmpty())
        assertTrue(scheduler.enqueued.isEmpty())
    }

    @Test
    fun `large enqueue upserts in bounded chunks`() = runTest {
        val chapters = (1..450).map { testChapter(it.toLong(), idx = it) }
        store = FakeDownloadStore(bookRow = testBook(totalChapters = 450), chapters = chapters)

        engine().enqueueNow(bookUrl, null)

        assertEquals(listOf(200, 200, 50), store.saveTaskChunks)
        assertEquals(450, store.tasksById.size)
    }

    @Test
    fun `one middle chapter failure does not abort the remaining queue`() = runTest {
        val chapters = (1..100).map { testChapter(it.toLong(), idx = it) }
        store = FakeDownloadStore(bookRow = testBook(totalChapters = 100), chapters = chapters)
        (1..100).forEach { provider.contents[it] = FakeProvider.Update("<p>$it</p>") }
        provider.failures[50] = IllegalStateException("boom https://secret.test/x?token=1")
        val engine = engine()

        engine.enqueueNow(bookUrl, (1..100).toList())
        val outcome = engine.run(1, attempt = 1)

        assertEquals(99, outcome.completed)
        assertEquals(1, outcome.failed)
        assertEquals(0, outcome.retryable)
        assertEquals(0, outcome.pending)
        val failed = store.tasksById.values.first { it.chapterId == 50L }
        assertEquals(DownloadState.FAILED.wire, failed.state)
        assertTrue(store.tasksById.values.count { it.state == DownloadState.COMPLETED.wire } == 99)
        val summary = logs.last()
        assertTrue(summary.contains("completed=99"))
        assertTrue(summary.contains("failed=1"))
        assertTrue(summary.contains("retryable=0"))
        val failureLog = logs.first { it.contains("chapterId=50 ") && it.contains("state=FAILED") }
        // Shared redaction: the URL becomes host+path, the query never survives.
        assertTrue(failureLog.contains("secret.test/x"))
        assertFalse(failureLog.contains("https://"))
        assertFalse(failureLog.contains("token=1"))
    }

    @Test
    fun `typed chapter failure stores the shared report, not the raw cause`() = runTest {
        provider.failures[1] = ChapterDownloadException(
            ChapterFailureKind.AUTH_REQUIRED,
            retryable = false,
            message = "source=test op=download HTTP 403 Forbidden",
            pluginError = PluginError.Network(
                cause = "network",
                status = 403,
                reason = "Forbidden https://site.example/ch/7?token=SECRET",
                host = "site.example",
                path = "/ch/7",
            ),
        )

        engine().apply {
            enqueueNow(bookUrl, listOf(1))
            run(1)
        }

        val error = store.tasksById.values.single().error.orEmpty()
        assertTrue(error, "HTTP 403 Forbidden" in error)
        assertTrue(error, "request=site.example/ch/7" in error)
        assertTrue(error, "code=PLG-403" in error)
        assertFalse(error, "https://" in error)
        assertFalse(error, "SECRET" in error)
    }

    @Test
    fun `cloudflare pauses the book and keeps completed chapters`() = runTest {
        val engine = engine()
        provider.contents[1] = FakeProvider.Update("<p>ok</p>")
        provider.failures[2] = ChapterDownloadException(
            ChapterFailureKind.CLOUDFLARE,
            retryable = false,
            message = "Cloudflare verification required",
        )

        engine.enqueueNow(bookUrl, listOf(1, 2, 3))
        val outcome = engine.run(1, attempt = 1)

        assertEquals(1, outcome.completed)
        assertEquals(0, outcome.failed)
        assertEquals(0, outcome.retryable)
        assertTrue(outcome.needsSourceAction)
        assertFalse(outcome.shouldRetry)
        val byChapter = store.tasksById.values.associateBy { it.chapterId }
        assertEquals(DownloadState.COMPLETED.wire, byChapter[1L]!!.state)
        assertEquals(DownloadState.NEEDS_SOURCE_ACTION.wire, byChapter[2L]!!.state)
        // The unattempted sibling is paused too, not mass-failed.
        assertEquals(DownloadState.NEEDS_SOURCE_ACTION.wire, byChapter[3L]!!.state)
        assertTrue(
            byChapter.values.filter { it.state == DownloadState.NEEDS_SOURCE_ACTION.wire }
                .all { it.error?.contains("required") == true },
        )
        assertTrue(logs.any { it.contains("kind=CLOUDFLARE retryable=false") })
        assertTrue(logs.any { it.contains("result=needs-source-action") })
    }

    @Test
    fun `auth and rate limit also pause the book`() = runTest {
        val engine = engine()
        provider.failures[1] = ChapterDownloadException(
            ChapterFailureKind.AUTH_REQUIRED,
            retryable = false,
            message = "Source login required",
        )
        provider.failures[2] = ChapterDownloadException(
            ChapterFailureKind.RATE_LIMITED,
            retryable = false,
            message = "Rate limited",
        )

        engine.enqueueNow(bookUrl, listOf(1, 2))
        val outcome = engine.run(1, attempt = 1)

        assertTrue(outcome.needsSourceAction)
        assertTrue(
            store.tasksById.values.all {
                it.state == DownloadState.NEEDS_SOURCE_ACTION.wire
            },
        )
    }

    @Test
    fun `retry after source action requeues only unfinished chapters`() = runTest {
        val engine = engine()
        provider.contents[1] = FakeProvider.Update("<p>ok</p>")
        provider.failures[2] = ChapterDownloadException(
            ChapterFailureKind.CLOUDFLARE,
            retryable = false,
            message = "Cloudflare verification required",
        )
        engine.enqueueNow(bookUrl, listOf(1, 2, 3))
        engine.run(1, attempt = 1)

        provider.failures.clear()
        provider.contents[2] = FakeProvider.Update("<p>two</p>")
        provider.contents[3] = FakeProvider.Update("<p>three</p>")
        engine.retryNow(1)

        val byChapter = store.tasksById.values.associateBy { it.chapterId }
        assertEquals(DownloadState.COMPLETED.wire, byChapter[1L]!!.state)
        assertEquals(DownloadState.QUEUED.wire, byChapter[2L]!!.state)
        assertEquals(DownloadState.QUEUED.wire, byChapter[3L]!!.state)
        assertEquals(listOf(1L), scheduler.enqueued.takeLast(1))
        // Retry on a source-blocked book goes through the source-action bridge.
        assertTrue(logs.any { it.contains("action=resume-source bookId=1 queued=2") })

        val outcome = engine.run(1, attempt = 1)
        assertEquals(2, outcome.completed)
        assertEquals(
            3,
            store.tasksById.values.count { it.state == DownloadState.COMPLETED.wire },
        )
    }

    @Test
    fun `source action resume keeps completed chapters and re-arms parked rows`() = runTest {
        val engine = engine()
        provider.contents[1] = FakeProvider.Update("<p>ok</p>")
        provider.failures[2] = ChapterDownloadException(
            ChapterFailureKind.CLOUDFLARE,
            retryable = false,
            message = "Cloudflare verification required",
        )
        engine.enqueueNow(bookUrl, listOf(1, 2, 3))
        engine.run(1, attempt = 1)

        engine.resumeAfterSourceAction(1)

        val byChapter = store.tasksById.values.associateBy { it.chapterId }
        assertEquals(DownloadState.COMPLETED.wire, byChapter[1L]!!.state)
        assertEquals(DownloadState.QUEUED.wire, byChapter[2L]!!.state)
        assertEquals(DownloadState.QUEUED.wire, byChapter[3L]!!.state)
        assertTrue(byChapter[2L]!!.error == null)
        assertTrue(logs.any { it.contains("action=resume-source bookId=1 queued=2") })
        assertEquals(1L, scheduler.enqueued.last())
    }

    @Test
    fun `source action resume re-arms legacy auth failures but not terminal ones`() = runTest {
        store.addTask(
            chapterId = 1,
            state = DownloadState.COMPLETED,
        )
        store.addTask(
            chapterId = 2,
            state = DownloadState.FAILED,
            error = "Cloudflare verification required",
        )
        store.addTask(
            chapterId = 3,
            state = DownloadState.FAILED,
            error = "Chapter not found",
        )
        val engine = engine()

        engine.resumeAfterSourceAction(1)

        val byChapter = store.tasksById.values.associateBy { it.chapterId }
        assertEquals(DownloadState.COMPLETED.wire, byChapter[1L]!!.state)
        assertEquals(DownloadState.QUEUED.wire, byChapter[2L]!!.state)
        assertEquals(DownloadState.FAILED.wire, byChapter[3L]!!.state)
        assertEquals(listOf(1L), scheduler.enqueued)
    }

    @Test
    fun `network failure parks as waiting and retries without failing the book`() = runTest {
        val engine = engine()
        provider.failures[1] = ChapterDownloadException(
            ChapterFailureKind.NETWORK,
            retryable = true,
            message = "Network error while fetching the chapter",
        )

        engine.enqueueNow(bookUrl, listOf(1, 2))
        val first = engine.run(1, attempt = 1)

        assertEquals(0, first.retryable)
        assertTrue(first.waitingNetwork)
        assertTrue(first.shouldRetry)
        val byChapter = store.tasksById.values.associateBy { it.chapterId }
        assertEquals(DownloadState.WAITING_NETWORK.wire, byChapter[1L]!!.state)
        assertEquals(DownloadState.QUEUED.wire, byChapter[2L]!!.state)
        assertTrue(logs.any { it.contains("result=waiting-network") })

        // The bounded WorkManager attempt reruns the parked row directly.
        provider.failures.clear()
        provider.contents[1] = FakeProvider.Update("<p>one</p>")
        provider.contents[2] = FakeProvider.Update("<p>two</p>")
        val second = engine.run(1, attempt = 2)

        assertEquals(2, second.completed)
        assertEquals(0, second.failed)
        assertTrue(
            store.tasksById.values.all { it.state == DownloadState.COMPLETED.wire },
        )
    }

    @Test
    fun `pause and cancel stay responsive while waiting for network`() = runTest {
        val engine = engine()
        provider.failures[1] = ChapterDownloadException(
            ChapterFailureKind.NETWORK,
            retryable = true,
            message = "Network error",
        )
        engine.enqueueNow(bookUrl, listOf(1))
        engine.run(1, attempt = 1)
        assertEquals(
            DownloadState.WAITING_NETWORK.wire,
            store.tasksById.values.single().state,
        )

        engine.pauseNow(1)
        assertEquals(DownloadState.PAUSED.wire, store.tasksById.values.single().state)
        engine.resumeNow(1)
        assertEquals(DownloadState.QUEUED.wire, store.tasksById.values.single().state)

        // Cancel is still allowed before the retry actually succeeds.
        engine.cancelNow(1)
        assertEquals(DownloadState.CANCELLED.wire, store.tasksById.values.single().state)
        assertTrue(store.bodies.isEmpty())
    }

    @Test
    fun `final attempt parks network leftovers instead of leaving queued rows`() = runTest {
        val engine = engine()
        provider.failures[1] = ChapterDownloadException(
            ChapterFailureKind.NETWORK,
            retryable = true,
            message = "Network error",
        )
        engine.enqueueNow(bookUrl, listOf(1, 2, 3))
        val outcome = engine.run(1, attempt = DownloadRetryPolicy.MAX_ATTEMPTS)

        assertEquals(
            DownloadWorkDecision.EXHAUSTED,
            DownloadWorkPolicy.decide(outcome, DownloadRetryPolicy.MAX_ATTEMPTS),
        )
        engine.parkWaitingNetwork(1, "No network; retry when connected")

        assertTrue(
            store.tasksById.values.none {
                it.state == DownloadState.QUEUED.wire ||
                    it.state == DownloadState.RUNNING.wire
            },
        )
        assertTrue(
            store.tasksById.values.all { it.state == DownloadState.WAITING_NETWORK.wire },
        )
        assertTrue(logs.any { it.contains("pending-parked bookId=1 state=WAITING_NETWORK count=3") })
    }

    @Test
    fun `failPending never turns a source block into FAILED`() = runTest {
        val engine = engine()
        provider.failures[1] = ChapterDownloadException(
            ChapterFailureKind.CLOUDFLARE,
            retryable = false,
            message = "Cloudflare verification required",
        )
        engine.enqueueNow(bookUrl, listOf(1, 2))
        engine.run(1, attempt = 1)

        engine.failPending(1, "Retry attempts exhausted")

        assertTrue(
            store.tasksById.values.all {
                it.state == DownloadState.NEEDS_SOURCE_ACTION.wire
            },
        )
    }

    @Test
    fun `chapter delay runs between successes and pause stops the next chapter`() = runTest {
        provider.contents[1] = FakeProvider.Update("<p>one</p>")
        provider.contents[2] = FakeProvider.Update("<p>two</p>")
        val delays = mutableListOf<Long>()
        lateinit var engine: DownloadEngine
        engine = engine(
            chapterDelayMs = { 2_500L },
            sleep = { millis ->
                delays += millis
                engine.pauseNow(1)
            },
        )
        engine.enqueueNow(bookUrl, listOf(1, 2))

        val outcome = engine.run(1, attempt = 1)

        assertEquals(listOf(2_500L), delays)
        assertEquals(1, outcome.completed)
        val byChapter = store.tasksById.values.associateBy { it.chapterId }
        assertEquals(DownloadState.COMPLETED.wire, byChapter[1L]!!.state)
        assertEquals(DownloadState.PAUSED.wire, byChapter[2L]!!.state)
        assertTrue(logs.any { it.contains("chapterDelayMs=2500") })
    }

    @Test
    fun `chapter delay asks for the book install id so a per-plugin override wins`() = runTest {
        store.bookRow = testBook().copy(installId = "plugin-a")
        provider.contents[1] = FakeProvider.Update("<p>one</p>")
        provider.contents[2] = FakeProvider.Update("<p>two</p>")
        val requestedSources = mutableListOf<String>()
        var delays = 0
        val engine = engine(
            chapterDelayMs = { sourceId ->
                requestedSources += sourceId
                if (sourceId == "plugin-a") 0L else 9_999L
            },
            sleep = { delays++ },
        )
        engine.enqueueNow(bookUrl, listOf(1, 2))

        val outcome = engine.run(1, attempt = 1)

        assertEquals(2, outcome.completed)
        assertEquals(listOf("plugin-a"), requestedSources)
        assertEquals(0, delays)
        assertFalse(logs.any { it.contains("chapterDelayMs=") })
    }

    @Test
    fun `no delay after the last successful chapter`() = runTest {
        provider.contents[1] = FakeProvider.Update("<p>one</p>")
        var delays = 0
        val engine = engine(
            chapterDelayMs = { 2_000L },
            sleep = { delays++ },
        )
        engine.enqueueNow(bookUrl, listOf(1))

        assertEquals(1, engine.run(1, attempt = 1).completed)
        assertEquals(0, delays)
    }

    @Test
    fun `cancel keeps a cancelled task out of the run`() = runTest {
        val engine = engine()
        engine.enqueueNow(bookUrl, listOf(1))
        engine.cancelNow(1)

        val outcome = engine.run(1)

        assertEquals(0, outcome.completed)
        assertEquals(0, outcome.failed)
        assertEquals(0, outcome.retryable)
        assertEquals(DownloadState.CANCELLED.wire, store.tasksById.values.single().state)
    }

    @Test
    fun `onTextChapterDownloaded fires right after each saved text chapter`() = runTest {
        provider.contents[1] = FakeProvider.Update("<p>one</p>")
        provider.contents[2] = FakeProvider.Update("<p>two</p>")
        val woken = mutableListOf<Long>()
        val engine = engine(onTextChapterDownloaded = { woken += it })
        engine.enqueueNow(bookUrl, listOf(1, 2))

        val outcome = engine.run(1)

        assertEquals(2, outcome.completed)
        assertEquals(listOf(1L, 1L), woken)
    }

    @Test
    fun `processText caches valid inline images and completes when one image fails`() = runTest {
        val goodUrl = "https://cdn.example/good.jpg"
        val badUrl = "https://cdn.example/bad.jpg"
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        provider.contents[1] = FakeProvider.Update(
            "<p>intro</p><p><img src=\"$goodUrl\"/><img src=\"$badUrl\"/></p>",
        )
        val attempts = mutableMapOf<String, Int>()
        val engine = engine(
            pageFetcher = { _, url ->
                val count = (attempts[url] ?: 0) + 1
                attempts[url] = count
                when (url) {
                    goodUrl -> if (count == 1) null else jpeg
                    else -> "<html>404</html>".toByteArray()
                }
            },
        )
        engine.enqueueNow(bookUrl, listOf(1))

        val outcome = engine.run(1)

        assertEquals(1, outcome.completed)
        assertEquals(0, outcome.failed)
        assertEquals(2, attempts[goodUrl])
        assertEquals(3, attempts[badUrl])
        val chapterId = store.chapterRows.first { it.idx == 1 }.chapterId
        assertEquals(jpeg.size, files.readChapterImage(1L, chapterId, goodUrl)?.size)
        assertEquals(null, files.readChapterImage(1L, chapterId, badUrl))
    }

    @Test
    fun `manga pages are spaced by pageDelayMs not chapterDelayMs`() = runTest {
        store.bookRow = testBook(contentType = "Manga")
        provider.pageUrls[1] = listOf(
            "https://cdn.test/1.jpg",
            "https://cdn.test/2.png",
            "https://cdn.test/3.jpg",
        )
        val delays = mutableListOf<Long>()
        val engine = engine(
            pageFetcher = { _, url -> url.toByteArray() },
            chapterDelayMs = { 9_999L },
            pageDelayMs = { 1_500L },
            sleep = { delays += it },
        )

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertEquals(1, outcome.completed)
        assertEquals(listOf(1_500L, 1_500L), delays)
        assertTrue(
            logs.any { it.contains("pageDelayMs=1500") && it.contains("between=manga-pages") },
        )
        assertFalse(logs.any { it.contains("chapterDelayMs=") })
    }

    @Test
    fun `a single manga page runs without delay`() = runTest {
        store.bookRow = testBook(contentType = "Manga")
        provider.pageUrls[1] = listOf("https://cdn.test/1.jpg")
        val delays = mutableListOf<Long>()
        val engine = engine(
            pageFetcher = { _, url -> url.toByteArray() },
            chapterDelayMs = { 9_999L },
            pageDelayMs = { 1_500L },
            sleep = { delays += it },
        )

        engine.enqueueNow(bookUrl, listOf(1))

        assertEquals(1, engine.run(1).completed)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun `pause during manga page delay stops before the next page`() = runTest {
        store.bookRow = testBook(contentType = "Manga")
        val urls = listOf("https://cdn.test/1.jpg", "https://cdn.test/2.png")
        provider.pageUrls[1] = urls
        val fetches = mutableMapOf<String, Int>()
        var engine: DownloadEngine? = null
        engine = engine(
            pageFetcher = { _, url ->
                fetches[url] = (fetches[url] ?: 0) + 1
                url.toByteArray()
            },
            pageDelayMs = { 500L },
            sleep = { engine!!.pauseNow(1) },
        )

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertEquals(0, outcome.completed)
        assertEquals(1, fetches[urls[0]])
        assertEquals(null, fetches[urls[1]])
        assertTrue(store.pages.isEmpty())
        assertTrue(logs.any { it.contains("pageDelayMs=500") && it.contains("between=manga-pages") })
    }

    @Test
    fun `inline images are spaced between uncached fetches by pageDelayMs`() = runTest {
        val urls = listOf(
            "https://cdn.example/1.jpg",
            "https://cdn.example/2.jpg",
            "https://cdn.example/3.jpg",
        )
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        provider.contents[1] = FakeProvider.Update(
            urls.joinToString(prefix = "<p>", postfix = "</p>") { "<img src=\"$it\"/>" },
        )
        val delays = mutableListOf<Long>()
        val engine = engine(
            pageFetcher = { _, _ -> jpeg },
            chapterDelayMs = { 9_999L },
            pageDelayMs = { 1_250L },
            sleep = { delays += it },
        )

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertEquals(1, outcome.completed)
        assertEquals(listOf(1_250L, 1_250L), delays)
        assertTrue(
            logs.any { it.contains("pageDelayMs=1250") && it.contains("between=inline-images") },
        )
        assertFalse(logs.any { it.contains("chapterDelayMs=") })
    }

    @Test
    fun `a single uncached inline image runs without delay`() = runTest {
        val url = "https://cdn.example/only.jpg"
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        provider.contents[1] = FakeProvider.Update("<p><img src=\"$url\"/></p>")
        val delays = mutableListOf<Long>()
        val engine = engine(
            pageFetcher = { _, _ -> jpeg },
            chapterDelayMs = { 9_999L },
            pageDelayMs = { 1_250L },
            sleep = { delays += it },
        )

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertEquals(1, outcome.completed)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun `cached inline images run without delay`() = runTest {
        val urls = listOf(
            "https://cdn.example/cached-1.jpg",
            "https://cdn.example/cached-2.jpg",
        )
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        provider.contents[1] = FakeProvider.Update(
            urls.joinToString(prefix = "<p>", postfix = "</p>") { "<img src=\"$it\"/>" },
        )
        val chapterId = store.chapterRows.first { it.idx == 1 }.chapterId
        files.registerChapterImages(1L, chapterId, urls)
        urls.forEach { files.writeChapterImage(1L, chapterId, it, jpeg) }
        val delays = mutableListOf<Long>()
        val engine = engine(
            pageFetcher = { _, _ -> error("cached images must not be fetched") },
            chapterDelayMs = { 9_999L },
            pageDelayMs = { 1_250L },
            sleep = { delays += it },
        )

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertEquals(1, outcome.completed)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun `pause during inline image delay stops before fetching the next image`() = runTest {
        val urls = listOf(
            "https://cdn.example/1.jpg",
            "https://cdn.example/2.jpg",
        )
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        provider.contents[1] = FakeProvider.Update(
            urls.joinToString(prefix = "<p>", postfix = "</p>") { "<img src=\"$it\"/>" },
        )
        val fetches = mutableMapOf<String, Int>()
        var engine: DownloadEngine? = null
        engine = engine(
            pageFetcher = { _, url ->
                fetches[url] = (fetches[url] ?: 0) + 1
                jpeg
            },
            pageDelayMs = { 500L },
            sleep = { engine!!.pauseNow(1) },
        )

        engine.enqueueNow(bookUrl, listOf(1))
        val outcome = engine.run(1)

        assertEquals(0, outcome.completed)
        assertEquals(1, fetches[urls[0]])
        assertEquals(null, fetches[urls[1]])
        assertFalse(logs.any { it.contains("novel-image-download-failed") })
        assertTrue(store.bodies.isEmpty())
        assertTrue(logs.any { it.contains("pageDelayMs=500") && it.contains("between=inline-images") })
    }

    @Test
    fun `chapter delay runs after a failed chapter before the next candidate`() = runTest {
        provider.contents[2] = FakeProvider.Update("<p>two</p>")
        val delays = mutableListOf<Long>()
        val engine = engine(
            chapterDelayMs = { 1_500L },
            sleep = { delays += it },
        )
        engine.enqueueNow(bookUrl, listOf(1, 2))

        val outcome = engine.run(1)

        assertEquals(1, outcome.failed)
        assertEquals(1, outcome.completed)
        assertEquals(listOf(1_500L), delays)
        assertTrue(
            logs.any { it.contains("chapterDelayMs=1500") && it.contains("between=chapters") },
        )
    }

    @Test
    fun `no chapter delay after a stopped chapter`() = runTest {
        provider.contents[1] = FakeProvider.Update("<p>one</p>")
        provider.contents[2] = FakeProvider.Update("<p>two</p>")
        provider.onContent = { store.bookRow = null }
        val delays = mutableListOf<Long>()
        val engine = engine(
            chapterDelayMs = { 1_500L },
            sleep = { delays += it },
        )
        engine.enqueueNow(bookUrl, listOf(1, 2))

        val outcome = engine.run(1)

        assertEquals(0, outcome.completed)
        assertTrue(delays.isEmpty())
    }
}

/** Blocks the first chapter-file delete so a delete/download race is testable. */
private class GatedFileStore(
    private val delegate: DownloadFileStore,
    private val gatedChapterId: Long,
    private val deleteStarted: CountDownLatch,
    private val allowDelete: CountDownLatch,
    private val writeDone: CountDownLatch,
) : DownloadFileStore by delegate {
    private val gated = AtomicBoolean(false)

    override fun writeText(bookId: Long, chapterId: Long, html: String): StoredText {
        val stored = delegate.writeText(bookId, chapterId, html)
        if (chapterId == gatedChapterId) writeDone.countDown()
        return stored
    }

    override fun deleteChapterFiles(bookId: Long, chapterId: Long) {
        if (chapterId == gatedChapterId && gated.compareAndSet(false, true)) {
            deleteStarted.countDown()
            allowDelete.await(5, TimeUnit.SECONDS)
        }
        delegate.deleteChapterFiles(bookId, chapterId)
    }

    override fun deleteChapterFiles(bookId: Long, chapterId: Long, bodyPath: String?) {
        if (chapterId == gatedChapterId && gated.compareAndSet(false, true)) {
            deleteStarted.countDown()
            allowDelete.await(5, TimeUnit.SECONDS)
        }
        delegate.deleteChapterFiles(bookId, chapterId, bodyPath)
    }
}
