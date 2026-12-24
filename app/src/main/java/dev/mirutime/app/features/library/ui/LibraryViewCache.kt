package dev.mirutime.app.features.library.ui

import dev.mirutime.app.features.library.data.LibraryShelfSummary
import dev.mirutime.app.features.library.domain.LibraryBook
import dev.mirutime.app.features.library.domain.Shelf
import dev.mirutime.data.library.LibraryFacets

/**
 * Snapshot of the Library screen that outlives navigation to a book page (the
 * counterpart to `CatalogSession` for plugin catalogs). Seeding frame 0 from
 * this snapshot eliminates the skeleton flash, progress-row shift, cover reload
 * flicker, and `scrollToItem` jump on back navigation.
 */
internal data class LibraryViewSnapshot(
    val signature: LibraryScrollSignature,
    val pager: LibraryPagerState,
    val shelves: List<Shelf>,
    val lastRead: LibraryBook?,
    val facets: LibraryFacets,
    val facetsLoaded: Boolean,
    val shelfSummaries: List<LibraryShelfSummary>,
    val shelfCounts: Map<String, Int>,
    val shelfCountsLoaded: Boolean,
    val scrollIndex: Int,
    val scrollOffset: Int,
)

internal object LibraryViewCache {
    private val lock = Any()
    private var current: LibraryViewSnapshot? = null

    fun snapshotFor(filterKey: String): LibraryViewSnapshot? = synchronized(lock) {
        current?.takeIf { it.signature.filterKey == filterKey }
    }

    fun save(snapshot: LibraryViewSnapshot) {
        if (snapshot.pager.pagesLoaded <= 0 || snapshot.pager.loadingFirst) return
        val normalized = if (snapshot.pager.silentRefreshing) {
            snapshot.copy(pager = snapshot.pager.copy(silentRefreshing = false))
        } else {
            snapshot
        }
        synchronized(lock) {
            current = normalized
        }
    }

    fun updateScroll(signature: LibraryScrollSignature, index: Int, offset: Int) {
        synchronized(lock) {
            val existing = current ?: return
            if (existing.signature == signature) {
                current = existing.copy(scrollIndex = index, scrollOffset = offset)
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            current = null
        }
        LibraryScrollMemory.clear()
    }
}

// Survives the library composition: a trip to a book page disposes the screen,
// and the list state alone cannot carry the position back (its saved index is
// clamped to the skeleton slots before the rows return).
internal object LibraryScrollMemory {
    var index: Int? = null
    var offset: Int = 0
    var signature: LibraryScrollSignature? = null

    fun save(index: Int, offset: Int, signature: LibraryScrollSignature) {
        this.index = index
        this.offset = offset
        this.signature = signature
    }

    fun indexIfMatches(current: LibraryScrollSignature): Int? =
        if (signature == current) index else null

    fun clear() {
        index = null
        offset = 0
        signature = null
    }
}
