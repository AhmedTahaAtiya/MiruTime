package dev.mirutime.app.features.reader.data

import android.content.Context
import android.net.Uri
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.settings.ui.TranslationProviderOption
import dev.mirutime.app.features.translation.data.ChapterTranslationPlanner
import dev.mirutime.app.features.translation.data.MetadataTranslationController
import dev.mirutime.app.features.translation.data.ReaderChaptersJob
import dev.mirutime.app.features.translation.data.TranslationController
import dev.mirutime.app.features.translation.data.activeTranslationMode
import dev.mirutime.app.features.translation.data.cacheKey
import dev.mirutime.app.features.translation.data.metadataConfigFor
import dev.mirutime.app.features.translation.data.translationConfigKey
import dev.mirutime.app.features.translation.data.translationPresentationFor
import dev.mirutime.core.log.MiruLog
import dev.mirutime.core.text.RegexRule
import dev.mirutime.core.text.RegexRuleTarget
import dev.mirutime.core.text.applyRulesFor
import dev.mirutime.feature.reader.api.ReaderAssetPort
import dev.mirutime.feature.reader.api.ReaderBookMetadata
import dev.mirutime.feature.reader.api.ReaderChapterTranslation
import dev.mirutime.feature.reader.api.ReaderSettingsPort
import dev.mirutime.feature.reader.api.ReaderTextRules
import dev.mirutime.feature.reader.api.ReaderTranslationFailure
import dev.mirutime.feature.reader.api.ReaderTranslationMode
import dev.mirutime.feature.reader.api.ReaderTranslationStatus
import dev.mirutime.feature.reader.api.ReaderTranslationPort
import dev.mirutime.app.features.reader.document.ReaderDocument
import dev.mirutime.core.reader.sameBookKey
import dev.mirutime.core.text.applyRulesForWithSteps
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.data.library.bookKeyUrl
import dev.mirutime.feature.reader.api.ReaderGlossaryBlock
import dev.mirutime.feature.reader.api.ReaderGlossaryPort
import dev.mirutime.glossary.EffectiveGlossarySnapshot
import dev.mirutime.glossary.GlossaryTextResolver
import dev.mirutime.glossary.ShowOriginalMode
import dev.mirutime.glossary.TextEditSegment
import dev.mirutime.glossary.TranslatedTermSpan
import dev.mirutime.glossary.normalizeLanguageTag
import dev.mirutime.translator.LanguageCode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** App settings are the single source of effective reader text rules. */
class AppReaderTextRules : ReaderTextRules {
    override fun effectiveRules(bookUrl: String?): List<RegexRule> =
        AppSettings.effectiveRules(bookUrl)

    override val revision: StateFlow<Long> = AppSettings.regexRulesRevision
    override val originalRevision: StateFlow<Long> = AppSettings.regexRulesOriginalRevision
}

/** Parallel display settings, read straight from the Compose snapshot state. */
class AppReaderSettingsPort : ReaderSettingsPort {
    override val parallelEnabled: Boolean get() = AppSettings.parallelEnabled
    override val parallelOrder: String get() = AppSettings.parallelOrder
}

/** Adapter over the app-owned asset store. */
class AppReaderAssetPort(context: Context) : ReaderAssetPort {
    private val store = ReaderAssetStore(context)

    override suspend fun importBackground(uri: Uri, previousPath: String?): ReaderAssetPort.StoredAsset? =
        store.importBackground(uri, previousPath)?.toPort()

    override suspend fun importFont(uri: Uri, previousPath: String?): ReaderAssetPort.StoredAsset? =
        store.importFont(uri, previousPath)?.toPort()

    override suspend fun prepareFontImport(
        uri: Uri,
        previousPath: String?,
    ): ReaderAssetPort.FontImportResult = when (val result = store.prepareFontImport(uri, previousPath)) {
        is ReaderAssetStore.FontImportResult.Imported ->
            ReaderAssetPort.FontImportResult.Imported(result.asset.toPort())
        is ReaderAssetStore.FontImportResult.Choice ->
            ReaderAssetPort.FontImportResult.Choice(
                result.candidates.map { candidate ->
                    ReaderAssetPort.FontCandidate(
                        key = candidate.key,
                        displayName = candidate.displayName,
                        fileName = candidate.fileName,
                        relativeDirectory = candidate.relativeDirectory,
                    )
                },
            )
        ReaderAssetStore.FontImportResult.Failed -> ReaderAssetPort.FontImportResult.Failed
    }

    override suspend fun importFontFromArchive(
        uri: Uri,
        candidateKey: String,
        previousPath: String?,
    ): ReaderAssetPort.StoredAsset? =
        store.importFontFromArchive(uri, candidateKey, previousPath)?.toPort()

    override fun deleteBackground(path: String?) = store.deleteBackground(path)

    override fun deleteFont(path: String?) = store.deleteFont(path)

    private fun ReaderAssetStore.StoredAsset.toPort() =
        ReaderAssetPort.StoredAsset(path, displayName)
}

/** A synthetic document already carries translated text; never translate it again. */
internal fun isTranslatable(document: ReaderDocument): Boolean = !document.translationOnly

internal sealed class EditTermSheetRequest {
    abstract val bookUrl: String

    data class FromTap(
        override val bookUrl: String,
        val chapterUrl: String,
        val termUid: String,
        val surfaceText: String,
    ) : EditTermSheetRequest()

    data class FromSelection(
        override val bookUrl: String,
        val selectedText: String,
        val isTranslated: Boolean,
        val originalBlockText: String? = null,
    ) : EditTermSheetRequest()
}

internal suspend fun resolveUniqueBookId(
    library: LibraryRepository?,
    bookUrl: String,
): Long? {
    if (library == null || bookUrl.isBlank()) return null
    library.bookIdByUrlUnique(bookUrl)?.let { return it }
    val keyUrl = bookKeyUrl(bookUrl)
    return if (keyUrl != bookUrl) library.bookIdByUrlUnique(keyUrl) else null
}


/**
 * The store persists the mode as a name; an unknown value means OFF, never a
 * crash on a downgraded or hand-edited row.
 */
internal suspend fun bookShowOriginalMode(
    glossaryRepository: GlossaryRepository,
    bookId: Long,
): ShowOriginalMode {
    val raw = glossaryRepository.bookSettings(bookId)?.showOriginalMode ?: return ShowOriginalMode.OFF
    return ShowOriginalMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        ?: ShowOriginalMode.OFF
}

/**
 * Bridges Glossary glossary UI interactions (term tap, selection add,
 * show-original toggle) and revision updates into `:feature-reader` while
 * hosting `EditTermSheet` in `:app`.
 */
internal class AppReaderGlossaryPort(
    private val glossaryRepository: GlossaryRepository,
    private val libraryRepository: LibraryRepository?,
    private val scope: CoroutineScope,
    private val isGlossaryEnabled: () -> Boolean = { AppSettings.glossaryEnabled },
    glossaryRevision: StateFlow<Long> = AppSettings.glossaryRevision,
    private val onOpenGlossary: ((String) -> Unit)? = null,
) : ReaderGlossaryPort {
    private val _activeSheet = MutableStateFlow<EditTermSheetRequest?>(null)
    val activeSheet: StateFlow<EditTermSheetRequest?> = _activeSheet.asStateFlow()

    private val bookIdCache = ConcurrentHashMap<String, Long>()
    private val monotonicCounter = AtomicLong(0L)

    @Volatile
    internal var onOpenGlossaryHandler: ((String) -> Unit)? = onOpenGlossary

    override val enabled: Boolean
        get() = isGlossaryEnabled()

    override val revisionFlow: StateFlow<Long> =
        combine(
            // The global counter changes on every glossary write, including a
            // GLOBAL glossary edit that has no per-book row to bump.
            glossaryRepository.revisionFlow,
            glossaryRevision,
        ) { _, _ ->
            monotonicCounter.incrementAndGet()
        }
            .stateIn(scope, SharingStarted.Eagerly, 0L)

    override val canOpenGlossaryScreen: Boolean
        get() = onOpenGlossaryHandler != null

    override fun onOpenGlossaryScreen(bookUrl: String) {
        onOpenGlossaryHandler?.invoke(bookUrl)
    }

    override fun onTermTap(
        bookUrl: String,
        chapterUrl: String,
        termUid: String,
        surfaceText: String,
    ) {
        if (!enabled) return
        MiruLog.event("glossary", "sheet-open", "source" to "tap")
        _activeSheet.value = EditTermSheetRequest.FromTap(
            bookUrl = bookUrl,
            chapterUrl = chapterUrl,
            termUid = termUid,
            surfaceText = surfaceText,
        )
    }

    override fun onAddSelectionToGlossary(
        bookUrl: String,
        originalBlockText: String?,
        isTranslated: Boolean,
        selectedText: String,
    ) {
        if (!enabled) return
        MiruLog.event("glossary", "sheet-open", "source" to "selection", "translated" to isTranslated)
        _activeSheet.value = EditTermSheetRequest.FromSelection(
            bookUrl = bookUrl,
            selectedText = selectedText,
            isTranslated = isTranslated,
            originalBlockText = originalBlockText,
        )
    }

    fun dismissSheet() {
        _activeSheet.value = null
    }

    private suspend fun resolveCachedBookId(bookUrl: String): Long? {
        bookIdCache[bookUrl]?.let { return it }
        return resolveUniqueBookId(libraryRepository, bookUrl)?.also { id ->
            bookIdCache[bookUrl] = id
        }
    }
}

/**
 * Bridges the app translation controllers into the reader port. Config
 * resolution stays in app: the reader only asks for an active mode or ensures
 * a chapter, and never sees AppSettings or TranslationRequest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class AppReaderTranslationPort(
    private val controller: TranslationController,
    private val metadataController: MetadataTranslationController,
    private val retranslator: ChapterRetranslator,
    private val scope: CoroutineScope,
    private val context: Context,
    private val libraryRepository: LibraryRepository? = null,
    private val glossaryRepository: GlossaryRepository? = null,
    private val glossaryPort: AppReaderGlossaryPort? = null,
    private val isGlossaryEnabled: () -> Boolean = { AppSettings.glossaryEnabled },
    glossaryRevision: StateFlow<Long> = AppSettings.glossaryRevision,
    rulesRevision: StateFlow<Long> = AppSettings.regexRulesRevision,
) : ReaderTranslationPort {
    private val bookIdCache = ConcurrentHashMap<String, Long>()

    /**
     * Last resolution per chapter. Keyed by chapter URL and validated against the
     * exact `ChapterTranslation` instance plus the glossary state that produced
     * it, so an unchanged chapter is never resolved twice.
     */
    private val resolvedCache = HashMap<String, ResolvedChapterCacheEntry>()

    private class ResolvedChapterCacheEntry(
        val translation: dev.mirutime.app.features.translation.data.ChapterTranslation,
        val bookId: Long,
        val targetLang: String,
        val revision: Long,
        val rulesRevision: Long,
        val showMode: ShowOriginalMode,
        val resolved: CleanedChapterRender,
    )

    override val state: StateFlow<Map<String, ReaderChapterTranslation>> =
        // Rule edits, glossary revisions, and flag toggles must reach the open
        // reader immediately without waiting for the next translation job.
        combine(
            controller.state,
            rulesRevision,
            glossaryPort?.revisionFlow ?: glossaryRepository?.revisionFlow ?: glossaryRevision,
            glossaryRevision,
        ) { entries, _, _, _ ->
            entries
        }
            .mapLatest { entries ->
                val glossaryOn = isGlossaryEnabled() && glossaryRepository != null
                val glossaryRevs = if (glossaryOn) glossaryRepository.revisions.value else emptyMap()
                val enabledCache = HashMap<Long, Boolean>()
                val snapshotCache = HashMap<Pair<Long, String>, Pair<EffectiveGlossarySnapshot, ShowOriginalMode>>()
                val rulesRevisionValue = rulesRevision.value
                entries.mapValues { (chapterUrl, value) ->
                    val status = when (value.status) {
                        dev.mirutime.app.features.translation.data.ChapterTranslationStatus.Loading ->
                            ReaderTranslationStatus.Loading
                        dev.mirutime.app.features.translation.data.ChapterTranslationStatus.Ready ->
                            ReaderTranslationStatus.Ready
                        dev.mirutime.app.features.translation.data.ChapterTranslationStatus.Failed ->
                            ReaderTranslationStatus.Failed
                    }
                    val failure = when (value.failure) {
                        dev.mirutime.app.features.translation.data.ChapterTranslationFailure.LocalNetworkRequired ->
                            ReaderTranslationFailure.LocalNetworkRequired
                        dev.mirutime.app.features.translation.data.ChapterTranslationFailure.CleartextNotAllowed ->
                            ReaderTranslationFailure.CleartextNotAllowed
                        null -> null
                    }
                    if (glossaryOn && value.translations.isNotEmpty() && value.bookUrl.isNotBlank()) {
                        val bookId = bookIdCache[value.bookUrl]
                            ?: resolveUniqueBookId(libraryRepository, value.bookUrl)?.also {
                                bookIdCache[value.bookUrl] = it
                            }
                        if (bookId != null && enabledCache.getOrPut(bookId) { glossaryRepository.isGlossaryEnabledForBook(bookId) }) {
                            val rawTarget = glossaryTargetLanguage(
                                bookUrl = value.bookUrl,
                                activeTarget = activeTranslationMode(value.bookUrl)?.target,
                            )
                            val targetCode = normalizeLanguageTag(
                                runCatching { LanguageCode.parse(rawTarget).value }.getOrDefault(rawTarget),
                            )
                            val (snapshot, showMode) = snapshotCache.getOrPut(bookId to targetCode) {
                                val built = glossaryRepository.buildEffectiveSnapshot(bookId, targetCode)
                                val mode = bookShowOriginalMode(glossaryRepository, bookId)
                                built to mode
                            }
                            // Resolution is milliseconds per chapter, and every
                            // translation-state emit walks all open chapters: cache
                            // it until the chapter's text, glossary revision,
                            // language or ShowOriginal mode changes.
                            val cached = resolvedCache[chapterUrl]
                            val resolved = cached
                                ?.takeIf {
                                    it.translation === value &&
                                        it.bookId == bookId &&
                                        it.targetLang == targetCode &&
                                        it.revision == snapshot.revision &&
                                        it.rulesRevision == rulesRevisionValue &&
                                        it.showMode == showMode
                                }
                                ?.resolved
                                ?: resolveAndCleanChapterBlocks(
                                    bookUrl = value.bookUrl,
                                    translations = value.translations,
                                    termSpans = value.termSpans,
                                    snapshot = snapshot,
                                    showOriginalMode = showMode,
                                    targetLang = targetCode,
                                ).also { computed ->
                                    resolvedCache[chapterUrl] = ResolvedChapterCacheEntry(
                                        translation = value,
                                        bookId = bookId,
                                        targetLang = targetCode,
                                        revision = snapshot.revision,
                                        rulesRevision = rulesRevisionValue,
                                        showMode = showMode,
                                        resolved = computed,
                                    )
                                }
                            return@mapValues ReaderChapterTranslation(
                                status = status,
                                translations = resolved.plainTranslations,
                                configKey = value.configKey,
                                bookUrl = value.bookUrl,
                                failure = failure,
                                renderedBlocks = resolved.renderedBlocks,
                                glossaryRevision = glossaryRevs[bookId] ?: 0L,
                            )
                        }
                    }
                    ReaderChapterTranslation(
                        status = status,
                        translations = cleanTranslatedBlocks(value.bookUrl, value.translations),
                        configKey = value.configKey,
                        bookUrl = value.bookUrl,
                        failure = failure,
                        renderedBlocks = emptyMap(),
                        glossaryRevision = 0L,
                    )
                }
            }
            .flowOn(Dispatchers.Default)
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    override val metadata: StateFlow<Map<String, ReaderBookMetadata>> =
        metadataController.state
            .map { entries ->
                entries.mapValues { (_, value) ->
                    ReaderBookMetadata(
                        configKey = value.config.cacheKey(),
                        title = value.title,
                        chapterTitles = value.chapterTitles,
                    )
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    override fun activeMode(bookUrl: String): ReaderTranslationMode? =
        activeTranslationMode(bookUrl)?.let {
            ReaderTranslationMode(
                source = it.source,
                target = it.target,
                provider = it.provider,
                full = it.full,
                chapterTitles = translationPresentationFor(bookUrl).chapterTitles,
            )
        }

    override fun providerLabel(provider: String): String =
        context.getString(TranslationProviderOption.from(provider).label)

    override fun ensureChapter(
        bookUrl: String,
        chapterIndex: Int,
        document: ReaderDocument,
    ) {
        // A silent gate makes a missing translation look like a broken engine:
        // every skip names its reason in the log.
        var submit: (() -> Unit)? = null
        var reason: String? = null
        if (!isTranslatable(document)) {
            reason = "not-translatable"
        } else if (!sameBookKey(document.bookUrl, bookUrl)) {
            reason = "book-mismatch"
        } else {
            val mode = activeTranslationMode(bookUrl)
            val config = mode?.let { ChapterTranslationPlanner.config(bookUrl, it) }
            val request = config?.let { ChapterTranslationPlanner.request(document, it) }
            reason = when {
                mode == null -> "no-mode"
                config == null -> "no-config"
                request == null -> "no-request"
                else -> null
            }
            if (request != null) submit = { controller.submit(request) }
        }
        submit?.invoke()
        MiruLog.event(
            "translation",
            "target",
            "chapter" to chapterIndex,
            "result" to if (submit == null) "skipped" else "submitted",
            *reason?.let { arrayOf<Pair<String, Any>>("reason" to it) }.orEmpty(),
        )
    }

    override suspend fun retranslateChapter(bookUrl: String, chapterIndex: Int): Boolean =
        retranslator.retranslate(bookUrl, chapterIndex)

    override fun chapterConfigKey(bookUrl: String, document: ReaderDocument): String? {
        if (!isTranslatable(document) || !sameBookKey(document.bookUrl, bookUrl)) return null
        val mode = activeTranslationMode(bookUrl) ?: return null
        val config = ChapterTranslationPlanner.config(bookUrl, mode) ?: return null
        val request = ChapterTranslationPlanner.request(document, config) ?: return null
        return translationConfigKey(request)
    }

    override fun promptKey(bookUrl: String): String {
        val mode = activeTranslationMode(bookUrl) ?: return ""
        val config = ChapterTranslationPlanner.config(bookUrl, mode) ?: return ""
        return ChapterTranslationPlanner.promptHash(config.prompt)
    }

    override suspend fun preloadChapter(bookUrl: String, document: ReaderDocument) {
        if (!isTranslatable(document) || !sameBookKey(document.bookUrl, bookUrl)) return
        val mode = activeTranslationMode(bookUrl) ?: return
        val config = ChapterTranslationPlanner.config(bookUrl, mode) ?: return
        ChapterTranslationPlanner.request(document, config)?.let { controller.preload(it) }
    }

    override fun forget(chapterUrls: Collection<String>) = controller.forget(chapterUrls)

    override fun metadataConfigKey(bookUrl: String): String? =
        metadataConfigFor(bookUrl)?.cacheKey()

    override suspend fun hydrateMetadata(bookUrl: String) {
        val config = metadataConfigFor(bookUrl) ?: return
        metadataController.hydrate(bookUrl, config)
    }

    override fun submitChapterTitles(
        bookUrl: String,
        title: String,
        chapters: List<Pair<Int, String>>,
    ) {
        val config = metadataConfigFor(bookUrl) ?: return
        metadataController.submitChapters(
            ReaderChaptersJob(
                bookUrl = bookUrl,
                title = title,
                chapters = chapters,
                config = config,
                includeChapterTitles = translationPresentationFor(bookUrl).chapterTitles,
            ),
        )
    }
}

internal data class CleanedChapterRender(
    val plainTranslations: Map<Int, String>,
    val renderedBlocks: Map<Int, ReaderGlossaryBlock>,
)

/**
 * Resolves glossary terminology + `ShowOriginalMode` notes for a chapter and
 * applies translation-stage regex cleanup while remapping clickable spans and
 * TTS offsets after any length-changing regex edits.
 */
internal fun resolveAndCleanChapterBlocks(
    bookUrl: String,
    translations: Map<Int, String>,
    termSpans: Map<Int, List<TranslatedTermSpan>>,
    snapshot: EffectiveGlossarySnapshot?,
    showOriginalMode: ShowOriginalMode,
    targetLang: String,
    rules: List<RegexRule> = AppSettings.effectiveRules(bookUrl.takeIf { it.isNotBlank() }),
): CleanedChapterRender {
    if (translations.isEmpty()) {
        return CleanedChapterRender(translations, emptyMap())
    }
    if (snapshot == null || snapshot.entries.isEmpty()) {
        val plain = if (rules.isEmpty()) {
            translations
        } else {
            translations.mapValues { (_, text) ->
                applyRulesFor(rules, text, RegexRuleTarget.Translation)
            }
        }
        return CleanedChapterRender(plainTranslations = plain, renderedBlocks = emptyMap())
    }
    // Stored spans are only an in-memory hint from this session; the resolver
    // also matches translations in the text, so a chapter read from Room
    // renders underlines without persisted spans.
    val inputs = LinkedHashMap<Int, Pair<String, List<TranslatedTermSpan>>>(translations.size)
    for ((idx, text) in translations) {
        inputs[idx] = text to termSpans[idx].orEmpty()
    }
    val resolved = GlossaryTextResolver.resolveChapter(
        blocks = inputs,
        snapshot = snapshot,
        showOriginalMode = showOriginalMode,
        targetLang = targetLang,
    )
    val plainOut = LinkedHashMap<Int, String>(resolved.size)
    val renderedOut = LinkedHashMap<Int, ReaderGlossaryBlock>(resolved.size)
    for ((idx, block) in resolved) {
        if (rules.isEmpty()) {
            plainOut[idx] = block.plainText
            renderedOut[idx] = ReaderGlossaryBlock(
                plainText = block.plainText,
                renderedText = block.renderedText,
                clickableSpans = block.clickableSpans,
                offsetMap = block.offsetMap,
            )
        } else {
            val plainSteps = applyRulesForWithSteps(rules, block.plainText, RegexRuleTarget.Translation)
            val renderedSteps = applyRulesForWithSteps(rules, block.renderedText, RegexRuleTarget.Translation)
            val finalPlain = plainSteps.lastOrNull()?.text ?: block.plainText
            val finalRendered = renderedSteps.lastOrNull()?.text ?: block.renderedText
            val plainStepPairs = plainSteps.map { step ->
                step.edits.map { TextEditSegment(it.start, it.end, it.replacementLength) } to step.text.length
            }
            val renderedStepPairs = renderedSteps.map { step ->
                step.edits.map { TextEditSegment(it.start, it.end, it.replacementLength) } to step.text.length
            }
            val remappedSpans = if (block.clickableSpans.isEmpty()) {
                emptyList()
            } else {
                GlossaryTextResolver.remapSpansAfterSteps(block.clickableSpans, renderedStepPairs)
            }
            val remappedMap = GlossaryTextResolver.remapOffsetMapAfterEdits(
                base = block.offsetMap,
                plainSteps = plainStepPairs,
                renderedSteps = renderedStepPairs,
                newPlainLength = finalPlain.length,
                newRenderedLength = finalRendered.length,
            )
            plainOut[idx] = finalPlain
            renderedOut[idx] = ReaderGlossaryBlock(
                plainText = finalPlain,
                renderedText = finalRendered,
                clickableSpans = remappedSpans,
                offsetMap = remappedMap,
            )
        }
    }
    return CleanedChapterRender(
        plainTranslations = plainOut,
        renderedBlocks = renderedOut,
    )
}

/**
 * Translation-stage cleanup: only rules that target translations (or both).
 * An unknown book falls back to the global rules only.
 */
internal fun cleanTranslatedBlocks(
    bookUrl: String,
    translations: Map<Int, String>,
): Map<Int, String> {
    if (translations.isEmpty()) return translations
    val rules = AppSettings.effectiveRules(bookUrl.takeIf { it.isNotBlank() })
    if (rules.isEmpty()) return translations
    return translations.mapValues { (_, text) ->
        applyRulesFor(rules, text, RegexRuleTarget.Translation)
    }
}
