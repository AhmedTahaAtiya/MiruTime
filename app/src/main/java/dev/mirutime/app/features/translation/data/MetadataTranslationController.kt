package dev.mirutime.app.features.translation.data

import dev.mirutime.core.log.MiruLog
import dev.mirutime.app.features.translation.domain.MetadataRequest
import dev.mirutime.app.features.translation.domain.MetadataTranslationResult
import dev.mirutime.app.features.translation.domain.TranslationEngine
import dev.mirutime.core.api.Outcome
import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationOperationKind
import dev.mirutime.translator.TranslationUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class MetadataTranslationStatus { Loading, Ready, Failed }

/** Everything a FULL-mode metadata request needs, resolved once per book. */
data class MetadataConfig(
    val source: LanguageCode?,
    val target: LanguageCode,
    val provider: ProviderId,
    val prompt: PromptSpec?,
)

/** Title lane identity: composite `libraryBookKey(installId, url)` or a raw URL. */
data class TitleTranslationJob(
    val bookKey: String,
    val title: String,
    val config: MetadataConfig,
)

/** Book page: title, synopsis and every chapter title in one batch. */
data class BookMetadataJob(
    val bookUrl: String,
    val title: String,
    val description: String,
    val chapters: List<Pair<Int, String>>,
    val config: MetadataConfig,
    // Full scope can switch chapter titles off while keeping title/description.
    val includeChapterTitles: Boolean = true,
    // Source status text, translated with the rest of the details batch.
    val status: String? = null,
    // Source genres, translated with the rest of the details batch.
    val genres: List<String> = emptyList(),
)

/**
 * Reader: book title plus chapter titles, without the synopsis. Keeping it a
 * separate kind means the reader never marks the book details as loaded, so
 * the book page can still translate its description afterwards.
 */
data class ReaderChaptersJob(
    val bookUrl: String,
    val title: String,
    val chapters: List<Pair<Int, String>>,
    val config: MetadataConfig,
    val includeChapterTitles: Boolean = true,
)

data class BookMetadataTranslation(
    val config: MetadataConfig,
    val status: MetadataTranslationStatus,
    val title: String? = null,
    val description: String? = null,
    val translatedStatus: String? = null,
    // Source text the translation was made from; a changed source invalidates
    // it instead of showing a stale translation.
    val translatedStatusSource: String? = null,
    val chapterTitles: Map<Int, String> = emptyMap(),
    val detailsLoaded: Boolean = false,
    // Translated genres and the exact source list they came from; a changed
    // source list invalidates them instead of showing stale chips.
    val genres: List<String> = emptyList(),
    val translatedGenresSource: List<String> = emptyList(),
    /** Provider that actually served the batch (free fallback may differ). */
    val provider: ProviderId? = null,
    /**
     * Request this entry currently waits for. A result is only allowed to paint
     * when its job key still matches, so a slow batch that started before a
     * re-submit (or a navigation) cannot overwrite newer state.
     */
    val pendingKey: String? = null,
)

/**
 * Translates book metadata for FULL scope. Titles are batched per identical
 * config, so the library warms N cards with one request; opening a book sends
 * its synopsis and chapter titles in another batch. Results are keyed by the
 * composite book key and only shown while the config still matches.
 */
class MetadataTranslationController(
    private val engine: TranslationEngine,
    private val scope: CoroutineScope,
    private val store: MetadataTranslationStore? = null,
    private val logEnricher: ((TranslationLogStore.MetadataLogEnrichment) -> Unit)? = null,
) {
    private val _state = MutableStateFlow<Map<String, BookMetadataTranslation>>(emptyMap())
    val state: StateFlow<Map<String, BookMetadataTranslation>> = _state.asStateFlow()

    private val queueLock = Any()
    private val interactivePending = ArrayDeque<Pending>()
    private val backgroundPending = ArrayDeque<Pending>()
    private val queued = mutableSetOf<String>()
    // Insertion-ordered book keys for the small in-memory cache.
    private val order = LinkedHashSet<String>()
    private var interactiveWorker: Job? = null
    private var backgroundWorker: Job? = null

    suspend fun submitTitles(jobs: List<TitleTranslationJob>) {
        val missing = jobs
            .filter { it.title.isNotBlank() }
            .distinctBy { it.bookKey }
            .filterNot { hasTitleOrLoading(it.bookKey, it.config) }
        if (missing.isEmpty()) return

        // Cache-size independent: a title already persisted for this config is
        // restored from the store and never re-sent to the provider.
        var restored = 0
        val requests = mutableListOf<TitleTranslationJob>()
        missing.groupBy { it.config }.forEach { (config, group) ->
            val stored = store?.let {
                try {
                    it.loadTitles(group.map { job -> job.bookKey }, config.storeKey())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    MiruLog.e("translation", "event=metadata-title-fallback-failed", error)
                    emptyMap()
                }
            }.orEmpty()
            group.forEach { job ->
                val hit = stored[job.bookKey]
                if (hit != null && !hit.title.isNullOrBlank()) {
                    mergeStored(job.bookKey, config, hit)
                    restored++
                } else {
                    requests += job
                }
            }
        }
        MiruLog.event(
            "translation",
            "titles-store-fallback",
            "missing" to missing.size,
            "restored" to restored,
            "requested" to requests.size,
        )
        if (requests.isEmpty()) return

        requests.groupBy { it.config }.forEach { (config, group) ->
            // Re-filter under queueLock after suspending on store.loadTitles so
            // a Details/Chapters/Titles job started meanwhile is never clobbered.
            synchronized(queueLock) {
                val activeGroup = group.filterNot { job ->
                    hasTitleOrLoading(job.bookKey, config).also { skip ->
                        if (skip) {
                            MiruLog.d(
                                "translation",
                                "event=metadata-title-skip reason=ready-or-loading book=${MiruLog.idHash(job.bookKey)}",
                            )
                        }
                    }
                }
                if (activeGroup.isEmpty()) return@synchronized
                val units = activeGroup.mapIndexed { index, job ->
                    TranslationUnit(id = index.toString(), text = job.title)
                }
                val logSessionId = nextMetadataLogSessionId()
                val request = MetadataRequest(
                    bookId = activeGroup.first().bookKey.hashCode().toLong(),
                    key = "meta-titles:${config.cacheKey()}",
                    units = units,
                    source = config.source,
                    target = config.target,
                    provider = config.provider,
                    prompt = config.prompt,
                    kind = TranslationOperationKind.TITLE,
                    bookTitle = activeGroup.singleOrNull()?.title,
                    bookTitles = if (activeGroup.size > 1) {
                        activeGroup.map { it.title }
                    } else {
                        emptyList()
                    },
                    bookCount = activeGroup.size.takeIf { it > 1 },
                    logSessionId = logSessionId,
                )
                val pendingKey = "titles:${config.cacheKey()}:" +
                    activeGroup.joinToString("|") { it.bookKey }
                enqueueLocked(
                    Pending(
                        key = pendingKey,
                        books = activeGroup.map { it.bookKey },
                        config = config,
                        request = request,
                        kind = MetadataKind.Titles,
                        logSessionId = logSessionId,
                    ),
                ) {
                    activeGroup.forEach { markLoading(it.bookKey, config, pendingKey) }
                }
            }
        }
    }

    fun submitBook(job: BookMetadataJob) {
        val cleanChapters = job.chapters
            .filter { it.first >= 0 && it.second.isNotBlank() }
            .distinctBy { it.first }
        // Toggling chapter titles on after a details-only run must request them.
        val loadedChapterTitles = _state.value[job.bookUrl]
            ?.takeIf { it.config == job.config }
            ?.chapterTitles
            .orEmpty()
        val neededChapterTitles = cleanChapters.map { it.first }
        val chapterTitlesLoaded = neededChapterTitles.all { it in loadedChapterTitles }
        val genres = normalizedGenres(job.genres)
        if (hasDetails(job.bookUrl, job.config, job.status) &&
            (!job.includeChapterTitles || chapterTitlesLoaded) &&
            hasGenres(job.bookUrl, job.config, genres)
        ) {
            return
        }
        val units = buildList {
            job.title.takeIf { it.isNotBlank() }?.let { add(TranslationUnit("0", it)) }
            job.description.takeIf { it.isNotBlank() }?.let { add(TranslationUnit("1", it)) }
            job.status?.takeIf { it.isNotBlank() }?.let {
                add(TranslationUnit(STATUS_ID.toString(), it.trim()))
            }
            genres.forEachIndexed { index, genre ->
                add(TranslationUnit((GENRE_ID_BASE - index).toString(), genre))
            }
            if (job.includeChapterTitles) {
                cleanChapters.forEach { (index, title) ->
                    add(TranslationUnit((index + FIRST_CHAPTER_ID).toString(), title))
                }
            }
        }
        if (units.isEmpty()) return

        val pendingKey = "book:${job.bookUrl}:${job.config.cacheKey()}:${unitsSignature(units)}"
        val logSessionId = nextMetadataLogSessionId()
        enqueue(
            Pending(
                key = pendingKey,
                books = listOf(job.bookUrl),
                config = job.config,
                request = MetadataRequest(
                    bookId = job.bookUrl.hashCode().toLong(),
                    key = "meta:${job.bookUrl}:${job.config.cacheKey()}",
                    units = units,
                    source = job.config.source,
                    target = job.config.target,
                    provider = job.config.provider,
                    prompt = job.config.prompt,
                    kind = TranslationOperationKind.METADATA,
                    bookTitle = job.title,
                    logSessionId = logSessionId,
                ),
                kind = MetadataKind.Details,
                logSessionId = logSessionId,
            ),
        ) {
            markLoading(job.bookUrl, job.config, pendingKey)
        }
    }

    fun submitChapters(job: ReaderChaptersJob) {
        // With chapter titles switched off, the title alone is the whole job:
        // once it is cached there is nothing left to ask for.
        if (!job.includeChapterTitles && hasTitle(job.bookUrl, job.config)) return
        if (hasChapters(job.bookUrl, job.config)) return
        val cleanChapters = job.chapters
            .filter { it.first >= 0 && it.second.isNotBlank() }
            .distinctBy { it.first }
        val units = buildList {
            job.title.takeIf { it.isNotBlank() }?.let { add(TranslationUnit("0", it)) }
            if (job.includeChapterTitles) {
                cleanChapters.forEach { (index, title) ->
                    add(TranslationUnit((index + FIRST_CHAPTER_ID).toString(), title))
                }
            }
        }
        if (units.isEmpty()) return

        val pendingKey = "chapters:${job.bookUrl}:${job.config.cacheKey()}:${unitsSignature(units)}"
        synchronized(queueLock) {
            val logSessionId = nextMetadataLogSessionId()
            // Never let a reader chapter batch clobber an in-flight Details batch
            // for the same book and config.
            val current = _state.value[job.bookUrl]
            if (current != null &&
                current.config == job.config &&
                current.status == MetadataTranslationStatus.Loading &&
                current.pendingKey?.startsWith("book:") == true
            ) {
                MiruLog.d(
                    "translation",
                    "event=metadata-chapters-skip reason=details-loading book=${MiruLog.idHash(job.bookUrl)}",
                )
                return
            }
            enqueueLocked(
                Pending(
                    key = pendingKey,
                    books = listOf(job.bookUrl),
                    config = job.config,
                    request = MetadataRequest(
                        bookId = job.bookUrl.hashCode().toLong(),
                        key = "meta-chapters:${job.bookUrl}:${job.config.cacheKey()}",
                        units = units,
                        source = job.config.source,
                        target = job.config.target,
                        provider = job.config.provider,
                        prompt = job.config.prompt,
                        kind = TranslationOperationKind.METADATA,
                        bookTitle = job.title,
                        logSessionId = logSessionId,
                    ),
                    kind = MetadataKind.Chapters,
                    logSessionId = logSessionId,
                ),
            ) {
                markLoading(job.bookUrl, job.config, pendingKey)
            }
        }
    }

    private fun hasChapters(bookUrl: String, config: MetadataConfig): Boolean {
        val entry = _state.value[bookUrl]
        return entry?.config == config && entry.chapterTitles.isNotEmpty()
    }

    private fun hasTitle(bookUrl: String, config: MetadataConfig): Boolean {
        val entry = _state.value[bookUrl]
        return entry?.config == config && entry.title != null
    }

    private fun hasTitleOrLoading(bookUrl: String, config: MetadataConfig): Boolean {
        val entry = _state.value[bookUrl]
        return entry?.config == config &&
            (entry.title != null || entry.status == MetadataTranslationStatus.Loading)
    }

    private fun hasDetails(bookUrl: String, config: MetadataConfig, status: String?): Boolean {
        val entry = _state.value[bookUrl]
        // The source text, not the translated text, marks the attempt: an
        // empty provider answer must not re-send the whole batch forever.
        val source = status?.trim().orEmpty()
        val statusDone = source.isEmpty() || entry?.translatedStatusSource == source
        return entry?.config == config && entry.detailsLoaded && statusDone
    }

    private fun hasGenres(
        bookUrl: String,
        config: MetadataConfig,
        genres: List<String>,
    ): Boolean {
        if (genres.isEmpty()) return true
        val entry = _state.value[bookUrl]
        return entry?.config == config && entry.translatedGenresSource == genres
    }

    private fun markLoading(bookUrl: String, config: MetadataConfig, pendingKey: String) {
        _state.update { current ->
            val previous = current[bookUrl]?.takeIf { it.config == config }
            current + (bookUrl to BookMetadataTranslation(
                config = config,
                status = MetadataTranslationStatus.Loading,
                title = previous?.title,
                description = previous?.description,
                translatedStatus = previous?.translatedStatus,
                translatedStatusSource = previous?.translatedStatusSource,
                chapterTitles = previous?.chapterTitles.orEmpty(),
                detailsLoaded = previous?.detailsLoaded == true,
                genres = previous?.genres.orEmpty(),
                translatedGenresSource = previous?.translatedGenresSource.orEmpty(),
                provider = previous?.provider,
                pendingKey = pendingKey,
            ))
        }
        touch(bookUrl)
    }

    private fun entryWaitsFor(bookUrl: String, job: Pending): Boolean {
        val entry = _state.value[bookUrl] ?: return false
        return entry.config == job.config && entry.pendingKey == job.key
    }

    private fun enqueue(job: Pending, markState: () -> Unit) {
        synchronized(queueLock) {
            enqueueLocked(job, markState)
        }
    }

    private fun enqueueLocked(job: Pending, markState: () -> Unit) {
        val interactive = job.kind != MetadataKind.Titles
        val targetBook = if (interactive) job.books.singleOrNull() else null
        // A re-submit of a key that is already queued or in flight (C1 -> C2 -> C1)
        // must still make the entry wait for that key, or its result would never paint.
        fun repointIfNeeded() {
            if (targetBook != null && !entryWaitsFor(targetBook, job)) markState()
        }
        if (interactive) {
            if (interactivePending.any { it.key == job.key }) {
                repointIfNeeded()
                MiruLog.d("translation", "event=metadata-enqueue-skip reason=already-pending kind=${job.kind.name}")
                return
            }
            if (targetBook != null) {
                val iterator = interactivePending.iterator()
                while (iterator.hasNext()) {
                    val existing = iterator.next()
                    if (existing.books.singleOrNull() == targetBook) {
                        iterator.remove()
                        queued -= existing.key
                        MiruLog.d(
                            "translation",
                            "event=metadata-supersede-queued book=${MiruLog.idHash(targetBook)} kind=${existing.kind.name}",
                        )
                    }
                }
            }
        }
        if (!queued.add(job.key)) {
            // Already in flight: repoint the entry (also after dropping a newer
            // queued supersede) so the in-flight result is not stranded as stale.
            repointIfNeeded()
            MiruLog.d("translation", "event=metadata-enqueue-skip reason=already-queued kind=${job.kind.name}")
            return
        }
        markState()
        if (interactive) {
            interactivePending.addLast(job)
        } else {
            backgroundPending.addLast(job)
        }
        startWorkerLocked(interactive)
        MiruLog.event(
            "translation",
            "metadata-submit",
            "kind" to job.kind.name,
            "lane" to if (interactive) "interactive" else "background",
            "books" to job.books.size,
            "units" to job.request.units.size,
            "genres" to job.request.units.count {
                (it.id.toIntOrNull() ?: 0) <= GENRE_ID_BASE
            },
        )
    }

    // An empty queue retires its lane worker under the same lock enqueue uses,
    // so a job added while the worker is exiting always starts a new one.
    private fun nextPending(interactive: Boolean): Pending? = synchronized(queueLock) {
        val queue = if (interactive) interactivePending else backgroundPending
        queue.removeFirstOrNull().also {
            if (it == null) {
                if (interactive) interactiveWorker = null else backgroundWorker = null
            }
        }
    }

    private fun startWorkerLocked(interactive: Boolean) {
        val current = if (interactive) interactiveWorker else backgroundWorker
        if (current?.isActive == true) return
        val job = scope.launch {
            while (true) {
                val item = nextPending(interactive) ?: break
                // The key is released exactly once: early (so a re-submit triggered
                // by the published state is accepted), or here on cancellation.
                var keyReleased = false
                try {
                    val outcome = try {
                        engine.translateMetadata(item.request)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (error: Exception) {
                        MiruLog.e("translation", "metadata translation failed", error)
                        null
                    }
                    // Release `queued` BEFORE publishing Ready/Failed so a
                    // re-submit triggered by the state update is never dropped.
                    synchronized(queueLock) {
                        queued -= item.key
                        keyReleased = true
                    }
                    when (outcome) {
                        null -> {
                            MiruLog.event(
                                "translation",
                                "metadata-result",
                                "kind" to item.kind.name,
                                "ok" to false,
                            )
                            fail(item)
                        }
                        is Outcome.Ok -> {
                            MiruLog.event(
                                "translation",
                                "metadata-result",
                                "kind" to item.kind.name,
                                "ok" to true,
                                "books" to item.books.size,
                                "units" to outcome.value.translations.size,
                            )
                            apply(item, outcome.value)
                        }
                        is Outcome.Err -> {
                            MiruLog.event(
                                "translation",
                                "metadata-result",
                                "kind" to item.kind.name,
                                "ok" to false,
                            )
                            fail(item)
                        }
                    }
                } finally {
                    if (!keyReleased) {
                        synchronized(queueLock) {
                            queued -= item.key
                        }
                    }
                }
            }
        }
        if (interactive) interactiveWorker = job else backgroundWorker = job
    }

    private suspend fun apply(job: Pending, result: MetadataTranslationResult) {
        val translations = result.translations
        // Atomic state update: build the next map in place and publish it once,
        // so a batch of 50 titles cannot be interleaved with another state write.
        val applied = LinkedHashSet<String>()
        val toPersist = mutableListOf<Pair<Int, String>>()
        _state.update { current ->
            applied.clear()
            toPersist.clear()
            var next = current
            job.books.forEachIndexed { index, bookUrl ->
                val entry = next[bookUrl] ?: return@forEachIndexed
                if (entry.config != job.config) {
                    // Cross-config batch lost the paint race: still persist under
                    // its own language/provider key.
                    toPersist += index to bookUrl
                    return@forEachIndexed
                }
                // Only the request this entry is still waiting for may paint or
                // persist under this config (prevents stale same-config overwrite).
                if (entry.pendingKey != job.key) {
                    return@forEachIndexed
                }
                next = when (job.kind) {
                    MetadataKind.Titles -> {
                        val title = translations[index]?.takeIf { it.isNotBlank() }
                        next + (bookUrl to entry.copy(
                            status = MetadataTranslationStatus.Ready,
                            title = title ?: entry.title,
                            provider = result.provider,
                            pendingKey = null,
                        ))
                    }
                    MetadataKind.Details -> {
                        val title = translations[0]?.takeIf { it.isNotBlank() }
                        val description = translations[1]?.takeIf { it.isNotBlank() }
                        val statusSource = statusSourceOf(job.request)
                        val translatedStatus = translations[STATUS_ID]?.takeIf { it.isNotBlank() }
                        val genrePair = translatedGenresOf(job.request, translations)
                        val chapterTitles = chapterTitlesOf(translations)
                        next + (bookUrl to entry.copy(
                            status = MetadataTranslationStatus.Ready,
                            title = title ?: entry.title,
                            description = description ?: entry.description,
                            // A new source drops the previous translation even
                            // when the provider returned nothing usable.
                            translatedStatus = if (statusSource != null) {
                                translatedStatus
                            } else {
                                entry.translatedStatus
                            },
                            translatedStatusSource = statusSource ?: entry.translatedStatusSource,
                            genres = genrePair?.second ?: entry.genres,
                            translatedGenresSource = genrePair?.first
                                ?: entry.translatedGenresSource,
                            chapterTitles = chapterTitles.ifEmpty { entry.chapterTitles },
                            detailsLoaded = true,
                            provider = result.provider,
                            pendingKey = null,
                        ))
                    }
                    MetadataKind.Chapters -> {
                        val title = translations[0]?.takeIf { it.isNotBlank() }
                        val chapterTitles = chapterTitlesOf(translations)
                        next + (bookUrl to entry.copy(
                            status = MetadataTranslationStatus.Ready,
                            title = title ?: entry.title,
                            chapterTitles = chapterTitles.ifEmpty { entry.chapterTitles },
                            provider = result.provider,
                            pendingKey = null,
                        ))
                    }
                }
                applied += bookUrl
                toPersist += index to bookUrl
            }
            next
        }
        val dropped = job.books.size - toPersist.size
        if (dropped > 0) {
            MiruLog.d(
                "translation",
                "event=metadata-drop-stale kind=${job.kind.name} dropped=$dropped total=${job.books.size}",
            )
        }
        applied.forEach(::touch)
        persist(job, toPersist, translations)
        emitLogEnrichment(job, result, translations)
    }

    private fun emitLogEnrichment(
        job: Pending,
        result: MetadataTranslationResult,
        translations: Map<Int, String>,
    ) {
        val enricher = logEnricher ?: return
        val sessionId = result.logSessionId ?: job.logSessionId
        val chapterTitles = chapterTitlesOf(translations)
        val chapterTitleCount = chapterTitles.values.count { it.isNotBlank() }
        val genrePair = translatedGenresOf(job.request, translations)
        val chapterSamples = chapterTitles.entries
            .sortedBy { it.key }
            .map { it.value }
            .filter { it.isNotBlank() }
            .take(3)
        val enrichment = when (job.kind) {
            MetadataKind.Titles -> TranslationLogStore.MetadataLogEnrichment(
                sessionId = sessionId,
                translatedBookTitle = translations[0]
                    ?.takeIf { it.isNotBlank() && job.books.size == 1 },
                translatedBookTitles = if (job.books.size > 1) {
                    job.books.indices.mapNotNull { index ->
                        translations[index]?.takeIf { it.isNotBlank() }
                    }
                } else {
                    emptyList()
                },
            )
            MetadataKind.Details -> TranslationLogStore.MetadataLogEnrichment(
                sessionId = sessionId,
                translatedBookTitle = translations[0]?.takeIf { it.isNotBlank() },
                translatedStatus = translations[STATUS_ID]?.takeIf { it.isNotBlank() },
                translatedGenres = genrePair?.second.orEmpty(),
                translatedChapterSamples = chapterSamples,
                translatedChapterCount = chapterTitleCount.takeIf { it > 0 },
            )
            MetadataKind.Chapters -> TranslationLogStore.MetadataLogEnrichment(
                sessionId = sessionId,
                translatedBookTitle = translations[0]?.takeIf { it.isNotBlank() },
                translatedChapterSamples = chapterSamples,
                translatedChapterCount = chapterTitleCount.takeIf { it > 0 },
            )
        }
        try {
            enricher(enrichment)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            MiruLog.w(
                "translation",
                "event=metadata-log-enrich-failed error=${error::class.simpleName ?: "error"}",
            )
        }
    }

    /**
     * Writes only the fields this batch produced. Runs after the UI state
     * update and never cancels the batch on failure: persistence is a cache.
     */
    private suspend fun persist(
        job: Pending,
        targets: List<Pair<Int, String>>,
        translations: Map<Int, String>,
    ) {
        val store = store ?: return
        if (targets.isEmpty()) return
        val key = job.config.storeKey()
        // Null means this batch carried no genre units (non-details kinds).
        val genrePair = translatedGenresOf(job.request, translations)
        var saved = 0
        targets.forEach { (index, bookUrl) ->
            val patch = when (job.kind) {
                MetadataKind.Titles -> MetadataTranslationPatch(
                    title = translations[index]?.takeIf { it.isNotBlank() },
                )
                MetadataKind.Details -> MetadataTranslationPatch(
                    title = translations[0]?.takeIf { it.isNotBlank() },
                    description = translations[1]?.takeIf { it.isNotBlank() },
                    translatedStatus = statusSourceOf(job.request)?.let {
                        translations[STATUS_ID].orEmpty()
                    },
                    translatedStatusSource = statusSourceOf(job.request),
                    chapterTitles = chapterTitlesOf(translations),
                    translatedGenres = genrePair?.second,
                    translatedGenresSource = genrePair?.first,
                )
                MetadataKind.Chapters -> MetadataTranslationPatch(
                    title = translations[0]?.takeIf { it.isNotBlank() },
                    chapterTitles = chapterTitlesOf(translations),
                )
            }
            try {
                store.save(bookUrl, key, patch)
                saved++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                MiruLog.e("translation", "event=metadata-persist-failed", error)
            }
        }
        MiruLog.event(
            "translation",
            "metadata-persisted",
            "kind" to job.kind.name,
            "books" to targets.size,
            "saved" to saved,
        )
    }

    /** Loads a previously persisted book batch before asking the provider. */
    suspend fun hydrate(bookUrl: String, config: MetadataConfig) {
        val store = store ?: return
        val stored = try {
            store.load(bookUrl, config.storeKey())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            MiruLog.e("translation", "event=metadata-hydrate-failed", error)
            null
        }
        MiruLog.event(
            "translation",
            "metadata-cache",
            "hit" to (stored != null),
            "kind" to "book",
            "book" to MiruLog.idHash(bookUrl),
        )
        if (stored == null) return
        mergeStored(bookUrl, config, stored)
    }

    /** Batch variant used by the library title lane: one repository query. */
    suspend fun hydrateTitles(jobs: List<TitleTranslationJob>) {
        val store = store ?: return
        val missing = jobs
            .filter { it.title.isNotBlank() }
            .filterNot { hasTitle(it.bookKey, it.config) }
        if (missing.isEmpty()) return
        missing.groupBy { it.config }.forEach { (config, group) ->
            val stored = try {
                store.loadTitles(group.map { it.bookKey }, config.storeKey())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                MiruLog.e("translation", "event=metadata-title-hydrate-failed", error)
                emptyMap()
            }
            group.forEach { job ->
                stored[job.bookKey]?.let { mergeStored(job.bookKey, config, it) }
            }
            MiruLog.event(
                "translation",
                "metadata-cache",
                "hit" to stored.size,
                "kind" to "titles",
                "books" to group.size,
            )
        }
    }

    private fun mergeStored(
        bookUrl: String,
        config: MetadataConfig,
        stored: StoredMetadataTranslation,
    ) {
        if (stored.title == null && stored.description == null &&
            stored.translatedStatusSource == null && stored.chapterTitles.isEmpty() &&
            stored.translatedGenresSource.isEmpty()
        ) {
            return
        }
        _state.update { current ->
            val previous = current[bookUrl]?.takeIf { it.config == config }
            val merged = BookMetadataTranslation(
                config = config,
                status = previous?.status ?: MetadataTranslationStatus.Ready,
                title = previous?.title ?: stored.title,
                description = previous?.description ?: stored.description,
                translatedStatus = previous?.translatedStatus ?: stored.translatedStatus,
                translatedStatusSource = previous?.translatedStatusSource
                    ?: stored.translatedStatusSource,
                chapterTitles = previous?.chapterTitles.orEmpty() + stored.chapterTitles,
                // Only a batch that requested the synopsis can mark details
                // done; a stored description is the durable proof of it.
                detailsLoaded = previous?.detailsLoaded == true || stored.description != null,
                genres = previous?.genres?.takeIf { it.isNotEmpty() } ?: stored.translatedGenres,
                translatedGenresSource = previous?.translatedGenresSource
                    ?.takeIf { it.isNotEmpty() } ?: stored.translatedGenresSource,
                provider = previous?.provider,
                pendingKey = previous?.pendingKey,
            )
            current + (bookUrl to merged)
        }
        touch(bookUrl)
    }

    private fun chapterTitlesOf(translations: Map<Int, String>): Map<Int, String> =
        translations.entries
            .mapNotNull { (id, text) ->
                if (id >= FIRST_CHAPTER_ID) id - FIRST_CHAPTER_ID to text else null
            }
            .toMap()

    /** The status unit's source text, null when the book has no status. */
    private fun statusSourceOf(request: MetadataRequest): String? =
        request.units.firstOrNull { it.id == STATUS_ID.toString() }?.text

    /** The genre units' source texts, in the order they were added. */
    private fun sourceGenresOf(request: MetadataRequest): List<String> =
        request.units
            .filter { (it.id.toIntOrNull() ?: 0) <= GENRE_ID_BASE }
            .map { it.text }

    /**
     * Source genres paired with their translated names. A blank provider answer
     * keeps the source name so a chip never disappears; null means the request
     * had no genre units.
     */
    private fun translatedGenresOf(
        request: MetadataRequest,
        translations: Map<Int, String>,
    ): Pair<List<String>, List<String>>? {
        val source = sourceGenresOf(request)
        if (source.isEmpty()) return null
        val translated = source.mapIndexed { index, original ->
            translations[GENRE_ID_BASE - index]?.takeIf { it.isNotBlank() } ?: original
        }
        return source to translated
    }

    private fun fail(job: Pending) {
        _state.update { current ->
            var next = current
            job.books.forEach { bookUrl ->
                val entry = next[bookUrl] ?: return@forEach
                if (entry.config != job.config || entry.pendingKey != job.key) return@forEach
                next = next + (bookUrl to entry.copy(
                    status = MetadataTranslationStatus.Failed,
                    pendingKey = null,
                ))
            }
            next
        }
    }

    private fun touch(bookUrl: String) {
        val evicted = mutableListOf<String>()
        synchronized(queueLock) {
            order.remove(bookUrl)
            order.add(bookUrl)
            while (order.size > CACHE_LIMIT) {
                val oldest = order.first()
                if (_state.value[oldest]?.status == MetadataTranslationStatus.Loading) break
                order.remove(oldest)
                evicted += oldest
            }
        }
        if (evicted.isNotEmpty()) {
            _state.update { current -> current - evicted.toSet() }
        }
    }

    private fun unitsSignature(units: List<TranslationUnit>): String {
        var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
        val prime = 1099511628211L
        fun mix(value: String) {
            for (ch in value) {
                hash = (hash xor ch.code.toLong()) * prime
            }
        }
        for (unit in units) {
            mix(unit.id)
            hash = (hash xor 0L) * prime
            mix(unit.text)
            hash = (hash xor 1L) * prime
        }
        return hash.toULong().toString(16).padStart(16, '0')
    }

    private enum class MetadataKind { Titles, Details, Chapters }

    private data class Pending(
        val key: String,
        val books: List<String>,
        val config: MetadataConfig,
        val request: MetadataRequest,
        val kind: MetadataKind,
        val logSessionId: String = nextMetadataLogSessionId(),
    )

    private companion object {
        private val logSessionCounter = java.util.concurrent.atomic.AtomicLong(0L)

        fun nextMetadataLogSessionId(): String =
            "metadata-${System.currentTimeMillis()}-${logSessionCounter.incrementAndGet()}"

        private const val FIRST_CHAPTER_ID = 2
        // Negative so it never collides with title (0), synopsis (1) or
        // chapter indexes; chapterTitlesOf already ignores ids below 2.
        const val STATUS_ID = -1
        // Genre units use -2, -3, ... in list order.
        const val GENRE_ID_BASE = -2
        // Must cover the largest title lane: the History screen hydrates up to
        // 500 rows, and a lane larger than this cache is trimmed mid-hydrate so
        // submitTitles re-requests titles that are already persisted. Bounded
        // memory: only hydrated/requested rows ever enter, never the library.
        // This is a memory bound only: the store fallback in submitTitles is
        // what guarantees no redundant provider call past an eviction.
        const val CACHE_LIMIT = 512
    }
}
