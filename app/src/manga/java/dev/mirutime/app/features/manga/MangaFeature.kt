package dev.mirutime.app.features.manga

import android.content.Context
import dev.mirutime.core.api.Outcome
import dev.mirutime.core.log.MiruFileLogger
import dev.mirutime.core.log.MiruLog
import dev.mirutime.core.log.MiruTrace
import dev.mirutime.manga.MangaEngine
import dev.mirutime.manga.MangaForce
import dev.mirutime.manga.MangaPageOutcome
import dev.mirutime.manga.MangaPageTranslator
import dev.mirutime.manga.MangaPipeline
import dev.mirutime.manga.MangaTranslateContext
import dev.mirutime.manga.MangaTranslatePort
import dev.mirutime.manga.MangaTranslationQueue
import dev.mirutime.manga.MangaTranslationStore
import dev.mirutime.manga.MangaUnit
import dev.mirutime.manga.PageInput
import dev.mirutime.manga.runCatchingCancellable
import dev.mirutime.translator.BatchTranslationRequest
import dev.mirutime.translator.TranslationManager
import dev.mirutime.translator.TranslationOperationKind
import dev.mirutime.translator.TranslationRequestMeta
import dev.mirutime.translator.TranslationRevision
import dev.mirutime.translator.TranslationUnit
import java.io.File
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import li.joye.yakuyomi.engine.ModelProgress

/** Manga build: on-device detection/OCR/erasing plus the app's own translator. */
object MangaFeature {
    @Volatile private var instance: MangaArtifactsImpl? = null
    @Volatile private var modelsOnlyImpl: MangaArtifactsImpl? = null

    /** Reuses one settings-only impl so a download does not leak a scope per call. */
    @Synchronized
    private fun implForModels(context: Context): MangaArtifactsImpl =
        instance ?: modelsOnlyImpl ?: MangaArtifactsImpl(
            context.applicationContext, { null }, { _, _ -> emptyList() }, { null }, { null },
            { _, _ -> null },
        ).also { modelsOnlyImpl = it }

    /** Never called from a composable: the impl touches filesDir in its constructor. */
    @Synchronized
    fun createImpl(
        context: Context,
        sourcePage: suspend (url: String) -> File?,
        pageUrlsFor: suspend (bookUrl: String, chapterIndex: Int) -> List<String>,
        targetFor: (bookUrl: String) -> MangaTranslationTarget?,
        manager: () -> TranslationManager?,
        contextFor: suspend (bookUrl: String, chapterIndex: Int) -> MangaChapterContext? =
            { _, _ -> null },
    ): MangaArtifacts {
        val existing = instance
        if (existing != null) return existing
        return MangaArtifactsImpl(
            context.applicationContext,
            sourcePage,
            pageUrlsFor,
            targetFor,
            manager,
            contextFor,
        ).also { instance = it }
    }

    /** Chapter job entry for the book screen; null when the reader graph was never built. */
    fun translateChapter(context: Context, bookUrl: String, chapterIndex: Int, chapterUrl: String): Boolean {
        val impl = instance ?: return false
        impl.translateChapter(bookUrl, chapterIndex, chapterUrl)
        return true
    }

    /** Forces a fresh pass over every page of a chapter from the reader header; awaits completion. */
    suspend fun retranslateChapter(context: Context, bookUrl: String, chapterIndex: Int, chapterUrl: String): Boolean {
        val impl = instance ?: return false
        return impl.retranslateChapter(bookUrl, chapterIndex, chapterUrl, emptyList())
    }

    /** Deletes one chapter's lettered pages; no-op when the reader graph was never built. */
    suspend fun clearChapter(context: Context, bookUrl: String, chapterIndex: Int, chapterUrl: String) {
        instance?.clearChapter(bookUrl, chapterIndex, chapterUrl)
    }

    fun progress(context: Context): kotlinx.coroutines.flow.StateFlow<Pair<Int, Int>?> =
        instance?.progress ?: kotlinx.coroutines.flow.MutableStateFlow(null)

    fun chapterStates(context: Context): kotlinx.coroutines.flow.StateFlow<Map<String, MangaChapterState>> =
        instance?.chapterStates ?: EmptyChapterStates

    // One instance: a fresh MutableStateFlow per call restarts every collector in composition.
    private val EmptyChapterStates =
        kotlinx.coroutines.flow.MutableStateFlow<Map<String, MangaChapterState>>(emptyMap())

    /** Scripts the on-device OCR can read; the manga source picker offers only these. */
    fun supportedSources(context: Context): List<String> {
        val dir = File(context.filesDir, "manga_models")
        fun present(vararg names: String) = names.all { dir.resolve(it).exists() }
        return dev.mirutime.manga.MangaLanguages.knownSources.filter { tag ->
            when (tag) {
                // ja/zh share the PP-OCRv6 manga net: offered once its downloaded files are present.
                dev.mirutime.manga.MangaLanguages.JAPANESE,
                dev.mirutime.manga.MangaLanguages.CHINESE -> present("manga_rec.onnx", "ppocrv6_dict.txt")
                dev.mirutime.manga.MangaLanguages.ENGLISH -> present("en_rec.onnx", "en_dict.txt")
                else -> present("${tag}_rec.onnx", "${tag}_keys.txt")
            }
        }
    }

    fun knownSources(): List<String> = dev.mirutime.manga.MangaLanguages.knownSources

    /** Explicit download entry: never called automatically, only from the settings section. */
    fun downloadModels(
        context: Context,
        onProgress: (Int, String) -> Unit,
        onDone: (Boolean) -> Unit,
    ) {
        implForModels(context).downloadModels(onProgress, onDone)
    }

    /** Snapshot of disk-backed UI state; call from a coroutine on Dispatchers.IO, never from a composable. */
    data class UiState(
        val modelsPresent: Boolean,
        val artifactsBytes: Long,
        val sources: List<String>,
    )

    fun uiState(context: Context): UiState {
        val app = context.applicationContext
        // Models are downloaded to the manga_models dir (see MangaModels/models.json); readiness
        // means the core files are present. Extra OCR languages are per-source (supportedSources).
        val eng = MangaEngine(File(app.filesDir, MODELS_DIR))
        val dir = File(app.filesDir, "manga_models")
        // Ready only when the core downloaded files exist: detector + ja/zh OCR + inpaint
        // (ncnn AOT on arm64, ONNX elsewhere). Extra languages are per-source (supportedSources).
        val core = dir.resolve("manga_det.onnx").exists() && dir.resolve("manga_rec.onnx").exists()
        val inpaint = if (eng.usesNcnnInpaint()) eng.resolveModels() != null
        else dir.resolve("aot_folded.onnx").exists()
        val models = core && inpaint
        val bytes = MangaTranslationStore(File(app.filesDir, ARTIFACTS_DIR)).sizeBytes()
        val sources = supportedSources(app)
        return UiState(models, bytes, sources)
    }

    /** Manga lettering is part of this build (the native engine is arm64-only, models are a download). */
    /** This APK contains the engine at all (false in the plain build, regardless of RAM). */
    fun compiledIn(): Boolean = true

    fun available(context: Context): Boolean = AVAILABLE && translationSupported(context)

    /**
     * 2-3 GB devices cannot hold the engine plus a real device's background apps. Measure at
     * 4 GB+; below that the reader stays a reader and the settings row explains why.
     */
    fun translationSupported(context: Context): Boolean {
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        val mi = android.app.ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        // memoryClass is the Java heap class, not device RAM: a 4 GB AVD reports 192 and was
        // hiding the whole feature. RAM is the signal that matters; 3.5 GB is the floor.
        return dev.mirutime.feature.reader.MangaReaderLimits.isLowRam(mi.totalMem).not()
    }

    @Volatile private var warmed = false

    /** Call once on Dispatchers.IO at startup: .so load and filesDir must not happen in a composable. */
    fun warmUp(context: Context) {
        if (warmed) return
        warmed = true
        AVAILABLE
        context.applicationContext.filesDir
    }

    /**
     * Wires the engine stage trace into a synchronous file sink (Application.onCreate, IO).
     * The trace is the only record that survives a native SIGSEGV/SIGKILL, so it is on by
     * default for the manga build; the file is small (stage boundaries only) and is included
     * in the support log export.
     */
    fun installTrace(context: Context) {
        val dir = File(context.applicationContext.filesDir, MiruFileLogger.LOG_DIR)
        MiruTrace.install(dir)
        val probe = MangaEngine(File("."))
        MiruLog.event(
            TAG, "native",
            "fp16" to probe.cpuSupportsFp16(),
            "available" to probe.isSupported(),
        )
        li.joye.yakuyomi.engine.EngineTrace.sink = { line ->
            // PID lets the client read the dead process's last stage, not another process's line.
            MiruTrace.log("${System.currentTimeMillis()} pid=${android.os.Process.myPid()} engine $line")
        }
    }

    // Loaded on demand outside the UI thread; warmUp makes that deterministic.
    private val AVAILABLE: Boolean by lazy {
        runCatching { MangaEngine(java.io.File(".")).isSupported() }
            .onFailure { MiruLog.event(TAG, "native-unavailable", "error" to (it::class.simpleName ?: "?")) }
            .getOrDefault(false)
    }

    fun artifactsBytes(context: Context): Long =
        MangaTranslationStore(File(context.applicationContext.filesDir, ARTIFACTS_DIR)).sizeBytes()

    fun clearArtifacts(context: Context) {
        onArtifactsCleared(context)
    }

    /** Stops active jobs, deletes stored manga translations, and clears all in-memory state. */
    fun onArtifactsCleared(context: Context) {
        val live = instance
        if (live != null) {
            live.onArtifactsCleared()
        } else {
            MangaTranslationStore(File(context.applicationContext.filesDir, ARTIFACTS_DIR)).clearAll()
        }
    }

    /** Lettered page for a source page URL, or null; CBZ export uses this. */
    fun letteredPage(context: Context, pageUrl: String): File? =
        MangaTranslationStore(File(context.applicationContext.filesDir, ARTIFACTS_DIR))
            .pageImage(pageUrl)
            .takeIf { it.isFile }

    private const val TAG = "MangaArtifacts"
    private const val MODELS_DIR = "manga_models"
    private const val ARTIFACTS_DIR = "manga_tx"
}

private class MangaArtifactsImpl(
    private val context: Context,
    private val sourcePage: suspend (String) -> File?,
    private val pageUrlsFor: suspend (String, Int) -> List<String>,
    private val targetFor: (String) -> MangaTranslationTarget?,
    private val manager: () -> TranslationManager?,
    private val contextFor: suspend (String, Int) -> MangaChapterContext? = { _, _ -> null },
) : MangaArtifacts {

    // Root coroutines must not reach the default uncaught handler: that kills the process.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
            MiruLog.e(TAG, "event=scope-crash error=${t::class.simpleName ?: "unknown"}", t)
        },
    )

    private val memoryInfo: android.app.ActivityManager.MemoryInfo = run {
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        android.app.ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
    }

    // 2-3 GB: boxfill. 4 GB with little free RAM: AOT at 640. 6+ GB with room: full AOT 768.
    // memoryClass is the Java heap class; using it here forced boxfill on every 4 GB AVD.
    private val lowMemory: Boolean =
        dev.mirutime.feature.reader.MangaReaderLimits.isLowRam(memoryInfo.totalMem)
    private val balanced: Boolean = !lowMemory &&
        (memoryInfo.totalMem < 6_000_000_000L || memoryInfo.availMem < 2_000_000_000L)
    private val engine = MangaEngine(
        File(context.filesDir, MODELS_DIR),
        ppocrv6Dict = { modelText("ppocrv6_dict.txt") },
        ppocrv6EnDict = { modelText("en_dict.txt") },
        ppocrv6RecFile = { modelFile("manga_rec.onnx") },
        ppocrv6EnRecFile = { modelFile("en_rec.onnx") },
        ppocrv6DetFile = { modelFile("manga_det.onnx") },
        aotOnnxFile = { modelFile("aot_folded.onnx") },
    )
    /** Debug-only detector A/B switch (default ORT): `adb shell settings put global mirutime.manga.detector ncnn`. */
    private fun detectorBackend(): String =
        if (dev.mirutime.app.BuildConfig.DEBUG) {
            android.provider.Settings.Global.getString(
                context.contentResolver, "mirutime.manga.detector",
            ) ?: "ort"
        } else {
            "ort"
        }

    /** Debug-only inpaint A/B switch: `adb shell settings put global mirutime.manga.inpaint ort`. */
    private fun inpaintBackend(): String =
        if (dev.mirutime.app.BuildConfig.DEBUG) {
            android.provider.Settings.Global.getString(
                context.contentResolver, "mirutime.manga.inpaint",
            ) ?: "ncnn"
        } else {
            "ncnn"
        }

    /** Debug-only detection dump: `adb shell settings put global mirutime.manga.dump 1`. */
    private fun detectorDumpDir(): File? =
        if (dev.mirutime.app.BuildConfig.DEBUG &&
            android.provider.Settings.Global.getInt(context.contentResolver, "mirutime.manga.dump", 0) == 1
        ) {
            File(context.cacheDir, "det-ab")
        } else {
            null
        }

    /** Debug-only same-page A/B: `adb shell settings put global mirutime.manga.abdet 1`. */
    private fun detectorAb(): Boolean =
        dev.mirutime.app.BuildConfig.DEBUG &&
            android.provider.Settings.Global.getInt(context.contentResolver, "mirutime.manga.abdet", 0) == 1

    private val store = MangaTranslationStore(File(context.filesDir, ARTIFACTS_DIR))
    private val modelsLock = Mutex()
    // The page window and a chapter job can both ask for the pipeline; building two 153 MB
    // detectors at once is what pushed the 2 GB emulator over the edge.
    private val pipelineBuildLock = Mutex()
    // Serialise pipeline-source check + page processing. Without it two jobs for different
    // sources could swap the pipeline between "ensurePipeline" and the page's OCR.
    private val jobMutex = Mutex()
    private val statePrefs = context.getSharedPreferences("manga_state", Context.MODE_PRIVATE)

    // Latched once checked; a successful download flips both, so a first run without weights
    // becomes usable afterwards instead of staying dead until the process restarts.
    @Volatile private var modelsChecked = false
    @Volatile private var modelsAvailable = false
    @Volatile private var pipeline: MangaPipeline? = null
    @Volatile private var pipelineSource: String? = null
    private var chapterDone: String = ""
    private var chapterDoneKey: String = ""
    @Volatile private var chapterPrefetched: String = ""
    @Volatile private var activeJob: Job? = null
    @Volatile private var prefetchJob: Job? = null
    @Volatile private var pageWarmJob: Job? = null
    /** Every launched chapter run, keyed by chapter: book-screen multi-select starts one per chapter. */
    private val chapterJobs = java.util.Collections.synchronizedMap(mutableMapOf<String, Job>())
    private val runSequence = java.util.concurrent.atomic.AtomicLong(0L)
    private val translateSequence = java.util.concurrent.atomic.AtomicLong(0L)
    private val runIds = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var activeBookUrl: String? = null
    @Volatile private var activeTargetKey: String = ""
    private val activeSessionUrls = LinkedHashSet<String>()

    /** Book URL is supplied per call: page and chapter jobs can run concurrently. */
    private val port = MangaTranslatePort { units, bookUrl, context -> translate(units, bookUrl, context) }

    private val translator = MangaPageTranslator(
        pipelineProvider = { pipeline ?: error("manga models are not ready") },
        store = store,
        translate = port,
        pipelineVersion = { bookUrl -> pageKeyVersion(bookUrl) },
    )

    private val engineClient = MangaEngineClient(context, scope) { units, bookUrl, context ->
        translate(units, bookUrl, context)
    }

    /** The engine accepts one page at a time; two chapter runs (or a page window) must not race it. */
    private val pageCallLock = Mutex()

    /**
     * One page or multi-page batch: prefer the isolated engine, falling back in-process only when
     * the engine never came up at all. After a crash the service is rebinding, and a second
     * pipeline here is what pushes a 4 GB device into OOM.
     */
    private suspend fun runPageBatch(
        pages: List<PageInput>,
        bookUrl: String,
        force: MangaForce,
        context: MangaTranslateContext = MangaTranslateContext(),
    ): Map<String, MangaPageOutcome> = pageCallLock.withLock {
        if (pages.isEmpty()) return@withLock emptyMap()
        val version = pageKeyVersion(bookUrl)
        val outcomes = LinkedHashMap<String, MangaPageOutcome>(pages.size)
        val uncached = mutableListOf<PageInput>()
        for (p in pages) {
            val key = runCatchingCancellable { store.keyFor(p.pageFile, version) }.getOrElse {
                MiruLog.event(TAG, "page-skip", "reason" to "key", "index" to p.index)
                outcomes[p.pageUrl] = MangaPageOutcome.Failed
                continue
            }
            if (force != MangaForce.FULL && store.isReady(p.pageUrl, key)) {
                outcomes[p.pageUrl] = MangaPageOutcome.Cached
            } else {
                uncached += p
            }
        }
        if (uncached.isEmpty()) return@withLock outcomes

        val target = targetFor(bookUrl)
        val sourceLang = target?.source?.value
        val requests = uncached.map { p ->
            MangaPageRequest(
                pageUrl = p.pageUrl,
                pagePath = p.pageFile.absolutePath,
                bookUrl = bookUrl,
                pipelineVersion = version,
                source = sourceLang,
                force = force == MangaForce.FULL,
                lowMemory = lowMemory,
                balanced = balanced,
                bookTitle = context.bookTitle,
                chapterIndex = context.chapterIndex,
                chapterTitle = context.chapterTitle,
                pageIndex = p.index,
            )
        }
        val serviceOutcomes = if (engineClient.awaitReady()) {
            if (requests.size == 1) {
                engineClient.translatePage(requests[0])?.let { res ->
                    listOf(MangaPageOutcome.entries.getOrNull(res.outcome) ?: MangaPageOutcome.Failed)
                }
            } else {
                engineClient.translatePages(requests)
            }
        } else {
            null
        }
        if (serviceOutcomes != null) {
            for (i in uncached.indices) {
                outcomes[uncached[i].pageUrl] = serviceOutcomes.getOrElse(i) { MangaPageOutcome.Failed }
            }
        } else if (lowMemory || engineClient.everReady()) {
            MiruLog.event(
                TAG, "page-service-unavailable",
                "url" to MiruLog.idHash(uncached[0].pageUrl), "died" to engineClient.everReady(),
            )
            for (p in uncached) outcomes[p.pageUrl] = MangaPageOutcome.Failed
        } else {
            jobMutex.withLock {
                ensurePipeline(sourceLang)
                outcomes.putAll(
                    translator.processBatch(
                        pages = uncached,
                        bookUrl = bookUrl,
                        force = force,
                        maxBatchPages = uncached.size,
                        context = context.copy(
                            pageIndex = uncached.singleOrNull()?.index,
                            pageIndexes = if (uncached.size > 1) {
                                uncached.map { it.index }
                            } else {
                                emptyList()
                            },
                        ),
                    ),
                )
            }
        }
        outcomes
    }

    private val pageRunner: suspend (
        url: String,
        file: File,
        bookUrl: String,
        force: MangaForce,
        context: MangaTranslateContext,
    ) -> MangaPageOutcome = { url, file, bookUrl, force, context ->
        runPageBatch(
            listOf(PageInput(url, file, context.pageIndex ?: 0)),
            bookUrl,
            force,
            context = context,
        )[url] ?: MangaPageOutcome.Failed
    }

    private val queue = MangaTranslationQueue(pageRunner, scope, sourcePage)

    // Declared before the init block below: its collector writes this flow and may
    // run before later properties are initialized.
    private val _progress = MutableStateFlow<Pair<Int, Int>?>(null)
    init {
        engineClient.bind()
        // Artifacts are regenerable; a pipeline/version change makes the stored key stale, so
        // drop the whole cache once instead of leaving mixed old/new pages on disk.
        val storedVersion = statePrefs.getString("pipeline_version", null)
        if (storedVersion != PIPELINE_VERSION) {
            runCatching { store.clearAll() }
            statePrefs.edit().putString("pipeline_version", PIPELINE_VERSION).apply()
            MiruLog.event(TAG, "cache-cleared", "from" to (storedVersion ?: "none"), "to" to PIPELINE_VERSION)
        }
        scope.launch {
            queue.progress.collect { p ->
                // Chapter jobs own progress while active; page-window worker owns it otherwise.
                if (activeJob?.isActive != true) _progress.value = p
            }
        }
    }

    override val translatedPages: StateFlow<Set<String>> = queue.ready
    override val pageRevisions: StateFlow<Map<String, Int>> = queue.revisions
    override val progress: StateFlow<Pair<Int, Int>?> = _progress.asStateFlow()

    private fun reportChapterProgress(done: Int, total: Int) { _progress.value = done to total }
    private fun clearChapterProgress() {
        if (activeJob?.isActive != true) _progress.value = null
    }

    private val _chapterStates = kotlinx.coroutines.flow.MutableStateFlow<Map<String, MangaChapterState>>(emptyMap())
    override val chapterStates: StateFlow<Map<String, MangaChapterState>> = _chapterStates

    private var modelsJob: Job? = null

    override fun translateChapter(bookUrl: String, chapterIndex: Int, chapterUrl: String) {
        // A chapter run owns the engine. The reader's page window may still be mid-page (the
        // reader stays in the back stack), and two page requests make the service cancel one of
        // them mid-flight; drop the window before starting instead of racing it.
        queue.stop()
        // A book-screen run must be the same tracked owner as a reader run, or clear and page
        // mode cannot cancel it and progress stays latched.
        runChapter(bookUrl, chapterIndex, chapterUrl, force = false)?.let { activeJob = it }
    }

    override suspend fun retranslateChapter(
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String,
        urls: List<String>,
    ): Boolean {
        // Same ownership rule as translateChapter: a chrome retranslate in page mode used to
        // start a chapter job next to the live page window; the service cancels the older page
        // request and the window worker could be left waiting on a callback that never comes.
        queue.stop()
        val job = runChapter(bookUrl, chapterIndex, chapterUrl, force = true, urls = urls) ?: return false
        activeJob = job
        try {
            job.join()
        } finally {
            if (activeJob == job) activeJob = null
        }
        return _chapterStates.value[chapterUrl]?.status in
            setOf(MangaChapterStatus.Ready, MangaChapterStatus.Partial)
    }

    /**
     * The launched chapter job, or null when it is already queued/running or this build cannot letter.
     * [urls] are the reader's own page refs: the store keys artifacts by that exact string, so the
     * reader finds them. Only when the reader supplies none (book-screen jobs) do we derive them.
     */
    private fun runChapter(
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String,
        force: Boolean,
        urls: List<String> = emptyList(),
        reportProgress: Boolean = true,
    ): Job? {
        if (!engine.isSupported()) {
            MiruLog.event(TAG, "page-visible-skip", "reason" to "unsupported")
            return null
        }
        if (targetFor(bookUrl) == null) {
            MiruLog.event(TAG, "page-visible-skip", "reason" to "no-target")
            return null
        }
        val current = _chapterStates.value[chapterUrl]
        if (current?.status == MangaChapterStatus.Queued || current?.status == MangaChapterStatus.Running) return null
        val runId = runSequence.incrementAndGet()
        runIds[chapterUrl] = runId
        updateChapter(chapterUrl, MangaChapterState(MangaChapterStatus.Queued))
        return scope.launch {
            val self = coroutineContext[Job]
            self?.let { job ->
                chapterJobs[chapterUrl] = job
                job.invokeOnCompletion { chapterJobs.remove(chapterUrl, job) }
            }
            var done = 0
            var total = 0
            try {
                if (!modelsUsable()) {
                    updateChapter(
                        chapterUrl,
                        MangaChapterState(MangaChapterStatus.Failed),
                    )
                    return@launch
                }
                // Pages are fetched one by one by the loop below (same on-demand path the reader
                // uses). Downloading the whole chapter first meant minutes of silence before the
                // first lettered page and no progress at all.
                val pageUrls = urls.ifEmpty {
                    runCatchingCancellable { pageUrlsFor(bookUrl, chapterIndex) }
                        .onFailure { MiruLog.event(TAG, "chapter-pages-failed", "error" to (it::class.simpleName ?: "?")) }
                        .getOrDefault(emptyList())
                }
                MiruLog.event(
                    TAG, "chapter-pages",
                    "index" to chapterIndex,
                    "count" to pageUrls.size,
                    "first" to (pageUrls.firstOrNull()?.let { MiruLog.idHash(it) } ?: "-"),
                )
                if (pageUrls.isEmpty()) {
                    updateChapter(
                        chapterUrl,
                        MangaChapterState(MangaChapterStatus.Failed),
                    )
                    return@launch
                }
                total = pageUrls.size
                activeBookUrl = bookUrl
                var failed = false
                var partial = false
                // The engine service builds and keeps its pipeline; the app process only builds one
                // as the in-process fallback (pageRunner does that lazily, under jobMutex).
                updateChapter(chapterUrl, MangaChapterState(MangaChapterStatus.Running, 0, total))
                if (reportProgress) reportChapterProgress(0, total)
                val target = targetFor(bookUrl)
                val batchSize = if (target != null && MangaPromptPlanner.isLlmProvider(target.provider) && pageUrls.size > 1) {
                    if (lowMemory) 2 else 3
                } else {
                    1
                }
                val chunks = pageUrls.indices.chunked(batchSize)
                var nextPrefetch: kotlinx.coroutines.Deferred<List<File?>>? = null
                try {
                    suspend fun fetchChunk(indices: List<Int>): List<File?> = coroutineScope {
                        indices.map { idx ->
                            async(Dispatchers.IO) {
                                runCatchingCancellable { sourcePage(pageUrls[idx]) }
                                    .onFailure {
                                        MiruLog.event(
                                            TAG, "chapter-page-source-error",
                                            "index" to idx, "error" to (it::class.simpleName ?: "?"),
                                        )
                                    }
                                    .getOrNull()
                            }
                        }.awaitAll()
                    }
                    for (cIdx in chunks.indices) {
                        val chunk = chunks[cIdx]
                        val files = if (nextPrefetch != null) {
                            runCatchingCancellable { nextPrefetch.await() }
                                .getOrDefault(List(chunk.size) { null })
                        } else {
                            fetchChunk(chunk)
                        }
                        nextPrefetch = if (cIdx + 1 < chunks.size) {
                            val nextChunk = chunks[cIdx + 1]
                            async(Dispatchers.IO) { fetchChunk(nextChunk) }
                        } else {
                            null
                        }
                        val validInputs = mutableListOf<PageInput>()
                        for (pos in chunk.indices) {
                            val pageIdx = chunk[pos]
                            val url = pageUrls[pageIdx]
                            val file = files.getOrNull(pos)
                            if (file == null) {
                                failed = true
                                MiruLog.event(TAG, "chapter-page-source-missing", "index" to pageIdx)
                            } else {
                                validInputs += PageInput(url, file, pageIdx)
                            }
                        }
                        if (validInputs.isNotEmpty()) {
                            val forceFlag = if (force) MangaForce.FULL else MangaForce.NONE
                            val batchOutcomes = runCatchingCancellable {
                                runPageBatch(
                                    pages = validInputs,
                                    bookUrl = bookUrl,
                                    force = forceFlag,
                                    context = currentChapterContext(bookUrl, chapterIndex),
                                )
                            }.getOrDefault(emptyMap())
                            ensureActive()
                            for (input in validInputs) {
                                val outcome = batchOutcomes[input.pageUrl] ?: MangaPageOutcome.Failed
                                if (outcome == MangaPageOutcome.Failed) {
                                    failed = true
                                } else {
                                    done++
                                    if (outcome == MangaPageOutcome.WrittenPartial) partial = true
                                    queue.markReady(input.pageUrl)
                                    // Only a fresh write needs a reload; a cached page already looks right, and
                                    // bumping it would blank the page every time a chapter run starts.
                                    if (outcome == MangaPageOutcome.Written || outcome == MangaPageOutcome.WrittenPartial) {
                                        queue.bumpRevision(input.pageUrl)
                                    }
                                }
                            }
                        }
                        ensureActive()
                        updateChapter(chapterUrl, MangaChapterState(MangaChapterStatus.Running, done, total))
                        if (reportProgress) reportChapterProgress(done, total)
                    }
                } finally {
                    nextPrefetch?.cancel()
                }
                ensureActive()
                val status = when {
                    failed && done == 0 -> MangaChapterStatus.Failed
                    failed || partial -> MangaChapterStatus.Partial
                    else -> MangaChapterStatus.Ready
                }
                updateChapter(
                    chapterUrl,
                    MangaChapterState(status, done, total),
                )
                MiruLog.event(
                    TAG, "chapter-done", "done" to done, "total" to total,
                    "force" to force, "status" to status,
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                // A cancelled run must not leave the chapter stuck as "Running", or a later
                // chapter-mode visit is skipped as already in flight. Guard with [runId] so an
                // older cancelled job can never erase a newly started run's state.
                _chapterStates.update { states ->
                    if (runIds[chapterUrl] == runId && states[chapterUrl]?.status == MangaChapterStatus.Running) {
                        states - chapterUrl
                    } else {
                        states
                    }
                }
                MiruLog.event(TAG, "chapter-cancelled", "done" to done, "total" to total)
                throw ce
            } finally {
                runIds.remove(chapterUrl, runId)
                // The job is never "completed" inside its own finally, so the only
                // question is whether a newer run has taken over the counter.
                if (self != null && activeJob == self) _progress.value = null
            }
        }
    }

    private fun updateChapter(chapterUrl: String, state: MangaChapterState) {
        _chapterStates.update { it + (chapterUrl to state) }
    }

    private fun stopChapterJobs() {
        pageWarmJob?.cancel()
        pageWarmJob = null
        chapterJobs.values.toList().forEach { it.cancel() }
        chapterJobs.clear()
        activeJob?.cancel()
        activeJob = null
        prefetchJob?.cancel()
        prefetchJob = null
        chapterDone = ""
        chapterDoneKey = ""
        chapterPrefetched = ""
        _progress.value = null
    }

    override fun cancelTranslation() {
        stopChapterJobs()
        // Stops the window worker; its in-flight page is cancelled through the binder client.
        queue.stop()
        // Cancelled work must not come back as a finished or failed chapter badge.
        _chapterStates.update { states ->
            states.filterValues {
                it.status != MangaChapterStatus.Running && it.status != MangaChapterStatus.Queued
            }
        }
        MiruLog.event(TAG, "translation-cancelled")
    }

    fun onArtifactsCleared() {
        cancelTranslation()
        store.clearAll()
        queue.forgetAll()
        _chapterStates.value = emptyMap()
        MiruLog.event(TAG, "artifacts-cleared")
    }

    override fun cancelChapter(chapterUrl: String) {
        if (chapterUrl.isNotBlank()) {
            chapterJobs.remove(chapterUrl)?.cancel()
            _chapterStates.update { it - chapterUrl }
        }
        if (chapterUrl.isBlank() || chapterUrl == chapterDone) {
            chapterDone = ""
            chapterDoneKey = ""
            activeJob?.cancel()
            activeJob = null
            prefetchJob?.cancel()
            prefetchJob = null
            val prefetched = chapterPrefetched
            chapterPrefetched = ""
            if (prefetched.isNotBlank()) {
                chapterJobs.remove(prefetched)?.cancel()
                _chapterStates.update { it - prefetched }
            }
            _progress.value = null
        } else if (chapterUrl == chapterPrefetched) {
            prefetchJob?.cancel()
            prefetchJob = null
            chapterPrefetched = ""
        }
        pageWarmJob?.cancel()
        pageWarmJob = null
        queue.stop()
        if (chapterJobs.isEmpty() && activeJob?.isActive != true && prefetchJob?.isActive != true) {
            engineClient.releaseWhenIdle(MangaIdleReleaseTimer.READER_CLOSE_GRACE_MS)
        }
        MiruLog.event(TAG, "chapter-left-cancelled", "chapter" to MiruLog.idHash(chapterUrl))
    }

    override suspend fun clearChapter(bookUrl: String, chapterIndex: Int, chapterUrl: String) {
        val urls = runCatchingCancellable { pageUrlsFor(bookUrl, chapterIndex) }.getOrDefault(emptyList())
        store.clearPages(urls)
        queue.forget(urls)
        _chapterStates.update { it - chapterUrl }
        val wasActiveChapter = chapterUrl == chapterDone
        if (wasActiveChapter) {
            chapterDone = ""
            chapterDoneKey = ""
            chapterJobs.remove(chapterUrl)?.cancel()
            activeJob?.cancel()
            activeJob = null
            _progress.value = null
        }
        if (chapterUrl == chapterPrefetched) {
            prefetchJob?.cancel()
            prefetchJob = null
            chapterPrefetched = ""
        }
        MiruLog.event(TAG, "chapter-cleared", "pages" to urls.size)
        if (wasActiveChapter && targetFor(bookUrl) != null && activeBookUrl == bookUrl &&
            dev.mirutime.app.features.settings.data.AppSettings.mangaTranslationMode == "chapter"
        ) {
            chapterDone = chapterUrl
            chapterDoneKey = "$chapterUrl|${pageKeyVersion(bookUrl)}"
            activeJob = runChapter(bookUrl, chapterIndex, chapterUrl, force = false, urls = urls)
        }
    }

    override suspend fun pageFile(url: String): File? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        // A page is only substituted while translation is actually on for this book; otherwise the
        // reader must fall back to the original immediately (switching the switch off mid-chapter).
        val currentBook = activeBookUrl ?: run {
            MiruLog.event(TAG, "page-file", "url" to MiruLog.idHash(url), "got" to false, "why" to "no-book")
            return@withContext null
        }
        if (targetFor(currentBook) == null) {
            MiruLog.event(TAG, "page-file", "url" to MiruLog.idHash(url), "got" to false, "why" to "no-target")
            return@withContext null
        }
        // The reader only needs to know whether this page has lettering from the current run.
        // Hashing the source here cost ~30-100 ms per page (SHA-256 over a multi-MB file, plus
        // the per-URL mutex while the preload holds it) and only refreshed the commit key; the
        // exact key is still checked when a page is translated. A page whose source was evicted
        // never stalled display either.
        val image = store.pageImage(url)
        val imageOk = image.isFile && image.length() > 0L
        val stored = if (imageOk) store.load(url) else null
        val served = MangaTranslationStore.shouldServeArtifact(
            imageExists = imageOk,
            storedKey = stored?.key,
            runPrefix = pageKeyVersion(currentBook),
            noText = stored?.noText == true,
        )
        MiruLog.event(
            TAG, "page-file", "url" to MiruLog.idHash(url), "got" to served,
            "why" to if (served) "stored" else "none",
        )
        if (served) image else null
    }

    override fun onPageVisible(
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String,
        pageUrls: List<String>,
        index: Int,
        nextChapterIndex: Int?,
        nextChapterUrl: String?,
        nextPageUrls: List<String>,
    ) {
        if (!engine.isSupported()) return
        if (activeBookUrl != bookUrl) {
            synchronized(activeSessionUrls) { activeSessionUrls.clear() }
        }
        activeBookUrl = bookUrl
        val sessionUrls = synchronized(activeSessionUrls) {
            activeSessionUrls.addAll(pageUrls)
            activeSessionUrls.addAll(nextPageUrls)
            activeSessionUrls.toList()
        }
        // Translation has to be switched on for this book (book/plugin/global level), and the
        // source script has to be one the OCR backend can read.
        val supportedTarget = targetFor(bookUrl)?.takeIf {
            dev.mirutime.manga.MangaLanguages.isSupported(it.source?.value)
        }
        if (supportedTarget == null) {
            // Translation was switched off (or uses an unsupported script): stop background jobs
            // immediately and bump page revisions so the reader drops any translated image and shows originals.
            queue.stop()
            stopChapterJobs()
            _chapterStates.value = emptyMap()
            val offKey = "off|$bookUrl"
            if (activeTargetKey.isNotEmpty() && activeTargetKey != offKey) {
                activeTargetKey = offKey
                queue.forget(sessionUrls)
                queue.bumpRevisions(sessionUrls)
                MiruLog.event(TAG, "translation-disabled", "pages" to sessionUrls.size)
            } else if (activeTargetKey.isEmpty()) {
                activeTargetKey = offKey
            }
            return
        }
        val onKey = pageKeyVersion(bookUrl)
        if (activeTargetKey.isNotEmpty() && activeTargetKey != onKey) {
            val wasOff = activeTargetKey.startsWith("off|")
            activeTargetKey = onKey
            if (!wasOff) queue.forget(sessionUrls)
            queue.bumpRevisions(sessionUrls)
            MiruLog.event(TAG, "translation-target-changed", "wasOff" to wasOff, "pages" to sessionUrls.size)
        } else if (activeTargetKey.isEmpty()) {
            activeTargetKey = onKey
        }
        if (dev.mirutime.app.features.settings.data.AppSettings.mangaTranslationMode == "chapter") {
            // Chapter mode owns progress/work; drop any page-window worker left from page mode.
            pageWarmJob?.cancel()
            pageWarmJob = null
            queue.stop()
            // Runs once per chapter+settings: changing prompt/provider re-runs the open chapter,
            // while simple page turns do not restart active work.
            val doneKey = "$chapterUrl|${pageKeyVersion(bookUrl)}"
            if (doneKey != chapterDoneKey) {
                if (chapterDone == chapterUrl) {
                    chapterJobs.remove(chapterUrl)?.cancel()
                    activeJob?.cancel()
                    _chapterStates.update { it - chapterUrl }
                }
                chapterDone = chapterUrl
                chapterDoneKey = doneKey
                runChapter(bookUrl, chapterIndex, chapterUrl, force = false, urls = pageUrls)
                    ?.let { activeJob = it }
            }
            // Prefetch the next chapter behind this one, keyed by the reader's refs for it. Its
            // document is loaded as a neighbour, sometimes after this effect first runs, so this
            // waits for non-empty refs and runs again (the effect keys on them).
            if (
                nextChapterIndex != null && nextChapterUrl != null &&
                nextPageUrls.isNotEmpty() && nextChapterUrl != chapterPrefetched
            ) {
                chapterPrefetched = nextChapterUrl
                val current = activeJob
                prefetchJob?.cancel()
                prefetchJob = scope.launch {
                    var nextJob: Job? = null
                    try {
                        current?.join()
                        // The reader may have left chapter mode while this waited; page mode owns the
                        // work then, so do not start a chapter run the reader no longer wants.
                        if (dev.mirutime.app.features.settings.data.AppSettings.mangaTranslationMode == "chapter") {
                            nextJob = runChapter(
                                bookUrl, nextChapterIndex, nextChapterUrl,
                                force = false, urls = nextPageUrls, reportProgress = false,
                            )
                            nextJob?.join()
                        }
                    } finally {
                        nextJob?.let { job ->
                            job.cancel()
                            chapterJobs.remove(nextChapterUrl, job)
                        }
                    }
                }
            }
        } else {
            // Page mode follows the reader: each page change moves the warm window. Lettering a
            // whole chapter is no longer wanted, so a chapter job from chapter mode is cancelled
            // and the chapter released, so a later switch back to chapter mode starts it over
            // instead of silently skipping it.
            stopChapterJobs()
            val configured = dev.mirutime.app.features.settings.data.AppSettings.mangaTranslationAhead
            // Same window as the reader preload: at least two pages, five by default, five on 4 GB.
            val ahead = dev.mirutime.feature.reader.MangaReaderLimits.ahead(configured, lowMemory)
            pageWarmJob?.cancel()
            pageWarmJob = scope.launch {
                if (!modelsUsable()) return@launch
                ensureActive()
                if (activeBookUrl != bookUrl || targetFor(bookUrl) == null ||
                    dev.mirutime.app.features.settings.data.AppSettings.mangaTranslationMode == "chapter"
                ) {
                    return@launch
                }
                // The engine service owns the pipeline: building a second one here only doubled
                // memory and delayed the first page by the whole detector+OCR load.
                queue.request(
                    pageUrls,
                    index,
                    ahead,
                    bookUrl,
                    context = currentChapterContext(bookUrl, chapterIndex),
                )
            }
        }
    }

    /** Cache identity: pipeline version, source/target/provider, prompt hash, and book (no raw URL). */
    private fun pageKeyVersion(bookUrl: String): String {
        val target = targetFor(bookUrl)
        val promptHash = target?.prompt?.let {
            dev.mirutime.app.features.translation.data.ChapterTranslationPlanner.promptHash(it).take(12)
        } ?: "noprompt"
        return "$PIPELINE_VERSION-${target?.source?.value ?: "none"}-" +
            "${target?.target?.value ?: "none"}-${target?.provider?.name ?: "none"}-" +
            "$promptHash-${MiruLog.idHash(bookUrl)}"
    }

    /** OCR model depends on the source script, so a language change rebuilds the pipeline. */
    private suspend fun ensurePipeline(source: String?) {
        if (source == null || source == pipelineSource) return
        // Serialise the build: two callers used to build a detector each, peaking at ~300 MB
        // before either pipeline was installed.
        pipelineBuildLock.withLock {
            if (source == pipelineSource) return
            val (recFile, keys) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (source in setOf("ko")) readOcrAssetFiles(source) else null to null
            }
            val built = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                engine.createPipeline(
                    loadMangaTypeface(context),
                    source, null, keys,
                    lowMemory = lowMemory,
                    balanced = balanced,
                    detectorBackend = detectorBackend(),
                    inpaintBackend = inpaintBackend(),
                    debugDumpDir = detectorDumpDir(),
                    debugAbDetector = detectorAb(),
                    paddleRecFile = recFile,
                )
            }
            if (built == null) {
                MiruLog.event(TAG, "pipeline-unavailable", "source" to source)
                // A stale pipeline would letter the new source with the old OCR and store it
                // under the new key; drop it so the next attempt rebuilds instead.
                translator.exclusive {
                    pipeline?.close()
                    pipeline = null
                    pipelineSource = null
                }
                return
            }
            // A pipeline owns ~185 MB of native weights, so the old one must be closed; but never
            // while a page is being processed, hence the swap under the translator's lock.
            translator.exclusive {
                if (source == pipelineSource) {
                    built.close()
                    return@exclusive
                }
                val previous = pipeline
                pipeline = built
                pipelineSource = source
                previous?.close()
            }
        }
    }

    /** Bundled PP-OCR net (shared) plus the language dictionary. */
    private fun readOcrAssetFiles(tag: String): Pair<File?, String?> {
        val rec = modelFile("${tag}_rec.onnx")
        val keys = modelText("${tag}_keys.txt")
        if (rec == null || keys == null) MiruLog.event(TAG, "ocr-models-missing", "lang" to tag)
        return rec to keys
    }

    /** Model files live in modelsDir (downloaded from MangaModels/models.json), not in the APK. */
    private fun modelDir(): File = File(context.filesDir, "manga_models")
    private fun modelFile(name: String): File? =
        modelDir().resolve(name).takeIf { it.isFile && it.length() > 0L }
    private fun modelText(name: String): String? =
        runCatching { modelDir().resolve(name).takeIf { it.exists() }?.readText() }.getOrNull()

    /**
     * Models are never fetched behind the user's back: only what is already on disk is resolved.
     * Downloading is an explicit action ([downloadModels]) from the manga settings section.
     */
    private suspend fun modelsUsable(): Boolean {
        if (modelsChecked) return modelsAvailable
        modelsLock.withLock {
            if (!modelsChecked) {
                val ready = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val dir = File(context.filesDir, "manga_models")
                    val core = dir.resolve("manga_det.onnx").exists() &&
                        dir.resolve("manga_rec.onnx").exists()
                    val inpaint = if (engine.usesNcnnInpaint()) engine.resolveModels() != null
                    else dir.resolve("aot_folded.onnx").exists()
                    core && inpaint
                }
                if (!ready) MiruLog.event(TAG, "models-absent")
                modelsAvailable = ready
                modelsChecked = true
            }
        }
        return modelsAvailable
    }

    /** Explicit user action: fetch and verify the vision weights, reporting progress. */
    fun downloadModels(onProgress: (Int, String) -> Unit, onDone: (Boolean) -> Unit) {
        modelsJob?.cancel()
        modelsJob = scope.launch {
            var ok = false
            var lastPercent = -1
            var lastName = ""
            try {
                ok = engine.ensureModels { progress ->
                    if (progress is ModelProgress.Downloading && progress.total > 0) {
                        val percent = (progress.bytes * 100 / progress.total).toInt()
                        if (percent != lastPercent || progress.name != lastName) {
                            lastPercent = percent
                            lastName = progress.name
                            onProgress(percent, progress.name)
                        }
                    }
                }
                // The engine process builds its own pipeline on the next page; warming one in
                // the app here would double the 153 MB detector during a settings download.
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                MiruLog.event(TAG, "models-failed", "error" to (t::class.simpleName ?: "unknown"))
            } finally {
                if (ok) {
                    modelsAvailable = true
                    modelsChecked = true
                }
                onDone(ok)
            }
        }
    }

    private suspend fun translate(
        units: List<MangaUnit>,
        bookUrl: String,
        context: MangaTranslateContext = MangaTranslateContext(),
    ): Map<String, String> {
        val target = targetFor(bookUrl) ?: run {
            MiruLog.event(TAG, "translate-skip", "reason" to "no-target")
            return emptyMap()
        }
        val translations = manager() ?: run {
            MiruLog.event(TAG, "translate-skip", "reason" to "no-manager")
            return emptyMap()
        }
        val isLlm = MangaPromptPlanner.isLlmProvider(target.provider)
        val sourceLang = target.source?.value
        val preparedUnits = units.map { unit ->
            unit to dev.mirutime.manga.MangaTextNormalizer.prepareForProvider(unit.text, sourceLang, isLlm)
        }
        val wrappedIds = preparedUnits.mapNotNullTo(HashSet()) { (unit, prep) ->
            if (prep.wrappedInQuotes) unit.id else null
        }
        val sourceById = units.associate { it.id to it.text }
        val request = BatchTranslationRequest(
            bookId = bookUrl.hashCode().toLong(),
            chapterKey = "",
            units = preparedUnits.map { (unit, prep) ->
                TranslationUnit(id = unit.id, text = prep.text, maxChars = unit.maxChars)
            },
            source = target.source,
            target = target.target,
            provider = target.provider,
            prompt = target.prompt,
            revision = TranslationRevision(pipelineVersion = pageKeyVersion(bookUrl)),
            meta = TranslationRequestMeta(
                sessionId = "manga-${System.currentTimeMillis()}-${translateSequence.incrementAndGet()}",
                kind = TranslationOperationKind.MANGA,
                bookTitle = context.bookTitle,
                chapterTitle = context.chapterTitle,
                chapterIndex = context.chapterIndex,
                pageIndex = context.pageIndex,
                pageIndexes = context.pageIndexes,
            ),
        )
        return when (val result = translations.translateBatch(request)) {
            is Outcome.Ok -> result.value.translations.mapValues { (id, text) ->
                dev.mirutime.manga.MangaTextNormalizer.postProcessTranslation(
                    translated = text,
                    source = sourceById[id].orEmpty(),
                    wrappedInQuotes = id in wrappedIds,
                )
            }
            is Outcome.Err -> {
                MiruLog.event(
                    TAG, "translate-failed",
                    "provider" to target.provider,
                    "source" to target.source?.value,
                    "target" to target.target.value,
                    "error" to result.error::class.simpleName,
                )
                emptyMap()
            }
        }
    }

    private suspend fun currentChapterContext(
        bookUrl: String,
        chapterIndex: Int,
    ): MangaTranslateContext {
        val resolved = runCatchingCancellable { contextFor(bookUrl, chapterIndex) }
            .onFailure { error ->
                MiruLog.w(
                    TAG,
                    "event=manga-context-failed error=${error::class.simpleName ?: "error"}",
                )
            }
            .getOrNull()
        return MangaTranslateContext(
            bookTitle = resolved?.bookTitle?.takeIf { it.isNotBlank() },
            chapterIndex = chapterIndex,
            chapterTitle = resolved?.chapterTitle?.takeIf { it.isNotBlank() },
        )
    }

    private companion object {
        const val TAG = "MangaArtifacts"
        const val MODELS_DIR = "manga_models"
        const val ARTIFACTS_DIR = "manga_tx"
        // Bump when the erase/render output changes so cached pages are regenerated.
        const val PIPELINE_VERSION = "manga-22"
    }
}
