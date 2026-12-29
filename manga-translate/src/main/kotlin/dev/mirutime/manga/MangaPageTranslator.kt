package dev.mirutime.manga

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.os.Build
import dev.mirutime.core.log.MiruLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** One piece of text to translate, with the character budget its bubble can hold. */
data class MangaUnit(val id: String, val text: String, val maxChars: Int)

/** One input page for multi-page batch processing. */
data class PageInput(val pageUrl: String, val pageFile: File, val index: Int = 0)

/** Diagnostic context attached to manga translation calls; never used as a cache key. */
data class MangaTranslateContext(
    val bookTitle: String? = null,
    val chapterIndex: Int? = null,
    val chapterTitle: String? = null,
    val pageIndex: Int? = null,
    val pageIndexes: List<Int> = emptyList(),
)

/** Translation port: implemented by the app on top of the existing translator module. */
fun interface MangaTranslatePort {
    /** Returns bubble id → translated text. Empty map means the provider gave nothing usable. */
    suspend fun translate(
        units: List<MangaUnit>,
        bookUrl: String,
        context: MangaTranslateContext,
    ): Map<String, String>
}

enum class MangaForce {
    NONE,

    /**
     * Re-detect, re-OCR, re-translate and re-letter. Cheaper per-stage retries would need the
     * erased page kept on disk as well; not worth the doubled storage for an explicit action.
     */
    FULL,
}

/**
 * Outcome of [MangaPageTranslator.process]. [Cached] means the stored artifact already matched the
 * source, so nothing was written: no reader needs to reload the page.
 */
enum class MangaPageOutcome { Failed, Cached, Written, WrittenPartial }

/**
 * Turns one source page into a lettered page artifact.
 *
 * Vision runs once per page; the bubble list is persisted next to the image so a retranslate does
 * not pay for detection and OCR again. Nothing is written when the provider returns nothing usable —
 * the reader keeps showing the original page.
 */
class MangaPageTranslator(
    /** Built once the models are downloaded; a pipeline owns native sessions. */
    private val pipelineProvider: () -> MangaPipeline,
    private val store: MangaTranslationStore,
    private val translate: MangaTranslatePort,
    /** Version *and* source/target/provider: a language or provider switch must invalidate the cache. */
    private val pipelineVersion: (bookUrl: String) -> String,
) {
    /** A pipeline owns native sessions and is not concurrency-safe; the reader window and a
     *  chapter job can both ask for a page, so every run is serialized. */
    private val lock = Mutex()

    /** @return the outcome; [MangaPageOutcome.Cached] wrote nothing, so readers must not reload. */
    suspend fun process(
        pageUrl: String,
        pageFile: File,
        bookUrl: String,
        force: MangaForce = MangaForce.NONE,
        index: Int = 0,
        context: MangaTranslateContext = MangaTranslateContext(),
    ): MangaPageOutcome = lock.withLock {
        runPage(pageUrl, pageFile, bookUrl, force, index, context = context)
    }

    /**
     * Translates a batch of pages, grouping uncached pages up to [maxBatchPages] and
     * [MAX_BATCH_PIXELS] so LLM providers can share dialogue context across consecutive pages in a
     * single request while native AOT-GAN runs concurrently across the batch.
     */
    suspend fun processBatch(
        pages: List<PageInput>,
        bookUrl: String,
        force: MangaForce = MangaForce.NONE,
        maxBatchPages: Int = DEFAULT_BATCH_PAGES,
        context: MangaTranslateContext = MangaTranslateContext(),
    ): Map<String, MangaPageOutcome> {
        if (pages.isEmpty()) return emptyMap()
        if (pages.size == 1) {
            val p = pages[0]
            return mapOf(
                p.pageUrl to process(
                    p.pageUrl,
                    p.pageFile,
                    bookUrl,
                    force,
                    p.index,
                    context = context.copy(pageIndex = p.index),
                ),
            )
        }
        return lock.withLock {
            runBatch(pages, bookUrl, force, maxBatchPages.coerceAtLeast(1), context)
        }
    }

    private suspend fun runBatch(
        pages: List<PageInput>,
        bookUrl: String,
        force: MangaForce,
        maxBatchPages: Int,
        context: MangaTranslateContext,
    ): Map<String, MangaPageOutcome> {
        val version = pipelineVersion(bookUrl)
        val outcomes = LinkedHashMap<String, MangaPageOutcome>(pages.size)
        data class Pending(val input: PageInput, val key: String, val pixels: Long)
        val pending = mutableListOf<Pending>()
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }

        for (p in pages) {
            val key = runCatchingCancellable { store.keyFor(p.pageFile, version) }.getOrElse {
                MiruLog.event(TAG, "page-skip", "reason" to "key", "index" to p.index)
                outcomes[p.pageUrl] = MangaPageOutcome.Failed
                continue
            }
            if (force == MangaForce.NONE && store.isReady(p.pageUrl, key)) {
                outcomes[p.pageUrl] = MangaPageOutcome.Cached
                continue
            }
            opts.outWidth = 0
            opts.outHeight = 0
            BitmapFactory.decodeFile(p.pageFile.absolutePath, opts)
            val pixels = opts.outWidth.toLong() * opts.outHeight
            if (opts.outWidth <= 0 || opts.outHeight <= 0 || pixels > MAX_PAGE_PIXELS) {
                MiruLog.event(TAG, "decode-reject", "pixels" to pixels, "index" to p.index)
                outcomes[p.pageUrl] = MangaPageOutcome.Failed
            } else {
                pending += Pending(p, key, pixels)
            }
        }
        if (pending.isEmpty()) return outcomes

        val pipeline = pipelineProvider()
        val subBatches = planPixelBatches(pending.map { it.pixels }, maxBatchPages)
        for (group in subBatches) {
            if (group.size == 1) {
                val item = pending[group[0]]
                outcomes[item.input.pageUrl] =
                    runPage(
                        item.input.pageUrl, item.input.pageFile, bookUrl, force, item.input.index,
                        knownKey = item.key,
                        context = context.copy(pageIndex = item.input.index),
                    )
                continue
            }
            data class PreparedEntry(
                val input: PageInput,
                val key: String,
                val page: Bitmap,
                val prep: MangaPreparedPage,
                var vision: MangaPageVision? = null,
                var rendered: Bitmap? = null,
            )
            val entries = ArrayList<PreparedEntry>(group.size)
            try {
                for (idx in group) {
                    val item = pending[idx]
                    val page = decode(item.input.pageFile)
                    if (page == null) {
                        MiruLog.event(TAG, "page-skip", "reason" to "decode", "index" to item.input.index)
                        outcomes[item.input.pageUrl] = MangaPageOutcome.Failed
                        continue
                    }
                    var prep: MangaPreparedPage? = null
                    try {
                        prep = pipeline.prepare(page)
                        if (prep.bubbles.isEmpty()) {
                            val width = prep.cleaned.width
                            val height = prep.cleaned.height
                            val cleaned = prep.cleaned
                            prep.close()
                            if (cleaned !== page) cleaned.recycle()
                            page.recycle()
                            val removedStale = store.writeNoText(
                                item.input.pageUrl,
                                StoredPage(width, height, item.key, emptyList(), noText = true),
                            )
                            MiruLog.event(TAG, "page-empty", "index" to item.input.index, "removedStale" to removedStale)
                            outcomes[item.input.pageUrl] =
                                if (removedStale) MangaPageOutcome.Written else MangaPageOutcome.Cached
                        } else {
                            entries += PreparedEntry(item.input, item.key, page, prep)
                            prep = null
                        }
                    } catch (t: Throwable) {
                        prep?.close()
                        val cleaned = prep?.cleaned
                        if (cleaned != null && cleaned !== page) cleaned.recycle()
                        page.recycle()
                        if (t is kotlinx.coroutines.CancellationException) throw t
                        MiruLog.event(TAG, "page-failed", "stage" to "prepare", "index" to item.input.index, "error" to (t::class.simpleName ?: "unknown"))
                        outcomes[item.input.pageUrl] = MangaPageOutcome.Failed
                    }
                }
                if (entries.isEmpty()) continue

                val units = packBatchUnits(entries.map { it.prep.bubbles })
                val batchStarted = android.os.SystemClock.elapsedRealtime()
                val rawTx = coroutineScope {
                    val aotJobs = entries.map { entry ->
                        if (entry.prep.hasAot) {
                            async(Dispatchers.Default) { pipeline.finishAot(entry.prep) }
                        } else {
                            null
                        }
                    }
                    var txMap: Map<String, String> = emptyMap()
                    try {
                        txMap = runCatchingCancellable {
                            translate.translate(
                                units,
                                bookUrl,
                                context.copy(
                                    pageIndex = null,
                                    pageIndexes = entries.map { it.input.index },
                                ),
                            )
                        }.onFailure {
                            MiruLog.event(TAG, "translate-failed", "error" to (it::class.simpleName ?: "unknown"))
                        }.getOrDefault(emptyMap())
                        if (txMap.isEmpty()) aotJobs.forEach { it?.cancel() }
                    } catch (t: Throwable) {
                        aotJobs.forEach { it?.cancel() }
                        throw t
                    } finally {
                        if (txMap.isEmpty()) {
                            withContext(NonCancellable) {
                                aotJobs.forEach { job ->
                                    if (job != null) {
                                        job.cancel()
                                        runCatching { job.join() }
                                    }
                                }
                            }
                        }
                    }
                    if (txMap.isNotEmpty()) {
                        for (i in entries.indices) {
                            entries[i].vision = runCatchingCancellable {
                                aotJobs[i]?.await() ?: pipeline.finishAot(entries[i].prep)
                            }.onFailure { err ->
                                MiruLog.event(
                                    TAG, "page-failed",
                                    "stage" to "finishAot",
                                    "index" to entries[i].input.index,
                                    "error" to (err::class.simpleName ?: "unknown"),
                                )
                                outcomes[entries[i].input.pageUrl] = MangaPageOutcome.Failed
                            }.getOrNull()
                        }
                    }
                    txMap
                }
                MiruLog.event(
                    TAG, "batch-done",
                    "pages" to entries.size,
                    "bubbles" to units.size,
                    "translated" to rawTx.size,
                    "ms" to (android.os.SystemClock.elapsedRealtime() - batchStarted),
                )
                if (rawTx.isEmpty()) {
                    // One provider call covers the whole sub-batch, so its failure costs every page
                    // in it; page mode always sends one page, and a later chapter run retries these.
                    for (entry in entries) outcomes[entry.input.pageUrl] = MangaPageOutcome.Failed
                    continue
                }
                val perPageTx = unpackBatchTranslations(entries.size, rawTx)
                for (i in entries.indices) {
                    val entry = entries[i]
                    val vision = entry.vision ?: continue
                    val translations = perPageTx[i]
                    if (translations.isEmpty()) {
                        outcomes[entry.input.pageUrl] = MangaPageOutcome.Failed
                        continue
                    }
                    val partial = vision.bubbles.any {
                        !MangaPipeline.isUsableTranslation(it.sourceText, translations[it.id].orEmpty())
                    }
                    runCatchingCancellable {
                        val rendered = pipeline.render(vision, translations)
                        entry.rendered = rendered
                        if (rendered == null) {
                            outcomes[entry.input.pageUrl] = MangaPageOutcome.Failed
                        } else {
                            write(entry.input.pageUrl, entry.key, vision, rendered, translations)
                            MiruLog.event(
                                TAG, "page-done",
                                "index" to entry.input.index,
                                "bubbles" to vision.bubbles.size,
                                "partial" to partial,
                            )
                            outcomes[entry.input.pageUrl] =
                                if (partial) MangaPageOutcome.WrittenPartial else MangaPageOutcome.Written
                        }
                    }.onFailure { err ->
                        MiruLog.event(
                            TAG, "page-failed",
                            "stage" to "render-write",
                            "index" to entry.input.index,
                            "error" to (err::class.simpleName ?: "unknown"),
                        )
                        outcomes[entry.input.pageUrl] = MangaPageOutcome.Failed
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    for (entry in entries) {
                        entry.prep.close()
                        val rendered = entry.rendered
                        val cleaned = entry.prep.cleaned
                        if (rendered != null && rendered !== cleaned && rendered !== entry.page) rendered.recycle()
                        if (cleaned !== entry.page) cleaned.recycle()
                        entry.page.recycle()
                    }
                }
            }
        }
        return outcomes
    }

    /**
     * Runs [block] with no page in flight. Swapping the pipeline needs it: closing native sessions
     * while [runPage] is decoding or detecting would crash the process.
     */
    suspend fun exclusive(block: suspend () -> Unit) = lock.withLock { block() }

    private suspend fun runPage(
        pageUrl: String,
        pageFile: File,
        bookUrl: String,
        force: MangaForce,
        index: Int,
        /** Already-computed cache key; re-hashing a multi-MB page costs 30-100 ms. */
        knownKey: String? = null,
        context: MangaTranslateContext = MangaTranslateContext(),
    ): MangaPageOutcome {
        val key = knownKey ?: store.keyFor(pageFile, pipelineVersion(bookUrl))
        // isReady checks both the JSON key and that the image is non-empty; the old
        // isFile-only test served a truncated WebP forever after a disk-full write.
        if (force == MangaForce.NONE && store.isReady(pageUrl, key)) return MangaPageOutcome.Cached
        // Resolve the pipeline first: it throws when the models are not ready, and a page
        // decoded before that would leak (~40 MB ARGB) on every drain attempt.
        val pipeline = pipelineProvider()
        val page = decode(pageFile) ?: run {
            MiruLog.event(TAG, "page-skip", "reason" to "decode", "index" to index)
            return MangaPageOutcome.Failed
        }
        var prepared: MangaPreparedPage? = null
        var cleaned: Bitmap? = null
        var lettered: Bitmap? = null
        try {
            val prepStart = android.os.SystemClock.elapsedRealtime()
            val prep = pipeline.prepare(page)
            prepared = prep
            cleaned = prep.cleaned
            val prepMs = android.os.SystemClock.elapsedRealtime() - prepStart
            if (prep.bubbles.isEmpty()) {
                val width = prep.cleaned.width
                val height = prep.cleaned.height
                prep.close()
                val removedStale = store.writeNoText(
                    pageUrl,
                    StoredPage(width, height, key, emptyList(), noText = true),
                )
                MiruLog.event(TAG, "page-empty", "index" to index, "removedStale" to removedStale)
                return if (removedStale) MangaPageOutcome.Written else MangaPageOutcome.Cached
            }

            val overlapStart = android.os.SystemClock.elapsedRealtime()
            val hasAot = prep.hasAot
            val (translations, vision) = coroutineScope {
                val aotJob = if (hasAot) {
                    async(Dispatchers.Default) { pipeline.finishAot(prep) }
                } else {
                    null
                }
                var txResult: Map<String, String> = emptyMap()
                try {
                    txResult = translateUnits(
                        prep.bubbles,
                        bookUrl,
                        context.copy(pageIndex = index, pageIndexes = emptyList()),
                    )
                    if (txResult.isEmpty()) aotJob?.cancel()
                } catch (t: Throwable) {
                    aotJob?.cancel()
                    throw t
                } finally {
                    if (aotJob != null && (txResult.isEmpty() || aotJob.isCancelled)) {
                        withContext(NonCancellable) {
                            aotJob.cancel()
                            runCatching { aotJob.join() }
                            prep.close()
                        }
                    }
                }
                val finishedVision = if (txResult.isEmpty()) {
                    MangaPageVision(prep.cleaned, prep.bubbles, page)
                } else {
                    aotJob?.await() ?: pipeline.finishAot(prep)
                }
                txResult to finishedVision
            }
            if (translations.isEmpty()) {
                MiruLog.event(TAG, "page-skip", "reason" to "no-translation", "index" to index)
                return MangaPageOutcome.Failed
            }
            MiruLog.event(
                TAG, "stage-time", "stage" to "overlap",
                "prepMs" to prepMs,
                "ms" to (android.os.SystemClock.elapsedRealtime() - overlapStart),
                "aot" to hasAot,
            )
            // Bubbles without a usable translation keep their original pixels; the page is
            // still useful, but the chapter must not claim a full success.
            val partial = vision.bubbles.any {
                !MangaPipeline.isUsableTranslation(it.sourceText, translations[it.id].orEmpty())
            }
            val rendered = pipeline.render(vision, translations)
            lettered = rendered
            if (rendered == null) {
                MiruLog.event(TAG, "page-skip", "reason" to "no-lettering", "index" to index)
                return MangaPageOutcome.Failed
            }
            write(pageUrl, key, vision, rendered, translations)
            MiruLog.event(
                TAG, "page-done", "index" to index, "bubbles" to vision.bubbles.size, "partial" to partial,
            )
            return if (partial) MangaPageOutcome.WrittenPartial else MangaPageOutcome.Written
        } finally {
            // Native AOT / tile bitmaps must not be recycled until any in-flight native call exits.
            withContext(NonCancellable) {
                prepared?.close()
            }
            if (lettered != null && lettered !== cleaned && lettered !== page) lettered.recycle()
            if (cleaned != null && cleaned !== page) cleaned.recycle()
            page.recycle()
        }
    }

    private suspend fun translateUnits(
        bubbles: List<MangaBubble>,
        bookUrl: String,
        context: MangaTranslateContext,
    ): Map<String, String> {
        val started = android.os.SystemClock.elapsedRealtime()
        val map = runCatchingCancellable {
            translate.translate(bubbles.map { MangaUnit(it.id, it.sourceText, it.maxChars) }, bookUrl, context)
        }.onFailure {
            MiruLog.event(TAG, "translate-failed", "error" to (it::class.simpleName ?: "unknown"))
        }.getOrDefault(emptyMap())
        MiruLog.event(
            TAG, "stage-time", "stage" to "translate",
            "bubbles" to bubbles.size, "ms" to (android.os.SystemClock.elapsedRealtime() - started),
        )
        return map
    }

    private fun write(
        pageUrl: String,
        key: String,
        vision: MangaPageVision,
        lettered: Bitmap,
        translations: Map<String, String>,
    ) {
        val stored = StoredPage(
            width = lettered.width,
            height = lettered.height,
            key = key,
            bubbles = vision.bubbles.map {
                StoredBubble(
                    id = it.id,
                    left = it.box.left, top = it.box.top, right = it.box.right, bottom = it.box.bottom,
                    onArt = it.onArt,
                    source = it.sourceText,
                    maxChars = it.maxChars,
                    translated = translations[it.id]
                        ?.takeIf { text -> MangaPipeline.isUsableTranslation(it.sourceText, text) }
                        .orEmpty(),
                    erase = listOf(it.eraseBox.left, it.eraseBox.top, it.eraseBox.right, it.eraseBox.bottom),
                    angle = it.angle,
                )
            },
        )
        store.write(pageUrl, stored) { out ->
            check(lettered.compress(encodeFormat(), WEBP_QUALITY, out)) {
                "WebP compression failed for $pageUrl"
            }
        }
    }

    private fun decode(file: File): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val pixels = bounds.outWidth.toLong() * bounds.outHeight
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || pixels > MAX_PAGE_PIXELS) {
            MiruLog.event(TAG, "decode-reject", "pixels" to pixels)
            return null
        }
        // A tall webtoon page is ~40 MB per bitmap. Decode directly into ARGB_8888 and copy only
        // when the decoder picked another format, avoiding an unconditional 40 MB peak double-copy.
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        if (decoded.config == Bitmap.Config.ARGB_8888) return decoded
        try {
            decoded.copy(Bitmap.Config.ARGB_8888, false)
        } finally {
            decoded.recycle()
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun encodeFormat(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }

    private fun StoredBubble.toBubble(): MangaBubble = MangaBubble(
        id = id,
        box = RectF(left, top, right, bottom),
        eraseBox = erase?.takeIf { e -> e.size == 4 }
            ?.let { e -> RectF(e[0], e[1], e[2], e[3]) }
            ?: RectF(left, top, right, bottom),
        onArt = onArt,
        sourceText = source,
        maxChars = maxChars,
        translatedText = translated,
        angle = angle,
    )

    internal companion object {
        private const val TAG = "MangaPage"
        private const val WEBP_QUALITY = 85
        internal const val DEFAULT_BATCH_PAGES = 3
        internal const val MAX_BATCH_PIXELS = 8_000_000L

        /** Region decoding is not used yet; a page bigger than this would need tiling. */
        private const val MAX_PAGE_PIXELS = 32_000_000L

        /**
         * Groups consecutive uncached page indices into sub-batches capped at [maxPages] pages
         * and [MAX_BATCH_PIXELS] decoded pixels to keep heap usage bounded during batching.
         */
        internal fun planPixelBatches(
            pixelCounts: List<Long>,
            maxPages: Int,
            maxPixels: Long = MAX_BATCH_PIXELS,
        ): List<List<Int>> {
            if (pixelCounts.isEmpty()) return emptyList()
            val limitPages = maxPages.coerceAtLeast(1)
            val groups = mutableListOf<MutableList<Int>>()
            var current = mutableListOf<Int>()
            var accPixels = 0L
            for (i in pixelCounts.indices) {
                val px = pixelCounts[i].coerceAtLeast(0L)
                if (current.isNotEmpty() && (current.size >= limitPages || accPixels + px > maxPixels)) {
                    groups += current
                    current = mutableListOf()
                    accPixels = 0L
                }
                current += i
                accPixels += px
            }
            if (current.isNotEmpty()) groups += current
            return groups
        }

        internal fun packBatchUnits(pagesBubbles: List<List<MangaBubble>>): List<MangaUnit> {
            val units = ArrayList<MangaUnit>()
            pagesBubbles.forEachIndexed { pageIdx, bubbles ->
                val prefix = "p$pageIdx:"
                for (bubble in bubbles) {
                    units += MangaUnit(id = "$prefix${bubble.id}", text = bubble.sourceText, maxChars = bubble.maxChars)
                }
            }
            return units
        }

        internal fun unpackBatchTranslations(
            pageCount: Int,
            raw: Map<String, String>,
        ): List<Map<String, String>> {
            val out = List(pageCount) { mutableMapOf<String, String>() }
            for ((compositeId, text) in raw) {
                if (!compositeId.startsWith('p')) continue
                val colon = compositeId.indexOf(':')
                if (colon <= 1) continue
                val pageIdx = compositeId.substring(1, colon).toIntOrNull() ?: continue
                if (pageIdx in 0 until pageCount) {
                    out[pageIdx][compositeId.substring(colon + 1)] = text
                }
            }
            return out
        }
    }
}
