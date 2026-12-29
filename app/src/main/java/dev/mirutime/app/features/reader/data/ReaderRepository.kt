package dev.mirutime.app.features.reader.data

import dev.mirutime.app.core.buildPluginErrorReport
import dev.mirutime.app.features.book.data.BookDataProvider
import dev.mirutime.app.features.book.data.ChapterDownloadException
import dev.mirutime.app.features.book.data.ChapterFailureKind
import dev.mirutime.app.features.book.data.PluginBookIndex
import dev.mirutime.app.features.library.domain.ContentType
import dev.mirutime.app.features.reader.document.ReaderBook
import dev.mirutime.app.features.reader.document.ReaderChapter
import dev.mirutime.app.features.reader.document.ReaderDocument
import dev.mirutime.app.features.reader.document.chapterKey
import dev.mirutime.core.api.PluginError
import dev.mirutime.core.reader.html.ReaderHtmlParser
import dev.mirutime.core.log.MiruLog
import dev.mirutime.core.text.RegexRuleTarget
import dev.mirutime.core.text.applyRulesFor
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.app.features.translation.data.LogTitles
import dev.mirutime.feature.reader.api.ReaderContentSource
import dev.mirutime.feature.reader.api.ReaderTextRules
import dev.mirutime.feature.reader.ReaderLoadFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

interface ReaderRepository : ReaderContentSource

// Default implementation: all book/chapter data is delegated to the injected
// provider; the name has no fake behaviour.
class DefaultReaderRepository(
    private val provider: BookDataProvider,
    private val library: LibraryRepository? = null,
    private val textRules: ReaderTextRules = AppReaderTextRules(),
    // Reading paths only: bulk translation and rules reload must keep their
    // real-source semantics.
    private val translationOnlyDocument: suspend (bookUrl: String, chapterIndex: Int) -> ReaderDocument? =
        { _, _ -> null },
    private val recordHistory: suspend (bookUrl: String, chapterIndex: Int) -> Unit =
        { bookUrl, chapterIndex ->
            touchHistoryBestEffort(library, bookUrl, chapterIndex)
        },
    private val logTitlesFor: suspend (bookUrl: String, chapterIndex: Int) -> LogTitles =
        { _, _ -> LogTitles() },
) : ReaderRepository {
    override suspend fun book(bookUrl: String): ReaderBook? {
        // Opening the reader is the only page-open path that may create a
        // history-only row. The book page itself stays read-only.
        provider.ensureHistoryBook(bookUrl)
        val book = provider.book(bookUrl) ?: return null
        // The reader needs the whole list; plugin metadata arrives without it.
        val chapters = provider.chapters(bookUrl)
        return ReaderBook(
            bookUrl = book.bookUrl,
            title = book.title,
            chapters = chapters.map { chapter ->
                ReaderChapter(
                    chapterUrl = chapter.url ?: chapterKey(book.bookUrl, chapter.index),
                    index = chapter.index,
                    title = chapter.title,
                    isRead = chapter.isRead,
                )
            },
            isManga = book.contentType == ContentType.Manga,
            isVideo = book.contentType == ContentType.Video ||
                book.contentType == ContentType.Audio,
            coverUrl = book.coverUrl,
        )
    }

    override suspend fun document(bookUrl: String, chapterIndex: Int): ReaderDocument? =
        loadDocument(bookUrl, chapterIndex, allowTranslationOnly = true)

    override suspend fun onActiveChapter(bookUrl: String, chapterIndex: Int) {
        recordHistory(bookUrl, chapterIndex)
    }

    override suspend fun documentForTranslation(
        bookUrl: String,
        chapterIndex: Int,
    ): ReaderDocument? =
        loadDocument(bookUrl, chapterIndex, allowTranslationOnly = false)

    override suspend fun documentForPrefetch(
        bookUrl: String,
        chapterIndex: Int,
    ): ReaderDocument? =
        loadDocument(bookUrl, chapterIndex, allowTranslationOnly = true)

    override suspend fun documentForRetry(
        bookUrl: String,
        chapterIndex: Int,
    ): ReaderDocument? =
        loadDocument(bookUrl, chapterIndex, allowTranslationOnly = true, forceRefresh = true)

    override suspend fun documentForRulesReload(
        bookUrl: String,
        chapterIndex: Int,
        allowTranslationOnly: Boolean,
    ): ReaderDocument? =
        loadDocument(bookUrl, chapterIndex, allowTranslationOnly)

    private suspend fun loadDocument(
        bookUrl: String,
        chapterIndex: Int,
        allowTranslationOnly: Boolean,
        forceRefresh: Boolean = false,
    ): ReaderDocument? {
        val content = try {
            withContext(Dispatchers.IO) {
                MiruLog.d(
                    "reader",
                    "event=reader-thread role=provider thread=${Thread.currentThread().name}",
                )
                if (forceRefresh) {
                    provider.chapterContentForced(bookUrl, chapterIndex)
                } else {
                    provider.chapterContent(bookUrl, chapterIndex)
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: ChapterDownloadException) {
            // feature-reader cannot import :mirutime-core: translate the typed
            // plugin failure into plain strings at this boundary.
            val report = buildPluginErrorReport(
                error = failure.pluginError,
                sourceId = PluginBookIndex.sourceForBook(bookUrl),
                operation = "content",
                fallbackMessage = failure.message,
                identity = bookUrl,
            )
            // A login/clearance wall is actionable; cached text must not hide
            // it. HTTP 401/403 and Cloudflare carry no authUrl, so the typed
            // kind is the only reliable signal.
            val actionable = report.authUrl != null ||
                failure.kind == ChapterFailureKind.AUTH_REQUIRED ||
                failure.kind == ChapterFailureKind.CLOUDFLARE
            if (allowTranslationOnly && !actionable) {
                loadTranslationOnlyDocument(bookUrl, chapterIndex)?.let { return it }
            }
            val challenge = failure.pluginError as? PluginError.CfChallengeRequired
            throw ReaderLoadFailure(
                title = report.title.orEmpty(),
                message = report.detailText,
                authUrl = report.authUrl,
                challengeUrl = challenge?.url,
                challengeHost = challenge?.host,
                // A login page or a missing chapter never heals by retrying.
                retryable = failure.retryable && report.authUrl == null,
            )
        } ?: run {
            return if (allowTranslationOnly) {
                loadTranslationOnlyDocument(bookUrl, chapterIndex)
            } else {
                null
            }
        }
        // An empty payload is a failed parse (a challenge/error page, or a
        // source that answered nothing), never a ready blank chapter: caching
        // it would make Retry serve nothing forever.
        if (content.html.isBlank()) {
            if (allowTranslationOnly) {
                loadTranslationOnlyDocument(bookUrl, chapterIndex)?.let { return it }
            }
            throw ReaderLoadFailure(
                title = "",
                message = "Could not load chapter",
                retryable = false,
            )
        }
        val chapterUrl = content.chapterUrl ?: chapterKey(bookUrl, chapterIndex)
        // User cleanup rules are part of the text pipeline, not a preview:
        // apply the effective global + per-novel set to every block (and the
        // title) so the reader, translation planner and EPUB all see the same
        // cleaned source.
        val rules = textRules.effectiveRules(bookUrl)
        // HTML parsing and sentence splitting are CPU-bound work over the whole
        // chapter. The reader session scope is Main.immediate, so without this
        // every chapter change janked the frame it was triggered from.
        val title = withContext(Dispatchers.Default) {
            applyRulesFor(rules, content.title, RegexRuleTarget.Original)
        }
        val blocks = withContext(Dispatchers.Default) {
            // Rules are applied inside the parser, before sentence spans are
            // computed, so rules that shorten text never leave stale offsets.
            ReaderHtmlParser.parseDocument(content.html, chapterUrl) { text ->
                applyRulesFor(rules, text, RegexRuleTarget.Original)
            }
        }
        val logTitles = resolveLogTitles(bookUrl, chapterIndex)
        val document = ReaderDocument(
            bookUrl = bookUrl,
            chapterUrl = chapterUrl,
            chapterIndex = chapterIndex,
            title = title,
            blocks = blocks,
            bookTitle = logTitles.bookTitle ?: resolveBookTitle(bookUrl),
            logChapterTitle = logTitles.chapterTitle,
        )
        return document
    }

    private suspend fun loadTranslationOnlyDocument(
        bookUrl: String,
        chapterIndex: Int,
    ): ReaderDocument? {
        val document = translationOnlyDocument(bookUrl, chapterIndex) ?: return null
        val logTitles = resolveLogTitles(bookUrl, chapterIndex)
        return document.copy(
            bookTitle = logTitles.bookTitle ?: document.bookTitle ?: resolveBookTitle(bookUrl),
            logChapterTitle = logTitles.chapterTitle ?: document.logChapterTitle,
        )
    }

    private suspend fun resolveLogTitles(
        bookUrl: String,
        chapterIndex: Int,
    ): LogTitles = try {
        logTitlesFor(bookUrl, chapterIndex)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        MiruLog.w(
            "translation",
            "event=log-title-resolve-failed error=${error::class.simpleName ?: "error"}",
        )
        LogTitles()
    }

    private suspend fun resolveBookTitle(bookUrl: String): String? {
        val fromLibrary = try {
            withContext(Dispatchers.IO) {
                library?.bookIdByUrlUnique(bookUrl)
                    ?.let { library.book(it) }
                    ?.title
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            MiruLog.w(
                "reader",
                "event=reader-log-book-title-failed error=${error::class.simpleName ?: "error"}",
            )
            null
        }
        fromLibrary?.takeIf { it.isNotBlank() }?.let { return it }
        val ambiguous = try {
            withContext(Dispatchers.IO) { library?.isBookUrlAmbiguous(bookUrl) == true }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            MiruLog.w(
                "reader",
                "event=reader-log-book-ambiguity-failed error=${error::class.simpleName ?: "error"}",
            )
            true
        }
        if (ambiguous) return null
        return PluginBookIndex.titleForBook(bookUrl)
    }

    override suspend fun markRead(bookUrl: String, chapterIndex: Int, read: Boolean) {
        provider.markChapterRead(bookUrl, chapterIndex, read)
    }
}

/**
 * Reading history is a side effect, not a prerequisite: a failed touch must not
 * turn a successfully loaded chapter into a reader failure.
 */
internal suspend fun touchHistoryBestEffort(
    library: LibraryRepository?,
    bookUrl: String,
    chapterIndex: Int,
) {
    try {
        library?.touchHistory(bookUrl, chapterIndex, System.currentTimeMillis())
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        MiruLog.w("reader", "history touch failed ${failure.javaClass.simpleName}")
    }
}
