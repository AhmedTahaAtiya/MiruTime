package dev.mirutime.app.features.translation.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.mirutime.app.features.translation.data.BookMetadataTranslation
import dev.mirutime.app.features.translation.data.MetadataTranslationController
import dev.mirutime.app.features.translation.data.TitleSurface
import dev.mirutime.app.features.translation.data.TitleTranslationJob
import dev.mirutime.app.features.translation.data.metadataConfigFor
import dev.mirutime.app.features.translation.data.translationPresentationFor
import dev.mirutime.core.log.MiruLog

/** One title-bearing row of any surface; [bookKey] is `libraryBookKey(installId, url)`. */
internal data class TitleItem(val bookKey: String, val title: String)

/**
 * Jobs for [items] on [surface]: a blank title, a surface that hides translated
 * titles, or no FULL config keeps the original. One job per book.
 */
internal fun titleJobsFor(
    items: List<TitleItem>,
    surface: TitleSurface,
): List<TitleTranslationJob> = items
    .mapNotNull { item ->
        if (item.title.isBlank()) return@mapNotNull null
        if (!translationPresentationFor(item.bookKey).showsTitle(surface)) return@mapNotNull null
        val config = metadataConfigFor(item.bookKey) ?: return@mapNotNull null
        TitleTranslationJob(item.bookKey, item.title, config)
    }
    .distinctBy { it.bookKey }

/**
 * Live translated titles for a surface: hydrates the store, submits the missing
 * jobs, and returns `bookKey -> title` only while the entry's config still
 * matches the job's (same rule as the library grid).
 */
@Composable
internal fun rememberTranslatedTitles(
    controller: MetadataTranslationController,
    items: List<TitleItem>,
    surface: TitleSurface,
): Map<String, String> {
    val jobs = remember(items, surface) { titleJobsFor(items, surface) }
    val state by controller.state.collectAsState()
    LaunchedEffect(jobs) {
        MiruLog.event("translation", "titles-lane", "surface" to surface.name, "jobs" to jobs.size)
        controller.hydrateTitles(jobs)
        controller.submitTitles(jobs)
    }
    val configs = remember(jobs) { jobs.associate { it.bookKey to it.config } }
    return remember(state, configs) {
        buildMap {
            configs.forEach { (bookKey, config) ->
                state[bookKey]
                    ?.takeIf { it.config == config }
                    ?.title
                    ?.let { put(bookKey, it) }
            }
        }
    }
}

/**
 * Header title of the opened book: the stored translation paints only while
 * its config still matches the current FULL config, so a stale or
 * standard-scope entry never replaces the source title.
 */
internal fun translatedBookTitle(
    state: Map<String, BookMetadataTranslation>,
    bookUrl: String,
): String? = state[bookUrl]
    ?.takeIf { it.config == metadataConfigFor(bookUrl) }
    ?.title
    ?.takeIf { it.isNotBlank() }

/**
 * [translatedBookTitle] for every item: a book without a stored title keeps its
 * original, so the caller falls back by looking the key up.
 */
internal fun storedBookTitles(
    state: Map<String, BookMetadataTranslation>,
    items: List<TitleItem>,
): Map<String, String> = buildMap {
    items.forEach { item ->
        translatedBookTitle(state, item.bookKey)?.let { put(item.bookKey, it) }
    }
}

/**
 * Stored titles for surfaces outside the title lane (glossary header, the
 * per-book translation list): the persisted row is hydrated into the
 * controller, but nothing is submitted, so browsing a list never spends a
 * provider request.
 */
@Composable
internal fun rememberStoredBookTitles(
    controller: MetadataTranslationController,
    items: List<TitleItem>,
): Map<String, String> {
    val jobs = remember(items) {
        items.mapNotNull { item ->
            if (item.title.isBlank()) return@mapNotNull null
            val config = metadataConfigFor(item.bookKey) ?: return@mapNotNull null
            TitleTranslationJob(item.bookKey, item.title, config)
        }.distinctBy { it.bookKey }
    }
    val state by controller.state.collectAsState()
    LaunchedEffect(jobs) { controller.hydrateTitles(jobs) }
    return remember(state, items) { storedBookTitles(state, items) }
}
