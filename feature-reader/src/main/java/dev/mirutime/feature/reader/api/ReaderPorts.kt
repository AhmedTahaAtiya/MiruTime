package dev.mirutime.feature.reader.api

import dev.mirutime.app.features.reader.document.ReaderBook
import dev.mirutime.app.features.reader.document.ReaderDocument
import dev.mirutime.feature.reader.SavedReading
import dev.mirutime.glossary.OffsetMap
import dev.mirutime.glossary.RenderedTermRange
import kotlinx.coroutines.flow.StateFlow

/** Internal request header telling Coil's local-image lane to drop any cached copy and refetch. */
const val MIRU_BYPASS_LOCAL_IMAGE_HEADER = "X-Miru-Bypass-Local"

/** Everything the reader session needs from book storage. */
interface ReaderContentSource {
    suspend fun book(bookUrl: String): ReaderBook?
    suspend fun document(bookUrl: String, chapterIndex: Int): ReaderDocument?

    /**
     * Records that the user is reading [chapterIndex] of [bookUrl] now:
     * moves the book's last-read chapter/history. Called by the session when
     * its active chapter changes, not on every document fetch.
     */
    suspend fun onActiveChapter(bookUrl: String, chapterIndex: Int) = Unit

    /**
     * Parses a chapter for bulk translation; recording reading history is
     * left to [onActiveChapter].
     */
    suspend fun documentForTranslation(bookUrl: String, chapterIndex: Int): ReaderDocument? =
        document(bookUrl, chapterIndex)

    /**
     * Parses a chapter behind the visible one; prefetch and previous-chapter
     * loads do not record reading history.
     */
    suspend fun documentForPrefetch(bookUrl: String, chapterIndex: Int): ReaderDocument? =
        document(bookUrl, chapterIndex)

    /**
     * A user-initiated retry: the app must refetch from the source and must not
     * serve a cached body (an old parse or an error page may be behind it).
     */
    suspend fun documentForRetry(bookUrl: String, chapterIndex: Int): ReaderDocument? =
        document(bookUrl, chapterIndex)

    /**
     * Parses a chapter after cleanup rules changed so the open chapter can be
     * re-read; recording reading history is left to [onActiveChapter].
     */
    suspend fun documentForRulesReload(
        bookUrl: String,
        chapterIndex: Int,
        allowTranslationOnly: Boolean = false,
    ): ReaderDocument? = document(bookUrl, chapterIndex)

    suspend fun markRead(bookUrl: String, chapterIndex: Int, read: Boolean)
}

/** Persistence for the last reading position. */
interface ReaderPositionStore {
    suspend fun load(bookUrl: String): SavedReading?
    suspend fun save(bookUrl: String, saved: SavedReading)
    suspend fun clear(bookUrl: String)
}

/** Records active reading intervals. */
interface ReaderSessionTracker {
    suspend fun start(bookUrl: String, chapterIndex: Int)
    suspend fun switch(bookUrl: String, chapterIndex: Int)
    suspend fun stop()
    suspend fun resume()
}

/** Effective text cleanup rules (global + per-book), owned by app settings. */
interface ReaderTextRules {
    fun effectiveRules(bookUrl: String?): List<dev.mirutime.core.text.RegexRule>

    /** Bumped on every rule edit; the translation port recomputes from it. */
    val revision: StateFlow<Long>

    /** Bumped only when original-applicable rules change; the reader re-parses. */
    val originalRevision: StateFlow<Long>
}

/** Reader-facing settings that are not part of ReaderStyle. */
interface ReaderSettingsPort {
    val parallelEnabled: Boolean
    val parallelOrder: String
}

enum class ReaderTranslationStatus { Loading, Ready, Failed }

/** Actionable failure reasons; null keeps the generic failed label. */
enum class ReaderTranslationFailure { LocalNetworkRequired, CleartextNotAllowed }

/** Resolved glossary representation of one translated block for reader UI. */
@androidx.compose.runtime.Immutable
data class ReaderGlossaryBlock(
    val plainText: String,
    val renderedText: String,
    val clickableSpans: List<RenderedTermRange> = emptyList(),
    val offsetMap: OffsetMap = OffsetMap.identity(plainText.length),
)

/** One chapter's translation state, mirrored from the app translation cache. */
data class ReaderChapterTranslation(
    val status: ReaderTranslationStatus,
    val translations: Map<Int, String>,
    val configKey: String,
    // Owning book: the reader must never show another book's translation.
    val bookUrl: String,
    val failure: ReaderTranslationFailure? = null,
    val renderedBlocks: Map<Int, ReaderGlossaryBlock> = emptyMap(),
    val glossaryRevision: Long = 0L,
)

/** The resolved translation pair of a book; null when translation is off. */
data class ReaderTranslationMode(
    val source: String,
    val target: String,
    val provider: String,
    val full: Boolean = false,
    val chapterTitles: Boolean = true,
) {
    val hasPair: Boolean get() = source.isNotBlank() && target.isNotBlank() && source != target
}

/** Metadata translation entry already keyed by its active config. */
data class ReaderBookMetadata(
    val configKey: String,
    val title: String?,
    val chapterTitles: Map<Int, String>,
)

/** Translation state, metadata and actions the reader UI needs. */
interface ReaderTranslationPort {
    val state: StateFlow<Map<String, ReaderChapterTranslation>>
    val metadata: StateFlow<Map<String, ReaderBookMetadata>>

    fun activeMode(bookUrl: String): ReaderTranslationMode?
    fun providerLabel(provider: String): String

    /** Ensures the chapter is translated when an active config exists. */
    fun ensureChapter(bookUrl: String, chapterIndex: Int, document: ReaderDocument)

    /**
     * Publishes a cached translation for [document] before it renders. Never
     * starts the engine; a miss leaves [ensureChapter] as the fallback.
     */
    suspend fun preloadChapter(bookUrl: String, document: ReaderDocument) {}
    fun forget(chapterUrls: Collection<String>)

    /**
     * Forces a fresh translation of one chapter: cached rows and the in-memory
     * entry are dropped, the chapter is re-read from the source and submitted
     * again. Used by the reader header when a provider skipped part of the text.
     */
    suspend fun retranslateChapter(bookUrl: String, chapterIndex: Int): Boolean = false

    /**
     * Cache identity of the translation for [document], so the reader can hide
     * an entry produced for an older parse of the same chapter URL.
     */
    fun chapterConfigKey(bookUrl: String, document: ReaderDocument): String? = null

    /**
     * Effective prompt identity for [bookUrl]; the reader keys its cached
     * config map by it so a prompt change is not hidden behind a mode memo.
     */
    fun promptKey(bookUrl: String): String = ""

    /** Active FULL-mode metadata config token, or null when metadata is off. */
    fun metadataConfigKey(bookUrl: String): String?
    suspend fun hydrateMetadata(bookUrl: String)
    fun submitChapterTitles(bookUrl: String, title: String, chapters: List<Pair<Int, String>>)
}

/** Reader-facing port for Glossary glossary toggles, taps, and selection actions. */
interface ReaderGlossaryPort {
    val enabled: Boolean
    val revisionFlow: StateFlow<Long>
    fun onTermTap(bookUrl: String, chapterUrl: String, termUid: String, surfaceText: String)
    fun onAddSelectionToGlossary(
        bookUrl: String,
        originalBlockText: String?,
        isTranslated: Boolean,
        selectedText: String,
    ) {}
    val canOpenGlossaryScreen: Boolean get() = false
    fun onOpenGlossaryScreen(bookUrl: String) {}
}

private val EmptyTranslatedPages =
    kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
private val EmptyMangaProgress =
    kotlinx.coroutines.flow.MutableStateFlow<Pair<Int, Int>?>(null)
private val EmptyMangaRevisions =
    kotlinx.coroutines.flow.MutableStateFlow<Map<String, Int>>(emptyMap())

/** Imports/removes reader background and font assets. */
interface ReaderAssetPort {
    data class StoredAsset(val path: String, val displayName: String)

    /** One font file inside a picked ZIP archive. [key] is opaque to the UI. */
    data class FontCandidate(
        val key: String,
        val displayName: String,
        val fileName: String,
        val relativeDirectory: String,
    ) {
        /** Secondary label: folder, or the disambiguated name for duplicate entries. */
        fun subtitle(): String? {
            val path = if (relativeDirectory.isBlank()) fileName else "$relativeDirectory/$fileName"
            return when {
                displayName != path -> displayName
                relativeDirectory.isNotBlank() -> relativeDirectory
                else -> null
            }
        }
    }

    sealed interface FontImportResult {
        data class Imported(val asset: StoredAsset) : FontImportResult
        data class Choice(val candidates: List<FontCandidate>) : FontImportResult
        data object Failed : FontImportResult
    }

    suspend fun importBackground(uri: android.net.Uri, previousPath: String? = null): StoredAsset?

    /** Direct TTF/OTF import; kept for callers that do not need archive handling. */
    suspend fun importFont(uri: android.net.Uri, previousPath: String? = null): StoredAsset?

    /**
     * Direct TTF/OTF imports at once; a ZIP archive is inspected and either
     * imports one unambiguous Regular font or returns the candidates to pick.
     */
    suspend fun prepareFontImport(
        uri: android.net.Uri,
        previousPath: String? = null,
    ): FontImportResult

    /** Imports the candidate selected from a previous [FontImportResult.Choice]. */
    suspend fun importFontFromArchive(
        uri: android.net.Uri,
        candidateKey: String,
        previousPath: String? = null,
    ): StoredAsset?

    fun deleteBackground(path: String?)
    fun deleteFont(path: String?)
}

/**
 * Everything the reader entry needs. The app composes this from its graphs and
 * adapters; the feature never imports app internals.
 */
interface ReaderUiGraph {
    val session: dev.mirutime.feature.reader.session.ReaderSessionStore
    val config: dev.mirutime.feature.reader.ReaderConfigStore
    val positions: ReaderPositionStore
    val translation: ReaderTranslationPort
    val settings: ReaderSettingsPort
    val assets: ReaderAssetPort
    val rules: ReaderTextRules
    val tts: dev.mirutime.feature.tts.TtsController
    val ttsCoordinator: dev.mirutime.feature.reader.session.TtsChapterCoordinator
    val ttsSessions: dev.mirutime.feature.tts.TtsSessionStore
    val ttsSessionTracker: ReaderSessionTracker?
    val glossary: ReaderGlossaryPort? get() = null

    /**
     * Per-URL image request headers (Referer/User-Agent) for remote manga
     * pages. Empty means no headers; local files never call it.
     */
    fun imageHeadersFor(url: String): Map<String, String> = emptyMap()

    /**
     * A locally cached file for one manga page. The tiled viewer decodes from
     * a file (region decoding is not possible from a network stream), so the
     * app fetches bytes once and returns a stable path. Null means the page is
     * unavailable; the viewer shows its normal retry UI.
     */
    suspend fun mangaPageFile(url: String): java.io.File? = null

    /**
     * Drops a cached remote page file after a decode failure so the next retry fetches a fresh copy.
     * Local book files are never deleted.
     */
    suspend fun invalidateMangaPageFile(url: String) = Unit

    /**
     * Manga page URLs whose translated lettering is ready. A page reloads when its URL enters or
     * leaves this set; the app owns the flow (and keeps it empty when translation is off).
     */
    val mangaTranslatedPages: kotlinx.coroutines.flow.StateFlow<Set<String>>
        get() = EmptyTranslatedPages

    /** Bumped whenever a page artifact is rewritten; the pager re-reads that page on change. */
    val mangaPageRevisions: kotlinx.coroutines.flow.StateFlow<Map<String, Int>>
        get() = EmptyMangaRevisions

    /** Pages lettered out of the current window, or null when no lettering is running. */
    val mangaProgress: kotlinx.coroutines.flow.StateFlow<Pair<Int, Int>?>
        get() = EmptyMangaProgress

    /** Stops the run behind [mangaProgress]; no-op when the app has no manga engine. */
    fun cancelMangaTranslation()

    /** Reader left [chapterUrl]: stop that chapter only, leave bookshelf jobs running. */
    fun cancelMangaChapter(chapterUrl: String) = Unit

    /**
     * Pages warmed ahead of the visible one; the translator uses the same number. At least two,
     * five by default (the app reads the user setting and clamps it).
     */
    val mangaPreloadAhead: Int get() = dev.mirutime.feature.reader.ui.MangaPreloadAhead

    /**
     * The reader entered a manga chapter. Chapter mode translates the whole chapter up front and
     * prefetches the next one; page mode keeps the window around [index] warm over [pageUrls].
     */
    fun onMangaPageVisible(
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String,
        pageUrls: List<String>,
        index: Int,
        nextChapterIndex: Int?,
        nextChapterUrl: String?,
        nextPageUrls: List<String> = emptyList(),
    ) = Unit

    /**
     * A token that changes whenever the manga translation settings change (pair, provider,
     * mode, window). The reader keys its warm-up effect on it, so saving a pair in the
     * translator panel starts lettering without leaving the page.
     */
    fun mangaSettingsKey(bookUrl: String): String = ""

    /** True when this build ships manga lettering at all (the plain build does not). */
    val mangaTranslationSupported: Boolean get() = false

    /** Force a fresh full pass over every page of the active chapter. */
    suspend fun retranslateMangaChapter(
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String,
        urls: List<String> = emptyList(),
    ): Boolean = false

    fun startTtsPlayback(
        bookTitle: String,
        chapterTitle: String,
        coverUrl: String? = null,
        chapterNumber: Int = 0,
        chapterCount: Int = 0,
        bookUrl: String = "",
    )
    fun stopTtsPlayback()
    fun stopTtsSession()
}
