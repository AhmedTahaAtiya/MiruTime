package dev.mirutime.app.features.translation.domain

import dev.mirutime.core.api.Outcome
import dev.mirutime.glossary.TranslatedTermSpan
import dev.mirutime.translator.BatchTranslationRequest
import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.MetadataTranslationRequest
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationManager
import dev.mirutime.translator.TranslationOperationKind
import dev.mirutime.translator.TranslationRequestMeta
import dev.mirutime.translator.TranslationRevision
import dev.mirutime.translator.TranslationScope
import dev.mirutime.translator.TranslationUnit
import java.util.concurrent.atomic.AtomicLong

/** One chapter translation job, independent of the translator library types. */
data class TranslationRequest(
    val bookId: Long,
    val bookUrl: String,
    val chapterUrl: String,
    val units: List<TranslationUnit>,
    val source: LanguageCode?,
    val target: LanguageCode,
    val provider: ProviderId,
    val prompt: PromptSpec?,
    val revision: TranslationRevision,
    // FULL also translates metadata; the character pipeline stays STANDARD.
    val scope: TranslationScope = TranslationScope.STANDARD,
    // Canonical Room bookId when known (e.g. download queue); falls back to URL lookup.
    val canonicalBookId: Long? = null,
    // Diagnostic context only: never part of the cache identity.
    val bookTitle: String? = null,
    val chapterTitle: String? = null,
    val chapterIndex: Int? = null,
)

data class ChapterTranslationResult(
    val translations: Map<Int, String>,
    val provider: ProviderId,
    val model: String?,
    val termSpans: Map<Int, List<TranslatedTermSpan>> = emptyMap(),
    /**
     * Raw JSON array of LLM-extracted glossary terms; null when the provider
     * omitted or malformed `terms`, `"[]"` when it returned an empty array.
     */
    val termsJson: String? = null,
    /**
     * What this request wrote to the glossary; null when the request never ran
     * the extraction path (non-LLM provider, learning or glossary off, chapter
     * already stamped). A diagnostic for this run, not part of the translation.
     */
    val extraction: ExtractionStats? = null,
)

/** One chapter's glossary learning, as the Analyze-book result reports it. */
data class ExtractionStats(
    val newTerms: Int,
    val updatedTerms: Int,
    val accepted: Int,
    val leftUntranslated: Int,
)

/** One metadata batch (title/synopsis/chapter titles) of a book. */
data class MetadataRequest(
    val bookId: Long,
    val key: String,
    val units: List<TranslationUnit>,
    val source: LanguageCode?,
    val target: LanguageCode,
    val provider: ProviderId,
    val prompt: PromptSpec?,
    val kind: TranslationOperationKind = TranslationOperationKind.METADATA,
    val bookTitle: String? = null,
    val bookTitles: List<String> = emptyList(),
    val bookCount: Int? = null,
    // Shared with TranslationLogStore enrichment; null means the engine generates one.
    val logSessionId: String? = null,
)

data class MetadataTranslationResult(
    val translations: Map<Int, String>,
    val provider: ProviderId,
    val model: String?,
    val logSessionId: String? = null,
)

interface TranslationEngine {
    suspend fun translateChapter(request: TranslationRequest): Outcome<ChapterTranslationResult>

    /** Metadata path: the library guarantees free-only providers here. */
    suspend fun translateMetadata(request: MetadataRequest): Outcome<MetadataTranslationResult>
}

/** Adapts [TranslationManager] to the reader's block-indexed contract. */
class ManagerTranslationEngine(
    private val managerProvider: () -> TranslationManager,
) : TranslationEngine {
    private val manager: TranslationManager get() = managerProvider()

    override suspend fun translateChapter(
        request: TranslationRequest,
    ): Outcome<ChapterTranslationResult> =
        when (
            val result = manager.translateBatch(
                BatchTranslationRequest(
                    bookId = request.bookId,
                    chapterKey = request.chapterUrl,
                    units = request.units,
                    source = request.source,
                    target = request.target,
                    provider = request.provider,
                    prompt = request.prompt,
                    scope = request.scope,
                    revision = request.revision,
                    meta = TranslationRequestMeta(
                        sessionId = nextTranslationSessionId("chapter"),
                        kind = TranslationOperationKind.CHAPTER,
                        bookTitle = request.bookTitle,
                        chapterTitle = request.chapterTitle,
                        chapterIndex = request.chapterIndex,
                    ),
                ),
            )
        ) {
            is Outcome.Ok -> Outcome.Ok(
                ChapterTranslationResult(
                    translations = result.value.translations.toIndexTranslations(),
                    provider = result.value.provider,
                    model = result.value.model,
                    termsJson = result.value.termsJson,
                ),
            )
            is Outcome.Err -> result
        }

    override suspend fun translateMetadata(
        request: MetadataRequest,
    ): Outcome<MetadataTranslationResult> {
        val sessionId = request.logSessionId ?: nextTranslationSessionId("metadata")
        return when (
            val result = manager.translateMetadata(
                MetadataTranslationRequest(
                    bookId = request.bookId,
                    key = request.key,
                    units = request.units,
                    source = request.source,
                    target = request.target,
                    provider = request.provider,
                    prompt = request.prompt,
                    meta = TranslationRequestMeta(
                        sessionId = sessionId,
                        kind = request.kind,
                        bookTitle = request.bookTitle,
                        bookTitles = request.bookTitles,
                        bookCount = request.bookCount,
                    ),
                ),
            )
        ) {
            is Outcome.Ok -> Outcome.Ok(
                MetadataTranslationResult(
                    translations = result.value.translations.toIndexTranslations(),
                    provider = result.value.provider,
                    model = result.value.model,
                    logSessionId = sessionId,
                ),
            )
            is Outcome.Err -> result
        }
    }
}

private val translationSessionCounter = AtomicLong(0L)

private fun nextTranslationSessionId(prefix: String): String =
    "$prefix-${System.currentTimeMillis()}-${translationSessionCounter.incrementAndGet()}"

private fun Map<String, String>.toIndexTranslations(): Map<Int, String> =
    mapNotNull { (id, text) -> id.toIntOrNull()?.let { index -> index to text } }.toMap()
