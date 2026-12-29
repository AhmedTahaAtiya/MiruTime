package dev.mirutime.app.features.manga

import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import java.io.File
import kotlinx.coroutines.flow.StateFlow

/** Optional display context for manga translation logs; never a cache key or engine input. */
data class MangaChapterContext(
    val bookTitle: String? = null,
    val chapterTitle: String? = null,
)

/** Where a book's manga translation should go, resolved from the user's translation settings. */
data class MangaTranslationTarget(
    val provider: ProviderId,
    val source: LanguageCode?,
    val target: LanguageCode,
    val prompt: PromptSpec?,
)

/** Progress of a whole-chapter manga translation, shown on the book page and in the chapter list. */
enum class MangaChapterStatus { Queued, Running, Ready, Partial, Failed }

data class MangaChapterState(
    val status: MangaChapterStatus,
    val done: Int = 0,
    val total: Int = 0,
)

/** Health of the isolated engine process; a death is surfaced instead of silently using stale pages. */
sealed interface MangaEngineStatus {
    data object Unavailable : MangaEngineStatus
    data object Connecting : MangaEngineStatus
    data object Ready : MangaEngineStatus
    data class Died(val stage: String) : MangaEngineStatus
}

/**
 * Manga lettering, when this build supports it. The plain build returns null everywhere and the
 * reader behaves exactly as before.
 */
interface MangaArtifacts {
    /** Page URLs whose lettered artifact is ready; a page reloads when it enters this set. */
    val translatedPages: StateFlow<Set<String>>

    /** Bumped whenever a page artifact is rewritten; a reload follows even if the URL was ready. */
    val pageRevisions: StateFlow<Map<String, Int>>

    /** The lettered page file, or null when this page is not translated (show the source). */
    suspend fun pageFile(url: String): File?

    /**
     * The reader entered a manga chapter. Chapter mode translates the whole chapter up front and
     * prefetches [nextChapterIndex]/[nextChapterUrl] behind it; page mode keeps only the window
     * around [index] warm.
     */
    fun onPageVisible(
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String,
        pageUrls: List<String>,
        index: Int,
        nextChapterIndex: Int?,
        nextChapterUrl: String?,
        nextPageUrls: List<String> = emptyList(),
    )

    /** Re-translates every page of a chapter from scratch; stored sources are reused. */
    suspend fun retranslateChapter(
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String,
        urls: List<String> = emptyList(),
    ): Boolean

    /** Pages done out of the pages being prepared, or null when idle. */
    val progress: StateFlow<Pair<Int, Int>?>

    /** Per-chapter job progress, keyed by chapter URL. */
    val chapterStates: StateFlow<Map<String, MangaChapterState>>

    /** Translates every page of a chapter, downloading the sources as needed. */
    fun translateChapter(bookUrl: String, chapterIndex: Int, chapterUrl: String)

    /** Deletes one chapter's lettered pages and clears its badge ("delete translations"). */
    suspend fun clearChapter(bookUrl: String, chapterIndex: Int, chapterUrl: String)

    /** Stops every running chapter/page translation and clears the progress counters. */
    fun cancelTranslation()

    /** Reader left this chapter: stop its job and the page window, leave other chapters alone. */
    fun cancelChapter(chapterUrl: String)
}
