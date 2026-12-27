package dev.mirutime.app.di

import android.content.Context
import dev.mirutime.app.features.book.data.BookDataProvider
import dev.mirutime.app.features.reader.data.AppReaderAssetPort
import dev.mirutime.app.features.reader.data.AppReaderGlossaryPort
import dev.mirutime.app.features.reader.data.AppReaderSettingsPort
import dev.mirutime.app.features.reader.data.AppReaderTranslationPort
import dev.mirutime.app.features.reader.data.ChapterRetranslator
import dev.mirutime.app.features.reader.data.DefaultReaderRepository
import dev.mirutime.app.features.reader.data.MangaPageFileCache
import dev.mirutime.app.features.reader.data.PdfPageFiles
import dev.mirutime.app.features.reader.data.PdfPageUrlScheme
import dev.mirutime.app.pdf.PdfPageRenderer
import dev.mirutime.app.features.reader.data.PrefsReaderConfigStore
import dev.mirutime.app.features.reader.data.PrefsReadingPositionRepository
import dev.mirutime.app.features.reader.data.ReadingPositionRepository
import dev.mirutime.app.features.reader.data.RoomReadingPositionRepository
import dev.mirutime.app.features.reader.data.ReaderRepository
import dev.mirutime.app.features.reader.data.TranslationOnlyDocuments
import dev.mirutime.app.features.reader.domain.ReadingSessionTracker
import dev.mirutime.core.log.MiruLog
import dev.mirutime.core.network.cf.CfGate
import dev.mirutime.feature.reader.ReaderConfigStore
import dev.mirutime.feature.reader.api.ReaderAssetPort
import dev.mirutime.app.features.reader.data.AppReaderTextRules
import dev.mirutime.feature.reader.api.ReaderSettingsPort
import dev.mirutime.feature.reader.api.ReaderTextRules
import dev.mirutime.feature.reader.api.ReaderTranslationPort
import dev.mirutime.feature.reader.api.ReaderUiGraph
import dev.mirutime.feature.reader.session.ReadTracker
import dev.mirutime.feature.reader.ChapterLoadStatus
import dev.mirutime.feature.reader.session.ReaderSessionStore
import dev.mirutime.feature.reader.session.TtsChapterCoordinator
import dev.mirutime.feature.reader.ui.ReaderFontCatalog
import dev.mirutime.app.features.translation.data.ChapterTranslationPlanner
import dev.mirutime.app.features.translation.data.GlossaryTranslationCoordinator
import dev.mirutime.app.features.translation.data.MetadataTranslationController
import dev.mirutime.app.features.translation.data.TranslationLogTitleResolver
import dev.mirutime.app.features.translation.data.TranslationLogStore
import dev.mirutime.app.features.manga.MangaArtifacts
import dev.mirutime.app.features.manga.MangaChapterContext
import dev.mirutime.app.features.reader.document.mangaPages
import dev.mirutime.app.features.manga.MangaFeature
import dev.mirutime.app.features.manga.MangaPromptPlanner
import dev.mirutime.app.features.manga.MangaTranslationTarget
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.data.library.bookKeyUrl
import dev.mirutime.app.features.translation.data.activeTranslationMode
import dev.mirutime.app.features.translation.data.RoomMetadataTranslationStore
import dev.mirutime.app.features.translation.data.RoomTranslationCache
import dev.mirutime.app.features.translation.data.DefaultChapterTimeout
import dev.mirutime.app.features.translation.data.TranslationController
import kotlin.time.Duration.Companion.seconds
import dev.mirutime.app.features.translation.domain.ManagerTranslationEngine
import dev.mirutime.app.features.translation.domain.TranslationEngine
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.app.features.glossary.data.GlossaryAnalysis
import dev.mirutime.app.features.translation.data.ChapterBulkTranslator
import dev.mirutime.glossary.GlossaryAutomatonCache
import dev.mirutime.feature.tts.AndroidTtsEngine
import dev.mirutime.feature.tts.AndroidTtsVoicePreviewer
import dev.mirutime.feature.tts.PrefsTtsSessionStore
import dev.mirutime.feature.tts.PrefsTtsSettingsStore
import dev.mirutime.feature.tts.TtsController
import dev.mirutime.feature.tts.TtsImageSignalPlayer
import dev.mirutime.feature.tts.TtsSessionStore
import dev.mirutime.feature.tts.service.TtsPlaybackService
import dev.mirutime.feature.tts.service.TtsServiceHost
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The caller passes the real plugin-backed provider so the reader serves real
// chapter text; tests pass a fake explicitly.
class ReaderGraph(
    context: Context,
    private val bookProvider: BookDataProvider,
    private val libraryRepository: LibraryRepository? = null,
    private val imageHeaders: (String) -> Map<String, String> = { emptyMap() },
    // Page bytes for the tiled manga viewer (the app owns the network client).
    private val fetchImageBytes: suspend (String, Map<String, String>) -> ByteArray? =
        { _, _ -> null },
    // Process-wide CF gate shared with the host fetcher and plugin clients,
    // so a cooldown entered from the reader blocks a second WebView there too.
    cfGate: CfGate,
    // Process-wide system-DNS engine: translation may target a LAN provider.
    plainEngine: HttpClientEngine,
    // Shared with the importer: one bound isolated renderer for the app.
    private val pdfPageRenderer: PdfPageRenderer? = null,
    private val glossaryRepository: GlossaryRepository? = null,
    glossaryAutomatonCache: GlossaryAutomatonCache = GlossaryAutomatonCache(),
    translationEventListener: dev.mirutime.translator.TranslationEventListener? = null,
    // Metadata title lane for FULL-mode diagnostics; optional in tests.
    logTitleResolver: TranslationLogTitleResolver? = null,
    logEnricher: ((TranslationLogStore.MetadataLogEnrichment) -> Unit)? = null,
) : ReaderUiGraph {
    private val appContext = context.applicationContext
    // Data work (parsing, disk, translation) and UI/TTS work have different
    // thread contracts: keep them in separate scopes.
    private val dataScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val backgroundScope: CoroutineScope get() = dataScope
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val translationGraph = TranslationGraph(
        appContext,
        cfGate,
        plainEngine,
        eventListener = translationEventListener,
    )

    init {
        // Warm the catalog early; a stale sys: key is rejected once it loads.
        dataScope.launch { ReaderFontCatalog.load() }
    }

    private val translationOnlyDocuments = libraryRepository?.let { repo ->
        TranslationOnlyDocuments(repo, glossaryRepository = glossaryRepository)
    }
    /**
     * Book-wide LLM analysis reuses the ordinary chapter translation, so the
     * extraction appendix runs with its usual context. Null in tests that do
     * not wire the library or the glossary repository.
     */
    val glossaryAnalysis: GlossaryAnalysis? by lazy {
        val library = libraryRepository ?: return@lazy null
        val glossary = glossaryRepository ?: return@lazy null
        GlossaryAnalysis(
            library = library,
            glossary = glossary,
            bulk = ChapterBulkTranslator(
                provider = bookProvider,
                controller = translations,
                loadDocument = repository::documentForTranslation,
            ),
            controller = translations,
            filesDir = appContext.filesDir.absolutePath,
        )
    }

    val repository: ReaderRepository = DefaultReaderRepository(
        provider = bookProvider,
        library = libraryRepository,
        translationOnlyDocument = { bookUrl, chapterIndex ->
            val mode = activeTranslationMode(bookUrl)?.takeIf { it.hasPair }
            val fallback = translationOnlyDocuments
            if (mode != null && fallback != null) {
                fallback.load(bookUrl, chapterIndex, mode.source, mode.target, mode.provider)
            } else {
                null
            }
        },
        logTitlesFor = { bookUrl, chapterIndex ->
            resolvedLogTitleResolver.resolve(bookUrl, chapterIndex)
        },
    )
    override val positions: ReadingPositionRepository = libraryRepository?.let(::RoomReadingPositionRepository)
        ?: PrefsReadingPositionRepository(context.applicationContext)
    val configStore = PrefsReaderConfigStore(context.applicationContext)
    override val config: ReaderConfigStore = configStore

    init {
        // Preload the saved custom reader font off the main thread before the
        // reader resolves it synchronously.
        dataScope.launch {
            ReaderFontCatalog.preloadCustomFont(config.config.value.style.customFontPath)
        }
    }
    private fun newSessionTracker(kind: String): ReadingSessionTracker? =
        libraryRepository?.let { repo ->
            ReadingSessionTracker(
                resolveIds = { bookUrl, chapterIndex ->
                    repo.book(bookUrl)?.let { book ->
                        val chapter = repo.chapterByIndex(book.bookId, chapterIndex)
                        book.bookId to chapter?.chapterId
                    }
                },
                saveSession = { repo.saveSession(it) },
                kind = kind,
            )
        }

    private val baseTranslationEngine: TranslationEngine =
        ManagerTranslationEngine { translationGraph.manager }
    private val resolvedLogTitleResolver: TranslationLogTitleResolver =
        logTitleResolver ?: TranslationLogTitleResolver(
            library = libraryRepository,
            metadataStore = libraryRepository?.let(::RoomMetadataTranslationStore),
            metadataState = { metadataTranslations.state.value },
        )
    val logTitleResolver: TranslationLogTitleResolver
        get() = resolvedLogTitleResolver
    val translationEngine: TranslationEngine =
        if (libraryRepository != null && glossaryRepository != null) {
            GlossaryTranslationCoordinator(
                delegate = baseTranslationEngine,
                library = libraryRepository,
                glossaryRepository = glossaryRepository,
                automatonCache = glossaryAutomatonCache,
            )
        } else {
            baseTranslationEngine
        }
    private val translationCache = libraryRepository?.let { repo ->
        RoomTranslationCache(repo)
    }
    val translations = TranslationController(
        engine = translationEngine,
        scope = dataScope,
        cache = translationCache,
        chapterTimeoutProvider = {
            maxOf(DefaultChapterTimeout, AppSettings.timeoutSeconds.seconds)
        },
    )
    val metadataTranslations = MetadataTranslationController(
        engine = baseTranslationEngine,
        scope = dataScope,
        store = libraryRepository?.let(::RoomMetadataTranslationStore),
        logEnricher = logEnricher,
    )
    internal val appGlossary: AppReaderGlossaryPort? = glossaryRepository?.let { repo ->
        AppReaderGlossaryPort(
            glossaryRepository = repo,
            libraryRepository = libraryRepository,
            scope = dataScope,
        )
    }
    override val glossary: dev.mirutime.feature.reader.api.ReaderGlossaryPort? = appGlossary
    override val translation: ReaderTranslationPort = AppReaderTranslationPort(
        controller = translations,
        metadataController = metadataTranslations,
        retranslator = ChapterRetranslator(
            currentDocument = { _, index -> session.state.value.documents[index] },
            config = { bookUrl ->
                activeTranslationMode(bookUrl)?.let { mode ->
                    ChapterTranslationPlanner.config(bookUrl, mode)
                }
            },
            submit = { request -> translations.submitForced(request) },
        ),
        scope = dataScope,
        context = appContext,
        libraryRepository = libraryRepository,
        glossaryRepository = glossaryRepository,
        glossaryPort = appGlossary,
    )
    val sessionTracker = newSessionTracker(ReadingSessionTracker.KIND_READING)
    override val ttsSessionTracker = newSessionTracker(ReadingSessionTracker.KIND_TTS)
    override val session = ReaderSessionStore(
        content = repository,
        positions = positions,
        config = config,
        readTracker = ReadTracker(repository),
        scope = dataScope,
        sessionTracker = sessionTracker,
        preloadActiveChapter = { _, document ->
            translation.preloadChapter(document.bookUrl, document)
        },
        prefetchTranslation = { _, document ->
            translation.ensureChapter(document.bookUrl, document.chapterIndex, document)
        },
    )
    override val settings: ReaderSettingsPort = AppReaderSettingsPort()
    override val rules: ReaderTextRules = AppReaderTextRules()
    override val assets: ReaderAssetPort = AppReaderAssetPort(appContext)
    override val ttsSessions: TtsSessionStore = PrefsTtsSessionStore(appContext)
    private val ttsSettings = PrefsTtsSettingsStore(appContext)
    private val ttsImageSignal = TtsImageSignalPlayer(appContext)
    override val tts = TtsController(
        engine = AndroidTtsEngine(appContext),
        scope = mainScope,
        sessions = ttsSessions,
        settingsStore = ttsSettings,
        voicePreviewer = AndroidTtsVoicePreviewer(appContext),
        onImageReached = ttsImageSignal::onImageReached,
    )
    override val ttsCoordinator = TtsChapterCoordinator(
        tts = tts,
        session = session,
        translation = translation,
        settings = settings,
        scope = mainScope,
        startPlayback = { bookTitle, chapterTitle, coverUrl, chapterIndex, chapterCount, bookUrl ->
            startTtsPlayback(
                bookTitle = bookTitle,
                chapterTitle = chapterTitle,
                coverUrl = coverUrl,
                chapterNumber = chapterIndex,
                chapterCount = chapterCount,
                bookUrl = bookUrl,
            )
        },
        stopPlayback = { stopTtsPlayback() },
    ).also { it.start() }

    override fun imageHeadersFor(url: String): Map<String, String> = imageHeaders(url)

    private val mangaPageFiles = MangaPageFileCache(
        directory = java.io.File(appContext.cacheDir, "manga_pages"),
        fetchRemote = fetchImageBytes,
        headersFor = imageHeaders,
        readLocalBytes = { url ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    appContext.contentResolver.openInputStream(android.net.Uri.parse(url))
                        ?.use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                total += read
                                if (total > MaxLocalPageBytes) return@use null
                                out.write(buffer, 0, read)
                            }
                            out.toByteArray()
                        }
                }.getOrNull()
            }
        },
        // Local pages are files in the app's own storage: the importers write
        // them under local_books / downloads/manga, the direct SAF reader
        // under cacheDir/local_saf. They are served from disk, not copied.
        localRoots = listOf(
            java.io.File(appContext.filesDir, LocalBooksDir),
            java.io.File(appContext.filesDir, DownloadMangaDir),
            java.io.File(appContext.cacheDir, SafCacheDir),
        ),
    )

    /**
     * Manga lettering. Null in the plain build (the flavor returns null), so every port below
     * falls back to the previous behaviour.
     */
    /**
     * The impl constructor touches filesDir, so it is created on IO at startup and read from a
     * volatile field afterwards; the reader must not create it during composition.
     */
    @Volatile private var mangaArtifacts: MangaArtifacts? = null

    /** Reader badge cancel: stops every running chapter/page translation. */
    override fun cancelMangaTranslation() {
        mangaArtifacts?.cancelTranslation()
    }

    /** Reader exit: stop the chapter it left, keep bookshelf jobs. */
    override fun cancelMangaChapter(chapterUrl: String) {
        mangaArtifacts?.cancelChapter(chapterUrl)
    }

    /** One window for the reader preload and the translator; a stored 0 must not disable it. */
    override val mangaPreloadAhead: Int
        get() = dev.mirutime.app.features.settings.data.AppSettings.mangaTranslationAhead
            .let { configured ->
                dev.mirutime.feature.reader.MangaReaderLimits.ahead(configured, lowRamDevice)
            }

    /** Physical RAM only, the one tier the reader and the engine agree on. */
    private val lowRamDevice: Boolean by lazy {
        val am = appContext.getSystemService(android.app.ActivityManager::class.java)
        val info = android.app.ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        dev.mirutime.feature.reader.MangaReaderLimits.isLowRam(info.totalMem)
    }

    /** Last `manga target` log signature: composition re-reads the target, this keeps it one line. */
    @Volatile private var lastMangaTargetLog: String? = null

    internal fun warmMangaArtifacts() {
        if (mangaArtifacts != null || !MangaFeature.available(appContext)) return
        mangaArtifacts = MangaFeature.createImpl(
            context = appContext,
            // The pipeline must read the ORIGINAL page. The reader's mangaPageFile() returns the
            // lettered artifact when one exists; feeding that back here makes the English OCR read
            // already-Russian text as Latin ("Кроме" -> "Kpome") and corrupt it on every reload.
            sourcePage = { url ->
                if (url.startsWith(PdfPageUrlScheme)) pdfPageFiles?.file(url)
                else mangaPageFiles.file(url)
            },
            // Same document path the reader uses, so HTML-based plugins and local files
            // resolve their page list the same way here as in the viewer.
            pageUrlsFor = { bookUrl, chapterIndex ->
                repository.document(bookUrl, chapterIndex)
                    ?.mangaPages()
                    ?.mapNotNull { it.imageRef?.takeIf { ref -> ref.isNotBlank() } }
                    .orEmpty()
            },
            targetFor = ::mangaTranslationTarget,
            manager = { translationGraph.manager },
            contextFor = { bookUrl, chapterIndex ->
                try {
                    withContext(Dispatchers.IO) {
                        val titles = resolvedLogTitleResolver.resolve(bookUrl, chapterIndex)
                        if (titles.bookTitle == null && titles.chapterTitle == null) {
                            null
                        } else {
                            MangaChapterContext(
                                bookTitle = titles.bookTitle,
                                chapterTitle = titles.chapterTitle,
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    MiruLog.w(
                        "manga",
                        "event=manga-context-failed error=${error::class.simpleName ?: "error"}",
                    )
                    null
                }
            },
        )
    }

    /**
     * Manga is lettered only where translation is switched on: per book, per plugin, or the global
     * switch. The provider and language pair then come from that same level. With translation off
     * everywhere this returns null and the reader shows the untouched page.
     */
    private fun mangaTranslationTarget(bookUrl: String): MangaTranslationTarget? {
        val mode = activeTranslationMode(bookUrl)
        if (mode == null) {
            logMangaTarget("no-mode", book = dev.mirutime.core.log.MiruLog.idHash(bookUrl))
            return null
        }
        // No local fallbacks: the shared cascade already resolves blank sides from the next
        // level. A blank pair here means the cascade found no pair — surface it, never guess.
        if (!mode.hasPair) {
            logMangaTarget(
                "no-pair", book = dev.mirutime.core.log.MiruLog.idHash(bookUrl),
                provider = mode.provider, source = mode.source, target = mode.target,
            )
            return null
        }
        val providerTag = mode.provider
        val targetTag = mode.target
        val sourceTag = mode.source
        if (sourceTag.isBlank() || targetTag.isBlank() || sourceTag == targetTag) {
            logMangaTarget(
                "no-pair", book = dev.mirutime.core.log.MiruLog.idHash(bookUrl),
                provider = providerTag, source = sourceTag, target = targetTag,
            )
            return null
        }
        val provider = dev.mirutime.translator.ProviderId.from(providerTag) ?: return null
        val target = runCatching { dev.mirutime.translator.LanguageCode.parse(targetTag) }.getOrNull()
            ?: return null
        val source = runCatching { dev.mirutime.translator.LanguageCode.parse(sourceTag) }.getOrNull()
        if (source == null) {
            logMangaTarget("bad-source", source = sourceTag)
            return null
        }
        val actualUrl = bookKeyUrl(bookUrl)
        val novelPrompt = AppSettings.novelPrompts.firstOrNull {
            it.bookUrl == bookUrl || it.bookUrl == actualUrl
        }
        val prompt = MangaPromptPlanner.resolvePrompt(
            provider = provider,
            mangaPrompt = AppSettings.mangaPrompt,
            novelPrompt = novelPrompt,
        )
        logMangaTarget(
            "ok", provider = provider, source = source.value, target = target.value,
        )
        return MangaTranslationTarget(provider = provider, source = source, target = target, prompt = prompt)
    }

    /**
     * One line per distinct resolution: composition and the reader effect re-read the target on every
     * recompose, and the unconditional log wrote the same tuple several times per second on-device.
     */
    private fun logMangaTarget(
        reason: String,
        book: String? = null,
        provider: Any? = null,
        source: Any? = null,
        target: Any? = null,
    ) {
        val key = "$reason|$book|$provider|$source|$target"
        if (key == lastMangaTargetLog) return
        lastMangaTargetLog = key
        val fields = mutableListOf<Pair<String, Any?>>()
        if (book != null) fields += "book" to book
        fields += "reason" to reason
        if (provider != null) fields += "provider" to provider
        if (source != null) fields += "source" to source
        if (target != null) fields += "target" to target
        dev.mirutime.core.log.MiruLog.event("manga", "target", *fields.toTypedArray())
    }

    // Cached: composition reads this on every frame, and MangaFeature.available
    // warms the native engine lazily. warmUp on Dispatchers.IO runs first.
    override val mangaTranslationSupported: Boolean by lazy {
        MangaFeature.available(appContext)
    }

    override val mangaTranslatedPages: kotlinx.coroutines.flow.StateFlow<Set<String>>
        get() = mangaArtifacts?.translatedPages ?: super.mangaTranslatedPages

    override val mangaPageRevisions: kotlinx.coroutines.flow.StateFlow<Map<String, Int>>
        get() = mangaArtifacts?.pageRevisions ?: super.mangaPageRevisions

    override val mangaProgress: kotlinx.coroutines.flow.StateFlow<Pair<Int, Int>?>
        get() = mangaArtifacts?.progress ?: super.mangaProgress

    override fun onMangaPageVisible(
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String,
        pageUrls: List<String>,
        index: Int,
        nextChapterIndex: Int?,
        nextChapterUrl: String?,
        nextPageUrls: List<String>,
    ) {
        mangaArtifacts?.onPageVisible(
            bookUrl,
            chapterIndex,
            chapterUrl,
            pageUrls,
            index,
            nextChapterIndex,
            nextChapterUrl,
            nextPageUrls,
        )
    }

    /**
     * Read during composition: touching the snapshot state here makes the reader re-compose
     * (and re-run its warm-up effect) as soon as the translator sheet saves a pair.
     */
    override fun mangaSettingsKey(bookUrl: String): String {
        val mode = activeTranslationMode(bookUrl)
        val promptHash = mangaTranslationTarget(bookUrl)?.prompt
            ?.let { ChapterTranslationPlanner.promptHash(it).take(12) }
            ?: "noprompt"
        return listOf(
            mode?.provider.orEmpty(),
            mode?.source.orEmpty(),
            mode?.target.orEmpty(),
            promptHash,
            AppSettings.mangaTranslationMode,
            AppSettings.mangaTranslationAhead.toString(),
        ).joinToString("|")
    }

    override suspend fun retranslateMangaChapter(
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String,
        urls: List<String>,
    ): Boolean =
        mangaArtifacts?.retranslateChapter(bookUrl, chapterIndex, chapterUrl, urls) ?: false

    // Imported PDFs render lazily in an isolated process; the JPEGs land in
    // cacheDir/pdf_pages and are evicted by the page-file cache itself.
    private val pdfPageFiles: PdfPageFiles? =
        libraryRepository?.let { repo ->
            pdfPageRenderer?.let { renderer ->
                PdfPageFiles(
                    localBookFile = repo::localBookFile,
                    baseDir = appContext.filesDir,
                    root = java.io.File(appContext.cacheDir, "pdf_pages"),
                    render = renderer::renderPage,
                )
            }
        }

    override suspend fun mangaPageFile(url: String): java.io.File? =
        if (url.startsWith(PdfPageUrlScheme)) {
            pdfPageFiles?.file(url)
        } else {
            // A lettered page wins over the source page; both are files on disk.
            mangaArtifacts?.pageFile(url) ?: mangaPageFiles.file(url)
        }

    override suspend fun invalidateMangaPageFile(url: String) {
        if (url.isBlank() || url.startsWith(PdfPageUrlScheme)) return
        mangaPageFiles.invalidate(url)
        dev.mirutime.core.log.MiruLog.event(
            "MangaPage",
            "cache-invalidate",
            "url" to dev.mirutime.core.log.MiruLog.idHash(url),
        )
    }

    /** Keeps TTS alive in the background; idempotent while already running. */
    override fun startTtsPlayback(
        bookTitle: String,
        chapterTitle: String,
        coverUrl: String?,
        chapterNumber: Int,
        chapterCount: Int,
        bookUrl: String,
    ) {
        // The service resolves the same app-scoped controller from the host;
        // after process death the host stays empty and the service stops.
        TtsServiceHost.attach(tts)
        TtsPlaybackService.start(
            appContext,
            bookTitle,
            chapterTitle,
            coverUrl,
            chapterNumber,
            chapterCount,
            bookUrl,
        )
    }

    override fun stopTtsPlayback() {
        TtsPlaybackService.stop(appContext)
        TtsServiceHost.detach(tts)
    }

    override fun stopTtsSession() {
        mainScope.launch { ttsSessionTracker?.stop() }
    }
}

private const val MaxLocalPageBytes = 64L * 1024 * 1024

// Roots of the app's own page storage: LocalBookImporter writes local_books,
// LocalDownloadFileStore writes downloads/manga, LocalSafCache writes
// cacheDir/local_saf.
private const val LocalBooksDir = "local_books"
private const val DownloadMangaDir = "downloads/manga"
private const val SafCacheDir = "local_saf"
