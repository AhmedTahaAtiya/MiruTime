package dev.mirutime.app.features.glossary.data

import dev.mirutime.app.features.reader.document.BlockKind
import dev.mirutime.app.features.reader.document.ReaderBlock
import dev.mirutime.core.log.MiruLog
import dev.mirutime.core.reader.html.ReaderHtmlParser
import dev.mirutime.data.library.ChapterTranslationEntity
import dev.mirutime.data.library.GlossaryCandidateEntity
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.glossary.CandidateExtractor
import dev.mirutime.glossary.CjkTermExtractor
import dev.mirutime.glossary.CjkTermFilter
import dev.mirutime.glossary.ExtractedCandidate
import dev.mirutime.glossary.RegexTermSegmenter
import dev.mirutime.glossary.TermSegmenter
import dev.mirutime.glossary.normalizeLanguageTag
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * On-demand candidate scanner over downloaded originals.
 *
 * Statistics never create or apply terms: this only returns a candidate list;
 * the caller persists it with `GlossaryRepository.replaceCandidates`. No
 * translation_block writes, no LLM, no votes.
 *
 * For a book that already has machine-translated chapters it also reports the
 * target surface those chapters use for the candidate, so the queue shows
 * "Kōe → Коэ" instead of a bare source.
 */
class GlossaryCandidateScanner(
    private val library: LibraryRepository,
    private val filesDir: String,
    // Platform segmenter (AndroidTermSegmenter in the app). The regex fallback
    // is for JVM tests and builds without ICU.
    private val segmenter: TermSegmenter = RegexTermSegmenter,
    // Book glossary source language, used when the book row has none.
    private val glossarySourceLanguage: suspend (Long) -> String? = { null },
) {
    /** Reads downloaded chapter bodies; returns merged candidates; never writes. */
    suspend fun scan(
        bookId: Long,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<GlossaryCandidateEntity> = withContext(Dispatchers.IO) {
        val chapters = library.chapters(bookId)
        val sourceLanguage = library.book(bookId)?.originLanguage?.takeIf { it.isNotBlank() }
            ?: glossarySourceLanguage(bookId)?.takeIf { it.isNotBlank() }
            .orEmpty()
        // The book's own target language comes from the chapters it already has
        // translations for; the scanner invents nothing.
        val translations = library.chapterTranslationsFor(chapters.map { it.chapterId })
            .filter {
                it.status.equals("COMPLETE", ignoreCase = true) &&
                    normalizeLanguageTag(it.target).isNotEmpty()
            }
        val targetLanguage = translations
            .groupingBy { normalizeLanguageTag(it.target) }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key
            .orEmpty()
        val translationsByChapter = translations
            .filter { normalizeLanguageTag(it.target) == targetLanguage }
            .groupBy { it.chapterId }
        val counts = HashMap<CandidateKey, CandidateCount>()
        val total = chapters.size
        var done = 0
        var scanned = 0
        for (chapter in chapters) {
            currentCoroutineContext().ensureActive()
            val file = library.chapterBody(chapter.chapterId)?.path?.let(::resolve)
            if (file != null) {
                try {
                    val blocks = ReaderHtmlParser.parseDocument(file.readText(), chapter.url)
                        .filter { it.kind == BlockKind.Heading || it.kind == BlockKind.Paragraph }
                    val candidates = extract(
                        blocks.map { it.original.trim() }.filter { it.isNotEmpty() },
                        sourceLanguage,
                    )
                    for (candidate in candidates) {
                        // The table keys candidates by (bookId, source); merging by
                        // source here keeps one row and its best category.
                        counts.getOrPut(CandidateKey(candidate.canonicalOriginal)) {
                            CandidateCount()
                        }.apply {
                            add(candidate.count)
                            if (category == null) category = candidate.category?.name
                        }
                    }
                    learnTargets(
                        blocks = blocks,
                        candidates = candidates,
                        translations = translationsByChapter[chapter.chapterId].orEmpty(),
                        counts = counts,
                    )
                    scanned++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    MiruLog.w(
                        "glossary",
                        "event=candidate-scan-chapter-failed bookId=$bookId " +
                            "chapterId=${chapter.chapterId} error=${e::class.simpleName}",
                    )
                }
            }
            done++
            onProgress(done, total)
        }
        val rows = select(counts, bookId, sourceLanguage, targetLanguage)
        MiruLog.event(
            "glossary",
            "candidate-scan",
            "bookId" to bookId,
            "chapters" to total,
            "scanned" to scanned,
            "candidates" to rows.size,
            "target" to targetLanguage,
            "translated" to rows.count { it.translation != null },
        )
        rows
    }

    /**
     * Collects the target surface the book's machine translation already uses
     * per candidate: only blocks whose `sourceTextHash` still matches the
     * current original may vote, and a phrase earns its place by covering the
     * blocks the source term appears in.
     */
    private suspend fun learnTargets(
        blocks: List<ReaderBlock>,
        candidates: List<ExtractedCandidate>,
        translations: List<ChapterTranslationEntity>,
        counts: Map<CandidateKey, CandidateCount>,
    ) {
        if (translations.isEmpty() || candidates.isEmpty()) return
        val sourceByIndex = blocks.associate { it.id.index to it.original.trim() }
        val translatedByIndex = HashMap<Int, String>()
        for (translation in translations) {
            for (block in library.translationBlocks(translation.translationId)) {
                if (block.translatedText.isBlank()) continue
                val source = sourceByIndex[block.blockIndex] ?: continue
                if (sha256(source) != block.sourceTextHash) continue
                translatedByIndex.putIfAbsent(block.blockIndex, block.translatedText)
            }
        }
        if (translatedByIndex.isEmpty()) return
        for (candidate in candidates) {
            val stat = counts[CandidateKey(candidate.canonicalOriginal)] ?: continue
            for ((index, source) in sourceByIndex) {
                if (!source.contains(candidate.canonicalOriginal, ignoreCase = true)) continue
                stat.sourceBlocks++
                val translated = translatedByIndex[index] ?: continue
                for (phrase in capitalizedPhrases(translated)) {
                    stat.targetBlocks[phrase] = (stat.targetBlocks[phrase] ?: 0) + 1
                }
            }
        }
    }

    /** Capitalized word runs of one block, with surrounding punctuation gone. */
    private fun capitalizedPhrases(text: String): Set<String> {
        if (text.isBlank()) return emptySet()
        val phrases = HashSet<String>()
        for (match in CapitalizedSequence.findAll(text)) {
            // A sentence starts with a capitalized function word ("Поэтому
            // Айзен ушёл"), so drop leading ones instead of losing the name
            // behind them — and never keep the function word alone.
            var surface = match.value.trim().trimEnd(*TrailingPunctuation)
            while (surface.isNotEmpty()) {
                val first = surface.substringBefore(' ')
                if (first.lowercase() !in CommonTargetPhrases) break
                surface = surface.substringAfter(' ', "").trimStart()
            }
            if (surface.length in 2..40 && surface.lowercase() !in CommonTargetPhrases) {
                phrases += surface
            }
        }
        return phrases
    }

    private fun extract(blocks: List<String>, sourceLanguage: String): List<ExtractedCandidate> {
        if (blocks.isEmpty()) return emptyList()
        return if (blocks.any { block -> block.any(::isCjk) }) {
            CjkTermExtractor(segmenter).extractFromBlocks(blocks, sourceLanguage)
        } else {
            CandidateExtractor.extractFromBlocks(blocks, sourceLanguage)
        }
    }

    /**
     * High precision only: repeated across the book, not a stoplist word and
     * maximal (a sub-chunk of a frequent longer candidate is a fragment).
     */
    private fun select(
        counts: Map<CandidateKey, CandidateCount>,
        bookId: Long,
        sourceLanguage: String,
        targetLanguage: String,
    ): List<GlossaryCandidateEntity> {
        val viable = counts.entries.filter { (key, value) ->
            value.count >= MinOccurrences &&
                value.chapters >= MinChapters &&
                !CjkTermFilter.isStopWord(key.source, sourceLanguage) &&
                !CjkTermFilter.isGenericNoun(key.source, sourceLanguage) &&
                key.source.lowercase() !in CommonSourceWords
        }
        val maximal = viable.filter { (key, value) ->
            viable.none { (otherKey, other) ->
                otherKey.source != key.source &&
                    otherKey.source.length > key.source.length &&
                    key.source in otherKey.source &&
                    other.count >= SubChunkShare * value.count
            }
        }
        // A phrase belongs to the term whose translated blocks use it most. A
        // name that merely appears in a block (another character, a place)
        // votes for both, and without this it leaks in as a "variant".
        val owners = HashMap<String, MutableMap<String, Int>>()
        for ((key, value) in maximal) {
            for ((phrase, blocks) in value.targetBlocks) {
                owners.getOrPut(phrase) { HashMap() }.merge(key.source, blocks, Int::plus)
            }
        }
        val ownerOf = owners.mapValues { (_, bySource) ->
            bySource.entries.maxWithOrNull(
                compareBy<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key },
            )?.key.orEmpty()
        }
        val scannedAt = System.currentTimeMillis()
        return maximal
            .sortedWith(
                compareByDescending<Map.Entry<CandidateKey, CandidateCount>> { it.value.count }
                    .thenByDescending { it.value.chapters }
                    .thenBy { it.key.source },
            )
            .take(MaxCandidates)
            .map { (key, value) ->
                val translation = if (targetLanguage.isEmpty()) {
                    null
                } else {
                    value.bestSurface(ownerOf, key.source)
                }
                val variants = if (targetLanguage.isEmpty()) {
                    emptyList()
                } else {
                    value.variants(translation, ownerOf, key.source)
                }
                GlossaryCandidateEntity(
                    bookId = bookId,
                    source = key.source,
                    count = value.count,
                    chapters = value.chapters,
                    category = value.category,
                    translation = translation,
                    targetLang = translation?.let { targetLanguage },
                    variantsJson = variants.takeIf { it.isNotEmpty() }
                        ?.let { JsonArray(it.map(::JsonPrimitive)).toString() },
                    scannedAt = scannedAt,
                )
            }
    }

    private data class CandidateKey(val source: String)

    private class CandidateCount {
        var count: Int = 0
        var chapters: Int = 0
        var category: String? = null
        /** Translated blocks whose source contains the term. */
        var sourceBlocks: Int = 0
        /** Target phrase -> translated blocks that use it. */
        val targetBlocks = HashMap<String, Int>()

        fun add(occurrences: Int) {
            count += occurrences
            chapters++
        }

        /**
         * The most-used target phrase wins; a stray one is accepted only when a
         * large share of the term's translated blocks use it.
         */
        fun bestSurface(ownerOf: Map<String, String>, source: String): String? {
            val best = targetBlocks.entries
                .filter { ownerOf[it.key] == source }
                .maxWithOrNull(
                    compareBy<Map.Entry<String, Int>> { it.value }.thenBy { it.key },
                ) ?: return null
            val coverage = if (sourceBlocks == 0) 0.0 else best.value.toDouble() / sourceBlocks
            return best.key.takeIf { coverage >= MinPhraseCoverage || best.value >= MinPhraseBlocks }
        }

        /**
         * Other spellings the book's translation used, most frequent first.
         * [ownerOf] keeps only phrases this term owns: a capitalized name from
         * another character's block is not a spelling of this term.
         */
        fun variants(primary: String?, ownerOf: Map<String, String>, source: String): List<String> =
            targetBlocks.entries
                .filter {
                    it.key.trim().lowercase() != primary?.trim()?.lowercase() &&
                        it.value >= MinPhraseBlocks &&
                        ownerOf[it.key] == source &&
                        // A transliteration variant looks like the primary; a
                        // neighbouring character's name does not.
                        isSpellingOf(it.key, primary)
                }
                .sortedWith(
                    compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key },
                )
                .take(MaxVariants)
                .map { it.key }
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun resolve(path: String): File? {
        val file = File(path).let { if (it.isAbsolute) it else File(filesDir, path) }
        return file.takeIf { it.isFile }
    }

    // Same ranges the glossary extractors treat as CJK.
    private fun isCjk(char: Char): Boolean =
        char in '\u3040'..'\u30FF' || char in '\u3400'..'\u9FFF' || char in '\uAC00'..'\uD7AF'

    private companion object {
        const val MinOccurrences = 3
        const val MinChapters = 2
        const val SubChunkShare = 0.8
        const val MaxCandidates = 100

        /** Share of a term's translated blocks one phrase must cover. */
        const val MinPhraseCoverage = 0.4
        const val MinPhraseBlocks = 2

        /** Other spellings kept per candidate. */
        const val MaxVariants = 5

        /** Common Latin nouns that are never a candidate on their own. */
        val CommonSourceWords = setOf(
            "squad", "chapter", "volume", "part", "man", "woman", "boy", "girl", "old",
            "young", "first", "last", "next", "other", "same", "new", "good", "bad",
            "big", "small", "one", "two", "three", "the", "and", "of", "a", "an", "to",
            "in", "on", "at", "he", "she", "it", "they", "we", "you", "i", "his", "her",
            "their", "this", "that",
        )

        /** Capitalized function words/pronouns that are never a name. */
        val CommonTargetPhrases = setOf(
            "он", "она", "оно", "они", "я", "ты", "вы", "мы", "это", "но", "и", "а",
            "в", "на", "с", "по", "из", "у", "к", "о", "за", "для", "не", "ни", "так",
            "там", "тут", "как", "что", "кто", "когда", "где", "почему", "если", "чем",
            "же", "ли", "бы", "его", "её", "их", "мой", "моя", "мои", "наш", "ваша",
            "ваш", "все", "всё", "этот", "эта", "эти", "тот", "та", "те", "один", "одна",
            "одно", "два", "три",
            // Sentence-initial adverbs/conjunctions that read as names once the
            // first letter is capital: they lead a block, not a glossary.
            "поэтому", "услышав", "увидев", "давай", "казалось", "хотя", "пустой",
            "однако", "затем", "потом", "теперь", "наконец", "возможно", "конечно",
            "кажется", "вдруг", "ещё", "уже", "очень", "здесь", "там", "действительно",
            "значит", "просто", "даже", "именно", "почти", "снова", "опять", "всегда",
            "никогда", "сначала", "если", "пока", "после", "перед", "между", "через",
            "около", "вокруг", "рядом", "вместе", "вскоре", "сегодня", "вчера", "завтра",
            "the", "a", "an", "he", "she", "it", "they", "we", "you", "i", "his", "her",
            "their", "this", "that", "these", "those", "but", "and", "so", "when", "where",
            "what", "who", "why", "how", "if", "then", "there", "here", "one", "two", "three",
            "el", "la", "los", "las", "un", "una", "él", "ella", "ellos", "ellas", "pero",
            "cuando", "donde", "qué", "quien", "cómo", "porque",
            "ve", "bir", "bu", "şu", "ama", "ne", "kim", "nasıl", "neden", "çünkü",
        )
    }

    // A capitalized word run never continues past a sentence end.
    private val CapitalizedSequence = Regex(
        "(?<![\\p{L}])\\p{Lu}[\\p{L}'’-]*(?:[ \\t]+\\p{Lu}[\\p{L}'’-]*)*",
    )
    private val TrailingPunctuation =
        charArrayOf('.', ',', ':', ';', '!', '?', '…', '«', '»', '"', '(', ')', '—', '–', '-')
}

/**
 * `Айзен` / `Айзена` / `Айзен-сама` / `Сэйрэйтэй` are one name; `Орихиме` next
 * to `Ичиго` is another character that happened to share a block.
 */
internal fun isSpellingOf(candidate: String, primary: String?): Boolean {
    val other = primary?.trim()?.lowercase() ?: return true
    val word = candidate.trim().lowercase()
    if (word.isEmpty()) return false
    // Two edits inside a five-letter name are the same name (Кое/Коэ) only
    // when it starts the same way; "Ничего" next to "Ичиго" is a coincidence.
    if (word.first() != other.first()) return false
    if (word.startsWith(other) || other.startsWith(word)) return true
    val allowed = maxOf(2, other.length / 3)
    return editDistance(word, other) <= allowed
}

private fun editDistance(a: String, b: String): Int {
    var previous = IntArray(b.length + 1) { it }
    var current = IntArray(b.length + 1)
    for (i in 1..a.length) {
        current[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] = minOf(current[j - 1] + 1, previous[j] + 1, previous[j - 1] + cost)
        }
        val swap = previous
        previous = current
        current = swap
    }
    return previous[b.length]
}
