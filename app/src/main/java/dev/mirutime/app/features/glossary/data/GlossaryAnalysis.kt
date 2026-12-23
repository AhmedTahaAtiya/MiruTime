package dev.mirutime.app.features.glossary.data

import dev.mirutime.app.features.translation.data.ChapterBulkTranslator
import dev.mirutime.app.features.translation.data.ChapterTranslation
import dev.mirutime.app.features.translation.data.ChapterTranslationStatus
import dev.mirutime.app.features.translation.data.TranslationController
import dev.mirutime.app.features.translation.data.activeTranslationMode
import dev.mirutime.app.features.translation.data.defaultModelNameForProvider
import dev.mirutime.core.log.MiruLog
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.glossary.EffectiveGlossarySnapshot
import dev.mirutime.glossary.GlossaryTextResolver
import dev.mirutime.glossary.ShowOriginalMode
import dev.mirutime.glossary.normalizeLanguageTag
import dev.mirutime.translator.ProviderId
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** What a selection would cover; computed before any request is sent. */
/**
 * What a selection holds. [chapters] is the size of the whole selection (what
 * the run will translate), [characters] counts only text that is already local,
 * and [missingBody] counts selected chapters still to download — the run fetches
 * them from the source first, so they are work, not a blocked part.
 */
data class AnalysisPreview(
    val chapters: Int,
    val characters: Int,
    val missingBody: Int,
)

/** What one Analyze-book run queued and what it changed. */
data class AnalysisResult(
    val queued: Int,
    val alreadyCurrent: Int,
    val skipped: Int,
    val failed: Int,
    val newTerms: Int,
    val updatedTerms: Int,
    val replaced: Int,
)

/** Glossary learning over the chapters a run settled. */
internal data class AnalysisTotals(
    val newTerms: Int,
    val updatedTerms: Int,
    val replaced: Int,
)

/**
 * Sums what the settled chapters learned, and how many term occurrences the
 * text shown after this run carries; failed chapters are excluded. A cached
 * chapter keeps its text's occurrences but contributes no extraction stats or
 * learned terms (they belong to the run that wrote the row).
 */
internal fun analysisTotals(
    chapters: Collection<ChapterTranslation>,
    snapshot: EffectiveGlossarySnapshot?,
    targetLang: String,
): AnalysisTotals {
    var newTerms = 0
    var updatedTerms = 0
    for (chapter in chapters) {
        chapter.extraction?.let {
            newTerms += it.newTerms
            updatedTerms += it.updatedTerms
        }
    }
    return AnalysisTotals(
        newTerms = newTerms,
        updatedTerms = updatedTerms,
        replaced = resolvedTermOccurrences(chapters, snapshot, targetLang),
    )
}

/**
 * Counts the term occurrences the reader/TTS resolver finds in ready chapter
 * translations. Soft-glossary translations carry no persisted spans, so the
 * resolver re-matches the translated text against the snapshot.
 */
internal fun resolvedTermOccurrences(
    chapters: Collection<ChapterTranslation>,
    snapshot: EffectiveGlossarySnapshot?,
    targetLang: String,
): Int {
    if (snapshot == null || snapshot.entries.isEmpty() || targetLang.isBlank()) return 0
    var replaced = 0
    for (chapter in chapters) {
        if (chapter.status != ChapterTranslationStatus.Ready) continue
        if (chapter.translations.isEmpty()) continue
        val blocks = chapter.translations.mapValues { (index, text) ->
            text to chapter.termSpans[index].orEmpty()
        }
        val resolved = GlossaryTextResolver.resolveChapter(
            blocks = blocks,
            snapshot = snapshot,
            showOriginalMode = ShowOriginalMode.OFF,
            targetLang = targetLang,
        )
        replaced += resolved.values.sumOf { block ->
            block.clickableSpans.count { !it.isOriginalSuffix }
        }
    }
    return replaced
}

/**
 * Analyze book: re-runs the existing chapter translation for a selection so the
 * glossary learns from it. It has no prompts, endpoints or writes of its own —
 * terms are recorded by the translation pipeline, exactly as in the reader.
 */
class GlossaryAnalysis(
    private val library: LibraryRepository,
    private val glossary: GlossaryRepository,
    private val bulk: ChapterBulkTranslator,
    private val controller: TranslationController,
    private val filesDir: String,
) {
    /** Sizes the selection up; reads body files, sends nothing. */
    suspend fun preview(bookId: Long, range: IntRange?): AnalysisPreview =
        withContext(Dispatchers.IO) {
            val chapters = library.chapters(bookId)
            val selected = analysisChapterIndexes(chapters.map { it.idx }, range).toHashSet()
            var selectedChapters = 0
            var characters = 0
            var missing = 0
            for (chapter in chapters) {
                if (chapter.idx !in selected) continue
                selectedChapters++
                currentCoroutineContext().ensureActive()
                // Only local text is sized; a chapter without a body is
                // downloaded by [run], so it is not excluded from the selection.
                val file = library.chapterBody(chapter.chapterId)?.path?.let(::resolve)
                if (file == null) {
                    missing++
                    continue
                }
                val text = try {
                    file.readText()
                } catch (error: Exception) {
                    MiruLog.w(
                        "glossary",
                        "event=glossary-analysis-preview-failed bookId=$bookId " +
                            "chapterId=${chapter.chapterId} error=${error::class.simpleName}",
                    )
                    null
                }
                if (text == null) {
                    missing++
                    continue
                }
                characters += text.length
            }
            // The selection, not only the chapters that already have text: the
            // download note then adds up with this number instead of hiding it.
            AnalysisPreview(
                chapters = selectedChapters,
                characters = characters,
                missingBody = missing,
            )
        }

    /**
     * Enqueues the selection and waits until every queued chapter is Ready or
     * Failed; the caller's cancellation stops the wait (pair it with [cancel]).
     */
    suspend fun run(
        bookId: Long,
        bookUrl: String,
        indexes: List<Int>,
        onProgress: (done: Int, total: Int) -> Unit,
    ): AnalysisResult {
        MiruLog.event(
            "glossary",
            "glossary-analysis-start",
            "bookId" to bookId,
            "chapters" to indexes.size,
        )
        val urls = withContext(Dispatchers.IO) {
            val selected = indexes.toHashSet()
            library.chapters(bookId).filter { it.idx in selected }.map { it.url }.distinct()
        }
        val force = withContext(Dispatchers.IO) { forcedChapterIndexes(bookId, bookUrl, indexes) }
        val queued = bulk.translate(bookUrl, indexes, force = force)
        // Unloaded chapters have no result field of their own; they report as
        // skipped, which is what happened to them.
        val skipped = queued.skipped + queued.unloaded.size
        MiruLog.event(
            "glossary",
            "glossary-analysis-queued",
            "bookId" to bookId,
            "configured" to queued.configured,
            "queued" to queued.enqueued,
            "alreadyCurrent" to queued.alreadyCurrent,
            "skipped" to skipped,
        )
        // submit() publishes Loading synchronously, so a selected url without a
        // state entry was skipped or could not be loaded and will never settle.
        val watched = urls.filter { controller.state.value.containsKey(it) }
        val total = watched.size
        val settled = HashSet<String>()
        var failed = 0
        val finalState = try {
            controller.state.first { state ->
                var allSettled = true
                for (url in watched) {
                    if (url in settled) continue
                    val status = state[url]?.status ?: continue
                    if (status == ChapterTranslationStatus.Loading) {
                        allSettled = false
                        continue
                    }
                    settled += url
                    if (status == ChapterTranslationStatus.Failed) {
                        failed++
                        MiruLog.event(
                            "glossary",
                            "glossary-analysis-failed",
                            "bookId" to bookId,
                            "failed" to failed,
                        )
                    }
                    MiruLog.event(
                        "glossary",
                        "glossary-analysis-progress",
                        "bookId" to bookId,
                        "done" to settled.size,
                        "total" to total,
                    )
                    onProgress(settled.size, total)
                }
                allSettled && settled.size == total
            }
        } catch (cancelled: CancellationException) {
            MiruLog.event(
                "glossary",
                "glossary-analysis-cancel",
                "bookId" to bookId,
                "done" to settled.size,
                "total" to total,
            )
            throw cancelled
        }
        val settledChapters = settled.mapNotNull { finalState[it] }
        val targetLang = activeTranslationMode(bookUrl)?.target
            ?.let(::normalizeLanguageTag)
            ?.takeIf { it.isNotEmpty() }
        val snapshot = if (settledChapters.isEmpty() || targetLang == null) {
            null
        } else {
            glossary.buildEffectiveSnapshot(bookId, targetLang)
        }
        val totals = analysisTotals(settledChapters, snapshot, targetLang.orEmpty())
        MiruLog.event(
            "glossary",
            "glossary-analysis-done",
            "bookId" to bookId,
            "queued" to queued.enqueued,
            "alreadyCurrent" to queued.alreadyCurrent,
            "skipped" to skipped,
            "failed" to failed,
            "newTerms" to totals.newTerms,
            "updatedTerms" to totals.updatedTerms,
            "replaced" to totals.replaced,
        )
        return AnalysisResult(
            queued = queued.enqueued,
            alreadyCurrent = queued.alreadyCurrent,
            skipped = skipped,
            failed = failed,
            newTerms = totals.newTerms,
            updatedTerms = totals.updatedTerms,
            replaced = totals.replaced,
        )
    }

    /** Drops queued and in-flight chapters of the selection; cancel the run too. */
    suspend fun cancel(bookId: Long, indexes: Collection<Int>) {
        val selected = indexes.toSet()
        if (selected.isEmpty()) return
        val urls = library.chapters(bookId)
            .filter { it.idx in selected }
            .map { it.url }
        if (urls.isEmpty()) return
        MiruLog.event("glossary", "glossary-analysis-cancel", "chapters" to urls.size)
        controller.forget(urls)
    }

    /**
     * Chapter numbers whose stored translation never stamped the glossary.
     * Everything else keeps the ordinary submit path; a chapter with no stored
     * translation is translated anyway, so it does not need forcing.
     */
    private suspend fun forcedChapterIndexes(
        bookId: Long,
        bookUrl: String,
        indexes: List<Int>,
    ): Set<Int> {
        val mode = activeTranslationMode(bookUrl) ?: return emptySet()
        val provider = ProviderId.from(mode.provider) ?: return emptySet()
        val target = normalizeLanguageTag(mode.target).takeIf { it.isNotEmpty() }
            ?: return emptySet()
        val selected = indexes.toHashSet()
        val chapters = library.chapters(bookId).filter { it.idx in selected }
        if (chapters.isEmpty()) return emptySet()
        val rows = library.chapterTranslationsFor(chapters.map { it.chapterId })
            .filter {
                it.status.equals("COMPLETE", ignoreCase = true) &&
                    it.provider == provider.name &&
                    normalizeLanguageTag(it.target) == target
            }
            .groupBy { it.chapterId }
            .map { (_, translations) ->
                val latest = translations.maxBy { it.updatedAt }
                ChapterRow(
                    chapterId = latest.chapterId,
                    sourceHash = latest.sourceHash,
                    model = latest.model,
                )
            }
        val forced = chaptersNeedingReextract(
            rows = rows,
            defaultModel = defaultModelNameForProvider(provider),
            isExtracted = { chapterId, sourceHash, model ->
                glossary.isExtracted(chapterId, sourceHash, provider.name, model, target)
            },
        )
        MiruLog.event(
            "glossary",
            "glossary-analysis-force",
            "bookId" to bookId,
            "forced" to forced.size,
        )
        return chapters.filter { it.chapterId in forced }.mapTo(HashSet()) { it.idx }
    }

    // Same rule as the candidate scanner: absolute, or relative to filesDir.
    private fun resolve(path: String): File? {
        val file = File(path).let { if (it.isAbsolute) it else File(filesDir, path) }
        return file.takeIf { it.isFile }
    }
}

/** Chapter numbers a selection covers: positive, distinct, sorted. */
internal fun analysisChapterIndexes(chapters: List<Int>, range: IntRange?): List<Int> =
    chapters
        .filter { it > 0 && (range == null || it in range) }
        .distinct()
        .sorted()

/** A stored COMPLETE translation, reduced to what the extraction stamp keys on. */
internal data class ChapterRow(
    val chapterId: Long,
    val sourceHash: String,
    val model: String?,
)

/**
 * Chapters a re-run must force: they are translated, yet the glossary has no
 * stamp for that exact body and model. A chapter without a stored translation
 * is left to the ordinary flow.
 */
internal suspend fun chaptersNeedingReextract(
    rows: List<ChapterRow>,
    defaultModel: String?,
    isExtracted: suspend (chapterId: Long, sourceHash: String, model: String) -> Boolean,
): Set<Long> = rows
    .filterNot { row ->
        // The coordinator stamps with the default model when the engine named
        // none, so look the stamp up under the same effective model.
        val model = row.model ?: defaultModel ?: return@filterNot false
        isExtracted(row.chapterId, row.sourceHash, model)
    }
    .mapTo(HashSet()) { it.chapterId }
