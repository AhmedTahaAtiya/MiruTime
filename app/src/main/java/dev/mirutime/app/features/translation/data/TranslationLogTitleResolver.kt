package dev.mirutime.app.features.translation.data

import dev.mirutime.app.features.book.data.PluginBookIndex
import dev.mirutime.core.log.MiruLog
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.data.library.libraryBookKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Resolved display titles for diagnostic translation logs. */
data class LogTitles(
    val bookTitle: String? = null,
    val chapterTitle: String? = null,
)

/** Identity of a book when the URL resolves to exactly one library row. */
data class LogBookTitle(
    val installId: String,
    val rawUrl: String,
    val title: String?,
)

/**
 * Resolves the title a translation log should show for a book/chapter.
 *
 * When FULL metadata translation is configured for the book and a translated
 * title is already live or persisted, that translated value wins. Otherwise the
 * raw title is used as a fallback. Shared URLs without an install identity are
 * never used to guess a title; the canonical `libraryBookKey` is preferred for
 * every lookup.
 */
class TranslationLogTitleResolver(
    private val lookupUniqueBook: suspend (String) -> LogBookTitle? = { null },
    private val lookupChapterTitle: suspend (String, Int) -> String? = { _, _ -> null },
    private val metadataStore: MetadataTranslationStore? = null,
    private val metadataState: (() -> Map<String, BookMetadataTranslation>)? = null,
    private val metadataConfig: (String) -> MetadataConfig? = ::metadataConfigFor,
    private val presentation: (String) -> TranslationPresentation = ::translationPresentationFor,
    private val rawTitleFallback: (String) -> String? = { null },
    private val isAmbiguousBook: suspend (String) -> Boolean = { false },
) {
    constructor(
        library: LibraryRepository?,
        metadataStore: MetadataTranslationStore? = null,
        metadataState: (() -> Map<String, BookMetadataTranslation>)? = null,
    ) : this(
        lookupUniqueBook = { bookUrl -> uniqueLogBookTitle(library, bookUrl) },
        lookupChapterTitle = { bookUrl, chapterIndex ->
            uniqueChapterTitle(library, bookUrl, chapterIndex)
        },
        metadataStore = metadataStore,
        metadataState = metadataState,
        rawTitleFallback = { bookUrl -> PluginBookIndex.titleForBook(bookUrl) },
        isAmbiguousBook = { bookUrl -> library?.isBookUrlAmbiguous(bookUrl) == true },
    )

    suspend fun resolve(bookUrl: String, chapterIndex: Int? = null): LogTitles {
        if (bookUrl.isBlank()) return LogTitles()
        return try {
            withContext(Dispatchers.IO) {
                val book = lookupUniqueBook(bookUrl)
                val canonicalKey = book?.let { libraryBookKey(it.installId, it.rawUrl) }
                val configKey = canonicalKey ?: bookUrl
                val config = metadataConfig(configKey) ?: metadataConfig(bookUrl)
                val liveState = if (config != null) metadataState?.invoke() else null
                val liveEntry = liveState?.let { map ->
                    listOfNotNull(canonicalKey, bookUrl)
                        .distinct()
                        .firstNotNullOfOrNull { key ->
                            map[key]?.takeIf { it.config == config }
                        }
                }
                val stored = if (config != null) {
                    loadStoredTitle(configKey, config)
                } else {
                    null
                }
                val showsChapterTitles = config != null &&
                    presentation(configKey).chapterTitles
                val translatedBook = liveEntry?.title?.takeIf { it.isNotBlank() }
                    ?: stored?.title?.takeIf { it.isNotBlank() }
                val translatedChapter = if (showsChapterTitles && chapterIndex != null) {
                    liveEntry?.chapterTitles?.get(chapterIndex)?.takeIf { it.isNotBlank() }
                        ?: stored?.chapterTitles?.get(chapterIndex)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
                val ambiguous = book == null && isAmbiguousBookSafe(bookUrl)
                val rawBook = book?.title?.takeIf { it.isNotBlank() }
                    ?: if (ambiguous) null else safeRawTitleFallback(configKey)
                val rawChapter = if (chapterIndex != null) {
                    lookupChapterTitle(configKey, chapterIndex)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
                LogTitles(
                    bookTitle = translatedBook ?: rawBook,
                    chapterTitle = translatedChapter ?: rawChapter,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            MiruLog.w(
                "translation",
                "event=log-title-resolve-failed error=${error::class.simpleName ?: "error"}",
            )
            val fallback = if (isAmbiguousBookSafe(bookUrl)) null else safeRawTitleFallback(bookUrl)
            LogTitles(bookTitle = fallback)
        }
    }

    private suspend fun isAmbiguousBookSafe(bookUrl: String): Boolean = try {
        isAmbiguousBook(bookUrl)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        MiruLog.w(
            "translation",
            "event=log-title-ambiguity-failed error=${error::class.simpleName ?: "error"}",
        )
        // A failed uniqueness check must not turn an ambiguous URL into a guess.
        true
    }

    private suspend fun safeRawTitleFallback(bookUrl: String): String? = try {
        rawTitleFallback(bookUrl)?.takeIf { it.isNotBlank() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        MiruLog.w(
            "translation",
            "event=log-title-raw-fallback-failed error=${error::class.simpleName ?: "error"}",
        )
        null
    }

    /**
     * Resolves only the book title without requiring a chapter lookup. Kept as
     * a named alias for surfaces (web view) that only know the book URL.
     */
    suspend fun resolveBookTitle(bookUrl: String): String? = resolve(bookUrl).bookTitle

    private suspend fun loadStoredTitle(
        configKey: String,
        config: MetadataConfig,
    ): StoredMetadataTranslation? {
        val store = metadataStore ?: return null
        return try {
            store.load(configKey, config.storeKey())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            MiruLog.w(
                "translation",
                "event=log-title-store-failed error=${error::class.simpleName ?: "error"}",
            )
            null
        }
    }
}

private suspend fun uniqueLogBookTitle(
    library: LibraryRepository?,
    bookUrl: String,
): LogBookTitle? {
    val repo = library ?: return null
    val book = try {
        val bookId = repo.bookIdByUrlUnique(bookUrl) ?: return null
        repo.book(bookId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        MiruLog.w(
            "translation",
            "event=log-title-book-lookup-failed error=${error::class.simpleName ?: "error"}",
        )
        return null
    } ?: return null
    return LogBookTitle(book.installId, book.url, book.title)
}

private suspend fun uniqueChapterTitle(
    library: LibraryRepository?,
    bookUrl: String,
    chapterIndex: Int,
): String? {
    val repo = library ?: return null
    return try {
        val bookId = repo.bookIdByUrlUnique(bookUrl) ?: return null
        repo.chapterByIndex(bookId, chapterIndex)?.title?.takeIf { it.isNotBlank() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        MiruLog.w(
            "translation",
            "event=log-title-chapter-lookup-failed error=${error::class.simpleName ?: "error"}",
        )
        null
    }
}
