package dev.mirutime.feature.reader

import dev.mirutime.app.features.reader.document.ReaderBlock
import dev.mirutime.app.features.reader.document.ReaderChapter
import dev.mirutime.app.features.reader.document.ReaderDocument
import dev.mirutime.app.features.reader.document.ReadingAnchor
import dev.mirutime.app.features.reader.document.mangaPages

data class ReaderError(val message: String)

// Content failure translated at the app boundary: feature-reader cannot import
// :mirutime-core, so the typed PluginError becomes plain strings here. The
// message is the redacted detail (source, operation, host+path), never a URL.
class ReaderLoadFailure(
    val title: String,
    override val message: String,
    val authUrl: String? = null,
    /**
     * CF/DDoS-Guard challenge target for the "Solve check" action. Raw data for
     * the action only: [message] stays the redacted report, never this URL.
     */
    val challengeUrl: String? = null,
    val challengeHost: String? = null,
    /** A transient transport/parser failure is worth retrying on its own. */
    val retryable: Boolean = true,
) : Exception(message)

sealed interface ChapterLoadStatus {
    data object NotLoaded : ChapterLoadStatus
    data object Loading : ChapterLoadStatus
    data object Ready : ChapterLoadStatus
    data class Failed(
        val message: String,
        val title: String? = null,
        val authUrl: String? = null,
        // Same raw challenge target as ReaderLoadFailure: action only.
        val challengeUrl: String? = null,
        val challengeHost: String? = null,
    ) : ChapterLoadStatus
}

sealed interface FeedEntry {
    val id: String
    val chapterIndex: Int

    data class Header(
        override val id: String,
        override val chapterIndex: Int,
        val title: String,
    ) : FeedEntry

    data class Block(
        override val id: String,
        override val chapterIndex: Int,
        val block: ReaderBlock,
    ) : FeedEntry

    data class Gap(
        override val id: String,
        override val chapterIndex: Int,
        val title: String,
        val status: ChapterLoadStatus,
        val top: Boolean,
    ) : FeedEntry
}

data class FeedPlan(
    val entries: List<FeedEntry>,
    val anchorEntryId: String?,
    val chapterEntryRanges: Map<Int, IntRange>,
    val lastChapterIndex: Int?,
) {
    companion object {
        val Empty = FeedPlan(emptyList(), null, emptyMap(), null)
    }
}

object FeedPlanner {
    fun plan(
        chapters: List<ReaderChapter>,
        documents: Map<Int, ReaderDocument>,
        statuses: Map<Int, ChapterLoadStatus>,
        anchor: ReadingAnchor?,
        activeChapterIndex: Int? = null,
    ): FeedPlan {
        if (chapters.isEmpty()) return FeedPlan.Empty
        val loaded = documents.keys.sorted()
        if (loaded.isEmpty()) {
            val target = activeChapterIndex
                ?.let { idx -> chapters.firstOrNull { it.index == idx } }
                ?: chapters.first()
            val gap = FeedEntry.Gap(
                id = "gap:${target.index}",
                chapterIndex = target.index,
                title = target.title,
                status = statuses[target.index] ?: ChapterLoadStatus.NotLoaded,
                top = false,
            )
            // No chapter is loaded yet, so there is no loaded window tail.
            return FeedPlan(listOf(gap), null, emptyMap(), lastChapterIndex = null)
        }

        val first = loaded.first()
        val last = loaded.last()
        val entries = mutableListOf<FeedEntry>()
        val ranges = mutableMapOf<Int, IntRange>()

        // Chapters are addressed by list position, not by idx arithmetic: a
        // removed chapter leaves a hole and `first - 1` / `last + 1` would look
        // for a chapter that is not in the list at all.
        val firstPosition = chapters.indexOfFirst { it.index == first }
        val lastPosition = chapters.indexOfFirst { it.index == last }
        if (firstPosition < 0 || lastPosition < firstPosition) return FeedPlan.Empty

        chapters.getOrNull(firstPosition - 1)?.let { previous ->
            entries += FeedEntry.Gap(
                id = "gap:top:${previous.index}",
                chapterIndex = previous.index,
                title = previous.title,
                status = statuses[previous.index] ?: ChapterLoadStatus.NotLoaded,
                top = true,
            )
        }

        for (chapter in chapters.subList(firstPosition, lastPosition + 1)) {
            val document = documents[chapter.index]
            if (document == null) {
                entries += FeedEntry.Gap(
                    id = "gap:${chapter.index}",
                    chapterIndex = chapter.index,
                    title = chapter.title,
                    status = statuses[chapter.index] ?: ChapterLoadStatus.NotLoaded,
                    top = false,
                )
                continue
            }
            val start = entries.size
            entries += FeedEntry.Header("h:${chapter.index}", chapter.index, document.title)
            // The header carries the chapter title, so a body block that repeats
            // it is not rendered twice.
            document.bodyBlocks().forEach { block ->
                entries += FeedEntry.Block(
                    // Chapter index, not URL: duplicate URLs across chapters
                    // must not collide in the feed's LazyColumn.
                    id = "b:${chapter.index}:${block.id.index}",
                    chapterIndex = chapter.index,
                    block = block,
                )
            }
            ranges[chapter.index] = start..entries.lastIndex
        }

        chapters.getOrNull(lastPosition + 1)?.let { next ->
            entries += FeedEntry.Gap(
                id = "gap:${next.index}",
                chapterIndex = next.index,
                title = next.title,
                status = statuses[next.index] ?: ChapterLoadStatus.NotLoaded,
                top = false,
            )
        }

        val anchorChapterIndex = anchor?.let { value ->
            chapters.firstOrNull { it.chapterUrl == value.chapterUrl }?.index
        }
        val anchorEntryId = anchor?.let { value ->
            entries.firstOrNull { it is FeedEntry.Block && it.block.id == value.blockId }?.id
                ?: entries.firstOrNull {
                    it is FeedEntry.Header && it.chapterIndex == anchorChapterIndex
                }?.id
        }

        return FeedPlan(entries, anchorEntryId, ranges, last)
    }

    fun prune(
        documents: Map<Int, ReaderDocument>,
        anchorChapter: Int,
        back: Int = 2,
        ahead: Int = 2,
    ): Map<Int, ReaderDocument> =
        documents.filterKeys { it in (anchorChapter - back)..(anchorChapter + ahead) }
}

/** One page of the continuous manga strip; chapters are stitched in order. */
data class MangaFeedPage(
    val id: String,
    val chapterIndex: Int,
    val chapterUrl: String,
    val pageIndex: Int,
    val page: ReaderBlock,
    val chapterTitle: String,
    val chapterStart: Boolean,
    val chapterPageCount: Int,
    val documentRevision: Long = 0L,
)

/**
 * The manga webtoon is one endless strip: the loaded chapters around the active
 * one are laid out in reading order, so scrolling forward continues into the
 * next chapter and scrolling back returns into the previous one instead of
 * hitting a boundary card and jumping.
 */
object MangaFeedPlanner {
    fun plan(
        chapters: List<ReaderChapter>,
        documents: Map<Int, ReaderDocument>,
        activeIndex: Int,
        window: Int = 1,
    ): List<MangaFeedPage> {
        if (chapters.isEmpty()) return emptyList()
        val titles = chapters.associate { it.index to it.title }
        // Neighbours are list positions, not index arithmetic: a hole in idx
        // would otherwise drop the next chapter out of the stitched strip.
        val activePosition = chapters.indexOfFirst { it.index == activeIndex }
        if (activePosition < 0) return emptyList()
        return (activePosition - window..activePosition + window)
            .mapNotNull { position -> chapters.getOrNull(position)?.index }
            .filter { it in documents }
            .sorted()
            .flatMap { index -> pagesOf(documents.getValue(index), titles[index]) }
    }

    /** A single chapter as a strip; used until a neighbour is loaded. */
    fun single(document: ReaderDocument, title: String = document.title): List<MangaFeedPage> =
        pagesOf(document, title)

    private fun pagesOf(document: ReaderDocument, title: String?): List<MangaFeedPage> {
        val pages = document.mangaPages()
        if (pages.isEmpty()) return emptyList()
        val resolvedTitle = title ?: document.title
        return pages.mapIndexed { pageIndex, block ->
            MangaFeedPage(
                id = "m:${document.chapterIndex}:${block.id.index}",
                chapterIndex = document.chapterIndex,
                chapterUrl = document.chapterUrl,
                pageIndex = pageIndex,
                page = block,
                chapterTitle = resolvedTitle,
                chapterStart = pageIndex == 0,
                chapterPageCount = pages.size,
                documentRevision = document.revision,
            )
        }
    }
}
